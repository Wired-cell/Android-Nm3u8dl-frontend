package app.nm3u8.frontend

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.*
import java.io.File

/** Small UI for the native DASH fetch -> Bento4 decrypt pipeline. */
class MainActivity : Activity() {
    private lateinit var urlField: EditText
    private lateinit var keyField: EditText
    private lateinit var quality: Spinner
    private lateinit var parallelField: EditText
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var progress: ProgressBar
    private lateinit var progressText: TextView
    private var receiverRegistered = false
    private val bg = 0xFF282A36.toInt()
    private val panel = 0xFF44475A.toInt()
    private val fg = 0xFFF8F8F2.toInt()
    private val purple = 0xFFBD93F9.toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        buildUi()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4101)
        }
        val decryptor = File(applicationInfo.nativeLibraryDir, "libmp4decrypt.so")
        val muxer = File(applicationInfo.nativeLibraryDir, "libmp4mux.so")
        start.isEnabled = decryptor.canExecute() && muxer.canExecute()
        appendLog(if (start.isEnabled) "Bento4 mp4decrypt and mp4mux ready." else "Bento4 tools missing. Install a successful APK build.")
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                DownloadService.ACTION_LOG -> intent.getStringExtra(DownloadService.EXTRA_LINE)?.let { appendLog(it) }
                DownloadService.ACTION_PROGRESS -> {
                    val pct = intent.getIntExtra(DownloadService.EXTRA_PERCENT, 0)
                    progress.isIndeterminate = false
                    progress.progress = pct
                    progressText.text = intent.getStringExtra(DownloadService.EXTRA_LABEL).orEmpty()
                }
                DownloadService.ACTION_FINISHED -> {
                    appendLog(intent.getStringExtra(DownloadService.EXTRA_LINE).orEmpty())
                    start.isEnabled = true
                    stop.isEnabled = false
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(DownloadService.ACTION_LOG)
            addAction(DownloadService.ACTION_PROGRESS)
            addAction(DownloadService.ACTION_FINISHED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, filter)
        receiverRegistered = true
        // Refresh from disk whenever the activity returns from the background; broadcasts
        // sent while the UI was stopped are therefore not lost from the visible session log.
        runCatching {
            val saved = File(filesDir, "download-session.log")
            if (saved.exists()) {
                logView.text = saved.readText().takeLast(60_000)
                logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }
    }

    override fun onStop() {
        if (receiverRegistered) { unregisterReceiver(receiver); receiverRegistered = false }
        super.onStop()
    }

    private fun buildUi() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(14))
            setBackgroundColor(bg)
        }
        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        body.addView(TextView(this).apply {
            text = "DASH Video Downloader"
            textSize = 25f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
        })
        body.addView(TextView(this).apply {
            text = "DASH VIDEO + AUDIO → DECRYPT → MP4"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(purple)
            setPadding(0, dp(4), 0, dp(14))
        })
        urlField = field(body, "Signed MPD URL", "https://…/manifest.mpd")
        keyField = field(body, "ClearKey (KID:KEY)", "32 hex characters : 32 hex characters").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        body.addView(TextView(this).apply {
            text = "Maximum video height"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            setPadding(0, dp(12), 0, dp(5))
        })
        quality = Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("240p", "360p", "480p", "720p", "1080p", "Best available")).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
        }
        body.addView(quality, LinearLayout.LayoutParams(-1, dp(48)))
        body.addView(TextView(this).apply {
            text = "Downloads video and audio, decrypts both tracks, and combines them into a single MP4."
            textSize = 12f
            setTextColor(0xFFBFBFBF.toInt())
            setPadding(0, dp(8), 0, dp(14))
        })
        parallelField = field(body, "Parallel segment downloads (1-16)", "4").apply {
            setText("4")
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        body.addView(TextView(this).apply {
            text = "Downloads selected video and best-bitrate audio tracks, decrypts both, then muxes them into one MP4."
            textSize = 12f
            setTextColor(0xFFBFBFBF.toInt())
            setPadding(0, dp(8), 0, dp(14))
        })
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        start = Button(this).apply { text = "Start"; setOnClickListener { begin() } }
        stop = Button(this).apply {
            text = "Stop"
            isEnabled = false
            setOnClickListener { startService(Intent(this@MainActivity, DownloadService::class.java).setAction(DownloadService.ACTION_STOP)) }
        }
        buttons.addView(start, LinearLayout.LayoutParams(0, dp(50), 1f))
        buttons.addView(stop, LinearLayout.LayoutParams(0, dp(50), 1f).apply { leftMargin = dp(10) })
        body.addView(buttons)
        body.addView(TextView(this).apply {
            text = "PROGRESS"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(purple)
            setPadding(0, dp(18), 0, dp(6))
        })
        progressText = TextView(this).apply { text = "Waiting"; textSize = 12f; setTextColor(fg) }
        body.addView(progressText)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = false
        }
        body.addView(progress, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(6); bottomMargin = dp(12) })
        body.addView(TextView(this).apply {
            text = "LOG (scrollable)"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(purple)
            setPadding(0, dp(6), 0, dp(6))
        })
        logView = TextView(this).apply {
            text = "Ready."
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(fg)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(0xFF191A21.toInt())
            setTextIsSelectable(true)
        }
        logScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(logView)
            setBackgroundColor(0xFF191A21.toInt())
        }
        body.addView(logScroll, LinearLayout.LayoutParams(-1, dp(280)))
        body.addView(Button(this).apply {
            text = "Copy full session logs"
            setOnClickListener {
                val saved = runCatching { File(filesDir, "download-session.log").readText() }.getOrDefault(logView.text.toString())
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Download logs", saved))
                Toast.makeText(this@MainActivity, "Session logs copied", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(-1, dp(48)))
        setContentView(page)
        runCatching {
            val saved = File(filesDir, "download-session.log")
            if (saved.exists()) {
                logView.text = saved.readText().takeLast(60_000)
                logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }
    }

    private fun field(parent: LinearLayout, label: String, hintText: String): EditText {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            setPadding(0, dp(8), 0, dp(5))
        })
        val edit = EditText(this).apply {
            textSize = 13f
            setTextColor(fg)
            setHintTextColor(0xFF9A9AAA.toInt())
            hint = hintText
            setSingleLine(true)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(panel)
        }
        parent.addView(edit, LinearLayout.LayoutParams(-1, dp(54)))
        return edit
    }

    private fun begin() {
        val url = urlField.text.toString().trim()
        val key = keyField.text.toString().trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            appendLog("Enter a valid HTTP(S) MPD URL.")
            return
        }
        if (!Regex("^[0-9a-fA-F]{32}:[0-9a-fA-F]{32}$").matches(key)) {
            appendLog("ClearKey must be 32 hex KID characters, a colon, then 32 hex KEY characters.")
            return
        }
        val heights = listOf(240, 360, 480, 720, 1080, Int.MAX_VALUE)
        val height = heights[quality.selectedItemPosition.coerceIn(0, heights.lastIndex)]
        val parallel = parallelField.text.toString().toIntOrNull()
        if (parallel == null || parallel !in 1..16) {
            appendLog("Parallel downloads must be a number from 1 to 16.")
            return
        }
        val intent = Intent(this, DownloadService::class.java)
            .putExtra(DownloadService.EXTRA_URL, url)
            .putExtra(DownloadService.EXTRA_KEY, key)
            .putExtra(DownloadService.EXTRA_HEIGHT, height)
            .putExtra(DownloadService.EXTRA_PARALLEL, parallel)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        start.isEnabled = false
        stop.isEnabled = true
        progress.progress = 0
        progressText.text = "Starting…"
        appendLog("Starting video + audio DASH download with $parallel parallel requests…")
    }

    private fun appendLog(line: String) {
        val clean = line.replace(Regex("([?&](?:Signature|Policy|Key-Pair-Id)=)[^&\\s]+", RegexOption.IGNORE_CASE), "$1[REDACTED]")
        val wasAtBottom = logScroll.childCount == 0 ||
            (logScroll.getChildAt(0).bottom - (logScroll.height + logScroll.scrollY) < dp(24))
        logView.append("\n" + clean)
        if (logView.text.length > 60_000) logView.text = logView.text.takeLast(45_000)
        if (wasAtBottom) logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}