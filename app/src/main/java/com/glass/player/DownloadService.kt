package com.glass.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val DL_UA = "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Mobile Safari/537.36"
private const val CH_PROGRESS = "dl_progress"
private const val CH_DONE = "dl_done"
private const val NID_FG = 4001
private const val ACT_CANCEL = "glass.dl.cancel"
private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "flv", "3gp", "wmv", "mpg", "mpeg")
private val NAME_EXTS = VIDEO_EXTS + setOf("m3u8", "m3u", "mpd", "php", "html", "htm")

// ───────────── حالة التنزيلات المشتركة بين الخدمة والواجهة ─────────────
class DlItem(val id: Long, val name: String, val url: String) {
    var state by androidx.compose.runtime.mutableIntStateOf(0)      // 0 بالانتظار، 1 جاري، 2 تم، 3 فشل، 4 ملغي
    var pct by androidx.compose.runtime.mutableIntStateOf(0)        // -1 = غير معروف
    var bytes by androidx.compose.runtime.mutableLongStateOf(0L)
    var total by androidx.compose.runtime.mutableLongStateOf(0L)    // 0 = غير معروف
    var estimated by androidx.compose.runtime.mutableStateOf(false) // الحجم الكلي تقديري (m3u8)
    var speed by androidx.compose.runtime.mutableLongStateOf(0L)    // بايت بالثانية
    var note by androidx.compose.runtime.mutableStateOf("")         // المرحلة أو سبب الفشل
    var uri by androidx.compose.runtime.mutableStateOf("")          // رابط الملف بعد الاكتمال
    var doneAt by androidx.compose.runtime.mutableLongStateOf(0L)
    var lastBytes = 0L
    var lastT = 0L
}

object Downloads {
    val items = androidx.compose.runtime.mutableStateListOf<DlItem>()   // الأحدث أول
    private var nextId = 1L
    private var loaded = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("glass", Context.MODE_PRIVATE)

    // سجل التنزيلات المكتملة يتحمّل مرة وحدة
    @Synchronized fun init(ctx: Context) {
        if (loaded) return
        loaded = true
        (prefs(ctx).getString("dl_hist", "") ?: "").split("\n").filter { it.isNotBlank() }.forEach { l ->
            val f = l.split("\t")
            if (f.size >= 5) {
                val it = DlItem(nextId++, f[0], "")
                it.uri = f[1]; it.bytes = f[2].toLongOrNull() ?: 0L; it.total = it.bytes
                it.doneAt = f[3].toLongOrNull() ?: 0L; it.state = 2; it.pct = 100
                items.add(it)
            }
        }
    }

    fun add(name: String, url: String): DlItem {
        val it = DlItem(nextId++, name, url)
        items.add(0, it)
        return it
    }

    private fun save(ctx: Context) {
        val done = items.filter { it.state == 2 && it.uri.isNotEmpty() }.take(200)
        prefs(ctx).edit().putString("dl_hist", done.joinToString("\n") {
            "${it.name.replace("\t", " ").replace("\n", " ")}\t${it.uri}\t${it.bytes}\t${it.doneAt}\t"
        }).apply()
    }

    fun finished(ctx: Context, it: DlItem, uri: Uri, finalName: String, size: Long) {
        it.uri = uri.toString(); it.bytes = size; it.total = size; it.pct = 100
        it.doneAt = System.currentTimeMillis(); it.speed = 0L; it.note = ""; it.state = 2
        save(ctx)
    }

    // إزالة من القائمة فقط (الملف نفسه يبقى بالمعرض)
    fun remove(ctx: Context, it: DlItem) {
        items.remove(it)
        save(ctx)
    }

