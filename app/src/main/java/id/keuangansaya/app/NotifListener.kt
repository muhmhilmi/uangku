package id.keuangansaya.app

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/**
 * Membaca notifikasi bank / e-wallet / SMS bank yang berisi nominal transaksi,
 * lalu menaruhnya di "kotak masuk" untuk dikonfirmasi di aplikasi.
 * Semua diproses di HP; aplikasi tidak punya izin internet.
 */
class NotifListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        try {
            val pkg = sbn.packageName ?: return
            if (pkg == packageName) return
            val n = sbn.notification ?: return
            if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
            if (pkg in Reminders.muted(this)) return

            val ex = n.extras
            val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""
            val all = "$title\n$text"
            if (!Parse.accept(pkg, all)) return
            val amt = Parse.amount(all) ?: return

            val label = try {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, PackageManager.GET_META_DATA)).toString()
            } catch (e: Exception) { pkg }

            val ts = sbn.postTime
            val date = Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).toLocalDate().toString()
            val o = JSONObject()
                .put("id", "$pkg:${all.hashCode()}:${ts / 60_000}")
                .put("pkg", pkg)
                .put("app", label)
                .put("title", title.take(120))
                .put("text", text.take(400))
                .put("amt", amt)
                .put("dir", Parse.dir(all))
                .put("ts", ts)
                .put("date", date)
            Store.addInbox(this, o)
        } catch (_: Exception) {
            // jangan pernah membuat layanan berhenti karena satu notifikasi aneh
        }
    }
}
