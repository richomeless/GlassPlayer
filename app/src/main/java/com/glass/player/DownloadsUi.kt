package com.glass.player

import android.widget.Toast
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
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val IDlPause = mkIcon("M6 19h4V5H6v14zm8-14v14h4V5h-4z")
private val IDlPlay = mkIcon("M8 5v14l11-7z")
private val IDlClose = mkIcon("M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z")

// قائمة التنزيلات (قائمة عمودية): الجاري والمنتظر والمكتمل. الضغط على المكتمل يشغّله
@Composable
fun DownloadsPage(hh: Dp, onPlay: (Channel) -> Unit) {
    val pal = LocalPal.current
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { Downloads.init(ctx.applicationContext) }
    val list = Downloads.items
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = hh + 8.dp, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            items(list, key = { it.id }) { d ->
                DlRow(d,
                    onPlay = { if (d.state == 2 && d.uri.isNotEmpty()) onPlay(Channel(d.name, d.uri)) },
                    onToggle = { d.state = if (d.state == 5) 0 else 5 },
                    onAction = {
                        if (d.state == 0 || d.state == 1 || d.state == 5) DownloadService.cancel(ctx, d.id)
                        else {
                            Downloads.remove(ctx, d)
                            if (d.state == 2) Toast.makeText(ctx, "انشال من القائمة (الملف باقي بالمعرض)", Toast.LENGTH_SHORT).show()
                        }
                    })
            }
        }
        if (list.isEmpty()) Text(
            "ما في تنزيلات بعد.\nافتح أي فيديو من رابط ويب واضغط زر التحميل من قائمة ⋮",
            color = pal.textDim, textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.Center).padding(32.dp)
        )
    }
}

@Composable
private fun DlRow(d: DlItem, onPlay: () -> Unit, onToggle: () -> Unit, onAction: () -> Unit) {
    val pal = LocalPal.current
    val active = d.state == 0 || d.state == 1
    val ctx = LocalContext.current
    // اسم الملف بالامتداد والمدة للتنزيلات القديمة اللي ما عندها
    LaunchedEffect(d.id, d.state) { Downloads.ensureMeta(ctx.applicationContext, d) }
    val base = Modifier.fillMaxWidth()
    Row(
        (if (d.state == 2) base.liveGlass(18.dp, onPlay) else base.glass(18.dp))
            .padding(start = 16.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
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
        // إيقاف مؤقت / استكمال (ما يظهر وقت التحويل والحفظ الأخير)
        val converting = d.state == 1 && d.note.isNotEmpty() && (d.pct >= 100 || d.bytes == 0L) && d.note != "جاري الاتصال…"
        if ((d.state == 0 || d.state == 1 || d.state == 5) && !converting) {
            Box(Modifier.size(44.dp).clickable(onClick = onToggle), contentAlignment = Alignment.Center) {
                Icon(if (d.state == 5) IDlPlay else IDlPause, contentDescription = null, tint = pal.text, modifier = Modifier.size(22.dp))
            }
        }
        Box(Modifier.size(44.dp).clickable(onClick = onAction), contentAlignment = Alignment.Center) {
            Icon(IDlClose, contentDescription = null, tint = pal.textDim, modifier = Modifier.size(20.dp))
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
        if (d.durMs > 0L) fmtDur(d.durMs) else null,
        fmtSize(d.bytes),
        if (d.doneAt > 0L) fmtDay(d.doneAt) else null
    ).joinToString("  •  ")
    3 -> "فشل: ${d.note}"
    else -> "ملغي"
}

// اليوم / أمس / التاريخ، مع الوقت
private fun fmtDay(t: Long): String {
    fun key(c: Calendar) = c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR)
    val c = Calendar.getInstance().apply { timeInMillis = t }
    val today = key(Calendar.getInstance())
    val yest = key(Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) })
    val time = SimpleDateFormat("HH:mm", Locale.US).format(Date(t))
    return when (key(c)) {
        today -> "اليوم  $time"
        yest -> "أمس  $time"
        else -> SimpleDateFormat("d/M/yyyy  HH:mm", Locale.US).format(Date(t))
    }
}
