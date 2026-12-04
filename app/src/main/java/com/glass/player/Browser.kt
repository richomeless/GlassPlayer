package com.glass.player

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayInputStream
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

// هيدرز المتصفح اللي نمررها للمشغّل والتنزيل (Referer + Origin + الكوكيز + نفس هوية المتصفح) عشان الروابط المحمية تشتغل
object WebHeaders {
    // نفس هوية متصفح الجهاز الحقيقية (تتحدّث أول ما ينفتح المتصفح)، وهذي قيمة احتياطية
    @Volatile var UA = "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Mobile Safari/537.36"
    @Volatile var active = false
    @Volatile var referer = ""
    @Volatile var pageSrc = ""      // صفحة الويب اللي جاء منها الفيديو الحالي (للتنزيلات)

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
        return build(url, referer, true).takeIf { it.isNotEmpty() }
    }
}

// جسر بين المتصفح والمشغّل (نفس العملية)
object BrowserBridge {
    @Volatile var pending = false    // المتصفح فتح فيديو الحين
    @Volatile var inApp = false      // الفيديو انفتح من تبويب المتصفح داخل التطبيق (ما نحتاج نرجع لتطبيق ثاني)
    @Volatile var back = false       // لما يقفل المشغّل نرجع للمتصفح
    @Volatile var title: String? = null
    // رابط جاي من مشاركة (كروم أو غيره): التطبيق يفتحه بتبويب المتصفح
    val openUrl = mutableStateOf<String?>(null)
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
    @Volatile var strict = false      // لقطة بدون امتداد (من نوع المحتوى): نتأكد إنها فيديو كامل مو مقطع صغير
    @Volatile var ref = ""            // الصفحة/الإطار اللي طلع منه الفيديو (Referer الصحيح)
    @Volatile var thumb: Bitmap? = null

    // 0 = عادي، 1 = قصير (غالباً إعلان)، 2 = إعلان محتمل من الرابط
    fun rank(): Int = if (ad) 2 else if (durMs in 0..40_000L) 1 else 0
}

private class MaxHeightScroll(ctx: Context, private val maxH: Int) : ScrollView(ctx) {
    override fun onMeasure(w: Int, h: Int) {
        super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
    }
}

