package com.emai.id

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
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
 * Notifikasi email masuk: foreground service IMAP IDLE per akun
 * (INBOX saja), timer dari alarm wakeup gabungan + keepalive
 * adaptif per jaringan (pola studi Plico, kode sendiri). IDLE
 * lama abort karena timer in-process membeku saat Doze dan socket
 * diam di-abort TECNO/NAT. Polling 20 detik koneksi singkat tetap
 * cadangan selama IDLE gagal/backoff. WorkManager 15 menit
 * cadangan terakhir bila service dimatikan sistem.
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
 * Keepalive IDLE adaptif per akun+jaringan (pola studi Plico):
 * Gmail mulai 9 menit (Gmail memutus IDLE ±10 menit), server lain
 * 15 menit. Sukses 3x berturut -> +2 menit (maks 28, RFC re-IDLE
 * <=29 menit). Gagal -> -2 menit (min 5) + terkunci 24 jam tidak
 * boleh naik; server menutup IDLE umur >=5 menit -> interval
 * dibatasi umur-1 menit. Kegagalan jaringan lain tidak menghukum
 * interval jaringan ini (kunci per jaringan).
 */
object KeepaliveStore {
    data class State(val intervalMin: Int, val streak: Int, val lockUntil: Long)

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("emai_keepalive", Context.MODE_PRIVATE)

    private fun key(acc: Account, netKey: String) = "${acc.id}|$netKey"

    fun load(ctx: Context, acc: Account, netKey: String): State {
        val gmail = acc.imapHost.contains("gmail", true) ||
            acc.imapHost.contains("google", true)
        val p = prefs(ctx)
        val k = key(acc, netKey)
        return State(
            intervalMin = p.getInt("$k|i", if (gmail) 9 else 15).coerceIn(5, 28),
            streak = p.getInt("$k|s", 0),
            lockUntil = p.getLong("$k|l", 0L),
        )
    }

    private fun save(ctx: Context, acc: Account, netKey: String, s: State) {
        val k = key(acc, netKey)
        prefs(ctx).edit()
            .putInt("$k|i", s.intervalMin).putInt("$k|s", s.streak)
            .putLong("$k|l", s.lockUntil).apply()
    }

    /** Refresh DONE->OK->IDLE sukses. */
    fun onSuccess(ctx: Context, acc: Account, netKey: String): State {
        var s = load(ctx, acc, netKey)
        val streak = s.streak + 1
        s = if (streak >= 3) {
            val up = if (System.currentTimeMillis() > s.lockUntil)
                minOf(28, s.intervalMin + 2) else s.intervalMin
            s.copy(intervalMin = up, streak = 0)
        } else s.copy(streak = streak)
        save(ctx, acc, netKey, s)
        return s
    }

    /** IDLE mati/gagal di jaringan yang sama. ageMin = umur IDLE saat mati. */
    fun onFailure(ctx: Context, acc: Account, netKey: String, ageMin: Long): State {
        var s = load(ctx, acc, netKey)
        var interval = maxOf(5, s.intervalMin - 2)
        if (ageMin >= 5) interval = minOf(interval, maxOf(5, (ageMin - 1).toInt()))
        s = s.copy(
            intervalMin = interval, streak = 0,
            lockUntil = System.currentTimeMillis() + 24 * 60 * 60 * 1000L,
        )
        save(ctx, acc, netKey, s)
        return s
    }
}

/** Alarm wakeup gabungan: membangunkan HP buat keepalive/retry/oauth. */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // Wakelock singkat: timer/proses refresh harus jalan sesudah
        // alarm membangunkan CPU, lepas otomatis via timeout.
        runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "emai:wake")
                .acquire(60_000)
        }
        MailWatchService.onAlarmWake(ctx)
    }
}

