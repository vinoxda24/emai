package com.emai.id

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Notifikasi email masuk real-time: foreground service memegang koneksi
 * IMAP IDLE per akun (semua akun yang notifikasinya hidup), server
 * mendorong email baru dalam hitungan detik. Jauh lebih hemat baterai
 * daripada polling 1 menit (tiap polling = TLS + login ulang per akun).
 * WorkManager 15 menit tetap jalan sebagai cadangan bila service dimatikan
 * sistem/TECNO battery saver.
 * Kode OTP langsung tampil di judul notifikasi + tombol Salin kode.
 */
object MailNotif {
    private const val WORK = "emai-mail-check"
    private const val CHANNEL = "emai_mail"
    private const val CHANNEL_OTP = "emai_otp"
    private const val CHANNEL_WATCH = "emai_watch"

    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<MailCheckWorker>(15, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            ).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            WORK, ExistingPeriodicWorkPolicy.UPDATE, req
        )
        // Saklar Realtime di Pengaturan: off = service berhenti total,
        // tinggal cek cadangan 15 menit. On = IMAP IDLE jalan lagi.
        if (Store.setting(ctx, "realtime", true)) {
            runCatching {
                ContextCompat.startForegroundService(
                    ctx, Intent(ctx, MailWatchService::class.java))
            }
        } else ctx.stopService(Intent(ctx, MailWatchService::class.java))
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork(WORK)
        ctx.stopService(Intent(ctx, MailWatchService::class.java))
    }

    private fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Email masuk",
                NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_OTP, "Kode OTP",
                NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_WATCH, "Pemantau email",
                NotificationManager.IMPORTANCE_LOW))
    }

    private fun largeIcon(ctx: Context) = runCatching {
        android.graphics.BitmapFactory.decodeResource(
            ctx.resources, R.drawable.mail_icon)
    }.getOrNull()

    fun watchNotification(ctx: Context): Notification {
        ensureChannels(ctx)
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(ctx, CHANNEL_WATCH)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setLargeIcon(largeIcon(ctx))
            .setContentTitle("EmAi memantau email")
            .setContentText("Kode OTP langsung muncul di sini")
            .setContentIntent(open)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    fun lastUid(ctx: Context, acc: Account): Long =
        ctx.getSharedPreferences("emai_notif", Context.MODE_PRIVATE)
            .getLong("last_uid_${acc.id}", 0L)

    fun saveLastUid(ctx: Context, acc: Account, uid: Long) {
        if (uid > lastUid(ctx, acc))
            ctx.getSharedPreferences("emai_notif", Context.MODE_PRIVATE)
                .edit().putLong("last_uid_${acc.id}", uid).apply()
    }

    fun notifyNew(ctx: Context, acc: Account, msgs: List<Msg>,
                  bodies: Map<Long, String> = emptyMap()) {
        ensureChannels(ctx)
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val nm = NotificationManagerCompat.from(ctx)
        // OTP tampil duluan, jangan ketimbun email biasa.
        val ordered = msgs.sortedWith(
            compareByDescending<Msg> {
                extractOtp(it.subject, bodies[it.uid] ?: "") != null
            }.thenByDescending { it.uid })
        // Bubble OTP dipicu duluan, sebelum notifikasi email biasa,
        // biar ngga ketimbun/kehabisan slot take(5) pas banjir email.
        ordered.firstNotNullOfOrNull {
            extractOtp(it.subject, bodies[it.uid] ?: "")
        }?.let { OtpBubble.show(ctx, it) }
        ordered.take(5).forEach { m ->
            val code = extractOtp(m.subject, bodies[m.uid] ?: "")
            val builder = if (code != null) {
                val copy = PendingIntent.getBroadcast(
                    ctx, (acc.id + m.uid).hashCode(),
                    Intent(ctx, CopyOtpReceiver::class.java).putExtra("otp", code),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                NotificationCompat.Builder(ctx, CHANNEL_OTP)
                    .setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setLargeIcon(largeIcon(ctx))
                    .setContentTitle("Kode OTP: $code")
                    .setContentText("${m.from} • ${acc.email}")
                    .setStyle(NotificationCompat.BigTextStyle().bigText(
                        "Kode OTP: $code\n${m.subject}\n${m.from} → ${acc.email}"))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .addAction(android.R.drawable.ic_menu_edit, "Salin kode", copy)
            } else {
                NotificationCompat.Builder(ctx, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setLargeIcon(largeIcon(ctx))
                    .setContentTitle(m.from.ifBlank { acc.email })
                    .setContentText(m.subject.ifBlank { "(tanpa subjek)" })
                    .setStyle(NotificationCompat.BigTextStyle().bigText(
                        "${m.subject}\n${acc.email}"))
            }
            val n = builder.setContentIntent(open).setAutoCancel(true).build()
            try { nm.notify((acc.id.hashCode() + m.uid).toInt(), n) }
            catch (_: SecurityException) { }
        }
        if (msgs.size > 5) {
            val n = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("EmAi")
                .setContentText("${msgs.size} email baru di ${acc.email}")
                .setContentIntent(open).setAutoCancel(true).build()
            try { nm.notify(acc.id.hashCode(), n) } catch (_: SecurityException) { }
        }
    }
}

/**
 * Foreground service pemantau IMAP IDLE semua akun. Supervisor mengecek
 * daftar akun tiap menit: akun ditambah/dihapus/notifikasi per akun
 * diubah -> watcher dibangun ulang tanpa perlu restart app.
 * Koneksi putus -> sambung lagi sesudah 20 detik.
 */
class MailWatchService : Service() {
    companion object {
        /** Buat indikator titik di header: >0 = realtime tersambung. */
        @Volatile var connectedAccounts = 0
        @Volatile var serviceRunning = false
        /** Error watcher terakhir, ditampilkan di Pengaturan buat diagnosis. */
        @Volatile var lastError = ""
        /** Jam cek inbox terakhir sukses (epoch ms), buat diagnosis. */
        @Volatile var lastCheck = 0L
        /** Bubble lagi tampil: service menahan proses biar overlay
         *  ngga ikut mati pas keluar app (TECNO membunuh proses cache). */
        @Volatile var bubbleHold = false
    }
    private val connectedIds = mutableSetOf<String>()
    @Volatile private var running = false
    @Volatile private var signature = ""
    private var clients = mutableListOf<ImapClient>()
    private var threads = mutableListOf<Thread>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra("bubbleHold", false) == true)
            bubbleHold = true
        val watch = Store.setting(this, "notif", true) &&
            Store.setting(this, "realtime", true)
        if (!watch && !bubbleHold) {
            stopSelf(); return START_NOT_STICKY
        }
        val notif = MailNotif.watchNotification(this)
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(9001, notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(9001, notif)
        serviceRunning = true
        if (watch && !running) {
            running = true
            Thread { supervise() }.apply { isDaemon = true }.start()
        }
        return START_STICKY
    }

    private fun accounts(): List<Account> =
        Store.loadAccounts(this).filter { it.notif }

    private fun sigOf(list: List<Account>): String = list.joinToString("|") {
        "${it.id}:${it.email}:${it.refreshToken.hashCode()}:${it.pass.hashCode()}"
    }

    private fun supervise() {
        while (running) {
            val list = accounts()
            val sig = sigOf(list)
            if (sig != signature) {
                signature = sig
                stopWatchers()
                list.forEach { acc -> startWatcher(acc, sig) }
            }
            var slept = 0
            while (running && slept < 15_000) { Thread.sleep(1000); slept += 1000 }
        }
    }

    private fun startWatcher(acc: Account, sig: String) {
        val t = Thread {
            while (running && signature == sig) {
                val client = ImapClient(acc)
                synchronized(clients) { clients.add(client) }
                try {
                    client.watchInbox(
                        MailNotif.lastUid(this, acc),
                        shouldRun = { running && signature == sig },
                        onState = { up ->
                        synchronized(connectedIds) {
                            if (up) { connectedIds.add(acc.id); lastError = "" }
                            else connectedIds.remove(acc.id)
                            connectedAccounts = connectedIds.size
                        }
                        lastCheck = System.currentTimeMillis()
                    }, onBaseline = { uid ->
                        // Simpan baseline biar worker cadangan juga ngga
                        // menganggap email lama sebagai baru.
                        MailNotif.saveLastUid(this, acc, uid)
                    }) { fresh ->
                        MailNotif.notifyNew(this, acc,
                            fresh.map { it.first },
                            fresh.associate { it.first.uid to it.second })
                        fresh.maxOfOrNull { it.first.uid }?.let {
                            MailNotif.saveLastUid(this, acc, it) }
                    }
                } catch (e: Exception) {
                    // jaringan/server/token putus: catat buat Pengaturan,
                    // tunggu lalu sambung lagi (jangan gagal senyap)
                    lastError = e.message?.take(140) ?: e.javaClass.simpleName
                } finally {
                    synchronized(connectedIds) {
                        connectedIds.remove(acc.id)
                        connectedAccounts = connectedIds.size
                    }
                    synchronized(clients) { clients.remove(client) }
                    client.close()
                }
                // Reconnect agresif 3 detik (dulu 20): abort socket di
                // TECNO sering, jeda lama bikin status "belum tersambung"
                // dan OTP telat kedeteksi. Cek awal tiap reconnect juga
                // menangkap email yang masuk pas koneksi putus.
                var slept = 0
                while (running && signature == sig && slept < 3_000) {
                    Thread.sleep(500); slept += 500
                }
            }
        }
        t.isDaemon = true
        synchronized(threads) { threads.add(t) }
        t.start()
    }

    private fun stopWatchers() {
        synchronized(clients) { clients.forEach { it.close() }; clients.clear() }
        synchronized(threads) { threads.clear() }
    }

    override fun onDestroy() {
        running = false
        serviceRunning = false
        synchronized(connectedIds) { connectedIds.clear(); connectedAccounts = 0 }
        stopWatchers()
        super.onDestroy()
    }
}

/** Sesudah HP restart: hidupkan lagi pemantau (WorkManager pasti jalan,
 *  foreground service dicoba; bila ditolak sistem, jalan lagi pas app dibuka). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED &&
            Store.setting(ctx, "notif", true)) MailNotif.schedule(ctx)
    }
}

/** Cadangan 15 menit: cek SEMUA akun, bukan cuma akun aktif. */
class MailCheckWorker(ctx: Context, params: WorkerParameters) :
    CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!Store.setting(ctx, "notif", true)) return Result.success()
        var anyFail = false
        for (acc in Store.loadAccounts(ctx).filter { it.notif }) {
            try {
                val msgs = ImapClient(acc).fetch("Inbox")
                val maxUid = msgs.maxOfOrNull { it.uid } ?: 0L
                val last = MailNotif.lastUid(ctx, acc)
                if (last == 0L) {
                    MailNotif.saveLastUid(ctx, acc, maxUid)
                } else if (maxUid > last) {
                    // Anti-banjir: lastUid basi (service lama mati) jangan
                    // bikin email lama bunyi semua. Worker cuma notifikasi
                    // email yang benar-benar baru-baru ini (30 menit).
                    val cutoff = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
                    val fresh = msgs.filter {
                        it.uid > last && (it.ts == 0L || it.ts >= cutoff ||
                            extractOtp(it.subject) != null)
                    }
                    if (fresh.isNotEmpty()) {
                        val bodies = fresh.take(5)
                            .filter { extractOtp(it.subject) == null }
                            .associate { m ->
                                m.uid to runCatching {
                                    ImapClient(acc).fetchBody("Inbox", m.uid)
                                }.getOrDefault("")
                            }
                        MailNotif.notifyNew(ctx, acc, fresh, bodies)
                    }
                    MailNotif.saveLastUid(ctx, acc, maxUid)
                }
            } catch (_: Exception) { anyFail = true }
        }
        return if (anyFail) Result.retry() else Result.success()
    }
}

