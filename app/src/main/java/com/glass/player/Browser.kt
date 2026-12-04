package com.glass.player

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

// هيدرز المتصفح اللي نمررها للمشغّل والتنزيل (Referer + Origin + الكوكيز) عشان الروابط المحمية تشتغل
object WebHeaders {
    const val UA = "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Mobile Safari/537.36"
    @Volatile var active = false
    @Volatile var referer = ""

    private fun originOf(page: String): String = try {
        val u = Uri.parse(page)
        if (u.scheme != null && u.host != null) "${u.scheme}://${u.authority}" else ""
    } catch (_: Throwable) { "" }

    fun use(page: String) { referer = page; active = true }

    fun build(url: String, page: String, withUa: Boolean = false): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        if (page.isNotEmpty()) {
            m["Referer"] = page
            originOf(page).takeIf { it.isNotEmpty() }?.let { m["Origin"] = it }
        }
        try { CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let { m["Cookie"] = it } } catch (_: Throwable) {}
        if (withUa) m["User-Agent"] = UA
        return m
    }

    // يُستدعى من المشغّل والتنزيل لكل طلب: بس لما الفيديو جاي من المتصفح
    fun forUrl(url: String): Map<String, String>? {
        if (!active || !(url.startsWith("http://") || url.startsWith("https://"))) return null
        return build(url, referer).takeIf { it.isNotEmpty() }
    }
}

// جسر بين المتصفح والمشغّل (نفس العملية)
object BrowserBridge {
    @Volatile var pending = false    // المتصفح فتح فيديو الحين
    @Volatile var back = false       // لما يقفل المشغّل نرجع للمتصفح
    @Volatile var title: String? = null
}

class VideoHit(val url: String, @Volatile var kind: String) {
    @Volatile var ok = true
    @Volatile var size = -1L
    @Volatile var durMs = -1L
    @Volatile var res = 0
    @Volatile var ad = false
    @Volatile var master = false
    @Volatile var media = false
    @Volatile var live = false
    @Volatile var thumb: Bitmap? = null

    // 0 = عادي، 1 = قصير (غالباً إعلان)، 2 = إعلان محتمل من الرابط
    fun rank(): Int = if (ad) 2 else if (durMs in 0..40_000L) 1 else 0
}

private class MaxHeightScroll(ctx: Context, private val maxH: Int) : ScrollView(ctx) {
    override fun onMeasure(w: Int, h: Int) {
        super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
    }
}

class BrowserActivity : ComponentActivity() {
    private lateinit var web: WebView
    private lateinit var urlBar: EditText
    private lateinit var progress: ProgressBar
    private lateinit var fab: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(3)
    private val hits = LinkedHashMap<String, VideoHit>()
    @Volatile private var pageUrl = ""
    private var sheet: Dialog? = null
    private var sheetList: LinearLayout? = null
    private var sheetTitle: TextView? = null
    private var resumed = false

    private val adWords = listOf(
        "doubleclick", "googlesyndication", "googleadservices", "imasdk", "adservice", "adsystem", "adserver",
        "/ads/", "/ad/", "preroll", "pre-roll", "popads", "exoclick", "juicyads", "trafficjunky", "tsyndicate",
        "advert", "/vast", "vast.xml", "/promo/"
    )

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun bg(color: Int, r: Float, stroke: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(color); cornerRadius = r
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // شريط العنوان
        val close = TextView(this).apply {
            text = "✕"; setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
            setOnClickListener { finish() }
        }
        urlBar = EditText(this).apply {
            setSingleLine(true)
            setTextColor(Color.WHITE); setHintTextColor(0x88FFFFFF.toInt()); hint = "ابحث أو ادخل رابط"
            textSize = 14f
            background = bg(0x22FFFFFF, dp(20).toFloat(), 0x33FFFFFF)
            setPadding(dp(14), 0, dp(14), 0)
            textDirection = View.TEXT_DIRECTION_LTR
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { v, _, _ -> go(v.text.toString()); v.clearFocus(); true }
        }
        val reload = TextView(this).apply {
            text = "⟳"; setTextColor(Color.WHITE); textSize = 20f; gravity = Gravity.CENTER
            setOnClickListener { web.reload() }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF14161D.toInt())
            setPadding(dp(4), dp(6), dp(4), dp(6))
            addView(close, LinearLayout.LayoutParams(dp(44), dp(40)))
            addView(urlBar, LinearLayout.LayoutParams(0, dp(40), 1f))
            addView(reload, LinearLayout.LayoutParams(dp(44), dp(40)))
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
        }

