package com.glass.player

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// توكن Google Photos: يُضاف كـ Authorization لطلبات المشغّل لروابط googleusercontent (فيديو Picker API)
object PhotosAuth {
    @Volatile var token: String? = null

    fun headerFor(url: String): Map<String, String>? {
        val t = token ?: return null
        val host = try { Uri.parse(url).host } catch (_: Throwable) { null } ?: return null
        return if (host.endsWith("googleusercontent.com")) mapOf("Authorization" to "Bearer $t") else null
    }
}

class PickedVideo(val title: String, val url: String)

// Google Photos Picker API: المستخدم يختار الفيديو من واجهة جوجل، والتطبيق يبثه مباشرة من روابط جوجل بدون نسخ
object PhotosPicker {
    const val SCOPE = "https://www.googleapis.com/auth/photospicker.mediaitems.readonly"
    private const val API = "https://photospicker.googleapis.com/v1"

    class Session(val id: String, val pickerUri: String, val pollMs: Long, val timeoutMs: Long)

    // "5s" / "3.5s" → ميلي ثانية
    private fun secs(s: String?, def: Long): Long = try {
        ((s ?: "").removeSuffix("s").toDouble() * 1000).toLong().coerceAtLeast(1000L)
    } catch (_: Throwable) { def }

    private fun call(method: String, url: String, token: String, body: String? = null): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw java.io.IOException("HTTP $code ${text.take(300)}")
            return text
        } finally { c.disconnect() }
    }

    // جلسة اختيار جديدة: المستخدم يقدر يختار لحد 2000 عنصر
    suspend fun create(token: String): Session = withContext(Dispatchers.IO) {
        val j = JSONObject(call("POST", "$API/sessions", token, "{}"))
        val pc = j.optJSONObject("pollingConfig")
        Session(
            j.getString("id"), j.getString("pickerUri"),
            secs(pc?.optString("pollInterval"), 5_000L), secs(pc?.optString("timeoutIn"), 900_000L)
        )
    }

    // ننتظر لحد ما المستخدم يخلّص اختياره: true = اختار، false = انتهت المهلة
    suspend fun waitPicked(token: String, s: Session): Boolean {
        val end = System.currentTimeMillis() + s.timeoutMs
        var wait = s.pollMs
        while (System.currentTimeMillis() < end) {
            delay(wait)
            val j = withContext(Dispatchers.IO) { JSONObject(call("GET", "$API/sessions/${s.id}", token)) }
            if (j.optBoolean("mediaItemsSet")) return true
            wait = secs(j.optJSONObject("pollingConfig")?.optString("pollInterval"), wait)
        }
        return false
    }

    // كل الفيديوهات اللي اختارها المستخدم (رابط البث = baseUrl + =dv). اللي لسا قيد المعالجة في Photos نتخطاها
    suspend fun videos(token: String, sessionId: String): List<PickedVideo> = withContext(Dispatchers.IO) {
        val out = ArrayList<PickedVideo>()
        var skipped = 0
        var page: String? = null
        do {
            val url = "$API/mediaItems?sessionId=$sessionId&pageSize=100" +
                (if (page != null) "&pageToken=${Uri.encode(page)}" else "")
            val j = JSONObject(call("GET", url, token))
            val arr = j.optJSONArray("mediaItems")
            if (arr != null) for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                val mf = item.optJSONObject("mediaFile") ?: continue
                val isVideo = item.optString("type") == "VIDEO" || mf.optString("mimeType").startsWith("video/")
                if (!isVideo) continue
                val status = mf.optJSONObject("mediaFileMetadata")?.optJSONObject("videoMetadata")?.optString("processingStatus") ?: ""
                if (status.isNotEmpty() && status != "READY") { skipped++; continue }
                val name = mf.optString("filename").ifEmpty { "Google Photos" }
                out.add(PickedVideo(name, mf.getString("baseUrl") + "=dv"))
            }
            page = j.optString("nextPageToken").ifEmpty { null }
        } while (page != null)
        if (out.isEmpty() && skipped > 0) throw java.io.IOException("الفيديوهات لسا قيد المعالجة في Google Photos")
        out
    }

    fun delete(token: String, sessionId: String) {
        try { call("DELETE", "$API/sessions/$sessionId", token) } catch (_: Throwable) {}
    }
}
