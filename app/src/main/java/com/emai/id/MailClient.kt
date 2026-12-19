package com.emai.id

import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import javax.net.ssl.SSLSocketFactory

data class Account(
    val id: String,
    var name: String,
    var email: String,
    var pass: String,
    var imapHost: String = "imap.gmail.com",
    var smtpHost: String = "smtp.gmail.com",
    var notif: Boolean = true,
    var refreshToken: String = "",
)

data class Msg(
    val uid: Long,
    val from: String,
    val subject: String,
    val date: String,
    var seen: Boolean,
    var starred: Boolean,
    val to: String = "",
    val cc: String = "",
    val hasAttach: Boolean = false,
    val ts: Long = 0, // epoch dari header Date, buat urutan terbaru di atas
)

data class Attachment(val name: String, val mime: String, val bytes: ByteArray)

object Folders {
    // label UI -> kandidat nama folder IMAP (Gmail dulu, lalu umum)
    val map: List<Pair<String, List<String>>> = listOf(
        "Inbox" to listOf("INBOX"),
        "Outbox" to listOf("Outbox"),
        "Sent" to listOf("[Gmail]/Sent Mail", "Sent", "Sent Items"),
        "Drafts" to listOf("[Gmail]/Drafts", "Drafts"),
        "Bin" to listOf("[Gmail]/Trash", "Trash", "Deleted Items"),
        "Spam" to listOf("[Gmail]/Spam", "Spam", "Junk"),
        "All Mail" to listOf("[Gmail]/All Mail", "Archive", "INBOX"),
    )
    fun candidates(label: String): List<String> =
        map.firstOrNull { it.first == label }?.second ?: listOf(label)
}

/** Login ditolak server / refresh token mati: jangan retry, minta login ulang. */
class AuthException(msg: String) : Exception(msg)

fun isAuthError(e: Throwable): Boolean {
    if (e is AuthException) return true
    val m = e.message ?: return false
    return Regex(
        "(?i)invalid_grant|authenticationfailed|auth.*fail|login failed|" +
            "invalid credentials|\\bNO \\[AUTH|username and password not accepted"
    ).containsMatchIn(m)
}

/** Klien IMAP minimal (SSL 993): LOGIN, SELECT, FETCH header, STORE, COPY, EXPUNGE, IDLE. */
class ImapClient(private val acc: Account) {
    private var input: BufferedInputStream? = null
    private var writer: OutputStreamWriter? = null
    private var tag = 0
    @Volatile private var sock: java.net.Socket? = null
    /** Jumlah pesan folder terpilih, diperbarui SELECT/EXISTS/NOOP. */
    @Volatile var existsCount = 0
        private set
    @Volatile private var idleTag: String? = null
    @Volatile var doneSentAt = 0L
        private set

    fun close() { runCatching { sock?.close() } }

    // Baca per byte: ukuran literal IMAP {n} itu BYTE, bukan char.
    // Baca pakai Reader char bikin body ber-UTF-8 (emoji/aksen) nyangkut
    // nunggu char yang ngga pernah datang -> isi email ngga kebaca.
    // Buffer baris dipertahankan antar timeout: read IDLE yang timeout
    // di tengah baris tidak membuang byte yang sudah terbaca.
    private val lineBuf = ByteArrayOutputStream()
    private fun readLine(): String {
        while (true) {
            val b = input!!.read()
            if (b < 0) {
                if (lineBuf.size() == 0) throw Exception("Koneksi IMAP putus")
                break
            }
            if (b == '\n'.code) break
            lineBuf.write(b)
        }
        val s = lineBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
        lineBuf.reset()
        return s
    }

