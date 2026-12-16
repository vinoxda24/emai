package com.emai.id

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Push FCM jalur bangun (pola WhatsApp, studi dontkillmy-app):
 * TECNO/Transsion membunuh foreground service latar walau baterai
 * bebas + terkunci di recent, jadi polling lokal saja telat/mati.
 * Yang nembus Doze + pembunuh OEM cuma FCM high-priority data
 * message lewat koneksi persisten Google Play services.
 *
 * Rancangan paling ringan & aman:
 * - Server (Cloudflare Worker relay Bos) TIDAK pegang token Gmail
 *   dan TIDAK baca email. Server cuma kirim data message kosong
 *   {wake:"1"} ke token FCM HP ini.
 * - App kebangun, lalu poll Gmail API/IMAP sendiri pakai token
 *   yang tetap di HP. OTP tidak pernah lewat server.
 * - Pemicu server: Gmail API users.watch -> Pub/Sub -> Worker ->
 *   FCM HTTP v1. Alternatif tanpa watch: Worker ping berkala.
 *
 * Syarat aktif (kredensial Bos, belum ada): Firebase project +
 * google-services.json di app/ + service account FCM di Worker.
 * Tanpa itu FirebaseApp tidak terinisialisasi: semua panggilan di
 * sini dijaga runCatching/getApps, app jalan seperti sebelumnya
 * (polling lokal), status di Pengaturan jujur "belum aktif".
 */
object PushWake {
    private const val PREFS = "emai_push"

    fun firebaseReady(ctx: Context): Boolean = runCatching {
        FirebaseApp.getApps(ctx).isNotEmpty()
    }.getOrDefault(false)

    fun token(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("fcm_token", "") ?: ""

    fun saveToken(ctx: Context, token: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("fcm_token", token).apply()
        register(ctx, token)
    }

    /** Daftarkan token FCM ke Worker wake Bos (emai-push).
     *  Worker cuma kirim data kosong {wake:"1"} tiap menit /
     *  Pub/Sub Gmail; email tidak lewat server. */
    fun register(ctx: Context, token: String) {
        if (token.isBlank()) return
        Thread {
            runCatching {
                val c = java.net.URL("https://emai-push.vinoxda-24.workers.dev/register")
                    .openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"
                c.setRequestProperty("x-key", "d80396c803c255015ee8fd7289b8c7d8")
                c.setRequestProperty("content-type", "application/json")
                c.doOutput = true
                c.outputStream.use { it.write(("{" + "\"token\":\"" + token + "\"}").toByteArray()) }
                if (c.responseCode in 200..299) {
                    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putBoolean("registered", true).apply()
                }
                c.disconnect()
            }
        }.start()
    }

    /** Minta token FCM (kalau Firebase aktif) buat didaftarkan ke
     *  Worker relay. Aman dipanggil tanpa google-services.json. */
    fun refreshToken(ctx: Context) {
        if (!firebaseReady(ctx)) return
        runCatching {
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { t ->
                    if (!t.isNullOrBlank()) saveToken(ctx, t)
                }
        }
    }

    fun statusText(ctx: Context): String = when {
        !firebaseReady(ctx) ->
            "Push FCM: belum aktif (butuh Firebase Bos)"
        token(ctx).isBlank() -> "Push FCM: menyiapkan token…"
        else -> "Push FCM: aktif, wake tiap menit"
    }

    /** Bangunkan pemantau + poll sekarang. Dipakai FCM data
     *  message; juga aman buat pemicu bangun lain. */
    fun wakeNow(ctx: Context) {
        if (!Store.setting(ctx, "notif", true) ||
            !Store.setting(ctx, "realtime", true)) return
        runCatching {
            ContextCompat.startForegroundService(ctx,
                Intent(ctx, MailWatchService::class.java)
                    .putExtra("wake", true)
                    .putExtra("pushWake", true))
        }
    }
}

class FcmWakeService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        PushWake.saveToken(this, token)
    }

    override fun onMessageReceived(msg: RemoteMessage) {
        // Data message kosong saja: isi email tidak lewat FCM,
        // app poll sendiri sesudah kebangun.
        PushWake.wakeNow(this)
    }
}
