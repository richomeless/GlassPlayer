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
import java.util.concurrent.ConcurrentSkipListSet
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
class DlItem(val id: Long, var name: String, val url: String) {
    var page = ""                                                   // صفحة الويب اللي انحمّل منها الفيديو (للفتح من قائمة ⋮)
    var state by androidx.compose.runtime.mutableIntStateOf(0)      // 0 بالانتظار، 1 جاري، 2 تم، 3 فشل، 4 ملغي، 5 متوقف مؤقتاً
    var pct by androidx.compose.runtime.mutableIntStateOf(0)        // -1 = غير معروف
    var bytes by androidx.compose.runtime.mutableLongStateOf(0L)
    var total by androidx.compose.runtime.mutableLongStateOf(0L)    // 0 = غير معروف
    var estimated by androidx.compose.runtime.mutableStateOf(false) // الحجم الكلي تقديري (m3u8)
    var speed by androidx.compose.runtime.mutableLongStateOf(0L)    // بايت بالثانية
    var note by androidx.compose.runtime.mutableStateOf("")         // المرحلة أو سبب الفشل
    var uri by androidx.compose.runtime.mutableStateOf("")          // رابط الملف بعد الاكتمال
    var doneAt by androidx.compose.runtime.mutableLongStateOf(0L)
    var fileName by androidx.compose.runtime.mutableStateOf("")     // اسم الملف النهائي مع الامتداد
    var durMs by androidx.compose.runtime.mutableLongStateOf(0L)    // مدة الفيديو
    var rowUri = ""      // ملف التنزيل الجزئي بالمعرض (للاستكمال بعد إغلاق التطبيق)
    var rowMime = ""
    var rowName = ""
    var lastBytes = 0L
    var lastT = 0L
    var lastUi = 0L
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
                it.fileName = f[4]
                it.durMs = f.getOrNull(5)?.toLongOrNull() ?: 0L
                it.page = f.getOrNull(6) ?: ""
                items.add(it)
            }
        }
    }

    // التنزيلات غير المكتملة (منتظرة/جارية/متوقفة) تنحفظ، وإذا انقفل التطبيق أو انقتلت العملية تستكمل أول ما تفتح التطبيق
    fun syncPending(ctx: Context) {
        val p = items.filter { it.state == 0 || it.state == 1 || it.state == 5 }
        prefs(ctx).edit().putString("dl_pending", p.joinToString("\n") { x ->
            listOf(x.name, x.url, x.page, x.rowUri, x.rowMime, x.rowName).joinToString("\t") { v -> v.replace("\t", " ").replace("\n", " ") }
        }).apply()
    }

    private var resumedOnce = false

    @Synchronized fun resumePending(ctx: Context) {
        if (resumedOnce) return
        resumedOnce = true
        init(ctx)
        val lines = (prefs(ctx).getString("dl_pending", "") ?: "").split("\n").filter { it.isNotBlank() }
        for (l in lines) {
            val f = l.split("\t")
            if (f.size < 2 || f[1].isBlank()) continue
            val url = f[1]
            // لو الخدمة لسا شغالة وعندها نفس التنزيل ما نكرره
            if (items.any { it.url == url && (it.state == 0 || it.state == 1 || it.state == 5) }) continue
            try {
                DownloadService.enqueue(ctx, f[0], url, f.getOrElse(2) { "" }, f.getOrElse(3) { "" }, f.getOrElse(4) { "" }, f.getOrElse(5) { "" })
            } catch (_: Throwable) {}
        }
    }

    // عدد التنزيلات المتزامنة (1..10، المبدئي 3)
    fun maxParallel(ctx: Context): Int = prefs(ctx).getInt("dl_max", 3).coerceIn(1, 10)
    fun setMaxParallel(ctx: Context, n: Int) { prefs(ctx).edit().putInt("dl_max", n.coerceIn(1, 10)).apply() }

    fun add(name: String, url: String, page: String = ""): DlItem {
        val it = DlItem(nextId++, name, url)
        it.page = page
        items.add(0, it)
        return it
    }

    // إعادة تسمية الملف بالمعرض (الامتداد يبقى كما هو). يرجّع نص الخطأ، أو null لو نجحت
    fun rename(ctx: Context, it: DlItem, newBase: String): String? {
        val clean = newBase.replace(Regex("[\\\\/:*?\"<>|\\t\\r\\n]+"), " ").trim().trimEnd('.').trim()
        if (clean.isEmpty()) return "الاسم فاضي"
        val ext = if (it.fileName.contains('.')) it.fileName.substringAfterLast('.') else ""
        val newName = if (ext.isNotEmpty()) "$clean.$ext" else clean
        if (newName == it.fileName) return null
        return try {
            val cv = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, newName) }
            val n = ctx.contentResolver.update(Uri.parse(it.uri), cv, null, null)
            if (n > 0) { it.fileName = newName; it.name = clean; save(ctx); null } else "ما قدرت أغيّر الاسم"
        } catch (_: Throwable) { "ما قدرت أغيّر الاسم" }
    }

    private fun save(ctx: Context) {
        val done = items.filter { it.state == 2 && it.uri.isNotEmpty() }.take(200)
        prefs(ctx).edit().putString("dl_hist", done.joinToString("\n") {
            "${it.name.replace("\t", " ").replace("\n", " ")}\t${it.uri}\t${it.bytes}\t${it.doneAt}\t${it.fileName.replace("\t", " ").replace("\n", " ")}\t${it.durMs}\t${it.page.replace("\t", " ").replace("\n", " ")}"
        }).apply()
    }

    fun finished(ctx: Context, it: DlItem, uri: Uri, finalName: String, size: Long) {
        it.uri = uri.toString(); it.bytes = size; it.total = size; it.pct = 100
        it.doneAt = System.currentTimeMillis(); it.speed = 0L; it.note = ""; it.state = 2
        it.fileName = finalName
        it.durMs = readDur(ctx, uri)
        save(ctx)
    }

    private fun readDur(ctx: Context, uri: Uri): Long = try {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, uri)
            r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } finally { r.release() }
    } catch (_: Throwable) { 0L }

    // تنزيلات قديمة (قبل هذي النسخة) ما عندها اسم بالامتداد ولا مدة: نجيبها من الملف مرة وحدة
    suspend fun ensureMeta(ctx: Context, it: DlItem) {
        if (it.state != 2 || it.uri.isEmpty() || (it.fileName.isNotEmpty() && it.durMs > 0L)) return
        withContext(Dispatchers.IO) {
            val u = Uri.parse(it.uri)
            if (it.fileName.isEmpty()) {
                try {
                    ctx.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) it.fileName = c.getString(0) ?: ""
                    }
                } catch (_: Throwable) {}
            }
            if (it.durMs <= 0L) it.durMs = readDur(ctx, u)
            save(ctx)
        }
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
        if (now - it.lastUi < 250L && pct < 100) return
        it.lastUi = now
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