    // تحديث الأرقام مع حساب السرعة (متوسط ناعم كل ~700ms)
    fun track(it: DlItem, bytes: Long, total: Long, pct: Int, estimated: Boolean = false) {
        val now = System.currentTimeMillis()
        if (it.lastT == 0L) { it.lastT = now; it.lastBytes = bytes }
        val dt = now - it.lastT
        if (dt >= 700L) {
            val inst = (bytes - it.lastBytes) * 1000L / dt
            it.speed = if (it.speed == 0L) inst else (it.speed * 6 + inst * 4) / 10
            it.lastT = now; it.lastBytes = bytes
        }
        it.bytes = bytes; it.total = total; it.pct = pct; it.estimated = estimated
    }
}

fun fmtSize(n: Long): String = when {
    n >= 1L shl 30 -> String.format(Locale.US, "%.2f GB", n / 1073741824.0)
    n >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", n / 1048576.0)
    else -> String.format(Locale.US, "%d KB", n / 1024)
}

private class DlJob(val name: String, val url: String, val item: DlItem)
private class KeyInfo(val uri: String, val iv: ByteArray?)
private class Seg(val url: String, val range: String?, val seq: Long, val key: KeyInfo?)
private class MediaPl(val segs: List<Seg>, val initSeg: Seg?, val live: Boolean)

// تحويل متتابع: كل شريحة TS تنحوّل لـ mp4 أول ما تنزل (بدل ما نستنى التحميل كله). التوقيت: كل شريحة نحسبه نسبةً لأول إطار فيديو فيها
// ونضيف لها مجموع مدد الشرائح اللي قبلها. أي فشل = failed، والخدمة ترجع للتحويل الكامل من ملف الـ ts.
private class StreamMux(private val dst: java.io.File, private val cache: java.io.File) {
    private var mux: android.media.MediaMuxer? = null
    private var vIdx = -1
    private var aIdx = -1
    private var offset = 0L
    private val buf = java.nio.ByteBuffer.allocate(6 shl 20)
    private val info = android.media.MediaCodec.BufferInfo()
    var failed = false
        private set
    var err = ""
        private set

    fun add(data: ByteArray) {
        if (failed) return
        val f = java.io.File(cache, "seg_${System.nanoTime()}.ts")
        val ex = android.media.MediaExtractor()
        try {
            f.writeBytes(data)
            ex.setDataSource(f.path)
            var vTrack = -1
            var aTrack = -1
            for (i in 0 until ex.trackCount) {
                val mt = ex.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if ((mt == "video/avc" || mt == "video/hevc") && vTrack < 0) vTrack = i
                else if (mt == "audio/mp4a-latm" && aTrack < 0) aTrack = i
            }
            if (vTrack < 0) throw IOException("شريحة بدون فيديو")
            if (mux == null) {
                val nm = android.media.MediaMuxer(dst.path, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                mux = nm
                vIdx = nm.addTrack(ex.getTrackFormat(vTrack))
                if (aTrack >= 0) aIdx = nm.addTrack(ex.getTrackFormat(aTrack))
                nm.start()
            }
            val m = mux!!
            ex.selectTrack(vTrack)
            val fv = ex.sampleTime
            if (fv < 0) return
            val useAudio = aTrack >= 0 && aIdx >= 0
            if (useAudio) ex.selectTrack(aTrack)
            var vCount = 0
            var maxV = fv
            while (true) {
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                val ti = ex.sampleTrackIndex
                val t = ex.sampleTime
                val pts = (offset + (t - fv)).coerceAtLeast(0L)
                info.set(0, n, pts, ex.sampleFlags and android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME)
                if (ti == vTrack) {
                    m.writeSampleData(vIdx, buf, info)
                    vCount++
                    if (t > maxV) maxV = t
                } else if (useAudio && ti == aTrack) {
                    m.writeSampleData(aIdx, buf, info)
                }
                ex.advance()
            }
            val frameDur = if (vCount > 1) (maxV - fv) / (vCount - 1) else 33_000L
            offset += (maxV - fv) + frameDur
        } catch (e: Throwable) {
            if (!failed) err = "${e.javaClass.simpleName}: ${e.message}"
            failed = true
        } finally {
            try { ex.release() } catch (_: Throwable) {}
            f.delete()
        }
    }

    // يقفل الملف. false = فشل (نرجع للتحويل الكامل)
    fun finish(): Boolean {
        val m = mux
        mux = null
        if (m == null) return false
        return try {
            if (failed) { m.release(); false } else { m.stop(); m.release(); true }
        } catch (e: Throwable) {
            if (err.isEmpty()) err = "${e.javaClass.simpleName}: ${e.message}"
            try { m.release() } catch (_: Throwable) {}
            false
        }
    }
}

// خدمة التحميل: تنزّل روابط الفيديو المباشرة (mp4 / mkv / webm ...) وقوائم HLS (m3u8) وتحفظها في Movies/GlassPlayer
// (تظهر مباشرة في مكتبة التطبيق والمعرض). التحميل متسلسل: واحد واحد، مع إشعار تقدم وزر إلغاء.
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ConcurrentLinkedQueue<DlJob>()
    private val main = Handler(Looper.getMainLooper())
    private var worker: Job? = null
    private var started = false
    @Volatile private var curRow: Uri? = null
    @Volatile private var curUrl = ""
    @Volatile private var curItem: DlItem? = null
    @Volatile private var curJob: Job? = null
    @Volatile private var curTmp: java.io.File? = null
    @Volatile private var curTmp2: java.io.File? = null
    private var doneId = 5000

