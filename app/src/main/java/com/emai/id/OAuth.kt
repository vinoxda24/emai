package com.emai.id

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Konfigurasi OAuth Google EmAi — SATU tempat isi Client ID.
 *
 * Bos buat di Google Cloud Console (console.cloud.google.com):
 * 1. Buat project, aktifkan Gmail API.
 * 2. OAuth consent screen: External, tambah scope https://mail.google.com/ + drive.file (backup Drive)
 *    (scope restricted: selama belum verifikasi Google, tambahkan email Bos
 *    sebagai Test user, maks 100). WAJIB Publish app (In production):
 *    status Testing bikin refresh token mati 7 hari, sesi backup ikut mati.
 * 3. Credentials > Create OAuth client ID > Android:
 *    package com.emai.id + SHA-1 cert signing (lihat laporan build).
 *    WAJIB aktifkan Custom URI scheme di Advanced Settings client itu
 *    (default mati untuk Android baru; tanpa ini redirect
 *    com.emai.id:/oauth2redirect ditolak Google).
 * 4. Tempel Client ID hasilnya ke CLIENT_ID di bawah, build ulang.
 * Client ID Android tidak pakai client secret (PKCE).
 */
object OAuthConfig {
    const val CLIENT_ID = "756923385864-qotjqanmgd2rt18lobijos0fdmbtlbnv.apps.googleusercontent.com" // <-- isi Client ID OAuth Android dari Google Cloud
    const val REDIRECT = "com.emai.id:/oauth2redirect"
    const val SCOPE = "https://mail.google.com/ https://www.googleapis.com/auth/drive.file openid email"
    val configured get() = CLIENT_ID.isNotBlank()
}

object GoogleOAuth {
    private fun b64url(b: ByteArray): String =
        Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun verifier(): String {
        val b = ByteArray(32); SecureRandom().nextBytes(b); return b64url(b)
    }

    private fun challenge(v: String): String =
        b64url(MessageDigest.getInstance("SHA-256").digest(v.toByteArray(Charsets.US_ASCII)))

    /** Simpan verifier+email pending, buka consent Google di Custom Tab/browser. */
    fun start(ctx: Context, email: String) {
        val v = verifier()
        ctx.getSharedPreferences("emai_oauth", Context.MODE_PRIVATE).edit()
            .putString("verifier", v).putString("email", email.trim()).apply()
        val url = "https://accounts.google.com/o/oauth2/v2/auth" +
            "?client_id=${enc(OAuthConfig.CLIENT_ID)}" +
            "&redirect_uri=${enc(OAuthConfig.REDIRECT)}" +
            "&response_type=code" +
            "&scope=${enc(OAuthConfig.SCOPE)}" +
            "&code_challenge=${challenge(v)}&code_challenge_method=S256" +
            "&access_type=offline&prompt=consent" +
            "&login_hint=${enc(email.trim())}"
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun postForm(params: Map<String, String>): JSONObject {
        val conn = URL("https://oauth2.googleapis.com/token")
            .openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000; conn.readTimeout = 30000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        val body = params.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        conn.outputStream.use { it.write(body.toByteArray()) }
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        val text = stream.bufferedReader().readText()
        val json = JSONObject(text)
        if (json.has("error")) throw Exception(
            "OAuth: ${json.optString("error")} ${json.optString("error_description")}".trim()
        )
        return json
    }

    /** Tukar code dari redirect jadi refresh+access token. Jalan di thread IO. */
    fun exchange(ctx: Context, code: String): Triple<String, String, String> {
        val prefs = ctx.getSharedPreferences("emai_oauth", Context.MODE_PRIVATE)
        val v = prefs.getString("verifier", "") ?: ""
        val email = prefs.getString("email", "") ?: ""
        val json = postForm(
            mapOf(
                "client_id" to OAuthConfig.CLIENT_ID,
                "code" to code,
                "code_verifier" to v,
                "grant_type" to "authorization_code",
                "redirect_uri" to OAuthConfig.REDIRECT,
            )
        )
        prefs.edit().clear().apply()
        // Email asli dari id_token (akun yang dipilih Bos di consent),
        // bukan cuma email yang diketik di panel.
        val idEmail = runCatching {
            val payload = json.optString("id_token").split(".")[1]
            val decoded = String(Base64.decode(payload,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
            JSONObject(decoded).optString("email")
        }.getOrDefault("")
        val refresh = json.optString("refresh_token")
        if (refresh.isBlank()) throw Exception(
            "Google tidak memberi refresh token. Cabut akses EmAi di myaccount.google.com/permissions lalu coba lagi."
        )
        return Triple(idEmail.ifBlank { email }, refresh, json.optString("access_token"))
    }

    // Cache access token per akun biar tidak refresh tiap koneksi IMAP.
    private val cache = mutableMapOf<String, Pair<String, Long>>()

    @Synchronized
    fun accessToken(acc: Account): String {
        val now = System.currentTimeMillis()
        cache[acc.id]?.let { if (it.second > now + 60000) return it.first }
        val json = postForm(
            mapOf(
                "client_id" to OAuthConfig.CLIENT_ID,
                "refresh_token" to acc.refreshToken,
                "grant_type" to "refresh_token",
            )
        )
        val token = json.optString("access_token")
        if (token.isBlank()) throw Exception("OAuth: access token kosong")
        val exp = now + json.optLong("expires_in", 3600) * 1000
        cache[acc.id] = token to exp
        return token
    }

    @Synchronized
    fun invalidate(acc: Account) { cache.remove(acc.id) }

    /** Epoch ms access token cache kedaluwarsa (0 bila belum ada cache). */
    @Synchronized
    fun tokenExpiry(acc: Account): Long = cache[acc.id]?.second ?: 0L

    /**
     * Refresh proaktif: sesi IMAP OAuth Gmail hidup hanya selama
     * access token (±1 jam) lalu server memutus TCP. Panggil ±55
     * menit / <5 menit sebelum expiry, di wake yang sama dengan
     * re-IDLE, lalu reconnect token segar. invalid_grant -> caller
     * berhenti AUTH dan minta login ulang.
     */
    fun refreshNow(acc: Account): String {
        invalidate(acc)
        return accessToken(acc)
    }

    fun xoauth2(acc: Account): String {
        val raw = "user=${acc.email}\u0001auth=Bearer ${accessToken(acc)}\u0001\u0001"
        return Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }
}
