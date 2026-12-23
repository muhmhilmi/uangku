package id.keuangansaya.app

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Waktu layar per kategori aplikasi (data bawaan Android, dibaca di HP, tanpa internet). */
object Usage {
    private val CHAT = setOf("com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "jp.naver.line.android", "com.facebook.orca", "com.discord", "com.samsung.android.messaging", "com.google.android.apps.messaging")
    private val SOCIAL = setOf("com.instagram.android", "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.twitter.android", "com.facebook.katana", "com.reddit.frontpage", "com.pinterest", "com.snapchat.android", "com.instagram.barcelona", "com.linkedin.android")
    private val FUN = setOf("com.google.android.youtube", "com.netflix.mediaclient", "com.spotify.music", "com.disney.disneyplus", "com.vidio.android", "com.amazon.avod.thirdpartyclient", "id.co.vidio", "com.iflix.play", "tv.wetv.v")
    private val WORK = setOf("com.google.android.gm", "com.google.android.apps.docs", "com.google.android.apps.docs.editors.docs", "com.google.android.apps.docs.editors.sheets", "com.google.android.apps.docs.editors.slides",
        "com.microsoft.office.word", "com.microsoft.office.excel", "com.microsoft.office.powerpoint", "com.microsoft.office.outlook", "com.microsoft.teams", "notion.id", "com.google.android.calendar", "us.zoom.videomeetings",
        "com.google.android.apps.meetings", "com.google.android.keep", "com.samsung.android.app.notes", "com.google.android.apps.classroom", "com.duolingo", "com.anthropic.claude", "com.openai.chatgpt", "com.quizlet.quizletandroid")

    fun granted(ctx: Context): Boolean = try {
        val ops = ctx.getSystemService(AppOpsManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        else ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    } catch (e: Exception) { false }

    private fun cat(ctx: Context, pkg: String): String {
        if (pkg in CHAT) return "chat"
        if (pkg in SOCIAL) return "sosial"
        if (pkg in FUN) return "hiburan"
        if (pkg in WORK) return "produktif"
        if (Regex("(bca|bri|bni|mandiri|bsi|jago|gojek|ovo|dana|shopeepay|livin|brimo|bank|wallet)").containsMatchIn(pkg)) return "keuangan"
        return try {
            when (ctx.packageManager.getApplicationInfo(pkg, 0).category) {
                ApplicationInfo.CATEGORY_GAME -> "game"
                ApplicationInfo.CATEGORY_SOCIAL -> "sosial"
                ApplicationInfo.CATEGORY_VIDEO, ApplicationInfo.CATEGORY_AUDIO -> "hiburan"
                ApplicationInfo.CATEGORY_PRODUCTIVITY -> "produktif"
                ApplicationInfo.CATEGORY_NEWS -> "berita"
                else -> "lain"
            }
        } catch (e: Exception) { "lain" }
    }

    /** Ringkasan per hari selama [days] hari terakhir, plus aplikasi teratas. */
    fun json(ctx: Context, days: Int): String {
        if (!granted(ctx)) return "null"
        val usm = ctx.getSystemService(UsageStatsManager::class.java) ?: return "null"
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now()
        val start = today.minusDays((days - 1).toLong()).atStartOfDay(zone).toInstant().toEpochMilli()
        val now = System.currentTimeMillis()
        val pm = ctx.packageManager
        val launch = HashMap<String, Boolean>()
        fun ok(p: String) = launch.getOrPut(p) { p != ctx.packageName && pm.getLaunchIntentForPackage(p) != null }
        val perDay = HashMap<String, HashMap<String, Long>>() // tanggal -> pkg -> ms
        fun add(p: String, a: Long, b: Long) {
            if (b <= a || !ok(p)) return
            var s = a
            while (s < b) {
                val d = Instant.ofEpochMilli(s).atZone(zone).toLocalDate()
                val dEnd = d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                val e = minOf(b, dEnd)
                val m = perDay.getOrPut(d.toString()) { HashMap() }
                m[p] = (m[p] ?: 0L) + (e - s)
                s = e
            }
        }
        val open = HashMap<String, Long>()
        try {
            val ev = usm.queryEvents(start, now)
            val e = UsageEvents.Event()
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                when (e.eventType) {
                    1 -> open[e.packageName] = e.timeStamp // ACTIVITY_RESUMED
                    2 -> open.remove(e.packageName)?.let { s -> add(e.packageName, s, minOf(e.timeStamp, s + 4 * 3_600_000L)) } // ACTIVITY_PAUSED
                    16 -> { for ((p, s) in open) add(p, s, minOf(e.timeStamp, s + 4 * 3_600_000L)); open.clear() } // layar mati
                }
            }
            for ((p, s) in open) add(p, s, minOf(now, s + 4 * 3_600_000L))
        } catch (e: Exception) { return "null" }

        val cats = HashMap<String, String>()
        val outDays = JSONObject()
        val appTot = HashMap<String, Long>()
        for ((d, m) in perDay) {
            val c = JSONObject(); var tot = 0L
            for ((p, ms) in m) {
                val min = ms / 60_000
                if (min <= 0) continue
                val k = cats.getOrPut(p) { cat(ctx, p) }
                c.put(k, c.optLong(k) + min); tot += min
                if (d >= today.minusDays(6).toString()) appTot[p] = (appTot[p] ?: 0L) + min
            }
            outDays.put(d, JSONObject().put("total", tot).put("cats", c))
        }
        val apps = JSONArray()
        for ((p, min) in appTot.entries.sortedByDescending { it.value }.take(12)) {
            val label = try { pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString() } catch (e: Exception) { p }
            apps.put(JSONObject().put("pkg", p).put("label", label).put("cat", cats[p] ?: "lain").put("min", min))
        }
        return JSONObject().put("days", outDays).put("apps", apps).toString()
    }
}