// سكربت يندحش بكل صفحة وكل إطار (iframe) قبل ما تشتغل أي سكربتات الموقع:
// 1) يخلي المتصفح يبان مثل كروم (window.chrome) 2) يلقط الفيديوهات لحظة طلبها (fetch/XHR/عناصر video) 3) يقرأ روابط الفيديو من كود الصفحة قبل التشغيل
private val HOOK_JS = """
(function(){
if(window.__gp)return;window.__gp=1;
try{if(window.top===window&&window.GP&&GP.topPad){var tp=GP.topPad();if(tp>0){var st=document.createElement('style');st.id='__gptop';st.textContent='html{padding-top:'+tp+'px!important;box-sizing:border-box!important}';(document.head||document.documentElement).appendChild(st);}}}catch(e){}
try{if(!window.chrome){window.chrome={runtime:{},app:{isInstalled:false},csi:function(){return{}},loadTimes:function(){return{}}};}}catch(e){}
function abs(u){try{return new URL(String(u),location.href).href}catch(e){return ''}}
function rep(u,ct,d){try{if(!u||!window.GP)return;u=abs(u);if(u.indexOf('http')!==0)return;window.GP.hit(u,ct||'',location.href,(d>0&&isFinite(d))?d:-1);}catch(e){}}
var SEG=/\.(m4s|ts|aac|cmfv|cmfa|vtt|srt)(\?|#|${'$'})|seg|frag|chunk/i;
function chk(u,ct){try{if(!u||!ct)return;ct=String(ct).toLowerCase();u=String(u);
if(/mpegurl|dash\+xml/.test(ct)){rep(u,ct,-1);return;}
if(ct.indexOf('video/')===0&&ct.indexOf('mp2t')<0&&!SEG.test(u))rep(u,ct,-1);}catch(e){}}
try{var of=window.fetch;if(of){window.fetch=function(){var a=arguments,u=a[0]&&a[0].url?a[0].url:a[0];var p=of.apply(this,a);try{p.then(function(r){try{chk(r.url||u,r.headers.get('content-type'))}catch(e){}},function(){})}catch(e){}return p;};}}catch(e){}
try{var xo=XMLHttpRequest.prototype.open;XMLHttpRequest.prototype.open=function(m,u){var x=this;x.__gu=u;try{x.addEventListener('readystatechange',function(){try{if(x.readyState===2)chk(x.responseURL||x.__gu,x.getResponseHeader('content-type'))}catch(e){}})}catch(e){}return xo.apply(this,arguments);};}catch(e){}
try{var ds=Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype,'src');if(ds&&ds.set){Object.defineProperty(HTMLMediaElement.prototype,'src',{get:ds.get,set:function(v){try{rep(v,'',-1)}catch(e){}return ds.set.call(this,v)},configurable:true,enumerable:ds.enumerable});}}catch(e){}
['loadstart','loadedmetadata','durationchange','play','playing'].forEach(function(n){document.addEventListener(n,function(e){try{var v=e.target;if(v&&v.tagName==='VIDEO')rep(v.currentSrc||v.src,'',v.duration)}catch(x){}},true)});
function scan(){try{document.querySelectorAll('video').forEach(function(v){rep(v.currentSrc||v.src,'',v.duration);v.querySelectorAll('source').forEach(function(s){rep(s.src,'',v.duration)})})}catch(e){}}
var RX=/https?:\/\/[^"'\s<>\\()]+?\.(?:m3u8|mpd|mp4|webm|m4v|mkv|mov|flv)(?:\?[^"'\s<>\\()]*)?/gi;
function html(){try{var t=document.documentElement.innerHTML;if(!t||t.length>3000000)return;t=t.replace(/\\\//g,'/').replace(/&amp;/g,'&');var m=t.match(RX);if(!m)return;var s={},n=0;for(var i=0;i<m.length&&n<15;i++){if(!s[m[i]]){s[m[i]]=1;n++;rep(m[i],'',-1)}}}catch(e){}}
document.addEventListener('DOMContentLoaded',function(){scan();html();try{new MutationObserver(function(){if(!window.__gpT){window.__gpT=setTimeout(function(){window.__gpT=0;scan()},150)}}).observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['src']})}catch(e){}});
window.addEventListener('load',function(){scan();html()});
setInterval(scan,1200);
})();
"""

// تبويب واحد بالمتصفح: صفحته (WebView) ولقطاته وحالته الخاصة
class BTab(val id: Int) {
    var web: WebView? = null
    val hits = LinkedHashMap<String, VideoHit>()
    @Volatile var pageUrl = ""
    @Volatile var clearPending = false
    var home by mutableStateOf(true)
    var count by mutableIntStateOf(0)
    var progress by mutableIntStateOf(0)
    var canBack by mutableStateOf(false)
    var urlText by mutableStateOf("")
    var title by mutableStateOf("")
    var preview by mutableStateOf<ImageBitmap?>(null)
}

// المتصفح الداخلي: يعيش داخل تبويب "المتصفح" في التطبيق (مو شاشة منفصلة) ويلقط الفيديوهات من الصفحة
class BrowserController(private val act: Activity) {
    private val handler = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(6)
    private var sheet: Dialog? = null
    private var sheetList: LinearLayout? = null
    private var sheetTitle: TextView? = null
    private var resumed = true
    private var hookFallback = false
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null