    companion object {
        fun cancel(ctx: Context, id: Long) {
            ctx.startService(Intent(ctx, DownloadService::class.java).setAction(ACT_CANCEL).putExtra("id", id))
        }

        fun enqueue(ctx: Context, name: String, url: String) {
            val i = Intent(ctx, DownloadService::class.java).putExtra("name", name).putExtra("url", url)
            ctx.startForegroundService(i)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannels()
        Downloads.init(applicationContext)
        if (!started) {
            started = true
            startForeground(NID_FG, progNotif("جاري التجهيز…", 0, true, ""), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }
        if (intent?.action == ACT_CANCEL) {
            val id = intent.getLongExtra("id", -1L)
            if (id >= 0L) {
                // إلغاء تنزيل واحد: الشغّال نقطع مهمته، والمنتظر نشيله من الدور
                val q = queue.firstOrNull { it.item.id == id }
                if (q != null) { queue.remove(q); q.item.state = 4 }
                else if (curItem?.id == id) curJob?.cancel()
            } else {
                // إلغاء الكل (زر الإشعار)
                queue.forEach { it.item.state = 4 }
                queue.clear()
                worker?.cancel()
                toast("تم إلغاء التحميل")
            }
            if (worker == null) finishIfIdle()
            return START_NOT_STICKY
        }
        val url = intent?.getStringExtra("url") ?: ""
        val name = intent?.getStringExtra("name") ?: "video"
        if (url.isBlank()) { finishIfIdle(); return START_NOT_STICKY }
        if (url == curUrl || queue.any { it.url == url }) {
            toast("هذا الفيديو قيد التحميل أصلاً")
        } else {
            queue.add(DlJob(name, url, Downloads.add(name, url)))
            toast("بدأ التحميل… تابعه من تبويب التنزيلات")
        }
        ensureWorker()
        return START_NOT_STICKY
    }

    private fun finishIfIdle() {
        if (worker == null && queue.isEmpty()) {
            started = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun ensureWorker() {
        if (worker != null) return
        worker = scope.launch {
            val me = currentCoroutineContext()[Job]
            try {
                while (true) {
                    val j = queue.poll() ?: break
                    val child = launch { runOne(j) }
                    curJob = child
                    child.join()
                    curJob = null
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    if (worker === me) {
                        worker = null
                        if (queue.isEmpty()) finishIfIdle() else ensureWorker()
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ───────────── إشعارات ─────────────

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "التحميل", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "اكتمال التحميل", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun progNotif(title: String, pct: Int, indeterminate: Boolean, sub: String): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, DownloadService::class.java).setAction(ACT_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(sub)
            .setProgress(100, pct, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "إلغاء", cancel).build())
            .build()
    }

    private var lastProg = 0L
    private fun progress(name: String, pct: Int, indeterminate: Boolean, sub: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastProg < 500) return
        lastProg = now
        val extra = if (queue.isEmpty()) "" else "  •  +${queue.size} بالانتظار"
        getSystemService(NotificationManager::class.java).notify(NID_FG, progNotif(name, pct, indeterminate, sub + extra))
    }

    private fun notifyDone(name: String, uri: Uri, mime: String) {
        val open = PendingIntent.getActivity(
            this, doneId,
            Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setDataAndType(uri, mime),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("تم التحميل")
            .setContentText(name)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(doneId++, n)
    }

    private fun notifyFail(name: String, msg: String) {
        val n = Notification.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("فشل التحميل")
            .setContentText("$name: $msg")
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(doneId++, n)
    }

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }

    // ───────────── تنفيذ التحميل ─────────────

    private suspend fun runOne(j: DlJob) {
        curRow = null
        curUrl = j.url
        curItem = j.item
        j.item.state = 1
        j.item.note = "جاري الاتصال…"
        try {
            progress(j.name, 0, true, "جاري الاتصال…", force = true)
            val r = doDownload(j)
            contentResolver.update(r.first, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            curRow = null
            val size = try { contentResolver.openFileDescriptor(r.first, "r")?.use { it.statSize } ?: j.item.bytes } catch (_: Throwable) { j.item.bytes }
            Downloads.finished(applicationContext, j.item, r.first, r.third, size)
            notifyDone(r.third, r.first, r.second)
            toast("تم الحفظ في Movies/GlassPlayer")
        } catch (e: CancellationException) {
            discard()
            j.item.state = 4; j.item.speed = 0L; j.item.note = ""
            throw e
        } catch (e: Throwable) {
            discard()
            val msg = e.message ?: e.javaClass.simpleName
            j.item.state = 3; j.item.speed = 0L; j.item.note = msg
            toast("فشل التحميل: $msg")
            notifyFail(j.name, msg)
        } finally {
            curUrl = ""
            curItem = null
            try { curTmp?.delete() } catch (_: Throwable) {}
            curTmp = null
            try { curTmp2?.delete() } catch (_: Throwable) {}
            curTmp2 = null
        }
    }

    private fun discard() {
        curRow?.let { try { contentResolver.delete(it, null, null) } catch (_: Throwable) {} }
        curRow = null
    }

    private fun createRow(displayName: String, mime: String): Uri {
        val v = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, mime)
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/GlassPlayer")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: throw IOException("ما قدرت أنشئ الملف بالتخزين")
    }

    // فتح اتصال: نتتبع التحويلات بأنفسنا (عشان نسمح بالتحويل بين http و https)
    private fun open(url: String, range: String? = null): HttpURLConnection {
        var u = url
        var hops = 0
        while (true) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", DL_UA)
            c.setRequestProperty("Accept", "*/*")
            c.setRequestProperty("Accept-Encoding", "identity")
            if (range != null) c.setRequestProperty("Range", range)
            val code = c.responseCode
            if (code in 300..399 && hops < 8) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw IOException("تحويل بدون وجهة")
                u = URL(URL(u), loc).toString()
                hops++
                continue
            }
            if (code !in 200..299) {
                c.disconnect()
                throw IOException("السيرفر رد بـ HTTP $code")
            }
            return c
        }
    }

    private suspend fun doDownload(j: DlJob): Triple<Uri, String, String> = withContext(Dispatchers.IO) {
        val c = open(j.url)
        try {
            val ct = (c.contentType ?: "").lowercase(Locale.ROOT)
            val ins = BufferedInputStream(c.inputStream, 1 shl 16)
            ins.mark(16)
            val head = ByteArray(7)
            val n = ins.read(head)
            ins.reset()
            val isHls = n == 7 && String(head, Charsets.US_ASCII) == "#EXTM3U"
            if (isHls) hls(j, String(ins.readBytes(), Charsets.UTF_8), c.url.toString())
            else direct(j, c, ct, ins)
        } finally {
            c.disconnect()
        }
    }

    // ───────────── رابط مباشر ─────────────

    private suspend fun direct(j: DlJob, c: HttpURLConnection, ct: String, ins: InputStream): Triple<Uri, String, String> {
        if (ct.startsWith("text/html")) throw IOException("الرابط صفحة ويب وما هو ملف فيديو مباشر")
        if (ct.contains("dash+xml")) throw IOException("روابط DASH (mpd) غير مدعومة")
        val ext = pickExt(c, ct)
        val mime = mimeFor(ext)
        val total = c.contentLengthLong
        val name = fileName(j.name, ext)
        val uri = createRow(name, mime)
        curRow = uri
        var got = 0L
        contentResolver.openOutputStream(uri)!!.use { o ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val r = ins.read(buf)
                if (r < 0) break
                o.write(buf, 0, r)
                got += r
                currentCoroutineContext().ensureActive()
                Downloads.track(j.item, got, if (total > 0) total else 0L, if (total > 0) (got * 100 / total).toInt() else -1)
                if (total > 0) progress(j.name, (got * 100 / total).toInt(), false, "${mb(got)} / ${mb(total)}")
                else progress(j.name, 0, true, mb(got))
            }
        }
        if (total > 0 && got < total) throw IOException("انقطع التحميل قبل ما يكتمل")
        return Triple(uri, mime, name)
    }

    private fun pickExt(c: HttpURLConnection, ct: String): String {
        c.getHeaderField("Content-Disposition")?.let { cd ->
            val f = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)
            val e = f?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
            if (e != null && e in VIDEO_EXTS) return e
        }
        val pe = (c.url.path ?: "").substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (pe in VIDEO_EXTS) return pe
        return when {
            ct.contains("matroska") -> "mkv"
            ct.contains("webm") -> "webm"
            ct.contains("quicktime") -> "mov"
            ct.contains("mp2t") -> "ts"
            ct.contains("x-msvideo") -> "avi"
            else -> "mp4"
        }
    }

    private fun mimeFor(ext: String): String = when (ext) {
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "ts" -> "video/mp2t"
        "avi" -> "video/x-msvideo"
        "flv" -> "video/x-flv"
        "3gp" -> "video/3gpp"
        "wmv" -> "video/x-ms-wmv"
        "mpg", "mpeg" -> "video/mpeg"
        else -> "video/mp4"
    }

    private fun fileName(raw: String, ext: String): String {
        var b = Uri.decode(raw)
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), " ")
            .replace(Regex("\\s+"), " ").trim().trim('.')
        val e = b.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (e in NAME_EXTS) b = b.dropLast(e.length + 1).trim()
        if (b.isEmpty()) b = "video"
        if (b.length > 120) b = b.take(120).trim()
        return "$b.$ext"
    }

