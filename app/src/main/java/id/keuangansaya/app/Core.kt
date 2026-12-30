package id.keuangansaya.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.NumberFormat
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

/** Penyimpanan: satu file JSON berisi semua catatan, dibagi dengan widget & pengingat. */
object Store {
    private val lock = Any()
    private fun f(ctx: Context, name: String) = File(ctx.filesDir, name)

    fun read(ctx: Context, name: String = "data.json"): String {
        synchronized(lock) {
            val file = f(ctx, name)
            return if (file.exists()) file.readText() else "[]"
        }
    }

    fun write(ctx: Context, json: String, name: String = "data.json") {
        synchronized(lock) {
            val tmp = f(ctx, "$name.tmp")
            tmp.writeText(json)
            val dst = f(ctx, name)
            if (!tmp.renameTo(dst)) {
                dst.writeText(json)
                tmp.delete()
            }
        }
    }

    fun items(ctx: Context): JSONArray = try { JSONArray(read(ctx)) } catch (e: Exception) { JSONArray() }

    /** Menambah ke kotak masuk. Mengembalikan false bila notifikasi yang sama sudah ada. */
    fun addInbox(ctx: Context, o: JSONObject): Boolean {
        synchronized(lock) {
            val arr = try { JSONArray(read(ctx, "inbox.json")) } catch (e: Exception) { JSONArray() }
            val id = o.optString("id")
            val h = o.optInt("h")
            val ts = o.optLong("ts")
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                if (x.optString("id") == id) return false
                if (x.optString("pkg") == o.optString("pkg") && x.optInt("h") == h && abs(x.optLong("ts") - ts) < 10 * 60_000) return false
            }
            arr.put(o)
            val out = JSONArray()
            val start = max(0, arr.length() - 200)
            for (i in start until arr.length()) out.put(arr.get(i))
            write(ctx, out.toString(), "inbox.json")
            return true
        }
    }

    fun inboxItems(ctx: Context): JSONArray = try { JSONArray(read(ctx, "inbox.json")) } catch (e: Exception) { JSONArray() }

    fun inboxGet(ctx: Context, id: String): JSONObject? {
        val a = inboxItems(ctx)
        for (i in 0 until a.length()) { val x = a.optJSONObject(i) ?: continue; if (x.optString("id") == id) return x }
        return null
    }

    /** Ubah data di tempat (baca, ubah, tulis) secara aman. */
    fun update(ctx: Context, fn: (JSONArray) -> Unit) {
        synchronized(lock) {
            val arr = items(ctx)
            fn(arr)
            write(ctx, arr.toString())
        }
    }

    /** Menambahkan transaksi langsung ke data (dipakai saat aplikasi tertutup). */
    fun appendTx(ctx: Context, txs: List<JSONObject>) {
        synchronized(lock) {
            val arr = items(ctx)
            for (t in txs) arr.put(t)
            write(ctx, arr.toString())
        }
    }

    fun clearInbox(ctx: Context, ids: Set<String>) {
      synchronized(lock) {
        val arr = try { JSONArray(read(ctx, "inbox.json")) } catch (e: Exception) { JSONArray() }
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val x = arr.getJSONObject(i)
            if (x.optString("id") !in ids) out.put(x)
        }
        write(ctx, out.toString(), "inbox.json")
      }
    }
}

/** Format Rupiah. */
object Rp {
    private val nf = NumberFormat.getInstance(Locale("id", "ID"))
    fun full(v: Double): String = (if (v < 0) "−" else "") + "Rp " + nf.format(abs(v).roundToLong())
    fun short(v: Double): String {
        val a = abs(v); val s = if (v < 0) "−" else ""
        return when {
            a >= 1e9 -> s + String.format(Locale("id", "ID"), "%.1f M", a / 1e9)
            a >= 1e6 -> s + String.format(Locale("id", "ID"), "%.1f jt", a / 1e6)
            a >= 1e3 -> s + (a / 1e3).roundToLong() + " rb"
            else -> s + a.roundToLong()
        }
    }
}

/**
 * Hitungan "aman belanja" — rumusnya sama persis dengan fungsi safe() di index.html,
 * supaya angka di widget, notifikasi, dan aplikasi selalu cocok.
 */
object Safe {
    val FIX = setOf("Rumah & sewa", "Cicilan", "Tagihan & utilitas")

