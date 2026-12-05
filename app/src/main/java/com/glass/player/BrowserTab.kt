package com.glass.player

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.delay
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalView
import kotlin.math.abs

private val IGo = mkIcon("M12 4l-1.41 1.41L16.17 11H4v2h12.17l-5.58 5.59L12 20l8-8z")
private val IRefresh = mkIcon("M17.65 6.35C16.2 4.9 14.21 4 12 4c-4.42 0-7.99 3.58-7.99 8s3.57 8 7.99 8c3.73 0 6.84-2.55 7.73-6h-2.08c-.82 2.33-3.04 4-5.65 4-3.31 0-6-2.69-6-6s2.69-6 6-6c1.66 0 3.14.69 4.22 1.78L13 11h7V4l-2.35 2.35z")
private val IShield = mkIcon("M12 1L3 5v6c0 5.55 3.84 10.74 9 12 5.16-1.26 9-6.45 9-12V5l-9-4zm-1.2 14.6l-3.6-3.6 1.4-1.4 2.2 2.2 4.6-4.6 1.4 1.4-6 6z")
private val IClose = mkIcon("M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z")

// أيقونات المواقع (favicon): نخزّنها بالذاكرة وعلى القرص، ونجيب اللي ما عندنا من الإنترنت بخلفية التطبيق
object Favicons {
    private val mem = android.util.LruCache<String, Bitmap>(120)
    private val pending = java.util.Collections.synchronizedSet(HashSet<String>())
    private val failedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val io = java.util.concurrent.Executors.newFixedThreadPool(3)
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    var ver by mutableIntStateOf(0)

    fun hostOf(url: String): String = try {
        (android.net.Uri.parse(url).host ?: "").lowercase().removePrefix("www.")
    } catch (_: Throwable) { "" }

    private fun file(ctx: Context, host: String): java.io.File {
        val d = java.io.File(ctx.filesDir, "favicons"); d.mkdirs()
        return java.io.File(d, host.replace(Regex("[^a-z0-9.\\-]"), "_") + ".png")
    }

    fun peek(ctx: Context, host: String): Bitmap? {
        if (host.isEmpty()) return null
        mem.get(host)?.let { return it }
        val f = file(ctx, host)
        if (f.exists()) {
            try {
                android.graphics.BitmapFactory.decodeFile(f.absolutePath)?.let { mem.put(host, it); return it }
            } catch (_: Throwable) {}
        }
        return null
    }

    fun put(ctx: Context, host: String, icon: Bitmap) {
        if (host.isEmpty() || icon.width < 8) return
        try {
            val b = if (icon.width > 96) Bitmap.createScaledBitmap(icon, 96, (96f * icon.height / icon.width).toInt().coerceAtLeast(1), true) else icon
            mem.put(host, b)
            val f = file(ctx, host)
            io.execute { try { java.io.FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } } catch (_: Throwable) {} }
            main.post { ver++ }
        } catch (_: Throwable) {}
    }

    private fun download(u: String): Bitmap? {
        val c = java.net.URL(u).openConnection() as java.net.HttpURLConnection
        try {
            c.connectTimeout = 6000; c.readTimeout = 6000; c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", WebHeaders.UA)
            if (c.responseCode !in 200..299) return null
            return c.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) }
        } finally { c.disconnect() }
    }

    fun request(ctx: Context, host: String) {
        if (host.isEmpty() || mem.get(host) != null) return
        val fa = failedAt[host]
        if (fa != null && System.currentTimeMillis() - fa < 10 * 60_000L) return
        if (!pending.add(host)) return
        val app = ctx.applicationContext
        io.execute {
            var bmp: Bitmap? = null
            try { bmp = download("https://www.google.com/s2/favicons?sz=64&domain=$host") } catch (_: Throwable) {}
            if (bmp == null) try { bmp = download("https://$host/favicon.ico") } catch (_: Throwable) {}
            pending.remove(host)
            if (bmp != null) put(app, host, bmp) else failedAt[host] = System.currentTimeMillis()
        }
    }
}

