package com.glass.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay

// ───────────────────────────────────────────────────────────────────────────────
// زجاج بوصفة Nagram (تيليجرام، رخصة GPL، github.com/NextAlone/Nagram):
// بلور 6dp ← تشبع ×3 ← عدسة انكسار (liquid_glass_shader.agsl) ← صبغة 85% ← لمعة حواف هلالية.
// ───────────────────────────────────────────────────────────────────────────────

private const val SNAP_W = 480
private const val SNAP_H = 270
private const val SNAP_MS = 33L
private const val SATURATION = 3f
private const val BLUR_DP = 6f
private const val PAD_DP = 28f
private const val THICKNESS_DP = 11f
private const val REFRACT_INDEX = 1.5f
private const val REFRACT_INTENSITY = 1.5f   // 0.75 × (150% ÷ 75)
private const val REFRACT_ANGLE = 0f
const val GLASS_TINT_ALPHA = 0.85f
val GlassTintDark = Color(0xFF1A1A1B)

private const val LENS_SRC = """
uniform shader img;

uniform float2 center;
uniform float2 size;
uniform float4 radius;
uniform float thickness;
uniform float refract_index;
uniform float refract_intensity;
uniform float refract_angle;
uniform float4 foreground_color_premultiplied;

half sdfRect(half2 p, half4 r) {
  r.xy = (p.x > 0.0) ? r.xy : r.zw;
  r.x  = (p.y > 0.0) ? r.x  : r.y;
  half2 q = abs(p) - size + r.x;
  return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r.x;
}

half4 srcOver(half4 src, half4 dst) {
    half3 outRGB = (src.rgb + dst.rgb * (1.0 - src.a));
    float outA = src.a + (1.0 - src.a) * dst.a;
    return half4(outRGB, outA);
}

half4 main(in float2 fragCoord) {
  half2 p = fragCoord - center;
  half sdRaw = sdfRect(p, radius);
  half2 uv = fragCoord;
  // past the edge the lens goes on as at the edge: the outline clips it, but a downsampled glass is upscaled over it
  half sd = min(sdRaw, 0.0);
  half sdX = sdfRect(p + half2(1.0, 0.0), radius);
  half sdY = sdfRect(p + half2(0.0, 1.0), radius);

  half n_cos = max(thickness + sd, 0.0) / thickness;
  half n_cos2 = n_cos * n_cos;
  half n_sin = sqrt(1.0 - n_cos2);
  half2 normal_xy = half2((sdX - sdRaw) * n_cos, (sdY - sdRaw) * n_cos);
  half ca = cos(refract_angle), sa = sin(refract_angle);
  normal_xy = half2(normal_xy.x * ca - normal_xy.y * sa, normal_xy.x * sa + normal_xy.y * ca);
  half3 normal = normalize(half3(normal_xy, n_sin));

  half3 refract_vec = refract(half3(0.0, 0.0, -1.0), normal, 1.0 / refract_index);
  half h = sd < -thickness ? thickness : sqrt(sd * (-2.0 * thickness - sd));
  half refract_length = (h + 8.0 * thickness) / -refract_vec.z;

  uv += refract_vec.xy * refract_length * refract_intensity;
  // on a small shape the edge samples past the far side: stay within the shape, whatever the grid of a downsampled node
  uv = clamp(uv, center - size + 0.5, center + size - 0.5);

  return srcOver(half4(foreground_color_premultiplied), img.eval(uv));
}
"""

@androidx.annotation.RequiresApi(33)
private fun lensOn(inner: AndroidRenderEffect, w: Int, h: Int, pad: Int, corner: Float, thickness: Float): AndroidRenderEffect {
    val sh = RuntimeShader(LENS_SRC)
    sh.setFloatUniform("center", pad + w / 2f, pad + h / 2f)
    sh.setFloatUniform("size", w / 2f, h / 2f)
    sh.setFloatUniform("radius", corner, corner, corner, corner)
    sh.setFloatUniform("thickness", thickness.coerceAtMost(minOf(w, h) / 5f).coerceAtLeast(1f))
    sh.setFloatUniform("refract_index", REFRACT_INDEX)
    sh.setFloatUniform("refract_intensity", REFRACT_INTENSITY)
    sh.setFloatUniform("refract_angle", REFRACT_ANGLE)
    sh.setFloatUniform("foreground_color_premultiplied", 0f, 0f, 0f, 0f)   // الصبغة ترسمها frostPill
    return AndroidRenderEffect.createChainEffect(AndroidRenderEffect.createRuntimeShaderEffect(sh, "img"), inner)
}

