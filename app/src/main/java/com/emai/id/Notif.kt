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
 * diam di-abort TECNO/NAT. Polling 25 detik koneksi singkat jalan
 * independen selalu (jalur utama andal, pola studi FairEmail);
 * IDLE hanya mempercepat. WorkManager 15 menit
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

    // Kunci per akun: IDLE + polling independen + worker tidak boleh
    // membaca lastUid yang sama lalu menotifikasi email yang sama dua kali.
    private val checkLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    fun checkLock(acc: Account): Any =
        checkLocks.getOrPut(acc.id) { Any() }

    fun saveLastUid(ctx: Context, acc: Account, uid: Long) {
        if (uid > lastUid(ctx, acc))
            ctx.getSharedPreferences("emai_notif", Context.MODE_PRIVATE)
                .edit().putLong("last_uid_${acc.id}", uid).apply()
    }

    // Dedupe lintas jalur (IDLE + Gmail API + IMAP poll + worker):
    // email yang sama bisa ketemu dua jalur hampir bersamaan,
    // bunyikan sekali saja per 3 menit per email+subjek+pengirim+kode.
    private val recentNotified = mutableMapOf<String, Long>()

    fun notifyNew(ctx: Context, acc: Account, msgsIn: List<Msg>,
                  bodies: Map<Long, String> = emptyMap()) {
        val nowMs = System.currentTimeMillis()
        val msgs = synchronized(recentNotified) {
            recentNotified.entries.removeAll { nowMs - it.value > 3 * 60_000L }
            msgsIn.filter { m ->
                val key = acc.email.lowercase() + "|" + m.subject + "|" +
                    m.from + "|" + (extractOtp(m.subject, bodies[m.uid] ?: "") ?: "")
                if (key in recentNotified) false
                else { recentNotified[key] = nowMs; true }
            }
        }
        if (msgs.isEmpty()) return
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
        /** Status per akun buat Pengaturan: satu baris per akun
         *  (tersambung/putus, jam cek/poll, lastUid, error). */
        val statusByAccount =
            java.util.concurrent.ConcurrentHashMap<String, String>()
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

    private enum class DoneReason { EXISTS, KEEPALIVE, OAUTH, NETWORK, NOOP }

    private class WatcherState(val acc: Account) {
        @Volatile var client: ImapClient? = null
        @Volatile var reason: DoneReason? = null
        @Volatile var keepaliveDue = 0L   // elapsedRealtime
        @Volatile var noopDue = 0L        // elapsedRealtime, restart IDLE 4 mnt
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
    @Volatile private var currentNetwork: Network? = null
    @Volatile private var currentValidated = false
    @Volatile private var currentBlocked = false
    @Volatile private var nextPollDue = 0L  // elapsedRealtime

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
            Thread { pollLoop() }.apply { isDaemon = true }.start()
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
        // Dedupe email dobel (ferrdoid pernah dobel): satu mailbox
        // cukup satu watcher/poller, utamakan yang punya refresh token.
        Store.loadAccounts(this).filter { it.notif }
            .groupBy { it.email.trim().lowercase() }
            .values.map { group ->
                group.firstOrNull { it.refreshToken.isNotBlank() } ?: group.first()
            }

    private fun sigOf(list: List<Account>): String = list.joinToString("|") {
        "${it.id}:${it.email}:${it.refreshToken.hashCode()}:${it.pass.hashCode()}"
    }

    // Batasan Bos: jangan semua akun realtime aktif bersamaan biar
    // OTP ngga tenggelam. Maks 4 akun bersamaan: akun aktif selalu
    // penuh (IDLE + poll 20 dtk), 3 slot lain bergiliran antar akun
    // sisanya (IDLE rotasi 5 menit, polling rotasi tiap siklus).
    // Akun non-aktif hanya membunyikan OTP, email biasa diam.
    private val maxRealtime = 4
    @Volatile private var lastAccountSig = ""
    @Volatile private var idleOffset = 0
    @Volatile private var idleRotateAt = 0L
    @Volatile private var pollOffset = 0

    private fun activeEmail(): String {
        val id = Store.activeId(this)
        return Store.loadAccounts(this).firstOrNull { it.id == id }
            ?.email?.trim()?.lowercase() ?: ""
    }

    private fun isActive(acc: Account): Boolean =
        acc.email.trim().lowercase() == activeEmail()

    /** Akun aktif di depan, sisanya urutan daftar. */
    private fun prioritized(list: List<Account>): List<Account> {
        val active = activeEmail()
        return list.sortedByDescending {
            it.email.trim().lowercase() == active
        }
    }

    /** Pilihan realtime bersamaan: aktif + (max-1) giliran. */
    private fun realtimeSelection(
        list: List<Account>, offset: Int): List<Account> {
        val ordered = prioritized(list)
        if (ordered.size <= maxRealtime) return ordered
        val head = ordered.take(1)
        val rest = ordered.drop(1)
        val slots = maxRealtime - 1
        val start = ((offset % rest.size) + rest.size) % rest.size
        val picked = (0 until slots).map { rest[(start + it) % rest.size] }
        return head + picked
    }

    private fun supervise() {
        while (running) {
            val list = accounts()
            val accSig = sigOf(list)
            val now = SystemClock.elapsedRealtime()
            if (idleRotateAt == 0L) idleRotateAt = now + 5 * 60_000L
            if (now >= idleRotateAt) {
                idleOffset += maxRealtime - 1
                idleRotateAt = now + 5 * 60_000L
            }
            val idleList = realtimeSelection(list, idleOffset)
            val sig = accSig + "#idle:" +
                idleList.joinToString(",") { it.id }
            if (sig != signature) {
                signature = sig
                if (accSig != lastAccountSig) {
                    lastAccountSig = accSig
                    // Login ulang mengubah akun: AUTH stop direset.
                    synchronized(authStopped) { authStopped.clear() }
                }
                stopWatchers()
                idleList.forEach { acc -> startWatcher(acc, sig) }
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
        // Catat jaringan awal: callback pertama onAvailable buat
        // jaringan yang sama bukan alasan reconnect.
        currentNetwork = cm.activeNetwork
        currentValidated = currentNetwork?.let { net ->
            cm.getNetworkCapabilities(net)?.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } ?: false
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Reconnect hanya bila jaringan benar-benar berganti.
                if (network != currentNetwork) {
                    currentNetwork = network
                    currentValidated = false
                    currentBlocked = false
                    onNetworkBack()
                }
            }
            override fun onCapabilitiesChanged(
                network: Network, caps: NetworkCapabilities) {
                if (network != currentNetwork) return
                val validated = caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                // Abaikan churn capability; hanya transisi
                // VALIDATED false->true yang berarti jaringan balik.
                if (validated && !currentValidated) onNetworkBack()
                currentValidated = validated
            }
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (network != currentNetwork) return
                if (!blocked && currentBlocked) onNetworkBack()
                currentBlocked = blocked
            }
            override fun onLost(network: Network) {
                if (network == currentNetwork) {
                    currentNetwork = null
                    currentValidated = false
                    if (cm.activeNetwork == null) {
                        networkUp = false
                        // Jaringan hilang: tutup socket, parkir sampai balik.
                        synchronized(states) {
                            states.values.forEach { it.client?.close() }
                        }
                    }
                }
            }
        }
        netCallback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }
    }

    private fun onNetworkBack() {
        val now = SystemClock.elapsedRealtime()
        val wasDown = !networkUp
        // Debounce 10 detik; jaringan yang tadi hilang total
        // boleh langsung reconnect tanpa menunggu debounce.
        if (!wasDown && now < debounceUntil) return
        debounceUntil = now + 10_000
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
                listOf(it.keepaliveDue, it.noopDue, it.oauthDue, it.retryDue)
            } + listOf(nextPollDue)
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
                val noopDue = st.noopDue in 1..now
                if (oauthDue || keepDue || noopDue) {
                    st.reason = when {
                        oauthDue -> DoneReason.OAUTH
                        keepDue -> DoneReason.KEEPALIVE
                        else -> DoneReason.NOOP
                    }
                    runCatching { client.sendDone() }
                        .onFailure { client.close() }
                }
            }
        }
        scheduleCombinedAlarm()
    }

    // ---- Watcher per akun ----

    private fun hhmmss(ts: Long): String =
        if (ts == 0L) "-" else java.text.SimpleDateFormat(
            "HH:mm:ss", java.util.Locale.US).format(java.util.Date(ts))

    /** Status satu akun, disimpan persisten biar sekali screenshot
     *  Pengaturan ketahuan akun mana yang putus dan kenapa.
     *  Bagian-bagiannya disimpan terpisah biar update IDLE/poll/API
     *  tidak saling menimpa jam poll API/HTTP/ID terakhir. */
    private class StatusParts {
        var state = "-"; var cek = "-"; var poll = "-"
        var api = "-"; var http = "-"; var lastId = "-"; var error = ""
    }
    private val statusParts =
        java.util.concurrent.ConcurrentHashMap<String, StatusParts>()

    @Synchronized
    private fun renderStatus(acc: Account) {
        val p = statusParts.getOrPut(acc.id) { StatusParts() }
        val line = "${acc.email} • ${p.state} • cek ${p.cek}" +
            " • poll ${p.poll} • api ${p.api} HTTP${p.http} id ${p.lastId}" +
            " • uid ${MailNotif.lastUid(this, acc)}" +
            if (p.error.isBlank()) "" else " • ${p.error.take(80)}"
        statusByAccount[acc.id] = line
        getSharedPreferences("emai_status", Context.MODE_PRIVATE)
            .edit().putString(acc.id, line).apply()
    }

    private fun updateStatus(acc: Account, state: String,
                             error: String = "", poll: Boolean = false) {
        val now = System.currentTimeMillis()
        val p = statusParts.getOrPut(acc.id) { StatusParts() }
        synchronized(p) {
            p.state = state; p.cek = hhmmss(now); p.error = error
            if (poll) p.poll = hhmmss(now)
        }
        renderStatus(acc)
    }

    private fun updateApiStatus(acc: Account, http: Int,
                                lastId: String, error: String = "") {
        val p = statusParts.getOrPut(acc.id) { StatusParts() }
        synchronized(p) {
            p.api = hhmmss(System.currentTimeMillis())
            p.http = http.toString()
            if (lastId.isNotBlank()) p.lastId = lastId.take(16)
            p.state = if (error.isBlank()) "tersambung" else "api gagal"
            p.error = error
        }
        renderStatus(acc)
    }

    private fun markConnected(acc: Account, ok: Boolean) {
        synchronized(connectedIds) {
            if (ok) connectedIds.add(acc.id) else connectedIds.remove(acc.id)
            connectedAccounts = connectedIds.size
        }
        if (ok) {
            lastError = ""
            lastCheck = System.currentTimeMillis()
            updateStatus(acc, "tersambung")
        }
    }

    private fun freshHandler(acc: Account):
            (List<Pair<Msg, String>>) -> Unit = { fresh ->
        // Akun non-aktif: hanya OTP yang bunyi, email biasa diam
        // biar OTP ngga tenggelam banjir notifikasi 14 akun.
        val shown = if (isActive(acc)) fresh else fresh.filter {
            extractOtp(it.first.subject, it.second) != null
        }
        if (shown.isNotEmpty()) MailNotif.notifyNew(this, acc,
            shown.map { it.first },
            shown.associate { it.first.uid to it.second })
    }

    private fun checkFresh(acc: Account, client: ImapClient) {
        // Wakelock singkat saat memproses data/alarm, lepas di finally.
        val wl = runCatching {
            (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "emai:check")
                .apply { acquire(60_000) }
        }.getOrNull()
        try {
            // Kunci per akun + lastUid dibaca di dalam kunci:
            // polling independen tidak menotifikasi dobel.
            synchronized(MailNotif.checkLock(acc)) {
                client.checkFreshInbox(
                    MailNotif.lastUid(this, acc),
                    onBaseline = { uid -> MailNotif.saveLastUid(this, acc, uid) },
                    onFresh = freshHandler(acc),
                )
            }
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
                    updateStatus(acc, "login ditolak", lastError)
                    notifyLoginAgain(acc)
                } catch (e: Exception) {
                    if (!running || signature != sig) break
                    lastError = e.message?.take(140) ?: e.javaClass.simpleName
                    markConnected(acc, false)
                    updateStatus(acc, "putus", lastError)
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
                    st.noopDue = 0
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
            // NOOP restart IDLE tiap 4 menit (angka FairEmail):
            // IDLE tidak pernah diam lama sampai half-open tak ketahuan.
            st.noopDue = st.idleSince + 4 * 60_000L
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
                } else if (now >= st.noopDue && st.noopDue > 0 &&
                    st.reason == null) {
                    st.reason = DoneReason.NOOP
                    runCatching { client.sendDone() }
                        .onFailure { throw it }
                }
            }
            if (!running || signature != sig) return
            val line = doneLine ?: return
            if (!client.idleDoneOk(line))
                throw Exception(line.take(140))
            client.clearIdle()
            st.keepaliveDue = 0
            st.noopDue = 0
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
                DoneReason.NOOP -> {
                    // Restart IDLE berkala; checkFresh mengirim NOOP
                    // + cek email baru, lalu loop re-IDLE.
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
                synchronized(MailNotif.checkLock(acc)) {
                    client.pollInbox(
                        MailNotif.lastUid(this, acc),
                        onBaseline = { uid ->
                            MailNotif.saveLastUid(this, acc, uid)
                        },
                        onFresh = freshHandler(acc),
                    )
                }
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

    /**
     * Polling independen selalu jalan selama realtime on, siklus
     * 20 detik, akun paralel terbatas (pool 4) — dulu berurutan
     * ±14 akun jadi satu putaran menit-an, bukan 25 detik.
     * Akun Gmail/OAuth: Gmail API messages.list jalur utama
     * (HTTPS pendek, dedupe seen-set per message ID; pola studi
     * wilfreud/gmail-api-integration, kode sendiri). Akun
     * non-Gmail/password: IMAP polling koneksi singkat.
     * IDLE tetap akselerator; dedupe lintas jalur di notifyNew.
     */
    private fun isGmailOAuth(acc: Account): Boolean =
        acc.refreshToken.isNotBlank() &&
            (acc.imapHost.contains("gmail", true) ||
                acc.imapHost.contains("google", true) ||
                acc.email.endsWith("@gmail.com", true) ||
                acc.email.endsWith("@googlemail.com", true))

    // Poll yang lagi jalan per akun: siklus berikut tidak menumpuk
    // tugas akun yang sama di antrean pool.
    private val pollInFlight =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun pollLoop() {
        // Cek awal cepat: dulu nunggu 10 detik, bubble terasa baru
        // muncul pas app dibuka.
        var slept = 0
        while (running && slept < 2_000) { Thread.sleep(500); slept += 500 }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        while (running) {
            val cycleStart = SystemClock.elapsedRealtime()
            // Alarm watchdog 45 detik saja (bangunkan CPU dari Doze,
            // thread loop di bawah yang jalan tiap 5 detik); exact
            // alarm tiap 5 detik boros dan bisa ditolak sistem.
            nextPollDue = cycleStart + 45_000
            scheduleCombinedAlarm()
            if (networkUp) {
                val all = accounts().filter {
                    !synchronized(authStopped) { it.id in authStopped }
                }
                // Batasan bersamaan tetap maks 4 (aktif + 3 giliran),
                // tapi siklus 5 detik: 14 akun semua kepolling dalam
                // ±20 detik. Dulu siklus 20 detik x rotasi 4 akun =
                // akun non-aktif nunggu ±80 detik, OTP telat muncul
                // (bukti HP Bos v0.1.31: kirim 17:08:50, bubble
                // baru 17:10:11 pas app dibuka).
                val list = realtimeSelection(all, pollOffset)
                pollOffset += maxRealtime - 1
                all.filter { it !in list }.forEach {
                    updateStatus(it, "standby giliran")
                }
                list.forEach { acc ->
                    if (!pollInFlight.add(acc.id)) return@forEach
                    pool.execute {
                        try {
                            if (isGmailOAuth(acc)) gmailApiPoll(acc)
                            else imapPollOnce(acc)
                        } catch (_: Exception) {
                            // Sudah dicatat per akun di dalam poll.
                        } finally {
                            pollInFlight.remove(acc.id)
                        }
                    }
                }
                // Tidak nunggu latch: satu akun lambat tidak boleh
                // menahan rotasi akun lain.
            }
            var s = SystemClock.elapsedRealtime() - cycleStart
            while (running && s < 5_000) {
                Thread.sleep(minOf(500L, 5_000 - s))
                s = SystemClock.elapsedRealtime() - cycleStart
            }
        }
        pool.shutdownNow()
    }

    private fun imapPollOnce(acc: Account) {
        val client = ImapClient(acc)
        try {
            synchronized(MailNotif.checkLock(acc)) {
                client.pollInbox(
                    MailNotif.lastUid(this, acc),
                    onBaseline = { uid ->
                        MailNotif.saveLastUid(this, acc, uid)
                    },
                    onFresh = freshHandler(acc),
                )
            }
            markConnected(acc, true)
            updateStatus(acc, "tersambung", poll = true)
        } catch (e: AuthException) {
            onAuthStopped(acc, e)
        } catch (e: Exception) {
            val msg = e.message?.take(140) ?: e.javaClass.simpleName
            if (connectedAccounts == 0) lastError = msg
            updateStatus(acc, "poll gagal", msg, poll = true)
        } finally {
            client.close()
        }
    }

    private fun onAuthStopped(acc: Account, e: Exception) {
        synchronized(authStopped) { authStopped.add(acc.id) }
        markConnected(acc, false)
        lastError = "Login ditolak ${acc.email}: " +
            (e.message?.take(100) ?: "login ulang")
        updateStatus(acc, "login ditolak", lastError, poll = true)
        notifyLoginAgain(acc)
    }

    // ---- Gmail API polling (jalur utama akun OAuth) ----

    private val gmailLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun gmailGet(acc: Account, path: String):
            Pair<Int, org.json.JSONObject?> {
        fun once(token: String): Pair<Int, org.json.JSONObject?> {
            val conn = java.net.URL(
                "https://gmail.googleapis.com/gmail/v1/users/me/$path")
                .openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Authorization", "Bearer $token")
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream
                else conn.errorStream
            val text = stream?.bufferedReader()?.readText() ?: ""
            conn.disconnect()
            return code to runCatching {
                org.json.JSONObject(text)
            }.getOrNull()
        }
        var token = try {
            GoogleOAuth.accessToken(acc)
        } catch (e: Exception) {
            if (isAuthError(e)) throw AuthException(e.message ?: "invalid_grant")
            throw e
        }
        var res = once(token)
        if (res.first == 401) {
            // Token basi: buang cache, refresh, ulang sekali.
            GoogleOAuth.invalidate(acc)
            token = try {
                GoogleOAuth.accessToken(acc)
            } catch (e: Exception) {
                if (isAuthError(e))
                    throw AuthException(e.message ?: "invalid_grant")
                throw e
            }
            res = once(token)
        }
        return res
    }

    private fun gmailApiPoll(acc: Account) {
        val lock = gmailLocks.getOrPut(acc.email.lowercase()) { Any() }
        synchronized(lock) {
            var http = 0
            var lastId = ""
            try {
                // AKAR OTP ngga ketemu: email OTP masuk folder Spam,
                // bukan Inbox (bukti screenshot Bos). Pantau dua-duanya:
                // Inbox 5 terbaru + Spam 5 terbaru khusus konteks OTP
                // (includeSpamTrash wajib, labelIds SPAM saja tidak cukup).
                fun listIds(path: String): List<String> {
                    val (code, json) = gmailGet(acc, path)
                    http = code
                    if (code !in 200..299 || json == null)
                        throw Exception("Gmail API HTTP $code " +
                            (json?.optJSONObject("error")
                                ?.optString("message")?.take(80) ?: ""))
                    val arr = json.optJSONArray("messages")
                    return List(arr?.length() ?: 0) {
                        arr!!.getJSONObject(it).optString("id")
                    }.filter { it.isNotBlank() }
                }
                val qInbox = java.net.URLEncoder.encode(
                    "in:inbox newer_than:2d", "UTF-8")
                val inboxIds = listIds(
                    "messages?labelIds=INBOX&maxResults=5&q=$qInbox")
                val qSpam = java.net.URLEncoder.encode(
                    "in:spam newer_than:2d " +
                        "(otp OR kode OR verifikasi OR verification OR code)",
                    "UTF-8")
                val spamIds = listIds(
                    "messages?includeSpamTrash=true&maxResults=5&q=$qSpam")
                val ids = (inboxIds + spamIds).distinct()
                lastId = ids.firstOrNull() ?: ""

                val prefs = getSharedPreferences(
                    "emai_gmail_seen", Context.MODE_PRIVATE)
                val key = acc.email.trim().lowercase()
                val seen = mutableListOf<String>()
                runCatching {
                    val saved = org.json.JSONArray(
                        prefs.getString(key, "[]") ?: "[]")
                    for (i in 0 until saved.length())
                        seen.add(saved.optString(i))
                }
                fun saveSeen() {
                    // Simpan ±200 ID terakhir saja.
                    while (seen.size > 200) seen.removeAt(0)
                    prefs.edit().putString(key,
                        org.json.JSONArray(seen).toString()).apply()
                }
                val baseline = !prefs.getBoolean("base|$key", false)
                val now = System.currentTimeMillis()
                // Terlama dulu biar urutan notifikasi masuk akal.
                for (id in ids.asReversed()) {
                    if (id in seen) continue
                    val (gCode, gJson) = gmailGet(acc,
                        "messages/$id?format=full")
                    http = gCode
                    if (gCode !in 200..299 || gJson == null)
                        throw Exception("Gmail API get HTTP $gCode")
                    val (msg, body) = parseGmailMessage(id, gJson)
                    val codeOtp = extractOtp(msg.subject, body)
                    val labelArr = gJson.optJSONArray("labelIds")
                    val inSpam = (0 until (labelArr?.length() ?: 0)).any {
                        labelArr!!.optString(it) == "SPAM"
                    }
                    val bunyikan = when {
                        // Spam hanya OTP yang bunyi, sisanya diam.
                        inSpam && codeOtp == null -> false
                        // Akun non-aktif: hanya OTP bunyi.
                        !isActive(acc) && codeOtp == null -> false
                        // Baseline anti-banjir: diam, kecuali OTP
                        // <10 menit (OTP tes sebelum instal tetap bunyi).
                        baseline -> codeOtp != null &&
                            msg.ts >= now - 10 * 60_000L
                        // Anti-banjir: email lama tidak bunyi,
                        // kecuali OTP.
                        msg.ts in 1 until now - 2 * 60 * 60_000L ->
                            codeOtp != null
                        else -> true
                    }
                    if (bunyikan) {
                        MailNotif.notifyNew(this, acc, listOf(msg),
                            mapOf(msg.uid to body))
                        lastId = id
                    }
                    // Seen-set maju hanya sesudah notifikasi sukses
                    // (atau keputusan anti-banjir): gagal di tengah
                    // dicoba lagi siklus berikut, tidak ditelan.
                    seen.add(id)
                    saveSeen()
                }
                if (baseline)
                    prefs.edit().putBoolean("base|$key", true).apply()
                markConnected(acc, true)
                updateApiStatus(acc, http, lastId)
            } catch (e: AuthException) {
                updateApiStatus(acc, http, lastId,
                    e.message?.take(80) ?: "login ditolak")
                onAuthStopped(acc, e)
            } catch (e: Exception) {
                val msg = e.message?.take(140) ?: e.javaClass.simpleName
                if (connectedAccounts == 0) lastError = msg
                updateApiStatus(acc, http, lastId, msg)
            }
        }
    }

    /** Parse messages.get format=full jadi Msg + body text/plain. */
    private fun parseGmailMessage(id: String, json: org.json.JSONObject):
            Pair<Msg, String> {
        val payload = json.optJSONObject("payload")
        var from = ""; var subject = ""; var date = ""
        val headers = payload?.optJSONArray("headers")
        for (i in 0 until (headers?.length() ?: 0)) {
            val h = headers!!.getJSONObject(i)
            when (h.optString("name").lowercase()) {
                "from" -> from = h.optString("value")
                "subject" -> subject = h.optString("value")
                "date" -> date = h.optString("value")
            }
        }
        fun bodyOf(part: org.json.JSONObject?, mime: String): String {
            if (part == null) return ""
            if (part.optString("mimeType") == mime) {
                val data = part.optJSONObject("body")?.optString("data") ?: ""
                if (data.isNotBlank()) return runCatching {
                    String(android.util.Base64.decode(data,
                        android.util.Base64.URL_SAFE or
                            android.util.Base64.NO_WRAP),
                        Charsets.UTF_8)
                }.getOrDefault("")
            }
            val parts = part.optJSONArray("parts")
            for (i in 0 until (parts?.length() ?: 0)) {
                val found = bodyOf(parts!!.optJSONObject(i), mime)
                if (found.isNotBlank()) return found
            }
            return ""
        }
        var body = bodyOf(payload, "text/plain")
        if (body.isBlank()) {
            val html = bodyOf(payload, "text/html")
            if (html.isNotBlank()) body = html
                .replace(Regex("(?is)<(script|style).*?</\\1>"), " ")
                .replace(Regex("<[^>]+>"), " ")
                .replace("&nbsp;", " ").replace("&amp;", "&")
                .replace(Regex("\\s+"), " ").trim()
        }
        if (body.isBlank()) body = json.optString("snippet")
        val ts = json.optLong("internalDate", 0L)
        val labels = json.optJSONArray("labelIds")
        val seenLabel = (0 until (labels?.length() ?: 0)).none {
            labels!!.optString(it) == "UNREAD"
        }
        val msg = Msg(
            uid = (id.hashCode().toLong() and 0x7fffffffL),
            from = from, subject = subject, date = date,
            seen = seenLabel, starred = false, ts = ts,
        )
        return msg to body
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

    /** App ditutup dari recent: service tetap jalan, plus alarm
     *  jaga-jaga kalau TECNO membunuh prosesnya. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (Store.setting(this, "notif", true) &&
            Store.setting(this, "realtime", true)) {
            scheduleRestartAlarm(15_000)
            runCatching {
                ContextCompat.startForegroundService(
                    this, Intent(this, MailWatchService::class.java))
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    /** Alarm bangun buat menghidupkan lagi service yang dibunuh
     *  sistem, tanpa Bos harus buka app dulu. */
    private fun scheduleRestartAlarm(delayMs: Long) {
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = wakePendingIntent()
        val at = SystemClock.elapsedRealtime() + delayMs
        val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        runCatching {
            if (exact) am.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        }.onFailure {
            runCatching {
                am.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            }
        }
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
        // Dibunuh sistem padahal realtime masih on: hidupkan lagi
        // via alarm 30 detik. Saklar off = berhenti beneran.
        if (Store.setting(this, "notif", true) &&
            Store.setting(this, "realtime", true))
            scheduleRestartAlarm(30_000)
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
        // Service mati dibunuh sistem: coba hidupkan lagi dari sini,
        // jangan nunggu Bos buka app.
        MailNotif.schedule(ctx)
        var anyFail = false
        val activeId = Store.activeId(ctx)
        val activeMail = Store.loadAccounts(ctx)
            .firstOrNull { it.id == activeId }?.email?.trim()?.lowercase()
        for (acc in Store.loadAccounts(ctx).filter { it.notif }
            .distinctBy { it.email.trim().lowercase() }) {
            // Batasan sama: akun non-aktif hanya OTP yang bunyi.
            val onlyOtp = acc.email.trim().lowercase() != activeMail
            try {
                synchronized(MailNotif.checkLock(acc)) {
                    val msgs = ImapClient(acc).fetch("Inbox")
                    val maxUid = msgs.maxOfOrNull { it.uid } ?: 0L
                    val last = MailNotif.lastUid(ctx, acc)
                    val now = System.currentTimeMillis()
                    // Kandidat OTP berkode di body: subjek berkonteks
                    // OTP tapi kodenya tidak di subjek -> cek body
                    // sebelum lastUid maju, jangan ditelan.
                    fun otpWithBodies(cands: List<Msg>):
                            List<Pair<Msg, String>> =
                        cands.take(5).map { m ->
                            val body = if (extractOtp(m.subject) == null)
                                runCatching {
                                    ImapClient(acc).fetchBody("Inbox", m.uid)
                                }.getOrDefault("") else ""
                            m to body
                        }.filter {
                            extractOtp(it.first.subject, it.second) != null
                        }
                    val otpCtx = Regex(
                        "(?i)otp|verifikasi|verification|kode|code|pin|passcode")
                    if (last == 0L) {
                        val recent = msgs.filter {
                            (it.ts == 0L || it.ts >= now - 10 * 60 * 1000L) &&
                                otpCtx.containsMatchIn(it.subject)
                        }
                        val found = otpWithBodies(recent)
                        if (found.isNotEmpty())
                            MailNotif.notifyNew(ctx, acc,
                                found.map { it.first },
                                found.associate { it.first.uid to it.second })
                        MailNotif.saveLastUid(ctx, acc, maxUid)
                    } else if (maxUid > last) {
                        // Anti-banjir: email lama tidak bunyi semua,
                        // kecuali OTP (termasuk berkode di body).
                        val cutoff = now - 2 * 60 * 60 * 1000L
                        val newer = msgs.filter { it.uid > last }
                        val fresh = newer.filter {
                            it.ts == 0L || it.ts >= cutoff ||
                                extractOtp(it.subject) != null
                        }
                        val otpOnly = otpWithBodies(newer.filter {
                            it !in fresh && otpCtx.containsMatchIn(it.subject)
                        })
                        val all = (fresh + otpOnly.map { it.first })
                            .filter { m ->
                                !onlyOtp ||
                                    extractOtp(m.subject) != null ||
                                    otpOnly.any { it.first.uid == m.uid }
                            }
                        if (all.isNotEmpty()) {
                            val bodies = (fresh.take(5)
                                .filter { extractOtp(it.subject) == null }
                                .associate { m ->
                                    m.uid to runCatching {
                                        ImapClient(acc)
                                            .fetchBody("Inbox", m.uid)
                                    }.getOrDefault("")
                                }) + otpOnly.associate {
                                    it.first.uid to it.second
                                }
                            MailNotif.notifyNew(ctx, acc, all, bodies)
                        }
                        // lastUid maju hanya sesudah cek body +
                        // notifikasi di atas selesai.
                        MailNotif.saveLastUid(ctx, acc, maxUid)
                    }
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
    @Volatile private var customBmp: android.graphics.Bitmap? = null
    @Volatile private var customStamp = 0L

    /** Gambar bubble pilihan Bos (PNG dari galeri/file), disimpan
     *  internal apa adanya: transparansi dipertahankan, tidak
     *  dipotong lingkaran. Belum pilih = gambar mail default. */
    private fun customFile(app: Context) =
        java.io.File(app.filesDir, "bubble.png")

    fun hasCustomImage(ctx: Context): Boolean =
        customFile(ctx.applicationContext).let { it.isFile && it.length() > 0 }

    /** Salin PNG pilihan ke internal. false = bukan gambar valid. */
    fun setCustomImage(ctx: Context, uri: android.net.Uri): Boolean {
        val app = ctx.applicationContext
        return runCatching {
            val bytes = app.contentResolver.openInputStream(uri)
                ?.use { it.readBytes() } ?: return false
            // Validasi benar-benar gambar sebelum disimpan
            val opts = android.graphics.BitmapFactory.Options()
                .apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return false
            customFile(app).writeBytes(bytes)
            customBmp = null; customStamp = 0L
            true
        }.getOrDefault(false)
    }

    fun clearCustomImage(ctx: Context) {
        runCatching { customFile(ctx.applicationContext).delete() }
        customBmp = null; customStamp = 0L
    }

    /** Bitmap PNG custom apa adanya (transparan, tanpa potong
     *  lingkaran), decode hemat di background + cache per file. */
    private fun customBitmap(app: Context): android.graphics.Bitmap? {
        val f = customFile(app)
        if (!f.isFile || f.length() == 0L) return null
        val stamp = f.lastModified() * 31 + f.length()
        if (stamp == customStamp) customBmp?.let { return it }
        val bmp = runCatching {
            val opts = android.graphics.BitmapFactory.Options()
                .apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts)
            var sample = 1
            while (opts.outWidth / (sample * 2) >= 192 &&
                opts.outHeight / (sample * 2) >= 192) sample *= 2
            android.graphics.BitmapFactory.decodeFile(f.absolutePath,
                android.graphics.BitmapFactory.Options()
                    .apply { inSampleSize = sample })
        }.getOrNull() ?: return null
        customBmp = bmp; customStamp = stamp
        return bmp
    }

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
            // PNG custom apa adanya; belum pilih = lingkaran mail
            val circle = customBitmap(app) ?: circleBitmap(app)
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
                // Icon dikecilin atas permintaan Bos (72 -> 48dp).
                val img = android.widget.ImageView(app).apply {
                    if (circle != null) setImageBitmap(circle)
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = true
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        (48 * d).toInt(), (48 * d).toInt())
                }
                // Kode penuh 6-8 digit satu baris: dulu "OTP 492817"
                // di box sempit ke-wrap jadi tampil "4928" saja.
                // Lebar tetap 180dp + auto-size, tidak kepotong.
                val tv = android.widget.TextView(app).apply {
                    text = code
                    textSize = 30f
                    setAutoSizeTextTypeUniformWithConfiguration(
                        18, 30, 1,
                        android.util.TypedValue.COMPLEX_UNIT_SP)
                    maxLines = 1
                    setSingleLine(true)
                    includeFontPadding = false
                    setTextColor(0xFF171423.toInt())
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    gravity = android.view.Gravity.CENTER
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        (180 * d).toInt(),
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                    setPadding((8 * d).toInt(), (6 * d).toInt(),
                        (8 * d).toInt(), 0)
                }
                val hint = android.widget.TextView(app).apply {
                    text = "OTP • ketuk buat salin"
                    textSize = 12f
                    maxLines = 1
                    setSingleLine(true)
                    includeFontPadding = false
                    setTextColor(0xFF171423.toInt())
                    gravity = android.view.Gravity.CENTER
                    setPadding((8 * d).toInt(), (2 * d).toInt(),
                        (8 * d).toInt(), (8 * d).toInt())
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
                    minimumWidth = (196 * d).toInt()
                    addView(img); addView(tv); addView(hint)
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