/**
 * Foreground service pemantau email semua akun: satu koneksi IDLE
 * per akun (INBOX), satu alarm wakeup gabungan buat semua timer
 * (keepalive adaptif, backoff retry, refresh OAuth ±55 menit) —
 * delay()/socket timeout membeku saat Doze, alarm yang membangunkan.
 * Reconnect dari network callback. AUTH berhenti total. IDLE gagal
 * -> polling 20 detik koneksi singkat selama backoff (cadangan
 * terbukti v0.1.28). Supervisor mengecek daftar akun tiap 15 detik.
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
        /** Push terdegradasi: optimasi baterai aktif / exact alarm
         *  ditolak, keepalive bisa meleset. Ditampilkan jujur. */
        @Volatile var degraded = false
        @Volatile private var instance: MailWatchService? = null

        fun onAlarmWake(ctx: Context) {
            val svc = instance
            if (svc != null) svc.handleWake()
            else runCatching {
                ContextCompat.startForegroundService(
                    ctx, Intent(ctx, MailWatchService::class.java)
                        .putExtra("wake", true))
            }
        }
    }

    private enum class DoneReason { EXISTS, KEEPALIVE, OAUTH, NETWORK }

    private class WatcherState(val acc: Account) {
        @Volatile var client: ImapClient? = null
        @Volatile var reason: DoneReason? = null
        @Volatile var keepaliveDue = 0L   // elapsedRealtime
        @Volatile var oauthDue = 0L       // elapsedRealtime
        @Volatile var retryDue = 0L       // elapsedRealtime, backoff
        @Volatile var netKey = ""
        @Volatile var idleSince = 0L      // elapsedRealtime
        @Volatile var failures = 0
    }

    private val connectedIds = mutableSetOf<String>()
    private val authStopped = mutableSetOf<String>()
    private val states = mutableMapOf<String, WatcherState>()
    @Volatile private var running = false
    @Volatile private var signature = ""
    @Volatile private var reconnectGen = 0
    @Volatile private var networkUp = true
    private var threads = mutableListOf<Thread>()
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var debounceUntil = 0L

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
        instance = this
        updateDegraded()
        if (watch && !running) {
            running = true
            registerNetworkCallback()
            Thread { supervise() }.apply { isDaemon = true }.start()
        }
        if (intent?.getBooleanExtra("wake", false) == true) handleWake()
        return START_STICKY
    }

    private fun updateDegraded() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val exactOk = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        degraded = !batteryOk || !exactOk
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
                // Login ulang mengubah signature: AUTH stop direset.
                synchronized(authStopped) { authStopped.clear() }
                stopWatchers()
                list.forEach { acc -> startWatcher(acc, sig) }
            }
            var slept = 0
            while (running && slept < 15_000) { Thread.sleep(1000); slept += 1000 }
        }
    }

    // ---- Jaringan ----

    private fun networkKey(): String {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
        val net = cm.activeNetwork ?: return "none"
        val caps = cm.getNetworkCapabilities(net)
        val transport = when {
            caps == null -> "?"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
        val lp = cm.getLinkProperties(net)
        val hash = (lp?.interfaceName ?: "") + "|" +
            (lp?.dnsServers?.joinToString(",") ?: "") + "|" +
            (lp?.routes?.joinToString(",") { it.destination.toString() } ?: "")
        return transport + ":" + hash.hashCode()
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onNetworkBack()
            override fun onCapabilitiesChanged(
                network: Network, caps: NetworkCapabilities) {
                if (caps.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                    onNetworkBack()
            }
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (!blocked) onNetworkBack()
            }
            override fun onLost(network: Network) {
                if (cm.activeNetwork == null) {
                    networkUp = false
                    // Jaringan hilang: tutup socket, parkir sampai balik.
                    synchronized(states) {
                        states.values.forEach { it.client?.close() }
                    }
                }
            }
        }
        netCallback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }
    }

    private fun onNetworkBack() {
        val now = SystemClock.elapsedRealtime()
        if (now < debounceUntil) return
        debounceUntil = now + 2000 // debounce 2 detik
        networkUp = true
        reconnectGen++
        // Jaringan baru: reset backoff, reconnect sekarang juga.
        synchronized(states) {
            states.values.forEach { st ->
                st.failures = 0
                st.retryDue = 0
                if (st.client != null) {
                    st.reason = DoneReason.NETWORK
                    runCatching { st.client?.sendDone() }
                        .onFailure { st.client?.close() }
                }
            }
        }
    }

    // ---- Alarm gabungan ----

    private fun wakePendingIntent(): PendingIntent =
        PendingIntent.getBroadcast(
            this, 9101, Intent(this, WakeReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** Satu alarm buat due terdekat semua akun (keepalive/oauth/retry). */
    @Synchronized
    private fun scheduleCombinedAlarm() {
        if (!running) return
        val now = SystemClock.elapsedRealtime()
        val dues = synchronized(states) {
            states.values.flatMap {
                listOf(it.keepaliveDue, it.oauthDue, it.retryDue)
            }
        }.filter { it > now }
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = wakePendingIntent()
        if (dues.isEmpty()) {
            runCatching { am.cancel(pi) }
            return
        }
        val at = dues.min()
        val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        try {
            if (exact) am.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        } catch (_: SecurityException) {
            runCatching {
                am.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            }
        }
        updateDegraded()
    }

    /** Alarm bangun: DONE ke IDLE yang due-nya lewat, jadwalkan berikutnya. */
    fun handleWake() {
        val now = SystemClock.elapsedRealtime()
        synchronized(states) {
            states.values.forEach { st ->
                val client = st.client ?: return@forEach
                val oauthDue = st.oauthDue in 1..now
                val keepDue = st.keepaliveDue in 1..now
                if (oauthDue || keepDue) {
                    st.reason = if (oauthDue) DoneReason.OAUTH
                        else DoneReason.KEEPALIVE
                    runCatching { client.sendDone() }
                        .onFailure { client.close() }
                }
            }
        }
        scheduleCombinedAlarm()
    }

    // ---- Watcher per akun ----

    private fun markConnected(acc: Account, ok: Boolean) {
        synchronized(connectedIds) {
            if (ok) connectedIds.add(acc.id) else connectedIds.remove(acc.id)
            connectedAccounts = connectedIds.size
        }
        if (ok) {
            lastError = ""
            lastCheck = System.currentTimeMillis()
        }
    }

    private fun freshHandler(acc: Account):
            (List<Pair<Msg, String>>) -> Unit = { fresh ->
        MailNotif.notifyNew(this, acc,
            fresh.map { it.first },
            fresh.associate { it.first.uid to it.second })
    }

    private fun checkFresh(acc: Account, client: ImapClient) {
        // Wakelock singkat saat memproses data/alarm, lepas di finally.
        val wl = runCatching {
            (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "emai:check")
                .apply { acquire(60_000) }
        }.getOrNull()
        try {
            client.checkFreshInbox(
                MailNotif.lastUid(this, acc),
                onBaseline = { uid -> MailNotif.saveLastUid(this, acc, uid) },
                onFresh = freshHandler(acc),
            )
        } finally {
            runCatching { if (wl?.isHeld == true) wl.release() }
        }
    }

    private fun startWatcher(acc: Account, sig: String) {
        val st = WatcherState(acc)
        synchronized(states) { states[acc.id] = st }
        val t = Thread {
            while (running && signature == sig) {
                if (synchronized(authStopped) { acc.id in authStopped }) {
                    // AUTH berhenti total sampai login ulang
                    // (signature berubah -> watcher dibangun ulang).
                    sleepChunked(5000, sig)
                    continue
                }
                if (!networkUp) {
                    sleepChunked(2000, sig)
                    continue
                }
                try {
                    idleSession(acc, st, sig)
                    // Keluar normal = reconnect segera (oauth/jaringan).
                } catch (e: AuthException) {
                    synchronized(authStopped) { authStopped.add(acc.id) }
                    markConnected(acc, false)
                    lastError = "Login ditolak ${acc.email}: " +
                        (e.message?.take(100) ?: "login ulang")
                    notifyLoginAgain(acc)
                } catch (e: Exception) {
                    if (!running || signature != sig) break
                    lastError = e.message?.take(140) ?: e.javaClass.simpleName
                    markConnected(acc, false)
                    // Keepalive dihukum hanya bila jaringan sama
                    // dengan saat IDLE mulai (bukan Wi-Fi hilang).
                    if (st.idleSince > 0 && networkUp &&
                        st.netKey == networkKey()) {
                        val ageMin = (SystemClock.elapsedRealtime() -
                            st.idleSince) / 60_000
                        KeepaliveStore.onFailure(this, acc, st.netKey, ageMin)
                    }
                    st.idleSince = 0
                    backoffWithPolling(acc, st, sig, e)
                } finally {
                    st.client?.close()
                    st.client = null
                    st.keepaliveDue = 0
                    st.oauthDue = 0
                    scheduleCombinedAlarm()
                }
            }
        }
        t.isDaemon = true
        synchronized(threads) { threads.add(t) }
        t.start()
    }

    private fun notifyLoginAgain(acc: Account) {
        val nm = NotificationManagerCompat.from(this)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, "emai_mail")
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("EmAi: login ulang ${acc.email}")
            .setContentText("Sesi ditolak server, realtime berhenti")
            .setContentIntent(open).setAutoCancel(true).build()
        try { nm.notify(acc.id.hashCode() + 77, n) }
        catch (_: SecurityException) { }
    }

    /**
     * Satu sesi IDLE: connect, cek fresh, IDLE, DONE saat EXISTS /
     * keepalive due / oauth due / jaringan baru, cek fresh, re-IDLE.
     * Return normal hanya buat reconnect oauth/jaringan; sisanya
     * exception ke backoff+polling.
     */
    private fun idleSession(acc: Account, st: WatcherState, sig: String) {
        val client = ImapClient(acc)
        st.client = client
        st.netKey = networkKey()
        val genAtStart = reconnectGen
        client.openInbox()
        checkFresh(acc, client)
        markConnected(acc, true)
        st.failures = 0 // cek sukses = sehat, backoff reset
        // Refresh OAuth proaktif ±55 menit / <5 menit sebelum expiry.
        st.oauthDue = if (acc.refreshToken.isNotBlank()) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val expiry = GoogleOAuth.tokenExpiry(acc)
            val byExpiry = if (expiry > 0)
                nowElapsed + maxOf(60_000L,
                    expiry - System.currentTimeMillis() - 5 * 60_000L)
            else Long.MAX_VALUE
            minOf(nowElapsed + 55 * 60_000L, byExpiry)
        } else 0L

        while (running && signature == sig) {
            val intervalMin = KeepaliveStore.load(this, acc, st.netKey)
                .intervalMin
            st.reason = null
            client.startIdle()
            st.idleSince = SystemClock.elapsedRealtime()
            st.keepaliveDue = st.idleSince + intervalMin * 60_000L
            scheduleCombinedAlarm()

            var doneLine: String? = null
            while (running && signature == sig) {
                val line = client.readIdleLine(5000)
                val now = SystemClock.elapsedRealtime()
                if (line != null && client.isIdleDoneLine(line)) {
                    doneLine = line
                    break
                }
                if (line != null && line.contains(" EXISTS")) {
                    // Email baru: keluar IDLE, cek, masuk lagi.
                    if (st.reason == null) st.reason = DoneReason.EXISTS
                    runCatching { client.sendDone() }
                        .onFailure { throw it }
                }
                if (client.doneSentAt > 0 &&
                    System.currentTimeMillis() - client.doneSentAt > 20_000)
                    throw Exception("IDLE DONE tidak dibalas server")
                if (reconnectGen != genAtStart || !networkUp) {
                    if (st.reason == null) st.reason = DoneReason.NETWORK
                    runCatching { client.sendDone() }
                    if (client.doneSentAt == 0L) return
                }
                // Alarm terdegradasi/meleset: fallback due lewat +60 dtk.
                if (st.oauthDue in 1..(now - 60_000) && st.reason == null) {
                    st.reason = DoneReason.OAUTH
                    runCatching { client.sendDone() }
                } else if (now > st.keepaliveDue + 60_000 &&
                    st.reason == null) {
                    st.reason = DoneReason.KEEPALIVE
                    runCatching { client.sendDone() }
                }
            }
            if (!running || signature != sig) return
            val line = doneLine ?: return
            if (!client.idleDoneOk(line))
                throw Exception(line.take(140))
            client.clearIdle()
            st.keepaliveDue = 0
            when (st.reason) {
                DoneReason.OAUTH -> {
                    // Refresh token segar lalu reconnect; invalid_grant
                    // jadi AuthException, berhenti total.
                    try {
                        GoogleOAuth.refreshNow(acc)
                    } catch (e: Exception) {
                        if (isAuthError(e))
                            throw AuthException(e.message ?: "invalid_grant")
                        throw e
                    }
                    return
                }
                DoneReason.NETWORK -> return
                DoneReason.KEEPALIVE -> {
                    KeepaliveStore.onSuccess(this, acc, st.netKey)
                    checkFresh(acc, client)
                    markConnected(acc, true)
                }
                else -> { // EXISTS / null
                    checkFresh(acc, client)
                    markConnected(acc, true)
                }
            }
            st.idleSince = 0
        }
    }

    /**
     * Backoff reconnect: 0, 5, 20 dtk in-process, lalu alarm 2, 5,
     * 15, 30, 60 menit ±20% jitter. Throttled mulai 2 menit, TLS
     * mulai 15 menit. Selama backoff, polling 20 dtk koneksi
     * singkat tetap jalan (cadangan OTP terbukti).
     */
    private fun backoffWithPolling(
        acc: Account, st: WatcherState, sig: String, cause: Exception) {
        val stepsSec = longArrayOf(0, 5, 20, 120, 300, 900, 1800, 3600)
        var idx = minOf(st.failures, stepsSec.lastIndex)
        val msg = cause.message ?: ""
        when {
            cause is javax.net.ssl.SSLException ->
                idx = maxOf(idx, 5) // TLS mulai 15 menit
            Regex("(?i)throttl|too many|rate").containsMatchIn(msg) ->
                idx = maxOf(idx, 3) // throttled mulai 2 menit
        }
        st.failures = idx + 1
        var waitSec = stepsSec[idx]
        if (waitSec >= 120) {
            val jitter = (waitSec * 0.2).toLong()
            waitSec += (-jitter..jitter).random()
        }
        val retryAt = SystemClock.elapsedRealtime() + waitSec * 1000
        st.retryDue = retryAt
        scheduleCombinedAlarm()
        val genAtStart = reconnectGen
        while (running && signature == sig &&
            SystemClock.elapsedRealtime() < retryAt) {
            if (reconnectGen != genAtStart && networkUp) break
            if (!networkUp) {
                sleepChunked(2000, sig)
                continue
            }
            var ok = false
            val client = ImapClient(acc)
            try {
                client.pollInbox(
                    MailNotif.lastUid(this, acc),
                    onBaseline = { uid ->
                        MailNotif.saveLastUid(this, acc, uid)
                    },
                    onFresh = freshHandler(acc),
                )
                ok = true
                markConnected(acc, true)
                st.failures = 0 // poll sukses = sehat
            } catch (e: AuthException) {
                synchronized(authStopped) { authStopped.add(acc.id) }
                markConnected(acc, false)
                lastError = "Login ditolak ${acc.email}: " +
                    (e.message?.take(100) ?: "login ulang")
                notifyLoginAgain(acc)
                st.retryDue = 0
                scheduleCombinedAlarm()
                return
            } catch (e: Exception) {
                lastError = e.message?.take(140) ?: e.javaClass.simpleName
                markConnected(acc, false)
            } finally {
                client.close()
            }
            val remain = retryAt - SystemClock.elapsedRealtime()
            if (remain <= 0) break
            sleepChunked(minOf(if (ok) 20_000L else 5_000L, remain), sig)
        }
        st.retryDue = 0
        scheduleCombinedAlarm()
    }

    private fun sleepChunked(ms: Long, sig: String) {
        var slept = 0L
        while (running && signature == sig && slept < ms) {
            val step = minOf(500L, ms - slept)
            Thread.sleep(step)
            slept += step
        }
    }

    private fun stopWatchers() {
        synchronized(states) {
            states.values.forEach { it.client?.close() }
            states.clear()
        }
        synchronized(threads) { threads.clear() }
    }

    override fun onDestroy() {
        running = false
        serviceRunning = false
        if (instance === this) instance = null
        netCallback?.let {
            runCatching {
                (getSystemService(Context.CONNECTIVITY_SERVICE)
                    as ConnectivityManager).unregisterNetworkCallback(it)
            }
        }
        netCallback = null
        runCatching {
            (getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                .cancel(wakePendingIntent())
        }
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