@androidx.annotation.RequiresApi(31)
private fun frostFx(blur: Float, w: Int, h: Int, pad: Int, corner: Float, thickness: Float): androidx.compose.ui.graphics.RenderEffect {
    val cm = ColorMatrix().apply { setSaturation(SATURATION) }
    val sat = AndroidRenderEffect.createColorFilterEffect(ColorMatrixColorFilter(cm))
    val bl = AndroidRenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP)
    var fx = AndroidRenderEffect.createChainEffect(sat, bl)
    if (Build.VERSION.SDK_INT >= 33) {
        try { fx = lensOn(fx, w, h, pad, corner, thickness) } catch (_: Throwable) { }
    }
    return fx.asComposeRenderEffect()
}

// لمعة الحواف (GlassRim): هلال = الشكل ناقص نسخة منه مزاحة باتجاه الضوء. فوق أقوى من تحت
fun Modifier.glassRim(shape: Shape, dark: Boolean = true): Modifier = this.drawWithCache {
    val full = Path().apply { addOutline(shape.createOutline(size, layoutDirection, this@drawWithCache)) }
    val d = 0.55.dp.toPx()
    fun crescent(dy: Float): Path {
        val moved = Path().apply { addPath(full, Offset(0f, dy)) }
        return Path().apply { op(full, moved, PathOperation.Difference) }
    }
    val top = crescent(d); val bottom = crescent(-d)
    val cTop = if (dark) Color.White.copy(alpha = 0x20 / 255f) else Color.White
    val cBottom = if (dark) Color.White.copy(alpha = 0x14 / 255f) else Color.White
    onDrawWithContent { drawContent(); drawPath(top, cTop); drawPath(bottom, cBottom) }
}

fun Modifier.frostPill(shape: Shape): Modifier = this
    .background(GlassTintDark.copy(alpha = GLASS_TINT_ALPHA), shape)
    .glassRim(shape)

// عنصر زجاجي: rect مكانه بالشاشة، cornerDp نصف القطر (سالب = كبسولة كاملة)،
// alphaFn شفافية حية من حالة الواجهة، live مكانه الحي (يتبع انزلاق وتصغير الزر وقت الضغط)
class FrostItem(
    val rect: Rect?,
    val cornerDp: Float,
    val alpha: Float,
    val alphaFn: ((Float) -> Float)? = null,
    val live: (() -> Rect?)? = null
)

// سجل أزرار التحكم الزجاجية: كل زر يسجل مكانه، والخلفية المموّهة تنرسم خلفه من FrostBackdrop
class FrostCtl {
    val rects = mutableStateMapOf<String, Rect>()
    val coords = HashMap<String, LayoutCoordinates>()
    val corners = HashMap<String, Float>()
    val scales = HashMap<String, State<Float>>()
    fun remove(id: String) { rects.remove(id); coords.remove(id); corners.remove(id); scales.remove(id) }
}

val LocalFrostCtl = compositionLocalOf<FrostCtl?> { null }

// لو الزر داخل واجهة المشغّل (فيه FrostCtl) يصير فروستد جلاس، وإلا الزجاج العادي
@Composable
fun Modifier.glassOrFrost(r: Dp, frostId: String?, scale: State<Float>? = null): Modifier {
    val ctl = LocalFrostCtl.current
    if (frostId == null || ctl == null) return this.glass(r)
    DisposableEffect(ctl, frostId) { onDispose { ctl.remove(frostId) } }
    ctl.corners[frostId] = r.value
    if (scale != null) ctl.scales[frostId] = scale
    return this
        .onGloballyPositioned { ctl.coords[frostId] = it; ctl.rects[frostId] = it.boundsInRoot() }
        .frostPill(RoundedCornerShape(r))
}

