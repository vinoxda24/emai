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
            val n = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(m.from.ifBlank { acc.email })
                .setContentText(m.subject.ifBlank { "(tanpa subjek)" })
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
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
