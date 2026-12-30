package id.keuangansaya.app

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max

/**
 * Menyimpan pesan chat (WhatsApp, Telegram, email) dari notifikasi yang masuk,
 * hanya di HP ini, dan dihapus otomatis setelah beberapa hari.
 * Tidak pernah mengirim pesan dan tidak membaca isi aplikasi chat secara langsung.
 */
object Chats {
    val APPS = mapOf(
        "com.whatsapp" to "wa", "com.whatsapp.w4b" to "wa",
        "org.telegram.messenger" to "tg", "org.telegram.messenger.web" to "tg",
        "com.google.android.gm" to "mail", "com.samsung.android.email.provider" to "mail", "com.microsoft.office.outlook" to "mail",
    )
    private const val FILE = "chats.json"
    private val lock = Any()

    /** Untuk membuka chat aslinya dari Hidupku (hanya selama layanan hidup, tidak disimpan). */
    val intents = ConcurrentHashMap<String, PendingIntent>()

    private val HIDDEN = Regex("""(?i)^\s*(\d+\s+)?(pesan( baru)?|new messages?|message|konten (disembunyikan|tersembunyi)|contents? hidden|notifikasi( baru)?|new notification|notification)\s*$""")
    private val NOISE = Regex("""(?i)(panggilan (suara|video|tak terjawab)|missed (voice |video )?call|incoming (voice |video )?call|mencadangkan|backing up|whatsapp web|mencari pesan baru|checking for new messages|pesan ini (telah )?dihapus|this message was deleted)""")
    private val COUNT = Regex("""\s*\(\d+\s+(pesan|messages?)\)\s*$""", RegexOption.IGNORE_CASE)

    private fun clean(s: String?): String = (s ?: "").replace(Regex("[\u200e\u200f\u202a-\u202e]"), "").replace(COUNT, "").trim()

    fun on(ctx: Context) = Reminders.prefs(ctx).getBoolean("chatOn", false)

