package com.emai.id

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

object Store {
    private fun prefs(ctx: Context, name: String) =
        ctx.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun loadAccounts(ctx: Context): MutableList<Account> {
        val raw = prefs(ctx, "emai_accounts").getString("list", "[]") ?: "[]"
        val arr = JSONArray(raw)
        return MutableList(arr.length()) { i ->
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
    }

    fun saveAccounts(ctx: Context, list: List<Account>) {
        val arr = JSONArray()
        list.forEach { a ->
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


    fun cacheMsgs(ctx: Context, accId: String, folder: String, msgs: List<Msg>) {
        val arr = JSONArray()
        msgs.forEach { m ->
            arr.put(JSONObject().apply {
                put("uid", m.uid); put("from", m.from); put("subject", m.subject)
                put("date", m.date); put("seen", m.seen); put("starred", m.starred)
                put("to", m.to); put("cc", m.cc); put("att", m.hasAttach)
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
                o.optString("to"), o.optString("cc"), o.optBoolean("att"))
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
    fun buildJson(ctx: Context): String {
        val root = JSONObject()
        root.put("app", "muse-multi")
        root.put("backupVersion", 1)
        root.put("emaiVersion", "0.1.1")
        val prefsJson = JSONObject()
        PREF_FILES.forEach { name ->
            val entries = JSONObject()
            ctx.getSharedPreferences(name, Context.MODE_PRIVATE).all.forEach { (k, v) ->
                val e = JSONObject()
                when (v) {
                    is String -> { e.put("type", "string"); e.put("value", v) }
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

    fun exportTo(ctx: Context, uri: Uri): Boolean = runCatching {
        ctx.contentResolver.openOutputStream(uri, "wt")?.use {
            it.write(buildJson(ctx).toByteArray(Charsets.UTF_8))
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

    /** Restore: semua akun+sesi kembali, langsung masuk tanpa login ulang. */
    fun importFromText(ctx: Context, text: String): Boolean = runCatching {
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
}