    // حالات تقرأها الواجهة (كومبوز)
    val tabs = mutableStateListOf<BTab>()
    var curIdx by mutableIntStateOf(0)
    private var nextTabId = 1
    init { tabs.add(BTab(nextTabId++)) }
    val tab: BTab get() = tabs[curIdx.coerceIn(0, tabs.size - 1)]
    var home: Boolean
        get() = tab.home
        set(v) { tab.home = v }
    var count: Int
        get() = tab.count
        set(v) { tab.count = v }
    var progress: Int
        get() = tab.progress
        set(v) { tab.progress = v }
    var canBack: Boolean
        get() = tab.canBack
        set(v) { tab.canBack = v }
    var urlText: String
        get() = tab.urlText
        set(v) { tab.urlText = v }
    var fullscreen by mutableStateOf(false)
    private val prefs = act.getSharedPreferences("glass", Context.MODE_PRIVATE)
    // حجب الإعلانات (خيار للمستخدم، مفعّل مبدئياً)
    var adBlock by mutableStateOf(prefs.getBoolean("adblock", true))
    // مكان زر الفيديوهات العائم (إزاحة عن الزاوية السفلية اليمنى) والمستخدم يقدر يسحبه
    var fabX by mutableFloatStateOf(prefs.getFloat("fab_x", 0f))
    var fabY by mutableFloatStateOf(prefs.getFloat("fab_y", 0f))
    // ارتفاع الهيدر + شريط العنوان بالـ dp: الصفحة تبدأ تحتهم وتظهر خلفهم عند التمرير
    @Volatile var topPadDp = 0
    @Volatile var editing = false

    // يشغّل فيديو بالمشغّل الداخلي: (الرابط، عنوان الصفحة)
    var onPlay: ((String, String?) -> Unit)? = null

    private val adWords = listOf(
        "doubleclick", "googlesyndication", "googleadservices", "imasdk", "adservice", "adsystem", "adserver",
        "/ads/", "/ad/", "preroll", "pre-roll", "popads", "exoclick", "juicyads", "trafficjunky", "tsyndicate",
        "advert", "/vast", "vast.xml", "/promo/"
    )

    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

