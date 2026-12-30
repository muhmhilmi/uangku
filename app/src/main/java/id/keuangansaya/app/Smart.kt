package id.keuangansaya.app

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * Kecerdasan lokal untuk notifikasi: tebak kategori (Naive Bayes, sama dengan versi JS),
 * pilih dompet, kenali top up sebagai transfer, dan cegah transaksi ganda.
 * Dipakai saat aplikasi tertutup, jadi transaksi bisa dicatat tanpa membuka aplikasi.
 */
object Smart {
    val OUTC = listOf("Makan & minum", "Belanja harian", "Transportasi", "Tagihan & utilitas", "Rumah & sewa", "Kesehatan", "Pendidikan", "Hiburan", "Pakaian", "Sedekah & zakat", "Keluarga", "Cicilan", "Lainnya")
    val INC = listOf("Gaji", "Bonus & THR", "Usaha", "Hasil investasi", "Hadiah", "Lainnya")

    private val STOP = "di ke dari yang dan untuk pakai pake via beli bayar buat sama rp ribu rb jt juta k tadi kemarin hari ini dengan utk yg dgn sebesar senilai berhasil pembayaran transaksi".split(" ").toSet()
    private val SEED = mapOf(
        "Makan & minum" to "makan nasi kopi teh minum sarapan siang malam resto restoran warung bakso mie ayam sate gofood grabfood shopeefood jajan snack cafe martabak pizza burger boba roti padang seblak gorengan kfc mcd",
        "Belanja harian" to "indomaret alfamart alfamidi supermarket hypermart superindo sayur beras minyak gula telur sabun sampo deterjen pasar belanja galon gas elpiji tisu bulanan",
        "Transportasi" to "bensin pertalite pertamax spbu shell parkir tol grab gojek ojek ojol taksi krl mrt transjakarta busway kereta kai tiket pesawat servis bengkel oli",
        "Tagihan & utilitas" to "listrik pln token air pdam internet wifi indihome biznet pulsa kuota telkomsel xl indosat iuran",
        "Rumah & sewa" to "sewa kos kost kontrakan rumah perabot renovasi tukang ipl",
        "Kesehatan" to "apotek obat dokter klinik rs vitamin bpjs periksa gigi lab kimia farma guardian",
        "Pendidikan" to "sekolah spp kuliah ukt buku kursus les pelatihan seminar gramedia",
        "Hiburan" to "netflix spotify youtube bioskop xxi cgv film nonton game steam konser liburan hotel wisata langganan disney",
        "Pakaian" to "baju celana sepatu sandal kaos jaket tas hijab kerudung laundry uniqlo",
        "Sedekah & zakat" to "zakat sedekah infaq infak donasi amal masjid kurban wakaf baznas kitabisa",
        "Keluarga" to "ortu ibu ayah anak adik kakak istri suami kiriman arisan",
        "Cicilan" to "cicilan kredit angsuran paylater kartu leasing kpr pinjaman kredivo akulaku",
        "Gaji" to "gaji salary upah honor payroll",
        "Bonus & THR" to "bonus thr insentif",
        "Usaha" to "jualan usaha penjualan omzet orderan",
        "Hasil investasi" to "dividen kupon bunga imbal",
        "Hadiah" to "hadiah angpao angpau kado",
    )
    private val NONALNUM = Regex("[^a-z0-9 ]")
    private val SPACES = Regex("\\s+")

