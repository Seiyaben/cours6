package fr.coursadaptes.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.WebViewAssetLoader

/**
 * L'application affiche la même interface que la page web (fichier assets/app.html),
 * servie localement, et la relie à Android par le pont [Bridge].
 */
class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var bridge: Bridge
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingText: String? = null

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        fileCallback?.onReceiveValue(uris.toTypedArray())
        fileCallback = null
    }

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** Android 13+ : demande d'afficher les notifications (avancement de la création d'un cours). */
    fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private val createFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val text = pendingText
        pendingText = null
        if (uri != null && text != null) {
            runCatching { contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) } }
                .onSuccess { Toast.makeText(this, "Fichier enregistré", Toast.LENGTH_SHORT).show() }
                .onFailure { Toast.makeText(this, "Impossible d'enregistrer le fichier", Toast.LENGTH_LONG).show() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        setContentView(webView)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            textZoom = 100
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                assetLoader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == APP_HOST) return false
                // Les liens vers d'autres sites s'ouvrent dans le navigateur.
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val types = params.acceptTypes.filter { it.isNotBlank() }.map {
                    when {
                        it.startsWith(".json") || it == "application/json" -> "application/json"
                        else -> it
                    }
                }.ifEmpty { listOf("*/*") }
                // Certains gestionnaires de fichiers ne reconnaissent pas le type JSON : on autorise aussi le texte.
                val all = if ("application/json" in types) types + listOf("text/plain", "application/octet-stream") else types
                return runCatching { pickFiles.launch(all.distinct().toTypedArray()); true }
                    .getOrElse { fileCallback = null; false }
            }
        }

        Examples.seedIfNeeded(this)
        // L'application ne crée plus de cours : on efface la clé API Claude si elle avait été enregistrée.
        runCatching { Secrets(this).apiKey = null }
        lateinit var b: Bridge
        val store = SyncedStore(this) { b.notifyChanged() }
        b = Bridge(this, webView, store, Secrets(this))
        bridge = b
        bridge.attachGeneration()
        // Vérification des nouveaux cours en arrière-plan (si le partage est actif).
        NewLessons.schedule(this)
        if (store.config() != null && NewLessons.enabled(this)) askNotificationPermission()
        webView.addJavascriptInterface(bridge, "Android")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        if (savedInstanceState != null) webView.restoreState(savedInstanceState)
        else webView.loadUrl("https://$APP_HOST/assets/app.html")
    }

    // Synchronisation avec Firebase : à l'ouverture, puis toutes les 2 minutes.
    private val handler = Handler(Looper.getMainLooper())
    private val periodicSync = object : Runnable {
        override fun run() { bridge.syncInBackground(); handler.postDelayed(this, 120_000) }
    }
    override fun onResume() { super.onResume(); handler.post(periodicSync) }
    override fun onPause() { handler.removeCallbacks(periodicSync); super.onPause() }

    fun saveTextFile(name: String, text: String) {
        pendingText = text
        createFile.launch(name)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        bridge.detachGeneration()
        bridge.shutdown()
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val APP_HOST = "appassets.androidplatform.net"
    }
}
