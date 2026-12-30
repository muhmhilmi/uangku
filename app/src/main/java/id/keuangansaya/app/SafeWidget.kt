package id.keuangansaya.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import java.time.LocalDate
import java.time.LocalTime

/** Widget "Hari ini": aman belanja + acara berikutnya + jumlah tugas. */
class SafeWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val items = try { Store.items(ctx) } catch (e: Exception) { null }
        val s = try { items?.let { Safe.compute(it) } } catch (e: Exception) { null }
        val next = try { items?.let { nextLine(ctx, it) } } catch (e: Exception) { null } ?: ""
        val pi = PendingIntent.getActivity(
            ctx, 10, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        for (id in ids) {
            val v = RemoteViews(ctx.packageName, R.layout.widget_safe)
            when {
                s == null || !s.hasIncome -> {
                    v.setTextViewText(R.id.w_label, "Aman belanja hari ini")
                    v.setTextViewText(R.id.w_amt, "—")
                    v.setTextViewText(R.id.w_sub, "Isi pemasukan untuk menghitung jatah")
                }
                s.safeToday >= 0 -> {
                    v.setTextViewText(R.id.w_label, "Aman belanja hari ini")
                    v.setTextViewText(R.id.w_amt, Rp.full(s.safeToday))
                    v.setTextViewText(R.id.w_sub, Safe.surplus("Minggu", s.wkDiff) + " · " + Safe.surplus(if (s.cycle == 1) "Bulan" else "Periode", s.mDiff))
                }
                else -> {
                    v.setTextViewText(R.id.w_label, "Jatah hari ini terlewati")
                    v.setTextViewText(R.id.w_amt, Rp.full(-s.safeToday))
                    v.setTextViewText(R.id.w_sub, Safe.surplus("Minggu", s.wkDiff) + " · " + Safe.surplus(if (s.cycle == 1) "Bulan" else "Periode", s.mDiff))
                }
            }
            v.setTextViewText(R.id.w_next, next)
            v.setOnClickPendingIntent(R.id.w_root, pi)
            mgr.updateAppWidget(id, v)
        }
    }

    private fun nextLine(ctx: Context, items: org.json.JSONArray): String {
        val td = LocalDate.now()
        val now = LocalTime.now()
        val tasks = Agenda.tasksDue(items, td).size
        val ev = Agenda.eventsOn(ctx, items, td).firstOrNull { it.time != null && (it.end ?: it.time.plusHours(1)).isAfter(now) }
        val tl = if (tasks > 0) "$tasks tugas hari ini" else ""
        val el = when {
            ev != null -> "Berikutnya ${Agenda.line(ev)}"
            else -> Agenda.eventsOn(ctx, items, td.plusDays(1)).firstOrNull()?.let { "Besok ${Agenda.line(it)}" } ?: ""
        }
        return listOf(el, tl).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "Tidak ada jadwal" }
    }

    companion object {
        fun updateAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, SafeWidget::class.java))
            if (ids.isNotEmpty()) SafeWidget().onUpdate(ctx, mgr, ids)
        }
    }
}
