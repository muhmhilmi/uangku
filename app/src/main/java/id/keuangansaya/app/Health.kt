package id.keuangansaya.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.roundToInt

/**
 * Membaca data kesehatan dari Health Connect (Samsung Health menyinkronkan datanya ke sini).
 * Hanya membaca, tidak pernah menulis. Ringkasan harian disimpan di health.json di HP ini.
 */
object Health {
    const val PROVIDER = "com.google.android.apps.healthdata"
    private const val FILE = "health.json"

    private val P_STEPS = HealthPermission.getReadPermission(StepsRecord::class)
    private val P_SLEEP = HealthPermission.getReadPermission(SleepSessionRecord::class)
    private val P_EX = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
    private val P_FOOD = HealthPermission.getReadPermission(NutritionRecord::class)
    private val P_WATER = HealthPermission.getReadPermission(HydrationRecord::class)
    private val P_WEIGHT = HealthPermission.getReadPermission(WeightRecord::class)
    private val P_RHR = HealthPermission.getReadPermission(RestingHeartRateRecord::class)
    val PERMS = setOf(P_STEPS, P_SLEEP, P_EX, P_FOOD, P_WATER, P_WEIGHT, P_RHR)

    fun sdk(ctx: Context): Int = try { HealthConnectClient.getSdkStatus(ctx, PROVIDER) } catch (e: Exception) { HealthConnectClient.SDK_UNAVAILABLE }

    fun granted(ctx: Context): Set<String> {
        if (sdk(ctx) != HealthConnectClient.SDK_AVAILABLE) return emptySet()
        return try { runBlocking { HealthConnectClient.getOrCreate(ctx).permissionController.getGrantedPermissions() } } catch (e: Exception) { emptySet() }
    }

    fun status(ctx: Context): String {
        val g = granted(ctx)
        return JSONObject().put("sdk", sdk(ctx)).put("granted", JSONArray(g.map { it.substringAfterLast(".") }))
            .put("ts", cache(ctx).optLong("ts", 0)).toString()
    }

    fun cache(ctx: Context): JSONObject = try { JSONObject(Store.read(ctx, FILE).let { if (it.startsWith("{")) it else "{}" }) } catch (e: Exception) { JSONObject() }

    private fun hm(z: ZonedDateTime) = String.format("%02d:%02d", z.hour, z.minute)

