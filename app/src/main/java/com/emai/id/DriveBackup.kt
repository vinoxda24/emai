package com.emai.id

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Backup otomatis internal + eksternal:
 * - Lokal: Download/EmAi/emai-backup-auto.json di penyimpanan internal HP
 *   (plus salinan filesDir buat restore), ditimpa tiap backup.
 * - Eksternal: Google Drive folder "EmAi", file emai-backup.json,
 *   scope drive.file (hanya file buatan EmAi), pakai sesi OAuth akun Bos.
 * Isi backup sensitif (sesi login) — tidak pernah di-log.
 */
object AutoBackup {
    private const val WORK = "emai-auto-backup"
    private const val FILE = "emai-backup-auto.json"
    private const val DRIVE_FILE = "emai-backup.json"

    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<BackupWorker>(7, TimeUnit.DAYS)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            ).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            WORK, ExistingPeriodicWorkPolicy.KEEP, req
        )
        // Cek saat app dibuka: jalan bila backup terakhir >1 minggu / belum pernah
        val once = OneTimeWorkRequestBuilder<BackupWorker>().build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            "$WORK-once", ExistingWorkPolicy.KEEP, once
        )
    }

    fun lastMs(ctx: Context): Long =
        ctx.getSharedPreferences("emai_settings", Context.MODE_PRIVATE)
            .getLong("last_backup_ms", 0L)

    fun lastStatus(ctx: Context): String =
        ctx.getSharedPreferences("emai_settings", Context.MODE_PRIVATE)
            .getString("last_backup_status", "") ?: ""

    /** Akun Gmail (OAuth) yang bisa jadi tujuan/sumber Drive. */
    fun driveAccounts(ctx: Context): List<Account> =
        Store.loadAccounts(ctx).filter { it.refreshToken.isNotBlank() }

    /** Akun tujuan Drive terakhir dipilih Bos (buat backup otomatis). */
    fun savedDriveAccountId(ctx: Context): String? =
        ctx.getSharedPreferences("emai_settings", Context.MODE_PRIVATE)
            .getString("drive_backup_account_id", null)

    /**
     * Backup sekarang: lokal selalu, Drive ke akun tujuan pilihan Bos.
     * driveAccountId null (backup otomatis) = pakai pilihan terakhir Bos.
     */
    fun runNow(
        ctx: Context, accountIds: Set<String>? = null,
        driveAccountId: String? = null,
    ): String {
        if (driveAccountId != null)
            ctx.getSharedPreferences("emai_settings", Context.MODE_PRIVATE).edit()
                .putString("drive_backup_account_id", driveAccountId).apply()
        val json = Backup.buildJson(ctx, accountIds)
        val localOk = writeLocal(ctx, json)
        val drive = runCatching { uploadDrive(ctx, json, driveAccountId) }
            .getOrElse { "Drive gagal: ${it.message?.take(80)}" }
        val status = (if (localOk) "Lokal OK" else "Lokal gagal") + " • " + drive
        ctx.getSharedPreferences("emai_settings", Context.MODE_PRIVATE).edit()
            .putLong("last_backup_ms", System.currentTimeMillis())
            .putString("last_backup_status", status).apply()
        return status
    }

    private fun writeLocal(ctx: Context, json: String): Boolean {
        var ok = runCatching {
            File(ctx.filesDir, FILE).writeText(json); true
        }.getOrDefault(false)
        if (Build.VERSION.SDK_INT >= 29) {
            ok = runCatching {
                val rel = Environment.DIRECTORY_DOWNLOADS + "/EmAi"
                val existing = ctx.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME}=? AND " +
                        "${MediaStore.Downloads.RELATIVE_PATH}=?",
                    arrayOf(FILE, "$rel/"), null
                )?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
                val uri = if (existing != null) {
                    Uri.withAppendedPath(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, existing.toString())
                } else {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, FILE)
                        put(MediaStore.Downloads.MIME_TYPE, "application/json")
                        put(MediaStore.Downloads.RELATIVE_PATH, rel)
                    }
                    ctx.contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                } ?: return@runCatching false
                ctx.contentResolver.openOutputStream(uri, "wt")?.use {
                    it.write(json.toByteArray(Charsets.UTF_8))
                } ?: return@runCatching false
                true
            }.getOrDefault(ok)
        }
        return ok
    }

    fun localText(ctx: Context): String? {
        val f = File(ctx.filesDir, FILE)
        if (f.exists()) runCatching { return f.readText() }
        // Habis hapus data app, salinan filesDir hilang tapi file di
        // Download/EmAi tetap ada — baca dari sana lewat MediaStore.
        if (Build.VERSION.SDK_INT >= 29) {
            val text = runCatching {
                val rel = Environment.DIRECTORY_DOWNLOADS + "/EmAi/"
                ctx.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID,
                        MediaStore.Downloads.RELATIVE_PATH),
                    "${MediaStore.Downloads.DISPLAY_NAME}=?",
                    arrayOf(FILE),
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { c ->
                    var fallbackId: Long? = null
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        if (fallbackId == null) fallbackId = id
                        if (c.getString(1) == rel) { fallbackId = id; break }
                    }
                    fallbackId?.let { id ->
                        val uri = Uri.withAppendedPath(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString())
                        ctx.contentResolver.openInputStream(uri)?.use {
                            it.readBytes().toString(Charsets.UTF_8)
                        }
                    }
                }
            }.getOrNull()
            if (!text.isNullOrBlank()) return text
        }
        @Suppress("DEPRECATION")
        val pub = File(
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "EmAi/$FILE")
        return runCatching { if (pub.exists()) pub.readText() else null }
            .getOrNull()
    }

    fun restoreLocal(ctx: Context, accountIds: Set<String>? = null): Boolean {
        val text = localText(ctx) ?: return false
        return Backup.importFromText(ctx, text, accountIds)
    }

    fun hasLocal(ctx: Context): Boolean = File(ctx.filesDir, FILE).exists()

    // ---- Google Drive (scope drive.file) ----

    private fun driveAccount(ctx: Context, accountId: String? = null): Account? {
        val accounts = driveAccounts(ctx)
        if (accountId != null) return accounts.firstOrNull { it.id == accountId }
        // Otomatis: pilihan terakhir Bos, lalu akun aktif, lalu akun pertama
        return accounts.firstOrNull { it.id == savedDriveAccountId(ctx) }
            ?: accounts.firstOrNull { it.id == Store.activeId(ctx) }
            ?: accounts.firstOrNull()
    }

    private fun api(
        token: String, method: String, url: String,
        body: ByteArray? = null, contentType: String? = null,
    ): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15000; conn.readTimeout = 60000
        conn.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            conn.doOutput = true
            if (contentType != null) conn.setRequestProperty("Content-Type", contentType)
            conn.outputStream.use { it.write(body) }
        }
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.readText() ?: ""
        if (conn.responseCode !in 200..299)
            throw Exception("Drive HTTP ${conn.responseCode}")
        return text
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun findFile(token: String, query: String): String? {
        val url = "https://www.googleapis.com/drive/v3/files" +
            "?q=${enc(query)}&fields=files(id,name)&pageSize=5"
        val files = JSONObject(api(token, "GET", url)).optJSONArray("files")
        return if (files != null && files.length() > 0)
            files.getJSONObject(0).optString("id") else null
    }

    private fun folderId(token: String): String {
        findFile(
            token,
            "name='EmAi' and mimeType='application/vnd.google-apps.folder' and trashed=false"
        )?.let { return it }
        val meta = JSONObject()
            .put("name", "EmAi")
            .put("mimeType", "application/vnd.google-apps.folder").toString()
        return JSONObject(
            api(token, "POST", "https://www.googleapis.com/drive/v3/files",
                meta.toByteArray(), "application/json")
        ).getString("id")
    }

    fun uploadDrive(ctx: Context, json: String, accountId: String? = null): String {
        val acc = driveAccount(ctx, accountId)
            ?: return "Drive lewati (belum login Google)"
        val token = GoogleOAuth.accessToken(acc)
        val folder = folderId(token)
        val existing = findFile(
            token, "name='$DRIVE_FILE' and '$folder' in parents and trashed=false"
        )
        if (existing != null) {
            api(
                token, "PATCH",
                "https://www.googleapis.com/upload/drive/v3/files/$existing?uploadType=media",
                json.toByteArray(Charsets.UTF_8), "application/json"
            )
        } else {
            val boundary = "emai-backup-boundary"
            val meta = JSONObject().put("name", DRIVE_FILE)
                .put("parents", org.json.JSONArray().put(folder)).toString()
            val body = ("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n" +
                meta + "\r\n--$boundary\r\nContent-Type: application/json\r\n\r\n" +
                json + "\r\n--$boundary--\r\n").toByteArray(Charsets.UTF_8)
            api(
                token, "POST",
                "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart",
                body, "multipart/related; boundary=$boundary"
            )
        }
        return "Drive OK (${acc.email})"
    }

    fun driveText(ctx: Context, accountId: String? = null): String? {
        val acc = driveAccount(ctx, accountId) ?: return null
        val token = GoogleOAuth.accessToken(acc)
        val folder = folderId(token)
        val id = findFile(
            token, "name='$DRIVE_FILE' and '$folder' in parents and trashed=false"
        ) ?: return null
        return api(token, "GET",
            "https://www.googleapis.com/drive/v3/files/$id?alt=media")
    }

    fun restoreDrive(
        ctx: Context, accountIds: Set<String>? = null,
        driveAccountId: String? = null,
    ): Boolean {
        val text = driveText(ctx, driveAccountId) ?: return false
        return Backup.importFromText(ctx, text, accountIds)
    }
}

class BackupWorker(ctx: Context, params: WorkerParameters) :
    CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (Store.loadAccounts(ctx).isEmpty()) return Result.success()
        val age = System.currentTimeMillis() - AutoBackup.lastMs(ctx)
        if (age in 1 until 7 * 24 * 3600_000L) return Result.success()
        return try {
            AutoBackup.runNow(ctx)
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
