package com.p2proom.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import com.p2proom.app.nearby.FileStorageHelper
import com.p2proom.app.nearby.NearbyCoordinator
import com.p2proom.app.nearby.NearbyTransferService
import com.p2proom.app.nearby.PermissionsHelper
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var errorPanel: LinearLayout
    private lateinit var errorDetailText: TextView
    private lateinit var coordinator: NearbyCoordinator
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermission: PermissionRequest? = null
    private var lastLoadError: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val watchdogRunnable = Runnable { checkWebAppMounted() }

    private val nearbyPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        coordinator.emitState()
    }

    private val webMediaPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val req = pendingWebPermission
        pendingWebPermission = null
        if (req != null) {
            val allGranted = grants.values.all { it }
            if (allGranted) req.grant(req.resources) else req.deny()
        }
    }

    private val webFileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val cb = fileUploadCallback
        fileUploadCallback = null
        if (cb == null) return@registerForActivityResult
        val data = result.data
        val uris = mutableListOf<Uri>()
        if (result.resultCode == RESULT_OK && data != null) {
            data.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { uris.add(it) }
                }
            } ?: data.data?.let { uris.add(it) }
        }
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val nativeFilesPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        val files = uris.mapNotNull { FileStorageHelper.resolveFileDescriptor(this, it) }
        coordinator.transferEngine.queueOutgoingFiles(files)
    }

    private val nativeMediaPicker = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 50),
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        val files = uris.mapNotNull { FileStorageHelper.resolveFileDescriptor(this, it) }
        coordinator.transferEngine.queueOutgoingFiles(files)
    }

    private val nativeFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri == null) return@registerForActivityResult
        val files = FileStorageHelper.collectFolderFiles(this, treeUri)
        if (files.isEmpty()) {
            coordinator.emitToast("Selected folder has no files.", "info")
        } else {
            coordinator.transferEngine.queueOutgoingFiles(files)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        NearbyTransferService.ensureChannel(this)

        coordinator = NearbyCoordinator(this) { event ->
            emitEventToWeb(event)
        }

        val isSystemDark =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val initialBg = Color.parseColor(if (isSystemDark) "#0F121A" else "#F6F8FE")

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(initialBg)
        }

        webView = WebView(this).apply {
            setBackgroundColor(initialBg)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        errorPanel = buildErrorPanel(isSystemDark)
        rootContainer.addView(webView)
        rootContainer.addView(errorPanel)
        setContentView(rootContainer)

        // Apply edge-to-edge padding for system bars & cutout on root container
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.addJavascriptInterface(P2PNativeBridge(this, coordinator), "P2PNative")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val res = assetLoader.shouldInterceptRequest(request.url) ?: return null
                val path = request.url.path.orEmpty().lowercase()
                val mime = when {
                    path.endsWith(".html") -> "text/html"
                    path.endsWith(".js") || path.endsWith(".mjs") -> "application/javascript"
                    path.endsWith(".css") -> "text/css"
                    path.endsWith(".svg") -> "image/svg+xml"
                    path.endsWith(".png") -> "image/png"
                    path.endsWith(".json") -> "application/json"
                    else -> res.mimeType
                }
                val encoding = if (mime == "text/html" || mime == "application/javascript" || mime == "text/css" || mime == "application/json" || mime == "image/svg+xml") {
                    "UTF-8"
                } else {
                    res.encoding
                }
                val data = res.data
                return if (res.statusCode in 100..599) {
                    WebResourceResponse(
                        mime,
                        encoding,
                        res.statusCode,
                        res.reasonPhrase?.takeIf { it.isNotBlank() } ?: "OK",
                        res.responseHeaders,
                        data,
                    )
                } else {
                    WebResourceResponse(mime, encoding, data)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                coordinator.emitState()
                mainHandler.removeCallbacks(watchdogRunnable)
                mainHandler.postDelayed(watchdogRunnable, 5_000L)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                super.onReceivedError(view, request, error)
                val detail = "Load error ${error?.errorCode}: ${error?.description} (${request?.url})"
                Log.e(WEB_LOG_TAG, detail)
                if (request?.isForMainFrame == true) {
                    lastLoadError = detail
                    showErrorPanel(detail)
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                val detail = "HTTP ${errorResponse?.statusCode} loading ${request?.url}"
                Log.e(WEB_LOG_TAG, detail)
                if (request?.isForMainFrame == true) {
                    lastLoadError = detail
                    showErrorPanel(detail)
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                Log.e(WEB_LOG_TAG, "WebView render process gone (didCrash=${detail?.didCrash()})")
                lastLoadError = "Display process stopped. Close and reopen the app to reload."
                showErrorPanel(lastLoadError!!)
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                consoleMessage ?: return super.onConsoleMessage(null)
                val line = "${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})"
                when (consoleMessage.messageLevel()) {
                    ConsoleMessage.MessageLevel.ERROR -> {
                        Log.e(WEB_LOG_TAG, line)
                        if (lastLoadError == null) lastLoadError = line
                    }
                    ConsoleMessage.MessageLevel.WARNING -> Log.w(WEB_LOG_TAG, line)
                    else -> Log.d(WEB_LOG_TAG, line)
                }
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                val needed = mutableListOf<String>()
                if (request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    needed.add(Manifest.permission.CAMERA)
                }
                if (request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    needed.add(Manifest.permission.RECORD_AUDIO)
                }
                if (needed.isEmpty()) {
                    request.grant(request.resources)
                } else {
                    pendingWebPermission = request
                    webMediaPermissionsLauncher.launch(needed.toTypedArray())
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "*/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
                runCatching {
                    webFileChooserLauncher.launch(intent)
                }.onFailure {
                    fileUploadCallback?.onReceiveValue(null)
                    fileUploadCallback = null
                    return false
                }
                return true
            }
        }

        // Load bundled P2P Room web app using external ./assets/* files (pure script-src 'self', no inline hash)
        loadAppUrl()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        finish()
                    }
                }
            },
        )

        handleShareIntent(intent)
    }

    private fun loadAppUrl() {
        lastLoadError = null
        errorPanel.visibility = View.GONE
        webView.visibility = View.VISIBLE
        mainHandler.removeCallbacks(watchdogRunnable)
        webView.loadUrl(APP_ENTRY_URL)
        mainHandler.postDelayed(watchdogRunnable, 6_000L)
    }

    private fun checkWebAppMounted() {
        if (isFinishing || isDestroyed) return
        webView.evaluateJavascript(
            "(function(){var r=document.getElementById('root');return r?r.childElementCount:-1;})()",
        ) { result ->
            val count = result?.trim()?.toIntOrNull() ?: -1
            if (count <= 0) {
                val detail = lastLoadError
                    ?: "App UI did not finish starting (root=$count). Try updating Android System WebView or tap Reload."
                showErrorPanel(detail)
            } else {
                errorPanel.visibility = View.GONE
            }
        }
    }

    private fun buildErrorPanel(isDark: Boolean): LinearLayout {
        val bg = Color.parseColor(if (isDark) "#0F121A" else "#F6F8FE")
        val fg = Color.parseColor(if (isDark) "#EDF0FA" else "#161B29")
        val muted = Color.parseColor(if (isDark) "#B3BCD4" else "#4B556B")
        val card = Color.parseColor(if (isDark) "#181D29" else "#FFFFFF")

        val title = TextView(this).apply {
            text = "Could not open P2P Room"
            textSize = 18f
            setTextColor(fg)
            setPadding(0, 0, 0, 12)
        }
        errorDetailText = TextView(this).apply {
            text = ""
            textSize = 13f
            setTextColor(muted)
            setBackgroundColor(card)
            setPadding(28, 24, 28, 24)
        }
        val reloadBtn = Button(this).apply {
            text = "Reload"
            setOnClickListener { loadAppUrl() }
        }
        val btnWrap = LinearLayout(this).apply {
            setPadding(0, 32, 0, 0)
            addView(reloadBtn)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(bg)
            setPadding(56, 56, 56, 56)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(title)
            addView(errorDetailText)
            addView(btnWrap)
        }
    }

    private fun showErrorPanel(detail: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            errorDetailText.text = detail
            errorPanel.visibility = View.VISIBLE
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        coordinator.emitState()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(watchdogRunnable)
        coordinator.destroy()
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val WEB_LOG_TAG = "P2PRoomWeb"
        private const val APP_ENTRY_URL = "https://appassets.androidplatform.net/index.html"
    }

    fun requestNearbyPermissions() {
        val required = PermissionsHelper.requiredNearbyPermissions().toTypedArray()
        nearbyPermissionsLauncher.launch(required)
    }

    fun launchFilePicker() {
        nativeFilesPicker.launch(arrayOf("*/*"))
    }

    fun launchMediaPicker() {
        nativeMediaPicker.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
        )
    }

    fun launchFolderPicker() {
        nativeFolderPicker.launch(null)
    }

    fun applySystemBarTheme(bgHex: String, isDark: Boolean) {
        val color = runCatching { Color.parseColor(bgHex) }.getOrDefault(
            if (isDark) Color.parseColor("#181D29") else Color.WHITE,
        )
        window.statusBarColor = color
        window.navigationBarColor = color
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isDark
        controller.isAppearanceLightNavigationBars = !isDark
    }

    private fun handleShareIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) {
                    FileStorageHelper.resolveFileDescriptor(this, uri)?.let { desc ->
                        coordinator.queueSharedFiles(listOf(desc))
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!uris.isNullOrEmpty()) {
                    val files = uris.mapNotNull { FileStorageHelper.resolveFileDescriptor(this, it) }
                    coordinator.queueSharedFiles(files)
                }
            }
        }
    }

    private fun emitEventToWeb(event: JSONObject) {
        val escaped = JSONObject.quote(event.toString())
        val js = "window.__p2pNativeEvent && window.__p2pNativeEvent($escaped);"
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(js, null)
            }
        }
    }
}
