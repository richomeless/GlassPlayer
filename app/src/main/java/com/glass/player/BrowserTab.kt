package com.glass.player

import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

private val IGo = mkIcon("M12 4l-1.41 1.41L16.17 11H4v2h12.17l-5.58 5.59L12 20l8-8z")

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

// تبويب المتصفح: مربع بحث/رابط وآخر المواقع. الفتح يكون بشاشة المتصفح الكاملة اللي تلقط الفيديوهات
@Composable
fun BrowserPage(hh: Dp) {
    val pal = LocalPal.current
    val ctx = LocalContext.current
    var hist by remember { mutableStateOf(BrowserHistory.load(ctx)) }
    var text by remember { mutableStateOf("") }
    DisposableEffect(ctx) {
        val lo = (ctx as? androidx.activity.ComponentActivity)?.lifecycle
        val ob = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) hist = BrowserHistory.load(ctx) }
        lo?.addObserver(ob)
        onDispose { lo?.removeObserver(ob) }
    }
    fun open(u: String) {
        ctx.startActivity(Intent(ctx, BrowserActivity::class.java).putExtra("url", u.trim().ifEmpty { "https://www.google.com" }))
    }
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
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Uri),
                    keyboardActions = KeyboardActions(onGo = { open(text) })
                )
                Box(Modifier.size(48.dp).clickable { open(text) }, contentAlignment = Alignment.Center) {
                    Icon(IGo, contentDescription = null, tint = pal.text, modifier = Modifier.size(22.dp))
                }
            }
        }
        item {
            Text(
                "شارك أي رابط من كروم إلى Glass Player وبيفتح بالمتصفح ويلقط لك الفيديوهات، وتختار منها اللي تبيه.",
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
}
