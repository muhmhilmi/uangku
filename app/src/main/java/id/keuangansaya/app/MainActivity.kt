package id.keuangansaya.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private var photoUri: Uri? = null
    private var pendingExport: String? = null
    private var printWeb: WebView? = null
    private var unlocked = false
    private var lastPaused = 0L
    private var prompting = false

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

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val bg = if (dark) Color.parseColor("#070C0A") else Color.parseColor("#EFF2EE")
        window.decorView.setBackgroundColor(bg)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web = WebView(this)
        web.setBackgroundColor(bg)
        val root = FrameLayout(this)
        root.setBackgroundColor(bg)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(false)
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.host != "appassets.androidplatform.net"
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

        Reminders.schedule(this)
        applySecure()
    }

    override fun onResume() {
        super.onResume()
        lockIfNeeded()
        js("window.onResumeApp&&onResumeApp()")
    }

    override fun onPause() {
        super.onPause()
        lastPaused = System.currentTimeMillis()
        SafeWidget.updateAll(this)
    }

    private fun js(code: String) = runOnUiThread { if (::web.isInitialized) web.evaluateJavascript(code, null) }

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
                .setTitle("Buka Keuangan saya")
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
                    // gabungkan potongan teks yang sebaris (label "TOTAL" dan angkanya sering terpisah)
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
        }
        @JavascriptInterface fun inbox(): String = Store.read(ctx, "inbox.json")
        @JavascriptInterface fun clearInbox(idsJson: String) {
            val a = try { JSONArray(idsJson) } catch (e: Exception) { JSONArray() }
            Store.clearInbox(ctx, (0 until a.length()).map { a.optString(it) }.toSet())
        }
        @JavascriptInterface fun getPrefs(): String = Reminders.getJson(ctx)
        @JavascriptInterface fun setPrefs(json: String) {
            Reminders.setJson(ctx, json)
            runOnUiThread { applySecure(); unlocked = true }
        }
        @JavascriptInterface fun notifAccess(): Boolean = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(packageName)
        @JavascriptInterface fun openNotifAccess() = runOnUiThread {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        @JavascriptInterface fun notifPermission(): Boolean = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        @JavascriptInterface fun requestNotifPermission() = runOnUiThread {
            if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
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
