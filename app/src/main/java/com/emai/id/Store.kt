package com.emai.id

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

object Store {
    private fun prefs(ctx: Context, name: String) =
        ctx.getSharedPreferences(name, Context.MODE_PRIVATE)

    /** Email duplikat didedupe (Bos): satu email satu akun,
     *  yang dipertahankan yang sesinya paling lengkap
     *  (refresh token > password), urutan pertama tetap. */
    fun dedupe(list: List<Account>): MutableList<Account> {
        val best = LinkedHashMap<String, Account>()
        for (a in list) {
            val key = a.email.trim().lowercase()
            if (key.isBlank()) continue
            val cur = best[key]
            fun score(x: Account) =
                (if (x.refreshToken.isNotBlank()) 2 else 0) +
                (if (x.pass.isNotBlank()) 1 else 0)
            if (cur == null || score(a) > score(cur)) best[key] = a
        }
        return best.values.toMutableList()
    }

    fun loadAccounts(ctx: Context): MutableList<Account> {
        val raw = prefs(ctx, "emai_accounts").getString("list", "[]") ?: "[]"
        val arr = JSONArray(raw)
        val all = MutableList(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Account(
                id = o.optString("id"),
                name = o.optString("name"),
                email = o.optString("email"),
                pass = o.optString("pass"),
                imapHost = o.optString("imap", "imap.gmail.com"),
                smtpHost = o.optString("smtp", "smtp.gmail.com"),
                notif = o.optBoolean("notif", true),
                refreshToken = o.optString("refreshToken"),
            )
        }
        val clean = dedupe(all)
        if (clean.size != all.size) {
            // Bersihkan duplikat lama sekalian, akun aktif yang
            // kena dedupe dipindah ke akun yang dipertahankan.
            val active = all.firstOrNull { it.id == activeId(ctx) }
            saveAccounts(ctx, clean)
            if (active != null && clean.none { it.id == active.id })
                clean.firstOrNull {
                    it.email.equals(active.email, true)
                }?.let { setActiveId(ctx, it.id) }
        }
        return clean
    }

    fun saveAccounts(ctx: Context, list: List<Account>) {
        val arr = JSONArray()
        dedupe(list).forEach { a ->
            arr.put(JSONObject().apply {
                put("id", a.id); put("name", a.name); put("email", a.email)
                put("pass", a.pass); put("imap", a.imapHost); put("smtp", a.smtpHost)
                put("notif", a.notif); put("refreshToken", a.refreshToken)
            })
        }
        prefs(ctx, "emai_accounts").edit().putString("list", arr.toString()).apply()
    }

    fun activeId(ctx: Context): String =
        prefs(ctx, "emai_settings").getString("active", "") ?: ""

    fun setActiveId(ctx: Context, id: String) =
        prefs(ctx, "emai_settings").edit().putString("active", id).apply()

    fun setting(ctx: Context, key: String, def: Boolean): Boolean =
        prefs(ctx, "emai_settings").getBoolean(key, def)

    fun setSetting(ctx: Context, key: String, v: Boolean) =
        prefs(ctx, "emai_settings").edit().putBoolean(key, v).apply()

    /** Tanda manual "akun ini sudah dipakai registrasi layanan X":
     *  kunci "accId|layanan" (layanan huruf kecil). Disimpan sebagai
     *  string JSON biar ikut backup format muse-multi. */
    fun usedMarks(ctx: Context): Set<String> = runCatching {
        val arr = JSONArray(prefs(ctx, "emai_settings")
            .getString("used_marks", "[]") ?: "[]")
        List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }.toSet()
    }.getOrDefault(emptySet())

    fun setUsedMark(ctx: Context, key: String, on: Boolean): Set<String> {
        val next = if (on) usedMarks(ctx) + key else usedMarks(ctx) - key
        prefs(ctx, "emai_settings").edit()
            .putString("used_marks", JSONArray(next.toList()).toString()).apply()
        return next
    }


    fun cacheMsgs(ctx: Context, accId: String, folder: String, msgs: List<Msg>) {
        val arr = JSONArray()
        msgs.forEach { m ->
            arr.put(JSONObject().apply {
                put("uid", m.uid); put("from", m.from); put("subject", m.subject)
                put("date", m.date); put("seen", m.seen); put("starred", m.starred)
                put("to", m.to); put("cc", m.cc); put("att", m.hasAttach); put("ts", m.ts)
            })
        }
        prefs(ctx, "emai_cache").edit().putString("$accId|$folder", arr.toString()).apply()
    }

    // Draft tulis email kesimpan otomatis
    fun saveDraft(ctx: Context, to: String, subj: String, body: String) {
        prefs(ctx, "emai_settings").edit()
            .putString("draft_to", to).putString("draft_subj", subj)
            .putString("draft_body", body).apply()
    }
    fun loadDraft(ctx: Context): Triple<String, String, String> {
        val p = prefs(ctx, "emai_settings")
        return Triple(p.getString("draft_to", "") ?: "",
            p.getString("draft_subj", "") ?: "", p.getString("draft_body", "") ?: "")
    }
    fun clearDraft(ctx: Context) = saveDraft(ctx, "", "", "")

    fun cachedMsgs(ctx: Context, accId: String, folder: String): List<Msg> {
        val raw = prefs(ctx, "emai_cache").getString("$accId|$folder", null) ?: return emptyList()
        val arr = JSONArray(raw)
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Msg(o.optLong("uid"), o.optString("from"), o.optString("subject"),
                o.optString("date"), o.optBoolean("seen"), o.optBoolean("starred"),
                o.optString("to"), o.optString("cc"), o.optBoolean("att"), o.optLong("ts"))
        }
    }
}

