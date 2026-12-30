package id.keuangansaya.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * Cadangan otomatis harian ke folder pilihanmu (misalnya Download atau folder yang disinkron Google Drive).
 * Tanpa internet: aplikasi hanya menulis berkas, sinkronisasi dilakukan aplikasi pemilik folder.
 * Menyimpan 7 cadangan terbaru.
 */
object Backup {
    private const val PRE = "Hidupku-cadangan-"

    fun uri(ctx: Context): Uri? = Reminders.prefs(ctx).getString("bkUri", null)?.let { Uri.parse(it) }

    fun info(ctx: Context): String {
        val p = Reminders.prefs(ctx)
        return JSONObject().put("on", uri(ctx) != null).put("last", p.getLong("bkLast", 0))
            .put("name", p.getString("bkName", "")).put("err", p.getString("bkErr", "")).toString()
    }

    fun setFolder(ctx: Context, u: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try { ctx.contentResolver.takePersistableUriPermission(u, flags) } catch (_: Exception) {}
        val name = try { DocumentsContract.getTreeDocumentId(u).substringAfterLast(":").ifBlank { "Penyimpanan utama" } } catch (e: Exception) { "Folder" }
        Reminders.prefs(ctx).edit().putString("bkUri", u.toString()).putString("bkName", name).putString("bkDay", "").apply()
    }

    fun off(ctx: Context) {
        uri(ctx)?.let { u -> try { ctx.contentResolver.releasePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Exception) {} }
        Reminders.prefs(ctx).edit().remove("bkUri").remove("bkName").apply()
    }

    private fun children(ctx: Context, tree: Uri): List<Pair<String, String>> {
        val q = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val out = ArrayList<Pair<String, String>>()
        ctx.contentResolver.query(q, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) out.add(c.getString(0) to (c.getString(1) ?: ""))
        }
        return out
    }

    /** Tulis cadangan hari ini (sekali sehari kecuali [force]). Aman dipanggil dari thread mana pun. */
    fun run(ctx: Context, force: Boolean = false): Boolean {
        val tree = uri(ctx) ?: return false
        val p = Reminders.prefs(ctx)
        val today = LocalDate.now().toString()
        if (!force && p.getString("bkDay", "") == today) return true
        val data = Store.read(ctx)
        if (data.isBlank() || data == "[]") return false
        return try {
            val cr = ctx.contentResolver
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val name = "$PRE$today.json"
            for ((id, n) in children(ctx, tree)) if (n == name) DocumentsContract.deleteDocument(cr, DocumentsContract.buildDocumentUriUsingTree(tree, id))
            val f = DocumentsContract.createDocument(cr, parent, "application/json", name) ?: throw Exception("Tidak bisa membuat berkas di folder ini")
            (cr.openOutputStream(f, "wt") ?: throw Exception("Tidak bisa menulis ke folder ini")).use { it.write(data.toByteArray()) }
            val old = children(ctx, tree).filter { it.second.startsWith(PRE) }.sortedByDescending { it.second }.drop(7)
            for ((id, _) in old) try { DocumentsContract.deleteDocument(cr, DocumentsContract.buildDocumentUriUsingTree(tree, id)) } catch (_: Exception) {}
            p.edit().putString("bkDay", today).putLong("bkLast", System.currentTimeMillis()).putString("bkErr", "").apply()
            true
        } catch (e: Exception) {
            p.edit().putString("bkErr", e.message ?: "Gagal mencadangkan").apply()
            false
        }
    }
}

/** Mode fokus: timer untuk satu tugas, mencatat menit kerja nyata agar perkiraan durasi makin akurat. */
object Focus {
    private const val CH = "fokus"
    private const val NID = 7
    const val ACT_DONE = "id.keuangansaya.FOCUS_DONE"
    const val ACT_STOP = "id.keuangansaya.FOCUS_STOP"

    fun state(ctx: Context): String {
        val p = Reminders.prefs(ctx)
        val id = p.getString("fId", "") ?: ""
        if (id.isEmpty()) return "null"
        return JSONObject().put("id", id).put("title", p.getString("fTitle", "")).put("ts", p.getLong("fTs", 0)).toString()
    }

    fun start(ctx: Context, id: String, title: String) {
        if (!Reminders.prefs(ctx).getString("fId", "").isNullOrEmpty()) end(ctx, false)
        Reminders.prefs(ctx).edit().putString("fId", id).putString("fTitle", title).putLong("fTs", System.currentTimeMillis()).apply()
        show(ctx)
    }

    private fun show(ctx: Context) {
        val p = Reminders.prefs(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(
            NotificationChannel(CH, "Mode fokus", NotificationManager.IMPORTANCE_LOW).apply { description = "Timer saat kamu sedang mengerjakan satu tugas" })
        val f = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(ctx, NID, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), f)
        fun act(a: String, code: Int) = PendingIntent.getBroadcast(ctx, code, Intent(ctx, ActionReceiver::class.java).setAction(a), f)
        val n = NotificationCompat.Builder(ctx, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Sedang fokus")
            .setContentText(p.getString("fTitle", ""))
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setUsesChronometer(true).setShowWhen(true).setWhen(p.getLong("fTs", System.currentTimeMillis()))
            .setContentIntent(open)
            .addAction(0, "Selesai", act(ACT_DONE, NID + 1))
            .addAction(0, "Berhenti", act(ACT_STOP, NID + 2))
            .build()
        try { NotificationManagerCompat.from(ctx).notify(NID, n) } catch (_: SecurityException) {}
    }

    /** Akhiri sesi; mengembalikan jumlah menit yang dicatat. */
    fun end(ctx: Context, done: Boolean): Int {
        val p = Reminders.prefs(ctx)
        val id = p.getString("fId", "") ?: ""
        val ts = p.getLong("fTs", 0)
        p.edit().remove("fId").remove("fTitle").remove("fTs").apply()
        NotificationManagerCompat.from(ctx).cancel(NID)
        if (id.isEmpty() || ts <= 0) return 0
        val min = ((System.currentTimeMillis() - ts) / 60_000).toInt().coerceIn(1, 600)
        val td = LocalDate.now().toString()
        Store.update(ctx) { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("k") != "td" || o.optString("id") != id) continue
                val fs = o.optJSONArray("fs") ?: JSONArray()
                fs.put(JSONObject().put("d", td).put("m", min))
                val keep = JSONArray(); for (j in maxOf(0, fs.length() - 60) until fs.length()) keep.put(fs.get(j))
                o.put("spent", o.optInt("spent") + min).put("fs", keep).put("ts", System.currentTimeMillis())
            }
        }
        if (done) Agenda.markDone(ctx, id)
        return min
    }
}