/** Deteksi kode OTP 4-8 digit dengan konteks OTP/verifikasi/kode. */
fun extractOtp(subject: String, body: String = ""): String? {
    val text = "$subject\n$body"
    val ctx = "(?:otp|verifikasi|verification|kode keamanan|security code|" +
        "kode|code|pin|passcode|one[- ]time|sandi sekali)"
    Regex("(?i)$ctx[^0-9]{0,40}([0-9]{4,8})\\b").find(text)?.let {
        return it.groupValues[1]
    }
    Regex("(?i)\\b([0-9]{4,8})\\b[^0-9]{0,40}$ctx").find(text)?.let {
        return it.groupValues[1]
    }
    // Subjek berisi kode 6 digit berdiri sendiri
    if (Regex("(?i)$ctx").containsMatchIn(subject)) {
        Regex("\\b([0-9]{6})\\b").find(subject)?.let { return it.groupValues[1] }
        // Konteks OTP di subjek, kode 6 digit berdiri sendiri di body
        Regex("\\b([0-9]{6})\\b").find(body)?.let { return it.groupValues[1] }
    }
    return null
}

class CopyOtpReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val code = intent.getStringExtra("otp") ?: return
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("OTP", code))
        android.widget.Toast.makeText(ctx, "Kode $code tersalin",
            android.widget.Toast.LENGTH_SHORT).show()
    }
}