    data class Result(
        val hasIncome: Boolean,
        val safeToday: Double,
        val jatah: Double,
        val today: Double,
        val wkDiff: Double,
        val mDiff: Double,
        val anyToday: Boolean,
        val billsDue: List<Pair<String, Double>>,
        val plannedToday: Double = 0.0,
        val plannedLater: Double = 0.0,
        val cycle: Int = 1,
    ) {
        val periodLabel get() = if (cycle == 1) "bulan ini" else "periode ini"
    }

    fun JSONObject.num(k: String): Double {
        val v = opt(k) ?: return 0.0
        return when (v) {
            is Number -> v.toDouble()
            is String -> v.toDoubleOrNull() ?: 0.0
            else -> 0.0
        }
    }

    private fun median(a: List<Double>): Double {
        if (a.isEmpty()) return 0.0
        val s = a.sorted(); val h = s.size / 2
        return if (s.size % 2 == 1) s[h] else (s[h - 1] + s[h]) / 2
    }

    private fun monthsBetween(a: String, b: String): Int {
        if (a.length < 7 || b.length < 7) return 0
        return (b.substring(0, 4).toInt() - a.substring(0, 4).toInt()) * 12 + (b.substring(5, 7).toInt() - a.substring(5, 7).toInt())
    }

    fun compute(arr: JSONArray, now: LocalDate = LocalDate.now()): Result {
        val td = now.toString()
        val ym = YearMonth.from(now)
        val k = ym.toString()

        val tx = ArrayList<JSONObject>(); val bills = ArrayList<JSONObject>(); val debts = ArrayList<JSONObject>(); val goals = ArrayList<JSONObject>()
        var st = JSONObject()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            when (o.optString("k")) {
                "t" -> tx.add(o); "r" -> bills.add(o); "d" -> debts.add(o); "g" -> goals.add(o)
                "set" -> st = o
            }
        }
        // Periode gajian: dari tanggal [cycle] sampai sehari sebelum tanggal yang sama bulan berikutnya (1 = bulan kalender).
        val cycle = st.optInt("cycle", 1).coerceIn(1, 28)
        val ps = if (now.dayOfMonth >= cycle) now.withDayOfMonth(cycle) else now.minusMonths(1).withDayOfMonth(cycle)
        val pe = ps.plusMonths(1).minusDays(1)
        val d = (java.time.temporal.ChronoUnit.DAYS.between(ps, now) + 1).toInt()
        val dim = (java.time.temporal.ChronoUnit.DAYS.between(ps, pe) + 1).toInt()
        val early = if (cycle == 1) 0L else 3L // gaji sering masuk 1–3 hari lebih awal
        fun incIn(a: LocalDate, b: LocalDate): Double = tx.filter { it.optString("type") == "in" }.filter {
            val x = it.optString("date"); x >= a.minusDays(early).toString() && x <= b.minusDays(early).toString()
        }.sumOf { it.num("amt") }
        val got = incIn(ps, pe)
        val hist = (1..3).map { incIn(ps.minusMonths(it.toLong()), ps.minusMonths((it - 1).toLong()).minusDays(1)) }.filter { it > 0 }
        val ov = st.num("inc")
        val inc = max(got, if (ov > 0) ov else median(hist))

        val billNames = bills.map { it.optString("name").lowercase().trim() }.toSet()
        val fix = bills.sumOf { it.num("amt") } + debts.filter {
            it.optString("dir") != "piutang" && it.num("total") - it.num("paid") > 0 && it.num("inst") > 0 &&
                it.optString("who").lowercase().trim() !in billNames
        }.sumOf { it.num("inst") }

        val sv = if (st.has("sv") && st.optString("sv") != "") st.num("sv") else {
            val need = goals.sumOf { g ->
                val left = max(0.0, g.num("target") - g.num("saved"))
                val due = g.optString("due")
                if (due.length >= 7) left / max(1, monthsBetween(k, due.take(7))) else 0.0
            }
            Math.round(minOf(need, inc * 0.2)).toDouble()
        }
        val v = inc - fix - sv

        fun isVar(t: JSONObject) = t.optString("type") == "out" && t.optString("cat") !in FIX
        var before = 0.0; var tod = 0.0
        val dow = now.dayOfWeek.value - 1
        val ws = now.minusDays(dow.toLong()).toString()
        var wk = 0.0
        var anyToday = false
        for (t in tx) {
            val date = t.optString("date")
            if (date == td) anyToday = true
            if (!isVar(t)) continue
            val a = t.num("amt")
            if (date >= ps.toString() && date <= pe.toString()) { if (date < td) before += a else if (date == td) tod += a }
            if (date >= ws && date <= td) wk += a
        }
        // Biaya acara yang direncanakan: disisihkan dari jatah hari lain, ditambahkan ke jatah hari acaranya.
        val pT = Agenda.plannedCost(arr, now)
        var pF = 0.0
        var x = now.plusDays(1)
        while (!x.isAfter(pe)) { pF += Agenda.plannedCost(arr, x); x = x.plusDays(1) }
        val left = dim - d + 1
        val jatah = (v - before - pT - pF) / left + pT
        val daily = v / dim