    private fun bg(color: Int, r: Float, stroke: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(color); cornerRadius = r
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun webOf(t: BTab): WebView = t.web ?: createWeb(t).also { t.web = it }
    val web: WebView get() = webOf(tab)

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWeb(t: BTab): WebView {
        val w = WebView(act)
        w.setBackgroundColor(Color.BLACK)
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = false
        // هوية كروم الحقيقية بإصدار الجهاز نفسه (بدون wv وبدون Version/4.0) بدل رقم قديم ثابت
        val def = try { WebSettings.getDefaultUserAgent(act) } catch (_: Throwable) { WebHeaders.UA }
        val ua = def.replace("; wv", "").replace(" Version/4.0", "")
        s.userAgentString = ua
        WebHeaders.UA = ua
        // المتصفح المضمّن يرسل هيدر X-Requested-With باسم التطبيق، وكثير مواقع تمنع الفيديو بسببه (كروم ما يرسله): نشيله
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST))
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, emptySet())
        } catch (_: Throwable) {}
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.addJavascriptInterface(Js(t), "GP")
        w.setOnScrollChangeListener { v, _, sy, _, oy -> if (t === tab) onWebScroll(v, sy, oy) }
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
                WebViewCompat.addDocumentStartJavaScript(w, HOOK_JS, setOf("*"))
            else hookFallback = true
        } catch (_: Throwable) { hookFallback = true }

        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url.toString()
                return !(u.startsWith("http://") || u.startsWith("https://"))
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                t.pageUrl = url ?: ""
                synchronized(t.hits) { t.hits.clear() }
                if ((!editing || t !== tab) && t.pageUrl != "about:blank") t.urlText = t.pageUrl
                t.count = 0
                if (hookFallback) view.evaluateJavascript(HOOK_JS, null)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (url == "about:blank") {
                    if (t.clearPending) { t.clearPending = false; view.clearHistory(); updateBack(t) }
                    return
                }
                if (!editing || t !== tab) t.urlText = url ?: ""
                t.title = view.title ?: ""
                if (adBlock) view.evaluateJavascript(adCss, null)
                BrowserHistory.add(act.applicationContext, view.title, url)
                scan(t)
                updateBack(t)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) { updateBack(t) }

            // كل طلب تسويه الصفحة (فيديو، m3u8، ...) يمر من هنا، حتى طلبات الإطارات
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url.toString()
                if (adBlock && !request.isForMainFrame && isAdHost(request.url.host))
                    return WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                if (classify(u) != null) addHit(t, u, -1L, false, "", request.requestHeaders?.get("Referer") ?: "")
                return null
            }

            override fun onLoadResource(view: WebView, url: String?) {
                if (url != null && classify(url) != null) addHit(t, url, -1L, false)
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) { t.progress = p }
            override fun onReceivedTitle(view: WebView, title: String?) { t.title = title ?: "" }
            // نمنع النوافذ المنبثقة (الإعلانات)
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean = false

            // زر ملء الشاشة داخل مشغّلات المواقع
            override fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
                if (customView != null) { callback.onCustomViewHidden(); return }
                customView = view; customCb = callback
                view.setBackgroundColor(Color.BLACK)
                (act.window.decorView as ViewGroup).addView(view, FrameLayout.LayoutParams(-1, -1))
                act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                act.window.insetsController?.let {
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    it.hide(WindowInsets.Type.systemBars())
                }
                fullscreen = true
            }

            override fun onHideCustomView() { exitFullscreen() }
        }
        return w
    }

    fun saveFab() { prefs.edit().putFloat("fab_x", fabX).putFloat("fab_y", fabY).apply() }

    fun toggleAdBlock() {
        adBlock = !adBlock
        prefs.edit().putBoolean("adblock", adBlock).apply()
        Toast.makeText(act, if (adBlock) "حجب الإعلانات: مفعّل" else "حجب الإعلانات: متوقف", Toast.LENGTH_SHORT).show()
        reload()
    }

    // يحدّث المسافة العلوية بالصفحة المفتوحة (لو تغيّر حجم الهيدر)
    fun applyTopPad() {
        val w = tab.web ?: return
        val p = topPadDp
        w.evaluateJavascript("(function(){var s=document.getElementById('__gptop');if(!s){s=document.createElement('style');s.id='__gptop';(document.head||document.documentElement).appendChild(s);}s.textContent='html{padding-top:" + p + "px!important;box-sizing:border-box!important}';})()", null)
    }

    // لقطة مصغّرة للصفحة لعرضها بقائمة التبويبات
    fun snapshot(t: BTab = tab) {
        val w = t.web ?: return
        if (t.home || w.width <= 0 || w.height <= 0) return
        try {
            val sc = 0.4f
            val bmp = Bitmap.createBitmap((w.width * sc).toInt().coerceAtLeast(1), (w.height * sc).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            c.drawColor(Color.BLACK)
            c.scale(sc, sc)
            w.draw(c)
            t.preview = bmp.asImageBitmap()
        } catch (_: Throwable) {}
    }

    // هزات التمرير بالصفحة: نفس منطق قوائم التشغيل (سرعة بطيئة = هزات بطيئة، سريعة = سريعة، وهزة عند الوصول للأعلى/الأسفل)
    private var hapLastMs = 0L
    private var hapSpeed = 0f
    private var hapAccum = 0f
    private var hapLastTick = 0L

    private fun onWebScroll(w: View, sy: Int, oy: Int) {
        val delta = kotlin.math.abs(sy - oy).toFloat()
        if (delta == 0f) return
        val d = act.resources.displayMetrics.density
        val now = android.os.SystemClock.uptimeMillis()
        val dt = (now - hapLastMs).coerceAtLeast(1L)
        if (hapLastMs == 0L || dt > 200L) { hapSpeed = 0f; hapAccum = 0f }
        hapLastMs = now
        hapSpeed = hapSpeed * 0.75f + (delta / dt * 1000f) * 0.25f
        hapAccum += delta
        val sDp = hapSpeed / d
        val slow = 60f; val fast = 2400f
        val frac = if (sDp <= slow) 0f else if (sDp >= fast) 1f else (kotlin.math.ln(sDp / slow) / kotlin.math.ln(fast / slow))
        val interval = (260.0 * Math.pow(30.0 / 260.0, frac.toDouble())).toLong()
        if (hapAccum >= 6f * d && now - hapLastTick >= interval) {
            hapLastTick = now; hapAccum = 0f
            scrollTick(w)
        }
        if (sy <= 0 && oy > 0) buzz(w, false, scroll = true)
        else if (sy > oy && !w.canScrollVertically(1)) buzz(w, false, scroll = true)
    }

    private val adHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com", "pagead2.googlesyndication.com",
        "exoclick.com", "exosrv.com", "juicyads.com", "trafficjunky.net", "popads.net", "popcash.net", "propellerads.com",
        "adsterra.com", "highperformanceformat.com", "hilltopads.net", "admaven.com", "onclickads.net", "clickadu.com",
        "taboola.com", "outbrain.com", "mgid.com", "revcontent.com", "adnxs.com", "adsrvr.org", "criteo.com", "criteo.net",
        "pubmatic.com", "rubiconproject.com", "openx.net", "amazon-adsystem.com", "tsyndicate.com", "a-ads.com",
        "ero-advertising.com", "trafficstars.com", "adcash.com", "bidvertiser.com", "yllix.com", "adskeeper.com",
        "popunder.net", "syndication.exoclick.com", "ads.yahoo.com", "moatads.com", "adform.net", "smartadserver.com",
        "imasdk.googleapis.com", "2mdn.net", "adtng.com", "realsrv.com", "tapioni.com", "profitablegatecpm.com"
    )

    private fun isAdHost(h: String?): Boolean {
        if (h.isNullOrEmpty()) return false
        val low = h.lowercase()
        return adHosts.any { low == it || low.endsWith(".$it") }
    }

    private val adCss = "(function(){if(document.getElementById('__gpcss'))return;var s=document.createElement('style');s.id='__gpcss';" +
        "s.textContent='ins.adsbygoogle,.adsbygoogle,iframe[src*=\"doubleclick\"],iframe[src*=\"googlesyndication\"],iframe[src*=\"exoclick\"]," +
        "[id^=\"google_ads\"],[class*=\"ad-banner\"],[class*=\"adbanner\"],[id*=\"adbanner\"],[class*=\"popunder\"],div[id^=\"div-gpt-ad\"]{display:none!important}';" +
        "(document.head||document.documentElement).appendChild(s);})()"

    fun exitFullscreen() {
        val v = customView ?: return
        customView = null
        (v.parent as? ViewGroup)?.removeView(v)
        try { customCb?.onCustomViewHidden() } catch (_: Throwable) {}
        customCb = null
        act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        act.window.insetsController?.show(WindowInsets.Type.systemBars())
        fullscreen = false
    }

    private fun updateBack(t: BTab) {
        try {
            val l = t.web!!.copyBackForwardList()
            t.canBack = l.currentIndex > 0 && l.getItemAtIndex(l.currentIndex - 1)?.url != "about:blank"
        } catch (_: Throwable) { t.canBack = false }
    }

    // ---------- تنقل ----------

    fun open(input: String) {
        val t = input.trim()
        val u = when {
            t.isEmpty() -> "https://www.google.com"
            t.startsWith("http://") || t.startsWith("https://") -> t
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> "https://www.google.com/search?q=" + Uri.encode(t)
        }
        val tb = tab
        tb.home = false
        tb.urlText = u
        webOf(tb).loadUrl(u)
        startScan()
    }

    // يفتح الرابط بتبويب جديد لو التبويب الحالي مستخدم، وإلا بنفس التبويب الفاضي
    fun openSmart(input: String) {
        if (!tab.home) newTab()
        open(input)
    }

    fun reload() { tab.web?.reload() }

    fun goBack() {
        if (canBack) web.goBack()
        else if (tabs.size > 1) closeTab(curIdx)
        else goHome()
    }

    fun goHome() {
        pauseWeb()
        val t = tab
        t.home = true
        t.count = 0
        synchronized(t.hits) { t.hits.clear() }
        sheet?.dismiss()
        t.web?.let { t.clearPending = true; it.loadUrl("about:blank") }
        t.canBack = false
        t.urlText = ""
        t.title = ""
        t.pageUrl = ""
    }

    // ---------- التبويبات ----------

    fun newTab() {
        snapshot()
        pauseWeb()
        sheet?.dismiss()
        editing = false
        tabs.add(BTab(nextTabId++))
        curIdx = tabs.size - 1
    }

    fun switchTo(i: Int) {
        if (i !in tabs.indices || i == curIdx) return
        snapshot()
        pauseWeb()
        sheet?.dismiss()
        editing = false
        curIdx = i
        tab.web?.onResume()
        startScan()
    }

    fun closeTab(i: Int) {
        if (i !in tabs.indices) return
        if (tabs.size == 1) { goHome(); return }
        val t = tabs[i]
        val wasCur = i == curIdx
        if (wasCur) sheet?.dismiss()
        t.web?.let { w ->
            (w.parent as? ViewGroup)?.removeView(w)
            try { w.destroy() } catch (_: Throwable) {}
        }
        t.web = null
        tabs.removeAt(i)
        if (wasCur) curIdx = i.coerceAtMost(tabs.size - 1)
        else if (i < curIdx) curIdx -= 1
        editing = false
        startScan()
    }

    // ---------- اللقط ----------

    private inner class Js(private val t: BTab) {
        @JavascriptInterface
        fun topPad(): Int = topPadDp

        @JavascriptInterface
        fun hit(url: String?, ct: String?, ref: String?, dur: Double) {
            if (url.isNullOrEmpty()) return
            addHit(t, url, if (dur > 0) (dur * 1000).toLong() else -1L, true, ct ?: "", ref ?: "")
        }
    }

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

    private fun addHit(t: BTab, url: String, durMs: Long, fromDom: Boolean, ct: String = "", ref: String = "") {
        val low = ct.lowercase()
        val byExt = classify(url)
        val kind = byExt ?: when {
            low.contains("mpegurl") -> "HLS"
            low.contains("dash+xml") -> "DASH"
            low.startsWith("video/") -> "VIDEO"
            fromDom -> "VIDEO"
            else -> return
        }
        var created = false
        val hit = synchronized(t.hits) {
            val e = t.hits[url]
            if (e != null) e
            else if (t.hits.size >= 80) return
            else {
                created = true
                VideoHit(url, kind).also {
                    it.ref = ref.ifBlank { t.pageUrl }
                    it.strict = byExt == null && low.startsWith("video/")
                    t.hits[url] = it
                }
            }
        }
        if (durMs > 0 && hit.durMs < 0) hit.durMs = durMs
        if (created) {
            hit.ad = isAdUrl(url)
            uiRefresh()
            pool.execute { probe(hit) }
        } else uiRefresh()
    }

    private val scanJs = "(function(){var r=[];function a(u,d){if(u&&u.indexOf('http')===0)r.push([u,(isFinite(d)&&d>0)?d:-1]);}" +
        "document.querySelectorAll('video').forEach(function(v){a(v.currentSrc||v.src,v.duration);" +
        "v.querySelectorAll('source').forEach(function(s){a(s.src,v.duration);});});" +
        "return JSON.stringify(r);})()"

    private val scanLoop = object : Runnable {
        override fun run() {
            if (!resumed || tab.home || tab.web == null) return
            scan()
            handler.postDelayed(this, 1200)
        }
    }

    private fun startScan() {
        handler.removeCallbacks(scanLoop)
        handler.postDelayed(scanLoop, 600)
    }

    // نقرأ عناصر <video> بالصفحة (المدة تفيد نكشف الإعلانات)
    private fun scan(t: BTab = tab) {
        val w = t.web ?: return
        if (t.home) return
        w.evaluateJavascript(scanJs) { res ->
            try {
                val s = org.json.JSONTokener(res).nextValue() as? String
                if (s != null) {
                    val arr = org.json.JSONArray(s)
                    for (i in 0 until arr.length()) {
                        val e = arr.getJSONArray(i)
                        val d = e.getDouble(1)
                        addHit(t, e.getString(0), if (d > 0) (d * 1000).toLong() else -1L, true)
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    fun pauseWeb(t: BTab = tab) {
        val w = t.web ?: return
        w.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(v){try{v.pause()}catch(e){}})", null)
    }

    // ---------- فحص الرابط (حجم، مدة، صورة مصغّرة) ----------

    private fun conn(url: String, ref: String, range: String? = null): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", WebHeaders.UA)
        c.setRequestProperty("Accept", "*/*")
        c.setRequestProperty("Accept-Encoding", "identity")
        for ((k, v) in WebHeaders.build(url, ref)) c.setRequestProperty(k, v)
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
        val c = conn(h.url, h.ref, "bytes=0-0")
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
            if (h.strict && total in 0..300_000L) { h.ok = false; return }
        } finally { c.disconnect() }
        uiRefresh()   // الحجم يظهر فوراً، والصورة تلحق بعدين
        meta(h)
    }

    // المدة + صورة من الفيديو (بخيط منفصل مع مهلة عشان ما يعلق)
    private fun meta(h: VideoHit) {
        var dur = -1L
        var bmp: Bitmap? = null
        val t = Thread {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(h.url, WebHeaders.build(h.url, h.ref, true))
                dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
                val vw = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val vh = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                if (h.res <= 0 && vw > 0 && vh > 0) h.res = minOf(vw, vh)
                val at = if (dur > 8000L) 3_000_000L else if (dur > 0L) dur * 250L else 0L
                bmp = r.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 144)
            } catch (_: Throwable) {
            } finally { try { r.release() } catch (_: Throwable) {} }
        }
        t.isDaemon = true
        t.start()
        t.join(7_000)
        if (dur > 0L && h.durMs < 0L) h.durMs = dur
        h.thumb = bmp
    }

    private fun fetchText(url: String, ref: String, max: Int): String? {
        val c = conn(url, ref)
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
        val text = fetchText(h.url, h.ref, 600_000)
        if (text == null || !text.trimStart().startsWith("#EXTM3U")) { h.ok = false; return }
        if (text.contains("#EXT-X-STREAM-INF")) {
            h.master = true
            h.res = Regex("RESOLUTION=\\d+x(\\d+)").findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0
            uiRefresh()
            val v = text.lines().firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim()
            if (v != null) {
                try {
                    val vt = fetchText(URL(URL(h.url), v).toString(), h.ref, 600_000)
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

    private fun visible(t: BTab = tab): List<VideoHit> {
        val all = synchronized(t.hits) { t.hits.values.toList() }
        val masterHosts = all.filter { it.master }.map { hostOf(it.url) }.toSet()
        return all.filter { it.ok && !(it.media && hostOf(it.url) in masterHosts) }
            .sortedWith(compareBy<VideoHit>({ it.rank() }, { -it.durMs }, { -it.size }))
    }

    private fun uiRefresh() {
        handler.removeCallbacks(refreshRun)
        handler.postDelayed(refreshRun, 120)
    }

    private val refreshRun = Runnable {
        tabs.toList().forEach { tb -> tb.count = visible(tb).count { h -> h.rank() < 2 } }
        if (sheet?.isShowing == true) buildRows()
    }

    fun onFab() {
        val v = visible()
        if (v.isEmpty()) {
            Toast.makeText(act, "ما لقطت فيديو بعد، شغّل الفيديو داخل الصفحة وجرّب", Toast.LENGTH_SHORT).show()
            return
        }
        pauseWeb()
        showSheet()
    }

    private fun showSheet() {
        val d = Dialog(act)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val title = TextView(act).apply {
            setTextColor(Color.WHITE); textSize = 17f; typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(4), dp(4), dp(12))
        }
        val list = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val maxH = (act.resources.displayMetrics.heightPixels * 0.62f).toInt()
        val sv = MaxHeightScroll(act, maxH).apply { addView(list, ViewGroup.LayoutParams(-1, -2)) }
        val r = dp(26).toFloat()
        val root = LinearLayout(act).apply {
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
        // أعلى جودة بين الفيديوهات الحقيقية (مو الإعلانات): تتلوّن بالأخضر الخفيف
        val known = v.filter { it.rank() == 0 && it.res > 0 }
        val top = known.maxOfOrNull { it.res } ?: 0
        val markBest = known.size >= 2 && known.any { it.res < top }
        for (h in v) list.addView(row(h, markBest && h.rank() == 0 && h.res == top))
    }

    private fun pageTitle(): String = (tab.web?.title ?: "").replace(Regex("[\\t\\r\\n]+"), " ").trim()

    private fun resLabel(r: Int) = when { r >= 2160 -> "4K"; r >= 1440 -> "2K"; else -> "${r}p" }

    private fun row(h: VideoHit, best: Boolean = false): View {
        val thumb = ImageView(act).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = bg(0xFF262A3A.toInt(), dp(12).toFloat())
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BACKGROUND
            h.thumb?.let { setImageBitmap(it) }
        }
        val name = try { Uri.decode(Uri.parse(h.url).lastPathSegment ?: "") } catch (_: Throwable) { "" }
        val t1 = TextView(act).apply {
            text = name.ifEmpty { hostOf(h.url) }
            setTextColor(Color.WHITE); textSize = 14f; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
            textDirection = View.TEXT_DIRECTION_LTR
        }
        val info = ArrayList<String>()
        info += h.kind
        if (h.res > 0) info += resLabel(h.res)
        if (h.live) info += "بث مباشر"
        if (h.durMs > 0) info += fmtDur(h.durMs)
        if (h.size > 0) info += fmtSize(h.size)
        val t2 = TextView(act).apply {
            text = info.joinToString(" • "); setTextColor(0xAAFFFFFF.toInt()); textSize = 12f
            textDirection = View.TEXT_DIRECTION_LTR
        }
        val t3 = TextView(act).apply {
            val tag = when (h.rank()) { 2 -> "إعلان محتمل"; 1 -> "مقطع قصير — احتمال يكون إعلان"; else -> "" }
            if (best) { text = "★ أعلى جودة"; setTextColor(0xFF5DDC8B.toInt()); textSize = 11f; visibility = View.VISIBLE }
            else {
                text = tag; setTextColor(0xFFFFB454.toInt()); textSize = 11f
                visibility = if (tag.isEmpty()) View.GONE else View.VISIBLE
            }
        }
        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            addView(t1); addView(t2); addView(t3)
        }
        val dl = TextView(act).apply {
            text = "↓"; setTextColor(Color.WHITE); textSize = 20f; gravity = Gravity.CENTER
            background = bg(0x22FFFFFF, dp(20).toFloat())
            setOnClickListener {
                WebHeaders.use(h.ref.ifBlank { tab.pageUrl })
                val nm = pageTitle().ifEmpty { name.substringBeforeLast('.').ifEmpty { "فيديو" } }
                DownloadService.enqueue(act, nm, h.url, tab.pageUrl.ifBlank { h.ref })
                Toast.makeText(act, "بدأ التنزيل، تابعه من تبويب التنزيلات", Toast.LENGTH_SHORT).show()
            }
        }
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (best) GradientDrawable().apply {
                setColor(0x3334C759); cornerRadius = dp(16).toFloat(); setStroke(dp(1), 0x9934C759.toInt())
            } else bg(0x14FFFFFF, dp(16).toFloat())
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

    // نشغّل داخل المشغّل نفسه (بدون شاشة ثانية)، ولما نقفله نرجع لنفس مكان المتصفح
    private fun play(h: VideoHit) {
        sheet?.dismiss()
        pauseWeb()
        WebHeaders.use(h.ref.ifBlank { tab.pageUrl })
        WebHeaders.pageSrc = tab.pageUrl.ifBlank { h.ref }
        BrowserBridge.pending = true
        BrowserBridge.inApp = true
        onPlay?.invoke(h.url, pageTitle().take(80).ifEmpty { null })
    }

    // ---------- دورة الحياة ----------

    fun onResume() {
        resumed = true
        tab.web?.let { it.onResume(); startScan() }
    }

    fun onPause() {
        resumed = false
        handler.removeCallbacks(scanLoop)
        tabs.toList().forEach { t -> t.web?.let { pauseWeb(t); it.onPause() } }
        try { CookieManager.getInstance().flush() } catch (_: Throwable) {}
    }

    fun destroy() {
        handler.removeCallbacksAndMessages(null)
        sheet?.dismiss()
        pool.shutdownNow()
        tabs.toList().forEach { t ->
            t.web?.let { w -> (w.parent as? ViewGroup)?.removeView(w); try { w.destroy() } catch (_: Throwable) {} }
            t.web = null
        }
    }
}
