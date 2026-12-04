package com.glass.player

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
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
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val IGo = mkIcon("M12 4l-1.41 1.41L16.17 11H4v2h12.17l-5.58 5.59L12 20l8-8z")
private val IRefresh = mkIcon("M17.65 6.35C16.2 4.9 14.21 4 12 4c-4.42 0-7.99 3.58-7.99 8s3.57 8 7.99 8c3.73 0 6.84-2.55 7.73-6h-2.08c-.82 2.33-3.04 4-5.65 4-3.31 0-6-2.69-6-6s2.69-6 6-6c1.66 0 3.14.69 4.22 1.78L13 11h7V4l-2.35 2.35z")
private val IClose = mkIcon("M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z")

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

// تبويب المتصفح: الصفحة الرئيسية (بحث + آخر المواقع)، وبعد الفتح يظهر المتصفح نفسه داخل التبويب مع زر الفيديوهات
@Composable
fun BrowserPage(hh: Dp, br: BrowserController) {
    val pal = LocalPal.current
    val ctx = LocalContext.current
    val focus = LocalFocusManager.current
    var hist by remember { mutableStateOf(BrowserHistory.load(ctx)) }
    var text by remember { mutableStateOf("") }
    var showTabs by remember { mutableStateOf(false) }
    LaunchedEffect(br.home) { if (br.home) hist = BrowserHistory.load(ctx) }
    // لو طلعنا من التبويب نوقف أي صوت يشتغل بالصفحة
    DisposableEffect(Unit) { onDispose { br.pauseWeb() } }
    val fieldColors = TextFieldDefaults.colors(
        focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
    )
    if (!br.home) {
        val dens = LocalDensity.current
        var boxSize by remember { mutableStateOf(IntSize.Zero) }
        Box(Modifier.fillMaxSize().onSizeChanged { boxSize = it }) {
            // الصفحة تمتد تحت الهيدر الزجاجي وشريط العنوان (وتظهر خلفهم عند النزول)، وتبدأ تحتهم بمسافة علوية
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
            Column(
                Modifier.fillMaxWidth().align(Alignment.TopStart)
                    .onSizeChanged { br.topPadDp = (it.height / dens.density).toInt(); br.applyTopPad() }
                    .padding(top = hh)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).glass(18.dp).padding(start = 4.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextField(
                        value = br.urlText, onValueChange = { br.urlText = it }, singleLine = true,
                        textStyle = TextStyle(textDirection = TextDirection.Ltr, fontSize = 14.sp),
                        modifier = Modifier.weight(1f).onFocusChanged { br.editing = it.isFocused },
                        colors = fieldColors,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Uri),
                        keyboardActions = KeyboardActions(onGo = { focus.clearFocus(); br.open(br.urlText) })
                    )
                    AdBtn(br)
                    TabsBtn(br.tabs.size) { focus.clearFocus(); br.snapshot(); showTabs = true }
                    Box(Modifier.size(44.dp).clickable { br.reload() }, contentAlignment = Alignment.Center) {
                        Icon(IRefresh, contentDescription = null, tint = pal.text, modifier = Modifier.size(20.dp))
                    }
                    Box(Modifier.size(44.dp).clickable { focus.clearFocus(); br.goHome() }, contentAlignment = Alignment.Center) {
                        Icon(IClose, contentDescription = null, tint = pal.text, modifier = Modifier.size(20.dp))
                    }
                }
                Box(Modifier.fillMaxWidth().height(2.dp)) {
                    if (br.progress in 1..99) LinearProgressIndicator(
                        progress = { br.progress / 100f }, color = pal.dot, trackColor = Color.Transparent,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            VideoFab(br, boxSize, with(dens) { (hh + 70.dp).toPx() })
            if (showTabs) TabsOverlay(hh, br) { showTabs = false }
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
                    modifier = Modifier.weight(1f),
                    colors = fieldColors,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Uri),
                    keyboardActions = KeyboardActions(onGo = { focus.clearFocus(); open(text) })
                )
                Box(Modifier.size(48.dp).clickable { focus.clearFocus(); open(text) }, contentAlignment = Alignment.Center) {
                    Icon(IGo, contentDescription = null, tint = pal.text, modifier = Modifier.size(22.dp))
                }
                AdBtn(br)
                TabsBtn(br.tabs.size) { focus.clearFocus(); showTabs = true }
            }
        }
        item {
            Text(
                "شارك أي رابط من كروم إلى Glass Player وبيفتح هنا ويلقط لك الفيديوهات، وتختار منها اللي تبيه.",
                color = pal.textDim, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
            )
        }
        if (hist.isNotEmpty()) {
            item { Text("آخر المواقع", color = pal.textDim, fontSize = 13.sp, modifier = Modifier.padding(start = 4.dp, top = 8.dp)) }
            items(hist, key = { it.second }) { h ->
                Column(
                    Modifier.fillMaxWidth().liveGlass(18.dp) { open(h.second) }
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Text(h.first, color = pal.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(h.second, color = pal.textDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    if (showTabs) TabsOverlay(hh, br) { showTabs = false }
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

private val IShield = mkIcon("M12 1L3 5v6c0 5.55 3.84 10.74 9 12 5.16-1.26 9-6.45 9-12V5l-9-4z")

// زر حجب الإعلانات: أخضر لما يكون مفعّل
@Composable
private fun AdBtn(br: BrowserController) {
    val pal = LocalPal.current
    Box(Modifier.size(44.dp).clickable { br.toggleAdBlock() }, contentAlignment = Alignment.Center) {
        Icon(IShield, contentDescription = null, tint = if (br.adBlock) Color(0xFF34D399) else pal.textDim.copy(alpha = 0.6f), modifier = Modifier.size(21.dp))
    }
}

// زر الفيديوهات العائم: زجاج مثلّج، يتوهج بالأخضر لما يلقط فيديو، وتقدر تسحبه لأي مكان
@Composable
private fun BoxScope.VideoFab(br: BrowserController, parent: IntSize, topPx: Float) {
    val pal = LocalPal.current
    val dens = LocalDensity.current
    val found = br.count > 0
    val glow = Color(0xFF34D399)
    val inf = rememberInfiniteTransition(label = "fab")
    val pulse by inf.animateFloat(0.35f, 1f, infiniteRepeatable(tween(1300, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pulse")
    val on by animateFloatAsState(if (found) 1f else 0f, tween(400), label = "fabOn")
    val g = on * pulse
    var btn by remember { mutableStateOf(IntSize.Zero) }
    val padX = with(dens) { 32.dp.toPx() }
    val padY = with(dens) { 24.dp.toPx() } + WindowInsets.navigationBars.getBottom(dens)
    val shape = RoundedCornerShape(26.dp)
    Box(
        Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 24.dp)
            .offset { IntOffset(br.fabX.roundToInt(), br.fabY.roundToInt()) }
            .onSizeChanged { btn = it }
            .pointerInput(parent, btn, topPx) {
                detectDragGestures(onDragEnd = { br.saveFab() }, onDragCancel = { br.saveFab() }) { change, amt ->
                    change.consume()
                    val minX = -(parent.width - btn.width - padX).coerceAtLeast(0f)
                    val minY = -(parent.height - btn.height - padY - topPx).coerceAtLeast(0f)
                    br.fabX = (br.fabX + amt.x).coerceIn(minX, 0f)
                    br.fabY = (br.fabY + amt.y).coerceIn(minY, 0f)
                }
            }
            .drawBehind {
                if (g > 0.01f) drawCircle(
                    Brush.radialGradient(listOf(glow.copy(alpha = 0.55f * g), Color.Transparent), center = center, radius = size.maxDimension),
                    radius = size.maxDimension
                )
            }
            .clip(shape)
            .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.30f), Color.White.copy(alpha = 0.10f))))
            .border(1.2.dp, Brush.linearGradient(listOf(Color.White.copy(alpha = 0.8f), glow.copy(alpha = 0.25f + 0.6f * g), Color.White.copy(alpha = 0.25f))), shape)
            .clickable { br.onFab() }
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(if (found) glow else pal.textDim.copy(alpha = 0.5f), CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(
                if (found) "الفيديوهات · ${br.count}" else "ما لقطت فيديو",
                color = pal.text, fontWeight = FontWeight.Bold, fontSize = 15.sp
            )
        }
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

// شبكة التبويبات المفتوحة (بطاقات مستطيلة مثل كروم): اختيار، إغلاق، أو تبويب جديد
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
            itemsIndexed(br.tabs, key = { _, t -> t.id }) { i, t ->
                TabCard(t, i == br.curIdx, onClick = { br.switchTo(i); onClose() }, onClose = { br.closeTab(i) })
            }
        }
    }
}

// بطاقة تبويب: العنوان وزر الإغلاق فوق، ولقطة الصفحة تحتهم
@Composable
private fun TabCard(t: BTab, sel: Boolean, onClick: () -> Unit, onClose: () -> Unit) {
    val pal = LocalPal.current
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier.fillMaxWidth().aspectRatio(0.78f).liveGlass(16.dp, onClick)
            .then(if (sel) Modifier.border(2.dp, pal.dot, shape) else Modifier)
    ) {
        Row(Modifier.fillMaxWidth().height(36.dp).padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (t.home) "صفحة جديدة" else t.title.ifBlank { t.urlText },
                color = pal.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Box(Modifier.size(34.dp).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                Icon(IClose, contentDescription = null, tint = pal.textDim, modifier = Modifier.size(16.dp))
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black.copy(alpha = 0.25f)), contentAlignment = Alignment.Center) {
            val pv = t.preview
            if (pv != null && !t.home) Image(pv, contentDescription = null, contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter, modifier = Modifier.fillMaxSize())
            else Text(
                if (t.home) "＋" else (t.urlText.removePrefix("https://").removePrefix("http://").removePrefix("www.").firstOrNull()?.uppercase() ?: "•"),
                color = pal.textDim, fontSize = 28.sp
            )
        }
    }
}
