package app.nm3u8.frontend

import android.app.*
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.MediaStore
import java.io.File
import java.util.concurrent.Executors

class DownloadService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    @Volatile private var fetcher: DashFetcher? = null
    @Volatile private var decryptProcess: Process? = null
    @Volatile private var stopping = false

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Video downloads", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopping = true
            fetcher?.cancel()
            decryptProcess?.destroy()
            worker.shutdownNow()
            finish("Download stopped.", false)
            return START_NOT_STICKY
        }
        val url = intent?.getStringExtra(EXTRA_URL).orEmpty()
        val key = intent?.getStringExtra(EXTRA_KEY).orEmpty()
        val height = intent?.getIntExtra(EXTRA_HEIGHT, 240) ?: 240
        stopping = false
        startForeground(NOTIFICATION_ID, notification("Starting video download…", null, true))
        worker.execute { runDownload(url, key, height) }
        return START_NOT_STICKY
    }

    private fun runDownload(url: String, key: String, height: Int) {
        try {
            require(url.startsWith("https://") || url.startsWith("http://")) { "Enter a valid MPD URL." }
            require(Regex("^[0-9a-fA-F]{32}:[0-9a-fA-F]{32}$").matches(key.trim())) {
                "Enter ClearKey as 32-hex-KID:32-hex-KEY."
            }
            val decryptor = File(applicationInfo.nativeLibraryDir, "libmp4decrypt.so")
            check(decryptor.canExecute()) { "Bento4 mp4decrypt is missing from this APK." }
            val work = File(filesDir, "dash-video").apply { mkdirs() }
            val task = DashFetcher(url, height, work,
                { line -> log(line); update(line, null, true) },
                { done, total, bytes ->
                    val pct = (done * 100 / total).coerceIn(0, 100)
                    val label = "Video $done/$total · " + String.format("%.1f MB", bytes / 1_000_000.0) + " · $pct%"
                    sendProgress(pct, label)
                    update(label, pct, true)
                })
            fetcher = task
            log("Video-only DASH download started. Audio and frame extraction are disabled.")
            val encrypted = task.downloadEncrypted()
            check(!stopping) { "Download stopped." }
            update("Decrypting video with Bento4…", null, true)
            log("Decrypting downloaded MP4 with Bento4 mp4decrypt…")
            val clear = File(work, "video-clear.mp4").apply { delete() }
            val process = ProcessBuilder(decryptor.absolutePath, "--key", key.trim(), encrypted.absolutePath, clear.absolutePath)
                .directory(work).redirectErrorStream(true).start()
            decryptProcess = process
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { if (it.isNotBlank()) log("mp4decrypt: " + it.take(300)) }
            }
            val code = process.waitFor()
            decryptProcess = null
            check(!stopping) { "Download stopped." }
            check(code == 0 && clear.isFile && clear.length() > 50_000L) {
                "mp4decrypt failed (exit $code); no video was published."
            }
            val uri = publish(clear)
            finish("Video decrypted and saved to Downloads/N_m3u8DL-RE. Media item: $uri", true)
        } catch (e: InterruptedException) {
            finish("Download stopped.", false)
        } catch (e: Exception) {
            finish("Download failed: " + (e.message ?: e.javaClass.simpleName), false)
        } finally {
            fetcher = null
            decryptProcess = null
        }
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
            contentResolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
            return uri
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    private fun log(line: String) {
        sendBroadcast(Intent(ACTION_LOG).setPackage(packageName).putExtra(EXTRA_LINE, line))
    }
    private fun sendProgress(percent: Int, label: String) {
        sendBroadcast(Intent(ACTION_PROGRESS).setPackage(packageName)
            .putExtra(EXTRA_PERCENT, percent).putExtra(EXTRA_LABEL, label))
    }
    private fun update(label: String, percent: Int?, ongoing: Boolean) {
        manager.notify(NOTIFICATION_ID, notification(label, percent, ongoing))
    }
    private fun notification(label: String, percent: Int?, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, DownloadService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        b.setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("DASH Video Downloader").setContentText(label)
            .setStyle(Notification.BigTextStyle().bigText(label)).setContentIntent(open)
            .setOngoing(ongoing).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_PROGRESS)
        if (ongoing) b.addAction(android.R.drawable.ic_media_pause, "Stop", stop)
        if (percent == null && ongoing) b.setProgress(0, 0, true)
        else if (percent != null) b.setProgress(100, percent, false)
        return b.build()
    }
    private fun finish(message: String, success: Boolean) {
        log(message)
        sendBroadcast(Intent(ACTION_FINISHED).setPackage(packageName).putExtra(EXTRA_LINE, message))
        update(message, if (success) 100 else null, false)
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_DETACH)
        else { @Suppress("DEPRECATION") stopForeground(false) }
        stopSelf()
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        fetcher?.cancel()
        decryptProcess?.destroy()
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "app.nm3u8.frontend.STOP"
        const val ACTION_LOG = "app.nm3u8.frontend.LOG"
        const val ACTION_PROGRESS = "app.nm3u8.frontend.PROGRESS"
        const val ACTION_FINISHED = "app.nm3u8.frontend.FINISHED"
        const val EXTRA_URL = "url"
        const val EXTRA_KEY = "key"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_LINE = "line"
        const val EXTRA_PERCENT = "percent"
        const val EXTRA_LABEL = "label"
        private const val CHANNEL = "dash_video_downloads"
        private const val NOTIFICATION_ID = 4102
    }
}