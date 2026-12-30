package id.keuangansaya.app

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId

/**
 * Pengingat & notifikasi. Tidak ada layanan yang berjalan terus:
 * aplikasi hanya "bangun" lewat alarm di jam pengingat dan saat ada notifikasi transaksi.
 */
object Reminders {
    const val CH_REM = "pengingat"
    const val CH_TX = "transaksi"
    const val CH_ALERT = "peringatan"
    const val CH_AGENDA = "agenda"
    const val ACT_DONE = "id.keuangansaya.DONE"
    const val ACT_SNOOZE = "id.keuangansaya.SNOOZE"
    const val ACT_ALARM = "id.keuangansaya.ALARM"
    const val ACT_SAVE = "id.keuangansaya.SAVE"
    const val ACT_SKIP = "id.keuangansaya.SKIP"
    const val ACT_TMRW = "id.keuangansaya.TMRW"

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("prefs", Context.MODE_PRIVATE)

    fun getJson(ctx: Context): String {
        val p = prefs(ctx)
        return JSONObject()
            .put("morning", p.getBoolean("morning", true))
            .put("mTime", p.getString("mTime", "07:00"))
            .put("evening", p.getBoolean("evening", true))
            .put("eTime", p.getString("eTime", "20:00"))
            .put("txNotif", p.getBoolean("txNotif", true))
            .put("alerts", p.getBoolean("alerts", true))
            .put("agendaOn", p.getBoolean("agendaOn", true))
            .put("calOn", p.getBoolean("calOn", true))
            .put("lock", p.getBoolean("lock", false))
            .put("chatOn", p.getBoolean("chatOn", false))
            .put("chatDays", p.getInt("chatDays", 7))
            .put("muted", JSONArray((p.getStringSet("muted", emptySet()) ?: emptySet()).toList()))
            .toString()
    }

    fun setJson(ctx: Context, json: String) {
        val o = try { JSONObject(json) } catch (e: Exception) { return }
        val ed = prefs(ctx).edit()
        for (k in listOf("morning", "evening", "txNotif", "alerts", "agendaOn", "calOn")) if (o.has(k)) ed.putBoolean(k, o.optBoolean(k, true))
        if (o.has("lock")) ed.putBoolean("lock", o.optBoolean("lock", false))
        if (o.has("chatOn")) {
            val on = o.optBoolean("chatOn", false)
            ed.putBoolean("chatOn", on)
            if (!on) Chats.clear(ctx, null) // dimatikan: pesan yang tersimpan ikut dihapus
        }
        if (o.has("chatDays")) ed.putInt("chatDays", o.optInt("chatDays", 7).coerceIn(1, 30))
        if (o.has("mTime")) ed.putString("mTime", o.optString("mTime", "07:00"))
        if (o.has("eTime")) ed.putString("eTime", o.optString("eTime", "20:00"))
        o.optJSONArray("muted")?.let { a -> ed.putStringSet("muted", (0 until a.length()).map { a.optString(it) }.toSet()) }
        ed.apply()
        schedule(ctx)
    }

    fun muted(ctx: Context): Set<String> = prefs(ctx).getStringSet("muted", emptySet()) ?: emptySet()

    fun nid(id: String): Int = ("inb:$id").hashCode()

    // ---------- jadwal ----------
    fun schedule(ctx: Context) {
        val p = prefs(ctx)
        alarm(ctx, "pagi", 101, p.getBoolean("morning", true), p.getString("mTime", "07:00") ?: "07:00")
        alarm(ctx, "malam", 102, p.getBoolean("evening", true), p.getString("eTime", "20:00") ?: "20:00")
        alarm(ctx, "tengah", 103, true, "00:01")
        Agenda.schedule(ctx)
    }