    fun tok(s: String): List<String> =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFKD).replace(NONALNUM, " ").split(SPACES)
            .filter { it.length > 1 && it !in STOP && !it.all(Char::isDigit) }

    private class Model(val cats: List<String>) {
        val cnt = HashMap<String, HashMap<String, Double>>()
        val tot = HashMap<String, Double>()
        val docs = HashMap<String, Double>()
        val vocab = HashSet<String>()
        init { for (c in cats) { cnt[c] = HashMap(); tot[c] = 0.0; docs[c] = 1.0 } }
        fun add(c: String, ws: List<String>, w: Double) {
            val m = cnt[c] ?: return
            docs[c] = (docs[c] ?: 1.0) + w
            for (x in ws) { m[x] = (m[x] ?: 0.0) + w; tot[c] = (tot[c] ?: 0.0) + w; vocab.add(x) }
        }
    }

    private fun model(type: String, items: JSONArray): Model {
        val m = Model(if (type == "in") INC else OUTC)
        for ((c, s) in SEED) m.add(c, s.split(" "), 0.4)
        for (i in 0 until items.length()) {
            val t = items.optJSONObject(i) ?: continue
            if (t.optString("k") == "t" && t.optString("type") == type && t.optString("note").isNotBlank())
                m.add(t.optString("cat"), tok(t.optString("note")), 2.0)
        }
        return m
    }

    fun classify(type: String, text: String, items: JSONArray): Pair<String, Double>? {
        if (type != "in" && type != "out") return null
        val m = model(type, items)
        val ws = tok(text).filter { w -> m.cats.any { c -> m.cnt[c]?.containsKey(w) == true } }
        if (ws.isEmpty()) return null
        val d = m.docs.values.average() * m.cats.size
        val v = maxOf(1, m.vocab.size)
        val rs = m.cats.filter { (m.tot[it] ?: 0.0) > 0 }.map { c ->
            var lp = ln((m.docs[c] ?: 1.0) / d)
            val tc = m.tot[c] ?: 0.0
            for (w in ws) lp += ln(((m.cnt[c]?.get(w) ?: 0.0) + 0.05) / (tc + 0.05 * v))
            c to lp
        }
        if (rs.isEmpty()) return null
        val mx = rs.maxOf { it.second }
        val ex = rs.map { it.first to exp(it.second - mx) }
        val sum = ex.sumOf { it.second }
        val best = ex.maxByOrNull { it.second } ?: return null
        return best.first to best.second / sum
    }

    // ---------- dompet ----------
    private val R_CASH = Regex("\\b(tunai|cash|kes)\\b")
    private val R_EW = Regex("(gopay|gojek|ovo|dana|shopeepay|shopee|linkaja|ewallet|e-wallet)")
    private val R_BANK = Regex("(bank|bca|bri|bni|mandiri|livin|bsi|jago|seabank|cimb|octo|permata|btn|ocbc|jenius|blu|transfer|\\btf\\b|debit|atm|rekening|qris)")

    fun wallets(items: JSONArray): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        for (i in 0 until items.length()) { val o = items.optJSONObject(i) ?: continue; if (o.optString("k") == "w") out.add(o) }
        return out
    }

    /** Sama dengan walletFor() di JS; [only] membatasi ke satu jenis dompet. */
    fun walletFor(s: String, ws: List<JSONObject>, only: String? = null): String? {
        val l = " " + s.lowercase() + " "
        for (w in ws) {
            if (only != null && w.optString("type") != only) continue
            if (tok(w.optString("name")).any { it.length > 2 && l.contains(" $it") }) return w.optString("id")
        }
        val typ = when {
            only != null -> if ((only == "E-wallet" && R_EW.containsMatchIn(l)) || (only == "Rekening bank" && R_BANK.containsMatchIn(l))) only else ""
            R_CASH.containsMatchIn(l) -> "Tunai"
            R_EW.containsMatchIn(l) -> "E-wallet"
            R_BANK.containsMatchIn(l) -> "Rekening bank"
            else -> ""
        }
        if (typ.isEmpty()) return null
        return ws.firstOrNull { it.optString("type") == typ }?.optString("id")
    }

    // ---------- notifikasi -> transaksi ----------
    private val R_IN = Regex("(?i)(masuk|diterima|menerima|kredit|\\bcr\\b|refund|pengembalian dana)")
    private val R_OUT = Regex("(?i)(bayar|pembayaran|transfer ke|debit|keluar|pembelian|tarik|qris|belanja)")
    private val R_MER = Regex("(?i)(?:\\bke|\\bdi|kepada|merchant|dari)\\s+([A-Za-z0-9][A-Za-z0-9 .&'\\-]{2,32})")
    private val R_TAIL = Regex("(?i)\\s+(sebesar|senilai|rp|idr|pada|tgl|tanggal|berhasil|sukses).*$")
    private val R_TOPUP = Regex("(?i)(top ?up|isi saldo|isi ulang saldo)")
    private val R_EWNAME = Regex("(?i)(gopay|ovo|shopeepay|linkaja|\\bdana\\b)")
    private val R_SEND = Regex("(?i)(transfer|\\btf\\b|top ?up|isi saldo|kirim)")
    private const val B36 = "0123456789abcdefghijklmnopqrstuvwxyz"

    fun newId(): String = java.lang.Long.toString(System.currentTimeMillis(), 36) + (1..5).map { B36.random() }.joinToString("")

    private fun nameOf(ws: List<JSONObject>, id: String?) = ws.firstOrNull { it.optString("id") == id }?.optString("name") ?: ""

    /** Mengubah satu notifikasi di kotak masuk menjadi transaksi (belum disimpan). */
    fun convert(x: JSONObject, items: JSONArray): JSONObject? {
        val amt = x.optDouble("amt", 0.0)
        if (amt <= 0) return null
        val title = x.optString("title"); val text = x.optString("text"); val app = x.optString("app")
        val s = "$title $text"
        val ws = wallets(items)
        val appIsEw = R_EW.containsMatchIn(app.lowercase())
        val base = JSONObject()
            .put("k", "t").put("amt", amt).put("date", x.optString("date"))
            .put("src", app).put("auto", true).put("nts", x.optLong("ts"))
            .put("id", newId()).put("ts", System.currentTimeMillis())

        // Top up e-wallet = pindah uang antar dompet, bukan pengeluaran
        val topup = if (appIsEw) R_TOPUP.containsMatchIn(s) && x.optString("dir") == "in" || R_TOPUP.containsMatchIn(s) && R_IN.containsMatchIn(s)
        else R_EWNAME.containsMatchIn(s) && R_SEND.containsMatchIn(s)
        if (topup) {
            val dest = if (appIsEw) walletFor(app, ws, "E-wallet") else walletFor(s, ws, "E-wallet")
            val src = if (appIsEw) ws.firstOrNull { it.optString("type") == "Rekening bank" }?.optString("id")
            else walletFor("$app $s", ws, "Rekening bank") ?: ws.firstOrNull { it.optString("type") == "Rekening bank" }?.optString("id")
            if (dest != null && src != null && dest != src) {
                return base.put("type", "tr").put("w", src).put("w2", dest).put("note", "Top up " + nameOf(ws, dest))
            }
        }

        val type = if (x.optString("dir") == "in" || (R_IN.containsMatchIn(s) && !R_OUT.containsMatchIn(s))) "in" else "out"
        val mer = R_MER.find(s)?.groupValues?.get(1)
        var note = (mer ?: title.ifBlank { app }).replace(R_TAIL, "").trim().take(40)
        if (note.isBlank()) note = app.ifBlank { "Transaksi" }
        val cat = classify(type, "$note $s", items)?.first ?: "Lainnya"
        val w = walletFor("$app $s", ws) ?: ws.firstOrNull()?.optString("id") ?: ""
        return base.put("type", type).put("cat", cat).put("w", w).put("note", note)
    }

    /** True bila transaksi ini kemungkinan sudah tercatat (mis. notifikasi bank + e-wallet untuk top up yang sama). */
    fun isDup(tx: JSONObject, items: JSONArray): Boolean {
        val type = tx.optString("type"); val amt = tx.optDouble("amt"); val date = tx.optString("date")
        val nts = tx.optLong("nts"); val src = tx.optString("src")
        for (i in 0 until items.length()) {
            val t = items.optJSONObject(i) ?: continue
            if (t.optString("k") != "t" || t.optDouble("amt") != amt) continue
            if (type == "tr" && t.optString("type") == "tr" && t.optString("w2") == tx.optString("w2") && t.optString("date") == date) return true
            if (t.optBoolean("auto") && t.optString("type") == type && t.optString("src") != src && nts > 0 && abs(t.optLong("nts") - nts) < 15 * 60_000) return true
        }
        return false
    }

    /** Transaksi yang kemungkinan sudah kamu catat manual (jumlah & jenis sama, tanggal berdekatan, dibuat dalam 6 jam). */
    fun likelyManual(tx: JSONObject, items: JSONArray): JSONObject? {
        val type = tx.optString("type"); val amt = tx.optDouble("amt")
        val nts = tx.optLong("nts").takeIf { it > 0 } ?: System.currentTimeMillis()
        val d = Agenda.parseDate(tx.optString("date")) ?: return null
        for (i in 0 until items.length()) {
            val t = items.optJSONObject(i) ?: continue
            if (t.optString("k") != "t" || t.optBoolean("auto") || t.optDouble("amt") != amt) continue
            val tt = t.optString("type")
            if (tt != type && !(type == "tr" && tt == "out") && !(type == "out" && tt == "tr")) continue
            val td = Agenda.parseDate(t.optString("date")) ?: continue
            if (abs(java.time.temporal.ChronoUnit.DAYS.between(td, d)) > 1) continue
            if (abs(t.optLong("ts") - nts) < 6 * 3_600_000L) return t
        }
        return null
    }

    fun autoSave(items: JSONArray): Boolean {
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            if (o.optString("k") == "set") return o.optBoolean("autoSave", false)
        }
        return false
    }
}
