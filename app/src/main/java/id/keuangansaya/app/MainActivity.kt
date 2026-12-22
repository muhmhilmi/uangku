package id.keuangansaya.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.work.WorkManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference

class MainActivity : AppCompatActivity() {

    companion object {
        @Volatile var isActive = false
        private var ref: WeakReference<MainActivity>? = null

        /** Minta tampilan memuat ulang data (dipanggil dari layanan latar belakang). */
        fun refresh() { ref?.get()?.js("window.onExternal&&onExternal()") }
    }

    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private var photoUri: Uri? = null
    private var pendingExport: String? = null
    private var printWeb: WebView? = null
    private var unlocked = false
    private var lastPaused = 0L
    private var prompting = false
    private var insetTop = 0f
    private var insetBottom = 0f

    private val takePic = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val u = photoUri
        if (ok && u != null) runOcr(u) else js("window.onScan&&onScan(null)")
    }
    private val pickImg = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) runOcr(uri) else js("window.onScan&&onScan(null)")
    }
    private val saveJson = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri -> writeExport(uri) }
    private val saveCsv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri -> writeExport(uri) }
    private val openDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val text = try { contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } } catch (e: Exception) { null }
        if (text != null) js("window.onImport&&onImport(${JSONObject.quote(text)})")
    }
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        js("window.onNotifPerm&&onNotifPerm($granted)")
    }
    private val calPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { Agenda.schedule(this); SafeWidget.updateAll(this) }
        js("window.onCalPerm&&onCalPerm($granted)")
    }

    // ---------- tema ----------
    private fun sysDark() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private fun effDark() = when (Reminders.prefs(this).getString("theme", "auto")) { "dark" -> true; "light" -> false; else -> sysDark() }

    private fun applyChrome() {
        val dark = effDark()
        val bg = Color.parseColor(if (dark) "#070C0A" else "#EFF2EE")
        window.decorView.setBackgroundColor(bg)
        if (::root.isInitialized) root.setBackgroundColor(bg)
        if (::web.isInitialized) web.setBackgroundColor(bg)
        val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(style, style)
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ref = WeakReference(this)
        applyChrome()

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        root = FrameLayout(this)
        web = WebView(this)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        applyChrome()

        // Konten digambar sampai belakang status bar & navigasi; ukurannya dikirim ke CSS.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(sys.left, 0, sys.right, ime.bottom)
            val d = resources.displayMetrics.density
            insetTop = sys.top / d
            insetBottom = if (ime.bottom > 0) 0f else sys.bottom / d
            pushInsets()
            WindowInsetsCompat.CONSUMED
        }

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(false)
            // ikut ukuran huruf HP, tapi dibatasi supaya tata letak tetap rapi
            textZoom = (resources.configuration.fontScale * 100).toInt().coerceIn(100, 115)
        }
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.host != "appassets.androidplatform.net"

            override fun onPageFinished(view: WebView, url: String?) { pushInsets() }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.onBack?window.onBack():false") { r ->
                    if (r != "true") { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
                }
            }
        })

        // Versi 1.0.1 memakai WorkManager untuk pengingat; sekarang diganti alarm yang lebih tepat waktu.
        val p = Reminders.prefs(this)
        if (!p.getBoolean("wmClean", false)) {
            try { WorkManager.getInstance(this).cancelAllWork() } catch (_: Exception) {}
            p.edit().putBoolean("wmClean", true).apply()
        }
        Reminders.schedule(this)
        applySecure()
    }

    override fun onResume() {
        super.onResume()
        isActive = true
        ref = WeakReference(this)
        lockIfNeeded()
        // Samsung kadang memutus layanan pembaca notifikasi; minta disambung lagi.
        if (NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)) {
            try { NotificationListenerService.requestRebind(ComponentName(this, NotifListener::class.java)) } catch (_: Exception) {}
        }
        js("window.onResumeApp&&onResumeApp()")
    }

    override fun onPause() {
        super.onPause()
        isActive = false
        lastPaused = System.currentTimeMillis()
        SafeWidget.updateAll(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyChrome()
        js("window.onSysTheme&&onSysTheme()")
    }

    internal fun js(code: String) = runOnUiThread { if (::web.isInitialized) web.evaluateJavascript(code, null) }

    private fun pushInsets() = js("window.setInsets&&setInsets($insetTop,$insetBottom)")

    private fun applySecure() {
        if (Reminders.prefs(this).getBoolean("lock", false)) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    // ---------- kunci sidik jari / PIN ----------
    private val auth = BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    private fun lockIfNeeded() {
        if (!Reminders.prefs(this).getBoolean("lock", false)) { web.visibility = View.VISIBLE; return }
        if (unlocked && System.currentTimeMillis() - lastPaused < 60_000) { web.visibility = View.VISIBLE; return }
        if (BiometricManager.from(this).canAuthenticate(auth) != BiometricManager.BIOMETRIC_SUCCESS) { web.visibility = View.VISIBLE; return }
        if (prompting) return
        web.visibility = View.INVISIBLE
        prompting = true
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                prompting = false; unlocked = true; web.visibility = View.VISIBLE
            }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                prompting = false; unlocked = false; finish()
            }
        })
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("Buka Hidupku")
                .setSubtitle("Gunakan sidik jari, wajah, atau PIN HP")
                .setAllowedAuthenticators(auth)
                .build()
        )
    }

    // ---------- OCR struk (ML Kit, offline) ----------
    private fun runOcr(uri: Uri) {
        try {
            val img = InputImage.fromFilePath(this, uri)
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).process(img)
                .addOnSuccessListener { res ->
                    val lines = res.textBlocks.flatMap { it.lines }
                        .sortedWith(compareBy({ (it.boundingBox?.centerY() ?: 0) / 18 }, { it.boundingBox?.left ?: 0 }))
                    val rows = ArrayList<StringBuilder>()
                    var lastY = Int.MIN_VALUE
                    for (l in lines) {
                        val y = l.boundingBox?.centerY() ?: 0
                        val h = maxOf(12, (l.boundingBox?.height() ?: 24) / 2)
                        if (rows.isEmpty() || kotlin.math.abs(y - lastY) > h) { rows.add(StringBuilder(l.text)); lastY = y }
                        else rows.last().append(' ').append(l.text)
                    }
                    js("window.onScan&&onScan(${JSONObject.quote(rows.joinToString("\n"))})")
                }
                .addOnFailureListener { js("window.onScan&&onScan(null)") }
        } catch (e: Exception) {
            js("window.onScan&&onScan(null)")
        }
    }

    private fun writeExport(uri: Uri?) {
        val content = pendingExport
        pendingExport = null
        if (uri == null || content == null) { js("window.onExported&&onExported(false)"); return }
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
            js("window.onExported&&onExported(true)")
        } catch (e: Exception) { js("window.onExported&&onExported(false)") }
    }

    private fun printHtml(html: String, title: String) {
        val w = WebView(this)
        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
                pm.print(title, view.createPrintDocumentAdapter(title),
                    PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build())
                printWeb = null
            }
        }
        printWeb = w
        w.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    /** Jembatan yang dipanggil dari JavaScript (window.Android). */
    inner class Bridge {
        private val ctx: Context get() = this@MainActivity

        @JavascriptInterface fun load(): String = Store.read(ctx)
        @JavascriptInterface fun save(json: String) {
            Store.write(ctx, json)
            SafeWidget.updateAll(ctx)
            Agenda.schedule(ctx)
        }
        @JavascriptInterface fun calPermission(): Boolean = Cal.granted(ctx)
        @JavascriptInterface fun requestCalendar() = runOnUiThread {
            if (Cal.granted(ctx)) js("window.onCalPerm&&onCalPerm(true)") else calPerm.launch(Manifest.permission.READ_CALENDAR)
        }
        @JavascriptInterface fun calEvents(from: String, to: String): String = Cal.json(ctx, from, to)
        @JavascriptInterface fun openCalEvent(eid: String) = runOnUiThread { Cal.open(ctx, eid) }

        /** Kotak masuk notifikasi, lengkap dengan usulan transaksinya (dihitung di Kotlin). */
        @JavascriptInterface fun inbox(): String {
            val arr = Store.inboxItems(ctx)
            val items = Store.items(ctx)
            for (i in 0 until arr.length()) {
                val x = arr.optJSONObject(i) ?: continue
                val tx = try { Smart.convert(x, items) } catch (e: Exception) { null } ?: continue
                x.put("tx", tx).put("dup", Smart.isDup(tx, items))
            }
            return arr.toString()
        }
        @JavascriptInterface fun clearInbox(idsJson: String) {
            val a = try { JSONArray(idsJson) } catch (e: Exception) { JSONArray() }
            val ids = (0 until a.length()).map { a.optString(it) }.toSet()
            Store.clearInbox(ctx, ids)
            val nm = NotificationManagerCompat.from(ctx)
            for (id in ids) nm.cancel(Reminders.nid(id))
        }
        @JavascriptInterface fun getPrefs(): String = Reminders.getJson(ctx)
        @JavascriptInterface fun setPrefs(json: String) {
            Reminders.setJson(ctx, json)
            runOnUiThread { applySecure(); unlocked = true }
        }
        @JavascriptInterface fun getTheme(): String = Reminders.prefs(ctx).getString("theme", "auto") ?: "auto"
        @JavascriptInterface fun setTheme(mode: String) {
            Reminders.prefs(ctx).edit().putString("theme", mode).apply()
            runOnUiThread { applyChrome() }
        }
        @JavascriptInterface fun isSystemDark(): Boolean = sysDark()
        @JavascriptInterface fun haptic(kind: String) = runOnUiThread {
            val c = when (kind) {
                "confirm" -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
                "reject" -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
                else -> HapticFeedbackConstants.CLOCK_TICK
            }
            web.performHapticFeedback(c)
        }
        @JavascriptInterface fun notifAccess(): Boolean = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(packageName)
        @JavascriptInterface fun openNotifAccess() = runOnUiThread {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        @JavascriptInterface fun notifPermission(): Boolean = (Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        @JavascriptInterface fun requestNotifPermission() = runOnUiThread {
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            else startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
        @JavascriptInterface fun batteryExempt(): Boolean =
            (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
        @SuppressLint("BatteryLife")
        @JavascriptInterface fun requestBatteryExempt() = runOnUiThread {
            try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
            catch (e: Exception) {
                try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
            }
        }
        @JavascriptInterface fun openAppSettings() = runOnUiThread {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        @JavascriptInterface fun testNotif() { Reminders.morning(ctx); Reminders.evening(ctx) }
        @JavascriptInterface fun canLock(): Boolean = BiometricManager.from(ctx).canAuthenticate(auth) == BiometricManager.BIOMETRIC_SUCCESS
        @JavascriptInterface fun scan(mode: String) = runOnUiThread {
            if (mode == "camera") {
                val dir = File(cacheDir, "scan").apply { mkdirs() }
                val f = File(dir, "struk.jpg")
                val u = FileProvider.getUriForFile(ctx, "$packageName.files", f)
                photoUri = u
                try { takePic.launch(u) } catch (e: Exception) { js("window.onScan&&onScan(null)") }
            } else pickImg.launch("image/*")
        }
        @JavascriptInterface fun exportFile(name: String, mime: String, content: String) = runOnUiThread {
            pendingExport = content
            if (mime.contains("csv")) saveCsv.launch(name) else saveJson.launch(name)
        }
        @JavascriptInterface fun importFile() = runOnUiThread {
            openDoc.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*"))
        }
        @JavascriptInterface fun print(html: String, title: String) = runOnUiThread { printHtml(html, title) }
    }
}
