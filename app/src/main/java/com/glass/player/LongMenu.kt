package com.glass.player

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlin.math.roundToInt

// مكان آخر لمسة على عنصر (نسجّله بدون ما نستهلك اللمسة) عشان القائمة تنبثق عند الإصبع
class PressPos {
    var local: Offset = Offset.Zero
    var coords: LayoutCoordinates? = null
    fun root(): Offset = coords?.takeIf { it.isAttached }?.localToRoot(local) ?: local
}

fun Modifier.trackPress(p: PressPos): Modifier = this
    .onGloballyPositioned { p.coords = it }
    .pointerInput(Unit) {
        awaitEachGesture {
            val d = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            p.local = d.position
        }
    }

class LongItem(val label: String, val danger: Boolean = false, val onClick: () -> Unit)

// قائمة زجاجية صغيرة تنبثق على يسار الإصبع، وإذا ما في مكان على اليسار (الإصبع بأقصى اليسار) تنبثق على يمينه
@Composable
fun GlassLongMenu(anchor: Offset, items: List<LongItem>, onDismiss: () -> Unit) {
    val pal = LocalPal.current
    val dens = androidx.compose.ui.platform.LocalDensity.current
    val dir = LocalLayoutDirection.current
    val gap = with(dens) { 14.dp.roundToPx() }
    val margin = with(dens) { 8.dp.roundToPx() }
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val a by animateFloatAsState(if (shown) 1f else 0f, tween(140), label = "lmA")
    val provider = remember(anchor) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize
            ): IntOffset {
                val ax = anchor.x.roundToInt()
                val ay = anchor.y.roundToInt()
                var x = ax - popupContentSize.width - gap
                if (x < margin) x = ax + gap
                x = x.coerceIn(margin, (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin))
                val y = (ay - popupContentSize.height / 2)
                    .coerceIn(margin, (windowSize.height - popupContentSize.height - margin).coerceAtLeast(margin))
                return IntOffset(x, y)
            }
        }
    }
    val shape = RoundedCornerShape(20.dp)
    Popup(popupPositionProvider = provider, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        CompositionLocalProvider(LocalLayoutDirection provides dir) {
            Column(
                Modifier
                    .graphicsLayer {
                        alpha = a
                        val k = 0.9f + 0.1f * a
                        scaleX = k; scaleY = k
                        transformOrigin = TransformOrigin(0.5f, 0.5f)
                    }
                    .widthIn(min = 160.dp).width(IntrinsicSize.Max)
                    .clip(shape).background(pal.bg1.copy(alpha = 0.95f)).border(1.dp, pal.glassStroke, shape)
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

// نافذة إعادة تسمية بسيطة (الاسم بدون الامتداد، والامتداد يبقى ثابت)
@Composable
fun GlassRenameDialog(base: String, ext: String, onDone: (String) -> Unit, onCancel: () -> Unit) {
    val pal = LocalPal.current
    var tv by remember(base) { mutableStateOf(TextFieldValue(base, TextRange(0, base.length))) }
    val fr = remember { FocusRequester() }
    LaunchedEffect(Unit) { fr.requestFocus() }
    val shape = RoundedCornerShape(24.dp)
    Dialog(onDismissRequest = onCancel) {
        Column(Modifier.fillMaxWidth().clip(shape).background(pal.bg1).border(1.dp, pal.glassStroke, shape).padding(20.dp)) {
            Text("إعادة التسمية", color = pal.text, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Spacer(Modifier.height(12.dp))
            TextField(
                value = tv, onValueChange = { tv = it }, singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(fr),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = pal.text.copy(alpha = 0.08f), unfocusedContainerColor = pal.text.copy(alpha = 0.08f),
                    focusedTextColor = pal.text, unfocusedTextColor = pal.text, cursorColor = pal.text,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onDone(tv.text) })
            )
            if (ext.isNotEmpty()) Text("الامتداد يبقى ثابت: \u200E.$ext", color = pal.textDim, fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp, start = 4.dp))
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.weight(1f).height(46.dp).glass(14.dp).clickable(onClick = onCancel), contentAlignment = Alignment.Center) {
                    Text("إلغاء", color = pal.text, fontWeight = FontWeight.SemiBold)
                }
                Box(Modifier.weight(1f).height(46.dp).glass(14.dp).clickable { onDone(tv.text) }, contentAlignment = Alignment.Center) {
                    Text("حفظ", color = pal.text, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

// مشاركة فيديو من المعرض
fun shareVideoUri(ctx: Context, uriStr: String) {
    try {
        val u = Uri.parse(uriStr)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = ctx.contentResolver.getType(u) ?: "video/*"
            putExtra(Intent.EXTRA_STREAM, u)
            clipData = ClipData.newRawUri("", u)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val ch = Intent.createChooser(i, null)
        if (ctx !is android.app.Activity) ch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(ch)
    } catch (_: Throwable) {
        Toast.makeText(ctx, "ما قدرت أشارك الملف", Toast.LENGTH_SHORT).show()
    }
}
