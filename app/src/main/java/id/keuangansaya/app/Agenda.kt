package id.keuangansaya.app

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Agenda & tugas: aturan pengulangan (sama dengan occursOn() di JS),
 * pengingat tepat waktu lewat satu alarm "berikutnya", dan tandai selesai dari notifikasi.
 */
object Agenda {
    data class Item(
        val key: String, val id: String, val title: String, val date: LocalDate,
        val time: LocalTime?, val end: LocalTime?, val remind: Int, val cost: Double, val loc: String, val src: String,
    )

    data class Rem(val at: Long, val key: String, val title: String, val text: String, val taskId: String?)

    private const val CODE = 104

    fun parseDate(s: String?): LocalDate? = try { if (s.isNullOrBlank()) null else LocalDate.parse(s) } catch (e: Exception) { null }
    fun parseTime(s: String?): LocalTime? = try { if (s.isNullOrBlank()) null else LocalTime.parse(s) } catch (e: Exception) { null }
    fun fmtT(t: LocalTime) = String.format("%02d.%02d", t.hour, t.minute)

    fun occursOn(e: JSONObject, d: LocalDate): Boolean {
        val start = parseDate(e.optString("date")) ?: return false
        if (d.isBefore(start)) return false
        parseDate(e.optString("until"))?.let { if (d.isAfter(it)) return false }
        val skip = e.optJSONArray("skip")
        if (skip != null) for (i in 0 until skip.length()) if (skip.optString(i) == d.toString()) return false
        return when (e.optString("rep", "none")) {
            "daily" -> true
            "weekdays" -> d.dayOfWeek.value in 1..5
            "weekly" -> d.dayOfWeek == start.dayOfWeek
            "monthly" -> d.dayOfMonth == minOf(start.dayOfMonth, YearMonth.from(d).lengthOfMonth())
            "wdays" -> e.optJSONArray("wd")?.let { a -> (0 until a.length()).any { a.optInt(it) == d.dayOfWeek.value % 7 } } ?: false
            "yearly" -> d.monthValue == start.monthValue && d.dayOfMonth == minOf(start.dayOfMonth, YearMonth.from(d).lengthOfMonth())
            else -> d == start
        }
    }

    private fun num(o: JSONObject, k: String): Double = when (val v = o.opt(k)) {
        is Number -> v.toDouble(); is String -> v.toDoubleOrNull() ?: 0.0; else -> 0.0
    }

    fun eventsOn(ctx: Context?, items: JSONArray, d: LocalDate): List<Item> {
        val out = ArrayList<Item>()
        for (i in 0 until items.length()) {
            val e = items.optJSONObject(i) ?: continue
            if (e.optString("k") != "ev" || !occursOn(e, d)) continue
            val allDay = e.optBoolean("allDay")
            out.add(Item(
                "ev:${e.optString("id")}:$d", e.optString("id"), e.optString("title"), d,
                if (allDay) null else parseTime(e.optString("time")), if (allDay) null else parseTime(e.optString("end")),
                num(e, "remind").toInt().let { if (e.has("remind")) it else -1 }, num(e, "cost"), e.optString("loc"), "app",
            ))
        }
        if (ctx != null && Cal.enabled(ctx)) out.addAll(Cal.items(ctx, d, d))
        out.sortWith(compareBy<Item>({ it.time ?: LocalTime.MIN }, { it.title }))
        return out
    }

