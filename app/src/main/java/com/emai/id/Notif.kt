package com.emai.id

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Notifikasi email masuk: cek berkala IMAP akun aktif (15 menit, batas
 *  minimum WorkManager), notifikasi Android bila ada email baru belum dibaca. */
object MailNotif {
    private const val WORK = "emai-mail-check"
    private const val CHANNEL = "emai_mail"

    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<MailCheckWorker>(15, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            ).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            WORK, ExistingPeriodicWorkPolicy.KEEP, req
        )
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork(WORK)
    }

    fun notifyNew(ctx: Context, acc: Account, msgs: List<Msg>) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Email masuk", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val nm = NotificationManagerCompat.from(ctx)
        msgs.take(3).forEach { m ->
            val builder = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(m.from.ifBlank { acc.email })
                .setContentText(m.subject.ifBlank { "(tanpa subjek)" })
                .setContentIntent(open)
                .setAutoCancel(true)
            extractOtp(m.subject)?.let { code ->
                val copy = PendingIntent.getBroadcast(
                    ctx, code.hashCode(),
                    Intent(ctx, CopyOtpReceiver::class.java).putExtra("otp", code),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                builder.addAction(android.R.drawable.ic_menu_edit,
                    "Salin kode $code", copy)
            }
            val n = builder.build()
            try { nm.notify((acc.id.hashCode() + m.uid).toInt(), n) } catch (_: SecurityException) { }
        }
        if (msgs.size > 3) {
            val n = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("EmAi")
                .setContentText("${msgs.size} email baru di ${acc.email}")
                .setContentIntent(open).setAutoCancel(true).build()
            try { nm.notify(acc.id.hashCode(), n) } catch (_: SecurityException) { }
        }
    }
}

class MailCheckWorker(ctx: Context, params: WorkerParameters) :
    CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!Store.setting(ctx, "notif", true)) return Result.success()
        val accounts = Store.loadAccounts(ctx)
        val acc = accounts.firstOrNull { it.id == Store.activeId(ctx) }
            ?: accounts.firstOrNull() ?: return Result.success()
        return try {
            val msgs = ImapClient(acc).fetch("Inbox")
            val maxUid = msgs.maxOfOrNull { it.uid } ?: 0L
            val prefs = ctx.getSharedPreferences("emai_notif", Context.MODE_PRIVATE)
            val key = "last_uid_${acc.id}"
            val last = prefs.getLong(key, 0L)
            if (last == 0L) {
                // Pertama kali: jadikan baseline, jangan notifikasi email lama
                prefs.edit().putLong(key, maxUid).apply()
            } else if (maxUid > last) {
                val fresh = msgs.filter { it.uid > last && !it.seen }
                if (fresh.isNotEmpty()) MailNotif.notifyNew(ctx, acc, fresh)
                prefs.edit().putLong(key, maxUid).apply()
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

/** Deteksi kode OTP 4-8 digit dengan konteks OTP/verifikasi/kode. */
fun extractOtp(subject: String, body: String = ""): String? {
    val text = "$subject\n$body"
    val ctx = "(?:otp|verifikasi|verification|kode|code|pin|sandi sekali)"
    Regex("(?i)$ctx[^0-9]{0,40}([0-9]{4,8})\\b").find(text)?.let {
        return it.groupValues[1]
    }
    Regex("(?i)\\b([0-9]{4,8})\\b[^0-9]{0,40}$ctx").find(text)?.let {
        return it.groupValues[1]
    }
    // Subjek berisi kode 6 digit berdiri sendiri
    if (Regex("(?i)$ctx").containsMatchIn(subject))
        Regex("\\b([0-9]{6})\\b").find(subject)?.let { return it.groupValues[1] }
    return null
}

class CopyOtpReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val code = intent.getStringExtra("otp") ?: return
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("OTP", code))
        android.widget.Toast.makeText(ctx, "Kode $code tersalin",
            android.widget.Toast.LENGTH_SHORT).show()
    }
}