// أيقونة الموقع: صورة الموقع لو توفرت، وإلا دائرة فيها أول حرف من اسمه
@Composable
fun FavIcon(url: String, size: Dp = 22.dp) {
    val ctx = LocalContext.current
    val pal = LocalPal.current
    val host = remember(url) { Favicons.hostOf(url) }
    val bmp = remember(host, Favicons.ver) { Favicons.peek(ctx, host) }
    LaunchedEffect(host, bmp) { if (bmp == null) Favicons.request(ctx, host) }
    val shape = RoundedCornerShape(size * 0.3f)
    Box(
        Modifier.size(size).clip(shape).background(if (bmp != null) Color.White.copy(alpha = 0.92f) else pal.text.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center
    ) {
        if (bmp != null) {
            Image(bitmap = bmp.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(size * 0.1f))
        } else {
            Text(host.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•",
                color = pal.text, fontSize = (size.value * 0.5f).sp, fontWeight = FontWeight.Bold)
        }
    }
}

// آخر المواقع اللي فتحتها بالمتصفح الداخلي
object BrowserHistory {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("glass", Context.MODE_PRIVATE)

    fun load(ctx: Context): List<Pair<String, String>> =
        (prefs(ctx).getString("br_hist", "") ?: "").split("\n").filter { it.contains("\t") }.map {
            it.substringBefore("\t") to it.substringAfter("\t")
        }

    fun add(ctx: Context, title: String?, url: String?) {
        if (url.isNullOrBlank() || !url.startsWith("http")) return
        val t = (title ?: "").replace(Regex("[\\t\\r\\n]+"), " ").trim().ifEmpty { url }
        val u = url.replace(Regex("[\\t\\r\\n]+"), "")
        val list = listOf(t to u) + load(ctx).filter { it.second != u }
        prefs(ctx).edit().putString("br_hist", list.take(15).joinToString("\n") { "${it.first}\t${it.second}" }).apply()
    }
}

// الإشارات المرجعية (بوك مارك)
object Bookmarks {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("glass", Context.MODE_PRIVATE)

    fun load(ctx: Context): List<Pair<String, String>> =
        (prefs(ctx).getString("br_marks", "") ?: "").split("\n").filter { it.contains("\t") }.map {
            it.substringBefore("\t") to it.substringAfter("\t")
        }

    fun save(ctx: Context, list: List<Pair<String, String>>) {
        prefs(ctx).edit().putString("br_marks", list.joinToString("\n") {
            "${it.first.replace(Regex("[\\t\\r\\n]+"), " ")}\t${it.second.replace(Regex("[\\t\\r\\n]+"), "")}"
        }).apply()
    }
}

// اقتراحات الرابط: مواقع زرتها + إشاراتك المرجعية + مواقع شائعة
private class UrlSug(val title: String, val url: String, val fav: Boolean = false)

private val POPULAR_SITES = listOf(
    "YouTube" to "https://m.youtube.com", "Google" to "https://www.google.com", "Facebook" to "https://m.facebook.com",
    "X (Twitter)" to "https://x.com", "Instagram" to "https://www.instagram.com", "TikTok" to "https://www.tiktok.com",
    "Wikipedia" to "https://ar.wikipedia.org", "Twitch" to "https://m.twitch.tv", "Dailymotion" to "https://www.dailymotion.com",
    "Vimeo" to "https://vimeo.com", "Reddit" to "https://www.reddit.com", "Telegram" to "https://web.telegram.org"
)

private fun buildSuggestions(ctx: Context, q: String, marks: List<Pair<String, String>>): List<UrlSug> {
    fun norm(u: String) = u.lowercase().removePrefix("https://").removePrefix("http://").removePrefix("www.").trimEnd('/')
    val all = LinkedHashMap<String, UrlSug>()
    BrowserHistory.load(ctx).forEach { all.putIfAbsent(norm(it.second), UrlSug(it.first, it.second)) }
    marks.forEach { all.putIfAbsent(norm(it.second), UrlSug(it.first, it.second)) }
    POPULAR_SITES.forEach { all.putIfAbsent(norm(it.second), UrlSug(it.first, it.second)) }
    val ql = q.lowercase().trim()
    val favSet = marks.map { norm(it.second) }.toHashSet()
    // المفضلة (اللي عليها نجمة) تتعلّم، وتطلع قبل غيرها بنفس الدرجة
    val list = all.values.map { UrlSug(it.title, it.url, norm(it.url) in favSet) }.sortedByDescending { it.fav }
    if (ql.isEmpty()) return list.take(6)
    val hit = list.filter { norm(it.url).contains(ql) || it.title.lowercase().contains(ql) }
    // اللي يبدأ بما كتبته أول
    return (hit.filter { norm(it.url).startsWith(ql) || it.title.lowercase().startsWith(ql) } +
        hit.filterNot { norm(it.url).startsWith(ql) || it.title.lowercase().startsWith(ql) }).take(6)
}

// سطر اقتراح: أيقونة الموقع + العنوان والرابط + نجمة لو الموقع بالمفضلة
@Composable
private fun SugRow(sg: UrlSug, onClick: () -> Unit) {
    val pal = LocalPal.current
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FavIcon(sg.url, 26.dp)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(sg.title, color = pal.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sg.url, color = pal.textDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = TextStyle(textDirection = TextDirection.Ltr, fontSize = 12.sp, color = pal.textDim))
        }
        if (sg.fav) Icon(IStarOn, contentDescription = null, tint = Color(0xFFFFD60A), modifier = Modifier.padding(start = 8.dp).size(20.dp))
    }
}

