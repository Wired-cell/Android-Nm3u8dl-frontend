package app.nm3u8.frontend

import android.app.*
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class DownloadService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    @Volatile private var fetcher: DashFetcher? = null
    @Volatile private var processes = mutableListOf<Process>()
    @Volatile private var stopping = false
    private var wakeLock: PowerManager.WakeLock? = null
    private val logFile by lazy { File(filesDir, "download-session.log") }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Video downloads", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopping = true
            fetcher?.cancel()
            processes.forEach { it.destroy() }
            finish("Download stopped by user.", false)
            return START_NOT_STICKY
        }
        val url = intent?.getStringExtra(EXTRA_URL).orEmpty()
        val key = intent?.getStringExtra(EXTRA_KEY).orEmpty()
        val height = intent?.getIntExtra(EXTRA_HEIGHT, 240) ?: 240
        val parallel = (intent?.getIntExtra(EXTRA_PARALLEL, 4) ?: 4).coerceIn(1, 16)
        stopping = false
        logFile.appendText("\n--- DASH download session started / resumed ---\n")
        startForeground(NOTIFICATION_ID, notification("Starting video + audio download…", null, true))
        acquireWakeLock()
        worker.execute { runDownload(url, key, height, parallel) }
        return START_REDELIVER_INTENT
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "N_m3u8DL:Download").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
            log("CPU wake lock acquired; download can continue with screen off.")
        } catch (e: Exception) { log("Wake lock unavailable: ${e.message}") }
    }

    private fun runDownload(url: String, key: String, height: Int, parallel: Int) {
        try {
            require(url.startsWith("https://") || url.startsWith("http://")) { "Enter a valid MPD URL." }
            require(Regex("^[0-9a-fA-F]{32}:[0-9a-fA-F]{32}$").matches(key.trim())) { "Enter ClearKey as 32-hex-KID:32-hex-KEY." }
            val dir = applicationInfo.nativeLibraryDir
            val decryptor = File(dir, "libmp4decrypt.so")
            val muxer = File(dir, "libmp4mux.so")
            check(decryptor.canExecute()) { "Bento4 mp4decrypt is missing from this APK." }
            check(muxer.canExecute()) { "Bento4 mp4mux is missing from this APK." }
            val work = File(filesDir, "dash-video").apply { mkdirs() }
            log("Parallel segment downloads: $parallel")
            val task = DashFetcher(url, height, work, parallel,
                { line -> log(line); update(line, null, true) },
                { track, done, total, bytes ->
                    val pct = (done * 100 / total).coerceIn(0, 100)
                    val label = "$track $done/$total · ${String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)} · $pct%"
                    sendProgress(pct, label)
                    update(label, pct, true)
                })
            fetcher = task
            log("Fetching both video and audio DASH tracks…")
            val (encryptedVideo, encryptedAudio) = task.downloadEncrypted()
            check(!stopping) { "Download stopped." }
            val clearVideo = File(work, "video-clear.mp4").apply { delete() }
            val clearAudio = File(work, "audio-clear.mp4").apply { delete() }
            decrypt(decryptor, key, encryptedVideo, clearVideo, "video")
            check(!stopping) { "Download stopped." }
            decrypt(decryptor, key, encryptedAudio, clearAudio, "audio")
            check(!stopping) { "Download stopped." }
            val output = File(work, "video-with-audio.mp4").apply { delete() }
            runTool(listOf(muxer.absolutePath, "--track", clearVideo.absolutePath, "--track", clearAudio.absolutePath, output.absolutePath), work, "mp4mux")
            check(output.isFile && output.length() > 50_000L) { "mp4mux did not create a valid output file." }
            val uri = publish(output)
            finish("Video + audio decrypted and saved to Downloads/N_m3u8DL-RE. Media item: $uri", true)
        } catch (e: InterruptedException) {
            finish("Download stopped.", false)
        } catch (e: Exception) {
            logException("DOWNLOAD FAILURE", e)
            finish("Download failed: " + (e.message ?: e.javaClass.simpleName), false)
        } finally {
            fetcher = null
            processes.forEach { try { it.destroy() } catch (_: Exception) {} }
            processes.clear()
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        }
    }

    private fun decrypt(binary: File, key: String, input: File, output: File, label: String) {
        log("Decrypting $label track…")
        update("Decrypting $label…", null, true)
        runTool(listOf(binary.absolutePath, "--key", key.trim(), input.absolutePath, output.absolutePath),
            input.parentFile ?: filesDir, "mp4decrypt ($label)")
        check(output.isFile && output.length() > 10_000L) { "$label decryption produced no usable output." }
    }

    private fun runTool(command: List<String>, work: File, name: String) {
        val process = ProcessBuilder(command).directory(work).redirectErrorStream(true).start()
        processes.add(process)
        process.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { if (it.isNotBlank()) log("$name: " + it.take(500)) }
        }
        val code = process.waitFor()
        processes.remove(process)
        check(!stopping) { "Download stopped." }
        check(code == 0) { "$name failed (exit $code)." }
    }

    private fun publish(file: File): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "video-" + System.currentTimeMillis() + ".mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/N_m3u8DL-RE/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create Downloads entry.")
        try {
            contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: throw IllegalStateException("Could not write decrypted video.")
            contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) { contentResolver.delete(uri, null, null); throw e }
    }

    private fun redact(line: String): String {
        var safe = line.replace(
            Regex("(https?://[^\\s?#]+)\\?[^\\s#]+", RegexOption.IGNORE_CASE), "$1?[QUERY REDACTED]")
        safe = safe.replace(
            Regex("([?&](?:Signature|Policy|Key-Pair-Id|token|auth|jwt)=)[^&\\s]+", RegexOption.IGNORE_CASE), "$1[REDACTED]")
        return safe
    }

    private fun logException(label: String, error: Throwable) {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 8) {
            log("$label [cause $depth]: ${current.javaClass.name}: ${current.message ?: "no message"}")
            current.stackTrace.take(12).forEach { frame -> log("  at $frame") }
            current = current.cause
            depth++
        }
    }

    @Synchronized private fun log(line: String) {
        val safe = redact(line)
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        try { logFile.appendText("$stamp $safe\n") } catch (_: Exception) {}
        sendBroadcast(Intent(ACTION_LOG).setPackage(packageName).putExtra(EXTRA_LINE, safe))
    }
    private fun sendProgress(percent: Int, label: String) {
        sendBroadcast(Intent(ACTION_PROGRESS).setPackage(packageName).putExtra(EXTRA_PERCENT, percent).putExtra(EXTRA_LABEL, label))
    }
    private fun update(label: String, percent: Int?, ongoing: Boolean) {
        manager.notify(NOTIFICATION_ID, notification(label, percent, ongoing))
    }
    private fun notification(label: String, percent: Int?, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, DownloadService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        b.setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("DASH Video Downloader")
            .setContentText(label).setStyle(Notification.BigTextStyle().bigText(label)).setContentIntent(open)
            .setOngoing(ongoing).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_PROGRESS)
        if (ongoing) b.addAction(android.R.drawable.ic_media_pause, "Stop", stop)
        if (percent == null && ongoing) b.setProgress(0, 0, true) else if (percent != null) b.setProgress(100, percent, false)
        return b.build()
    }
    private fun finish(message: String, success: Boolean) {
        log(message)
        sendBroadcast(Intent(ACTION_FINISHED).setPackage(packageName).putExtra(EXTRA_LINE, message))
        update(message, if (success) 100 else null, false)
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_DETACH) else { @Suppress("DEPRECATION") stopForeground(false) }
        stopSelf()
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        fetcher?.cancel()
        processes.forEach { it.destroy() }
        wakeLock?.let { if (it.isHeld) it.release() }
        worker.shutdownNow()
        super.onDestroy()
    }
    companion object {
        const val ACTION_STOP = "app.nm3u8.frontend.STOP"
        const val ACTION_LOG = "app.nm3u8.frontend.LOG"
        const val ACTION_PROGRESS = "app.nm3u8.frontend.PROGRESS"
        const val ACTION_FINISHED = "app.nm3u8.frontend.FINISHED"
        const val EXTRA_URL = "url"; const val EXTRA_KEY = "key"; const val EXTRA_HEIGHT = "height"
        const val EXTRA_PARALLEL = "parallel"; const val EXTRA_LINE = "line"; const val EXTRA_PERCENT = "percent"; const val EXTRA_LABEL = "label"
        private const val CHANNEL = "dash_video_downloads"; private const val NOTIFICATION_ID = 4102
    }
}