@Composable
private fun FrostLayer(
    item: FrostItem, r: Rect, origin: Offset, full: IntSize, ctlH: Float,
    img: ImageBitmap, tick: () -> Int, tvW: Int, tvH: Int,
    xf: GraphicsLayerScope.() -> Unit
) {
    val density = LocalDensity.current
    val lx = Math.round(r.left - origin.x); val ly = Math.round(r.top - origin.y)
    val w = Math.round(r.width).coerceAtLeast(1); val h = Math.round(r.height).coerceAtLeast(1)
    val pad = with(density) { PAD_DP.dp.roundToPx() }
    val half = minOf(w, h) / 2f
    val cr = (if (item.cornerDp >= 0f) with(density) { item.cornerDp.dp.toPx() } else half).coerceAtMost(half)
    val blurPx = with(density) { BLUR_DP.dp.toPx() }
    val thick = with(density) { THICKNESS_DP.dp.toPx() }
    val fx = remember(w, h, cr, pad, blurPx, thick) {
        if (Build.VERSION.SDK_INT >= 31) frostFx(blurPx, w, h, pad, cr, thick) else null
    }
    if (fx == null) return
    Box(
        Modifier.offset { IntOffset(lx, ly) }
            .size(with(density) { w.toDp() }, with(density) { h.toDp() })
            .graphicsLayer {
                val lv = item.live?.invoke()
                if (lv != null && r.width > 0f && r.height > 0f) {
                    scaleX = lv.width / r.width; scaleY = lv.height / r.height
                    translationX = lv.center.x - r.center.x; translationY = lv.center.y - r.center.y
                }
                alpha = item.alpha * (item.alphaFn?.invoke(ctlH) ?: 1f)
            }
            .clip(RoundedCornerShape(cr))
    ) {
        Box(
            Modifier.layout { m, c ->
                val p = m.measure(Constraints.fixed(w + 2 * pad, h + 2 * pad))
                layout(c.maxWidth, c.maxHeight) { p.place(-pad, -pad) }
            }.graphicsLayer { renderEffect = fx; clip = true }
        ) {
            Box(
                Modifier.layout { m, c ->
                    val p = m.measure(Constraints.fixed(full.width, full.height))
                    layout(c.maxWidth, c.maxHeight) { p.place(-(lx - pad), -(ly - pad)) }
                }
            ) {
                Box(Modifier.fillMaxSize().graphicsLayer(xf).drawBehind {
                    tick()
                    val dx = ((size.width - tvW) / 2f).toInt(); val dy = ((size.height - tvH) / 2f).toInt()
                    drawImage(img, dstOffset = IntOffset(dx, dy), dstSize = IntSize(tvW, tvH),
                        filterQuality = FilterQuality.High)
                })
            }
        }
    }
}

// الخلفية الحية: لقطة من الفيديو (~30 بالثانية) تُرسم بنفس تحويل الفيديو (تدوير/تكبير) ثم تتموّه وتُقصّ على شكل كل عنصر
@Composable
fun FrostBackdrop(
    pv: PlayerView?, items: List<FrostItem>,
    xf: GraphicsLayerScope.() -> Unit, ctlRotated: Boolean = false
) {
    val live = items.filter { it.rect != null && it.alpha > 0.01f }
    val on = pv != null && live.isNotEmpty() && Build.VERSION.SDK_INT >= 31
    val bmp = remember { Bitmap.createBitmap(SNAP_W, SNAP_H, Bitmap.Config.ARGB_8888) }
    val img = remember { bmp.asImageBitmap() }
    var tick by remember { mutableIntStateOf(0) }
    var tvW by remember { mutableIntStateOf(0) }
    var tvH by remember { mutableIntStateOf(0) }
    LaunchedEffect(on, pv) {
        if (!on) return@LaunchedEffect
        while (true) {
            val tv = pv?.videoSurfaceView as? TextureView
            if (tv != null && tv.isAvailable && tv.width > 0 && tv.height > 0) {
                val ok = try { tv.getBitmap(bmp); true } catch (_: Throwable) { false }
                if (ok) { tvW = tv.width; tvH = tv.height; tick++ }
            }
            delay(SNAP_MS)
        }
    }
    var origin by remember { mutableStateOf(Offset.Zero) }
    var full by remember { mutableStateOf(IntSize.Zero) }
    Box(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot(); full = it.size }) {
        if (on && full.width > 0 && tvW > 0) {
            val ctlH = if (ctlRotated && full.height > full.width) full.width.toFloat() else full.height.toFloat()
            live.forEach { item -> FrostLayer(item, item.rect!!, origin, full, ctlH, img, { tick }, tvW, tvH, xf) }
        }
    }
}

