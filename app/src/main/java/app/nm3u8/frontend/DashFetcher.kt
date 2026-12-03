package app.nm3u8.frontend

import org.w3c.dom.Element
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil

/** DASH downloader: one video and one audio representation, ordered assembly, bounded parallel HTTP. */
class DashFetcher(
    private val mpdUrl: String,
    private val maxHeight: Int,
    private val workDir: File,
    private val parallelism: Int,
    private val log: (String) -> Unit,
    private val progress: (String, Int, Int, Long) -> Unit
) {
    @Volatile private var cancelled = false
    private val active = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    private val query = URI(mpdUrl).rawQuery.orEmpty()
    data class Segment(val url: String)
    data class Rep(val base: String, val node: Element, val adaptation: Element, val height: Int, val bandwidth: Long)
    data class Track(val name: String, val initialization: Segment?, val segments: List<Segment>, val height: Int, val bandwidth: Long)

    fun cancel() { cancelled = true; active.forEach { it.disconnect() } }

    fun downloadEncrypted(): Pair<File, File> {
        workDir.mkdirs()
        val tracks = resolve(mpdUrl, 0)
        val video = tracks.firstOrNull { it.name == "Video" } ?: error("No video track found.")
        val audio = tracks.firstOrNull { it.name == "Audio" } ?: error("No audio track found in MPD.")
        log("Selected video ${video.height}p (${video.bandwidth / 1000} Kbps), audio ${audio.bandwidth / 1000} Kbps.")
        logPlan(video)
        logPlan(audio)
        val v = downloadTrack(video, File(workDir, "encrypted-video.mp4"))
        val a = downloadTrack(audio, File(workDir, "encrypted-audio.mp4"))
        return v to a
    }

    private fun logPlan(track: Track) {
        log("PLAN ${track.name.uppercase(Locale.US)} representation: height=${track.height} bandwidth=${track.bandwidth}")
        track.initialization?.let { log("PLAN ${track.name.uppercase(Locale.US)} INITIALIZATION: ${safePath(it.url)}") }
        log("PLAN ${track.name.uppercase(Locale.US)} media segments: ${track.segments.size}")
        track.segments.forEachIndexed { index, segment ->
            log("PLAN ${track.name.uppercase(Locale.US)} SEGMENT ${index + 1}/${track.segments.size}: ${safePath(segment.url)}")
        }
    }

    private fun downloadTrack(track: Track, output: File): File {
        output.delete()
        val initFile = track.initialization?.let { init ->
            val file = File(workDir, "${track.name.lowercase(Locale.US)}-init.part")
            fetchFile(init.url, file, "${track.name} initialization")
            file
        }
        val pool = Executors.newFixedThreadPool(parallelism)
        val completion = ExecutorCompletionService<Pair<Int, File>>(pool)
        val parts = track.segments.mapIndexed { index, segment ->
            completion.submit(Callable {
                checkCancelled()
                val part = File(workDir, "${track.name.lowercase(Locale.US)}-${index.toString().padStart(5, '0')}.part")
                try {
                    fetchFile(segment.url, part, "${track.name} segment ${index + 1}/${track.segments.size}")
                } catch (e: Exception) {
                    throw IllegalStateException("${track.name} segment ${index + 1}/${track.segments.size} failed at ${safePath(segment.url)}: ${e.message ?: e.javaClass.simpleName}", e)
                }
                index to part
            })
        }
        var bytes = 0L
        try {
            // Consume completed requests as they finish so the UI receives live progress.
            // Keep the files indexed so final assembly remains in manifest order.
            val completed = arrayOfNulls<File>(parts.size)
            val failures = mutableListOf<String>()
            var finished = 0
            repeat(parts.size) {
                checkCancelled()
                val future = completion.take()
                try {
                    val (index, part) = future.get()
                    completed[index] = part
                    finished++
                    bytes += part.length()
                    progress(track.name, finished, track.segments.size, bytes)
                    if (finished == 1 || finished % 25 == 0 || finished == track.segments.size)
                        log("${track.name}: ${finished}/${track.segments.size} segments downloaded · ${String.format(Locale.US, "%.2f MB", bytes / 1_000_000.0)}")
                } catch (e: java.util.concurrent.ExecutionException) {
                    if (cancelled) throw InterruptedException("Download stopped by user.")
                    val cause = e.cause ?: e
                    failures += "segment request: ${cause.javaClass.simpleName}: ${cause.message ?: "no details"}"
                    log("A segment exhausted retries: ${cause.javaClass.simpleName}: ${cause.message ?: "no details"}; remaining workers will continue.")
                }
            }
            if (failures.isNotEmpty()) {
                throw IllegalStateException("${failures.size} segment(s) failed after retries. First failure: ${failures.first()}")
            }
            FileOutputStream(output).use { out ->
                initFile?.let { init -> init.inputStream().use { it.copyTo(out) }; init.delete() }
                completed.forEachIndexed { i, partOrNull ->
                    checkCancelled()
                    val part = partOrNull ?: error("Segment $i completed without an output file.")
                    part.inputStream().use { it.copyTo(out) }
                    part.delete()
                }
            }
        } catch (e: Exception) {
            // Only an explicit user/service cancellation interrupts the whole pool.
            if (e is InterruptedException || cancelled) {
                parts.forEach { it.cancel(true) }
                active.forEach { it.disconnect() }
            }
            output.delete()
            throw e
        } finally {
            pool.shutdownNow()
        }
        if (bytes < 10_000L) error("${track.name} output suspiciously small: $bytes bytes.")
        log("${track.name} encrypted track assembled: $bytes bytes")
        return output
    }

    private fun resolve(url: String, depth: Int): List<Track> {
        checkCancelled()
        if (depth > 2) error("Too many nested MPD manifests.")
        log(if (depth == 0) "Fetching MPD…" else "Fetching nested MPD…")
        val bytes = fetchBytes(url)
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val root = factory.newDocumentBuilder().parse(bytes.inputStream()).documentElement
        val duration = duration(root.getAttribute("mediaPresentationDuration"))
        val reps = mutableListOf<Triple<String, Rep, String>>()
        for (period in root.children("Period")) {
            val periodBase = resolveUrl(URI(url).resolve(".").toString(), period.childText("BaseURL"))
            for (adaptation in period.children("AdaptationSet")) {
                val type = (adaptation.getAttribute("contentType") + " " + adaptation.getAttribute("mimeType")).lowercase(Locale.US)
                val adaptationBase = resolveUrl(periodBase, adaptation.childText("BaseURL"))
                for (rep in adaptation.children("Representation")) {
                    val mime = (rep.getAttribute("mimeType") + " " + type).lowercase(Locale.US)
                    val kind = when {
                        mime.contains("video") || rep.hasAttribute("height") -> "Video"
                        mime.contains("audio") -> "Audio"
                        else -> continue
                    }
                    val h = rep.getAttribute("height").toIntOrNull() ?: 0
                    val base = resolveUrl(adaptationBase, rep.childText("BaseURL"))
                    reps += Triple(kind, Rep(base, rep, adaptation, h, rep.getAttribute("bandwidth").toLongOrNull() ?: 0L), mime)
                }
            }
        }
        if (reps.isEmpty()) error("No audio/video representations found in MPD.")
        val chosen = mutableListOf<Track>()
        for (kind in listOf("Video", "Audio")) {
            val candidates = reps.filter { it.first == kind }
            if (candidates.isEmpty()) { if (kind == "Audio") error("No audio representation found in MPD.") else continue }
            val selected = if (kind == "Video") {
                val allowed = candidates.filter { it.second.height in 1..maxHeight }
                (allowed.ifEmpty { candidates }).maxWithOrNull(compareBy<Triple<String, Rep, String>> { it.second.height }.thenBy { it.second.bandwidth })!!
            } else candidates.maxByOrNull { it.second.bandwidth }!!
            chosen += buildTrack(kind, selected.second, duration)
        }
        return chosen
    }

    private fun buildTrack(kind: String, selected: Rep, duration: Double): Track {
        val own = selected.node.child("SegmentTemplate")
        val parent = selected.adaptation.child("SegmentTemplate")
        val template = own ?: parent
        if (template == null) {
            if (selected.base.substringBefore('?').endsWith(".mpd", true)) {
                val nested = resolve(selected.base, 1)
                return nested.first { it.name == kind }
            }
            return Track(kind, null, listOf(Segment(selected.base)), selected.height, selected.bandwidth)
        }
        fun attr(name: String, default: String = ""): String =
            own?.getAttribute(name)?.takeIf { it.isNotBlank() } ?: parent?.getAttribute(name)?.takeIf { it.isNotBlank() } ?: default
        val media = attr("media")
        if (media.isBlank()) error("$kind SegmentTemplate has no media attribute.")
        val init = attr("initialization")
        val id = selected.node.getAttribute("id")
        val bw = selected.bandwidth.toString()
        val scale = attr("timescale", "1").toLongOrNull()?.coerceAtLeast(1L) ?: 1L
        val first = attr("startNumber", "1").toLongOrNull() ?: 1L
        val timeline = own?.child("SegmentTimeline") ?: parent?.child("SegmentTimeline")
        val pairs = mutableListOf<Pair<Long, Long>>()
        if (timeline != null) {
            val entries = timeline.children("S")
            var time = 0L
            var number = first
            entries.forEachIndexed { index, entry ->
                if (entry.hasAttribute("t")) time = entry.getAttribute("t").toLong()
                val d = entry.getAttribute("d").toLongOrNull() ?: error("SegmentTimeline S has no d.")
                val repeat = entry.getAttribute("r").toIntOrNull() ?: 0
                val count = if (repeat >= 0) repeat + 1 else {
                    val next = entries.getOrNull(index + 1)?.getAttribute("t")?.toLongOrNull()
                    val end = next ?: (duration * scale).toLong()
                    if (end <= time || d <= 0) 1 else ceil((end - time).toDouble() / d).toInt()
                }
                repeat(count.coerceAtMost(MAX_SEGMENTS)) {
                    pairs += number++ to time
                    time += d
                    if (pairs.size > MAX_SEGMENTS) error("Manifest exceeds $MAX_SEGMENTS segments.")
                }
            }
        } else {
            val d = attr("duration").toLongOrNull() ?: error("No SegmentTimeline or duration.")
            if (duration <= 0.0 || d <= 0) error("MPD duration or segment duration missing.")
            val count = ceil(duration * scale / d).toInt()
            if (count > MAX_SEGMENTS) error("Manifest exceeds $MAX_SEGMENTS segments.")
            repeat(count) { i -> pairs += (first + i) to (i.toLong() * d) }
        }
        val initialization = if (init.isNotBlank()) Segment(resolveUrl(selected.base, replaceTemplate(init, id, bw, null, null))) else null
        val result = ArrayList<Segment>(pairs.size)
        pairs.forEach { (number, time) ->
            val path = replaceTemplate(media, id, bw, number, time)
            if (path.contains('$')) error("Unresolved DASH template placeholder: $path")
            result += Segment(resolveUrl(selected.base, path))
        }
        return Track(kind, initialization, result, selected.height, selected.bandwidth)
    }

    private fun replaceTemplate(value: String, id: String, bw: String, number: Long?, time: Long?): String {
        val dollar = 36.toChar().toString()
        var out = value.replace(dollar + "RepresentationID" + dollar, id).replace(dollar + "Bandwidth" + dollar, bw)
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
            try { c = open(url); return c.inputStream.use { it.readBytes() } }
            catch (e: Exception) {
                last = e
                if (e.message.orEmpty().contains(Regex("403|404|410")) && attempt >= 1) throw IllegalStateException("MPD rejected; signed URL may have expired: ${e.message}", e)
                if (attempt < RETRIES - 1) { pause(wait); wait *= 2 }
            } finally { c?.disconnect() }
        }
        throw IllegalStateException("MPD fetch failed after retries: ${last?.message}", last)
    }
    private class HttpStatusException(val status: Int, message: String) : java.io.IOException(message)

    private fun fetchFile(url: String, file: File, label: String) {
        var last: Exception? = null
        var wait = 1000L
        repeat(RETRIES) { attempt ->
            checkCancelled()
            file.delete()
            var c: HttpURLConnection? = null
            try {
                log("REQUEST $label: GET ${safePath(url)} (attempt ${attempt + 1}/$RETRIES)")
                c = open(url)
                active.add(c)
                val status = c.responseCode
                val contentType = c.contentType ?: "unknown"
                val declaredBytes = c.contentLengthLong
                if (status !in 200..299) {
                    log("HTTP ERROR $label: status=$status message=${c.responseMessage ?: "request rejected"} content-type=$contentType declared-bytes=$declaredBytes path=${safePath(url)}")
                    throw HttpStatusException(status, "HTTP $status ${c.responseMessage ?: "request rejected"}; content-type=$contentType; path=${safePath(url)}")
                }
                var received = 0L
                c.inputStream.use { input -> FileOutputStream(file).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkCancelled()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        received += n
                    }
                } }
                if (received > 0L) {
                    log("HTTP OK $label: status=$status content-type=$contentType bytes=$received declared-bytes=$declaredBytes path=${safePath(url)}")
                    return
                }
                throw java.io.IOException("Empty response; HTTP $status content-type=$contentType path=${safePath(url)}")
            } catch (e: InterruptedException) {
                file.delete()
                Thread.currentThread().interrupt()
                throw e
            } catch (e: Exception) {
                file.delete()
                if (cancelled || Thread.currentThread().isInterrupted) {
                    Thread.currentThread().interrupt()
                    throw InterruptedException("Segment request interrupted")
                }
                last = e
                val permanentHttp = e is HttpStatusException && e.status in 400..499 && e.status != 408 && e.status != 429
                val reason = "${e.javaClass.simpleName}: ${e.message ?: "no details"}"
                if (permanentHttp) {
                    log("NOT RETRYING $label: $reason")
                    throw e
                }
                if (attempt < RETRIES - 1) {
                    log("RETRY $label ${attempt + 1}/${RETRIES - 1} in ${wait / 1000}s: $reason")
                    pause(wait)
                    wait = (wait * 2).coerceAtMost(16_000L)
                } else {
                    log("FAILED $label after $RETRIES attempts: $reason")
                }
            } finally { c?.let { active.remove(it); it.disconnect() } }
        }
        throw IllegalStateException("$label failed after $RETRIES attempts: ${last?.javaClass?.simpleName}: ${last?.message ?: "no details"}", last)
    }

    private fun safePath(value: String): String = try {
        val u = URI(value)
        "${u.scheme}://${u.host}${u.rawPath.orEmpty()}"
    } catch (_: Exception) { "[URL path unavailable]" }
    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 30_000; readTimeout = 90_000; instanceFollowRedirects = true
        requestMethod = "GET"; setRequestProperty("User-Agent", "Mozilla/5.0"); setRequestProperty("Accept", "*/*")
    }
    private fun pause(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) { checkCancelled() }; checkCancelled() }
    private fun checkCancelled() { if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedException("Download cancelled.") }
    private fun duration(s: String): Double {
        val m = Regex("^P(?:(\\d+)D)?T?(?:(\\d+)H)?(?:(\\d+)M)?(?:([\\d.]+)S)?$").matchEntire(s.trim()) ?: return 0.0
        return (m.groupValues[1].toDoubleOrNull() ?: 0.0) * 86400 + (m.groupValues[2].toDoubleOrNull() ?: 0.0) * 3600 +
            (m.groupValues[3].toDoubleOrNull() ?: 0.0) * 60 + (m.groupValues[4].toDoubleOrNull() ?: 0.0)
    }
    private fun Element.child(tag: String): Element? = children(tag).firstOrNull()
    private fun Element.children(tag: String): List<Element> {
        val out = mutableListOf<Element>()
        for (i in 0 until childNodes.length) { val n = childNodes.item(i); if (n is Element && (n.localName ?: n.tagName.substringAfter(':')) == tag) out += n }
        return out
    }
    private fun Element.childText(tag: String) = child(tag)?.textContent?.trim().orEmpty()
    companion object { private const val RETRIES = 5; private const val MAX_SEGMENTS = 8000 }
}