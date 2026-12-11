package com.glass.player

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Dialog
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.geometry.Offset
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val IDlPause = mkIcon("M6 19h4V5H6v14zm8-14v14h4V5h-4z")
private val IDlPlay = mkIcon("M8 5v14l11-7z")
private val IDlMore = mkIcon("M12 8c1.1 0 2-.9 2-2s-.9-2-2-2-2 .9-2 2 .9 2 2 2zm0 2c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm0 6c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2z")
private val IDlClose = mkIcon("M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z")

// قائمة التنزيلات (قائمة عمودية): الجاري والمنتظر والمكتمل. الضغط على المكتمل يشغّله
@Composable
fun DownloadsPage(hh: Dp, onPlay: (Channel) -> Unit, onOpenPage: (String) -> Unit) {
    val pal = LocalPal.current
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { Downloads.init(ctx.applicationContext) }
    val list = Downloads.items
    var renaming by remember { mutableStateOf<DlItem?>(null) }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = hh + 8.dp, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            items(list, key = { it.id }) { d ->
                DlRow(d,
                    onPlay = { if (d.state == 2 && d.uri.isNotEmpty()) onPlay(Channel(d.name, d.uri)) },
                    onToggle = { d.state = if (d.state == 5) 0 else 5 },
                    onAction = {
                        if (d.state == 0 || d.state == 1 || d.state == 5) DownloadService.cancel(ctx, d.id)
                        else Downloads.remove(ctx, d)
                    },
                    onShare = { shareDl(ctx, d) },
                    onRename = { renaming = d },
                    onOpenPage = {
                        if (d.page.isNotBlank()) onOpenPage(d.page)
                        else Toast.makeText(ctx, "ما في صفحة محفوظة لهذا التنزيل (تنحفظ مع التنزيلات الجديدة)", Toast.LENGTH_SHORT).show()
                    },
                    onRemove = {
                        Downloads.remove(ctx, d)
                        Toast.makeText(ctx, "انشال من القائمة (الملف باقي بالمعرض)", Toast.LENGTH_SHORT).show()
                    })
            }
        }
        if (list.isEmpty()) Text(
            "ما في تنزيلات بعد.\nافتح أي فيديو من رابط ويب واضغط زر التحميل من قائمة ⋮",
            color = pal.textDim, textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.Center).padding(32.dp)
        )
    }
    renaming?.let { r ->
        RenameDialog(r,
            onDone = { nm ->
                val err = Downloads.rename(ctx.applicationContext, r, nm)
                if (err != null) Toast.makeText(ctx, err, Toast.LENGTH_SHORT).show()
                renaming = null
            },
            onCancel = { renaming = null })
    }
}