// أثر الضغطتين: ثلاث أسهم تنطلق باتجاه التقديم (يمين) أو الإرجاع (يسار) مع +10 / -10، على كبسولة فروستد جلاس
fun skipAlpha(t: Float): Float = minOf((t / 0.12f).coerceIn(0f, 1f), ((1f - t) / 0.22f).coerceIn(0f, 1f))

// يُرسم داخل صندوق الواجهة (اللي يتدور مع الفيديو بالشاشة الكاملة)، فالأسهم تتبع الواجهة تلقائياً.
// at = مكان الإصبع بإحداثيات الشاشة، نحوّله لإحداثيات الصندوق المدوّر لو rot
@Composable
fun SkipFx(dir: Int, t: Float, at: Offset, rot: Boolean, sign: Float = 1f) {
    val a = skipAlpha(t)
    val sIn = 0.8f + 0.2f * (t / 0.18f).coerceIn(0f, 1f)
    val label = if (dir > 0) "+10" else "-10"
    @Composable fun txt() {
        val base = androidx.compose.ui.text.TextStyle(fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Box {
            Text(label, style = base.copy(brush = Brush.verticalGradient(listOf(Color.White.copy(0.5f), Color.White.copy(0.16f)))))
            Text(label, style = base.copy(color = Color.White.copy(0.8f), drawStyle = androidx.compose.ui.graphics.drawscope.Stroke(width = 2f)))
        }
    }
    Row(
        Modifier.layout { m, c ->
            val p = m.measure(Constraints())
            // الصندوق المدوّر 90° : نقطة الشاشة (x,y) تصير داخله (y, عرضُ-الشاشة... أي ارتفاعُه - x)
            val lx = if (rot) (if (sign > 0f) at.y else c.maxWidth - at.y) else at.x
            val ly = if (rot) (if (sign > 0f) c.maxHeight - at.x else at.x) else at.y
            // تقديم: على يسار الإصبع، إرجاع: على يمينه
            val gap = 76.dp.toPx() + p.width / 2f   // بعيد عن الإصبع عشان ما يتغطى بتحته
            val hw = p.width / 2f; val hh = p.height / 2f
            val cx = (lx - dir * gap).coerceIn(hw, (c.maxWidth - hw).coerceAtLeast(hw))
            val cy = (ly - 26.dp.toPx()).coerceIn(hh, (c.maxHeight - hh).coerceAtLeast(hh))
            layout(c.maxWidth, c.maxHeight) { p.place((cx - hw).toInt(), (cy - hh).toInt()) }
        }.graphicsLayer { alpha = a; scaleX = sIn; scaleY = sIn },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (dir < 0) txt()
        Row {
            for (i in 0..2) {
                val k = if (dir > 0) i else 2 - i     // ترتيب الانطلاق: السهم الأول هو الأقرب لجهة الحركة
                val p = (t * 1.7f - k * 0.2f).coerceIn(0f, 1f)
                val pulse = Math.sin(Math.PI * p).toFloat()
                Box(
                    Modifier.width(15.dp).height(34.dp).graphicsLayer {
                        alpha = 0.3f + 0.7f * pulse
                        translationX = dir * 9.dp.toPx() * p
                        scaleX = if (dir < 0) -1f else 1f
                    }.drawBehind { glassChevron() }
                )
            }
        }
        if (dir > 0) txt()
    }
}

// سهم زجاجي شفاف: جسم أبيض خفيف جداً متدرج + حد لامع رفيع، عشان يبان زجاج ولا يغطي الفيديو
private fun androidx.compose.ui.graphics.drawscope.DrawScope.glassChevron() {
    val w = size.width; val h = size.height
    val path = androidx.compose.ui.graphics.Path().apply {
        moveTo(w * 0.22f, h * 0.12f); lineTo(w * 0.82f, h * 0.5f); lineTo(w * 0.22f, h * 0.88f)
    }
    val sw = 6.dp.toPx()
    val round = { width: Float -> androidx.compose.ui.graphics.drawscope.Stroke(width, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round) }
    drawPath(path, Brush.verticalGradient(listOf(Color.White.copy(0.40f), Color.White.copy(0.12f))), style = round(sw))
    drawPath(path, Color.White.copy(alpha = 0.55f), style = round(1.2.dp.toPx()))
}

// نفس طبقة الفروستد لكن تتبع الثيم: داكن = صبغة سودا خفيفة، فاتح = صبغة بيضا
fun Modifier.frostTint(shape: Shape, dark: Boolean): Modifier = this
    .background((if (dark) GlassTintDark else Color.White).copy(alpha = GLASS_TINT_ALPHA), shape)
    .glassRim(shape, dark)

// قائمة الضغطة الطويلة (مشاركة / إعادة تسمية / حذف) بفروستد جلاس: لقطة حقيقية من النافذة (PixelCopy) مصغّرة 1/8
// فتصير ناعمة كتمويه، بتشبع 1.5، ونرسمها خلف القائمة بمكانها الصحيح، وفوقها الصبغة واللمعة والحد.
@Composable
fun FrostLongMenu(anchor: Offset, items: List<LongItem>, onDismiss: () -> Unit) {
    val pal = LocalPal.current
    val dens = LocalDensity.current
    val dir = androidx.compose.ui.platform.LocalLayoutDirection.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val gap = with(dens) { 14.dp.roundToPx() }
    val margin = with(dens) { 8.dp.roundToPx() }
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val a by androidx.compose.animation.core.animateFloatAsState(
        if (shown) 1f else 0f, androidx.compose.animation.core.tween(140), label = "lmA")
    var snap by remember { mutableStateOf<Bitmap?>(null) }
    var winSize by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT < 26) return@LaunchedEffect
        var c: android.content.Context = ctx
        while (c is android.content.ContextWrapper && c !is android.app.Activity) c = c.baseContext
        val act = c as? android.app.Activity ?: return@LaunchedEffect
        val dv = act.window.decorView
        if (dv.width <= 0 || dv.height <= 0) return@LaunchedEffect
        val bmp = Bitmap.createBitmap((dv.width / 8).coerceAtLeast(1), (dv.height / 8).coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            android.view.PixelCopy.request(act.window, bmp, { r ->
                if (r == android.view.PixelCopy.SUCCESS) { winSize = IntSize(dv.width, dv.height); snap = bmp }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
        } catch (_: Throwable) { }
    }
    val snapImg = remember(snap) { snap?.asImageBitmap() }
    val sat = remember { androidx.compose.ui.graphics.ColorMatrix().apply { setToSaturation(SATURATION) } }
    val pos = remember(anchor) { mutableStateOf(IntOffset.Zero) }
    val provider = remember(anchor) {
        object : androidx.compose.ui.window.PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: androidx.compose.ui.unit.IntRect, windowSize: IntSize,
                layoutDirection: androidx.compose.ui.unit.LayoutDirection, popupContentSize: IntSize
            ): IntOffset {
                val ax = Math.round(anchor.x); val ay = Math.round(anchor.y)
                var x = ax - popupContentSize.width - gap
                if (x < margin) x = ax + gap
                x = x.coerceIn(margin, (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin))
                val y = (ay - popupContentSize.height / 2)
                    .coerceIn(margin, (windowSize.height - popupContentSize.height - margin).coerceAtLeast(margin))
                pos.value = IntOffset(x, y)
                return IntOffset(x, y)
            }
        }
    }
    val shape = RoundedCornerShape(24.dp)
    androidx.compose.ui.window.Popup(
        popupPositionProvider = provider, onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.PopupProperties(focusable = true)
    ) {
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides dir) {
            Column(
                Modifier
                    .graphicsLayer {
                        alpha = a
                        val k = 0.9f + 0.1f * a
                        scaleX = k; scaleY = k
                    }
                    .widthIn(min = 160.dp).width(IntrinsicSize.Max)
                    .clip(shape)
                    .drawBehind {
                        val im = snapImg
                        if (im != null && winSize.width > 0) drawImage(
                            im, dstOffset = IntOffset(-pos.value.x, -pos.value.y), dstSize = winSize,
                            colorFilter = androidx.compose.ui.graphics.ColorFilter.colorMatrix(sat),
                            filterQuality = FilterQuality.High)
                    }
                    .frostTint(shape, pal.dark)
                    .padding(vertical = 6.dp)
            ) {
                items.forEach { it ->
                    Text(
                        it.label,
                        color = if (it.danger) Color(0xFFFF6B6B) else pal.text,
                        fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                        modifier = Modifier.fillMaxWidth().clickable { onDismiss(); it.onClick() }
                            .padding(horizontal = 20.dp, vertical = 13.dp)
                    )
                }
            }
        }
    }
}