    /** Sinkron 30 hari terakhir. Blocking: panggil dari thread latar. */
    fun sync(ctx: Context) {
        if (sdk(ctx) != HealthConnectClient.SDK_AVAILABLE) return
        val c = HealthConnectClient.getOrCreate(ctx)
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now()
        val start = today.minusDays(29).atStartOfDay()
        val end = today.plusDays(1).atStartOfDay()
        val prev = cache(ctx)
        val days = prev.optJSONObject("days") ?: JSONObject()
        fun day(d: LocalDate): JSONObject {
            val k = d.toString()
            return days.optJSONObject(k) ?: JSONObject().also { days.put(k, it) }
        }
        runBlocking {
            val g = try { c.permissionController.getGrantedPermissions() } catch (e: Exception) { emptySet() }
            suspend fun agg(perm: String, metrics: Set<AggregateMetric<*>>, put: (JSONObject, AggregationResult) -> Unit) {
                if (perm !in g) return
                try {
                    val res = c.aggregateGroupByPeriod(AggregateGroupByPeriodRequest(metrics, TimeRangeFilter.between(start, end), Period.ofDays(1)))
                    for (r in res) put(day(r.startTime.toLocalDate()), r.result)
                } catch (e: Exception) {}
            }
            agg(P_STEPS, setOf(StepsRecord.COUNT_TOTAL)) { o, r -> r[StepsRecord.COUNT_TOTAL]?.let { o.put("steps", it) } }
            agg(P_FOOD, setOf(NutritionRecord.ENERGY_TOTAL, NutritionRecord.PROTEIN_TOTAL, NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL, NutritionRecord.TOTAL_FAT_TOTAL)) { o, r ->
                r[NutritionRecord.ENERGY_TOTAL]?.let { o.put("kcal", it.inKilocalories.roundToInt()) }
                r[NutritionRecord.PROTEIN_TOTAL]?.let { o.put("prot", it.inGrams.roundToInt()) }
                r[NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL]?.let { o.put("carb", it.inGrams.roundToInt()) }
                r[NutritionRecord.TOTAL_FAT_TOTAL]?.let { o.put("fat", it.inGrams.roundToInt()) }
            }
            agg(P_WATER, setOf(HydrationRecord.VOLUME_TOTAL)) { o, r -> r[HydrationRecord.VOLUME_TOTAL]?.let { o.put("water", (it.inLiters * 1000).roundToInt()) } }
            agg(P_EX, setOf(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL)) { o, r -> r[ExerciseSessionRecord.EXERCISE_DURATION_TOTAL]?.let { o.put("exMin", it.toMinutes()) } }
            agg(P_WEIGHT, setOf(WeightRecord.WEIGHT_AVG)) { o, r -> r[WeightRecord.WEIGHT_AVG]?.let { o.put("kg", (it.inKilograms * 10).roundToInt() / 10.0) } }
            agg(P_RHR, setOf(RestingHeartRateRecord.BPM_AVG)) { o, r -> r[RestingHeartRateRecord.BPM_AVG]?.let { o.put("rhr", it) } }
            if (P_SLEEP in g) try {
                val resp = c.readRecords(ReadRecordsRequest(SleepSessionRecord::class, TimeRangeFilter.between(start.minusDays(1).atZone(zone).toInstant(), end.atZone(zone).toInstant())))
                val by = HashMap<LocalDate, MutableList<SleepSessionRecord>>()
                for (s in resp.records) by.getOrPut(s.endTime.atZone(zone).toLocalDate()) { ArrayList() }.add(s)
                for ((d, ss) in by) {
                    val mins = ss.sumOf { Duration.between(it.startTime, it.endTime).toMinutes() }
                    val main = ss.maxByOrNull { Duration.between(it.startTime, it.endTime).toMinutes() } ?: continue
                    day(d).put("sleep", mins).put("bed", hm(main.startTime.atZone(zone))).put("wake", hm(main.endTime.atZone(zone)))
                }
            } catch (e: Exception) {}
        }
        // simpan maksimal 120 hari
        val cut = today.minusDays(120).toString()
        val keep = JSONObject()
        for (k in days.keys()) if (k >= cut) keep.put(k, days.get(k))
        Store.write(ctx, JSONObject().put("days", keep).put("ts", System.currentTimeMillis()).toString(), FILE)
    }

    fun installIntent(): Intent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$PROVIDER&url=healthconnect%3A%2F%2Fonboarding"))
        .setPackage("com.android.vending").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun settingsIntent(): Intent = Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Ringkasan tidur semalam untuk notifikasi pagi. */
    fun sleepLine(ctx: Context): String {
        val d = cache(ctx).optJSONObject("days")?.optJSONObject(LocalDate.now().toString()) ?: return ""
        val m = d.optInt("sleep", 0)
        if (m <= 0) return ""
        return "Tidur semalam ${m / 60}j ${m % 60}m" + if (m < 360) " — jaga ritme hari ini" else ""
    }
}

/** Halaman kebijakan privasi yang diminta Health Connect saat kamu memberi izin. */
class PrivacyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            setPadding(pad, pad * 2, pad, pad)
            textSize = 16f
            text = "Privasi data kesehatan di Hidupku\n\n" +
                "• Hidupku hanya MEMBACA langkah, tidur, olahraga, makanan & minuman, berat badan, dan detak jantung istirahat dari Health Connect.\n\n" +
                "• Data dipakai untuk ringkasan kesehatan, kebiasaan, dan refleksi mingguan (misalnya hubungan tidur dengan produktivitas).\n\n" +
                "• Aplikasi ini tidak punya izin internet. Data tidak pernah dikirim ke mana pun dan hanya tersimpan di HP ini.\n\n" +
                "• Izin bisa dicabut kapan saja di Health Connect."
        }
        setContentView(ScrollView(this).apply { addView(tv) })
    }
}
