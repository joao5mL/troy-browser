package com.troy.browser.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.widget.addTextChangedListener
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.troy.browser.TroyApp
import com.troy.browser.R
import com.troy.browser.data.BookmarkEntity
import com.troy.browser.data.HistoryEntity
import com.troy.browser.data.SearchEntity
import com.troy.browser.databinding.ActivityMainBinding
import com.troy.browser.downloads.DownloadCenter
import com.troy.browser.player.FoundMedia
import com.troy.browser.player.MediaSniffer
import com.troy.browser.player.PlayerActivity
import com.troy.browser.tabs.Tab
import com.troy.browser.tabs.TabManager
import com.troy.browser.net.DnsManager
import com.troy.browser.util.FileNames
import com.troy.browser.util.Net
import com.troy.browser.util.Urls
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.net.URLEncoder

class MainActivity : AppCompatActivity() {
    private lateinit var appliedTheme: String

    private lateinit var b: ActivityMainBinding
    private val app get() = application as TroyApp
    private val prefs get() = app.prefs
    private val db get() = app.db
    private lateinit var tabs: TabManager
    private lateinit var home: HomeController

    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var suggestJob: Job? = null
    private var programmaticText = false
    private var pendingAfterPermission: (() -> Unit)? = null
    private var readerModeEnabled = false
    private var adVersion = 0
    private var lastAdRedirectToast = 0L