    private fun readLiteral(n: Int): String {
        val buf = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = input!!.read(buf, got, n - got)
            if (r < 0) break
            got += r
        }
        val bytes = buf.copyOf(got)
        return runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrElse { String(bytes, Charsets.ISO_8859_1) }
    }

    private fun connect() {
        try {
            connectOnce()
        } catch (e: Exception) {
            // Access token cache bisa basi/dicabut: buang cache, refresh,
            // sambung ulang sekali. Tanpa ini watcher abort berulang
            // dengan token mati padahal refresh token masih hidup.
            if (acc.refreshToken.isBlank()) {
                if (isAuthError(e)) throw AuthException(e.message ?: "Login ditolak")
                throw e
            }
            close()
            GoogleOAuth.invalidate(acc)
            try {
                connectOnce()
            } catch (e2: Exception) {
                // Sudah refresh token segar tapi tetap ditolak /
                // invalid_grant: AUTH berhenti total, login ulang.
                if (isAuthError(e2)) throw AuthException(e2.message ?: "Login ditolak")
                throw e2
            }
        }
    }

    private fun connectOnce() {
        val sk = SSLSocketFactory.getDefault().createSocket()
        sock = sk
        sk.connect(java.net.InetSocketAddress(acc.imapHost, 993), 15000)
        runCatching { sk.keepAlive = true }
        runCatching { sk.tcpNoDelay = true }
        sk.soTimeout = 30000
        input = BufferedInputStream(sk.getInputStream())
        writer = OutputStreamWriter(sk.getOutputStream(), Charsets.UTF_8)
        val greet = readLine() // greeting
        if (greet.contains("BYE", true)) throw Exception("Server menolak koneksi: $greet")
        if (acc.refreshToken.isNotBlank()) {
            // OAuth Google: AUTHENTICATE XOAUTH2, server balas "+ " bila gagal
            val t = "A${++tag}"
            writer!!.write("$t AUTHENTICATE XOAUTH2 ${GoogleOAuth.xoauth2(acc)}\r\n")
            writer!!.flush()
            // Gmail mengirim baris untagged (mis. * CAPABILITY ...) sebelum
            // respons tagged A<n> OK; lewati semua untagged sampai tagged.
            while (true) {
                val line = readLine()
                when {
                    line.startsWith("+") -> { // challenge error base64, balas kosong
                        writer!!.write("\r\n"); writer!!.flush()
                    }
                    line.startsWith("* BYE", true) ->
                        throw Exception(line.removePrefix("* ").take(160))
                    line.startsWith("* ") -> Unit // CAPABILITY/OK/FLAGS/dll, lewati
                    line.startsWith("$t ") -> {
                        if (!line.startsWith("$t OK"))
                            throw Exception(line.removePrefix("$t ").take(160))
                        break
                    }
                }
            }
        } else {
            // Password aplikasi Gmail sering ditempel dengan spasi (xxxx xxxx xxxx xxxx)
            cmd("LOGIN ${q(acc.email.trim())} ${q(acc.pass.replace(" ", ""))}")
        }
    }

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** Kirim perintah, kumpulkan baris untagged (+ literal) sampai tagged selesai. */
    private fun cmd(c: String): List<String> {
        val t = "A${++tag}"
        writer!!.write("$t $c\r\n"); writer!!.flush()
        val out = mutableListOf<String>()
        while (true) {
            var line = readLine()
            // literal {n} di akhir baris: baca n byte sesudahnya
            val m = Regex("""\{(\d+)\}\s*$""").find(line)
            if (m != null) {
                val n = m.groupValues[1].toInt()
                line = line + "\n" + readLiteral(n)
                // sisa baris penutup sesudah literal
                val rest = readLine()
                line = line + "\n" + rest
            }
            if (line.startsWith("$t ")) {
                if (!line.startsWith("$t OK")) throw Exception(line.removePrefix("$t ").take(160))
                break
            }
            Regex("""\* (\d+) EXISTS""").find(line)?.groupValues?.get(1)
                ?.toIntOrNull()?.let { existsCount = it }
            out.add(line)
        }
        return out
    }

    private fun selectFirst(label: String): Pair<String, Int> {
        var lastErr: Exception? = null
        for (name in Folders.candidates(label)) {
            try {
                val lines = cmd("SELECT ${q(name)}")
                val exists = lines.firstNotNullOfOrNull {
                    Regex("""\* (\d+) EXISTS""").find(it)?.groupValues?.get(1)?.toIntOrNull()
                } ?: 0
                existsCount = exists
                return name to exists
            } catch (e: Exception) { lastErr = e }
        }
        throw lastErr ?: Exception("Folder $label tidak ada")
    }

    fun fetch(label: String, limit: Int = 10): List<Msg> {
        connect()
        try {
            val (_, exists) = selectFirst(label)
            return fetchLatest(exists, limit)
        } finally { runCatching { cmd("LOGOUT") }; close() }
    }

    /** Header email terbaru; koneksi harus sudah SELECT folder. */
    private fun fetchLatest(exists: Int, limit: Int = 10): List<Msg> {
        if (exists == 0) return emptyList()
        val from = maxOf(1, exists - limit + 1)
        val lines = cmd(
            "FETCH $from:$exists (UID FLAGS BODYSTRUCTURE BODY.PEEK[HEADER.FIELDS (FROM TO CC SUBJECT DATE)])"
        )
        return lines.filter { it.contains(" FETCH ") }
            .mapNotNull { parseMsg(it) }.newestFirst()
    }

    /** Buka koneksi + SELECT INBOX, koneksi dibiarkan hidup buat IDLE. */
    fun openInbox() {
        connect()
        selectFirst("Inbox")
    }

    /**
     * Masuk IDLE (INBOX harus sudah terpilih). Menunggu continuation
     * "+"; untagged yang datang duluan dicatat (EXISTS). Tagged
     * NO/BAD = IDLE tidak didukung/ditolak -> exception.
     */
    fun startIdle() {
        val t = "A${++tag}"
        idleTag = t
        doneSentAt = 0L
        writer!!.write("$t IDLE\r\n"); writer!!.flush()
        sock?.soTimeout = 20000
        while (true) {
            val line = readLine()
            when {
                line.startsWith("+") -> return
                line.startsWith("* BYE", true) ->
                    throw Exception(line.removePrefix("* ").take(160))
                line.startsWith("* ") -> noteUntagged(line)
                line.startsWith("$t ") ->
                    throw Exception(line.removePrefix("$t ").take(160))
            }
        }
    }

    private fun noteUntagged(line: String) {
        Regex("""\* (\d+) EXISTS""").find(line)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { existsCount = it }
    }

    /**
     * Baca satu baris untagged selama IDLE. Timeout -> null (bukan
     * error; pemanggil mengecek flag alarm/jaringan/oauth). Baris
     * tagged penutup IDLE (sesudah DONE) dikembalikan apa adanya.
     * BYE/EOF/abort -> exception (koneksi mati).
     */
    fun readIdleLine(timeoutMs: Int): String? {
        sock?.soTimeout = timeoutMs
        val line = try {
            readLine()
        } catch (_: java.net.SocketTimeoutException) {
            return null
        }
        if (line.startsWith("* BYE", true))
            throw Exception(line.removePrefix("* ").take(160))
        noteUntagged(line)
        return line
    }

    fun isIdleDoneLine(line: String): Boolean {
        val t = idleTag ?: return false
        return line.startsWith("$t ")
    }

    fun idleDoneOk(line: String): Boolean {
        val t = idleTag ?: return false
        return line.startsWith("$t OK")
    }

    /**
     * Kirim DONE buat keluar IDLE. Aman dipanggil dari thread lain
     * (alarm wakeup) selagi thread watcher blocking di read: server
     * membalas tagged OK dan reader yang menyelesaikannya. Gagal
     * tulis = jalur mati, socket ditutup biar reader bangun error.
     */
    @Synchronized
    fun sendDone() {
        if (idleTag == null || doneSentAt != 0L) return
        doneSentAt = System.currentTimeMillis()
        try {
            writer!!.write("DONE\r\n"); writer!!.flush()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun clearIdle() { idleTag = null; doneSentAt = 0L }

    /**
     * Cek INBOX sekali jalan (koneksi singkat): connect, SELECT,
     * ambil 20 header terbaru, laporkan yang UID-nya di atas
     * initialLastUid, tutup. Jalur cadangan polling 20 detik bila
     * IDLE gagal (socket diam di-abort TECNO/NAT, v0.1.24-v0.1.27).
     */
    fun pollInbox(
        initialLastUid: Long,
        onBaseline: (Long) -> Unit = {},
        onFresh: (List<Pair<Msg, String>>) -> Unit,
    ) {
        connect()
        try {
            selectFirst("Inbox")
            checkFreshInbox(initialLastUid, onBaseline, onFresh)
        } finally { close() }
    }

    /**
     * Laporkan email UID di atas initialLastUid; INBOX harus sudah
     * terpilih (dipakai polling maupun sesudah IDLE DONE). NOOP dulu
     * biar EXISTS segar sesudah IDLE lama.
     */
    fun checkFreshInbox(
        initialLastUid: Long,
        onBaseline: (Long) -> Unit = {},
        onFresh: (List<Pair<Msg, String>>) -> Unit,
    ) {
        sock?.soTimeout = 30000
        cmd("NOOP")
        run {
            val msgs = fetchLatest(existsCount, 20)
            val maxUid = msgs.maxOfOrNull { it.uid } ?: 0L
            val now = System.currentTimeMillis()
            if (initialLastUid == 0L) {
                // Baseline HANYA pertama kali ever (belum ada lastUid
                // tersimpan): email lama tidak dibunyikan biar ngga
                // banjir. Pengecualian: OTP <10 menit tetap bunyi,
                // termasuk yang kodenya cuma di body (subjek cuma
                // berkonteks OTP, mis. "Kode OTP tes") — cek body
                // dulu sebelum baseline menelan permanen.
                val otpCtx = Regex(
                    "(?i)otp|verifikasi|verification|kode|code|pin|passcode|" +
                    "コード|認証|ログイン|验证码|驗證|인증|코드|código|codigo")
                val candidates = msgs.filter {
                    (it.ts == 0L || it.ts >= now - 10 * 60 * 1000L) &&
                        otpCtx.containsMatchIn(it.subject)
                }.take(5)
                val recentOtp = candidates.map { m ->
                    m to if (extractOtp(m.subject) == null)
                        runCatching { fetchBodyLocked(m.uid) }
                            .getOrDefault("")
                    else ""
                }.filter { extractOtp(it.first.subject, it.second) != null }
                if (recentOtp.isNotEmpty()) onFresh(recentOtp)
                if (maxUid > 0) onBaseline(maxUid)
                return
            }
            // Baru = UID di atas lastUid, seen atau belum. Jangan
            // saring pakai ts: kode OTP sering cuma di body.
            val fresh = msgs.filter { it.uid > initialLastUid }
            if (fresh.isNotEmpty()) {
                val picked = fresh.sortedWith(
                    compareByDescending<Msg> { extractOtp(it.subject) != null }
                        .thenByDescending { it.uid }).take(10)
                val withBodies = picked.map { m ->
                    m to if (extractOtp(m.subject) == null)
                        runCatching { fetchBodyLocked(m.uid) }.getOrDefault("")
                    else ""
                }.sortedWith(
                    compareByDescending<Pair<Msg, String>> {
                        extractOtp(it.first.subject, it.second) != null
                    }.thenByDescending { it.first.uid })
                onFresh(withBodies)
            }
            // lastUid maju hanya sesudah onFresh sukses (di pemanggil
            // via onBaseline di bawah ini sesudah onFresh kembali).
            if (maxUid > initialLastUid) onBaseline(maxUid)
        }
    }

    private fun parseMsg(line: String): Msg? {
        val uid = Regex("""UID (\d+)""").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val flags = Regex("""FLAGS \(([^)]*)\)""").find(line)?.groupValues?.get(1) ?: ""
        fun header(name: String): String {
            val m = Regex("""(?im)^$name:\s*(.*(?:\r?\n[ \t].*)*)""").find(line) ?: return ""
            return decodeMime(m.groupValues[1].replace(Regex("""\r?\n[ \t]"""), " ").trim())
        }
        val dateRaw = header("Date")
        val ts = parseDateEpoch(dateRaw)
        return Msg(
            uid = uid,
            from = header("From").ifBlank { "(tanpa pengirim)" },
            subject = header("Subject").ifBlank { "(tanpa subjek)" },
            date = if (ts > 0) shortDateEpoch(ts) else shortDate(dateRaw),
            seen = flags.contains("\\Seen"),
            starred = flags.contains("\\Flagged"),
            to = header("To"), cc = header("Cc"),
            hasAttach = line.contains("attachment", true) ||
                line.contains("filename", true),
            ts = ts,
        )
    }

    /** Aksi UID di folder label. action: seen/unseen/star/unstar/archive/delete/spam */
    fun action(label: String, uids: List<Long>, action: String) {
        if (uids.isEmpty()) return
        connect()
        try {
            selectFirst(label)
            val set = uids.joinToString(",")
            when (action) {
                "seen" -> cmd("UID STORE $set +FLAGS (\\Seen)")
                "unseen" -> cmd("UID STORE $set -FLAGS (\\Seen)")
                "star" -> cmd("UID STORE $set +FLAGS (\\Flagged)")
                "unstar" -> cmd("UID STORE $set -FLAGS (\\Flagged)")
                "archive", "delete", "spam" -> {
                    val destLabel = when (action) {
                        "archive" -> "All Mail"; "delete" -> "Bin"; else -> "Spam"
                    }
                    var copied = false
                    for (dest in Folders.candidates(destLabel)) {
                        try { cmd("UID COPY $set ${q(dest)}"); copied = true; break }
                        catch (_: Exception) { }
                    }
                    if (!copied && action != "archive") throw Exception("Folder tujuan tidak ada")
                    cmd("UID STORE $set +FLAGS (\\Deleted)")
                    cmd("EXPUNGE")
                }
            }
        } finally { runCatching { cmd("LOGOUT") }; close() }
    }

    /** Cari ke server IMAP (pengirim/subjek/isi), bukan cuma cache lokal. */
    fun search(label: String, query: String, limit: Int = 50): List<Msg> {
        connect()
        try {
            selectFirst(label)
            val qq = q(query)
            val lines = cmd("UID SEARCH OR OR FROM $qq SUBJECT $qq TEXT $qq")
            val uids = lines.firstOrNull { it.startsWith("* SEARCH") }
                ?.removePrefix("* SEARCH")?.trim()?.split(Regex("\\s+"))
                ?.mapNotNull { it.toLongOrNull() } ?: emptyList()
            if (uids.isEmpty()) return emptyList()
            val set = uids.takeLast(limit).joinToString(",")
            val fl = cmd(
                "UID FETCH $set (UID FLAGS BODYSTRUCTURE " +
                    "BODY.PEEK[HEADER.FIELDS (FROM TO CC SUBJECT DATE)])"
            )
            return fl.filter { it.contains(" FETCH ") }
                .mapNotNull { parseMsg(it) }.newestFirst()
        } finally { runCatching { cmd("LOGOUT") }; close() }
    }

    /** Hitung email cocok pengirim/subjek saja (tanpa isi, tanpa FETCH):
     *  buat cek akun sudah dipakai registrasi layanan tertentu atau belum.
     *  Isi email sengaja tidak dihitung biar sebutan nama layanan di badan
     *  email lain tidak bikin akun dianggap sudah dipakai. */
    fun searchCount(label: String, query: String): Int {
        connect()
        try {
            selectFirst(label)
            val qq = q(query)
            val lines = cmd("UID SEARCH OR FROM $qq SUBJECT $qq")
            return lines.firstOrNull { it.startsWith("* SEARCH") }
                ?.removePrefix("* SEARCH")?.trim()?.split(Regex("\\s+"))
                ?.count { it.toLongOrNull() != null } ?: 0
        } finally { runCatching { cmd("LOGOUT") }; close() }
    }

    /** Lampiran email: ambil raw MIME lalu parse bagian filename. */
    fun fetchAttachments(label: String, uid: Long): List<Attachment> {
        connect()
        try {
            selectFirst(label)
            val lines = cmd("UID FETCH $uid (BODY.PEEK[])")
            val raw = lines.joinToString("\n")
            val out = mutableListOf<Attachment>()
            val nameRe = Regex("""filename\*?=(?:"([^"]+)"|([^;\r\n]+))""", RegexOption.IGNORE_CASE)
            var idx = 0
            while (true) {
                val m = nameRe.find(raw, idx) ?: break
                val name = decodeMime((m.groupValues[1].ifBlank { m.groupValues[2] }).trim())
                val headStart = raw.lastIndexOf("\n\n", m.range.first)
                    .let { if (it < 0) maxOf(0, m.range.first - 2000) else it }
                val head = raw.substring(headStart, m.range.last)
                val mime = Regex("""Content-Type:\s*([^;\s]+)""", RegexOption.IGNORE_CASE)
                    .findAll(head).lastOrNull()?.groupValues?.get(1) ?: "application/octet-stream"
                val blank = raw.indexOf("\n\n", m.range.last)
                if (blank < 0) break
                var data = raw.substring(blank + 2)
                val boundary = data.indexOf("\n--")
                if (boundary >= 0) data = data.substring(0, boundary)
                data = data.substringBefore("\n)").trim()
                val bytes = if (head.contains("base64", true)) {
                    runCatching {
                        Base64.decode(data.replace(Regex("\\s"), ""), Base64.DEFAULT)
                    }.getOrNull()
                } else data.toByteArray(Charsets.ISO_8859_1)
                if (bytes != null && bytes.isNotEmpty() && bytes.size < 25_000_000)
                    out.add(Attachment(name.ifBlank { "lampiran" }, mime, bytes))
                idx = m.range.last + 1
            }
            return out.distinctBy { it.name + it.bytes.size }
        } finally { runCatching { cmd("LOGOUT") }; close() }
    }

    fun fetchBody(label: String, uid: Long): String {
        connect()
        try {
            selectFirst(label)
            return fetchBodyLocked(uid)
        } finally { runCatching { cmd("LOGOUT") }; close() }
    }

    /** Isi email; koneksi harus sudah SELECT folder. */
    private fun fetchBodyLocked(uid: Long): String {
            val lines = cmd("UID FETCH $uid (BODY.PEEK[TEXT])")
            val raw = lines.joinToString("\n")
            val start = raw.indexOf("\n", raw.indexOf("{"))
            var body = if (start >= 0) raw.substring(start + 1) else raw
            body = body.removeSuffix(")").trim()
            val text = extractText(body)
            if (text.isNotBlank()) return text.take(20000)
            // TEXT kosong (mis. cache hasil restore, UID lama): ambil raw penuh
            val full = cmd("UID FETCH $uid (BODY.PEEK[])").joinToString("\n")
            val fStart = full.indexOf("\n", full.indexOf("{"))
            val fBody = (if (fStart >= 0) full.substring(fStart + 1) else full)
                .removeSuffix(")").trim()
            return extractText(fBody).take(20000)
    }

    /** Ambil teks terbaca dari MIME: text/plain dulu, lalu text/html
     *  dibersihkan, terakhir body apa adanya (base64/QP di-decode). */
    private fun extractText(body: String): String {
        for (type in listOf("text/plain", "text/html")) {
            var idx = body.indexOf("Content-Type: $type", ignoreCase = true)
            while (idx >= 0) {
                val rest = body.substring(idx)
                val blank = listOf(rest.indexOf("\r\n\r\n"), rest.indexOf("\n\n"))
                    .filter { it >= 0 }.minOrNull()
                if (blank != null) {
                    val headers = rest.substring(0, blank)
                    var part = rest.substring(blank).trim()
                    part = part.substringBefore("\n--").trim()
                        .removeSuffix(")").trim()
                    val decoded = decodeTransfer(part, headers)
                    // Sebagian pengirim (Meta) menaruh HTML mentah di
                    // part text/plain: bersihkan juga kalau kelihatan HTML.
                    val clean = if (type == "text/html" || looksHtml(decoded))
                        stripHtml(decoded) else decoded.trim()
                    if (clean.isNotBlank()) return clean
                }
                idx = body.indexOf("Content-Type: $type", idx + 1, ignoreCase = true)
            }
        }
        // Singlepart tanpa header MIME di TEXT: bisa base64 / QP mentah
        val compact = body.replace(Regex("\\s"), "")
        if (compact.length > 40 && compact.matches(Regex("[A-Za-z0-9+/=]+"))) {
            runCatching {
                val d = String(Base64.decode(compact, Base64.DEFAULT), Charsets.UTF_8)
                if (d.isNotBlank() && d.none { it == '\uFFFD' }) return d.trim()
            }
        }
        val qp = decodeQuotedPrintable(body).trim()
        return if (looksHtml(qp)) stripHtml(qp) else qp
    }

    private fun looksHtml(s: String): Boolean {
        val t = s.lowercase()
        return t.contains("<html") || t.contains("</style>") ||
            t.contains("<table") || t.contains("<body") ||
            Regex("<(div|span|td|tr|p)[ >]").containsMatchIn(t)
    }

    private fun decodeTransfer(part: String, headers: String): String {
        val charset = Regex("""charset="?([A-Za-z0-9._-]+)""", RegexOption.IGNORE_CASE)
            .find(headers)?.groupValues?.get(1)
            ?.let { runCatching { charset(it) }.getOrNull() } ?: Charsets.UTF_8
        return when {
            headers.contains("base64", true) -> runCatching {
                String(Base64.decode(part.replace(Regex("\\s"), ""), Base64.DEFAULT), charset)
            }.getOrDefault(part)
            headers.contains("quoted-printable", true) ->
                decodeQuotedPrintable(part, charset)
            else -> part
        }
    }

    private fun decodeQuotedPrintable(s: String, charset: java.nio.charset.Charset = Charsets.UTF_8): String {
        if (!s.contains('=')) return s
        val out = ByteArrayOutputStream()
        var i = 0
        val t = s.replace("=\r\n", "").replace("=\n", "")
        while (i < t.length) {
            if (t[i] == '=' && i + 2 < t.length &&
                t.substring(i + 1, i + 3).all { it in "0123456789ABCDEFabcdef" }) {
                out.write(t.substring(i + 1, i + 3).toInt(16)); i += 3
            } else {
                out.write(t[i].toString().toByteArray(charset)); i++
            }
        }
        return out.toString(charset.name())
    }

    private fun stripHtml(html: String): String = html
        .replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
        .replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(Regex("(?i)</(p|div|tr|li|h[1-6])>"), "\n")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ").replace("&amp;", "&")
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'")
        .replace(Regex("[ \t]+"), " ")
        .replace(Regex("\n{3,}"), "\n\n").trim()

    fun testLogin(): Boolean {
        connect()
        runCatching { cmd("LOGOUT") }
        return true
    }
}

fun decodeMime(s: String): String {
    // =?charset?B?...?= / =?charset?Q?...?=
    // Spasi/lipat baris di antara dua encoded-word berurutan bukan isi:
    // buang dulu, kalau tidak subjek jadi "G oogle" / "H arry".
    var joined = s
    val adjacent = Regex("""(\?=)[ \t]+(=\?)""")
    while (adjacent.containsMatchIn(joined)) joined = adjacent.replace(joined, "$1$2")
    return Regex("""=\?([^?]+)\?([BbQq])\?([^?]*)\?=""").replace(joined) { m ->
        val (cs, enc, data) = m.destructured
        runCatching {
            val bytes = if (enc.equals("B", true)) Base64.decode(data, Base64.DEFAULT)
            else {
                val out = mutableListOf<Byte>()
                var i = 0
                val d = data.replace('_', ' ')
                while (i < d.length) {
                    if (d[i] == '=' && i + 2 < d.length) {
                        out.add(d.substring(i + 1, i + 3).toInt(16).toByte()); i += 3
                    } else { out.add(d[i].code.toByte()); i++ }
                }
                out.toByteArray()
            }
            String(bytes, charset(cs))
        }.getOrDefault(data)
    }.replace("\"", "").trim()
}

/** Urutan list: tanggal header terbaru paling atas, UID penentu seri. */
fun List<Msg>.newestFirst(): List<Msg> =
    sortedWith(compareByDescending<Msg> { it.ts }.thenByDescending { it.uid })

/** Header Date RFC 822 -> epoch millis (0 bila tak terbaca). */
fun parseDateEpoch(d: String): Long {
    val clean = d.replace(Regex("""\([^)]*\)"""), " ")
        .replace(Regex("""\s+"""), " ").trim()
        .replace(" GMT", " +0000").replace(" UT", " +0000")
        .replace(" UTC", " +0000")
    val patterns = listOf(
        "EEE, dd MMM yyyy HH:mm:ss Z",
        "EEE, dd MMM yyyy HH:mm Z",
        "dd MMM yyyy HH:mm:ss Z",
        "dd MMM yyyy HH:mm Z",
    )
    for (pat in patterns) {
        runCatching {
            val f = java.text.SimpleDateFormat(pat, java.util.Locale.US)
            f.isLenient = true
            return f.parse(clean)?.time ?: 0L
        }
    }
    return 0L
}

/** Epoch -> "16 Dec 03:00" waktu Asia/Jakarta, biar urutan tampil lurus. */
fun shortDateEpoch(ts: Long): String {
    val f = java.text.SimpleDateFormat("dd MMM HH:mm", java.util.Locale.US)
    f.timeZone = java.util.TimeZone.getTimeZone("Asia/Jakarta")
    return f.format(java.util.Date(ts))
}

fun shortDate(d: String): String {
    // "Wed, 16 Dec 2026 03:00:00 +0700" -> "16 Dec 03:00"
    val m = Regex("""(\d{1,2}) (\w{3}) \d{4} (\d{2}:\d{2})""").find(d) ?: return d.take(16)
    return "${m.groupValues[1]} ${m.groupValues[2]} ${m.groupValues[3]}"
}

/** Kirim via SMTP SSL 465 AUTH LOGIN. */
fun smtpSend(acc: Account, to: String, subject: String, body: String,
             attachments: List<Attachment> = emptyList()) {
    val sock = SSLSocketFactory.getDefault().createSocket()
    sock.connect(java.net.InetSocketAddress(acc.smtpHost, 465), 15000)
    sock.soTimeout = 30000
    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
    val writer = OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8)
    fun readResp(): String {
        var line = reader.readLine() ?: throw Exception("SMTP putus")
        while (line.length > 3 && line[3] == '-') line = reader.readLine() ?: break
        return line
    }
    fun send(c: String, expect: String = "2"): String {
        writer.write(c + "\r\n"); writer.flush()
        val r = readResp()
        if (!r.startsWith(expect)) throw Exception(r.take(160))
        return r
    }
    readResp()
    send("EHLO emai.id")
    if (acc.refreshToken.isNotBlank()) {
        send("AUTH XOAUTH2 ${GoogleOAuth.xoauth2(acc)}")
    } else {
        send("AUTH LOGIN", "3")
        send(Base64.encodeToString(acc.email.toByteArray(), Base64.NO_WRAP), "3")
        send(Base64.encodeToString(acc.pass.replace(" ", "").toByteArray(), Base64.NO_WRAP))
    }
    send("MAIL FROM:<${acc.email}>")
    to.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        .forEach { send("RCPT TO:<$it>") }
    send("DATA", "3")
    val msg = buildString {
        append("From: ${acc.name} <${acc.email}>\r\n")
        append("To: $to\r\n")
        append("Subject: $subject\r\n")
        append("MIME-Version: 1.0\r\n")
        if (attachments.isEmpty()) {
            append("Content-Type: text/plain; charset=UTF-8\r\n\r\n")
            append(body.replace("\n", "\r\n"))
        } else {
            val boundary = "emai-" + System.currentTimeMillis()
            append("Content-Type: multipart/mixed; boundary=\"$boundary\"\r\n\r\n")
            append("--$boundary\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n")
            append(body.replace("\n", "\r\n") + "\r\n")
            attachments.forEach { a ->
                append("--$boundary\r\nContent-Type: ${a.mime}; name=\"${a.name}\"\r\n")
                append("Content-Disposition: attachment; filename=\"${a.name}\"\r\n")
                append("Content-Transfer-Encoding: base64\r\n\r\n")
                append(Base64.encodeToString(a.bytes, Base64.DEFAULT).replace("\n", "\r\n"))
                append("\r\n")
            }
            append("--$boundary--")
        }
        append("\r\n.\r\n")
    }
    writer.write(msg); writer.flush()
    val r = readResp()
    if (!r.startsWith("2")) throw Exception(r.take(160))
    runCatching { send("QUIT") }
    sock.close()
}