private fun shareDl(ctx: Context, d: DlItem) {
    try {
        val u = Uri.parse(d.uri)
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

// نافذة إعادة التسمية: الامتداد يبقى ثابت، والاسم كله محدد أول ما تنفتح
@Composable
private fun RenameDialog(d: DlItem, onDone: (String) -> Unit, onCancel: () -> Unit) {
    val pal = LocalPal.current
    val base = remember(d.id) { if (d.fileName.contains('.')) d.fileName.substringBeforeLast('.') else d.fileName }
    val ext = if (d.fileName.contains('.')) "." + d.fileName.substringAfterLast('.') else ""
    var tv by remember(d.id) { mutableStateOf(TextFieldValue(base, TextRange(0, base.length))) }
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
            if (ext.isNotEmpty()) Text("الامتداد يبقى ثابت: \u200E$ext", color = pal.textDim, fontSize = 12.sp,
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

// شريط التنزيل: الصورة المصغّرة تملأ الجهة اليسرى (والمدة بزاويتها اليمنى السفلى)، والنص بجانبها، وزر ⋮ أو ✕ بالجهة اليمنى
@Composable
private fun DlRow(
    d: DlItem, onPlay: () -> Unit, onToggle: () -> Unit, onAction: () -> Unit,
    onShare: () -> Unit, onRename: () -> Unit, onOpenPage: () -> Unit, onRemove: () -> Unit
) {
    val pal = LocalPal.current
    val ctx = LocalContext.current
    val dir = LocalLayoutDirection.current
    // اسم الملف بالامتداد والمدة للتنزيلات القديمة اللي ما عندها
    LaunchedEffect(d.id, d.state) { Downloads.ensureMeta(ctx.applicationContext, d) }
    val converting = d.state == 1 && d.note.isNotEmpty() && (d.pct >= 100 || d.bytes == 0L) && d.note != "جاري الاتصال…"
    var menu by remember { mutableStateOf(false) }
    // الضغطة الطويلة: قائمة صغيرة تنبثق عند الإصبع (على يساره، أو على يمينه لو الإصبع بأقصى اليسار)
    val pp = remember { PressPos() }
    var lp by remember { mutableStateOf<Offset?>(null) }
    val base = Modifier.fillMaxWidth().height(92.dp)
    // الترتيب الفعلي (يسار ← يمين) ثابت مهما كان اتجاه اللغة: صورة، نص، زر
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            if (d.state == 2) base.trackPress(pp).liveGlassLc(18.dp, onPlay) { lp = pp.root() } else base.glass(18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.width(132.dp).fillMaxHeight().background(Color.Black.copy(alpha = 0.28f)), contentAlignment = Alignment.Center) {
                when (d.state) {
                    2 -> {
                        val thumb = if (d.uri.isNotEmpty()) rememberThumb(d.uri) else null
                        if (thumb != null) Image(thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        else Icon(IDlPlay, contentDescription = null, tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(30.dp))
                        if (d.durMs > 0L) Text(
                            fmtDur(d.durMs), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium,
                            modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp)
                                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    0, 1, 5 -> {
                        if (converting) CircularProgressIndicator(color = pal.text, strokeWidth = 2.5.dp, modifier = Modifier.size(26.dp))
                        else Box(Modifier.size(56.dp).clickable(onClick = onToggle), contentAlignment = Alignment.Center) {
                            Icon(if (d.state == 5) IDlPlay else IDlPause, contentDescription = null, tint = pal.text, modifier = Modifier.size(28.dp))
                        }
                    }
                    else -> Text("!", color = pal.textDim, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                }
            }
            // النص يرجع لاتجاه اللغة الأصلي (عربي من اليمين)
            CompositionLocalProvider(LocalLayoutDirection provides dir) {
                Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.Center) {
                    val fn = d.fileName
                    if (d.state == 2 && fn.contains('.')) {
                        // الامتداد يبقى ظاهر دايماً بالنهاية، والاسم هو اللي ينقص لو طويل
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(cleanName(fn.substringBeforeLast('.')), color = pal.text, fontWeight = FontWeight.SemiBold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            Text("\u200E." + fn.substringAfterLast('.'), color = pal.text, fontWeight = FontWeight.SemiBold,
                                maxLines = 1, softWrap = false)
                        }
                    } else Text(cleanName(d.name), color = pal.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    Text(dlStatus(d), color = pal.textDim, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (d.state == 1 || d.state == 5) {
                        Spacer(Modifier.height(8.dp))
                        val frac by animateFloatAsState(if (d.pct >= 0) d.pct / 100f else 0.3f, tween(400), label = "dlp")
                        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(pal.text.copy(alpha = 0.15f))) {
                            Box(Modifier.fillMaxWidth(frac.coerceIn(0f, 1f)).fillMaxHeight().background(pal.dot, RoundedCornerShape(2.dp)))
                        }
                    }
                }
            }
            if (d.state == 2) {
                Box {
                    Box(Modifier.size(44.dp).clickable { menu = true }, contentAlignment = Alignment.Center) {
                        Icon(IDlMore, contentDescription = null, tint = pal.text, modifier = Modifier.size(22.dp))
                    }
                    CompositionLocalProvider(LocalLayoutDirection provides dir) {
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("مشاركة") }, onClick = { menu = false; onShare() })
                            DropdownMenuItem(text = { Text("إعادة التسمية") }, onClick = { menu = false; onRename() })
                            DropdownMenuItem(text = { Text("فتح صفحة الفيديو") }, onClick = { menu = false; onOpenPage() })
                            DropdownMenuItem(text = { Text("إزالة من القائمة") }, onClick = { menu = false; onRemove() })
                        }
                    }
                }
            } else {
                Box(Modifier.size(44.dp).clickable(onClick = onAction), contentAlignment = Alignment.Center) {
                    Icon(IDlClose, contentDescription = null, tint = pal.textDim, modifier = Modifier.size(20.dp))
                }
            }
        }
        lp?.let { a ->
            CompositionLocalProvider(LocalLayoutDirection provides dir) {
                GlassLongMenu(a, listOf(
                    LongItem("مشاركة") { onShare() },
                    LongItem("إعادة التسمية") { onRename() },
                    LongItem("فتح صفحة الفيديو") { onOpenPage() },
                    LongItem("إزالة من القائمة", danger = true) { onRemove() }
                ), onDismiss = { lp = null })
            }
        }
    }
}

private fun dlStatus(d: DlItem): String = when (d.state) {
    0 -> "بالانتظار…"
    1 -> {
        val busy = d.note.isNotEmpty() && (d.pct >= 100 || d.bytes == 0L)
        if (busy) d.note
        else {
            val sp = if (d.speed > 0L) "  •  ${fmtSize(d.speed)}/s" else ""
            val tot = if (d.total > 0L) " / ${if (d.estimated) "~" else ""}${fmtSize(d.total)}" else ""
            (if (d.pct >= 0) "${d.pct}%  •  " else "") + fmtSize(d.bytes) + tot + sp
        }
    }
    5 -> "متوقف مؤقتاً  •  " + (if (d.pct >= 0) "${d.pct}%  •  " else "") + fmtSize(d.bytes) + (if (d.total > 0L) " / ${if (d.estimated) "~" else ""}${fmtSize(d.total)}" else "")
    2 -> listOfNotNull(
        fmtSize(d.bytes),
        if (d.doneAt > 0L) fmtDay(d.doneAt) else null
    ).joinToString("  •  ")
    3 -> "فشل: ${d.note}"
    else -> "ملغي"
}

// اليوم / أمس / التاريخ (بدون وقت)
private fun fmtDay(t: Long): String {
    fun key(c: Calendar) = c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR)
    val c = Calendar.getInstance().apply { timeInMillis = t }
    val today = key(Calendar.getInstance())
    val yest = key(Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) })
    return when (key(c)) {
        today -> "اليوم"
        yest -> "أمس"
        else -> SimpleDateFormat("d/M/yyyy", Locale.US).format(Date(t))
    }
}