    private fun alarm(ctx: Context, kind: String, code: Int, on: Boolean, time: String) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            ctx, code, Intent(ctx, AlarmReceiver::class.java).setAction(ACT_ALARM).putExtra("kind", kind),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (!on) { am.cancel(pi); return }
        val t = try { LocalTime.parse(time) } catch (e: Exception) { LocalTime.of(7, 0) }
        val now = LocalDateTime.now()
        var next = now.toLocalDate().atTime(t)
        if (!next.isAfter(now.plusSeconds(30))) next = next.plusDays(1)
        val ms = next.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
        }
    }

    // ---------- notifikasi ----------
    private fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CH_REM) == null) nm.createNotificationChannel(
            NotificationChannel(CH_REM, "Pengingat harian", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "Aman belanja hari ini, tagihan, dan ringkasan malam" })
        if (nm.getNotificationChannel(CH_TX) == null) nm.createNotificationChannel(
            NotificationChannel(CH_TX, "Transaksi otomatis", NotificationManager.IMPORTANCE_LOW).apply { description = "Transaksi yang tercatat atau terdeteksi dari notifikasi bank dan e-wallet" })
        if (nm.getNotificationChannel(CH_AGENDA) == null) nm.createNotificationChannel(
            NotificationChannel(CH_AGENDA, "Pengingat acara & tugas", NotificationManager.IMPORTANCE_HIGH).apply { description = "Muncul sebelum acara dimulai dan saat tenggat tugas" })
        if (nm.getNotificationChannel(CH_ALERT) == null) nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "Peringatan jatah & anggaran", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "Saat jatah harian terlewati atau anggaran hampir habis" })
    }

    private fun canNotify(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun openApp(ctx: Context, code: Int, route: String = ""): PendingIntent = PendingIntent.getActivity(
        ctx, code, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).apply { if (route.isNotEmpty()) putExtra("route", route) },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notify(ctx: Context, id: Int, ch: String, title: String, text: String, vararg actions: NotificationCompat.Action) = notifyR(ctx, id, ch, title, text, "", *actions)

    private fun notifyR(ctx: Context, id: Int, ch: String, title: String, text: String, route: String, vararg actions: NotificationCompat.Action) {
        if (!canNotify(ctx)) return
        channels(ctx)
        val b = NotificationCompat.Builder(ctx, ch)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp(ctx, id, route))
            .setAutoCancel(true)
            .setColor(0xFF0FA968.toInt())
        for (a in actions) b.addAction(a)
        try { NotificationManagerCompat.from(ctx).notify(id, b.build()) } catch (_: SecurityException) {}
    }

    private fun moneyLine(s: Safe.Result): String = if (!s.hasIncome) "" else
        (if (s.safeToday >= 0) "Aman belanja ${Rp.full(s.safeToday)}" else "Jatah terlewati ${Rp.full(-s.safeToday)}") +
            (if (s.plannedToday > 0) " (termasuk rencana ${Rp.short(s.plannedToday)})" else "")

    private fun count(ev: Int, tk: Int): String = listOfNotNull(if (ev > 0) "$ev acara" else null, if (tk > 0) "$tk tugas" else null).joinToString(", ")

    fun morning(ctx: Context) {
        val items = Store.items(ctx)
        val s = Safe.compute(items)
        val td = LocalDate.now()
        val ev = Agenda.eventsOn(ctx, items, td)
        val tk = Agenda.tasksDue(items, td)
        val od = Agenda.overdue(items, td)
        val bills = s.billsDue.filter { it.first.endsWith("(hari ini)") }
        val billLine = if (bills.isEmpty()) "" else "Tagihan: " + bills.joinToString(", ") { it.first.removeSuffix(" (hari ini)") + " " + Rp.short(it.second) }
        val chatLine = Chats.briefLine(ctx, items)
        val capN = (0 until items.length()).count { items.optJSONObject(it)?.let { o -> o.optString("k") == "cap" && o.optString("status", "new") == "new" } == true }
        val capLine = if (capN > 0) "$capN tangkapan menunggu diproses" else ""
        val fc = Agenda.focus(items, td).filter { it.optString("due") != td.toString() }.take(2)
        val focusLine = if (fc.isEmpty()) "" else "Fokus: " + fc.joinToString(", ") { it.optString("title") }
        val sleepLine = Health.sleepLine(ctx)
        if (ev.isEmpty() && tk.isEmpty() && od == 0) {
            if (!s.hasIncome) {
                notify(ctx, 1, CH_REM, "Selamat pagi", listOf("Jadwalmu hari ini kosong.", focusLine, billLine, chatLine, capLine, sleepLine).filter { it.isNotBlank() }.joinToString("\n"))
                return
            }
            val title = if (s.safeToday >= 0) "Aman belanja hari ini ${Rp.full(s.safeToday)}" else "Jatah hari ini sudah terlewati ${Rp.full(-s.safeToday)}"
            notify(ctx, 1, CH_REM, title, listOf("Jadwalmu hari ini kosong.", Safe.surplus("Minggu ini", s.wkDiff) + " · " + Safe.surplus(s.periodLabel, s.mDiff), focusLine, billLine, chatLine, capLine, sleepLine).filter { it.isNotBlank() }.joinToString("\n"))
            return
        }
        val title = "Hari ini: " + (count(ev.size, tk.size).ifBlank { "$od tugas terlambat" })
        val lines = ArrayList<String>()
        ev.take(4).forEach { lines.add(Agenda.line(it)) }
        if (ev.size > 4) lines.add("+${ev.size - 4} acara lainnya")
        if (tk.isNotEmpty()) lines.add("Tugas: " + tk.take(3).joinToString(", ") { it.optString("title") } + (if (tk.size > 3) " +${tk.size - 3}" else ""))
        if (od > 0 && tk.isNotEmpty() || od > 0 && ev.isNotEmpty()) lines.add("$od tugas terlambat")
        moneyLine(s).takeIf { it.isNotBlank() }?.let { lines.add(it) }
        if (billLine.isNotBlank()) lines.add(billLine)
        if (focusLine.isNotBlank()) lines.add(focusLine)
        if (chatLine.isNotBlank()) lines.add(chatLine)
        if (capLine.isNotBlank()) lines.add(capLine)
        if (sleepLine.isNotBlank()) lines.add(sleepLine)
        notify(ctx, 1, CH_REM, title, lines.joinToString("\n"))
    }

    fun evening(ctx: Context) {
        val items = Store.items(ctx)
        val s = Safe.compute(items)
        val tm = LocalDate.now().plusDays(1)
        val ev = Agenda.eventsOn(ctx, items, tm)
        val tk = Agenda.tasksDue(items, tm)
        val bills = s.billsDue.filter { it.first.endsWith("(besok)") }
        val cost = Agenda.plannedCost(items, tm)
        val pending = Store.inboxItems(ctx).length()
        val wait = if (pending > 0) "$pending transaksi dari notifikasi menunggu konfirmasi." else ""
        val todayLine = if (s.hasIncome) {
            val sisa = s.jatah - s.today
            "Hari ini terpakai ${Rp.short(s.today)} dari jatah ${Rp.short(maxOf(0.0, s.jatah))}" + (if (sisa >= 0) ", sisa ${Rp.short(sisa)}." else ", lewat ${Rp.short(-sisa)}.")
        } else ""
        if (ev.isEmpty() && tk.isEmpty() && bills.isEmpty()) {
            if (!s.anyToday && pending == 0) {
                notify(ctx, 2, CH_REM, "Sudah catat hari ini?", "Belum ada transaksi tercatat hari ini. Ketik cepat saja, misalnya \"makan siang 35rb\". Jadwal besok kosong.")
                return
            }
            notify(ctx, 2, CH_REM, "Besok jadwalmu kosong", listOf(todayLine, wait).filter { it.isNotBlank() }.joinToString("\n").ifBlank { "Selamat beristirahat." })
            return
        }
        val first = ev.firstOrNull { it.time != null }?.time
        val title = "Besok kamu: " + (count(ev.size, tk.size).ifBlank { "${bills.size} tagihan" }) + (first?.let { ", mulai ${Agenda.fmtT(it)}" } ?: "")
        val lines = ArrayList<String>()
        ev.take(5).forEach { lines.add(Agenda.line(it)) }
        if (ev.size > 5) lines.add("+${ev.size - 5} acara lainnya")
        if (tk.isNotEmpty()) lines.add("Tenggat: " + tk.take(3).joinToString(", ") { it.optString("title") })
        if (bills.isNotEmpty()) lines.add("Tagihan: " + bills.joinToString(", ") { it.first.removeSuffix(" (besok)") + " " + Rp.short(it.second) })
        if (cost > 0) lines.add("Rencana biaya ${Rp.full(cost)}")
        if (todayLine.isNotBlank()) lines.add(todayLine)
        if (wait.isNotBlank()) lines.add(wait)
        notify(ctx, 2, CH_REM, title, lines.joinToString("\n"))
    }

    /** Malam hari: tanyakan progres satu tugas yang tertunda, dengan tombol Selesai / Besok. */
    fun checkIn(ctx: Context) {
        val p = prefs(ctx); val td = LocalDate.now()
        if (p.getString("chkDay", "") == td.toString()) return
        val items = Store.items(ctx)
        var pick: JSONObject? = null; var why = ""
        for (i in 0 until items.length()) {
            val t = items.optJSONObject(i) ?: continue
            if (t.optString("k") != "td" || t.optBoolean("done") || t.optString("rep", "none") != "none") continue
            val due = Agenda.parseDate(t.optString("due")) ?: continue
            val late = java.time.temporal.ChronoUnit.DAYS.between(due, td)
            val w = if (late >= 1) "Sudah $late hari lewat tenggat." else if (t.optInt("pp") >= 2) "Sudah ${t.optInt("pp")}× ditunda." else continue
            if (pick == null || Agenda.score(t, td) > Agenda.score(pick, td)) { pick = t; why = w }
        }
        val t = pick ?: return
        val id = t.optString("id"); val n = ("chk$id").hashCode()
        val f = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        notify(ctx, n, CH_AGENDA, "Gimana progres \"${t.optString("title")}\"?", "$why Sudah selesai, atau geser ke besok?",
            NotificationCompat.Action(0, "Selesai", PendingIntent.getBroadcast(ctx, n, Intent(ctx, ActionReceiver::class.java).setAction(ACT_DONE).putExtra("tid", id).putExtra("nid", n), f)),
            NotificationCompat.Action(0, "Besok", PendingIntent.getBroadcast(ctx, n + 1, Intent(ctx, ActionReceiver::class.java).setAction(ACT_TMRW).putExtra("tid", id).putExtra("nid", n), f)))
        p.edit().putString("chkDay", td.toString()).apply()
    }

    /** Minggu malam: ringkasan refleksi mingguan. */
    fun weekly(ctx: Context) {
        val td = LocalDate.now()
        if (td.dayOfWeek != java.time.DayOfWeek.SUNDAY) return
        val p = prefs(ctx)
        if (p.getString("wkDay", "") == td.toString()) return
        val items = Store.items(ctx)
        val ws = td.minusDays(6)
        val zone = ZoneId.systemDefault()
        var done = 0; var spend = 0.0
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            when (o.optString("k")) {
                "td" -> { val at = o.optLong("doneAt", 0); if (at > 0) { val d = java.time.Instant.ofEpochMilli(at).atZone(zone).toLocalDate(); if (!d.isBefore(ws)) done++ } }
                "t" -> { val d = Agenda.parseDate(o.optString("date")); if (d != null && !d.isBefore(ws) && o.optString("type") == "out" && o.optString("cat") !in Safe.FIX) spend += o.optDouble("amt", 0.0) }
            }
        }
        val days = Health.cache(ctx).optJSONObject("days")
        val sl = (0..6).mapNotNull { days?.optJSONObject(ws.plusDays(it.toLong()).toString())?.optInt("sleep", 0)?.takeIf { m -> m > 0 } }
        val lines = listOfNotNull("$done tugas selesai minggu ini", "Belanja harian ${Rp.short(spend)}", if (sl.isNotEmpty()) "Rata-rata tidur ${sl.average().toInt() / 60}j ${sl.average().toInt() % 60}m" else null)
        notifyR(ctx, 6, CH_REM, "Refleksi minggu ini siap", lines.joinToString(" · ") + "\nKetuk untuk melihat pola, pencapaian, dan rencana minggu depan.", "diri")
        p.edit().putString("wkDay", td.toString()).apply()
    }

    /** Pengingat acara / tugas dengan tombol Selesai (tugas) dan Tunda. */
    fun agendaNotify(ctx: Context, nid: Int, title: String, text: String, taskId: String?) {
        val f = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val acts = ArrayList<NotificationCompat.Action>()
        if (taskId != null) acts.add(NotificationCompat.Action(0, "Selesai", PendingIntent.getBroadcast(
            ctx, nid, Intent(ctx, ActionReceiver::class.java).setAction(ACT_DONE).putExtra("tid", taskId).putExtra("nid", nid), f)))
        if (taskId != null) acts.add(NotificationCompat.Action(0, "Besok", PendingIntent.getBroadcast(
            ctx, nid + 2, Intent(ctx, ActionReceiver::class.java).setAction(ACT_TMRW).putExtra("tid", taskId).putExtra("nid", nid), f)))
        acts.add(NotificationCompat.Action(0, "Tunda 10 mnt", PendingIntent.getBroadcast(
            ctx, nid + 1, Intent(ctx, ActionReceiver::class.java).setAction(ACT_SNOOZE).putExtra("nid", nid)
                .putExtra("title", title).putExtra("text", text).putExtra("tid", taskId), f)))
        notify(ctx, nid, CH_AGENDA, title, text, *acts.toTypedArray())
    }

    fun snooze(ctx: Context, nid: Int, title: String, text: String, tid: String?) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            ctx, nid, Intent(ctx, AlarmReceiver::class.java).setAction(ACT_ALARM).putExtra("kind", "snooze")
                .putExtra("nid", nid).putExtra("title", title).putExtra("text", text).putExtra("tid", tid),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val at = System.currentTimeMillis() + 10 * 60_000
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (e: SecurityException) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
    }

    private fun sign(tx: JSONObject) = when (tx.optString("type")) { "in" -> "+"; "tr" -> ""; else -> "−" }
    private fun what(tx: JSONObject) = if (tx.optString("type") == "tr") "Transfer" else tx.optString("cat")

    /** Notifikasi kecil setelah transaksi tercatat otomatis. */
    fun txSaved(ctx: Context, tx: JSONObject, items: JSONArray, id: Int) {
        if (!prefs(ctx).getBoolean("txNotif", true)) return
        val s = Safe.compute(items)
        val safe = if (s.hasIncome && tx.optString("type") == "out")
            "\nAman belanja hari ini: " + (if (s.safeToday >= 0) Rp.full(s.safeToday) else "lewat " + Rp.full(-s.safeToday)) else ""
        notify(ctx, id, CH_TX, "Tercatat ${sign(tx)}${Rp.full(tx.optDouble("amt"))}", tx.optString("note") + " · " + what(tx) + safe)
    }

    /** Notifikasi dengan tombol Simpan / Abaikan (mode konfirmasi). */
    fun confirm(ctx: Context, x: JSONObject, tx: JSONObject, items: JSONArray) {
        val id = x.optString("id"); val n = nid(id)
        fun act(action: String, code: Int) = PendingIntent.getBroadcast(
            ctx, code, Intent(ctx, ActionReceiver::class.java).setAction(action).putExtra("id", id).putExtra("nid", n),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val wallet = Smart.wallets(items).firstOrNull { it.optString("id") == tx.optString("w") }?.optString("name") ?: ""
        val manual = Smart.likelyManual(tx, items)
        notify(
            ctx, n, CH_TX, (if (manual != null) "Mungkin sudah dicatat: " else "Terdeteksi ") + "${sign(tx)}${Rp.full(tx.optDouble("amt"))}",
            (if (manual != null) "Mirip catatanmu \"${manual.optString("note")}\". Simpan hanya kalau ini transaksi lain. " else "") +
                tx.optString("note") + " · " + what(tx) + (if (wallet.isNotEmpty()) " · $wallet" else ""),
            NotificationCompat.Action(0, "Simpan", act(ACT_SAVE, n)),
            NotificationCompat.Action(0, "Abaikan", act(ACT_SKIP, n + 1)),
        )
    }

    /** Peringatan saat jatah harian terlewati atau anggaran kategori menyentuh 80% / 100%. */
    fun alertsAfter(ctx: Context, txs: List<JSONObject>, items: JSONArray) {
        val p = prefs(ctx)
        if (!p.getBoolean("alerts", true)) return
        val now = LocalDate.now(); val td = now.toString(); val k = YearMonth.from(now).toString()
        val ed = p.edit()
        val s = Safe.compute(items)
        if (s.hasIncome && s.safeToday < 0 && p.getString("overDay", "") != td &&
            txs.any { it.optString("type") == "out" && it.optString("date") == td && it.optString("cat") !in Safe.FIX }) {
            notify(ctx, 3, CH_ALERT, "Jatah hari ini terlewati", "Sudah lewat ${Rp.full(-s.safeToday)} dari jatah aman hari ini. Jatah hari-hari berikutnya otomatis menyesuaikan.")
            ed.putString("overDay", td)
        }
        val cats = txs.filter { it.optString("type") == "out" && it.optString("date").startsWith(k) }.map { it.optString("cat") }.toSet()
        if (cats.isNotEmpty()) {
            val spent = HashMap<String, Double>()
            val limits = HashMap<String, Double>()
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                when (o.optString("k")) {
                    "t" -> if (o.optString("type") == "out" && o.optString("date").startsWith(k)) spent[o.optString("cat")] = (spent[o.optString("cat")] ?: 0.0) + o.optDouble("amt", 0.0)
                    "b" -> limits[o.optString("cat")] = o.optDouble("limit", 0.0)
                }
            }
            val daysLeft = now.lengthOfMonth() - now.dayOfMonth + 1
            for (c in cats) {
                val lim = limits[c] ?: continue
                if (lim <= 0) continue
                val sp = spent[c] ?: 0.0
                val level = if (sp >= lim) 100 else if (sp >= lim * 0.8) 80 else 0
                val key = "bud:$k:$c"
                if (level > p.getInt(key, 0)) {
                    val text = if (level == 100) "Terpakai ${Rp.full(sp)} dari batas ${Rp.full(lim)} (lewat ${Rp.full(sp - lim)})."
                    else "Terpakai ${Rp.full(sp)} dari ${Rp.full(lim)}. Sisa ${Rp.full(lim - sp)} untuk $daysLeft hari."
                    notify(ctx, ("bud$c").hashCode(), CH_ALERT, if (level == 100) "Anggaran $c terlewati" else "Anggaran $c sudah ${(sp / lim * 100).toInt()}%", text)
                    ed.putInt(key, level)
                }
            }
        }
        ed.apply()
    }

    /** Simpan transaksi dari notifikasi tanpa membuka aplikasi. */
    fun saveFromInbox(ctx: Context, x: JSONObject, tx: JSONObject) {
        Store.appendTx(ctx, listOf(tx))
        Store.clearInbox(ctx, setOf(x.optString("id")))
        val all = Store.items(ctx)
        txSaved(ctx, tx, all, nid(x.optString("id")))
        alertsAfter(ctx, listOf(tx), all)
        SafeWidget.updateAll(ctx)
        MainActivity.refresh()
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getStringExtra("kind")) {
            "pagi" -> Reminders.morning(ctx)
            "malam" -> { Reminders.evening(ctx); Reminders.checkIn(ctx); Reminders.weekly(ctx) }
            "agenda" -> Agenda.fire(ctx)
            "tengah" -> Thread { Backup.run(ctx) }.start()
            "snooze" -> Reminders.agendaNotify(
                ctx, intent.getIntExtra("nid", 0), intent.getStringExtra("title") ?: "Pengingat",
                (intent.getStringExtra("text") ?: "") + " (ditunda)", intent.getStringExtra("tid"),
            )
        }
        SafeWidget.updateAll(ctx)
        Reminders.schedule(ctx) // jadwalkan hari berikutnya
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Agenda.fire(ctx) // kirim pengingat yang terlewat saat HP mati (maks. 30 menit)
        Reminders.schedule(ctx)
        SafeWidget.updateAll(ctx)
    }
}

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val nid = intent.getIntExtra("nid", 0)
        when (intent.action) {
            Reminders.ACT_DONE -> {
                NotificationManagerCompat.from(ctx).cancel(nid)
                intent.getStringExtra("tid")?.let { Agenda.markDone(ctx, it) }
                Agenda.schedule(ctx)
                SafeWidget.updateAll(ctx)
                MainActivity.refresh()
                return
            }
            Focus.ACT_DONE, Focus.ACT_STOP -> {
                Focus.end(ctx, intent.action == Focus.ACT_DONE)
                Agenda.schedule(ctx)
                SafeWidget.updateAll(ctx)
                MainActivity.refresh()
                return
            }
            Reminders.ACT_TMRW -> {
                NotificationManagerCompat.from(ctx).cancel(nid)
                intent.getStringExtra("tid")?.let { Agenda.postpone(ctx, it) }
                Agenda.schedule(ctx)
                SafeWidget.updateAll(ctx)
                MainActivity.refresh()
                return
            }
            Reminders.ACT_SNOOZE -> {
                NotificationManagerCompat.from(ctx).cancel(nid)
                Reminders.snooze(ctx, nid, intent.getStringExtra("title") ?: "Pengingat", intent.getStringExtra("text") ?: "", intent.getStringExtra("tid"))
                return
            }
        }
        val id = intent.getStringExtra("id") ?: return
        NotificationManagerCompat.from(ctx).cancel(nid)
        when (intent.action) {
            Reminders.ACT_SAVE -> {
                val x = Store.inboxGet(ctx, id) ?: return
                val items = Store.items(ctx)
                val tx = Smart.convert(x, items)
                when {
                    tx == null -> Store.clearInbox(ctx, setOf(id))
                    Smart.isDup(tx, items) -> Store.clearInbox(ctx, setOf(id))
                    tx.optString("w").isEmpty() -> {} // belum ada dompet: biarkan di kotak masuk aplikasi
                    else -> Reminders.saveFromInbox(ctx, x, tx)
                }
            }
            Reminders.ACT_SKIP -> Store.clearInbox(ctx, setOf(id))
        }
        MainActivity.refresh()
    }
}