    private val suggestionAdapter = EntryAdapter(onClick = { openInput(it.title) }, onAction = { fillAddress(it.title) })

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingAfterPermission?.invoke(); pendingAfterPermission = null
    }
    private val filePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        val uris = if (r.resultCode == RESULT_OK && data != null) {
            data.clipData?.let { c -> Array(c.itemCount) { c.getItemAt(it).uri } } ?: data.data?.let { arrayOf(it) }
        } else null
        fileCallback?.onReceiveValue(uris); fileCallback = null
    }

    private val current: Tab? get() = tabs.current

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedTheme = ThemeManager.apply(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        adVersion = app.adBlocker.version.get()
        b.root.isFocusableInTouchMode = true
        b.root.requestFocus()
        tabs = TabManager(prefs)
        CookieManager.getInstance().setAcceptCookie(true)

        home = HomeController(this, b.home.root, onOpen = { openInput(it) },
            onDownloads = { showUrlDownloadDialog(false) }, onImageDownload = { showUrlDownloadDialog(true) },
            currentPage = { current?.takeIf { !it.isHome }?.let { t -> t.url to t.title } })

        b.suggestions.layoutManager = LinearLayoutManager(this)
        b.suggestions.adapter = suggestionAdapter
        setupToolbar()
        setupBack()

        if (prefs.restoreTabs || prefs.restoreOnce) {
            prefs.restoreOnce = false
            val saved = tabs.restore()
            saved.forEach { tabs.create(false, it.first, select = false).also { t -> t.title = it.second; t.pendingLoad = true } }
            // Volta pra aba que estava ativa, não sempre pra primeira
            val idx = prefs.savedTabIndex.coerceIn(0, maxOf(0, tabs.tabs.lastIndex))
            tabs.tabs.getOrNull(idx)?.let { tabs.select(it) }
        }
        if (tabs.tabs.isEmpty()) tabs.create(false)
        showTab(tabs.current!!)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_OPEN_DOWNLOADS -> startActivity(Intent(this, DownloadsActivity::class.java))
            Intent.ACTION_VIEW -> intent.data?.toString()?.let { openUrlInNewTab(it) }
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let { openInput(it.trim()) }
        }
        intent?.action = null
    }

    // ───────────────────────── Barra e navegação ─────────────────────────

    private fun setupToolbar() {
        b.addressInput.setOnEditorActionListener { v, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO || (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                openInput(v.text.toString()); true
            } else false
        }
        b.addressInput.setOnFocusChangeListener { _, focused ->
            if (focused) { showSuggestions(); refreshSuggestions(b.addressInput.text.toString()) } else hideSuggestions()
            updateAddressButtons()
        }
        b.addressInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, bf: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                updateAddressButtons()
                if (!programmaticText && b.addressInput.hasFocus()) refreshSuggestions(s?.toString().orEmpty())
            }
        })
        b.btnClear.setOnClickListener { b.addressInput.setText("") }
        b.btnPaste.setOnClickListener { pasteFromClipboard() }
        b.btnShield.setOnClickListener { openAdBlockScreen() }
        b.btnBack.setOnClickListener { goBack() }
        b.btnForward.setOnClickListener { current?.webView?.takeIf { it.canGoForward() }?.goForward() }
        b.btnHome.setOnClickListener { goHome() }
        b.btnTabs.setOnClickListener { showTabsOverlay() }
        b.btnMenu.setOnClickListener { showMenu() }
        b.fabMedia.setOnClickListener { onMediaFabClick() }
        setupTabsOverlay()
        b.swipeRefresh.setColorSchemeColors(UiUtil.attr(this, R.attr.trAccent))
        b.swipeRefresh.setOnRefreshListener {
            val tab = current
            if (tab != null && !tab.isHome) tab.webView?.reload() else b.swipeRefresh.isRefreshing = false
        }
        b.swipeRefresh.setOnChildScrollUpCallback { _, _ -> current?.webView?.canScrollVertically(-1) == true }
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (text.isNullOrBlank()) UiUtil.toast(this, "Área de transferência vazia") else { setAddressText(text); b.addressInput.requestFocus(); b.addressInput.setSelection(text.length) }
    }

    private fun focusAddress() {
        b.addressInput.requestFocus()
        UiUtil.showKeyboard(b.addressInput)
    }

    private fun fillAddress(text: String) { setAddressText(text); b.addressInput.setSelection(text.length) }

    private fun setAddressText(text: String) {
        programmaticText = true
        b.addressInput.setText(text)
        programmaticText = false
    }

    private fun updateAddressButtons() {
        val focused = b.addressInput.hasFocus()
        val hasText = b.addressInput.text.isNotEmpty()
        b.btnClear.visibility = if (focused && hasText) View.VISIBLE else View.GONE
        b.btnPaste.visibility = if (!hasText) View.VISIBLE else View.GONE
        b.btnShield.visibility = if (!focused && current?.isHome == false) View.VISIBLE else View.GONE
        updateShield()
    }

    /** Escudo do bloqueador: pleno quando ativo no site atual, apagado quando desativado/liberado. */
    private fun updateShield() {
        val host = Urls.host(current?.url)?.removePrefix("www.")
        val active = app.adBlocker.enabled && !(host != null && app.adBlocker.isAllowedSite(host))
        b.btnShield.alpha = if (active) 1f else 0.4f
    }

    private fun reloadOrStop() {
        val t = current ?: return
        when {
            t.loading -> { t.webView?.stopLoading(); t.loading = false; updateChrome() }
            !t.isHome -> t.webView?.reload()
            else -> UiUtil.toast(this, "Abra uma página primeiro")
        }
    }

    private fun openAdBlockScreen() {
        startActivity(Intent(this, AdBlockActivity::class.java)
            .putExtra(AdBlockActivity.EXTRA_HOST, Urls.host(current?.url)?.removePrefix("www.")))
    }

    private fun showSuggestions() { b.suggestions.visibility = View.VISIBLE }
    private fun hideSuggestions() { b.suggestions.visibility = View.GONE; suggestJob?.cancel() }

    private fun refreshSuggestions(query: String) {
        suggestJob?.cancel()
        suggestJob = lifecycleScope.launch {
            val q = query.trim()
            val local = mutableListOf<EntryRow>()
            if (q.isNotEmpty()) {
                db.searches().suggest(q).forEach { local += EntryRow(it.query, "Pesquisa recente", null) }
                db.history().search(q).take(4).forEach { local += EntryRow(it.url, it.title, it.url) }
            } else {
                db.searches().suggest("").take(6).forEach { local += EntryRow(it.query, "Pesquisa recente", null) }
            }
            suggestionAdapter.submit(local)
            if (q.length >= 2 && !Urls.isUrl(q) && !(current?.isPrivate ?: false)) {
                delay(250)
                val remote = fetchSuggestions(q)
                suggestionAdapter.submit((remote.map { EntryRow(it, "Sugestão", null) } + local).distinctBy { it.title })
            }
        }
    }

    private suspend fun fetchSuggestions(q: String): List<String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            val url = "https://suggestqueries.google.com/complete/search?client=firefox&q=" + URLEncoder.encode(q, "UTF-8")
            Net.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                val arr = JSONArray(r.body?.string().orEmpty()).getJSONArray(1)
                (0 until minOf(arr.length(), 6)).map { arr.getString(it) }
            }
        } catch (e: Exception) { emptyList() }
    }

    fun openInput(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        val (url, isSearch) = Urls.resolve(text, prefs)
        if (isSearch && current?.isPrivate != true) lifecycleScope.launch { db.searches().insert(SearchEntity(query = text)) }
        b.addressInput.clearFocus()
        UiUtil.hideKeyboard(b.addressInput)
        loadUrl(url)
    }

    private fun loadUrl(url: String) {
        val t = current ?: return
        t.isHome = false
        t.url = url
        ensureWebView(t)
        showTab(t)
        t.webView?.loadUrl(url)
    }

    private fun openUrlInNewTab(url: String, private: Boolean = false) {
        val t = tabs.create(private, url)
        ensureWebView(t)
        showTab(t)
        t.webView?.loadUrl(url)
    }

    private fun goBack() {
        val t = current ?: return
        if (t.isHome) return
        val w = t.webView
        // Procura a página anterior pulando entradas de anúncio e about:blank
        // que redirecionamentos deixaram no histórico — voltar não pode cair nelas
        val passo = w?.let { web ->
            val lista = web.copyBackForwardList()
            val atual = lista.currentIndex
            (atual - 1 downTo 0).firstOrNull { i ->
                val url = lista.getItemAtIndex(i).url
                !url.isNullOrBlank() && url != "about:blank" && !app.adBlocker.isAdHost(Urls.host(url))
            }?.minus(atual)
        }
        when {
            w != null && passo != null -> w.goBackOrForward(passo)
            // Raiz do histórico: fecha a aba e volta pra anterior, em vez de apagar a aba
            tabs.tabs.size > 1 -> closeTab(t)
            // Aba única na raiz: fica no site; o botão home continua levando pra inicial
            else -> Unit
        }
    }

    private fun goHome() {
        val t = current ?: return
        // Só troca a tela: mantém endereço, título e histórico da WebView intactos
        t.isHome = true
        t.media.clear(); t.playerMedia = null
        showTab(t)
    }

    private fun setupBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> exitFullscreen()
                    tabsOverlayVisible -> hideTabsOverlay()
                    b.addressInput.hasFocus() -> { b.addressInput.clearFocus(); UiUtil.hideKeyboard(b.addressInput) }
                    current?.isHome == false -> goBack()
                    else -> finish()
                }
            }
        })
    }

    // ───────────────────────── Abas e WebView ─────────────────────────

    private fun showTab(tab: Tab) {
        current?.takeIf { it !== tab }?.let { captureTabPreview(it) }
        tabs.select(tab)
        b.webContainer.removeAllViews()
        b.suggestions.visibility = View.GONE
        b.swipeRefresh.isEnabled = !tab.isHome
        if (tab.isHome) {
            b.swipeRefresh.isRefreshing = false
            b.home.root.visibility = View.VISIBLE
            b.webContainer.visibility = View.GONE
            setAddressText("")
        } else {
            ensureWebView(tab)
            b.home.root.visibility = View.GONE
            b.webContainer.visibility = View.VISIBLE
            tab.webView?.let { w -> (w.parent as? ViewGroup)?.removeView(w); b.webContainer.addView(w, ViewGroup.LayoutParams(-1, -1)) }
            setAddressText(tab.url)
            if (tab.pendingLoad) { tab.pendingLoad = false; tab.webView?.loadUrl(tab.url) }
        }
        applyPrivateStyle(tab)
        updateChrome()
        updateFab()
    }

    private fun applyPrivateStyle(tab: Tab) {
        val c = UiUtil.attr(this, if (tab.isPrivate) R.attr.trBgMain else R.attr.trBgSecondary)
        b.topBar.setBackgroundColor(c)
        b.addressInput.hint = if (tab.isPrivate) "Navegação privada" else getString(R.string.home_title)
    }

    private fun updateChrome() {
        val t = current ?: return
        b.tabCount.text = if (tabs.tabs.size > 99) ":D" else tabs.tabs.size.toString()
        val w = t.webView
        b.btnBack.alpha = if (!t.isHome) 1f else 0.35f
        b.btnForward.alpha = if (w != null && w.canGoForward() && !t.isHome) 1f else 0.35f
        b.bottomBar.visibility = if (prefs.showBottomBar) View.VISIBLE else View.GONE
        b.progress.visibility = if (t.loading && !t.isHome) View.VISIBLE else View.GONE
        b.progress.progress = t.progress
        b.siteIcon.setImageResource(when {
            t.isPrivate -> R.drawable.ic_incognito
            t.isHome -> R.drawable.ic_search
            t.url.startsWith("https://", true) -> R.drawable.ic_lock
            else -> R.drawable.ic_lock_open
        })
        updateAddressButtons()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(tab: Tab) {
        if (tab.webView != null) return
        val w = WebView(this)
        configure(w, tab)
        tab.webView = w
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun configure(w: WebView, tab: Tab) {
        if (tab.isPrivate && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching {
                androidx.webkit.ProfileStore.getInstance().getOrCreateProfile(PRIVATE_PROFILE)
                WebViewCompat.setProfile(w, PRIVATE_PROFILE)
            }
        }
        w.settings.apply {
            javaScriptEnabled = prefs.javascriptEnabled
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true)
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            safeBrowsingEnabled = prefs.safeBrowsingEnabled
            setGeolocationEnabled(false)
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            cacheMode = if (tab.isPrivate) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
            if (prefs.desktopMode) {
                userAgentString = Net.USER_AGENT.replace("Mobile Safari", "Safari").replace("Android 15; RMX3710", "X11; Linux x86_64")
            }
            setSupportZoom(true)
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, prefs.thirdPartyCookies)
        w.addJavascriptInterface(MediaSniffer.Bridge { m -> runOnUiThread { onJsMedia(tab, m) } }, "TroyBridge")
        w.setOnLongClickListener {
            val hit = w.hitTestResult
            if (hit != null && hit.type != WebView.HitTestResult.UNKNOWN_TYPE) {
                showWebContextMenu(tab, hit.type, hit.extra)
                true
            } else false
        }
        w.setDownloadListener { url, _, cd, mime, _ ->
            val name = FileNames.build(null, url, cd, mime)
            val kind = MediaSniffer.classify(url) ?: FoundMedia.Kind.FILE
            runOnUiThread { showDownloadDialog(FoundMedia(url, kind, tab.url, null, null, false, mime), tab, name) }
        }
        w.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                tab.preview?.takeIf { !it.isRecycled }?.recycle()
                tab.preview = null
                tab.loading = true; tab.progress = 5; tab.url = url; tab.isHome = false
                tab.media.clear(); tab.playerMedia = null
                if (tab === current) { setAddressText(url); updateChrome(); updateFab() }
            }
            override fun onPageFinished(view: WebView, url: String) {
                tab.loading = false; tab.url = url; tab.title = view.title.orEmpty()
                if (tab === current) b.swipeRefresh.isRefreshing = false
                view.evaluateJavascript(MediaSniffer.script, null)
                if (!tab.isPrivate && url.startsWith("http")) lifecycleScope.launch {
                    db.history().insert(HistoryEntity(url = url, title = tab.title.ifBlank { url }))
                }
                if (tab === current) updateChrome()
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                tab.url = url
                if (tab === current && !b.addressInput.hasFocus()) setAddressText(url)
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                // Redirecionamento automático (sem toque) da página principal pra
                // domínio de anúncio: bloqueia pra não trocar o site nem sujar o
                // histórico — era isso que fazia o voltar cair no link do anúncio
                if ((u.scheme == "http" || u.scheme == "https") && request.isForMainFrame && !request.hasGesture()) {
                    val destHost = u.host
                    val pageHost = Urls.host(tab.url)
                    if (destHost != null && destHost != pageHost &&
                        !app.adBlocker.isAllowedSite(pageHost) && app.adBlocker.isAdHost(destHost)
                    ) {
                        val agora = System.currentTimeMillis()
                        if (agora - lastAdRedirectToast > 4000) {
                            lastAdRedirectToast = agora
                            UiUtil.toast(this@MainActivity, "Redirecionamento de anúncio bloqueado")
                        }
                        return true
                    }
                }
                if (u.scheme == "http" || u.scheme == "https" || u.scheme == "about" || u.scheme == "blob" || u.scheme == "data") return false
                if (request.isForMainFrame || request.hasGesture()) runCatching {
                    startActivity(Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME).apply { addCategory(Intent.CATEGORY_BROWSABLE); component = null; selector = null })
                }.onFailure { if (it !is ActivityNotFoundException) UiUtil.toast(this@MainActivity, "Não foi possível abrir o link") }
                return true
            }
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                val pageHost = Urls.host(tab.url)
                if (app.adBlocker.shouldBlock(url, request.url.host, pageHost, request.isForMainFrame, request.requestHeaders["Accept"])) {
                    return app.adBlocker.blockedResponse(url, request.requestHeaders["Accept"])
                }
                MediaSniffer.classify(url)?.let { kind ->
                    runOnUiThread { addSniffed(tab, MediaSniffer.cleanUrl(url), kind) }
                }
                return null
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (!request.isForMainFrame) return
                if (tab === current) b.swipeRefresh.isRefreshing = false
                val html = "<html><body style='background:#0B0C0F;color:#F1F2F4;font-family:sans-serif;padding:32px'>" +
                    "<h2>Não foi possível abrir a página</h2><p style='color:#9298A3'>${error.description}</p>" +
                    "<p style='color:#9298A3'>${request.url}</p></body></html>"
                view.loadDataWithBaseURL(request.url.toString(), html, "text/html", "utf-8", request.url.toString())
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                tab.progress = newProgress
                if (newProgress >= 100) tab.loading = false
                if (tab === current) updateChrome()
            }
            override fun onReceivedTitle(view: WebView, title: String?) {
                tab.title = title.orEmpty()
                if (!tab.isPrivate && tab.url.startsWith("http")) lifecycleScope.launch { db.history().updateTitle(tab.url, tab.title) }
            }
            override fun onReceivedIcon(view: WebView, icon: Bitmap?) { tab.favicon = icon }
            override fun onShowCustomView(view: View, callback: CustomViewCallback) { enterFullscreen(view, callback) }
            override fun onHideCustomView() { exitFullscreen() }
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                if (!isUserGesture) return false  // bloqueia pop-ups automáticos
                val newTab = tabs.create(tab.isPrivate, "about:blank")
                ensureWebView(newTab)
                (resultMsg.obj as WebView.WebViewTransport).webView = newTab.webView
                resultMsg.sendToTarget()
                showTab(newTab)
                return true
            }
            override fun onCloseWindow(window: WebView) { tabs.tabs.firstOrNull { it.webView === window }?.let { closeTab(it) } }
            override fun onShowFileChooser(wv: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                return try { filePicker.launch(params.createIntent()); true } catch (e: Exception) { fileCallback = null; false }
            }
            override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                MaterialAlertDialogBuilder(this@MainActivity).setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }.setOnCancelListener { result.cancel() }.show()
                return true
            }
            override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
                MaterialAlertDialogBuilder(this@MainActivity).setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }.setOnCancelListener { result.cancel() }.show()
                return true
            }
            override fun onPermissionRequest(request: android.webkit.PermissionRequest) { request.deny() }
        }
    }

    /** Captura a miniatura (topo da página) usada na grade de abas. Abas privadas nunca são capturadas. */
    private fun captureTabPreview(tab: Tab, force: Boolean = false) {
        if (tab.isPrivate) return
        val web = tab.webView ?: return
        if (web.width <= 0 || web.height <= 0) return
        if (!force && tab.preview?.isRecycled == false) return
        runCatching {
            val scale = 360f / web.width
            val bitmap = Bitmap.createBitmap(360, 400, Bitmap.Config.RGB_565)
            val canvas = Canvas(bitmap)
            canvas.scale(scale, scale)
            web.draw(canvas)
            tab.preview?.takeIf { !it.isRecycled }?.recycle()
            tab.preview = bitmap
        }
    }

    // ───────────────────────── Seletor de abas ─────────────────────────

    private var tabsOverlayVisible = false
    private var tabsPrivateMode = false

    private fun setupTabsOverlay() {
        val t = b.tabsLayer
        t.tabsGrid.layoutManager = androidx.recyclerview.widget.GridLayoutManager(this, 2)
        t.btnNewTabCard.setOnClickListener { val priv = tabsPrivateMode; hideTabsOverlay(); newTab(priv) }
        t.btnTabsDone.setOnClickListener { hideTabsOverlay() }
        t.btnPrivateToggle.setOnClickListener { tabsPrivateMode = !tabsPrivateMode; renderTabsOverlay() }
        t.btnTabsMenu.setOnClickListener { showTabsMenu(it) }
        t.tabsSearch.addTextChangedListener { if (tabsOverlayVisible) renderTabsOverlay() }
    }

    private fun showTabsOverlay() {
        b.addressInput.clearFocus()
        UiUtil.hideKeyboard(b.addressInput)
        current?.let { captureTabPreview(it, force = true) }
        tabsPrivateMode = current?.isPrivate == true
        b.tabsLayer.tabsSearch.setText("")
        tabsOverlayVisible = true
        b.tabsLayer.root.alpha = 0f
        b.tabsLayer.root.visibility = View.VISIBLE
        b.tabsLayer.root.animate().alpha(1f).setDuration(160).start()
        renderTabsOverlay()
    }

    private fun hideTabsOverlay() {
        if (!tabsOverlayVisible) return
        tabsOverlayVisible = false
        UiUtil.hideKeyboard(b.tabsLayer.tabsSearch)
        b.tabsLayer.root.animate().alpha(0f).setDuration(140).withEndAction {
            if (!tabsOverlayVisible) b.tabsLayer.root.visibility = View.GONE
        }.start()
    }

    private fun renderTabsOverlay() {
        val t = b.tabsLayer
        val q = t.tabsSearch.text.toString().trim()
        val list = tabs.tabs.filter {
            it.isPrivate == tabsPrivateMode && (q.isEmpty() || it.title.contains(q, true) || it.url.contains(q, true))
        }
        t.tabsGrid.adapter = TabAdapter(list, current,
            onSelect = { tab -> showTab(tab); hideTabsOverlay() },
            onClose = { tab -> closeTab(tab); renderTabsOverlay() })
        t.tabsLabel.text = (if (tabsPrivateMode) "Abas privadas" else "Abas") + " · ${list.size}"
        t.tabsEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        t.tabsEmpty.text = when {
            q.isNotEmpty() -> "Nenhuma aba encontrada"
            tabsPrivateMode -> "Nenhuma aba privada aberta.\nToque em + para abrir uma."
            else -> "Nenhuma aba aberta.\nToque em + para abrir uma."
        }
        t.btnPrivateToggle.setColorFilter(UiUtil.attr(this, if (tabsPrivateMode) R.attr.trAccent else R.attr.trTextPrimary))
    }

    private fun showTabsMenu(anchor: View) {
        val pm = android.widget.PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, "Nova aba")
        pm.menu.add(0, 2, 1, "Nova aba privada")
        pm.menu.add(0, 3, 2, "Fechar todas as abas")
        if (tabs.privateCount() > 0) pm.menu.add(0, 4, 3, "Fechar abas privadas")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { hideTabsOverlay(); newTab(false) }
                2 -> { hideTabsOverlay(); newTab(true) }
                3 -> UiUtil.confirm(this, "Fechar todas as abas", "Fechar todas as ${tabs.tabs.size} abas?", "Fechar") {
                    tabs.closeAll(); hideTabsOverlay(); showTab(tabs.create(false)); endPrivateSessionIfNeeded()
                }
                4 -> {
                    tabs.closeAll(onlyPrivate = true)
                    if (tabs.tabs.isEmpty()) tabs.create(false)
                    showTab(tabs.current ?: tabs.tabs.first())
                    endPrivateSessionIfNeeded(); renderTabsOverlay()
                }
            }
            true
        }
        pm.show()
    }

    private fun newTab(private: Boolean) {
        val t = tabs.create(private)
        showTab(t)
        focusAddress()
    }

    private fun closeTab(tab: Tab) {
        val wasPrivate = tab.isPrivate
        val next = tabs.close(tab)
        if (next == null) showTab(tabs.create(false)) else showTab(next)
        if (wasPrivate) endPrivateSessionIfNeeded()
    }

    /** Ao fechar a última aba privada, descarta o armazenamento isolado da sessão privada. */
    private fun endPrivateSessionIfNeeded() {
        if (tabs.privateCount() > 0) return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching { androidx.webkit.ProfileStore.getInstance().deleteProfile(PRIVATE_PROFILE) }
        }
        app.downloads.clearPrivate()
    }

    // ───────────────────────── Vídeos e downloads ─────────────────────────

    private fun addSniffed(tab: Tab, url: String, kind: FoundMedia.Kind) {
        if (tab.media.containsKey(url)) return
        if (tab.media.size >= 24) tab.media.remove(tab.media.keys.first())
        tab.media[url] = FoundMedia(url, kind, tab.url)
        if (tab === current) updateFab()
    }

    private fun onJsMedia(tab: Tab, m: FoundMedia) {
        tab.playerMedia = m
        if (m.url != "blob:") tab.media[m.url] = m
        if (tab === current) updateFab()
    }

    /** Lista candidatos; o vídeo em reprodução vem primeiro. */
    private fun candidates(tab: Tab): List<FoundMedia> {
        val player = tab.playerMedia?.takeIf { it.url != "blob:" }
        val rest = tab.media.values.filter { it.url != player?.url }.sortedByDescending { it.foundAt }.take(8)
        return listOfNotNull(player) + rest
    }

    private fun titleFor(tab: Tab, m: FoundMedia): String? {
        m.title?.takeIf { it.isNotBlank() }?.let { return it }
        val p = tab.playerMedia
        if (p != null && (p.url == "blob:" || p.url == m.url)) return p.title
        return null
    }

    private fun updateFab() {
        val t = current
        val list = if (t == null || t.isHome) emptyList() else candidates(t)
        if (list.isEmpty()) { b.fabMedia.visibility = View.GONE; return }
        b.fabMedia.text = if (list.size > 1) "Vídeos (${list.size})" else "Baixar vídeo"
        b.fabMedia.visibility = View.VISIBLE
    }

    private fun onMediaFabClick() {
        val t = current ?: return
        val list = candidates(t)
        when {
            list.isEmpty() -> UiUtil.toast(this, "Nenhum vídeo detectado nesta página")
            list.size == 1 -> showDownloadDialog(list[0], t, nameFor(t, list[0]))
            else -> {
                val labels = list.map { m -> (titleFor(t, m) ?: FileNames.sanitize(Uri.parse(m.url).lastPathSegment.orEmpty())).ifBlank { Urls.displayHost(m.url) } + " · " + kindLabel(m.kind) }
                MaterialAlertDialogBuilder(this).setTitle("Vídeos desta página")
                    .setItems(labels.toTypedArray()) { _, i -> showDownloadDialog(list[i], t, nameFor(t, list[i])) }.show()
            }
        }
    }

    private fun kindLabel(k: FoundMedia.Kind) = when (k) { FoundMedia.Kind.FILE -> "arquivo"; FoundMedia.Kind.HLS -> "HLS"; FoundMedia.Kind.DASH -> "DASH" }

    /** Nome sugerido: legenda/título do vídeo > nome do arquivo na URL > título da página > domínio + data. */
    private fun nameFor(tab: Tab, m: FoundMedia): String {
        val mime = m.mime ?: if (m.kind == FoundMedia.Kind.FILE) null else "video/mp4"
        MediaSniffer.cleanTitle(titleFor(tab, m))?.let { return FileNames.build(it, m.url, null, mime) }
        val fromUrl = FileNames.build(null, m.url, null, mime)
        if (!FileNames.isGeneric(fromUrl)) return fromUrl
        MediaSniffer.cleanTitle(tab.title)?.let { return FileNames.build(it, m.url, null, mime) }
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH-mm", java.util.Locale.getDefault()).format(java.util.Date())
        return FileNames.build("${Urls.displayHost(m.url)} $stamp", m.url, null, mime)
    }

    private fun showDownloadDialog(m: FoundMedia, tab: Tab, suggested: String) {
        if (m.url == "blob:" || m.url.startsWith("blob:")) {
            MaterialAlertDialogBuilder(this).setTitle("Vídeo não baixável")
                .setMessage("Este player usa um fluxo interno do navegador sem um endereço de arquivo. O Troy Browser só baixa quando o link do vídeo é identificável.")
                .setPositiveButton(android.R.string.ok, null).show()
            return
        }
        val field = EditText(this).apply { setText(suggested); setSelectAllOnFocus(true); isSingleLine = false; maxLines = 3 }
        val box = LinearLayout(this).apply {
            val p = (20 * resources.displayMetrics.density).toInt(); setPadding(p, p / 2, p, 0); orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { text = "Nome do arquivo (${kindLabel(m.kind)} · ${Urls.displayHost(m.url)})"; setTextColor(UiUtil.attr(context, R.attr.trTextSecondary)); textSize = 12f })
            addView(field)
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(if (m.kind == FoundMedia.Kind.DASH) "Vídeo DASH" else if (m.mime?.startsWith("image/") == true) "Baixar imagem" else "Baixar")
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
        if (m.mime?.startsWith("image/") != true) {
            builder.setNeutralButton("Assistir") { _, _ -> playMedia(m, field.text.toString(), tab) }
        }
        if (m.kind == FoundMedia.Kind.DASH) {
            builder.setMessage("O download de DASH não é suportado. Você pode assistir no player integrado.")
        } else {
            builder.setPositiveButton("Baixar") { _, _ -> startDownload(m, field.text.toString(), tab) }
        }
        builder.show()
    }

    private fun playMedia(m: FoundMedia, name: String, tab: Tab) {
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_URL, m.url).putExtra(PlayerActivity.EXTRA_TITLE, name)
            .putExtra(PlayerActivity.EXTRA_PAGE, tab.url).putExtra(PlayerActivity.EXTRA_KIND, m.kind.name)
            .putExtra(PlayerActivity.EXTRA_PRIVATE, tab.isPrivate).putExtra(PlayerActivity.EXTRA_POSTER, m.poster))
    }

    private fun startDownload(m: FoundMedia, rawName: String, tab: Tab) {
        val name = FileNames.sanitize(rawName).ifBlank { "video" }
        val proceed = {
            val cookie = runCatching { CookieManager.getInstance().getCookie(m.url) }.getOrNull()
            val id = app.downloads.enqueue(DownloadCenter.Request(
                url = m.url, pageUrl = tab.url.takeIf { it.startsWith("http") }, fileName = name, mimeType = m.mime,
                thumbnailUrl = m.poster, isPrivate = tab.isPrivate, isHls = m.kind == FoundMedia.Kind.HLS, cookie = cookie))
            val msg = if (id < 0) "Este download já está em andamento" else "Download iniciado: $name"
            Snackbar.make(b.root, msg, Snackbar.LENGTH_LONG).setAction("Downloads") { startActivity(Intent(this, DownloadsActivity::class.java)) }.show()
        }
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !prefs.notificationsAsked) {
            prefs.notificationsAsked = true
            pendingAfterPermission = proceed
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else proceed()
    }

    private fun showUrlDownloadDialog(imageMode: Boolean) {
        val field = EditText(this).apply {
            hint = if (imageMode) "https://site.com/imagem.jpg" else "https://site.com/video.mp4"
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val padding = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
            addView(TextView(context).apply {
                text = if (imageMode) "Cole o endereço direto da imagem. Para imagens dentro de páginas, abra a página e mantenha a imagem pressionada." else "Cole o endereço direto do vídeo ou arquivo. Links de páginas podem depender do site; abra a página para o navegador identificar a mídia."
                setTextColor(UiUtil.attr(context, R.attr.trTextSecondary)); textSize = 12f
            })
            addView(field)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (imageMode) "Imagem download" else "Baixar por link")
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Continuar") { _, _ ->
                val raw = field.text.toString().trim()
                val url = runCatching { Uri.parse(raw) }.getOrNull()
                if (url == null || url.scheme?.lowercase() !in listOf("http", "https") || url.host.isNullOrBlank()) {
                    UiUtil.toast(this, "Informe um endereço HTTP ou HTTPS válido")
                    return@setPositiveButton
                }
                val tab = current ?: tabs.create(false)
                val mime = when {
                    imageMode -> when (url.lastPathSegment?.substringAfterLast('.', "")?.lowercase()) {
                        "png" -> "image/png"; "webp" -> "image/webp"; "gif" -> "image/gif"; "avif" -> "image/avif"; else -> "image/jpeg"
                    }
                    else -> null
                }
                val kind = if (!imageMode) MediaSniffer.classify(raw) ?: FoundMedia.Kind.FILE else FoundMedia.Kind.FILE
                val suggested = FileNames.build(null, raw, null, mime ?: if (kind == FoundMedia.Kind.HLS) "application/vnd.apple.mpegurl" else null)
                showDownloadDialog(FoundMedia(raw, kind, tab.url.takeIf { !tab.isHome }, null, null, false, mime), tab, suggested)
            }.show()
    }

    private fun copyText(value: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Troy Browser", value))
        UiUtil.toast(this, "Copiado")
    }

    private fun showWebContextMenu(tab: Tab, type: Int, extra: String?) {
        val target = extra?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return
        val isImage = type == WebView.HitTestResult.IMAGE_TYPE || type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        // WebView.HitTestResult não possui VIDEO_TYPE. Vídeos são identificados
        // pelo detector de mídia e pelo registro alimentado pelo MediaSniffer.
        val knownMedia = tab.media[target]
        val detectedKind = knownMedia?.kind ?: MediaSniffer.classify(target)
        val isVideo = !isImage && detectedKind != null
        val isLink = type == WebView.HitTestResult.SRC_ANCHOR_TYPE || type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        val title = when { isVideo -> "Vídeo"; isImage -> "Imagem"; isLink -> "Link"; else -> "Elemento" }
        val options = when {
            isImage -> arrayOf("Visualizar imagem", "Abrir imagem em nova guia", "Baixar imagem", "Copiar endereço", "Compartilhar")
            isVideo -> arrayOf("Reproduzir", "Baixar vídeo", "Abrir em nova guia", "Copiar endereço", "Compartilhar")
            isLink -> arrayOf("Abrir em nova guia", "Abrir em guia privada", "Copiar endereço do link", "Copiar link limpo", "Baixar link", "Compartilhar link")
            else -> arrayOf("Abrir em nova guia", "Copiar endereço")
        }
        MaterialAlertDialogBuilder(this).setTitle(title).setItems(options) { _, which ->
            when {
                isImage -> when (which) {
                    0 -> tab.webView?.loadUrl(target)
                    1 -> openUrlInNewTab(target)
                    2 -> showDownloadDialog(FoundMedia(target, FoundMedia.Kind.FILE, tab.url, null, null, false, "image/jpeg"), tab, FileNames.build(null, target, null, "image/jpeg"))
                    3 -> copyText(target)
                    4 -> shareText(target)
                }
                isVideo -> when (which) {
                    0 -> {
                        val found = knownMedia ?: FoundMedia(target, detectedKind ?: FoundMedia.Kind.FILE, tab.url)
                        playMedia(found, FileNames.build(found.title, target, null, null), tab)
                    }
                    1 -> {
                        val found = knownMedia ?: FoundMedia(target, detectedKind ?: FoundMedia.Kind.FILE, tab.url)
                        showDownloadDialog(found, tab, FileNames.build(found.title, target, null, null))
                    }
                    2 -> openUrlInNewTab(target)
                    3 -> copyText(target)
                    4 -> shareText(target)
                }
                isLink -> when (which) {
                    0 -> openUrlInNewTab(target)
                    1 -> { val privateTab = tabs.create(true, target); showTab(privateTab); privateTab.webView?.loadUrl(target) }
                    2 -> copyText(target)
                    3 -> copyText(MediaSniffer.cleanUrl(target))
                    4 -> showDownloadDialog(FoundMedia(target, MediaSniffer.classify(target) ?: FoundMedia.Kind.FILE, tab.url), tab, FileNames.build(null, target, null, null))
                    5 -> shareText(target)
                }
                else -> when (which) { 0 -> openUrlInNewTab(target); 1 -> copyText(target) }
            }
        }.show()
    }

    private fun shareText(value: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, value), "Compartilhar"))
    }

    private fun findInPage() {
        val web = current?.webView ?: return UiUtil.toast(this, "Abra uma página primeiro")
        val field = EditText(this).apply { hint = "Pesquisar nesta página"; setSingleLine(true) }
        MaterialAlertDialogBuilder(this).setTitle("Localizar na página").setView(field)
            .setNegativeButton("Fechar") { _, _ -> web.clearMatches() }
            .setPositiveButton("Localizar") { _, _ ->
                val query = field.text.toString().trim()
                if (query.isNotEmpty()) {
                    web.setFindListener { active, _, _ ->
                        if (active == 0) UiUtil.toast(this, "Nenhum resultado") else web.findNext(true)
                    }
                    web.findAllAsync(query)
                }
            }.show()
    }

    private fun toggleReaderMode() {
        val web = current?.webView ?: return UiUtil.toast(this, "Abra uma página primeiro")
        readerModeEnabled = !readerModeEnabled
        val js = if (readerModeEnabled) """
            (function(){var id='__troy_reader';if(document.getElementById(id))return;
            var s=document.createElement('style');s.id=id;s.textContent='body{max-width:760px!important;margin:0 auto!important;padding:24px!important;font-family:Georgia,serif!important;font-size:19px!important;line-height:1.75!important;background:#f5f1e8!important;color:#252525!important}img,video{max-width:100%!important;height:auto!important}header,nav,aside,footer,[role=navigation],[class*=advert],[id*=advert]{display:none!important}';document.head.appendChild(s);})();
        """.trimIndent() else "document.getElementById('__troy_reader')?.remove();"
        web.evaluateJavascript(js, null)
        UiUtil.toast(this, if (readerModeEnabled) "Modo leitura ativado" else "Modo leitura desativado")
    }

    private fun showSiteInfo() {
        val tab = current?.takeIf { !it.isHome } ?: return UiUtil.toast(this, "Abra um site primeiro")
        val secure = tab.url.startsWith("https://", true)
        val message = "Endereço: ${tab.url}\n\nConexão: ${if (secure) "HTTPS" else "HTTP ou endereço local"}\nJavaScript: ${if (prefs.javascriptEnabled) "Ativado" else "Desativado"}\nCookies de terceiros: ${if (prefs.thirdPartyCookies) "Permitidos" else "Bloqueados"}\n\nPROTEÇÃO TROY BROWSER\nBloqueador de anúncios/rastreadores: ${if (prefs.adBlockEnabled) "Ativo" else "Desativado"}\nSafe Browsing: ${if (prefs.safeBrowsingEnabled) "Ativo" else "Desativado"}\nGeolocalização: Bloqueada\nScripts inseguros em páginas HTTPS: Bloqueados\nDNS privado: ${if (DnsManager.state.active) DnsManager.state.label else "Desligado"}\nBloqueios nesta sessão: ${app.adBlocker.sessionBlocked}"
        MaterialAlertDialogBuilder(this).setTitle(Urls.displayHost(tab.url)).setMessage(message)
            .setPositiveButton("OK", null).show()
    }

    // ───────────────────────── Menu ─────────────────────────

    private fun showMenu() {
        val page = current?.takeIf { !it.isHome }
        lifecycleScope.launch {
            val bookmarked = page?.let { db.bookmarks().findByUrl(it.url) != null } ?: false
            presentMenu(page, bookmarked)
        }
    }

    private fun presentMenu(page: Tab?, bookmarked: Boolean) {
        if (isFinishing || isDestroyed) return
        val dm = resources.displayMetrics
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val v = layoutInflater.inflate(R.layout.popup_menu, null)
        val tab = current

        // Linha de ações rápidas
        val canForward = page != null && tab?.webView?.canGoForward() == true
        v.findViewById<android.widget.ImageButton>(R.id.qForward).apply {
            alpha = if (canForward) 1f else 0.35f
            setOnClickListener { if (canForward) { dialog.dismiss(); tab?.webView?.goForward() } }
        }
        v.findViewById<android.widget.ImageButton>(R.id.qBookmark).apply {
            setImageResource(if (bookmarked) R.drawable.ic_bookmark else R.drawable.ic_bookmark_border)
            alpha = if (page != null) 1f else 0.35f
            setOnClickListener {
                dialog.dismiss()
                if (page == null) UiUtil.toast(this@MainActivity, "Abra uma página primeiro") else toggleBookmark(page)
            }
        }
        val mediaCount = if (page != null && tab != null) candidates(tab).size else 0
        v.findViewById<android.widget.ImageButton>(R.id.qDownload).apply {
            alpha = if (mediaCount > 0) 1f else 0.35f
            setOnClickListener {
                dialog.dismiss()
                if (mediaCount > 0) onMediaFabClick() else UiUtil.toast(this@MainActivity, "Nenhum vídeo detectado nesta página")
            }
        }
        v.findViewById<android.widget.ImageButton>(R.id.qShare).apply {
            alpha = if (page != null) 1f else 0.35f
            setOnClickListener { dialog.dismiss(); sharePage() }
        }
        v.findViewById<android.widget.ImageButton>(R.id.qReload).apply {
            setImageResource(if (tab?.loading == true) R.drawable.ic_close else R.drawable.ic_refresh)
            alpha = if (page != null) 1f else 0.35f
            setOnClickListener { dialog.dismiss(); reloadOrStop() }
        }

        val blocker = app.adBlocker
        val adSub = if (!blocker.enabled) "Desativado" else "Ativo · ${blocker.sessionBlocked} bloqueados"
        val dns = DnsManager.state
        val dnsSub = if (dns.active) "Ativo · ${dns.label}" else "Desligado"
        val needPage = { UiUtil.toast(this, "Abra uma página primeiro") }
        val items: List<MenuModel> = listOf(
            MenuModel.Row(R.drawable.ic_tab_new, "Nova aba") { newTab(false) },
            MenuModel.Row(R.drawable.ic_incognito, "Nova aba privada") { newTab(true) },
            MenuModel.Divider,
            MenuModel.Row(R.drawable.ic_history, "Histórico") { startActivity(Intent(this, HistoryActivity::class.java)) },
            MenuModel.Row(R.drawable.ic_download, "Downloads") { startActivity(Intent(this, DownloadsActivity::class.java)) },
            MenuModel.Row(R.drawable.ic_star, "Favoritos") { startActivity(Intent(this, BookmarksActivity::class.java)) },
            MenuModel.Row(R.drawable.ic_play, "Vídeos da página", if (mediaCount > 0) "$mediaCount detectado(s)" else null) {
                if (page != null) onMediaFabClick() else needPage()
            },
            MenuModel.Divider,
            MenuModel.Row(R.drawable.ic_home, "Página inicial") { goHome() },
            MenuModel.Row(R.drawable.ic_add, "Adicionar à página inicial") { if (page != null) addBookmark(true) else needPage() },
            MenuModel.Row(R.drawable.ic_search, "Localizar na página") { findInPage() },
            MenuModel.Row(R.drawable.ic_reader, "Modo leitura", checked = readerModeEnabled) { toggleReaderMode() },
            MenuModel.Row(R.drawable.ic_desktop, "Modo desktop", checked = prefs.desktopMode) { toggleDesktop() },
            MenuModel.Row(R.drawable.ic_info, "Informações do site") { showSiteInfo() },
            MenuModel.Divider,
            MenuModel.Row(R.drawable.ic_shield, "Bloqueador de anúncios", adSub) { openAdBlockScreen() },
            MenuModel.Row(R.drawable.ic_dns, "DNS privado", dnsSub) { startActivity(Intent(this, DnsActivity::class.java)) },
            MenuModel.Row(R.drawable.ic_link, "Baixar por link") { showUrlDownloadDialog(false) },
            MenuModel.Row(R.drawable.ic_image, "Imagem download") { showUrlDownloadDialog(true) },
            MenuModel.Row(R.drawable.ic_delete, "Limpar dados") { showClearDataDialog() },
            MenuModel.Divider,
            MenuModel.Row(R.drawable.ic_palette, "Aparência") { showHomeCustomization() },
            MenuModel.Row(R.drawable.ic_settings, "Configurações") { startActivity(Intent(this, SettingsActivity::class.java)) },
        )
        val list = v.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.menuList)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = PopupMenuAdapter(items) { dialog.dismiss() }
        // Altura limitada: o menu rola quando não cabe na tela
        val rows = items.count { it is MenuModel.Row }
        val dividers = items.size - rows
        val estimated = ((rows * 52 + dividers * 9 + 8) * dm.density).toInt()
        val cap = (dm.heightPixels * 0.78f - 130 * dm.density).toInt()
        list.layoutParams = list.layoutParams.apply { height = minOf(estimated, cap) }

        dialog.setContentView(v)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            val width = minOf((dm.widthPixels * 0.94f).toInt(), (400 * dm.density).toInt())
            setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
            val bottom = prefs.menuPosition == "bottom"
            setGravity((if (bottom) android.view.Gravity.BOTTOM else android.view.Gravity.TOP) or android.view.Gravity.END)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply {
                dimAmount = 0.35f
                y = (6 * dm.density).toInt()
                windowAnimations = android.R.style.Animation_Dialog
            }
        }
        dialog.show()
    }

    private fun toggleBookmark(page: Tab) {
        lifecycleScope.launch {
            val existing = db.bookmarks().findByUrl(page.url)
            if (existing != null) {
                db.bookmarks().deleteByUrl(page.url)
                UiUtil.toast(this@MainActivity, "Favorito removido")
            } else {
                db.bookmarks().insert(BookmarkEntity(url = page.url, title = page.title.ifBlank { Urls.displayHost(page.url) }, position = db.bookmarks().nextPosition()))
                UiUtil.toast(this@MainActivity, "Favorito adicionado")
            }
        }
    }

    private fun addBookmark(shortcut: Boolean) {
        val t = current?.takeIf { !it.isHome } ?: return UiUtil.toast(this, "Abra uma página primeiro")
        lifecycleScope.launch {
            val existing = db.bookmarks().findByUrl(t.url)
            if (existing == null) {
                db.bookmarks().insert(BookmarkEntity(url = t.url, title = t.title.ifBlank { Urls.displayHost(t.url) }, position = db.bookmarks().nextPosition(), isShortcut = shortcut))
                UiUtil.toast(this@MainActivity, if (shortcut) "Atalho adicionado" else "Favorito adicionado")
            } else {
                db.bookmarks().update(existing.copy(isShortcut = existing.isShortcut || shortcut))
                UiUtil.toast(this@MainActivity, if (shortcut) "Atalho adicionado" else "Já está nos favoritos")
            }
        }
    }

    private fun sharePage() {
        val t = current?.takeIf { !it.isHome } ?: return UiUtil.toast(this, "Abra uma página primeiro")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, t.title).putExtra(Intent.EXTRA_TEXT, t.url), "Compartilhar página"))
    }

    private fun toggleDesktop() {
        prefs.desktopMode = !prefs.desktopMode
        tabs.tabs.forEach { t -> t.webView?.settings?.userAgentString = if (prefs.desktopMode)
            Net.USER_AGENT.replace("Mobile Safari", "Safari").replace("Android 15; RMX3710", "X11; Linux x86_64") else null }
        current?.takeIf { !it.isHome }?.webView?.reload()
    }

    private fun showClearDataDialog() {
        val labels = arrayOf("Histórico de navegação", "Pesquisas recentes", "Cookies", "Cache e arquivos temporários", "Dados de sites (armazenamento local)")
        val checked = booleanArrayOf(true, true, false, true, false)
        MaterialAlertDialogBuilder(this).setTitle("Limpar dados")
            .setMultiChoiceItems(labels, checked) { _, i, c -> checked[i] = c }
            .setPositiveButton("Limpar") { _, _ ->
                lifecycleScope.launch {
                    if (checked[0]) db.history().clear()
                    if (checked[1]) db.searches().clear()
                }
                if (checked[2]) CookieManager.getInstance().removeAllCookies(null)
                if (checked[3]) { tabs.tabs.forEach { it.webView?.clearCache(true) }; cacheDir.deleteRecursively() }
                if (checked[4]) WebStorage.getInstance().deleteAllData()
                UiUtil.toast(this, "Dados limpos")
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun showHomeCustomization() {
        startActivity(Intent(this, AppearanceActivity::class.java))
    }

    // ───────────────────────── Tela cheia ─────────────────────────

    private fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (customView != null) { callback.onCustomViewHidden(); return }
        customView = view; customCallback = callback
        b.fullscreenContainer.addView(view, ViewGroup.LayoutParams(-1, -1))
        b.fullscreenContainer.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun exitFullscreen() {
        val v = customView ?: return
        b.fullscreenContainer.removeView(v)
        b.fullscreenContainer.visibility = View.GONE
        customView = null
        customCallback?.onCustomViewHidden(); customCallback = null
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    // ───────────────────────── Ciclo de vida ─────────────────────────

    override fun onPause() { super.onPause(); tabs.save(); app.adBlocker.flushCounter(); CookieManager.getInstance().flush() }
    override fun onResume() {
        super.onResume()
        if (ThemeManager.changed(this, appliedTheme)) {
            tabs.save(); prefs.restoreOnce = true
            recreate()
            return
        }
        home.applyPrefs()
        val v = app.adBlocker.version.get()
        if (v != adVersion) {
            adVersion = v
            current?.takeIf { !it.isHome }?.webView?.reload()
        }
        updateChrome()
    }

    override fun onDestroy() {
        tabs.tabs.forEach { it.webView?.let { w -> (w.parent as? ViewGroup)?.removeView(w); w.destroy() }; it.webView = null }
        super.onDestroy()
    }

    companion object {
        const val ACTION_OPEN_DOWNLOADS = "com.troy.browser.OPEN_DOWNLOADS"
        const val PRIVATE_PROFILE = "troy_private"
    }
}
