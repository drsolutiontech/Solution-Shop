package com.solutionshop.app

import android.Manifest
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import androidx.core.app.NotificationManagerCompat
import android.app.PendingIntent
import com.journeyapps.barcodescanner.ScanOptions
import com.journeyapps.barcodescanner.ScanContract
import android.widget.LinearLayout
import android.widget.EditText
import android.webkit.WebStorage
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.animation.OvershootInterpolator
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout

/** Solution Shop, test version: asks for the site URL on every start. */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var offlineLayout: View
    private lateinit var offlineMessage: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var swipeRefresh: SwipeRefreshLayout

    private lateinit var setupLayout: View
    private lateinit var serverUrlInput: EditText
    private lateinit var recentList: LinearLayout
    private var serverUrl: String = ""
    private val googleLogin by lazy { GoogleLogin(this, webView) }
    private var inPayment = false
    private var loadFailed = false

    private var cameraFile: File? = null
    private var cameraUri: Uri? = null
    private var pendingChooser: WebChromeClient.FileChooserParams? = null
    private var pendingDownload: (() -> Unit)? = null

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let {
            serverUrlInput.setText(it)
            saveServerUrlFromInput()
        }
    }

    private val preferences by lazy {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            pendingChooser?.let { openChooser(it, granted) }
            pendingChooser = null
        }

    private val storagePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) pendingDownload?.invoke() else toast("Storage permission denied")
            pendingDownload = null
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                toast("Notifications are off. Allow them in Android settings to receive site alerts.")
            }
        }

    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    /** Delivers the file(s) picked for <input type="file"> elements (uploads, gallery, avatar). */
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback
            filePathCallback = null
            if (callback == null) return@registerForActivityResult

            if (result.resultCode != RESULT_OK) {
                callback.onReceiveValue(null)
                return@registerForActivityResult
            }

            val uris = mutableListOf<Uri>()
            val data = result.data
            data?.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { uris.add(it) }
                }
            }
            if (uris.isEmpty()) {
                data?.data?.let { uris.add(it) }
            }
            // The camera returns no data: the photo is in the file we gave it.
            if (uris.isEmpty() && (cameraFile?.length() ?: 0L) > 0L) {
                cameraUri?.let { uris.add(it) }
            }
            callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        offlineLayout = findViewById(R.id.offlineLayout)
        offlineMessage = findViewById(R.id.offlineMessage)
        progressBar = findViewById(R.id.loadProgress)
        swipeRefresh = findViewById(R.id.swipeRefresh)

        setupLayout = findViewById(R.id.setupLayout)
        serverUrlInput = findViewById(R.id.serverUrlInput)
        recentList = findViewById(R.id.recentList)
        serverUrl = preferences.getString(KEY_SERVER_URL, "").orEmpty()

        findViewById<Button>(R.id.scanButton).setOnClickListener {
            scanLauncher.launch(
                ScanOptions()
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("Scan the site QR code")
                    .setBeepEnabled(false)
                    .setOrientationLocked(false)
            )
        }

        findViewById<Button>(R.id.clearButton).setOnClickListener {
            clearSiteData()
        }

        findViewById<Button>(R.id.changeServerButton).setOnClickListener {
            showServerSetup()
        }

        findViewById<Button>(R.id.saveServerButton).setOnClickListener {
            saveServerUrlFromInput()
        }


        findViewById<Button>(R.id.retryButton).setOnClickListener {
            loadStartPage()
        }

        swipeRefresh.setOnRefreshListener {
            if (isOnline()) {
                webView.reload()
            } else {
                showOffline(getString(R.string.offline_message))
            }
        }

        setupWebView()
        setupBackNavigation()
        if (!openFromLink(intent)) showServerSetup() // ask on every start

        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= 33 && !hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        // Keep the logo on screen briefly while the site starts loading.
        val splash = findViewById<View>(R.id.splash)
        playIntro(splash)
        splash.postDelayed({
            splash.animate().alpha(0f).setDuration(400).withEndAction {
                splash.visibility = View.GONE
            }
        }, 4600)
    }

    /* ------------------------------------------------------------------ */

    /** The app is already open and the user tapped "Continue in app" again. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFromLink(intent)
    }

    /** Handles solutionshop://open?path=/some/page */
    private fun openFromLink(intent: Intent?): Boolean {
        val link = intent?.data ?: return false
        if (link.scheme != "solutionshop" || serverUrl.isBlank()) return false
        val path = link.getQueryParameter("path") ?: "/"
        // Only paths on the shop's own domain.
        if (!path.startsWith("/") || path.startsWith("//")) return false
        if (!isOnline()) return false
        showWebView()
        webView.loadUrl(serverUrl.trimEnd('/') + path)
        return true
    }

    /** Logo pops and spins in, then the name and tagline slide up. */
    private fun playIntro(splash: View) {
        val logo = splash.findViewById<View>(R.id.introLogo)
        logo.alpha = 0f
        logo.scaleX = 0.2f
        logo.scaleY = 0.2f
        logo.rotation = -180f
        logo.animate().alpha(1f).scaleX(1f).scaleY(1f).rotation(0f)
            .setDuration(1400)
            .setInterpolator(OvershootInterpolator(1.2f))
            .withEndAction {
                logo.animate().alpha(1f).scaleX(1.07f).scaleY(1.07f).setDuration(1200).withEndAction {
                    logo.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(1200)
                }
            }

        listOf(R.id.introName to 900L, R.id.introTagline to 1600L, R.id.introPromise to 2400L)
            .forEach { (id, delay) ->
                val text = splash.findViewById<TextView>(id)
                text.alpha = 0f
                text.translationY = 80f
                text.animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(800)
            }
    }

    private fun setupWebView() {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            cacheMode = WebSettings.LOAD_DEFAULT
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
        }

        webView.webViewClient = object : WebViewClient() {

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                progressBar.visibility = View.VISIBLE
                loadFailed = false
                val host = Uri.parse(url.orEmpty()).host.orEmpty()
                if (isOwnHost(host)) inPayment = false
                else if (isPaymentHost(host)) inPayment = true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                progressBar.visibility = View.GONE
                swipeRefresh.isRefreshing = false
                if (!loadFailed && setupLayout.visibility != View.VISIBLE && url != "about:blank") {
                    showWebView()
                }
            }

            /** Main-frame failures only (no connection, DNS, server unreachable) -> our offline screen. */
            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    loadFailed = true
                    showOffline(error?.description?.toString() ?: getString(R.string.offline_message))
                }
            }

            /** Links to other domains/apps (WhatsApp, YouTube app, tel:, mailto:) open externally. */
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                // tel:, mailto:, whatsapp: and similar links belong to other apps.
                if (url.scheme != "http" && url.scheme != "https") {
                    openExternal(url)
                    return true
                }
                val host = url.host.orEmpty()
                // The website's "Continue with Google" button opens the phone's account picker.
                if (isOwnHost(host) && url.path == "/auth/google") {
                    googleLogin.start()
                    return true
                }
                return when {
                    isOwnHost(host) -> {
                        inPayment = false
                        false
                    }
                    isPaymentHost(host) -> {
                        inPayment = true
                        false
                    }
                    // Bank verification pages can be on any domain.
                    inPayment -> false
                    else -> {
                        openExternal(url)
                        true
                    }
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                // Cancel any previous picker request first.
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                if (fileChooserParams == null) {
                    this@MainActivity.filePathCallback = null
                    return false
                }

                if (wantsImage(fileChooserParams) && !hasPermission(Manifest.permission.CAMERA)) {
                    pendingChooser = fileChooserParams
                    cameraPermission.launch(Manifest.permission.CAMERA)
                } else {
                    openChooser(fileChooserParams, wantsImage(fileChooserParams))
                }
                return true
            }
        }

        webView.setDownloadListener { url, userAgent, disposition, mimeType, _ ->
            val start = { download(url, userAgent, disposition, mimeType) }
            if (Build.VERSION.SDK_INT < 29 && !hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                pendingDownload = start
                storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                start()
            }
        }

        // Lets the shop site call: SolutionShop.notify("Title", "Message")
        webView.addJavascriptInterface(Bridge(), "SolutionShop")
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (setupLayout.visibility != View.VISIBLE && webView.canGoBack()) {
                    showWebView()
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })
    }

    /* ------------------------------------------------------------------ */

    private fun loadStartPage() {
        if (serverUrl.isBlank()) {
            showServerSetup()
        } else if (!isOnline()) {
            showOffline(getString(R.string.offline_message))
        } else {
            showWebView()
            webView.loadUrl(serverUrl)
        }
    }

    private fun showServerSetup() {
        swipeRefresh.isRefreshing = false
        progressBar.visibility = View.GONE
        webView.visibility = View.GONE
        offlineLayout.visibility = View.GONE
        setupLayout.visibility = View.VISIBLE

        serverUrlInput.setText(serverUrl)
        serverUrlInput.setSelection(serverUrlInput.text.length)
        serverUrlInput.requestFocus()
        showRecent()
    }

    private fun saveServerUrlFromInput() {
        val normalized = normalizeServerUrl(serverUrlInput.text.toString())

        if (normalized == null) {
            Toast.makeText(
                this,
                getString(R.string.invalid_server_url),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        serverUrl = normalized
        val recent = (listOf(serverUrl) + recentUrls()).distinct().take(5)
        preferences.edit()
            .putString(KEY_SERVER_URL, serverUrl)
            .putString(KEY_RECENT, recent.joinToString("\n"))
            .apply()
        inPayment = false

        serverUrlInput.clearFocus()

        if (isOnline()) {
            showWebView()
            webView.loadUrl(serverUrl)
            AppUpdater(this, serverUrl).check()
        } else {
            showOffline(getString(R.string.offline_message))
        }
    }

    private fun normalizeServerUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val hasScheme = trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)

        if (hasScheme) {
            val parsed = Uri.parse(trimmed)
            if (parsed.host.isNullOrBlank()) return null
            return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
        }

        val firstSegment = trimmed.substringBefore("/")
        val looksLocal = firstSegment.equals("localhost", ignoreCase = true) ||
            firstSegment.startsWith("127.") ||
            firstSegment.startsWith("10.") ||
            firstSegment.startsWith("172.") ||
            firstSegment.startsWith("192.168.") ||
            firstSegment.contains(":")

        val withScheme = if (looksLocal) {
            "http://$trimmed"
        } else {
            "https://$trimmed"
        }

        val parsed = Uri.parse(withScheme)
        if (parsed.host.isNullOrBlank()) return null

        return if (withScheme.endsWith("/")) withScheme else "$withScheme/"
    }

    private fun isOwnHost(host: String): Boolean {
        val own = Uri.parse(serverUrl).host.orEmpty().removePrefix("www.")
        // Blank hosts must never pass the bridge's same-site check.
        if (own.isBlank() || host.isBlank()) return false
        return host.removePrefix("www.").equals(own, ignoreCase = true)
    }

    private fun showWebView() {
        webView.visibility = View.VISIBLE
        offlineLayout.visibility = View.GONE
        setupLayout.visibility = View.GONE
    }

    private fun showOffline(message: String) {
        swipeRefresh.isRefreshing = false
        progressBar.visibility = View.GONE
        webView.visibility = View.GONE
        setupLayout.visibility = View.GONE
        offlineLayout.visibility = View.VISIBLE
        offlineMessage.text = message
    }

    private fun openExternal(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: ActivityNotFoundException) {
            toast("No app can open this link")
        }
    }

    private fun isOnline(): Boolean {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false

        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun recentUrls(): List<String> =
        preferences.getString(KEY_RECENT, "").orEmpty().split("\n").filter { it.isNotBlank() }

    private fun showRecent() {
        recentList.removeAllViews()
        recentUrls().forEach { url ->
            val button = Button(this)
            button.text = url
            button.isAllCaps = false
            button.setOnClickListener {
                serverUrlInput.setText(url)
                saveServerUrlFromInput()
            }
            recentList.addView(button)
        }
    }

    private fun clearSiteData() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        webView.clearCache(true)
        webView.clearFormData()
        webView.clearHistory()
        toast("Cache and cookies cleared")
    }

    private fun isPaymentHost(host: String): Boolean =
        PAYMENT_DOMAINS
            .any { host.equals(it, ignoreCase = true) || host.endsWith(".$it", ignoreCase = true) }

    private fun wantsImage(params: WebChromeClient.FileChooserParams): Boolean {
        val types = params.acceptTypes.filter { it.isNotBlank() }
        return types.isEmpty() || types.any {
            it.startsWith("image/") || it.lowercase() in listOf(".jpg", ".jpeg", ".png", ".webp")
        }
    }

    private fun openChooser(params: WebChromeClient.FileChooserParams, withCamera: Boolean) {
        val pick = params.createIntent()
        if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
            pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        val chooser = Intent.createChooser(pick, "Choose file")

        cameraFile = null
        cameraUri = null
        if (withCamera) {
            val file = File.createTempFile("photo_", ".jpg", cacheDir)
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            cameraFile = file
            cameraUri = uri
            val camera = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                .putExtra(MediaStore.EXTRA_OUTPUT, uri)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camera))
        }

        try {
            fileChooserLauncher.launch(chooser)
        } catch (e: ActivityNotFoundException) {
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
        }
    }

    private fun download(url: String, userAgent: String?, disposition: String?, mimeType: String?) {
        if (!URLUtil.isNetworkUrl(url)) {
            toast("This type of download is not supported yet")
            return
        }
        val name = URLUtil.guessFileName(url, disposition, mimeType)
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle(name)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
        CookieManager.getInstance().getCookie(url)?.let { request.addRequestHeader("Cookie", it) }
        userAgent?.let { request.addRequestHeader("User-Agent", it) }
        (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
        toast("Downloading $name")
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Site alerts", NotificationManager.IMPORTANCE_HIGH)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    inner class Bridge {
        @JavascriptInterface
        fun googleSignIn(nonce: String, csrf: String) {
            runOnUiThread {
                if (isOwnHost(Uri.parse(webView.url.orEmpty()).host.orEmpty())) {
                    googleLogin.pickAccount(nonce, csrf)
                }
            }
        }

        @JavascriptInterface
        fun googleFailed() {
            runOnUiThread { googleLogin.failed() }
        }

        /** Shows a phone notification and returns whether Android accepted it. */
        @JavascriptInterface
        fun notify(title: String, message: String): Boolean {
            val task = FutureTask<Boolean> {
                try {
                    if (!isOwnHost(Uri.parse(webView.url.orEmpty()).host.orEmpty())) return@FutureTask false
                    if (Build.VERSION.SDK_INT >= 33 && !hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
                        return@FutureTask false
                    }

                    createNotificationChannel()
                    // Blocked in settings: Android would drop it silently.
                    val channel = getSystemService(NotificationManager::class.java)
                        .getNotificationChannel(CHANNEL_ID)
                    if (!NotificationManagerCompat.from(this@MainActivity).areNotificationsEnabled() ||
                        channel?.importance == NotificationManager.IMPORTANCE_NONE
                    ) {
                        return@FutureTask false
                    }

                    val open = PendingIntent.getActivity(
                        this@MainActivity,
                        0,
                        Intent(this@MainActivity, MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    val notification = NotificationCompat.Builder(this@MainActivity, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_notify)
                        .setContentTitle(title)
                        .setContentText(message)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                        .setContentIntent(open)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setAutoCancel(true)
                        .build()
                    NotificationManagerCompat.from(this@MainActivity).notify(
                        (System.currentTimeMillis() and 0x7fffffff).toInt(),
                        notification,
                    )
                    true
                } catch (e: Exception) {
                    false
                }
            }

            runOnUiThread(task)
            return try {
                task.get(2, TimeUnit.SECONDS)
            } catch (e: Exception) {
                false
            }
        }
    }

    override fun onPause() {
        super.onPause()
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        webView.loadUrl("about:blank")
        webView.removeAllViews()
        webView.destroy()
        super.onDestroy()
    }

    private companion object {
        val PAYMENT_DOMAINS = listOf("paystack.com", "paystack.co", "flutterwave.com")
        const val PREFS_NAME = "solution_shop_test"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_RECENT = "recent_urls"
        const val CHANNEL_ID = "site_alerts_high"
    }
}