/**
 * Bubble pop-up OTP kayak Messenger: melayang di atas app lain
 * (izin overlay "Tampil di atas aplikasi lain"), klik = salin kode,
 * hilang sendiri 30 detik. Opsi di Pengaturan, default mati.
 * Notifikasi bar tetap jalan apa pun keadaan bubble.
 */
object OtpBubble {
    private var view: android.view.View? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var circleBmp: android.graphics.Bitmap? = null

    /** Bitmap lingkaran 144px, decode+potong di background thread dan
     *  di-cache: dulu decode 512px + canvas di main thread tiap bubble
     *  tampil, ikut menyumbang Choreographer skipped frames. */
    private fun circleBitmap(app: Context): android.graphics.Bitmap? {
        circleBmp?.let { return it }
        val bmp = runCatching {
            android.graphics.BitmapFactory.decodeResource(
                app.resources, R.drawable.mail_icon)
        }.getOrNull() ?: return null
        val size = 144
        val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, size, size, true)
        val circle = android.graphics.Bitmap.createBitmap(
            size, size, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(circle).apply {
            val paint = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                shader = android.graphics.BitmapShader(
                    scaled, android.graphics.Shader.TileMode.CLAMP,
                    android.graphics.Shader.TileMode.CLAMP)
            }
            drawCircle(size / 2f, size / 2f, size / 2f, paint)
        }
        circleBmp = circle
        return circle
    }

    /** force=true buat tombol Tes bubble: tampil walau saklar mati,
     *  kegagalan dilaporkan toast, ngga gagal senyap. */
    fun show(ctx: Context, code: String, force: Boolean = false) {
        val app = ctx.applicationContext
        if (!force && !Store.setting(app, "bubble", false)) return
        if (Build.VERSION.SDK_INT >= 23 &&
            !android.provider.Settings.canDrawOverlays(app)) {
            if (force) handler.post {
                android.widget.Toast.makeText(app,
                    "Izin overlay belum aktif", android.widget.Toast.LENGTH_LONG).show()
            }
            return
        }
        // Tahan proses pakai foreground service: tanpa ini, keluar app
        // = proses cache dibunuh TECNO = overlay bubble ikut hilang.
        runCatching {
            ContextCompat.startForegroundService(app,
                Intent(app, MailWatchService::class.java)
                    .putExtra("bubbleHold", true))
        }
        Thread {
            val circle = circleBitmap(app)
            handler.post {
            runCatching {
                // Batalkan timer hide bubble sebelumnya: timer lama yang
                // ngga dibatalkan membunuh bubble baru di tengah jalan.
                handler.removeCallbacksAndMessages(null)
                val wm = app.getSystemService(Context.WINDOW_SERVICE)
                    as android.view.WindowManager
                view?.let { runCatching { wm.removeView(it) } }
                val d = app.resources.displayMetrics.density
                // Bubble lingkaran pakai gambar mail (icon app), kode di
                // bawahnya, klik di mana saja = salin kode.
                val img = android.widget.ImageView(app).apply {
                    if (circle != null) setImageBitmap(circle)
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        (72 * d).toInt(), (72 * d).toInt())
                }
                val tv = android.widget.TextView(app).apply {
                    text = "OTP $code\nketuk buat salin"
                    textSize = 16f
                    setTextColor(0xFF171423.toInt())
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    gravity = android.view.Gravity.CENTER
                    setPadding((16 * d).toInt(), (8 * d).toInt(),
                        (16 * d).toInt(), (10 * d).toInt())
                }
                val box = android.widget.LinearLayout(app).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER_HORIZONTAL
                    setPadding((10 * d).toInt(), (10 * d).toInt(),
                        (10 * d).toInt(), (4 * d).toInt())
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 32 * d
                        setColor(0xFFB7A6FF.toInt())
                    }
                    elevation = 12 * d
                    addView(img); addView(tv)
                    setOnClickListener {
                        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                        cm.setPrimaryClip(
                            android.content.ClipData.newPlainText("OTP", code))
                        android.widget.Toast.makeText(app, "Kode $code tersalin",
                            android.widget.Toast.LENGTH_SHORT).show()
                        hide(app)
                    }
                    setOnLongClickListener { hide(app); true }
                }
                val type = if (Build.VERSION.SDK_INT >= 26)
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION")
                    android.view.WindowManager.LayoutParams.TYPE_PHONE
                val lp = android.view.WindowManager.LayoutParams(
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        @Suppress("DEPRECATION")
                        android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                    android.graphics.PixelFormat.TRANSLUCENT).apply {
                    gravity = android.view.Gravity.TOP or android.view.Gravity.END
                    x = (16 * d).toInt(); y = (110 * d).toInt()
                }
                wm.addView(box, lp)
                view = box
                handler.postDelayed({ hide(app) }, 30_000)
            }.onFailure { e ->
                // Jangan gagal senyap: catat + toast biar ketahuan akarnya
                MailWatchService.lastError =
                    "Bubble gagal: " + (e.message?.take(120) ?: e.javaClass.simpleName)
                android.widget.Toast.makeText(app,
                    "Bubble gagal: ${e.message?.take(80)}",
                    android.widget.Toast.LENGTH_LONG).show()
            }
            }
        }.apply { isDaemon = true }.start()
    }

    fun hide(ctx: Context) {
        val app = ctx.applicationContext
        handler.post {
            handler.removeCallbacksAndMessages(null)
            view?.let {
                runCatching {
                    (app.getSystemService(Context.WINDOW_SERVICE)
                        as android.view.WindowManager).removeViewImmediate(it)
                }
            }
            view = null
            MailWatchService.bubbleHold = false
            // Realtime mati: service cuma menahan bubble, matikan lagi.
            if (!Store.setting(app, "notif", true) ||
                !Store.setting(app, "realtime", true))
                runCatching {
                    app.stopService(Intent(app, MailWatchService::class.java))
                }
        }
    }
}
