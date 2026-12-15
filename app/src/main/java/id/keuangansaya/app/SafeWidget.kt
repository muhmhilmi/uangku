package id.keuangansaya.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** Widget layar utama: "Aman belanja hari ini" + surplus/defisit minggu & bulan. */
class SafeWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val s = try { Safe.compute(Store.items(ctx)) } catch (e: Exception) { null }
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
                    v.setTextViewText(R.id.w_sub, "Catat pemasukan untuk menghitung jatah")
                }
                s.safeToday >= 0 -> {
                    v.setTextViewText(R.id.w_label, "Aman belanja hari ini")
                    v.setTextViewText(R.id.w_amt, Rp.full(s.safeToday))
                    v.setTextViewText(R.id.w_sub, Safe.surplus("Minggu", s.wkDiff) + "\n" + Safe.surplus("Bulan", s.mDiff))
                }
                else -> {
                    v.setTextViewText(R.id.w_label, "Jatah hari ini terlewati")
                    v.setTextViewText(R.id.w_amt, Rp.full(-s.safeToday))
                    v.setTextViewText(R.id.w_sub, Safe.surplus("Minggu", s.wkDiff) + "\n" + Safe.surplus("Bulan", s.mDiff))
                }
            }
            v.setOnClickPendingIntent(R.id.w_root, pi)
            mgr.updateAppWidget(id, v)
        }
    }

    companion object {
        fun updateAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, SafeWidget::class.java))
            if (ids.isNotEmpty()) SafeWidget().onUpdate(ctx, mgr, ids)
        }
    }
}