    fun tasksDue(items: JSONArray, d: LocalDate): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        for (i in 0 until items.length()) {
            val t = items.optJSONObject(i) ?: continue
            if (t.optString("k") == "td" && !t.optBoolean("done") && t.optString("due") == d.toString()) out.add(t)
        }
        return out.sortedBy { it.optString("time").ifBlank { "99" } }
    }

    fun overdue(items: JSONArray, today: LocalDate): Int {
        var n = 0
        for (i in 0 until items.length()) {
            val t = items.optJSONObject(i) ?: continue
            val due = parseDate(t.optString("due")) ?: continue
            if (t.optString("k") == "td" && !t.optBoolean("done") && due.isBefore(today)) n++
        }
        return n
    }

    fun plannedCost(items: JSONArray, d: LocalDate): Double {
        var s = 0.0
        for (i in 0 until items.length()) {
            val e = items.optJSONObject(i) ?: continue
            if (e.optString("k") == "ev" && num(e, "cost") > 0 && occursOn(e, d)) s += num(e, "cost")
        }
        return s
    }

    fun line(it: Item) = (it.time?.let { t -> fmtT(t) + " " } ?: "") + it.title

    // ---------- pengingat ----------
    private fun upcoming(ctx: Context, items: JSONArray, from: LocalDateTime, days: Int): List<Rem> {
        if (!Reminders.prefs(ctx).getBoolean("agendaOn", true)) return emptyList()
        val zone = ZoneId.systemDefault()
        val out = ArrayList<Rem>()
        for (k in 0..days) {
            val d = from.toLocalDate().plusDays(k.toLong())
            for (it in eventsOn(null, items, d)) {
                if (it.remind < 0) continue
                val at: LocalDateTime = when {
                    it.time != null -> d.atTime(it.time).minusMinutes(it.remind.toLong())
                    it.remind >= 1440 -> d.minusDays(1).atTime(19, 0)
                    else -> continue
                }
                val text = when {
                    it.time == null -> "Besok, sepanjang hari"
                    it.remind == 0 -> "Dimulai sekarang"
                    it.remind >= 1440 -> "Besok jam ${fmtT(it.time)}"
                    it.remind >= 60 -> "Mulai ${it.remind / 60} jam lagi"
                    else -> "Mulai ${it.remind} menit lagi"
                } + (if (it.loc.isNotBlank()) " · ${it.loc}" else "") + (if (it.cost > 0) " · perkiraan biaya ${Rp.short(it.cost)}" else "")
                out.add(Rem(at.atZone(zone).toInstant().toEpochMilli(), it.key, (it.time?.let { t -> fmtT(t) + " · " } ?: "") + it.title, text, null))
            }
            for (t in tasksDue(items, d)) {
                val tm = parseTime(t.optString("time")) ?: continue
                out.add(Rem(
                    d.atTime(tm).atZone(zone).toInstant().toEpochMilli(), "td:${t.optString("id")}:$d",
                    "Tugas: ${t.optString("title")}", "Tenggat ${fmtT(tm)}" + (if (t.optInt("prio") == 3) " · prioritas tinggi" else ""), t.optString("id"),
                ))
            }
        }
        return out.sortedBy { it.at }
    }

    /** Pasang satu alarm untuk pengingat terdekat berikutnya. */
    fun schedule(ctx: Context) {
        try {
            val p = Reminders.prefs(ctx)
            val now = System.currentTimeMillis()
            if (!p.contains("agLast")) p.edit().putLong("agLast", now).apply()
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(
                ctx, CODE, Intent(ctx, AlarmReceiver::class.java).setAction(Reminders.ACT_ALARM).putExtra("kind", "agenda"),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val next = upcoming(ctx, Store.items(ctx), LocalDateTime.now().minusHours(1), 3).firstOrNull { it.at > now }
            if (next == null) { am.cancel(pi); return }
            try {
                if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.at, pi)
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.at, pi)
            } catch (e: SecurityException) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.at, pi) }
        } catch (_: Exception) {}
    }

    /** Dipanggil alarm: kirim pengingat yang jatuh tempo, lalu pasang alarm berikutnya. */
    fun fire(ctx: Context) {
        val p = Reminders.prefs(ctx)
        val now = System.currentTimeMillis()
        val last = p.getLong("agLast", now - 60_000)
        val due = upcoming(ctx, Store.items(ctx), LocalDateTime.now().minusHours(2), 1)
            .filter { it.at > last && it.at <= now + 60_000 && now - it.at < 30 * 60_000 }
        for (r in due) Reminders.agendaNotify(ctx, r.key.hashCode(), r.title, r.text, r.taskId)
        p.edit().putLong("agLast", maxOf(now, due.maxOfOrNull { it.at } ?: now)).apply()
        schedule(ctx)
    }

    /** Geser tugas ke besok (dihitung sebagai "ditunda" untuk refleksi). */
    fun postpone(ctx: Context, id: String) {
        val tm = LocalDate.now().plusDays(1).toString()
        Store.update(ctx) { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("k") == "td" && o.optString("id") == id) o.put("due", tm).put("pp", o.optInt("pp") + 1).put("ts", System.currentTimeMillis())
            }
        }
    }

    /** Skor prioritas sederhana (versi ringkas dari prioScore() di index.html). */
    fun score(t: JSONObject, today: LocalDate): Double {
        val due = parseDate(t.optString("due"))
        val urg = if (due == null) 0.3 else {
            val d = java.time.temporal.ChronoUnit.DAYS.between(today, due)
            when { d < 0 -> 3.0 + minOf(3.0, -d * 0.5); d == 0L -> 2.5; d == 1L -> 1.8; d <= 3 -> 1.2; d <= 7 -> 0.7; else -> 0.35 }
        }
        val p = when (t.optInt("prio", 2)) { 3 -> 1.6; 1 -> 0.6; else -> 1.0 }
        return urg * p * (if (t.optString("pj").isNotEmpty()) 1.2 else 1.0) * (1 + minOf(0.5, t.optInt("pp") * 0.1))
    }

    fun focus(items: JSONArray, today: LocalDate): List<JSONObject> {
        val out = ArrayList<Pair<Double, JSONObject>>()
        for (i in 0 until items.length()) {
            val t = items.optJSONObject(i) ?: continue
            if (t.optString("k") != "td" || t.optBoolean("done")) continue
            val s = score(t, today)
            if (s >= 1.2) out.add(s to t)
        }
        return out.sortedByDescending { it.first }.map { it.second }
    }

    /** Tandai tugas selesai (tugas berulang: maju ke tenggat berikutnya). */
    fun markDone(ctx: Context, id: String) {
        val today = LocalDate.now()
        Store.update(ctx) { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("k") != "td" || o.optString("id") != id) continue
                val rep = o.optString("rep", "none")
                val due = parseDate(o.optString("due"))
                val now = System.currentTimeMillis()
                if (rep != "none" && rep.isNotEmpty() && due != null) {
                    val anchorDate = o.optString("rdate").ifBlank { o.optString("due") }
                    val anchor = JSONObject().put("date", anchorDate).put("rep", rep).put("wd", o.optJSONArray("wd") ?: JSONArray())
                    var d = if (due.isAfter(today)) due else today
                    for (n in 0 until 400) {
                        d = d.plusDays(1)
                        if (occursOn(anchor, d)) break
                    }
                    o.put("rdate", anchorDate).put("due", d.toString()).put("streak", o.optInt("streak") + 1).put("lastDone", now)
                    val subs = o.optJSONArray("subs")
                    if (subs != null) for (j in 0 until subs.length()) subs.optJSONObject(j)?.put("d", false)
                } else {
                    o.put("done", true).put("doneAt", now)
                }
                o.put("ts", now)
            }
        }
    }
}

