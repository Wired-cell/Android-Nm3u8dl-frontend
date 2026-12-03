package app.nm3u8.frontend

import org.w3c.dom.Element
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil

/** Native Android port of the sequential DASH fetch strategy in scripts/fetch_dash.py. */
class DashFetcher(
    private val mpdUrl: String,
    private val maxHeight: Int,
    private val workDir: File,
    private val log: (String) -> Unit,
    private val progress: (Int, Int, Long) -> Unit
) {
    @Volatile private var cancelled = false
    @Volatile private var active: HttpURLConnection? = null
    private val query = URI(mpdUrl).rawQuery.orEmpty()
    data class Segment(val url: String)
    data class Rep(val base: String, val node: Element, val adaptation: Element, val height: Int, val bandwidth: Long)

    fun cancel() { cancelled = true; active?.disconnect() }

    fun downloadEncrypted(): File {
        workDir.mkdirs()
        val segments = resolve(mpdUrl, 0)
        if (segments.isEmpty()) throw IllegalStateException("No video segments in MPD.")
        val outputFile = File(workDir, "encrypted-video.mp4")
        val part = File(workDir, "segment.part")
        outputFile.delete()
        var bytes = 0L
        FileOutputStream(outputFile).use { out ->
            segments.forEachIndexed { index, segment ->
                checkCancelled()
                fetchFile(segment.url, part)
                if (part.length() == 0L) throw IllegalStateException("Empty segment " + (index + 1))
                part.inputStream().use { it.copyTo(out) }
                bytes += part.length()
                out.flush()
                progress(index + 1, segments.size, bytes)
                if (index == 0 || (index + 1) % 25 == 0 || index + 1 == segments.size) {
                    log("Downloaded segment " + (index + 1) + "/" + segments.size + " · " +
                        String.format(Locale.US, "%.2f MB", bytes / 1_000_000.0))
                }
            }
        }
        part.delete()
        if (bytes < 50_000L) throw IllegalStateException("Downloaded MP4 is suspiciously small: " + bytes + " bytes")
        log("Encrypted video assembled: " + bytes + " bytes")
        return outputFile
    }

    private fun resolve(url: String, depth: Int): List<Segment> {
        checkCancelled()
        if (depth > 2) throw IllegalStateException("Too many nested MPD manifests.")
        log(if (depth == 0) "Fetching MPD…" else "Fetching nested MPD…")
        val bytes = fetchBytes(url)
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val root = factory.newDocumentBuilder().parse(bytes.inputStream()).documentElement
        val duration = duration(root.getAttribute("mediaPresentationDuration"))
        val reps = mutableListOf<Rep>()
        for (period in root.children("Period")) {
            val periodBase = resolveUrl(URI(url).resolve(".").toString(), period.childText("BaseURL"))
            for (adaptation in period.children("AdaptationSet")) {
                val type = (adaptation.getAttribute("contentType") + " " + adaptation.getAttribute("mimeType")).lowercase(Locale.US)
                val adaptationBase = resolveUrl(periodBase, adaptation.childText("BaseURL"))
                for (rep in adaptation.children("Representation")) {
                    val h = rep.getAttribute("height").toIntOrNull() ?: 0
                    if (h <= 0 || (!type.contains("video") && !rep.getAttribute("mimeType").contains("video", true))) continue
                    val base = resolveUrl(adaptationBase, rep.childText("BaseURL"))
                    reps += Rep(base, rep, adaptation, h, rep.getAttribute("bandwidth").toLongOrNull() ?: 0L)
                }
            }
        }
        if (reps.isEmpty()) throw IllegalStateException("No video representations found in MPD.")
        val allowed = reps.filter { it.height <= maxHeight }
        val selected = (allowed.ifEmpty { reps }).maxWithOrNull(compareBy<Rep> { it.height }.thenBy { it.bandwidth })!!
        log("Selected video: " + selected.height + "p · " + (selected.bandwidth / 1000) + " Kbps")
        val ownTemplate = selected.node.child("SegmentTemplate")
        val parentTemplate = selected.adaptation.child("SegmentTemplate")
        val template = ownTemplate ?: parentTemplate
        if (template == null) {
            if (selected.base.substringBefore('?').endsWith(".mpd", true)) return resolve(selected.base, depth + 1)
            log("Representation uses a single BaseURL media file.")
            return listOf(Segment(selected.base))
        }
        fun attr(name: String, default: String = ""): String =
            ownTemplate?.getAttribute(name)?.takeIf { it.isNotBlank() }
                ?: parentTemplate?.getAttribute(name)?.takeIf { it.isNotBlank() } ?: default
        val media = attr("media")
        if (media.isBlank()) throw IllegalStateException("SegmentTemplate has no media attribute.")
        val init = attr("initialization")
        val repId = selected.node.getAttribute("id")
        val bw = selected.bandwidth.toString()
        val scale = attr("timescale", "1").toLongOrNull()?.coerceAtLeast(1L) ?: 1L
        val firstNumber = attr("startNumber", "1").toLongOrNull() ?: 1L
        val timeline = ownTemplate?.child("SegmentTimeline") ?: parentTemplate?.child("SegmentTimeline")
        val pairs = mutableListOf<Pair<Long, Long>>()
        if (timeline != null) {
            val entries = timeline.children("S")
            var time = 0L
            var number = firstNumber
            entries.forEachIndexed { index, entry ->
                if (entry.hasAttribute("t")) time = entry.getAttribute("t").toLong()
                val d = entry.getAttribute("d").toLongOrNull() ?: throw IllegalStateException("SegmentTimeline S has no d.")
                val repeat = entry.getAttribute("r").toIntOrNull() ?: 0
                val count = if (repeat >= 0) repeat + 1 else {
                    val next = entries.getOrNull(index + 1)?.getAttribute("t")?.toLongOrNull()
                    val end = next ?: (duration * scale).toLong()
                    if (end <= time || d <= 0) 1 else ceil((end - time).toDouble() / d).toInt()
                }
                repeat(count.coerceAtMost(MAX_SEGMENTS)) {
                    pairs += number to time
                    number++
                    time += d
                    if (pairs.size > MAX_SEGMENTS) throw IllegalStateException("Manifest exceeds " + MAX_SEGMENTS + " segments.")
                }
            }
        } else {
            val d = attr("duration").toLongOrNull() ?: throw IllegalStateException("No SegmentTimeline or SegmentTemplate duration.")
            if (duration <= 0.0 || d <= 0) throw IllegalStateException("MPD duration or segment duration missing.")
            val count = ceil(duration * scale / d).toInt()
            if (count > MAX_SEGMENTS) throw IllegalStateException("Manifest exceeds " + MAX_SEGMENTS + " segments.")
            repeat(count) { i -> pairs += (firstNumber + i) to (i.toLong() * d) }
        }
        val result = ArrayList<Segment>(pairs.size + 1)
        if (init.isNotBlank()) result += Segment(resolveUrl(selected.base, replaceTemplate(init, repId, bw, null, null)))
        for ((number, time) in pairs) {
            val path = replaceTemplate(media, repId, bw, number, time)
            if (path.contains('$')) throw IllegalStateException("Unresolved template placeholder: " + path)
            result += Segment(resolveUrl(selected.base, path))
        }
        return result
    }

    private fun replaceTemplate(value: String, id: String, bw: String, number: Long?, time: Long?): String {
        val dollar = 36.toChar().toString()
        var out = value.replace(dollar + "RepresentationID" + dollar, id)
            .replace(dollar + "Bandwidth" + dollar, bw)
        if (number != null) out = Regex(Regex.escape(dollar) + "Number(?:%0(\\d+)d)?" + Regex.escape(dollar)).replace(out) {
            number.toString().padStart(it.groupValues[1].toIntOrNull() ?: 0, '0')
        }
        if (time != null) out = Regex(Regex.escape(dollar) + "Time(?:%0(\\d+)d)?" + Regex.escape(dollar)).replace(out) {
            time.toString().padStart(it.groupValues[1].toIntOrNull() ?: 0, '0')
        }
        return out
    }
    private fun resolveUrl(base: String, reference: String): String {
        if (reference.isBlank()) return base
        val resolved = URI(base).resolve(reference).toString()
        return if (query.isNotBlank() && URI(resolved).rawQuery.isNullOrBlank()) resolved + "?" + query else resolved
    }

    private fun fetchBytes(url: String): ByteArray {
        var last: Exception? = null
        var wait = 1000L
        repeat(RETRIES) { attempt ->
            checkCancelled()
            var c: HttpURLConnection? = null
            try {
                c = open(url); active = c
                return c.inputStream.use { it.readBytes() }
            } catch (e: Exception) {
                last = e
                val msg = e.message.orEmpty()
                if ((msg.contains("403") || msg.contains("404") || msg.contains("410")) && attempt >= 1)
                    throw IllegalStateException("MPD request rejected; signed URL may have expired: " + msg, e)
                if (attempt < RETRIES - 1) { pause(wait); wait *= 2 }
            } finally { active = null; c?.disconnect() }
        }
        throw IllegalStateException("MPD fetch failed after retries: " + last?.message, last)
    }

    private fun fetchFile(url: String, file: File) {
        var last: Exception? = null
        var wait = 1000L
        repeat(RETRIES) { attempt ->
            checkCancelled()
            file.delete()
            var c: HttpURLConnection? = null
            try {
                c = open(url); active = c
                c.inputStream.use { input -> FileOutputStream(file).use { input.copyTo(it, 64 * 1024) } }
                if (file.length() > 0L) return
                throw IllegalStateException("Empty segment response")
            } catch (e: Exception) {
                last = e
                val msg = e.message.orEmpty()
                if ((msg.contains("403") || msg.contains("404") || msg.contains("410")) && attempt >= 1)
                    throw IllegalStateException("Segment rejected; signed URL may have expired: " + msg, e)
                if (attempt < RETRIES - 1) {
                    log("Segment failed; retry " + (attempt + 2) + "/" + RETRIES + " in " + (wait / 1000) + "s: " + msg)
                    pause(wait); wait *= 2
                }
            } finally { active = null; c?.disconnect() }
        }
        throw IllegalStateException("Segment fetch failed after retries: " + last?.message, last)
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 30_000
        readTimeout = 90_000
        instanceFollowRedirects = true
        requestMethod = "GET"
        setRequestProperty("User-Agent", "Mozilla/5.0")
        setRequestProperty("Accept", "*/*")
    }

    private fun pause(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { checkCancelled() }
        checkCancelled()
    }
    private fun checkCancelled() { if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedException("Download cancelled.") }
    private fun duration(s: String): Double {
        val m = Regex("^P(?:(\\d+)D)?T?(?:(\\d+)H)?(?:(\\d+)M)?(?:([\\d.]+)S)?$").matchEntire(s.trim()) ?: return 0.0
        return (m.groupValues[1].toDoubleOrNull() ?: 0.0) * 86400 +
            (m.groupValues[2].toDoubleOrNull() ?: 0.0) * 3600 +
            (m.groupValues[3].toDoubleOrNull() ?: 0.0) * 60 +
            (m.groupValues[4].toDoubleOrNull() ?: 0.0)
    }
    private fun Element.child(tag: String): Element? = children(tag).firstOrNull()
    private fun Element.children(tag: String): List<Element> {
        val result = mutableListOf<Element>()
        for (i in 0 until childNodes.length) {
            val n = childNodes.item(i)
            if (n is Element && (n.localName ?: n.tagName.substringAfter(':')) == tag) result += n
        }
        return result
    }
    private fun Element.childText(tag: String) = child(tag)?.textContent?.trim().orEmpty()

    companion object { private const val RETRIES = 5; private const val MAX_SEGMENTS = 8000 }
}