    /** Dipanggil untuk setiap notifikasi dari aplikasi chat. */
    fun handle(ctx: Context, sbn: StatusBarNotification, app: String) {
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        if (n.category == Notification.CATEGORY_CALL || n.category == Notification.CATEGORY_PROGRESS ||
            n.category == Notification.CATEGORY_SERVICE || n.category == Notification.CATEGORY_MISSED_CALL) return
        val ex = n.extras
        val pkg = sbn.packageName
        val title = clean(ex.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        val text = clean((ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString())
        if (NOISE.containsMatchIn(text) && text.length < 80) return
        val other = sbn.user != Process.myUserHandle()

        val out = ArrayList<JSONObject>()
        var chat = ""
        var group = false
        val style = try { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n) } catch (e: Exception) { null }
        if (app != "mail" && style != null && style.messages.isNotEmpty()) {
            group = style.isGroupConversation
            chat = clean(style.conversationTitle?.toString())
                .ifBlank { clean(ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()) }
                .ifBlank { title }
            val meName = clean(style.user.name?.toString())
            for (m in style.messages) {
                val t = clean(m.text?.toString())
                if (t.isBlank() || HIDDEN.matches(t) || NOISE.containsMatchIn(t) && t.length < 80) continue
                val pn = clean(m.person?.name?.toString())
                val from = if (m.person == null || (meName.isNotEmpty() && pn == meName)) "me" else pn.ifBlank { chat }
                out.add(msg(app, pkg, chat, group, from, t, if (m.timestamp > 0) m.timestamp else sbn.postTime))
            }
        } else if (text.isNotBlank() && !HIDDEN.matches(text)) {
            if (app == "mail") {
                chat = "Email"
                val acct = clean(ex.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString())
                out.add(msg(app, pkg, chat, false, title.ifBlank { acct.ifBlank { "Email" } }, text, sbn.postTime))
            } else {
                var c = title; var f = title
                val at = Regex("""^(.+?) @ (.+)$""").find(title)
                val col = Regex("""^(.+?): (.+)$""").find(title)
                if (at != null) { f = at.groupValues[1]; c = at.groupValues[2]; group = true }
                else if (col != null) { c = col.groupValues[1]; f = col.groupValues[2]; group = true }
                chat = clean(c)
                if (chat.isNotBlank()) out.add(msg(app, pkg, chat, group, clean(f), text, sbn.postTime))
            }
        }

        // Catatan untuk "Tes WhatsApp": hanya waktu, asal profil, dan apakah isinya terbaca. Isi pesan tidak disimpan di sini.
        Reminders.prefs(ctx).edit()
            .putLong("dg_${app}_ts", System.currentTimeMillis())
            .putBoolean("dg_${app}_other", other)
            .putBoolean("dg_${app}_hid", out.isEmpty())
            .putInt("dg_${app}_n", Reminders.prefs(ctx).getInt("dg_${app}_n", 0) + 1)
            .apply()

        if (!on(ctx) || out.isEmpty() || chat.isBlank()) return
        n.contentIntent?.let { intents["$app:$chat"] = it }
        if (add(ctx, out) > 0) MainActivity.refresh()
    }

    private fun msg(app: String, pkg: String, chat: String, group: Boolean, from: String, text: String, ts: Long): JSONObject =
        JSONObject()
            .put("id", "$app:${(chat + "|" + from + "|" + text).hashCode()}:${ts / 1000}")
            .put("app", app).put("pkg", pkg).put("chat", chat.take(80)).put("group", group)
            .put("from", from.take(60)).put("text", text.take(1500)).put("ts", ts)

    private fun sig(x: JSONObject) = x.optString("app") + "|" + x.optString("chat") + "|" + x.optString("from") + "|" + x.optString("text")

    fun all(ctx: Context): JSONArray = try { JSONArray(Store.read(ctx, FILE)) } catch (e: Exception) { JSONArray() }

    /** Menambah pesan baru, membuang yang kedaluwarsa. Mengembalikan jumlah pesan yang benar-benar baru. */
    fun add(ctx: Context, list: List<JSONObject>): Int {
        synchronized(lock) {
            val arr = all(ctx)
            val days = Reminders.prefs(ctx).getInt("chatDays", 7).coerceIn(1, 30)
            val cut = System.currentTimeMillis() - days * 86_400_000L
            val ids = HashSet<String>()
            val recent = HashMap<String, Long>()
            val keep = ArrayList<JSONObject>()
            for (i in 0 until arr.length()) {
                val x = arr.optJSONObject(i) ?: continue
                if (x.optLong("ts") < cut) continue
                keep.add(x); ids.add(x.optString("id")); recent[sig(x)] = max(recent[sig(x)] ?: 0L, x.optLong("ts"))
            }
            var added = 0
            for (m in list) {
                if (m.optString("id") in ids) continue
                val s = sig(m)
                val prev = recent[s]
                if (prev != null && abs(prev - m.optLong("ts")) < 10 * 60_000) continue
                keep.add(m); ids.add(m.optString("id")); recent[s] = m.optLong("ts"); added++
            }
            if (added == 0 && keep.size == arr.length()) return 0
            keep.sortBy { it.optLong("ts") }
            val from = max(0, keep.size - 2500)
            Store.write(ctx, JSONArray(keep.subList(from, keep.size)).toString(), FILE)
            return added
        }
    }

    /** Hapus semua pesan, atau hanya satu chat ("wa:Nama chat"). */
    fun clear(ctx: Context, key: String?) {
        synchronized(lock) {
            if (key.isNullOrEmpty()) { Store.write(ctx, "[]", FILE); intents.clear(); return }
            val arr = all(ctx); val out = JSONArray()
            for (i in 0 until arr.length()) {
                val x = arr.optJSONObject(i) ?: continue
                if (x.optString("app") + ":" + x.optString("chat") != key) out.put(x)
            }
            Store.write(ctx, out.toString(), FILE)
        }
    }

    fun diag(ctx: Context): String {
        val p = Reminders.prefs(ctx); val o = JSONObject()
        for (a in listOf("wa", "tg", "mail")) o.put(a, JSONObject()
            .put("ts", p.getLong("dg_${a}_ts", 0)).put("other", p.getBoolean("dg_${a}_other", false))
            .put("hid", p.getBoolean("dg_${a}_hid", false)).put("n", p.getInt("dg_${a}_n", 0)))
        return o.toString()
    }

    private fun keyOf(sbn: StatusBarNotification, app: String): String? {
        if (app == "mail") return null
        val n = sbn.notification ?: return null
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val ex = n.extras
        val title = clean(ex.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        val style = try { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n) } catch (e: Exception) { null }
        val chat = if (style != null && style.messages.isNotEmpty())
            clean(style.conversationTitle?.toString()).ifBlank { clean(ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()) }.ifBlank { title }
        else {
            val at = Regex("""^(.+?) @ (.+)$""").find(title); val col = Regex("""^(.+?): (.+)$""").find(title)
            clean(at?.groupValues?.get(2) ?: col?.groupValues?.get(1) ?: title)
        }
        return if (chat.isBlank()) null else "$app:$chat"
    }

    /** reason 1 = diketuk, 8/9 = dibatalkan aplikasinya (chat dibuka atau dibaca di perangkat lain). Usap biasa (2) tidak dihitung. */
    fun removed(ctx: Context, sbn: StatusBarNotification, app: String, reason: Int) {
        if (!on(ctx) || reason !in setOf(1, 8, 9)) return
        val k = keyOf(sbn, app) ?: return
        val p = Reminders.prefs(ctx)
        val o = try { JSONObject(p.getString("chatRead", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }
        o.put(k, System.currentTimeMillis())
        if (o.length() > 300) { val ks = o.keys().asSequence().sortedBy { o.optLong(it) }.take(o.length() - 300).toList(); ks.forEach { o.remove(it) } }
        p.edit().putString("chatRead", o.toString()).apply()
        MainActivity.refresh()
    }

    fun readMap(ctx: Context): String = Reminders.prefs(ctx).getString("chatRead", "{}") ?: "{}"

    // ---------- "perlu dibalas" (aturannya sama dengan pendingReply() di index.html) ----------
    private val Q = Regex("""(?i)\?|^(apa|apakah|kapan|dimana|di mana|gimana|bagaimana|kenapa|siapa|berapa|bisa|boleh|jadi|udah|sudah)\b|\b(bisa (ga|gak|nggak|ngga|tidak)|kah)\b""")
    private val REQ = Regex("""(?i)\b(tolong|minta|mohon|bantu|kirimin|kirimkan|transfer|tf|bayar|kabari|kabarin|konfirmasi|share)\b""")
    private val INV = Regex("""(?i)\b(ayo|yuk|kuy|ikut|dateng|datang|kumpul|ketemu|meet|rapat|main)\b""")

    /** Nama chat yang ada pesan menunggu balasanmu (48 jam terakhir). */
    fun pending(ctx: Context, items: JSONArray): List<String> {
        if (!on(ctx)) return emptyList()
        var st = JSONObject()
        for (i in 0 until items.length()) { val o = items.optJSONObject(i) ?: continue; if (o.optString("id") == "settings") st = o }
        val names = st.optString("meNames").split(",").map { it.trim() }.filter { it.length >= 2 }
        val me = if (names.isEmpty()) null else Regex("(?i)(^|[^a-z])@?(" + names.joinToString("|") { Regex.escape(it) } + ")([^a-z]|$)")
        val replied = st.optJSONObject("replied") ?: JSONObject()
        val read = try { JSONObject(readMap(ctx)) } catch (e: Exception) { JSONObject() }
        val mute = HashSet<String>().apply { st.optJSONArray("chatMute")?.let { a -> for (i in 0 until a.length()) add(a.optString(i)) } }
        val lim = System.currentTimeMillis() - 48 * 3_600_000L
        val by = LinkedHashMap<String, MutableList<JSONObject>>()
        val arr = all(ctx)
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            if (m.optString("app") == "mail") continue
            val k = m.optString("app") + ":" + m.optString("chat")
            if (k in mute) continue
            by.getOrPut(k) { ArrayList() }.add(m)
        }
        val out = ArrayList<Pair<Long, String>>()
        for ((k, ms) in by) {
            ms.sortBy { it.optLong("ts") }
            var base = replied.optLong(k, 0)
            for (m in ms) if (m.optString("from") == "me") base = max(base, m.optLong("ts"))
            val group = ms.any { it.optBoolean("group") }
            val q = ms.lastOrNull { m ->
                val t = m.optString("text")
                m.optLong("ts") > base && m.optLong("ts") > lim && m.optString("from") != "me" &&
                    (!group || me?.containsMatchIn(t) == true) && (Q.containsMatchIn(t) || REQ.containsMatchIn(t) || INV.containsMatchIn(t))
            } ?: continue
            if (read.optLong(k, 0) >= q.optLong("ts")) continue // sudah dibuka di WhatsApp
            out.add(q.optLong("ts") to ms.first().optString("chat"))
        }
        return out.sortedByDescending { it.first }.map { it.second }
    }

    fun briefLine(ctx: Context, items: JSONArray): String {
        val p = try { pending(ctx, items) } catch (e: Exception) { emptyList() }
        if (p.isEmpty()) return ""
        return "Chat perlu dibalas: " + p.take(3).joinToString(", ") + (if (p.size > 3) " +${p.size - 3}" else "")
    }
}