// تبويب المتصفح: الصفحة الرئيسية (بحث + آخر المواقع)، وبعد الفتح يظهر المتصفح نفسه داخل التبويب مع زر الفيديوهات
@Composable
fun BrowserPage(hh: Dp, br: BrowserController) {
    val pal = LocalPal.current
    val ctx = LocalContext.current
    val focus = LocalFocusManager.current
    var hist by remember { mutableStateOf(BrowserHistory.load(ctx)) }
    var text by remember { mutableStateOf("") }
    var homeFocused by remember { mutableStateOf(false) }
    val homeSugs = remember(text, homeFocused, br.marks.size, hist) {
        if (homeFocused) buildSuggestions(ctx, text.trim(), br.marks.toList()) else emptyList()
    }
    LaunchedEffect(br.home) { if (br.home) hist = BrowserHistory.load(ctx) }
    // لو طلعنا من التبويب نوقف أي صوت يشتغل بالصفحة
    DisposableEffect(Unit) { onDispose { br.pauseWeb() } }
    val fieldColors = TextFieldDefaults.colors(
        focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
    )
    if (!br.home) {
        val dens = LocalDensity.current
        val hhPx = with(dens) { hh.toPx() }
        var areaW by remember { mutableIntStateOf(0) }
        var areaH by remember { mutableIntStateOf(0) }
        val fallbackBar = with(dens) { 70.dp.roundToPx() }
        Box(Modifier.fillMaxSize().onSizeChanged { areaW = it.width; areaH = it.height }) {
            // الصفحة تبدأ فعلياً تحت الهيدر وشريط العنوان (ما في شي منها يختفي خلفهما)،
            // ولما الهيدر ينسحب لفوق بالتمرير تكبر الصفحة وتاخذ مكانه
            // حجم الصفحة ثابت دايماً (بدون ما يتغير مع الهيدر)، والهيدر لما ينسحب أو يرجع نحرّك مكانها بس:
            // هذا اللي يمنع إعادة ترتيب الصفحة والوميض الأسود أثناء التمرير
            val collapsePx = with(dens) { 112.dp.toPx() }
            Box(Modifier.fillMaxSize().layout { m, c ->
                val bar = if (br.barPx > 0) br.barPx else fallbackBar
                val minTop = (hhPx - collapsePx + bar).roundToInt().coerceIn(0, c.maxHeight)
                val p = m.measure(Constraints.fixed(c.maxWidth, (c.maxHeight - minTop).coerceAtLeast(0)))
                layout(c.maxWidth, c.maxHeight) {
                    val top = (hhPx - br.headerOff + bar).roundToInt().coerceIn(minTop, c.maxHeight)
                    p.place(0, top)
                }
            }) {
                androidx.compose.runtime.key(br.tab.id) {
                    AndroidView(
                        factory = {
                            val w = br.web
                            (w.parent as? android.view.ViewGroup)?.removeView(w)
                            w
                        },
                        modifier = Modifier.fillMaxSize().navigationBarsPadding().imePadding()
                    )
                }
            }
            // زر الفيديوهات العائم: يتوهج لما يلقط فيديو، وتقدر تسحبه لأي مكان
            DiscoverFab(br, areaW, areaH, hhPx + (if (br.barPx > 0) br.barPx else fallbackBar))
            if (br.showTabs) TabsOverlay(hh, br) { br.showTabs = false }
            if (br.showMarks) MarksOverlay(hh, br) { br.showMarks = false }
        }
        return
    }
    fun open(u: String) = br.open(u)
    Box(Modifier.fillMaxSize()) {
    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = hh + 8.dp, bottom = 48.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            Row(Modifier.fillMaxWidth().glass(18.dp).padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextField(
                    value = text, onValueChange = { text = it }, singleLine = true,
                    placeholder = { Text("ابحث أو ادخل رابط") },
                    modifier = Modifier.weight(1f).onFocusChanged { homeFocused = it.isFocused },
                    colors = fieldColors,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Uri),
                    keyboardActions = KeyboardActions(onGo = { focus.clearFocus(); open(text) })
                )
                Box(Modifier.size(48.dp).clickable { focus.clearFocus(); open(text) }, contentAlignment = Alignment.Center) {
                    Icon(IGo, contentDescription = null, tint = pal.text, modifier = Modifier.size(22.dp))
                }
                TabsBtn(br.tabs.size) { focus.clearFocus(); br.showTabs = true }
            }
        }
        if (homeFocused) {
            item {
                val ps = RoundedCornerShape(18.dp)
                Column(Modifier.fillMaxWidth().clip(ps).background(pal.bg1.copy(alpha = 0.97f)).border(1.dp, pal.glassStroke, ps)) {
                    if (text.isNotBlank()) {
                        Row(
                            Modifier.fillMaxWidth().clickable { focus.clearFocus(); open(text.trim()) }.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("بحث: ${text.trim()}", color = pal.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    homeSugs.forEach { sg -> SugRow(sg) { focus.clearFocus(); open(sg.url) } }
                }
            }
        }
        if (!homeFocused) item {
            Text(
                "شارك أي رابط من كروم إلى Glass Player وبيفتح هنا ويلقط لك الفيديوهات، وتختار منها اللي تبيه.",
                color = pal.textDim, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
            )
        }
        if (hist.isNotEmpty() && !homeFocused) {
            item { Text("آخر المواقع", color = pal.textDim, fontSize = 13.sp, modifier = Modifier.padding(start = 4.dp, top = 8.dp)) }
            items(hist, key = { it.second }) { h ->
                Row(
                    Modifier.fillMaxWidth().liveGlass(18.dp) { open(h.second) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FavIcon(h.second, 28.dp)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(h.first, color = pal.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(h.second, color = pal.textDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (br.isMarked(h.second)) Icon(IStarOn, contentDescription = null, tint = Color(0xFFFFD60A), modifier = Modifier.padding(start = 8.dp).size(20.dp))
                }
            }
        }
    }
    if (br.showTabs) TabsOverlay(hh, br) { br.showTabs = false }
    if (br.showMarks) MarksOverlay(hh, br) { br.showMarks = false }
    }
}

// زر التبويبات: مربع صغير فيه عدد التبويبات المفتوحة
@Composable
private fun TabsBtn(n: Int, onClick: () -> Unit) {
    val pal = LocalPal.current
    Box(Modifier.size(44.dp).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(22.dp).border(1.8.dp, pal.text, RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
            Text(n.toString(), color = pal.text, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }
}

// شريط عنوان المتصفح: زجاج مثلّج فوق الصفحة (والصفحة تبدأ تحته). سحب لليسار على المستطيل = النافذة الأعلى، وكتابة الرابط تنزّل اقتراحات
@Composable
fun BoxScope.BrowserBar(
    hh: Dp, br: BrowserController, layer: androidx.compose.ui.graphics.layer.GraphicsLayer,
    frost: androidx.compose.ui.graphics.RenderEffect?, presence: () -> Float
) {
    val pal = LocalPal.current
    val focus = LocalFocusManager.current
    val ctx = LocalContext.current
    val view = LocalView.current
    val pr = presence()
    // حقل الرابط: أول ضغطة تحدد الرابط كامل (والمؤشر بآخره)
    var tfv by remember { mutableStateOf(TextFieldValue(br.urlText)) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(br.urlText) {
        if (tfv.text != br.urlText) tfv = TextFieldValue(br.urlText, TextRange(br.urlText.length))
    }
    LaunchedEffect(focused) {
        if (focused) {
            delay(120)   // نستنى لين ينتهي وضع المؤشر من اللمسة نفسها
            tfv = tfv.copy(selection = TextRange(0, tfv.text.length))
        }
    }
    val curPage = br.curUrl()
    val typedQ = tfv.text.trim().let { if (it == curPage) "" else it }
    val sugs = remember(typedQ, focused, br.marks.size) {
        if (focused) buildSuggestions(ctx, typedQ, br.marks.toList()) else emptyList()
    }
    if (br.home || br.showTabs || br.showMarks || pr < 0.02f) return
    val shape = RoundedCornerShape(18.dp)
    val fieldColors = TextFieldDefaults.colors(
        focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
    )
    val marked = br.marks.any { it.second == curPage }
    Column(
        Modifier.align(Alignment.TopStart)
            .offset { IntOffset(0, hh.roundToPx() - (br.headerOff * pr).roundToInt()) }
            .fillMaxWidth()
            .graphicsLayer { alpha = pr }
    ) {
        Column(Modifier.fillMaxWidth().onSizeChanged { br.barPx = it.height }) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                // خلفية شبه معتمة بدل التمويه الحي: تمويه صفحة الويب الشغالة كان يسبب وميض أسود
                Box(Modifier.matchParentSize().background(pal.bg1.copy(alpha = 0.88f), shape))
                Box(Modifier.matchParentSize().background(pal.glassFill, shape).border(1.dp, pal.glassStroke, shape))
                Row(
                    Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp)
                        // سحب أفقي على المستطيل: لليسار = النافذة الأعلى، لليمين = الأدنى. ونمنع سحب الحقل لتمرير الرابط
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                var tot = Offset.Zero
                                var swiping = false
                                while (true) {
                                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!ch.pressed) break
                                    tot = ch.position - down.position
                                    if (!swiping && abs(tot.x) > viewConfiguration.touchSlop * 0.8f && abs(tot.x) > abs(tot.y) * 1.2f) swiping = true
                                    if (swiping) ch.consume()
                                }
                                if (swiping) {
                                    val th = 48.dp.toPx()
                                    val dir = if (tot.x < -th) 1 else if (tot.x > th) -1 else 0
                                    if (dir != 0) {
                                        focus.clearFocus()
                                        buzz(view, !br.stepTab(dir))
                                    }
                                }
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.padding(start = 10.dp)) { FavIcon(if (curPage.startsWith("http")) curPage else "", 22.dp) }
                    TextField(
                        value = tfv, onValueChange = { tfv = it; br.urlText = it.text }, singleLine = true,
                        textStyle = TextStyle(textDirection = TextDirection.Ltr, fontSize = 14.sp),
                        modifier = Modifier.weight(1f).onFocusChanged { br.editing = it.isFocused; focused = it.isFocused },
                        colors = fieldColors,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Uri),
                        keyboardActions = KeyboardActions(onGo = { focus.clearFocus(); br.open(br.urlText) })
                    )
                    // النجمة: إضافة/إزالة الصفحة الحالية من الإشارات المرجعية
                    Box(Modifier.size(44.dp).clickable { br.toggleMark() }, contentAlignment = Alignment.Center) {
                        Icon(if (marked) IStarOn else IStarOff, contentDescription = null,
                            tint = if (marked) Color(0xFFFFD60A) else pal.text, modifier = Modifier.size(22.dp))
                    }
                    TabsBtn(br.tabs.size) { focus.clearFocus(); br.captureThumb(); br.showTabs = true }
                    Box(Modifier.size(44.dp).clickable { br.reload() }, contentAlignment = Alignment.Center) {
                        Icon(IRefresh, contentDescription = null, tint = pal.text, modifier = Modifier.size(20.dp))
                    }
                    Box(Modifier.size(44.dp).clickable { focus.clearFocus(); br.goHome() }, contentAlignment = Alignment.Center) {
                        Icon(IClose, contentDescription = null, tint = pal.text, modifier = Modifier.size(20.dp))
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(2.dp)) {
                if (br.progress in 1..99) LinearProgressIndicator(
                    progress = { br.progress / 100f }, color = pal.dot, trackColor = Color.Transparent,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        // قائمة الاقتراحات تنزل تحت المستطيل لما تبدأ تكتب (فوق الصفحة بدون ما تحرّكها)
        if (focused && (sugs.isNotEmpty() || typedQ.isNotEmpty())) {
            val ps = RoundedCornerShape(18.dp)
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(ps)
                    .background(pal.bg1.copy(alpha = 0.97f)).border(1.dp, pal.glassStroke, ps)
            ) {
                if (typedQ.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().clickable { focus.clearFocus(); br.open(typedQ) }.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("بحث: $typedQ", color = pal.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                sugs.forEach { sg -> SugRow(sg) { focus.clearFocus(); br.open(sg.url) } }
            }
        }
    }
}

// قائمة الإشارات المرجعية: بطاقات زجاجية، الضغط يفتح الصفحة وزر ✕ يزيلها
@Composable
private fun MarksOverlay(hh: Dp, br: BrowserController, onClose: () -> Unit) {
    val pal = LocalPal.current
    BackHandler(onBack = onClose)
    Box(
        Modifier.fillMaxSize().background(pal.bg1.copy(alpha = 0.97f))
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) {}
    ) {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = hh + 8.dp, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            item {
                Text("الإشارات المرجعية · ${br.marks.size}", color = pal.text, fontWeight = FontWeight.Bold, fontSize = 18.sp,
                    modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
            }
            if (br.marks.isEmpty()) item {
                Text("ما في إشارات بعد. افتح أي صفحة واضغط ★ بجانب الرابط لحفظها هنا.", color = pal.textDim, fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp))
            }
            items(br.marks.toList(), key = { it.second }) { m ->
                Row(
                    Modifier.fillMaxWidth().liveGlass(18.dp) { onClose(); br.open(m.second) },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.padding(start = 14.dp)) { FavIcon(m.second, 28.dp) }
                    Column(Modifier.weight(1f).padding(start = 12.dp, top = 12.dp, bottom = 12.dp)) {
                        Text(m.first, color = pal.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(m.second, color = pal.textDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = TextStyle(textDirection = TextDirection.Ltr, fontSize = 12.sp, color = pal.textDim))
                    }
                    Box(Modifier.size(44.dp).clickable { br.removeMark(m.second) }, contentAlignment = Alignment.Center) {
                        Icon(IClose, contentDescription = null, tint = pal.textDim, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

// زر الفيديوهات: زجاج مثلّج، يتوهج بلون نعناعي نابض لما يلقط فيديو، ويتحرك بالسحب (ويتذكّر مكانه)
@Composable
private fun BoxScope.DiscoverFab(br: BrowserController, areaW: Int, areaH: Int, topLimit: Float) {
    val pal = LocalPal.current
    val dens = LocalDensity.current
    var w by remember { mutableIntStateOf(0) }
    var h by remember { mutableIntStateOf(0) }
    val found = br.count > 0
    val mint = Color(0xFF3DF2B0)
    val glow by animateFloatAsState(if (found) 1f else 0f, tween(500), label = "fabGlow")
    val pulse by rememberInfiniteTransition(label = "fabPulse").animateFloat(
        initialValue = 0.35f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1300, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "fabP"
    )
    val endM = with(dens) { 16.dp.toPx() }
    val botM = with(dens) { 24.dp.toPx() } + WindowInsets.navigationBars.getBottom(dens)
    // حدود السحب: ما يطلع من الشاشة ولا يدخل تحت الهيدر
    val minX = -(areaW - w - endM).coerceAtLeast(0f)
    val maxX = endM
    val minY = -(areaH - h - botM - topLimit).coerceAtLeast(0f)
    val maxY = with(dens) { 16.dp.toPx() }
    Box(
        Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 24.dp)
            .offset { IntOffset(br.fabX.coerceIn(minX, maxX).roundToInt(), br.fabY.coerceIn(minY, maxY).roundToInt()) }
            .onSizeChanged { w = it.width; h = it.height }
            .pointerInput(minX, maxX, minY, maxY) {
                detectDragGestures(onDragEnd = { br.saveFab() }, onDragCancel = { br.saveFab() }) { change, drag ->
                    change.consume()
                    br.fabX = (br.fabX.coerceIn(minX, maxX) + drag.x).coerceIn(minX, maxX)
                    br.fabY = (br.fabY.coerceIn(minY, maxY) + drag.y).coerceIn(minY, maxY)
                }
            }
    ) {
        Box(
            Modifier
                .drawBehind {
                    // هالة متوهجة حول الزر (طبقات تخف تدريجياً للخارج)
                    if (glow > 0.01f) {
                        val a = glow * (0.30f + 0.55f * pulse)
                        for (i in 1..7) {
                            val e = i * 4.dp.toPx()
                            drawRoundRect(
                                mint.copy(alpha = (a * 0.17f / i).coerceIn(0f, 1f)),
                                topLeft = Offset(-e, -e), size = Size(size.width + 2 * e, size.height + 2 * e),
                                cornerRadius = CornerRadius(26.dp.toPx() + e)
                            )
                        }
                    }
                }
                .liveGlass(26.dp) { br.onFab() }
                // خلفية داكنة شبه معتمة (مو شفافة) + لمعة زجاج خفيفة + صبغة نعناعية تقوى لما يلقط فيديو
                .background(Color(0xFF10121B).copy(alpha = 0.90f))
                .background(Brush.linearGradient(listOf(Color.White.copy(alpha = 0.14f), Color.White.copy(alpha = 0.02f))))
                .background(Brush.verticalGradient(listOf(mint.copy(alpha = 0.34f * glow), mint.copy(alpha = 0.10f * glow))))
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Text(
                if (found) "▶  الفيديوهات · ${br.count}" else "▶  ما لقطت فيديو",
                color = pal.text, fontWeight = FontWeight.Bold, fontSize = 15.sp
            )
        }
    }
}

// التبويبات المفتوحة: شبكة بطاقات مستطيلة مثل كروم (عنوان + زر إغلاق + صورة مصغّرة للصفحة)
@Composable
private fun TabsOverlay(hh: Dp, br: BrowserController, onClose: () -> Unit) {
    val pal = LocalPal.current
    BackHandler(onBack = onClose)
    Box(
        Modifier.fillMaxSize().background(pal.bg1.copy(alpha = 0.97f))
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) {}
    ) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = hh + 8.dp, bottom = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("التبويبات · ${br.tabs.size}", color = pal.text, fontWeight = FontWeight.Bold, fontSize = 18.sp,
                        modifier = Modifier.weight(1f).padding(start = 4.dp))
                    Box(Modifier.liveGlass(20.dp) { br.newTab(); onClose() }.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text("＋  تبويب جديد", color = pal.text, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            gridItemsIndexed(br.tabs, key = { _, t -> t.id }) { i, t ->
                TabCard(t, i == br.curIdx, onClick = { br.switchTo(i); onClose() }, onClose = { br.closeTab(i) })
            }
        }
    }
}

@Composable
private fun TabCard(t: BTab, sel: Boolean, onClick: () -> Unit, onClose: () -> Unit) {
    val pal = LocalPal.current
    val shape = RoundedCornerShape(16.dp)
    val title = if (t.home) "صفحة جديدة" else t.title.ifBlank { t.urlText }
    Column(
        Modifier.fillMaxWidth().aspectRatio(0.8f)
            .glass(16.dp)
            .then(if (sel) Modifier.border(2.dp, pal.dot, shape) else Modifier)
            .clickable(onClick = onClick)
    ) {
        Row(Modifier.fillMaxWidth().height(40.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!t.home) { FavIcon(t.urlText, 16.dp); Box(Modifier.size(6.dp)) }
            Text(title, color = pal.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Box(Modifier.size(38.dp).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                Icon(IClose, contentDescription = null, tint = pal.textDim, modifier = Modifier.size(16.dp))
            }
        }
        Box(
            Modifier.fillMaxWidth().weight(1f).padding(start = 6.dp, end = 6.dp, bottom = 6.dp)
                .clip(RoundedCornerShape(11.dp)).background(Color.Black.copy(alpha = 0.22f)),
            contentAlignment = Alignment.Center
        ) {
            val b = t.thumb
            if (!t.home && b != null) {
                Image(bitmap = b.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop,
                    alignment = Alignment.TopCenter, modifier = Modifier.fillMaxSize())
            } else {
                Text(
                    if (t.home) "＋" else (title.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•"),
                    color = pal.textDim, fontSize = 34.sp, fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
