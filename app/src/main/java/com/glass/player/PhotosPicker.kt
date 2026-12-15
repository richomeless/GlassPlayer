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

    // جلسة اختيار جديدة: فيديو واحد بس
    suspend fun create(token: String): Session = withContext(Dispatchers.IO) {
        val j = JSONObject(call("POST", "$API/sessions", token, "{\"pickingConfig\":{\"maxItemCount\":\"1\"}}"))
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

    // أول فيديو من اللي اختاره المستخدم (رابط البث = baseUrl + =dv)
    suspend fun firstVideo(token: String, sessionId: String): PickedVideo? = withContext(Dispatchers.IO) {
        val j = JSONObject(call("GET", "$API/mediaItems?sessionId=$sessionId&pageSize=50", token))
        val arr = j.optJSONArray("mediaItems") ?: return@withContext null
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val mf = item.optJSONObject("mediaFile") ?: continue
            val isVideo = item.optString("type") == "VIDEO" || mf.optString("mimeType").startsWith("video/")
            if (!isVideo) continue
            val status = mf.optJSONObject("mediaFileMetadata")?.optJSONObject("videoMetadata")?.optString("processingStatus") ?: ""
            if (status.isNotEmpty() && status != "READY") throw java.io.IOException("الفيديو لسا قيد المعالجة في Google Photos ($status)")
            val name = mf.optString("filename").ifEmpty { "Google Photos" }
            return@withContext PickedVideo(name, mf.getString("baseUrl") + "=dv")
        }
        null
    }

    fun delete(token: String, sessionId: String) {
        try { call("DELETE", "$API/sessions/$sessionId", token) } catch (_: Throwable) {}
    }
}
