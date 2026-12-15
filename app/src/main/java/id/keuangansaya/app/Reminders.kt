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
    const val ACT_ALARM = "id.keuangansaya.ALARM"
    const val ACT_SAVE = "id.keuangansaya.SAVE"
    const val ACT_SKIP = "id.keuangansaya.SKIP"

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
            .put("lock", p.getBoolean("lock", false))
            .put("muted", JSONArray((p.getStringSet("muted", emptySet()) ?: emptySet()).toList()))
            .toString()
    }

    fun setJson(ctx: Context, json: String) {
        val o = try { JSONObject(json) } catch (e: Exception) { return }
        val ed = prefs(ctx).edit()
        for (k in listOf("morning", "evening", "txNotif", "alerts")) if (o.has(k)) ed.putBoolean(k, o.optBoolean(k, true))
        if (o.has("lock")) ed.putBoolean("lock", o.optBoolean("lock", false))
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
        if (nm.getNotificationChannel(CH_ALERT) == null) nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "Peringatan jatah & anggaran", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "Saat jatah harian terlewati atau anggaran hampir habis" })
    }

    private fun canNotify(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun openApp(ctx: Context, code: Int): PendingIntent = PendingIntent.getActivity(
        ctx, code, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notify(ctx: Context, id: Int, ch: String, title: String, text: String, vararg actions: NotificationCompat.Action) {
        if (!canNotify(ctx)) return
        channels(ctx)
        val b = NotificationCompat.Builder(ctx, ch)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp(ctx, id))
            .setAutoCancel(true)
            .setColor(0xFF0FA968.toInt())
        for (a in actions) b.addAction(a)
        try { NotificationManagerCompat.from(ctx).notify(id, b.build()) } catch (_: SecurityException) {}
    }

    fun morning(ctx: Context) {
        val s = Safe.compute(Store.items(ctx))
        val bills = if (s.billsDue.isEmpty()) "" else "\nTagihan: " + s.billsDue.joinToString(", ") { it.first + " " + Rp.short(it.second) }
        if (!s.hasIncome) {
            notify(ctx, 1, CH_REM, "Selamat pagi", "Isi pemasukan bulanan agar jatah aman belanja harian bisa dihitung.$bills")
            return
        }
        val title = if (s.safeToday >= 0) "Aman belanja hari ini ${Rp.full(s.safeToday)}" else "Jatah bulan ini sudah terlewati ${Rp.full(-s.safeToday)}"
        notify(ctx, 1, CH_REM, title, Safe.surplus("Minggu ini", s.wkDiff) + " · " + Safe.surplus("bulan ini", s.mDiff) + bills)
    }

    fun evening(ctx: Context) {
        val s = Safe.compute(Store.items(ctx))
        val pending = Store.inboxItems(ctx).length()
        val wait = if (pending > 0) "\n$pending transaksi dari notifikasi menunggu konfirmasi." else ""
        if (!s.anyToday && pending == 0) {
            notify(ctx, 2, CH_REM, "Sudah catat hari ini?", "Belum ada transaksi tercatat hari ini. Ketik cepat saja, misalnya \"makan siang 35rb\".")
            return
        }
        if (!s.hasIncome) { if (pending > 0) notify(ctx, 2, CH_REM, "Ringkasan hari ini", wait.trim()); return }
        val sisa = s.jatah - s.today
        val text = "Terpakai ${Rp.full(s.today)} dari jatah ${Rp.full(maxOf(0.0, s.jatah))}. " +
            (if (sisa >= 0) "Sisa ${Rp.full(sisa)} menambah jatah besok." else "Lewat ${Rp.full(-sisa)}, jatah besok jadi lebih kecil.") + wait
        notify(ctx, 2, CH_REM, "Ringkasan hari ini", text)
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
        notify(
            ctx, n, CH_TX, "Terdeteksi ${sign(tx)}${Rp.full(tx.optDouble("amt"))}",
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
            "malam" -> Reminders.evening(ctx)
        }
        SafeWidget.updateAll(ctx)
        Reminders.schedule(ctx) // jadwalkan hari berikutnya
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Reminders.schedule(ctx)
        SafeWidget.updateAll(ctx)
    }
}

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        NotificationManagerCompat.from(ctx).cancel(intent.getIntExtra("nid", 0))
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
