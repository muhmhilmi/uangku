package id.keuangansaya.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.speech.RecognizerIntent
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
import androidx.health.connect.client.PermissionController
import androidx.webkit.WebViewAssetLoader
import androidx.work.WorkManager
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.zip.ZipInputStream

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
    private val voiceRes = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val t = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        js("window.onVoice&&onVoice(${if (t == null) "null" else JSONObject.quote(t)})")
    }
    private val hcPerm = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { g ->
        Thread { try { Health.sync(this) } catch (_: Exception) {}; js("window.onHealth&&onHealth(${g.size})") }.start()
    }
    @Volatile private var route: String? = null
    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        if (u == null) { js("window.onBackupSet&&onBackupSet(false)"); return@registerForActivityResult }
        Backup.setFolder(this, u)
        Thread { val ok = Backup.run(this, true); js("window.onBackupSet&&onBackupSet($ok)") }.start()
    }
    /** Isi yang dibagikan ke Hidupku dari aplikasi lain, menunggu diambil tampilan. */
    @Volatile private var shared: String? = null
    private val calPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { Agenda.schedule(this); SafeWidget.updateAll(this) }
        js("window.onCalPerm&&onCalPerm($granted)")
    }

    // ---------- tema ----------
    private fun sysDark() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private fun effDark() = when (Reminders.prefs(this).getString("theme", "light")) { "dark" -> true; "light" -> false; else -> sysDark() }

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
        // Tampilan v2: mulai dengan mode terang (pilihan Gelap / Ikuti HP tetap bisa diubah di Pengaturan)
        Reminders.prefs(this).let { p -> if (!p.getBoolean("uiv2", false)) p.edit().putString("theme", "light").putBoolean("uiv2", true).apply() }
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
        route = intent?.getStringExtra("route")
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra("route")?.let { r -> js("location.hash=${JSONObject.quote(r)}") }
        handleShare(intent)
    }

    // ---------- "Bagikan ke Hidupku": teks, screenshot, PDF, ekspor chat WhatsApp ----------
    private fun deliver(o: JSONObject) {
        shared = o.toString()
        js("window.onShared&&onShared()")
    }

    private fun nameOf(uri: Uri): String = try {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: ""
    } catch (e: Exception) { "" }

    private fun readText(uri: Uri, max: Int = 3_000_000): String? = try {
        contentResolver.openInputStream(uri)?.use { ins ->
            val buf = ByteArray(max); var n = 0
            while (n < max) { val r = ins.read(buf, n, max - n); if (r <= 0) break; n += r }
            String(buf, 0, n, Charsets.UTF_8)
        }
    } catch (e: Exception) { null }

    private fun readZipTxt(uri: Uri): String? = try {
        contentResolver.openInputStream(uri)?.use { ins ->
            ZipInputStream(ins).use { z ->
                var e = z.nextEntry; var out: String? = null
                while (e != null) {
                    if (!e.isDirectory && e.name.lowercase().endsWith(".txt")) { out = z.readBytes().toString(Charsets.UTF_8); break }
                    e = z.nextEntry
                }
                out
            }
        }
    } catch (e: Exception) { null }

    private fun handleShare(i: Intent?) {
        if (i == null) return
        val act = i.action
        if (act != Intent.ACTION_SEND && act != Intent.ACTION_SEND_MULTIPLE) return
        i.action = null // jangan diproses dua kali saat layar diputar
        val type = i.type ?: ""
        @Suppress("DEPRECATION")
        val uris: List<Uri> = if (act == Intent.ACTION_SEND_MULTIPLE)
            i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
        else listOfNotNull(i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        val txt = i.getStringExtra(Intent.EXTRA_TEXT) ?: ""
        val subj = i.getStringExtra(Intent.EXTRA_SUBJECT) ?: ""
        Thread {
            try {
                val o = JSONObject().put("subject", subj)
                val mimeOf = { u: Uri -> contentResolver.getType(u) ?: type }
                val txtUri = uris.firstOrNull { mimeOf(it).startsWith("text/") || nameOf(it).lowercase().endsWith(".txt") }
                val zipUri = uris.firstOrNull { mimeOf(it).contains("zip") || nameOf(it).lowercase().endsWith(".zip") }
                val pdfUri = uris.firstOrNull { mimeOf(it) == "application/pdf" || nameOf(it).lowercase().endsWith(".pdf") }
                val imgs = uris.filter { mimeOf(it).startsWith("image/") }
                when {
                    txtUri != null || zipUri != null -> {
                        val u = txtUri ?: zipUri!!
                        val body = if (txtUri != null) readText(u) else readZipTxt(u)
                        if (body == null) o.put("kind", "error").put("msg", "Berkas tidak bisa dibaca")
                        else o.put("kind", "file").put("name", nameOf(u)).put("text", body).put("src", "share")
                    }
                    pdfUri != null -> o.put("kind", "text").put("text", pdfText(pdfUri)).put("src", "pdf").put("name", nameOf(pdfUri))
                    imgs.isNotEmpty() -> o.put("kind", "text").put("text", imgs.take(5).joinToString("\n\n") { ocrUri(it) }).put("src", "ocr")
                    txt.isNotBlank() -> o.put("kind", "text").put("text", txt).put("src", "share")
                    else -> o.put("kind", "error").put("msg", "Tidak ada isi yang bisa dibaca")
                }
                if (o.optString("kind") == "text" && o.optString("text").isBlank()) o.put("kind", "error").put("msg", "Tidak ada teks yang terbaca")
                deliver(o)
            } catch (e: Exception) {
                deliver(JSONObject().put("kind", "error").put("msg", "Gagal membaca isi yang dibagikan"))
            }
        }.start()
    }

    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** Menyusun hasil OCR per baris (kiri ke kanan, atas ke bawah). */
    private fun rowsOf(res: Text): String {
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
        return rows.joinToString("\n")
    }

    /** OCR sinkron, hanya dipanggil dari thread latar. */
    private fun ocrUri(u: Uri): String = try { rowsOf(Tasks.await(recognizer.process(InputImage.fromFilePath(this, u)))) } catch (e: Exception) { "" }

    private fun pdfText(u: Uri): String {
        val f = File(cacheDir, "share.pdf")
        val sb = StringBuilder()
        try {
            val ins = contentResolver.openInputStream(u) ?: return ""
            ins.use { input -> f.outputStream().use { input.copyTo(it) } }
            val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            val r = PdfRenderer(pfd)
            try {
                for (i in 0 until minOf(r.pageCount, 6)) {
                    val pg = r.openPage(i)
                    try {
                        val w = 1240
                        val h = (w.toFloat() * pg.height / pg.width).toInt().coerceIn(200, 3600)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        pg.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val t = try { rowsOf(Tasks.await(recognizer.process(InputImage.fromBitmap(bmp, 0)))) } catch (e: Exception) { "" }
                        bmp.recycle()
                        if (t.isNotBlank()) sb.append(t).append("\n\n")
                    } finally { pg.close() }
                }
            } finally { r.close(); pfd.close() }
        } catch (e: Exception) {
        } finally { f.delete() }
        return sb.toString().trim()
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
        val app = applicationContext
        Thread { try { Backup.run(app) } catch (_: Exception) {} }.start()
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
            recognizer.process(InputImage.fromFilePath(this, uri))
                .addOnSuccessListener { res -> js("window.onScan&&onScan(${JSONObject.quote(rowsOf(res))})") }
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
        @JavascriptInterface fun getTheme(): String = Reminders.prefs(ctx).getString("theme", "light") ?: "light"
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

        // ---------- chat, tangkapan, suara ----------
        @JavascriptInterface fun chats(): String = Chats.all(ctx).toString()
        @JavascriptInterface fun chatDiag(): String = Chats.diag(ctx)
        @JavascriptInterface fun clearChats(key: String) = Chats.clear(ctx, key.ifBlank { null })
        @JavascriptInterface fun canOpenChat(key: String): Boolean = Chats.intents.containsKey(key)
        @JavascriptInterface fun openChat(key: String, pkg: String) = runOnUiThread {
            val pi = Chats.intents[key]
            val ok = try {
                if (pi == null) false
                else {
                    if (Build.VERSION.SDK_INT >= 34) {
                        val opts = android.app.ActivityOptions.makeBasic()
                            .setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                        pi.send(ctx, 0, null, null, null, null, opts.toBundle())
                    } else pi.send()
                    true
                }
            } catch (e: Exception) { false }
            if (!ok) {
                val li = if (pkg.isNotBlank()) packageManager.getLaunchIntentForPackage(pkg) else null
                if (li != null) startActivity(li) else js("window.toastMsg&&toastMsg('Buka chatnya langsung dari aplikasinya')")
            }
        }
        @JavascriptInterface fun copy(text: String) = runOnUiThread {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Hidupku", text))
        }
        // ---------- cadangan otomatis, mode fokus, status baca chat ----------
        @JavascriptInterface fun backupInfo(): String = Backup.info(ctx)
        @JavascriptInterface fun pickBackupFolder() = runOnUiThread { try { pickTree.launch(null) } catch (e: Exception) { js("window.toastMsg&&toastMsg('Pemilih folder tidak tersedia')") } }
        @JavascriptInterface fun backupNow() { Thread { val ok = Backup.run(ctx, true); js("window.onBackupSet&&onBackupSet($ok)") }.start() }
        @JavascriptInterface fun backupOff() = Backup.off(ctx)
        @JavascriptInterface fun focusState(): String = Focus.state(ctx)
        @JavascriptInterface fun focusStart(id: String, title: String) = Focus.start(ctx, id, title)
        @JavascriptInterface fun focusEnd(done: Boolean): Int { val m = Focus.end(ctx, done); Agenda.schedule(ctx); return m }
        @JavascriptInterface fun chatRead(): String = Chats.readMap(ctx)
        @JavascriptInterface fun takeRoute(): String { val r = route ?: ""; route = null; return r }

        // ---------- kesehatan (Health Connect) & waktu layar ----------
        @JavascriptInterface fun healthStatus(): String = try { Health.status(ctx) } catch (e: Exception) { "{\"sdk\":1}" }
        @JavascriptInterface fun healthCache(): String = Health.cache(ctx).toString()
        @JavascriptInterface fun requestHealth() = runOnUiThread {
            try { hcPerm.launch(Health.PERMS) } catch (e: Exception) { js("window.toastMsg&&toastMsg('Health Connect belum siap di HP ini')") }
        }
        @JavascriptInterface fun syncHealth() { Thread { try { Health.sync(ctx) } catch (_: Exception) {}; js("window.onHealth&&onHealth(-1)") }.start() }
        @JavascriptInterface fun openHealthInstall() = runOnUiThread {
            try { startActivity(Health.installIntent()) } catch (e: Exception) {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${Health.PROVIDER}"))) } catch (_: Exception) { js("window.toastMsg&&toastMsg('Cari Health Connect di Play Store')") }
            }
        }
        @JavascriptInterface fun openHealthSettings() = runOnUiThread {
            try { startActivity(Health.settingsIntent()) } catch (e: Exception) { js("window.toastMsg&&toastMsg('Buka aplikasi Health Connect')") }
        }
        @JavascriptInterface fun usageAccess(): Boolean = Usage.granted(ctx)
        @JavascriptInterface fun openUsageAccess() = runOnUiThread {
            try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:$packageName"))) }
            catch (e: Exception) { try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } catch (_: Exception) {} }
        }
        @JavascriptInterface fun usage(days: Int): String = try { Usage.json(ctx, days.coerceIn(1, 30)) } catch (e: Exception) { "null" }
        @JavascriptInterface fun takeShared(): String { val s = shared ?: ""; shared = null; return s }
        @JavascriptInterface fun canVoice(): Boolean =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).resolveActivity(packageManager) != null
        @JavascriptInterface fun voice() = runOnUiThread {
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID")
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Ucapkan apa saja")
            try { voiceRes.launch(i) } catch (e: Exception) { js("window.onVoice&&onVoice(null,'none')") }
        }
    }
}