/** Backup/restore semua akun+sesi, format muse-multi seperti Youai. */
object Backup {
    // Lengkap: akun (password aplikasi + refresh token OAuth), pengaturan
    // (tema/notifikasi/draft), cache pesan, penanda notifikasi.
    private val PREF_FILES =
        listOf("emai_accounts", "emai_settings", "emai_cache", "emai_notif")

    /** Isi backup format muse-multi (kompatibel Youai). Sensitif, jangan log. */
    fun buildJson(ctx: Context, accountIds: Set<String>? = null): String {
        val root = JSONObject()
        root.put("app", "muse-multi")
        root.put("backupVersion", 1)
        root.put("emaiVersion", "0.1.1")
        val prefsJson = JSONObject()
        PREF_FILES.forEach { name ->
            val entries = JSONObject()
            ctx.getSharedPreferences(name, Context.MODE_PRIVATE).all.forEach { (k, v) ->
                if (accountIds != null && name == "emai_cache" &&
                    accountIds.none { k.startsWith("$it|") }) return@forEach
                val e = JSONObject()
                when (v) {
                    is String -> {
                        var value = v
                        if (accountIds != null && name == "emai_accounts" && k == "list") {
                            val arr = JSONArray(v); val filtered = JSONArray()
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                if (o.optString("id") in accountIds) filtered.put(o)
                            }
                            value = filtered.toString()
                        }
                        e.put("type", "string"); e.put("value", value)
                    }
                    is Boolean -> { e.put("type", "boolean"); e.put("value", v) }
                    is Int -> { e.put("type", "int"); e.put("value", v) }
                    is Long -> { e.put("type", "long"); e.put("value", v) }
                    else -> return@forEach
                }
                entries.put(k, e)
            }
            prefsJson.put(name, entries)
        }
        root.put("prefs", prefsJson)
        return root.toString(2)
    }

    fun exportTo(ctx: Context, uri: Uri, accountIds: Set<String>? = null): Boolean =
        runCatching {
        ctx.contentResolver.openOutputStream(uri, "wt")?.use {
            it.write(buildJson(ctx, accountIds).toByteArray(Charsets.UTF_8))
        } ?: return false
        true
    }.getOrDefault(false)

    fun importFrom(ctx: Context, uri: Uri): Boolean {
        val text = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            }
        }.getOrNull() ?: return false
        return importFromText(ctx, text)
    }

    /** Daftar akun di dalam file backup (id, nama, email) buat pilihan restore. */
    fun accountsIn(text: String): List<Triple<String, String, String>> = runCatching {
        val list = JSONObject(text).getJSONObject("prefs")
            .getJSONObject("emai_accounts").getJSONObject("list").getString("value")
        val arr = JSONArray(list)
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Triple(o.optString("id"), o.optString("name"), o.optString("email"))
        }
    }.getOrDefault(emptyList())

    /** Restore: akun+sesi kembali, langsung masuk tanpa login ulang.
     *  accountIds null = semua (timpa total); terisi = gabung akun pilihan saja. */
    fun importFromText(
        ctx: Context, text: String, accountIds: Set<String>? = null,
    ): Boolean = runCatching {
        if (accountIds != null) return@runCatching importSelected(ctx, text, accountIds)
        val root = JSONObject(text)
        if (root.optString("app") != "muse-multi") return false
        val prefsJson = root.optJSONObject("prefs") ?: return false
        PREF_FILES.forEach { name ->
            val entries = prefsJson.optJSONObject(name) ?: return@forEach
            val editor = ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
            editor.clear()
            entries.keys().forEach { k ->
                val e = entries.optJSONObject(k) ?: return@forEach
                when (e.optString("type")) {
                    "string" -> editor.putString(k, e.optString("value"))
                    "boolean" -> editor.putBoolean(k, e.optBoolean("value"))
                    "int" -> editor.putInt(k, e.optInt("value"))
                    "long" -> editor.putLong(k, e.optLong("value"))
                }
            }
            if (!editor.commit()) return false
        }
        true
    }.getOrDefault(false)

    private fun importSelected(ctx: Context, text: String, ids: Set<String>): Boolean {
        val root = JSONObject(text)
        if (root.optString("app") != "muse-multi") return false
        val prefsJson = root.optJSONObject("prefs") ?: return false
        // Akun: gabung, akun pilihan dari backup menggantikan yang sama id-nya
        val backupList = prefsJson.optJSONObject("emai_accounts")
            ?.optJSONObject("list")?.optString("value") ?: "[]"
        val backupArr = JSONArray(backupList)
        val merged = Store.loadAccounts(ctx).filter { it.id !in ids }.toMutableList()
        for (i in 0 until backupArr.length()) {
            val o = backupArr.getJSONObject(i)
            if (o.optString("id") in ids) merged.add(
                Account(o.optString("id"), o.optString("name"), o.optString("email"),
                    o.optString("pass"), o.optString("imap", "imap.gmail.com"),
                    o.optString("smtp", "smtp.gmail.com"), o.optBoolean("notif", true),
                    o.optString("refreshToken")))
        }
        Store.saveAccounts(ctx, merged)
        // Cache pesan akun pilihan saja
        prefsJson.optJSONObject("emai_cache")?.let { cache ->
            val editor = ctx.getSharedPreferences("emai_cache", Context.MODE_PRIVATE).edit()
            cache.keys().forEach { k ->
                if (ids.any { k.startsWith("$it|") }) {
                    val e = cache.getJSONObject(k)
                    if (e.optString("type") == "string")
                        editor.putString(k, e.optString("value"))
                }
            }
            editor.apply()
        }
        // Akun hasil restore langsung jadi aktif biar inbox-nya kebuka
        val restored = merged.firstOrNull { it.id in ids } ?: merged.firstOrNull()
        if (restored != null) Store.setActiveId(ctx, restored.id)
        return true
    }
}