private class DlJob(val name: String, val url: String, val item: DlItem) {
    @Volatile var row: Uri? = null
    @Volatile var tmp: java.io.File? = null
    @Volatile var tmp2: java.io.File? = null
    @Volatile var hasSlot = false
    @Volatile var resumeUri: Uri? = null
    @Volatile var resumeMime = ""
    @Volatile var resumeName = ""
}
private class KeyInfo(val uri: String, val iv: ByteArray?)
private class Seg(val url: String, val range: String?, val seq: Long, val key: KeyInfo?)
private class MediaPl(val segs: List<Seg>, val initSeg: Seg?, val live: Boolean)

// خدمة التحميل: تنزّل روابط الفيديو المباشرة (mp4 / mkv / webm ...) وقوائم HLS (m3u8) وتحفظها في Movies/GlassPlayer
// (تظهر مباشرة في مكتبة التطبيق والمعرض). التحميل متسلسل: واحد واحد، مع إشعار تقدم وزر إلغاء.
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private var started = false
    // كل التنزيلات الحية (منتظرة أو جارية أو متوقفة) ومهامها؛ ونحدّد كم واحد يشتغل بنفس اللحظة من الإعدادات
    private val active = ConcurrentHashMap<Long, DlJob>()
    private val jobs = ConcurrentHashMap<Long, Job>()
    private val waiting = ConcurrentSkipListSet<Long>()
    private val slotLock = Any()
    private var slotsUsed = 0
    private var doneId = 5000

    companion object {
        fun cancel(ctx: Context, id: Long) {
            ctx.startService(Intent(ctx, DownloadService::class.java).setAction(ACT_CANCEL).putExtra("id", id))
        }

        fun enqueue(ctx: Context, name: String, url: String, page: String = "", row: String = "", mime: String = "", outName: String = "") {
            val i = Intent(ctx, DownloadService::class.java).putExtra("name", name).putExtra("url", url).putExtra("page", page)
                .putExtra("row", row).putExtra("mime", mime).putExtra("oname", outName)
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
                // إلغاء تنزيل واحد (جاري أو منتظر أو متوقف)
                jobs[id]?.cancel()
                active.remove(id)?.item?.let { it.state = 4; it.speed = 0L; it.note = "" }
                Downloads.syncPending(applicationContext)
            } else {
                // إلغاء الكل (زر الإشعار)
                jobs.values.forEach { it.cancel() }
                active.values.forEach { it.item.state = 4; it.item.speed = 0L; it.item.note = "" }
                active.clear()
                Downloads.syncPending(applicationContext)
                toast("تم إلغاء التحميل")
            }
            finishIfIdle()
            return START_NOT_STICKY
        }
        val url = intent?.getStringExtra("url") ?: ""
        val name = intent?.getStringExtra("name") ?: "video"
        val page = intent?.getStringExtra("page") ?: ""
        val row = intent?.getStringExtra("row") ?: ""
        if (url.isBlank()) { finishIfIdle(); return START_NOT_STICKY }
        if (active.values.any { it.url == url }) {
            toast("هذا الفيديو قيد التحميل أصلاً")
        } else {
            val j = DlJob(name, url, Downloads.add(name, url, page))
            val oname = intent?.getStringExtra("oname") ?: ""
            if (row.isNotEmpty() && oname.isNotEmpty()) {
                j.resumeUri = try { Uri.parse(row) } catch (_: Throwable) { null }
                j.resumeMime = intent?.getStringExtra("mime")?.ifEmpty { null } ?: "video/mp4"
                j.resumeName = oname
            }
            active[j.item.id] = j
            Downloads.syncPending(applicationContext)
            jobs[j.item.id] = scope.launch {
                try { runOne(j) } finally {
                    active.remove(j.item.id); jobs.remove(j.item.id)
                    withContext(NonCancellable + Dispatchers.Main) { finishIfIdle() }
                }
            }
            toast(if (j.resumeUri != null) "استُكمل التحميل… تابعه من تبويب التنزيلات" else "بدأ التحميل… تابعه من تبويب التنزيلات")
        }
        return START_NOT_STICKY
    }

    private fun finishIfIdle() {
        if (active.isEmpty()) {
            started = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    // ───────────── الجدولة: كم تنزيل يشتغل بنفس اللحظة ─────────────

    private suspend fun acquire(j: DlJob) {
        val id = j.item.id
        while (true) {
            if (j.item.state == 5) { waiting.remove(id); delay(250); continue }   // متوقف مؤقتاً: ما ياخذ مكان
            waiting.add(id)
            val ok = synchronized(slotLock) {
                if (slotsUsed < Downloads.maxParallel(applicationContext) && waiting.first() == id) { slotsUsed++; true } else false
            }
            if (ok) { waiting.remove(id); j.hasSlot = true; return }
            delay(200)
        }
    }

    private fun release(j: DlJob) {
        synchronized(slotLock) { if (j.hasSlot) { j.hasSlot = false; slotsUsed-- } }
    }

    // نقطة التوقف: لو المستخدم أوقف التنزيل نفك مكانه وننتظر الاستكمال، وبعدها ناخذ مكان من جديد
    private suspend fun gate(j: DlJob) {
        if (j.item.state != 5) return
        release(j)
        j.item.speed = 0L
        while (j.item.state == 5) delay(250)
        j.item.state = 0
        acquire(j)
        j.item.state = 1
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
        val run = active.values.filter { it.item.state == 1 }
        val waitN = active.values.count { it.item.state == 0 }
        val extra = if (waitN == 0) "" else "  •  +$waitN بالانتظار"
        val n = if (run.size > 1) {
            val ps = run.map { it.item.pct }.filter { it >= 0 }
            val avg = if (ps.isEmpty()) 0 else ps.sum() / ps.size
            val sp = run.sumOf { it.item.speed }
            progNotif("تحميل ${run.size} فيديوهات", avg, ps.isEmpty(), (if (sp > 0L) "${fmtSize(sp)}/s" else "") + extra)
        } else progNotif(name, pct, indeterminate, sub + extra)
        getSystemService(NotificationManager::class.java).notify(NID_FG, n)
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
        j.item.state = if (j.item.state == 5) 5 else 0
        j.item.note = ""
        try {
            acquire(j)
            j.item.state = 1
            j.item.note = "جاري الاتصال…"
            progress(j.name, 0, true, "جاري الاتصال…", force = true)
            val r = doDownload(j)
            trace("DL done name=${r.third} mime=${r.second}")
            contentResolver.update(r.first, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            j.row = null
            val size = try { contentResolver.openFileDescriptor(r.first, "r")?.use { it.statSize } ?: j.item.bytes } catch (_: Throwable) { j.item.bytes }
            Downloads.finished(applicationContext, j.item, r.first, r.third, size)
            describeFile(r.first)
            notifyDone(r.third, r.first, r.second)
            toast("تم الحفظ في Movies/GlassPlayer")
        } catch (e: CancellationException) {
            discard(j)
            j.item.state = 4; j.item.speed = 0L; j.item.note = ""
            throw e
        } catch (e: Throwable) {
            discard(j)
            val msg = e.message ?: e.javaClass.simpleName
            trace("DL fail", e)
            j.item.state = 3; j.item.speed = 0L; j.item.note = msg
            toast("فشل التحميل: $msg")
            notifyFail(j.name, msg)
        } finally {
            waiting.remove(j.item.id)
            release(j)
            try { j.tmp?.delete() } catch (_: Throwable) {}
            j.tmp = null
            try { j.tmp2?.delete() } catch (_: Throwable) {}
            j.tmp2 = null
            Downloads.syncPending(applicationContext)
        }
    }

    // تشخيص: نسجّل في سجل التطبيق شكل الملف النهائي (أول بايتات + مسارات الفيديو والصوت) عشان نعرف ليش ما يشتغل
    private fun describeFile(uri: Uri) {
        try {
            val head = ByteArray(32)
            val n = contentResolver.openInputStream(uri)?.use { it.read(head) } ?: -1
            trace("DL file head=" + head.take(maxOf(n, 0)).joinToString("") { String.format("%02x", it) })
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(applicationContext, uri)
                trace("DL file mime=${r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_MIMETYPE)} dur=${r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)} video=${r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)} audio=${r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)} size=${r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)}x${r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)}")
            } finally { r.release() }
            val ex = android.media.MediaExtractor()
            try {
                ex.setDataSource(applicationContext, uri, null)
                for (i in 0 until ex.trackCount) trace("DL track $i ${ex.getTrackFormat(i)}")
            } finally { ex.release() }
        } catch (e: Throwable) {
            trace("DL describe failed", e)
        }
    }

    private fun discard(j: DlJob) {
        j.row?.let { try { contentResolver.delete(it, null, null) } catch (_: Throwable) {} }
        j.row = null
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
            WebHeaders.forUrl(u)?.forEach { (k, v) -> c.setRequestProperty(k, v) }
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

    // استكمال تنزيل مباشر انقطع (أُغلق التطبيق): نكمل من حجم الملف الجزئي. لو السيرفر ما يدعم الاستكمال نبدأ من الصفر
    private suspend fun tryResume(j: DlJob, uri: Uri): Triple<Uri, String, String>? {
        fun drop() { try { contentResolver.delete(uri, null, null) } catch (_: Throwable) {} }
        val off = try { contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L } catch (_: Throwable) { -1L }
        if (off <= 0L) { drop(); return null }
        val c = try { open(j.url, "bytes=$off-") } catch (_: Throwable) { drop(); return null }
        if (c.responseCode != 206) { c.disconnect(); drop(); return null }
        val total = c.getHeaderField("Content-Range")?.substringAfter('/', "")?.toLongOrNull() ?: (off + c.contentLengthLong)
        j.row = uri
        j.item.rowUri = uri.toString(); j.item.rowMime = j.resumeMime; j.item.rowName = j.resumeName
        trace("DL resume off=$off total=$total")
        try {
            pump(j, uri, c, BufferedInputStream(c.inputStream, 1 shl 16), off, total, true)
        } finally { c.disconnect() }
        return Triple(uri, j.resumeMime, j.resumeName)
    }

    private suspend fun doDownload(j: DlJob): Triple<Uri, String, String> = withContext(Dispatchers.IO) {
        j.resumeUri?.let { ru ->
            j.resumeUri = null
            val r = tryResume(j, ru)
            if (r != null) return@withContext r
        }
        val c = open(j.url)
        try {
            val ct = (c.contentType ?: "").lowercase(Locale.ROOT)
            val ins = BufferedInputStream(c.inputStream, 1 shl 16)
            ins.mark(16)
            val head = ByteArray(7)
            val n = ins.read(head)
            ins.reset()
            val isHls = n == 7 && String(head, Charsets.US_ASCII) == "#EXTM3U"
            trace("DL start ct=$ct hls=$isHls url=${j.url.take(120)}")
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
        trace("DIRECT ext=$ext mime=$mime total=$total")
        val name = fileName(j.name, ext)
        val uri = createRow(name, mime)
        j.row = uri
        j.item.rowUri = uri.toString(); j.item.rowMime = mime; j.item.rowName = name
        Downloads.syncPending(applicationContext)
        pump(j, uri, c, ins, 0L, total, false)
        return Triple(uri, mime, name)
    }

    // نسخ بيانات الاتصال للملف (من بايت startAt، مع إلحاق لو استكمال)، مع الإيقاف المؤقت والاستكمال
    private suspend fun pump(j: DlJob, uri: Uri, c: HttpURLConnection, ins: InputStream, startAt: Long, total: Long, append: Boolean) {
        var got = startAt
        var cur = c
        var inp: InputStream = ins
        try {
            val os = (if (append) contentResolver.openOutputStream(uri, "wa") else contentResolver.openOutputStream(uri))!!
            os.use { o ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val r = inp.read(buf)
                    if (r < 0) break
                    o.write(buf, 0, r)
                    got += r
                    currentCoroutineContext().ensureActive()
                    Downloads.track(j.item, got, if (total > 0) total else 0L, if (total > 0) (got * 100 / total).toInt() else -1)
                    if (total > 0) progress(j.name, (got * 100 / total).toInt(), false, "${mb(got)} / ${mb(total)}")
                    else progress(j.name, 0, true, mb(got))
                    // إيقاف مؤقت: نقطع الاتصال (عشان السيرفر ما يقطعه علينا) وبعد الاستكمال نكمل من نفس البايت
                    if (j.item.state == 5) {
                        try { cur.disconnect() } catch (_: Throwable) {}
                        gate(j)
                        j.item.note = "جاري الاستكمال…"
                        cur = open(j.url, "bytes=$got-")
                        inp = BufferedInputStream(cur.inputStream, 1 shl 16)
                        if (cur.responseCode != 206) {
                            // السيرفر ما يدعم الاستكمال: نقرأ ونتجاهل اللي نزل
                            var skip = got
                            while (skip > 0L) {
                                val sk = inp.skip(skip)
                                if (sk > 0L) skip -= sk else if (inp.read() < 0) break else skip--
                            }
                        }
                        j.item.note = ""
                    }
                }
            }
        } finally {
            if (cur !== c) try { cur.disconnect() } catch (_: Throwable) {}
        }
        if (total > 0 && got < total) throw IOException("انقطع التحميل قبل ما يكتمل")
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
        trace("HLS segs=${pl.segs.size} init=${pl.initSeg != null} enc=${pl.segs.first().key != null} first=${pl.segs.first().url.take(120)}")
        if (audioSeparate) toast("هذا الرابط صوته ملف منفصل: التحميل راح يكون بدون صوت")

        val t0 = System.currentTimeMillis()
        val tmp = java.io.File(cacheDir, "dl_${t0}.part")
        j.tmp = tmp
        val out = java.io.File(cacheDir, "dl_${t0}.mp4")
        j.tmp2 = out

        val keys = ConcurrentHashMap<String, ByteArray>()
        suspend fun load(s: Seg): ByteArray {
            var d = fetchRetry(s.url, s.range)
            val k = s.key
            if (k != null) {
                val kb = keys[k.uri] ?: fetchRetry(k.uri, null).also { keys[k.uri] = it }
                d = decrypt(d, kb, ivFor(k, s.seq))
            }
            // شرائح TS: نقص أي شوائب قبل البداية الحقيقية ونضبط الحجم على مضاعفات 188 عشان الدمج يطلع سليم
            return if (pl.initSeg == null) cleanTs(d) else d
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
                    bytes += p.size
                    sem.release()
                    done++
                    Downloads.track(j.item, bytes, if (done >= 3) bytes * total / done else 0L, done * 100 / total, estimated = true)
                    progress(j.name, done * 100 / total, false, "$done/$total  •  ${mb(bytes)}")
                    gate(j)   // إيقاف مؤقت (الشرائح الجاهزة تنتظر والباقي يوقف)
                }
            }
        }
        val t1 = System.currentTimeMillis()
        try { val h = ByteArray(16); java.io.FileInputStream(tmp).use { it.read(h) }; trace("HLS tmp size=${tmp.length()} head=" + h.joinToString("") { String.format("%02x", it) }) } catch (_: Throwable) {}

        // نحوّل الملف المدموج (TS أو fMP4) إلى mp4 عادي بدون إعادة ترميز، ونفحص الناتج قبل ما نعتمده.
        // لو التحويل أو الفحص فشل نحفظ الملف الأصلي كما هو بدل ما يطلع ملف تالف
        val fmp4 = pl.initSeg != null
        j.item.note = "جاري التحويل إلى mp4…"; j.item.speed = 0L
        progress(j.name, 100, true, "جاري التحويل إلى mp4…", force = true)
        val ok = remuxToMp4(tmp, out)
        val t2 = System.currentTimeMillis()
        trace("HLS remux ok=$ok why=$remuxWhy out=${out.length()}")
        if (!ok) {
            if (fmp4) {
                toast("ما قدرت أحوّله، انحفظ بصيغته الأصلية ($remuxWhy)")
                return saveTmp(j, tmp, fileName(j.name, "mp4"), "video/mp4")
            }
            toast("ما قدرت أحوّله لـ mp4، انحفظ بصيغة ts ($remuxWhy)")
            return saveTmp(j, tmp, fileName(j.name, "ts"), "video/mp2t")
        }
        j.item.note = "جاري الحفظ…"
        progress(j.name, 100, true, "جاري الحفظ…", force = true)
        val r = saveTmp(j, out, fileName(j.name, "mp4"), "video/mp4")
        val t3 = System.currentTimeMillis()
        toast("تحميل ${(t1 - t0) / 1000}ث • تحويل ${(t2 - t1) / 1000}ث • حفظ ${(t3 - t2) / 1000}ث")
        return r
    }

    private fun saveTmp(j: DlJob, tmp: java.io.File, name: String, mime: String): Triple<Uri, String, String> {
        val uri = createRow(name, mime)
        j.row = uri
        tmp.inputStream().use { i -> contentResolver.openOutputStream(uri)!!.use { o -> i.copyTo(o, 1 shl 20) } }
        return Triple(uri, mime, name)
    }

    // شرائح TS أحياناً يسبقها شوائب (ترويسة صورة مثلاً): نلاقي أول بايت 0x47 تتكرر بعده كل 188 بايت ونقص ما قبله
    private fun cleanTs(d: ByteArray): ByteArray {
        val n = d.size
        if (n < 188 * 5) return d
        val limit = minOf(n - 188 * 5, 1 shl 16)
        var off = 0
        while (off <= limit) {
            if (d[off] == 0x47.toByte()) {
                var ok = true
                for (k in 1..4) if (d[off + 188 * k] != 0x47.toByte()) { ok = false; break }
                if (ok) break
            }
            off++
        }
        if (off > limit) return d
        val end = off + (n - off) / 188 * 188
        return if (off == 0 && end == n) d else d.copyOfRange(off, end)
    }

    // تحويل TS / fMP4 إلى MP4 عادي بدون إعادة ترميز (MediaExtractor + MediaMuxer). يدعم H.264 / H.265 / AAC.
    // يرجّع true فقط لو الملف الناتج انفتح وفحصناه (فيه فيديو وله مدة منطقية)
    private val remuxWhyTl = ThreadLocal<String>()
    private var remuxWhy: String
        get() = remuxWhyTl.get() ?: ""
        set(v) { remuxWhyTl.set(v) }
    private fun fail(why: String): Boolean { remuxWhy = why; return false }

    private fun remuxToMp4(src: java.io.File, dst: java.io.File): Boolean {
        try { dst.delete() } catch (_: Throwable) {}
        val ex = android.media.MediaExtractor()
        var mux: android.media.MediaMuxer? = null
        var started = false
        try {
            ex.setDataSource(src.path)

            // 1) نحدد المسارات المدعومة، ونجيب أول وقت لكل مسار بمستخرج مستقل.
            // (الصوت بملفات TS يبدأ عادة قبل الفيديو بشوي: لو اعتمدنا وقت أول عينة بس، عينات الصوت الأولى
            //  كانت تنقلب سالبة وتتصفّر فيخرب الملف. نعتمد أصغر وقت بين المسارات.)
            val keep = ArrayList<Int>()
            val audioTr = HashSet<Int>()
            val aacTr = HashSet<Int>()
            val firstT = HashMap<Int, Long>()
            var hasVideo = false
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mt = f.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                // AV1 (4K من يوتيوب وغيره) وVP9 وOpus ندخلهم بعد: قبل كان أي مسار غير H.264/H.265/AAC يوقف التحويل ويحفظ الملف خام
                val isV = mt == "video/avc" || mt == "video/hevc" || mt == "video/av01" || mt == "video/x-vnd.on2.vp9"
                val isA = mt == "audio/mp4a-latm" || mt == "audio/opus"
                // صوت أو فيديو بصيغة ما يدعمها mp4: ما نحوّل عشان ما نفقد الصوت أو الصورة بصمت
                if ((mt.startsWith("audio/") && !isA) || (mt.startsWith("video/") && !isV)) return fail("track "+mt+" unsupported")
                if (!isV && !isA) continue
                var t0 = -1L
                val probe = android.media.MediaExtractor()
                try {
                    probe.setDataSource(src.path)
                    probe.selectTrack(i)
                    t0 = probe.sampleTime
                } finally { probe.release() }
                if (t0 < 0L) { if (isV) return fail("video has no samples") else continue }
                keep.add(i)
                firstT[i] = t0
                if (isA) { audioTr.add(i); if (mt == "audio/mp4a-latm") aacTr.add(i) } else hasVideo = true
            }
            if (!hasVideo) return fail("no video track found")
            val base = firstT.values.minOrNull() ?: 0L

            // 2) نجهّز الـ muxer
            val m = android.media.MediaMuxer(dst.path, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mux = m
            val map = HashMap<Int, Int>()
            var bufSize = 8 shl 20
            for (i in keep) {
                val f = ex.getTrackFormat(i)
                if (i in audioTr) {
                    // بعض ملفات TS ما تعطي إعدادات AAC: نبنيها من معدل العينات وعدد القنوات
                    if (i in aacTr && !f.containsKey("csd-0")) {
                        val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)
                        val idx = rates.indexOf(f.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE))
                        if (idx < 0) return fail("bad aac sample rate")
                        val ch = f.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
                        val cfg = (2 shl 11) or (idx shl 7) or (ch shl 3)
                        f.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(byteArrayOf((cfg shr 8).toByte(), (cfg and 0xFF).toByte())))
                    }
                } else {
                    val vm = f.getString(android.media.MediaFormat.KEY_MIME) ?: ""
                    if ((vm == "video/avc" || vm == "video/hevc") && !f.containsKey("csd-0")) return fail("video missing csd-0")
                    if (f.containsKey(android.media.MediaFormat.KEY_ROTATION)) {
                        try { m.setOrientationHint(f.getInteger(android.media.MediaFormat.KEY_ROTATION)) } catch (_: Throwable) {}
                    }
                }
                map[i] = m.addTrack(f)
                ex.selectTrack(i)
                if (f.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) bufSize = maxOf(bufSize, f.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE))
            }
            m.start()
            started = true

            // 3) ننسخ العينات. لو الوقت قفز (شريحة بدأت من الصفر / فجوة كبيرة) نكمّل بعد آخر عينة بدل ما يتخربط الملف
            val buf = java.nio.ByteBuffer.allocate(bufSize)
            val info = android.media.MediaCodec.BufferInfo()
            val last = HashMap<Int, Long>()
            val gap = HashMap<Int, Long>()
            val shift = HashMap<Int, Long>()
            for (i in keep) { last[i] = -1L; gap[i] = if (i in audioTr) 23_000L else 33_000L; shift[i] = 0L }
            var maxT = 0L
            var samples = 0
            var aacLogged = false
            var audioFrames = 0L
            var audioEnd = 0L
            val aIdx = HashMap<Int, Long>()
            val aStart = HashMap<Int, Long>()
            val rateOf = HashMap<Int, Int>()
            for (i in audioTr) try { rateOf[i] = ex.getTrackFormat(i).getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE) } catch (_: Throwable) {}
            while (true) {
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                val tr = ex.sampleTrackIndex
                val ti = map[tr]
                if (ti != null) {
                    val raw = ex.sampleTime - base
                    val l = last[tr] ?: -1L
                    var t = raw + (shift[tr] ?: 0L)
                    if (l >= 0L && (t < l - 2_000_000L || t > l + 30_000_000L)) {
                        val ns = l + (gap[tr] ?: 33_000L) - raw
                        shift[tr] = ns
                        t = raw + ns
                    }
                    if (t < 0L) t = 0L
                    if (tr in audioTr && l >= 0L && t <= l) t = l + 1L
                    if (t > l) {
                        if (l >= 0L) gap[tr] = (t - l).coerceIn(1_000L, 200_000L)
                        last[tr] = t
                    }
                    val key = (ex.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    val adts = tr in aacTr && n >= 7 && (buf.get(0).toInt() and 0xFF) == 0xFF && (buf.get(1).toInt() and 0xF0) == 0xF0
                    if (tr in audioTr && !aacLogged) {
                        aacLogged = true
                        val hb = StringBuilder()
                        for (q in 0 until minOf(n, 12)) hb.append(String.format("%02x", buf.get(q)))
                        trace("AAC first sample size=$n adts=$adts head=$hb")
                    }
                    if (adts) {
                        // عينة الصوت من TS فيها إطار أو أكثر من AAC بترويسات ADTS: mp4 يحتاج كل إطار لحاله بدون ترويسة.
                        // نقسمها، ونعطي كل إطار وقته بالعدّ (إطار = 1024 عينة) بدل الاعتماد على أوقات الاستخراج اللي تتخبط شوي،
                        // لأن الـ muxer يرفض أي وقت أقل من اللي قبله
                        val sr = (rateOf[tr] ?: 44100).toLong()
                        var idx = aIdx[tr] ?: 0L
                        var st = aStart[tr] ?: 0L
                        val pes = if (raw < 0L) 0L else raw
                        if (idx == 0L) st = pes
                        else {
                            val d = pes - (st + idx * 1024L * 1_000_000L / sr)
                            if (d > 500_000L && d < 5_000_000L) st += d   // فجوة صمت حقيقية: نلحق وقت المصدر
                        }
                        var pos = 0
                        var k = 0
                        while (pos + 7 <= n) {
                            val b1 = buf.get(pos + 1).toInt() and 0xFF
                            if ((buf.get(pos).toInt() and 0xFF) != 0xFF || (b1 and 0xF0) != 0xF0) break
                            val len = ((buf.get(pos + 3).toInt() and 3) shl 11) or ((buf.get(pos + 4).toInt() and 0xFF) shl 3) or ((buf.get(pos + 5).toInt() and 0xFF) ushr 5)
                            val hdr = if ((b1 and 1) == 1) 7 else 9
                            if (len <= hdr || pos + len > n) break
                            val tf = st + idx * 1024L * 1_000_000L / sr
                            info.set(pos + hdr, len - hdr, tf, 0)
                            m.writeSampleData(ti, buf, info)
                            samples++
                            idx++
                            k++
                            last[tr] = tf
                            if (tf > maxT) maxT = tf
                            pos += len
                        }
                        if (k == 0) return fail("bad adts sample")
                        aIdx[tr] = idx
                        aStart[tr] = st
                        audioFrames += k
                        if (pes > audioEnd) audioEnd = pes
                    } else {
                        info.set(0, n, t, if (key) android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        m.writeSampleData(ti, buf, info)
                        samples++
                        if (tr in audioTr) { audioFrames++; if (t > audioEnd) audioEnd = t }
                        if (t > maxT) maxT = t
                    }
                }
                ex.advance()
            }
            if (samples == 0) return fail("no samples written")
            // لو الصوت بقي عينات مجمّعة وما قدرنا نقسمها (عدد العينات أقل بكثير من المتوقع) ما نعتمد الملف
            if (audioEnd > 0L && aacTr.isNotEmpty()) {
                val expect = audioEnd / (1_000_000L * 1024L / (rateOf.values.firstOrNull() ?: 44100).toLong())
                if (audioFrames * 3L < expect) return fail("audio samples aggregated $audioFrames/$expect")
            }
            m.stop()
            started = false

            // 4) نفحص الملف الناتج: لازم ينفتح وفيه فيديو ومدته منطقية
            if (dst.length() < 1024L) return fail("output too small")
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(dst.path)
                val dur = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                if (r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes") return fail("output has no video")
                if (dur <= 0L || dur < maxT / 2000L) return fail("bad duration "+dur+"ms")
            } finally { r.release() }
            val chk = android.media.MediaExtractor()
            try {
                chk.setDataSource(dst.path)
                if (chk.trackCount < keep.size) return fail("output tracks "+chk.trackCount)
            } finally { chk.release() }
            return true
        } catch (e: Throwable) {
            trace("REMUX exception", e)
            return fail(e.javaClass.simpleName + ": " + (e.message ?: ""))
        } finally {
            try { if (started) mux?.stop() } catch (_: Throwable) {}
            try { mux?.release() } catch (_: Throwable) {}
            try { ex.release() } catch (_: Throwable) {}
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