        web = WebView(this)
        setupWeb()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar, LinearLayout.LayoutParams(-1, -2))
            addView(progress, LinearLayout.LayoutParams(-1, dp(3)))
            addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
        }

        // زر الفيديوهات العائم
        fab = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xEE3A3F5C.toInt(), 0xEE1B1E2E.toInt())).apply {
                cornerRadius = dp(28).toFloat(); setStroke(dp(1), 0x88FFFFFF.toInt())
            }
            elevation = dp(8).toFloat()
            setOnClickListener { onFab() }
        }
        val fl = FrameLayout(this).apply {
            setBackgroundColor(0xFF0A0B10.toInt())
            addView(col, FrameLayout.LayoutParams(-1, -1))
            addView(fab, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(dp(16), dp(16), dp(16), dp(24))
            })
            setOnApplyWindowInsetsListener { v, i ->
                val b = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(fl)
        refreshFab()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (web.canGoBack()) web.goBack() else finish() }
        })

        handleIntent(intent)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWeb() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = true
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = false
        s.userAgentString = WebHeaders.UA
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url.toString()
                return !(u.startsWith("http://") || u.startsWith("https://"))
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                pageUrl = url ?: ""
                synchronized(hits) { hits.clear() }
                if (!urlBar.hasFocus()) urlBar.setText(pageUrl)
                refreshFab()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!urlBar.hasFocus()) urlBar.setText(url ?: "")
                BrowserHistory.add(applicationContext, view.title, url)
                scan()
            }

            // كل طلب تسويه الصفحة (فيديو، m3u8، ...) يمر من هنا
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url.toString()
                if (classify(u) != null) addHit(u, -1L, false)
                return null
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.progress = p
                progress.visibility = if (p in 1..99) View.VISIBLE else View.GONE
            }
            // نمنع النوافذ المنبثقة (الإعلانات)
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean = false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    // رابط مشارَك من كروم (أو أي تطبيق)
    private fun handleIntent(i: Intent?) {
        val raw = when (i?.action) {
            Intent.ACTION_SEND -> i?.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> i?.dataString
            else -> i?.getStringExtra("url")
        } ?: return
        val u = Regex("https?://\\S+").find(raw)?.value ?: raw.trim()
        if (u.isNotEmpty()) go(u)
    }

    private fun go(input: String) {
        val t = input.trim()
        if (t.isEmpty()) return
        val u = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> "https://www.google.com/search?q=" + Uri.encode(t)
        }
        web.loadUrl(u)
    }

    // ---------- اللقط ----------

    private fun classify(url: String): String? {
        val low = url.lowercase()
        if (!low.startsWith("http")) return null
        val path = low.substringBefore('#').substringBefore('?')
        return when {
            path.endsWith(".m3u8") -> "HLS"
            path.endsWith(".mpd") -> "DASH"
            path.endsWith(".mp4") || path.endsWith(".m4v") -> "MP4"
            path.endsWith(".webm") -> "WEBM"
            path.endsWith(".mkv") -> "MKV"
            path.endsWith(".mov") -> "MOV"
            path.endsWith(".flv") -> "FLV"
            path.endsWith(".3gp") -> "3GP"
            path.endsWith(".avi") -> "AVI"
            else -> null
        }
    }

    private fun isAdUrl(url: String): Boolean {
        val low = url.lowercase()
        return adWords.any { low.contains(it) }
    }

    private fun addHit(url: String, durMs: Long, fromDom: Boolean) {
        val kind = classify(url) ?: (if (fromDom) "VIDEO" else return)
        var created = false
        val hit = synchronized(hits) {
            val e = hits[url]
            if (e != null) e
            else if (hits.size >= 60) return
            else { created = true; VideoHit(url, kind).also { hits[url] = it } }
        }
        if (durMs > 0 && hit.durMs < 0) hit.durMs = durMs
        if (created) {
            hit.ad = isAdUrl(url)
            pool.execute { probe(hit) }
        } else uiRefresh()
    }

    private val scanJs = "(function(){var r=[];function a(u,d){if(u&&u.indexOf('http')===0)r.push([u,(isFinite(d)&&d>0)?d:-1]);}" +
        "document.querySelectorAll('video').forEach(function(v){a(v.currentSrc||v.src,v.duration);" +
        "v.querySelectorAll('source').forEach(function(s){a(s.src,v.duration);});});" +
        "return JSON.stringify(r);})()"

    private val scanLoop = object : Runnable {
        override fun run() {
            if (!resumed) return
            scan()
            handler.postDelayed(this, 2500)
        }
    }

    // نقرأ عناصر <video> بالصفحة (المدة تفيد نكشف الإعلانات)
    private fun scan() {
        web.evaluateJavascript(scanJs) { res ->
            try {
                val s = org.json.JSONTokener(res).nextValue() as? String
                if (s != null) {
                    val arr = org.json.JSONArray(s)
                    for (i in 0 until arr.length()) {
                        val e = arr.getJSONArray(i)
                        val d = e.getDouble(1)
                        addHit(e.getString(0), if (d > 0) (d * 1000).toLong() else -1L, true)
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun pauseWeb() {
        web.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(v){try{v.pause()}catch(e){}})", null)
    }

    // ---------- فحص الرابط (حجم، مدة، صورة مصغّرة) ----------

    private fun conn(url: String, range: String? = null): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", WebHeaders.UA)
        c.setRequestProperty("Accept", "*/*")
        c.setRequestProperty("Accept-Encoding", "identity")
        for ((k, v) in WebHeaders.build(url, pageUrl)) c.setRequestProperty(k, v)
        if (range != null) c.setRequestProperty("Range", range)
        return c
    }

    private fun probe(h: VideoHit) {
        try {
            when (h.kind) {
                "HLS" -> probeHls(h)
                "DASH" -> {}
                else -> probeFile(h)
            }
        } catch (_: Throwable) {}
        uiRefresh()
    }

    private fun probeFile(h: VideoHit) {
        val c = conn(h.url, "bytes=0-0")
        try {
            val code = c.responseCode
            if (code !in 200..299) { h.ok = false; return }
            val ct = (c.contentType ?: "").lowercase()
            val cr = c.getHeaderField("Content-Range")
            val total = cr?.substringAfter('/', "")?.toLongOrNull() ?: c.contentLengthLong
            h.size = total
            if (ct.contains("mpegurl")) { h.kind = "HLS"; c.disconnect(); probeHls(h); return }
            if (ct.startsWith("text/") || ct.startsWith("image/") || ct.contains("json") || ct.contains("html")) { h.ok = false; return }
            if (h.kind == "VIDEO" && !(ct.startsWith("video/") || ct.contains("octet") || ct.contains("mp4"))) { h.ok = false; return }
            if (total in 0..20_000L) { h.ok = false; return }
        } finally { c.disconnect() }
        meta(h)
    }

    // المدة + صورة من الفيديو (بخيط منفصل مع مهلة عشان ما يعلق)
    private fun meta(h: VideoHit) {
        var dur = -1L
        var bmp: Bitmap? = null
        val t = Thread {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(h.url, WebHeaders.build(h.url, pageUrl, true))
                dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
                val at = if (dur > 8000L) 3_000_000L else if (dur > 0L) dur * 250L else 0L
                bmp = r.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 144)
            } catch (_: Throwable) {
            } finally { try { r.release() } catch (_: Throwable) {} }
        }
        t.isDaemon = true
        t.start()
        t.join(10_000)
        if (dur > 0L && h.durMs < 0L) h.durMs = dur
        h.thumb = bmp
    }

    private fun fetchText(url: String, max: Int): String? {
        val c = conn(url)
        try {
            if (c.responseCode !in 200..299) return null
            val buf = ByteArray(max)
            var n = 0
            c.inputStream.use { ins ->
                while (n < max) {
                    val r = ins.read(buf, n, max - n)
                    if (r <= 0) break
                    n += r
                }
            }
            return String(buf, 0, n, Charsets.UTF_8)
        } finally { c.disconnect() }
    }

    private fun sumDur(text: String): Long {
        var s = 0.0
        Regex("#EXTINF:([0-9.]+)").findAll(text).forEach { s += it.groupValues[1].toDoubleOrNull() ?: 0.0 }
        return (s * 1000).toLong()
    }

    private fun probeHls(h: VideoHit) {
        val text = fetchText(h.url, 600_000)
        if (text == null || !text.trimStart().startsWith("#EXTM3U")) { h.ok = false; return }
        if (text.contains("#EXT-X-STREAM-INF")) {
            h.master = true
            h.res = Regex("RESOLUTION=\\d+x(\\d+)").findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0
            val v = text.lines().firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim()
            if (v != null) {
                try {
                    val vt = fetchText(URL(URL(h.url), v).toString(), 600_000)
                    if (vt != null && vt.contains("#EXT-X-ENDLIST")) {
                        val d = sumDur(vt)
                        if (d > 0L) h.durMs = d
                    } else if (vt != null) h.live = true
                } catch (_: Throwable) {}
            }
        } else if (text.contains("#EXTINF")) {
            h.media = true
            if (text.contains("#EXT-X-ENDLIST")) h.durMs = sumDur(text) else h.live = true
        } else {
            h.ok = false
        }
    }

    // ---------- الواجهة ----------

    private fun hostOf(u: String) = try { Uri.parse(u).host ?: "" } catch (_: Throwable) { "" }

    private fun visible(): List<VideoHit> {
        val all = synchronized(hits) { hits.values.toList() }
        val masterHosts = all.filter { it.master }.map { hostOf(it.url) }.toSet()
        return all.filter { it.ok && !(it.media && hostOf(it.url) in masterHosts) }
            .sortedWith(compareBy<VideoHit>({ it.rank() }, { -it.durMs }, { -it.size }))
    }

    private fun uiRefresh() {
        handler.removeCallbacks(refreshRun)
        handler.postDelayed(refreshRun, 250)
    }

    private val refreshRun = Runnable {
        refreshFab()
        if (sheet?.isShowing == true) buildRows()
    }

    private fun refreshFab() {
        val n = visible().count { it.rank() < 2 }
        fab.text = if (n > 0) "▶  الفيديوهات · $n" else "▶  ما لقطت فيديو"
        fab.alpha = if (n > 0) 1f else 0.7f
    }

    private fun onFab() {
        val v = visible()
        if (v.isEmpty()) {
            Toast.makeText(this, "ما لقطت فيديو بعد، شغّل الفيديو داخل الصفحة وجرّب", Toast.LENGTH_SHORT).show()
            return
        }
        pauseWeb()
        showSheet()
    }

    private fun showSheet() {
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val title = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 17f; typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(4), dp(4), dp(12))
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val maxH = (resources.displayMetrics.heightPixels * 0.62f).toInt()
        val sv = MaxHeightScroll(this, maxH).apply { addView(list, ViewGroup.LayoutParams(-1, -2)) }
        val r = dp(26).toFloat()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFA181A24.toInt()); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(dp(1), 0x33FFFFFF)
            }
            setPadding(dp(16), dp(18), dp(16), dp(28))
            addView(title)
            addView(sv, LinearLayout.LayoutParams(-1, -2))
        }
        d.setContentView(root)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setDimAmount(0.55f)
        }
        sheet = d; sheetList = list; sheetTitle = title
        d.setOnDismissListener { sheet = null; sheetList = null; sheetTitle = null }
        buildRows()
        d.show()
    }

    private fun buildRows() {
        val list = sheetList ?: return
        val v = visible()
        sheetTitle?.text = "اختر الفيديو (${v.size})"
        list.removeAllViews()
        for (h in v) list.addView(row(h))
    }

    private fun row(h: VideoHit): View {
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = bg(0xFF262A3A.toInt(), dp(12).toFloat())
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BACKGROUND
            h.thumb?.let { setImageBitmap(it) }
        }
        val name = try { Uri.decode(Uri.parse(h.url).lastPathSegment ?: "") } catch (_: Throwable) { "" }
        val t1 = TextView(this).apply {
            text = name.ifEmpty { hostOf(h.url) }
            setTextColor(Color.WHITE); textSize = 14f; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
            textDirection = View.TEXT_DIRECTION_LTR
        }
        val info = ArrayList<String>()
        info += h.kind
        if (h.res > 0) info += "${h.res}p"
        if (h.live) info += "بث مباشر"
        if (h.durMs > 0) info += fmtDur(h.durMs)
        if (h.size > 0) info += fmtSize(h.size)
        val t2 = TextView(this).apply {
            text = info.joinToString(" • "); setTextColor(0xAAFFFFFF.toInt()); textSize = 12f
            textDirection = View.TEXT_DIRECTION_LTR
        }
        val t3 = TextView(this).apply {
            val tag = when (h.rank()) { 2 -> "إعلان محتمل"; 1 -> "مقطع قصير — احتمال يكون إعلان"; else -> "" }
            text = tag; setTextColor(0xFFFFB454.toInt()); textSize = 11f
            visibility = if (tag.isEmpty()) View.GONE else View.VISIBLE
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            addView(t1); addView(t2); addView(t3)
        }
        val dl = TextView(this).apply {
            text = "↓"; setTextColor(Color.WHITE); textSize = 20f; gravity = Gravity.CENTER
            background = bg(0x22FFFFFF, dp(20).toFloat())
            setOnClickListener {
                WebHeaders.use(pageUrl)
                val nm = (web.title ?: "").replace(Regex("[\\t\\r\\n]+"), " ").trim().ifEmpty { name.substringBeforeLast('.').ifEmpty { "فيديو" } }
                DownloadService.enqueue(this@BrowserActivity, nm, h.url)
                Toast.makeText(this@BrowserActivity, "بدأ التنزيل، تابعه من تبويب التنزيلات", Toast.LENGTH_SHORT).show()
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg(0x14FFFFFF, dp(16).toFloat())
            setPadding(dp(8), dp(8), dp(10), dp(8))
            alpha = if (h.rank() == 0) 1f else 0.75f
            addView(thumb, LinearLayout.LayoutParams(dp(104), dp(60)))
            addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            addView(dl, LinearLayout.LayoutParams(dp(40), dp(40)))
            setOnClickListener { play(h) }
        }
        row.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        return row
    }

    private fun play(h: VideoHit) {
        sheet?.dismiss()
        pauseWeb()
        WebHeaders.use(pageUrl)
        BrowserBridge.pending = true
        BrowserBridge.title = (web.title ?: "").replace(Regex("[\\t\\r\\n]+"), " ").trim().take(80).ifEmpty { null }
        startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse(h.url)))
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        web.onResume()
        handler.postDelayed(scanLoop, 1500)
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(scanLoop)
        web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        sheet?.dismiss()
        pool.shutdownNow()
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }
}