        val due = ArrayList<Pair<String, Double>>()
        for (r in bills) {
            val paid = r.optJSONArray("paid")
            var isPaid = false
            if (paid != null) for (j in 0 until paid.length()) if (paid.optString(j) == k) isPaid = true
            if (isPaid) continue
            val day = minOf(maxOf(r.num("day").toInt(), 1), ym.lengthOfMonth())
            if (day - now.dayOfMonth in 0..1) due.add((r.optString("name") + if (day == d) " (hari ini)" else " (besok)") to r.num("amt"))
        }
        return Result(inc > 0, jatah - tod, jatah, tod, daily * (dow + 1) - wk, daily * d - (before + tod), anyToday, due, pT, pF, cycle)
    }

    fun surplus(label: String, x: Double) = "$label " + (if (x < 0) "defisit " else "surplus ") + Rp.short(abs(x))
}

/** Penyaring notifikasi transaksi bank / e-wallet / SMS bank. */
object Parse {
    private val AMT = Regex("""(?i)(?:rp\.?|idr)\s?([0-9]{1,3}(?:[.,][0-9]{3})+|[0-9]{4,})(?:[.,][0-9]{1,2}(?![0-9]))?""")
    private val TXN = Regex("""(?i)(bayar|pembayaran|berhasil|sukses|transfer|transaksi|debit|kredit|masuk|diterima|menerima|keluar|top ?up|tarik tunai|qris|pembelian|belanja|mutasi|tagihan|dikirim|terkirim)""")
    private val PROMO = Regex("""(?i)(promo|diskon|voucher|kupon|gratis|dapatkan|ayo|yuk|segera|penawaran|undian|menangkan|hingga rp|s\.d\.|s/d|cashback hingga|limit kredit|pinjaman cepat|klaim)""")
    private val BALANCE = Regex("""(?i)(saldo|sisa|limit|balance|tersedia)\s*[:]?\s*$""")
    private val IN = Regex("""(?i)(dana masuk|uang masuk|menerima|diterima|kredit|\bcr\b|refund|pengembalian dana|top ?up berhasil ke)""")
    private val OUT = Regex("""(?i)(bayar|pembayaran|transfer ke|debit|keluar|pembelian|tarik|qris|belanja|dikirim|terkirim)""")
    private val BANKWORD = Regex("""(?i)(bca|bri|bni|mandiri|bsi|cimb|danamon|permata|btn|jago|seabank|ocbc|jenius|blu|gopay|ovo|dana|shopeepay|linkaja|m-banking|mbanking|rekening|rek\.)""")

    private val SKIP = setOf(
        "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "com.instagram.android", "jp.naver.line.android",
        "com.facebook.orca", "com.facebook.katana", "com.twitter.android", "com.zhiliaoapp.musically", "com.ss.android.ugc.trill",
        "com.google.android.youtube", "com.discord", "com.google.android.gm", "com.microsoft.office.outlook", "com.android.chrome",
    )
    private val SMS = setOf("com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms", "com.miui.mms")

    fun amount(s: String): Double? {
        for (m in AMT.findAll(s)) {
            val before = s.substring(maxOf(0, m.range.first - 14), m.range.first)
            if (BALANCE.containsMatchIn(before)) continue
            val raw = m.groupValues[1].replace(Regex("""[.,](?=[0-9]{3}(?![0-9]))"""), "")
            val v = raw.toDoubleOrNull() ?: continue
            if (v >= 100) return v
        }
        return null
    }

    fun accept(pkg: String, s: String): Boolean {
        if (pkg in SKIP) return false
        if (!AMT.containsMatchIn(s) || !TXN.containsMatchIn(s) || PROMO.containsMatchIn(s)) return false
        if (pkg in SMS && !BANKWORD.containsMatchIn(s)) return false
        return true
    }

    fun dir(s: String): String = if (IN.containsMatchIn(s) && !OUT.containsMatchIn(s)) "in" else "out"
}