    private fun mb(n: Long): String = String.format(Locale.US, "%.1f MB", n / 1048576.0)

    // ───────────── HLS (m3u8) ─────────────

    private suspend fun hls(j: DlJob, text0: String, url0: String): Triple<Uri, String, String> {
        var text = text0
        var base = url0
        var audioSeparate = false
        var hop = 0
        // قائمة رئيسية: نختار أعلى جودة (حسب BANDWIDTH) وننزّل قائمتها
        while (text.contains("#EXT-X-STREAM-INF") && hop < 3) {
            val v = pickVariant(text, base)
            audioSeparate = audioSeparate || v.second
            val cc = open(v.first)
            try {
                text = String(cc.inputStream.readBytes(), Charsets.UTF_8)
                base = cc.url.toString()
            } finally { cc.disconnect() }
            hop++
        }
        val pl = parseMedia(text, base)
        if (pl.live) throw IOException("هذا بث مباشر وما ينحمل")
        if (pl.segs.isEmpty()) throw IOException("قائمة التشغيل فاضية")
        if (audioSeparate) toast("هذا الرابط صوته ملف منفصل: التحميل راح يكون بدون صوت")

        val t0 = System.currentTimeMillis()
        val tmp = java.io.File(cacheDir, "dl_${t0}.part")
        curTmp = tmp
        val out = java.io.File(cacheDir, "dl_${t0}.mp4")
        curTmp2 = out
        val sm = if (pl.initSeg == null) StreamMux(out, cacheDir) else null

        val keys = ConcurrentHashMap<String, ByteArray>()
        suspend fun load(s: Seg): ByteArray {
            var d = fetchRetry(s.url, s.range)
            val k = s.key
            if (k != null) {
                val kb = keys[k.uri] ?: fetchRetry(k.uri, null).also { keys[k.uri] = it }
                d = decrypt(d, kb, ivFor(k, s.seq))
            }
            return d
        }

        // تحميل الشرائح: نافذة متحركة (10 بالتوازي دايماً بدون ما نستنى أبطأ شريحة) والكتابة بالترتيب
        var bytes = 0L
        val total = pl.segs.size
        BufferedOutputStream(java.io.FileOutputStream(tmp), 1 shl 18).use { o ->
            pl.initSeg?.let { m ->
                val d = load(m)
                o.write(d)
                bytes += d.size
            }
            coroutineScope {
                val sem = Semaphore(10)
                val pending = Channel<Deferred<ByteArray>>(Channel.UNLIMITED)
                launch {
                    try {
                        for (s in pl.segs) {
                            sem.acquire()
                            pending.send(async(Dispatchers.IO) { load(s) })
                        }
                    } finally { pending.close() }
                }
                var done = 0
                for (d in pending) {
                    val p = d.await()
                    o.write(p)
                    sm?.add(p)
                    bytes += p.size
                    sem.release()
                    done++
                    Downloads.track(j.item, bytes, if (done >= 3) bytes * total / done else 0L, done * 100 / total, estimated = true)
                    progress(j.name, done * 100 / total, false, "$done/$total  •  ${mb(bytes)}")
                }
            }
        }
        val t1 = System.currentTimeMillis()

        // شرائح fMP4 تطلع ملف mp4 جاهز. شرائح TS نحوّلها لـ mp4 حقيقي بدون إعادة ترميز، وإذا فشل نحفظها ts
        if (pl.initSeg != null) return saveTmp(tmp, fileName(j.name, "mp4"), "video/mp4")
        j.item.note = "جاري التحويل إلى mp4…"; j.item.speed = 0L
        progress(j.name, 100, true, "جاري التحويل إلى mp4…", force = true)
        var ok = sm?.finish() ?: false
        if (!ok) {
            if (sm != null) toast("التحويل المتزامن فشل: ${sm.err.ifEmpty { "بدون سبب" }}")
            out.delete()
            ok = remuxToMp4(tmp, out)
        }
        val t2 = System.currentTimeMillis()
        if (!ok) {
            toast("ما قدرت أحوّله لـ mp4، انحفظ بصيغة ts")
            return saveTmp(tmp, fileName(j.name, "ts"), "video/mp2t")
        }
        j.item.note = "جاري الحفظ…"
        progress(j.name, 100, true, "جاري الحفظ…", force = true)
        val r = saveTmp(out, fileName(j.name, "mp4"), "video/mp4")
        val t3 = System.currentTimeMillis()
        toast("تحميل ${(t1 - t0) / 1000}ث • تحويل ${(t2 - t1) / 1000}ث • حفظ ${(t3 - t2) / 1000}ث" + (if (sm != null && sm.err.isNotEmpty()) "\nالمتزامن فشل: ${sm.err}" else ""))
        return r
    }

