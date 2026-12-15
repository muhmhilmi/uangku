package id.keuangansaya.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.TimeUnit

/** Pengaturan pengingat + kunci, dan pembuatan notifikasi harian. */
object Reminders {
    private const val CH = "pengingat"

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("prefs", Context.MODE_PRIVATE)

    fun getJson(ctx: Context): String {
        val p = prefs(ctx)
        return JSONObject()
            .put("morning", p.getBoolean("morning", true))
            .put("mTime", p.getString("mTime", "07:00"))
            .put("evening", p.getBoolean("evening", true))
            .put("eTime", p.getString("eTime", "20:00"))
            .put("lock", p.getBoolean("lock", false))
            .put("muted", JSONArray(p.getStringSet("muted", emptySet())!!.toList()))
            .toString()
    }

    fun setJson(ctx: Context, json: String) {
        val o = try { JSONObject(json) } catch (e: Exception) { return }
        val ed = prefs(ctx).edit()
        if (o.has("morning")) ed.putBoolean("morning", o.optBoolean("morning", true))
        if (o.has("mTime")) ed.putString("mTime", o.optString("mTime", "07:00"))
        if (o.has("evening")) ed.putBoolean("evening", o.optBoolean("evening", true))
        if (o.has("eTime")) ed.putString("eTime", o.optString("eTime", "20:00"))
        if (o.has("lock")) ed.putBoolean("lock", o.optBoolean("lock", false))
        o.optJSONArray("muted")?.let { a -> ed.putStringSet("muted", (0 until a.length()).map { a.optString(it) }.toSet()) }
        ed.apply()
        schedule(ctx, replace = true)
    }

    fun muted(ctx: Context): Set<String> = prefs(ctx).getStringSet("muted", emptySet()) ?: emptySet()

    /** Menjadwalkan pengingat pagi & malam. */
    fun schedule(ctx: Context, replace: Boolean = false) {
        val p = prefs(ctx)
        enqueue(ctx, "pagi", p.getBoolean("morning", true), p.getString("mTime", "07:00") ?: "07:00", replace)
        enqueue(ctx, "malam", p.getBoolean("evening", true), p.getString("eTime", "20:00") ?: "20:00", replace)
    }

    private fun enqueue(ctx: Context, name: String, on: Boolean, time: String, replace: Boolean) {
        val wm = WorkManager.getInstance(ctx)
        if (!on) { wm.cancelUniqueWork(name); return }
        val t = try { LocalTime.parse(time) } catch (e: Exception) { LocalTime.of(7, 0) }
        val now = LocalDateTime.now()
        var next = now.toLocalDate().atTime(t)
        if (!next.isAfter(now)) next = next.plusDays(1)
        val delay = Duration.between(now, next).toMillis()
        val req = PeriodicWorkRequestBuilder<ReminderWorker>(1, TimeUnit.DAYS)
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf("kind" to name))
            .build()
        wm.enqueueUniquePeriodicWork(
            name,
            if (replace) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.KEEP,
            req,
        )
    }

    private fun channel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) {
            nm.createNotificationChannel(NotificationChannel(CH, "Pengingat keuangan", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Aman belanja harian, tagihan, dan pengingat mencatat"
            })
        }
    }

    private fun notify(ctx: Context, id: Int, title: String, text: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        channel(ctx)
        val pi = PendingIntent.getActivity(
            ctx, id, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setColor(0xFF0FA968.toInt())
            .build()
        try { NotificationManagerCompat.from(ctx).notify(id, n) } catch (_: SecurityException) {}
    }

    fun morning(ctx: Context) {
        val s = Safe.compute(Store.items(ctx))
        val bills = if (s.billsDue.isEmpty()) "" else "\nTagihan: " + s.billsDue.joinToString(", ") { it.first + " " + Rp.short(it.second) }
        if (!s.hasIncome) {
            notify(ctx, 1, "Selamat pagi", "Catat pemasukan bulan ini agar jatah aman belanja harian bisa dihitung.$bills")
            return
        }
        val title = if (s.safeToday >= 0) "Aman belanja hari ini ${Rp.full(s.safeToday)}" else "Jatah bulan ini sudah terlewati ${Rp.full(-s.safeToday)}"
        notify(ctx, 1, title, Safe.surplus("Minggu ini", s.wkDiff) + " · " + Safe.surplus("bulan ini", s.mDiff) + bills)
    }

    fun evening(ctx: Context) {
        val s = Safe.compute(Store.items(ctx))
        if (!s.anyToday) {
            notify(ctx, 2, "Sudah catat hari ini?", "Belum ada transaksi tercatat hari ini. Ketik cepat saja, misalnya \"makan siang 35rb\".")
            return
        }
        if (!s.hasIncome) return
        val sisa = s.jatah - s.today
        val text = "Terpakai ${Rp.full(s.today)} dari jatah ${Rp.full(maxOf(0.0, s.jatah))}. " +
            (if (sisa >= 0) "Sisa ${Rp.full(sisa)} menambah jatah besok." else "Lewat ${Rp.full(-sisa)}, jatah besok jadi lebih kecil.")
        notify(ctx, 2, "Ringkasan hari ini", text)
    }
}

class ReminderWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        when (inputData.getString("kind")) {
            "pagi" -> Reminders.morning(applicationContext)
            "malam" -> Reminders.evening(applicationContext)
        }
        SafeWidget.updateAll(applicationContext)
        return Result.success()
    }
}
