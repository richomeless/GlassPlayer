package com.glass.player

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle

// استقبال فيديو مشارَك من Google Photos أو المعرض أو أي تطبيق (مشاركة ← Glass Player).
// ما نعرض شاشة: نحوّل الفيديو لـ MainActivity بنفس طريقة "فتح بواسطة" (ACTION_VIEW)،
// فيشتغل بنفس مسار الفيديوهات الخارجية الموجود أصلاً بالتطبيق.
class ShareReceiverActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = firstVideoUri(intent)
        if (uri != null) {
            val go = Intent(Intent.ACTION_VIEW).apply {
                setClass(this@ShareReceiverActivity, MainActivity::class.java)
                setDataAndType(uri, intent.type ?: "video/*")
                clipData = ClipData.newRawUri("", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try { startActivity(go) } catch (_: Throwable) {}
        }
        finish()
    }

    @Suppress("DEPRECATION")
    private fun firstVideoUri(i: Intent?): Uri? {
        if (i == null) return null
        return try {
            when (i.action) {
                Intent.ACTION_SEND ->
                    if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    else i.getParcelableExtra(Intent.EXTRA_STREAM)
                Intent.ACTION_SEND_MULTIPLE ->
                    (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))?.firstOrNull()
                else -> null
            } ?: i.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        } catch (_: Throwable) { null }
    }
}