    private fun saveTmp(tmp: java.io.File, name: String, mime: String): Triple<Uri, String, String> {
        val uri = createRow(name, mime)
        curRow = uri
        tmp.inputStream().use { i -> contentResolver.openOutputStream(uri)!!.use { o -> i.copyTo(o, 1 shl 20) } }
        return Triple(uri, mime, name)
    }

    // تحويل TS إلى MP4 بدون إعادة ترميز (MediaExtractor + MediaMuxer) داخل التخزين المؤقت. يدعم H.264 / H.265 / AAC
    private fun remuxToMp4(src: java.io.File, dst: java.io.File): Boolean {
        val ex = android.media.MediaExtractor()
        var mux: android.media.MediaMuxer? = null
        try {
            ex.setDataSource(src.path)
            val m = android.media.MediaMuxer(dst.path, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mux = m
            val map = HashMap<Int, Int>()
            var bufSize = 4 shl 20
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mt = f.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mt == "video/avc" || mt == "video/hevc" || mt == "audio/mp4a-latm") {
                    map[i] = m.addTrack(f)
                    ex.selectTrack(i)
                    if (f.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) bufSize = maxOf(bufSize, f.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE))
                }
            }
            if (map.isEmpty()) return false
            m.start()
            val buf = java.nio.ByteBuffer.allocate(bufSize)
            val info = android.media.MediaCodec.BufferInfo()
            val base = ex.sampleTime
            while (true) {
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                val ti = map[ex.sampleTrackIndex]
                if (ti != null) {
                    info.set(0, n, (ex.sampleTime - base).coerceAtLeast(0L), ex.sampleFlags and android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    m.writeSampleData(ti, buf, info)
                }
                ex.advance()
            }
            m.stop()
            return true
        } catch (e: Throwable) {
            return false
        } finally {
            try { mux?.release() } catch (_: Throwable) {}
            ex.release()
        }
    }

    private fun pickVariant(text: String, base: String): Pair<String, Boolean> {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val audioWithUri = HashSet<String>()
        for (l in lines) {
            if (l.startsWith("#EXT-X-MEDIA:")) {
                val a = attrs(l.substringAfter(':'))
                if (a["TYPE"] == "AUDIO" && a.containsKey("URI")) a["GROUP-ID"]?.let { audioWithUri.add(it) }
            }
        }
        var best: String? = null
        var bestBw = -1L
        var bestAudio = false
        var i = 0
        while (i < lines.size) {
            if (lines[i].startsWith("#EXT-X-STREAM-INF:")) {
                val a = attrs(lines[i].substringAfter(':'))
                val bw = a["BANDWIDTH"]?.toLongOrNull() ?: 0L
                var k = i + 1
                while (k < lines.size && lines[k].startsWith("#")) k++
                if (k < lines.size && bw > bestBw) {
                    best = resolve(base, lines[k])
                    bestBw = bw
                    bestAudio = a["AUDIO"]?.let { it in audioWithUri } ?: false
                }
                i = k
            }
            i++
        }
        return Pair(best ?: throw IOException("ما لقيت أي جودة داخل القائمة"), bestAudio)
    }

    private fun parseMedia(text: String, base: String): MediaPl {
        var seq = 0L
        var key: KeyInfo? = null
        var initSeg: Seg? = null
        var endList = false
        var vod = false
        var pendingRange: String? = null
        val lastEnd = HashMap<String, Long>()
        val segs = ArrayList<Seg>()
        var idx = 0
        for (l in text.lines().map { it.trim() }.filter { it.isNotEmpty() }) {
            when {
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> seq = l.substringAfter(':').trim().toLongOrNull() ?: 0L
                l.startsWith("#EXT-X-PLAYLIST-TYPE:") -> if (l.contains("VOD")) vod = true
                l == "#EXT-X-ENDLIST" -> endList = true
                l.startsWith("#EXT-X-KEY:") -> {
                    val a = attrs(l.substringAfter(':'))
                    val m = a["METHOD"] ?: "NONE"
                    key = when (m) {
                        "NONE" -> null
                        "AES-128" -> KeyInfo(resolve(base, a["URI"] ?: throw IOException("مفتاح التشفير بدون رابط")), a["IV"]?.let { hex(it) })
                        else -> throw IOException("نوع التشفير ($m) غير مدعوم")
                    }
                }
                l.startsWith("#EXT-X-MAP:") -> {
                    val a = attrs(l.substringAfter(':'))
                    val u = resolve(base, a["URI"] ?: throw IOException("EXT-X-MAP بدون رابط"))
                    initSeg = Seg(u, a["BYTERANGE"]?.let { byteRange(it, u, lastEnd) }, 0L, key)
                }
                l.startsWith("#EXT-X-BYTERANGE:") -> pendingRange = l.substringAfter(':').trim()
                l.startsWith("#") -> {}
                else -> {
                    val u = resolve(base, l)
                    segs += Seg(u, pendingRange?.let { byteRange(it, u, lastEnd) }, seq + idx, key)
                    idx++
                    pendingRange = null
                }
            }
        }
        return MediaPl(segs, initSeg, !endList && !vod)
    }

    private fun byteRange(spec: String, url: String, last: HashMap<String, Long>): String {
        val len = spec.substringBefore('@').trim().toLong()
        val off = if (spec.contains('@')) spec.substringAfter('@').trim().toLong() else (last[url] ?: 0L)
        last[url] = off + len
        return "bytes=$off-${off + len - 1}"
    }

    private fun attrs(s: String): Map<String, String> {
        val m = HashMap<String, String>()
        var i = 0
        while (i < s.length) {
            val eq = s.indexOf('=', i)
            if (eq < 0) break
            val k = s.substring(i, eq).trim()
            var j = eq + 1
            val v: String
            if (j < s.length && s[j] == '"') {
                val e = s.indexOf('"', j + 1).let { if (it < 0) s.length else it }
                v = s.substring(j + 1, e)
                j = e + 1
            } else {
                val e = s.indexOf(',', j).let { if (it < 0) s.length else it }
                v = s.substring(j, e)
                j = e
            }
            m[k] = v
            i = j + 1
        }
        return m
    }

    private fun resolve(base: String, ref: String): String = URL(URL(base), ref.trim()).toString()

    private fun hex(s: String): ByteArray {
        var h = s.removePrefix("0x").removePrefix("0X")
        if (h.length % 2 == 1) h = "0$h"
        return ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun ivFor(k: KeyInfo, seq: Long): ByteArray {
        val iv = k.iv
        if (iv != null) {
            if (iv.size == 16) return iv
            val b = ByteArray(16)
            System.arraycopy(iv, 0, b, 16 - minOf(iv.size, 16), minOf(iv.size, 16))
            return b
        }
        val b = ByteArray(16)
        for (i in 0 until 8) b[15 - i] = (seq shr (8 * i)).toByte()
        return b
    }

    private fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val ci = Cipher.getInstance("AES/CBC/PKCS5Padding")
        ci.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return ci.doFinal(data)
    }

    private fun fetchBytes(url: String, range: String?): ByteArray {
        val c = open(url, range)
        try { return c.inputStream.use { it.readBytes() } } finally { c.disconnect() }
    }

    // الشريحة اللي تفشل نعيد محاولتها 3 مرات قبل ما نستسلم
    private suspend fun fetchRetry(url: String, range: String?): ByteArray {
        var last: IOException? = null
        for (n in 0 until 3) {
            try {
                return fetchBytes(url, range)
            } catch (e: IOException) {
                last = e
                delay(600L * (n + 1))
            }
        }
        throw last ?: IOException("فشل جلب جزء من الفيديو")
    }
}