/** Membaca kalender HP (termasuk Google Calendar yang sudah tersinkron) secara offline, hanya-baca. */
object Cal {
    data class Row(
        val id: String, val eid: Long, val title: String, val date: LocalDate, val time: LocalTime?, val end: LocalTime?,
        val allDay: Boolean, val loc: String, val color: String, val cal: String,
    )

    fun granted(ctx: Context) = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
    fun enabled(ctx: Context) = granted(ctx) && Reminders.prefs(ctx).getBoolean("calOn", true)

    fun rows(ctx: Context, from: LocalDate, to: LocalDate): List<Row> {
        if (!granted(ctx)) return emptyList()
        val out = ArrayList<Row>()
        val zone = ZoneId.systemDefault()
        val startMs = from.atStartOfDay(zone).toInstant().toEpochMilli()
        val endMs = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val b = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(b, startMs - 86_400_000L)
        ContentUris.appendId(b, endMs + 86_400_000L)
        val proj = arrayOf(
            CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.DISPLAY_COLOR, CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
        )
        val sel = "${CalendarContract.Instances.VISIBLE}=1 AND (${CalendarContract.Instances.STATUS} IS NULL OR ${CalendarContract.Instances.STATUS}!=${CalendarContract.Events.STATUS_CANCELED})"
        try {
            ctx.contentResolver.query(b.build(), proj, sel, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
                while (c.moveToNext()) {
                    val eid = c.getLong(0)
                    val title = c.getString(1) ?: "(tanpa judul)"
                    val begin = c.getLong(2)
                    val end = c.getLong(3)
                    val allDay = c.getInt(4) == 1
                    val loc = c.getString(5) ?: ""
                    val color = String.format("#%06X", 0xFFFFFF and c.getInt(6))
                    val cal = c.getString(7) ?: ""
                    if (allDay) {
                        var d = Instant.ofEpochMilli(begin).atZone(ZoneOffset.UTC).toLocalDate()
                        val last = Instant.ofEpochMilli(maxOf(end - 1, begin)).atZone(ZoneOffset.UTC).toLocalDate()
                        var guard = 0
                        while (!d.isAfter(last) && guard++ < 62) {
                            if (!d.isBefore(from) && !d.isAfter(to)) out.add(Row("c$eid-$begin-$d", eid, title, d, null, null, true, loc, color, cal))
                            d = d.plusDays(1)
                        }
                    } else {
                        val s = Instant.ofEpochMilli(begin).atZone(zone).toLocalDateTime()
                        val e = Instant.ofEpochMilli(end).atZone(zone).toLocalDateTime()
                        val d = s.toLocalDate()
                        if (d.isBefore(from) || d.isAfter(to)) continue
                        out.add(Row("c$eid-$begin", eid, title, d, s.toLocalTime().withSecond(0).withNano(0),
                            if (e.toLocalDate() == d && e.isAfter(s)) e.toLocalTime().withSecond(0).withNano(0) else null, false, loc, color, cal))
                    }
                }
            }
        } catch (_: Exception) {}
        return out
    }

    fun items(ctx: Context, from: LocalDate, to: LocalDate): List<Agenda.Item> =
        rows(ctx, from, to).map { Agenda.Item("cal:${it.id}", it.id, it.title, it.date, it.time, it.end, -1, 0.0, it.loc, "cal") }

    fun json(ctx: Context, from: String, to: String): String {
        val f = Agenda.parseDate(from) ?: return "[]"
        val t = Agenda.parseDate(to) ?: return "[]"
        if (!enabled(ctx)) return "[]"
        val a = JSONArray()
        for (r in rows(ctx, f, t)) {
            a.put(JSONObject()
                .put("id", r.id).put("eid", r.eid.toString()).put("title", r.title).put("date", r.date.toString())
                .put("time", r.time?.toString() ?: "").put("end", r.end?.toString() ?: "").put("allDay", r.allDay)
                .put("loc", r.loc).put("color", r.color).put("cal", r.cal))
        }
        return a.toString()
    }

    fun open(ctx: Context, eid: String) {
        val id = eid.toLongOrNull() ?: return
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
    }
}
