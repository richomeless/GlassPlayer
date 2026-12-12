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
    fun rank(): Int = if (ad) 2 else if (durMs in 0..30_000L) 1 else 0

    // الجودة بالارتفاع (1080، 2160...): من الفحص نفسه لو عرفناها، وإلا نخمنها من اسم الرابط (1080p، 4k، 2k). 0 = ما نعرف
    fun quality(): Int {
        if (res > 0) return res
        val path = try { Uri.decode(url).lowercase().substringBefore('#').substringBefore('?') } catch (_: Throwable) { url.lowercase() }
        if (Regex("(?<![0-9a-z])4k(?![0-9a-z])").containsMatchIn(path)) return 2160
        if (Regex("(?<![0-9a-z])2k(?![0-9a-z])").containsMatchIn(path)) return 1440
        val m = Regex("(?<![0-9a-z])(2160|1440|1080|720|480|360|240)p?(?![0-9a-z])").find(path)
        return m?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    fun qualityLabel(): String {
        val q = quality()
        return when { q <= 0 -> ""; q >= 2000 -> "4K"; q >= 1400 -> "2K"; else -> "${q}p" }
    }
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
try{if(window.GP&&GP.adblock&&GP.adblock()){window.open=function(){return null}}}catch(e){}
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
function pad(){try{if(window!==window.top||!window.GP||!GP.inset)return;var n=GP.inset();if(!n)return;var s=document.getElementById('__gpPad');if(!s){s=document.createElement('style');s.id='__gpPad';(document.head||document.documentElement).appendChild(s);}var k=Math.max(1,window.innerWidth)/Math.max(1,screen.width);s.textContent='html{padding-top:'+Math.round(n*k)+'px!important;box-sizing:border-box!important}';}catch(e){}}
window.__gpPad=pad;pad();document.addEventListener('DOMContentLoaded',pad);window.addEventListener('load',pad);window.addEventListener('resize',pad);
function ab(){try{if(window!==window.top||!window.GP||!GP.adblock||!GP.adblock())return;if(document.getElementById('__gpAd'))return;var s=document.createElement('style');s.id='__gpAd';s.textContent='ins.adsbygoogle,[class~=\"adsbygoogle\"],[id^=\"google_ads\"],[id^=\"div-gpt-ad\"],[class~=\"ad\"],[class~=\"ads\"],[class~=\"ad-banner\"],[class~=\"ad-container\"],[class~=\"ad-slot\"],[class~=\"advert\"],[class~=\"advertisement\"],[class~=\"banner-ad\"],[class~=\"popunder\"],[data-ad-slot],[data-google-query-id],iframe[src*=\"doubleclick\"],iframe[src*=\"googlesyndication\"],iframe[src*=\"exoclick\"],iframe[src*=\"adsterra\"],iframe[src*=\"popads\"]{display:none!important;visibility:hidden!important;height:0!important;min-height:0!important;max-height:0!important;overflow:hidden!important}';(document.head||document.documentElement).appendChild(s);window.open=function(){return null};}catch(e){}}
ab();document.addEventListener('DOMContentLoaded',ab);
})();
"""

// نفس هزات قوائم التشغيل عند التمرير: بطيء = هزات بطيئة، سريع = هزات سريعة، وهزة عند الوصول لأعلى الصفحة أو أسفلها
private class WebScrollTicks(private val density: Float) {
    private var lastMs = 0L
    private var speed = 0f
    private var accum = 0f
    private var lastTickMs = 0L

    @Suppress("DEPRECATION")
    fun onScroll(w: WebView, y: Int, oldY: Int) {
        val delta = kotlin.math.abs(y - oldY).toFloat()
        if (delta == 0f) return
        val range = (w.contentHeight * w.scale).toInt()
        if (y <= 0 && oldY > 0) { buzz(w, false, scroll = true); return }
        if (range > 0 && oldY + w.height < range - 2 && y + w.height >= range - 2) { buzz(w, false, scroll = true); return }
        val now = android.os.SystemClock.uptimeMillis()
        if (lastMs == 0L || now - lastMs > 120L) { speed = 0f; accum = 0f }
        val dt = (now - lastMs).coerceIn(1L, 120L)
        lastMs = now
        speed = speed * 0.7f + (delta / dt * 1000f) * 0.3f
        accum += delta
        val sDp = speed / density
        val slow = 60f; val fast = 2400f
        val frac = if (sDp <= slow) 0f else if (sDp >= fast) 1f
            else (kotlin.math.ln(sDp / slow) / kotlin.math.ln(fast / slow))
        val interval = (260.0 * Math.pow(30.0 / 260.0, frac.toDouble())).toLong()
        if (accum >= 6f * density && now - lastTickMs >= interval) {
            lastTickMs = now; accum = 0f
            scrollTick(w)
        }
    }
}

// تبويب واحد بالمتصفح: صفحته (WebView) ولقطاته وحالته الخاصة
class BTab(val id: Int) {
    var web: WebView? = null
    val hits = LinkedHashMap<String, VideoHit>()
    @Volatile var pageUrl = ""
    @Volatile var clearPending = false
    var restoreUrl: String? = null   // تبويب مستعاد من الجلسة السابقة: يتحمّل أول ما تنفتح صفحته
    var home by mutableStateOf(true)
    var count by mutableIntStateOf(0)
    var progress by mutableIntStateOf(0)
    var canBack by mutableStateOf(false)
    var urlText by mutableStateOf("")
    var title by mutableStateOf("")
    var thumb by mutableStateOf<Bitmap?>(null)   // صورة مصغّرة للصفحة تظهر في شبكة التبويبات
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
    @Volatile var editing = false

    private val prefs = act.getSharedPreferences("glass", Context.MODE_PRIVATE)

    // ---------- حفظ التبويبات واستعادتها (تبقى مفتوحة حتى لو انقفل التطبيق) ----------
    private fun thumbFile(id: Int) = java.io.File(act.filesDir, "brthumb_$id.jpg")

    private fun urlOf(t: BTab): String {
        if (t.home) return ""
        val u = t.web?.url
        if (!u.isNullOrBlank() && u != "about:blank") return u
        return t.restoreUrl ?: t.pageUrl.ifBlank { t.urlText }
    }

    fun saveTabs() {
        try {
            val arr = org.json.JSONArray()
            tabs.toList().forEach { t ->
                val u = urlOf(t)
                arr.put(org.json.JSONObject().put("id", t.id).put("home", t.home || !u.startsWith("http")).put("url", u).put("title", t.title))
            }
            prefs.edit().putString("br_tabs", org.json.JSONObject().put("cur", curIdx).put("tabs", arr).toString()).apply()
        } catch (_: Throwable) {}
    }

    private fun restoreTabs(): Boolean {
        try {
            val raw = prefs.getString("br_tabs", null) ?: return false
            val o = org.json.JSONObject(raw)
            val arr = o.getJSONArray("tabs")
            var maxId = 0
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                val id = e.getInt("id")
                maxId = maxOf(maxId, id)
                val t = BTab(id)
                val u = e.optString("url", "")
                if (!e.optBoolean("home", true) && u.startsWith("http")) {
                    t.home = false
                    t.restoreUrl = u
                    t.urlText = u
                    t.pageUrl = u
                    t.title = e.optString("title", "")
                    val f = thumbFile(id)
                    if (f.exists()) t.thumb = android.graphics.BitmapFactory.decodeFile(f.absolutePath)
                }
                tabs.add(t)
            }
            if (tabs.isEmpty()) return false
            nextTabId = maxId + 1
            curIdx = o.optInt("cur", 0).coerceIn(0, tabs.size - 1)
            return true
        } catch (_: Throwable) {
            tabs.clear()
            return false
        }
    }

    init { if (!restoreTabs()) tabs.add(BTab(nextTabId++)) }

    // الهيدر العلوي ينسحب لفوق مع تمرير الصفحة لتحت، وينزل لما ترجع لفوق (0 = ظاهر كامل، 112dp = مخفي ويبقى شريط الرابط فقط)
    var headerOff by mutableFloatStateOf(0f)      // القيمة المتحركة الفعلية (تحدّثها الواجهة من headerHidden)
    var headerHidden by mutableStateOf(false)     // الهيدر مخفي؟ (يتحكم فيه تمرير الصفحة)
    private var scrollAcc = 0f
    private var lastTouchMs = 0L
    private var lastBlockToast = 0L

    // مانع الإعلانات: خيار بأعلى المتصفح (مفعّل افتراضياً)، ويتذكّره التطبيق
    @Volatile private var adOn = prefs.getBoolean("br_adblock", true)
    var adblock by mutableStateOf(adOn)
    fun toggleAdblock() {
        adOn = !adOn
        adblock = adOn
        prefs.edit().putBoolean("br_adblock", adOn).apply()
        Toast.makeText(act, if (adOn) "مانع الإعلانات: شغّال" else "مانع الإعلانات: مطفأ", Toast.LENGTH_SHORT).show()
        val t = tab
        if (!t.home) t.web?.reload()
    }

    // مكان زر الفيديوهات العائم (إزاحة بالبكسل عن مكانه الافتراضي)، يتحرك بالسحب ويتذكّره التطبيق
    var fabX by mutableFloatStateOf(prefs.getFloat("br_fab_x", 0f))
    var fabY by mutableFloatStateOf(prefs.getFloat("br_fab_y", 0f))
    fun saveFab() { prefs.edit().putFloat("br_fab_x", fabX).putFloat("br_fab_y", fabY).apply() }

    // ارتفاع الجزء العلوي اللي يغطيه الهيدر وشريط العنوان (بوحدة dp): الصفحة تبدأ تحته وتظهر خلفه وقت التمرير
    @Volatile var topInsetDp = 112
    // الصفحة صارت تبدأ من أعلى الشاشة فعلاً (خلف شريط الحالة)، والمسافة الفاضية بأعلاها (padding) تساوي ارتفاع الهيدر + شريط الرابط.
    // لما تتغير هالمسافة نعيد تطبيقها على كل التبويبات المفتوحة
    fun setTopInset(dp: Int) {
        if (dp <= 0 || dp == topInsetDp) return
        topInsetDp = dp
        for (bt in tabs) { try { bt.web?.evaluateJavascript("window.__gpPad&&window.__gpPad()", null) } catch (_: Throwable) {} }
    }
    // سطوع (0..255) لون الصفحة اللي ظاهر تحت شريط الحالة، عشان أيقونات الساعة والبطارية تبقى واضحة. -1 = غير معروف
    var pageLum by mutableFloatStateOf(-1f)
    private var lastProbeMs = 0L
    fun probePageTop(w: WebView) {
        val js = "(function(){try{function c(e){var m=(getComputedStyle(e).backgroundColor||'').match(/[\\d.]+/g);" +
            "if(!m||m.length<3)return null;if(m.length>3&&parseFloat(m[3])<0.5)return null;return 0.299*m[0]+0.587*m[1]+0.114*m[2];}" +
            "var e=document.elementFromPoint(innerWidth/2,3);while(e){var v=c(e);if(v!==null)return v;e=e.parentElement;}return 255;}catch(x){return -1}})()"
        try { w.evaluateJavascript(js) { r -> r?.toFloatOrNull()?.let { if (it >= 0f) pageLum = it } } } catch (_: Throwable) {}
    }
    var barPx by mutableIntStateOf(0)           // ارتفاع شريط العنوان الزجاجي بالبكسل (يقيسه الشريط نفسه)
    var showTabs by mutableStateOf(false)       // شبكة التبويبات ظاهرة
    var showMarks by mutableStateOf(false)      // قائمة الإشارات المرجعية ظاهرة

    // الإشارات المرجعية (بوك مارك): تنحفظ وتبقى بعد إغلاق التطبيق
    val marks = mutableStateListOf<Pair<String, String>>().apply { addAll(Bookmarks.load(act)) }
    fun isMarked(u: String) = marks.any { it.second == u }
    fun curUrl(): String = tab.web?.url?.takeIf { it.startsWith("http") } ?: tab.pageUrl
    fun toggleMark() {
        val u = curUrl()
        if (!u.startsWith("http")) return
        val i = marks.indexOfFirst { it.second == u }
        if (i >= 0) { marks.removeAt(i); Toast.makeText(act, "انشالت من الإشارات المرجعية", Toast.LENGTH_SHORT).show() }
        else {
            val ttl = tab.title.replace(Regex("[\\t\\r\\n]+"), " ").trim().ifEmpty { u }
            marks.add(0, ttl to u)
            Toast.makeText(act, "انحفظت بالإشارات المرجعية", Toast.LENGTH_SHORT).show()
        }
        Bookmarks.save(act, marks)
    }
    fun removeMark(u: String) { marks.removeAll { it.second == u }; Bookmarks.save(act, marks) }

    // يشغّل فيديو بالمشغّل الداخلي: (الرابط، عنوان الصفحة)
    var onPlay: ((String, String?) -> Unit)? = null

    private val adWords = listOf(
        "doubleclick", "googlesyndication", "googleadservices", "imasdk", "adservice", "adsystem", "adserver",
        "/ads/", "/ad/", "preroll", "pre-roll", "popads", "exoclick", "juicyads", "trafficjunky", "tsyndicate",
        "advert", "/vast", "vast.xml", "/promo/"
    )

    // مواقع الإعلانات والتتبع الإعلاني المعروفة: نقطعها كاملة لما المانع شغّال
    private val adBlockHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.", "pagead2.",
        "imasdk.googleapis.com", "2mdn.net", "adnxs.com", "taboola.com", "outbrain.com", "popads.net", "popcash.net",
        "propellerads.com", "exoclick.com", "exosrv.com", "exdynsrv.com", "realsrv.com", "juicyads.com", "trafficjunky.com",
        "trafficfactory.biz", "tsyndicate.com", "adsterra.com", "mgid.com", "revcontent.com", "criteo.com", "criteo.net",
        "amazon-adsystem.com", "moatads.com", "adsrvr.org", "rubiconproject.com", "pubmatic.com", "openx.net", "smaato.net",
        "applovin.com", "unityads.unity3d.com", "ads.yahoo.com", "advertising.com", "adform.net", "teads.tv", "clickadu.com",
        "hilltopads.net", "a-ads.com", "adcash.com", "bidswitch.net", "casalemedia.com", "spotxchange.com", "springserve.com",
        "tremorhub.com", "adskeeper.com", "ad-maven.com", "admaven.com", "profitablecpmrate.com", "highperformanceformat.com",
        "effectivegatecpm.com", "onclickads.net", "clickaine.com", "richpush.co",
        "adtng.com", "magsrv.com", "trafficstars.com", "clickadilla.com", "ero-advertising.com", "ad-delivery.net"
    )

    // النطاق الأساسي (google.com من www.google.com) عشان نعرف لو التحويل لموقع ثاني
    private fun rootDom(u: String): String {
        val p = hostOf(u.lowercase()).split('.')
        if (p.size <= 2) return p.joinToString(".")
        val tld = p[p.size - 1]; val sld = p[p.size - 2]
        return (if (tld.length == 2 && sld.length <= 3) p.takeLast(3) else p.takeLast(2)).joinToString(".")
    }

    private fun isBlocked(url: String): Boolean {
        val low = url.lowercase()
        if (!low.startsWith("http")) return false
        val host = hostOf(low)
        if (adBlockHosts.any { host.contains(it) }) return true
        return low.contains("/pagead/") || low.contains("/adserver/")
    }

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
        // ضغطة طويلة على أي رابط: قائمة زجاجية (فتح بنافذة جديدة، نسخ الرابط، نسخ نص الرابط، مشاركة)
        var lx = 0f
        var ly = 0f
        w.setOnTouchListener { _, e ->
            lastTouchMs = android.os.SystemClock.uptimeMillis()
            if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) { lx = e.x; ly = e.y }
            false
        }
        w.setOnLongClickListener { v ->
            val wv = v as WebView
            val hr = wv.hitTestResult
            val link = hr.extra ?: ""
            if ((hr.type == WebView.HitTestResult.SRC_ANCHOR_TYPE || hr.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) && link.startsWith("http")) {
                buzz(wv, false)
                @Suppress("DEPRECATION")
                val sc = if (wv.scale > 0f) wv.scale else act.resources.displayMetrics.density
                val js = "(function(x,y){try{var e=document.elementFromPoint(x,y);while(e&&e.tagName!=='A')e=e.parentElement;" +
                    "if(!e)return '';var t=(e.innerText||e.textContent||e.getAttribute('aria-label')||e.title||'');" +
                    "return t.replace(/\\s+/g,' ').trim();}catch(err){return ''}})(${lx / sc},${ly / sc})"
                wv.evaluateJavascript(js) { res ->
                    val txt = try { (org.json.JSONTokener(res).nextValue() as? String) ?: "" } catch (_: Throwable) { "" }
                    showLinkMenu(link, txt)
                }
                true
            } else false
        }
        val ticks = WebScrollTicks(act.resources.displayMetrics.density)
        w.setOnScrollChangeListener { v, _, y, _, oy ->
            if (resumed) ticks.onScroll(v as WebView, y, oy)
            // الهيدر ينسحب لفوق لما تنزل بالصفحة (بعد ما تعدّي المسافة الفاضية اللي بأعلاها)، ويرجع لما تطلع لفوق أو توصل أول الصفحة.
            // الصفحة نفسها ما تتحرك، فما في وميض ولا شريط أسود
            if (t === tab) {
                val dy = (y - oy).toFloat()
                val dn = act.resources.displayMetrics.density
                if (headerHidden) {
                    val nowMs = android.os.SystemClock.uptimeMillis()
                    if (nowMs - lastProbeMs > 500L) { lastProbeMs = nowMs; probePageTop(w) }
                }
                if (y <= 2) { scrollAcc = 0f; headerHidden = false }
                else if (dy != 0f && !editing) {
                    if ((dy > 0f) != (scrollAcc > 0f)) scrollAcc = 0f
                    scrollAcc += dy
                    if (scrollAcc > 40f * dn) { if (!headerHidden && y > 112f * dn) { headerHidden = true; probePageTop(w) }; scrollAcc = 40f * dn }
                    else if (scrollAcc < -30f * dn) { if (headerHidden) headerHidden = false; scrollAcc = -30f * dn }
                }
            }
        }
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
                WebViewCompat.addDocumentStartJavaScript(w, HOOK_JS, setOf("*"))
            else hookFallback = true
        } catch (_: Throwable) { hookFallback = true }

        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url.toString()
                if (!(u.startsWith("http://") || u.startsWith("https://"))) return true
                // منع الصفحات الإعلانية اللي تفتح لحالها: نوقف التحويل التلقائي لموقع ثاني لو ما لمست الشاشة ولا ضغطت رابط
                if (adOn && request.isForMainFrame) {
                    if (isBlocked(u)) return true
                    val cur = t.pageUrl
                    val touched = android.os.SystemClock.uptimeMillis() - lastTouchMs < 2000L
                    if (cur.startsWith("http") && !request.hasGesture() && !request.isRedirect && !touched && rootDom(cur) != rootDom(u)) {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastBlockToast > 4000L) { lastBlockToast = now; Toast.makeText(act, "تم منع تحويل تلقائي لصفحة إعلانية", Toast.LENGTH_SHORT).show() }
                        return true
                    }
                }
                return false
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                t.pageUrl = url ?: ""
                if (t === tab) headerHidden = false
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
                BrowserHistory.add(act.applicationContext, view.title, url)
                scan(t)
                updateBack(t)
                saveTabs()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) { updateBack(t) }

            // كل طلب تسويه الصفحة (فيديو، m3u8، ...) يمر من هنا، حتى طلبات الإطارات
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url.toString()
                if (adOn && !request.isForMainFrame && isBlocked(u)) {
                    return WebResourceResponse("text/plain", "utf-8", 200, "OK", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
                }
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
            override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
                val u = view.url ?: return
                if (icon != null) Favicons.put(act, Favicons.hostOf(u), icon)
            }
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
        // تبويب مستعاد من الجلسة السابقة: نحمّل صفحته أول ما ينفتح
        t.restoreUrl?.let { u -> t.restoreUrl = null; w.loadUrl(u); startScan() }
        return w
    }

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
        t.thumb = null
        t.restoreUrl = null
        try { thumbFile(t.id).delete() } catch (_: Throwable) {}
        headerHidden = false
        saveTabs()
    }

    // ---------- التبويبات ----------

    // صورة مصغّرة من الصفحة المعروضة (بدون المساحة اللي تحت الهيدر) تظهر بكرت التبويب
    fun captureThumb(t: BTab = tab) {
        val w = t.web ?: return
        if (t.home || w.width <= 0 || w.height <= 0) return
        try {
            val sc = 0.3f
            val bmp = Bitmap.createBitmap((w.width * sc).toInt().coerceAtLeast(1), (w.height * sc).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            c.scale(sc, sc)
            c.translate(0f, -topInsetDp * act.resources.displayMetrics.density)
            w.draw(c)
            t.thumb = bmp
            val f = thumbFile(t.id)
            pool.execute { try { java.io.FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 70, it) } } catch (_: Throwable) {} }
        } catch (_: Throwable) {}
    }

    fun newTab() {
        captureThumb()
        pauseWeb()
        sheet?.dismiss()
        editing = false
        tabs.add(BTab(nextTabId++))
        curIdx = tabs.size - 1
        headerHidden = false
        saveTabs()
    }

    // سحب على مستطيل الرابط: +1 = النافذة الأعلى، -1 = الأدنى. يرجّع false لو ما في نافذة بهذا الاتجاه
    fun stepTab(dir: Int): Boolean {
        val n = curIdx + dir
        if (n !in tabs.indices) return false
        switchTo(n)
        return true
    }

    fun switchTo(i: Int) {
        if (i !in tabs.indices || i == curIdx) return
        captureThumb()
        pauseWeb()
        sheet?.dismiss()
        editing = false
        curIdx = i
        headerHidden = false
        tab.web?.onResume()
        startScan()
        saveTabs()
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
        try { thumbFile(t.id).delete() } catch (_: Throwable) {}
        tabs.removeAt(i)
        if (wasCur) curIdx = i.coerceAtMost(tabs.size - 1)
        else if (i < curIdx) curIdx -= 1
        editing = false
        headerHidden = false
        startScan()
        saveTabs()
    }

    // ---------- اللقط ----------

    private inner class Js(private val t: BTab) {
        @JavascriptInterface
        fun inset(): Int = topInsetDp

        @JavascriptInterface
        fun adblock(): Boolean = adOn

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
        if (adOn && isBlocked(url)) return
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
            else if (t.hits.size >= 250) return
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
            pool.execute { probe(hit); if (hit.ok) discoverHigher(t, hit) }
        } else uiRefresh()
    }

    // أحياناً الصفحة تحمّل بس نسخة 240 وباقي الجودات (480/720/1080...) ما تنطلب إلا لو غيّرت الجودة.
    // لو رقم الجودة موجود بالرابط (240p أو _240 أو /240/) نجرّب نفس الرابط بجودات أعلى ونضيف اللي يشتغل
    private val qualRx = Regex("(?<![0-9a-zA-Z])(2160|1440|1080|720|480|360|240)(p?)(?![0-9a-zA-Z])")
    private val qualList = listOf(2160, 1440, 1080, 720, 480)

    private fun discoverHigher(t: BTab, h: VideoHit) {
        try {
            if (h.kind == "DASH") return
            val clean = h.url.substringBefore('#')
            val qi = clean.indexOf('?').let { if (it < 0) clean.length else it }
            val path = clean.substring(0, qi)
            val query = clean.substring(qi)
            // نشتغل على آخر رقم جودة بالمسار (غالباً اسم الملف/المجلد)
            val m = qualRx.findAll(path).lastOrNull() ?: return
            val cur = m.groupValues[1].toInt()
            for (q in qualList) {
                if (q <= cur) continue
                val u = path.replaceRange(m.range, q.toString() + m.groupValues[2]) + query
                if (u == h.url) continue
                val exists = synchronized(t.hits) { t.hits.containsKey(u) }
                if (!exists) addHit(t, u, -1L, false, "", h.ref)
            }
        } catch (_: Throwable) {}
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
        var qh = 0
        val t = Thread {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(h.url, WebHeaders.build(h.url, h.ref, true))
                dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
                val vw = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val vh = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val big = maxOf(vw, vh)
                qh = when {
                    big <= 0 -> 0
                    big >= 3400 -> 2160
                    big >= 2400 -> 1440
                    big >= 1800 -> 1080
                    big >= 1200 -> 720
                    big >= 800 -> 480
                    big >= 560 -> 360
                    big >= 380 -> 240
                    else -> minOf(vw, vh)
                }
                val at = if (dur > 8000L) 3_000_000L else if (dur > 0L) dur * 250L else 0L
                bmp = r.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 144)
            } catch (_: Throwable) {
            } finally { try { r.release() } catch (_: Throwable) {} }
        }
        t.isDaemon = true
        t.start()
        t.join(7_000)
        if (dur > 0L && h.durMs < 0L) h.durMs = dur
        if (qh > 0 && h.res == 0) h.res = qh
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
        val good = all.filter { it.ok && !(it.media && hostOf(it.url) in masterHosts) }
        // المقاطع القصيرة (إعلانات غالباً) وروابط الإعلانات ما تنعرض أبداً لو في فيديو حقيقي بالصفحة.
        // (لو كل اللي لقطناه قصير، نعرضها عشان ما تبقى الصفحة بدون ولا خيار)
        val real = good.filter { it.rank() == 0 }
        val shown = if (real.isNotEmpty()) real else good.filter { !it.ad }
        return shown.sortedWith(compareBy<VideoHit>({ it.rank() }, { -it.quality() }, { -it.durMs }, { -it.size }))
    }

    private fun uiRefresh() {
        handler.removeCallbacks(refreshRun)
        handler.postDelayed(refreshRun, 120)
    }

    private val refreshRun = Runnable {
        tabs.toList().forEach { tb -> tb.count = visible(tb).size }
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
        // أعلى جودة بين الفيديوهات (بدون الإعلانات والمقاطع القصيرة): تتلوّن بالأخضر الخفيف
        val real = v.filter { it.rank() == 0 }
        val top = real.maxOfOrNull { it.quality() } ?: 0
        val mark = v.size >= 2 && top > 0 && v.any { it.quality() < top }
        for (h in v) list.addView(row(h, mark && h.rank() == 0 && h.quality() == top))
    }

    // قائمة الضغطة الطويلة على الرابط: كرت زجاجي طولي صغير
    private fun showLinkMenu(url: String, text: String) {
        val d = Dialog(act)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val r = dp(26).toFloat()
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xCC3A4068.toInt(), 0xB8161A2C.toInt())).apply {
                cornerRadius = r; setStroke(dp(1), 0x55FFFFFF)
            }
            setPadding(dp(10), dp(14), dp(10), dp(12))
        }
        card.addView(TextView(act).apply {
            this.text = url
            setTextColor(0xB3FFFFFF.toInt()); textSize = 11f; maxLines = 3; ellipsize = TextUtils.TruncateAt.MIDDLE
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(dp(8), 0, dp(8), dp(10))
        })
        fun item(label: String, onClick: () -> Unit) {
            card.addView(TextView(act).apply {
                this.text = label
                setTextColor(Color.WHITE); textSize = 14f; typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                background = bg(0x1AFFFFFF, dp(14).toFloat(), 0x22FFFFFF)
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { d.dismiss(); onClick() }
            }, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(6) })
        }
        fun copy(label: String, value: String) {
            val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText(label, value))
            Toast.makeText(act, "تم النسخ", Toast.LENGTH_SHORT).show()
        }
        item("فتح في نافذة جديدة") { newTab(); open(url) }
        item("نسخ الرابط") { copy("link", url) }
        item("نسخ نص الرابط") {
            if (text.isBlank()) Toast.makeText(act, "هذا الرابط ما فيه نص", Toast.LENGTH_SHORT).show()
            else copy("text", text)
        }
        item("مشاركة") {
            try {
                val i = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"; putExtra(android.content.Intent.EXTRA_TEXT, url)
                }
                act.startActivity(android.content.Intent.createChooser(i, null))
            } catch (_: Throwable) {}
        }
        d.setContentView(card)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            // مستطيل طولي صغير (أضيق من طوله)، بدون تمويه للخلفية
            setLayout(dp(200), ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
            setDimAmount(0.35f)
        }
        d.show()
    }

    private fun pageTitle(): String = (tab.web?.title ?: "").replace(Regex("[\\t\\r\\n]+"), " ").trim()

    private fun row(h: VideoHit, best: Boolean): View {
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
        if (h.quality() > 0) info += h.qualityLabel()
        if (h.live) info += "بث مباشر"
        if (h.durMs > 0) info += fmtDur(h.durMs)
        if (h.size > 0) info += fmtSize(h.size)
        val t2 = TextView(act).apply {
            text = info.joinToString(" • "); setTextColor(0xAAFFFFFF.toInt()); textSize = 12f
            textDirection = View.TEXT_DIRECTION_LTR
        }
        val t3 = TextView(act).apply {
            val tag = when {
                h.rank() == 2 -> "إعلان محتمل"
                h.rank() == 1 -> "مقطع قصير — احتمال يكون إعلان"
                best -> "★ أعلى جودة"
                else -> ""
            }
            text = tag
            setTextColor(if (best && h.rank() == 0) 0xFF4ADE80.toInt() else 0xFFFFB454.toInt())
            textSize = 11f
            if (best && h.rank() == 0) typeface = Typeface.DEFAULT_BOLD
            visibility = if (tag.isEmpty()) View.GONE else View.VISIBLE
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
            background = if (best) bg(0x3322C55E, dp(16).toFloat(), 0x9934D399.toInt()) else bg(0x14FFFFFF, dp(16).toFloat())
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
        if (!tab.home && !showTabs) captureThumb()
        saveTabs()
        tabs.toList().forEach { t -> t.web?.let { pauseWeb(t); it.onPause() } }
        try { CookieManager.getInstance().flush() } catch (_: Throwable) {}
    }

    fun destroy() {
        saveTabs()
        handler.removeCallbacksAndMessages(null)
        sheet?.dismiss()
        pool.shutdownNow()
        tabs.toList().forEach { t ->
            t.web?.let { w -> (w.parent as? ViewGroup)?.removeView(w); try { w.destroy() } catch (_: Throwable) {} }
            t.web = null
        }
    }
}
