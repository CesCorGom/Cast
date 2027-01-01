package cr.casttodo.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import cr.casttodo.app.core.AudioStream
import cr.casttodo.app.core.MediaTypes
import org.json.JSONArray

class MainActivity : AppCompatActivity(), CastPlayer.Ui {
    private val player get() = (application as App).player
    private val main = Handler(Looper.getMainLooper())

    private lateinit var web: WebView
    private lateinit var address: EditText
    private lateinit var cast: MediaRouteButton
    private lateinit var found: ExtendedFloatingActionButton
    private lateinit var panel: View
    private lateinit var seek: SeekBar
    private var dragging = false

    private class Found(val url: String, val referer: String?)
    /** Videos detectados en la página actual. */
    private val videos = LinkedHashMap<String, Found>()

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) player.openFile(uri)
    }
    private val pickSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) toast(if (player.setSubtitle(uri)) R.string.subtitle_ok else R.string.subtitle_bad)
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val tick = object : Runnable {
        override fun run() {
            refreshTime()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }
        web = findViewById(R.id.web)
        address = findViewById(R.id.address)
        cast = findViewById(R.id.cast)
        found = findViewById(R.id.found)
        panel = findViewById(R.id.panel)
        seek = findViewById(R.id.seek)

        CastButtonFactory.setUpMediaRouteButton(applicationContext, cast)
        setUpWeb()
        setUpPlayer()
        findViewById<View>(R.id.more).setOnClickListener { showMenu(it) }
        found.setOnClickListener { showFound() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else moveTaskToBack(true)
            }
        })
        if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)

        web.loadUrl(HOME)
        if (savedInstanceState == null) main.post { handle(intent) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        main.post { handle(intent) } // después de onStart, para poder mostrar diálogos
    }

    private fun handle(i: Intent) {
        when (i.action) {
            Intent.ACTION_VIEW -> i.data?.let { player.openFile(it) }
            Intent.ACTION_SEND -> {
                val file = IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
                val link = i.getStringExtra(Intent.EXTRA_TEXT)?.let { Regex("https?://\\S+").find(it)?.value }
                if (file != null) player.openFile(file)
                else if (link != null) go(link)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        player.ui = this
        onChanged()
        main.post(tick)
    }

    override fun onStop() {
        main.removeCallbacks(tick)
        player.ui = null
        super.onStop()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    // ---------- Navegador ----------

    @SuppressLint("SetJavaScriptEnabled") // es un navegador: los sitios lo necesitan
    private fun setUpWeb() {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = userAgentString.replace("; wv", "")
            player.userAgent = userAgentString
        }
        val bar = findViewById<LinearProgressIndicator>(R.id.progress)
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                bar.isVisible = p < 100
                bar.progress = p
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, icon: android.graphics.Bitmap?) {
                synchronized(videos) { videos.clear() }
                refreshFound()
                if (!address.hasFocus()) address.setText(url)
            }

            override fun shouldOverrideUrlLoading(view: WebView, r: WebResourceRequest): Boolean {
                // Bloquea enlaces que intentan abrir otras apps (intent:, market:), típicos de anuncios.
                val scheme = r.url.scheme
                return scheme != "http" && scheme != "https"
            }

            // Se llama fuera del hilo principal por cada pedido de la página.
            override fun shouldInterceptRequest(view: WebView, r: WebResourceRequest): WebResourceResponse? {
                val url = r.url.toString()
                if (MediaTypes.isVideo(url)) addVideo(url, r.requestHeaders["Referer"])
                return null
            }
        }
        address.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO) { go(address.text.toString()); true } else false
        }
    }

    private fun go(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            ' ' !in t && '.' in t -> "https://$t"
            else -> HOME + "?q=" + Uri.encode(t)
        }
        address.clearFocus()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(address.windowToken, 0)
        // Un enlace directo a un video se envía sin abrir la página.
        if (MediaTypes.isVideo(url)) player.openWeb(url, null, url.substringBefore('?').substringAfterLast('/'))
        else web.loadUrl(url)
    }

    private fun addVideo(url: String, referer: String?) {
        synchronized(videos) { videos.putIfAbsent(url, Found(url, referer)) }
        main.post { refreshFound() }
    }

    private fun refreshFound() {
        val n = synchronized(videos) { videos.size }
        found.text = if (n == 0) getString(R.string.find_videos) else resources.getQuantityString(R.plurals.videos, n, n)
    }

    private fun showFound() {
        val page = web.url
        // También busca etiquetas <video> cuya dirección no tiene una extensión conocida.
        web.evaluateJavascript(FIND_VIDEOS) { json ->
            try {
                val a = JSONArray(json)
                for (i in 0 until a.length()) {
                    val u = a.getString(i)
                    if (u.startsWith("http")) synchronized(videos) { videos.putIfAbsent(u, Found(u, page)) }
                }
            } catch (_: Exception) {
            }
            refreshFound()
            val list = synchronized(videos) { videos.values.toList() }
            if (list.isEmpty()) {
                MaterialAlertDialogBuilder(this).setTitle(R.string.no_videos)
                    .setMessage(R.string.no_videos_help).setPositiveButton(android.R.string.ok, null).show()
                return@evaluateJavascript
            }
            val names = list.map { f ->
                val u = Uri.parse(f.url)
                val type = MediaTypes.extension(f.url).uppercase().ifEmpty { "VIDEO" }
                "$type · ${u.lastPathSegment?.take(50).orEmpty()}\n${u.host.orEmpty()}"
            }.toTypedArray()
            MaterialAlertDialogBuilder(this).setTitle(R.string.choose_video)
                .setItems(names) { _, i -> player.openWeb(list[i].url, list[i].referer ?: page, web.title.orEmpty()) }
                .show()
        }
    }

    // ---------- Menú ----------

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menuInflater.inflate(R.menu.main, menu)
            menu.findItem(R.id.hevc).isChecked = player.tv.hevc
            menu.findItem(R.id.av1).isChecked = player.tv.av1
            menu.findItem(R.id.convert).isEnabled = player.active
            menu.findItem(R.id.subtitle).isEnabled = player.active
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.file -> pickVideo.launch(arrayOf("video/*", "audio/*", "application/octet-stream"))
                    R.id.subtitle -> pickSubtitle.launch(arrayOf("*/*"))
                    R.id.reload -> web.reload()
                    R.id.convert -> player.forceConversion()
                    R.id.hevc -> player.tv = player.tv.copy(hevc = !item.isChecked)
                    R.id.av1 -> player.tv = player.tv.copy(av1 = !item.isChecked)
                }
                true
            }
        }.show()
    }

    // ---------- Reproductor ----------

    private fun setUpPlayer() {
        findViewById<View>(R.id.play).setOnClickListener { player.togglePlay() }
        findViewById<View>(R.id.stop).setOnClickListener { player.stop() }
        findViewById<View>(R.id.back10).setOnClickListener { player.seekTo((player.positionSec - 10).coerceAtLeast(0.0)) }
        findViewById<View>(R.id.fwd30).setOnClickListener { player.seekTo(player.positionSec + 30) }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) showTime(p.toDouble())
            }
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                dragging = false
                player.seekTo(s.progress.toDouble())
            }
        })
    }

    override fun onChanged() {
        panel.isVisible = player.active || player.status.isNotEmpty()
        findViewById<TextView>(R.id.title).text = player.title
        findViewById<TextView>(R.id.status).text = player.status
        val play = findViewById<ImageButton>(R.id.play)
        play.setImageResource(if (player.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = getString(if (player.isPlaying) R.string.pause else R.string.play)
        refreshTime()
    }

    private fun refreshTime() {
        if (dragging || !panel.isVisible) return
        seek.max = player.durationSec.toInt().coerceAtLeast(1)
        seek.isEnabled = player.durationSec > 0
        seek.progress = player.positionSec.toInt()
        showTime(player.positionSec)
    }

    private fun showTime(sec: Double) {
        findViewById<TextView>(R.id.time).text =
            getString(R.string.time, clock(sec), if (player.durationSec > 0) clock(player.durationSec) else "--:--")
    }

    private fun clock(s: Double): String {
        val t = s.toInt().coerceAtLeast(0)
        return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
    }

    override fun needTv() { cast.performClick() }

    override fun chooseAudio(options: List<AudioStream>, done: (Int) -> Unit) {
        MaterialAlertDialogBuilder(this).setTitle(R.string.choose_audio)
            .setItems(options.map { it.label }.toTypedArray()) { _, i -> done(i) }
            .setOnCancelListener { done(0) }
            .show()
    }

    override fun offerConversion(message: String) {
        MaterialAlertDialogBuilder(this).setTitle(R.string.tv_rejected).setMessage(message)
            .setPositiveButton(R.string.convert) { _, _ -> player.forceConversion() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun toast(id: Int) = Toast.makeText(this, id, Toast.LENGTH_LONG).show()

    private companion object {
        const val HOME = "https://duckduckgo.com/"
        const val FIND_VIDEOS =
            "(function(){var r=[];document.querySelectorAll('video,video source').forEach(function(v){" +
                "var u=v.currentSrc||v.src;if(u&&r.indexOf(u)<0)r.push(u)});return r})()"
    }
}
