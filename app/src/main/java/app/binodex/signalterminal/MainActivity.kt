package app.binodex.signalterminal

import android.app.Activity
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONException
import org.json.JSONTokener
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private enum class Screen { TERMINAL, BROWSER, DIAGNOSTICS }
    private enum class SelectionKind { PAIR, EXPIRY }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var webView: WebView
    private lateinit var terminalScreen: TerminalScreen
    private lateinit var browserScreen: View
    private lateinit var diagnosticsScreen: View
    private lateinit var pageStateView: TextView
    private lateinit var pageHostView: TextView
    private lateinit var bridgeStateView: TextView
    private lateinit var tickCountValueView: TextView
    private lateinit var lastTickValueView: TextView
    private lateinit var pairValueView: TextView
    private lateinit var expiryValueView: TextView
    private lateinit var priceValueView: TextView
    private lateinit var sourceValueView: TextView
    private lateinit var refreshedValueView: TextView
    private lateinit var eventLogView: TextView

    private var screen = Screen.BROWSER
    private var pageState = "Ожидание загрузки"
    private var pageReady = false
    private var pageHost = ""
    private var latestSnapshot: PlatformSnapshot? = null
    private var probeInProgress = false
    private val marketDataAdapter = BinoDexMarketDataAdapter()
    private var marketBridgeInstalled = false
    private var marketWorkerReady = false
    private var marketWorkerPair: String? = null
    private var marketPollInProgress = false
    private val diagnosticEvents = ArrayDeque<String>()

    private val probeTask = object : Runnable {
        override fun run() {
            if (screen == Screen.BROWSER) return
            inspectVisibleMarketData()
            mainHandler.postDelayed(this, PROBE_INTERVAL_MS)
        }
    }

    private val terminalTimerTask = object : Runnable {
        override fun run() {
            if (screen == Screen.TERMINAL) {
                terminalScreen.updateCountdown(System.currentTimeMillis())
                mainHandler.postDelayed(this, 1_000L)
            }
        }
    }

    private val marketBridgeTask = object : Runnable {
        override fun run() {
            if (!pageReady || !isExactBinoDexPage()) {
                if (marketDataAdapter.snapshot().connection != MarketFeedConnection.WAITING_FOR_PAGE) {
                    terminalScreen.onMarketDataGap(
                        "BinoDex page недоступна; предыдущая история тиков сброшена."
                    )
                }
                marketDataAdapter.onPageUnavailable()
                marketBridgeInstalled = false
                marketWorkerReady = false
                marketWorkerPair = null
                updateMarketFeedUi()
            } else if (!marketPollInProgress) {
                if (marketBridgeInstalled) pollMarketBridge() else installMarketBridge()
            }
            mainHandler.postDelayed(this, MARKET_POLL_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = COLOR_BACKGROUND
        window.navigationBarColor = COLOR_BACKGROUND

        webView = createWebView()
        terminalScreen = TerminalScreen(
            activity = this,
            openPlatform = { showScreen(Screen.BROWSER) },
            openDiagnostics = { showScreen(Screen.DIAGNOSTICS) },
            revealPairOptions = { openPlatformPicker(SelectionKind.PAIR) },
            revealExpiryOptions = { openPlatformPicker(SelectionKind.EXPIRY) },
            selectPair = { selectPlatformOption(SelectionKind.PAIR, it) },
            selectExpiry = { selectPlatformOption(SelectionKind.EXPIRY, it) }
        )
        browserScreen = createBrowserScreen()
        diagnosticsScreen = createDiagnosticsScreen()
        setContentView(createRoot())
        showScreen(Screen.TERMINAL)

        if (savedInstanceState == null) {
            webView.loadUrl(BINODEX_URL)
        } else {
            webView.restoreState(savedInstanceState)
        }
    }

    private fun createRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BACKGROUND)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundColor(COLOR_HEADER)
        }
        header.addView(
            TextView(this).apply {
                text = "BinoDex Signal Terminal"
                textSize = 18f
                setTextColor(Color.WHITE)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(navButton("Терминал") { showScreen(Screen.TERMINAL) })
        header.addView(navButton("BinoDex") { showScreen(Screen.BROWSER) })
        header.addView(navButton("Диагностика") { showScreen(Screen.DIAGNOSTICS) })
        header.addView(navButton("Свернуть") { moveTaskToBack(true) })
        root.addView(header)

        val content = FrameLayout(this).apply {
            setBackgroundColor(COLOR_BACKGROUND)
        }
        content.addView(
            terminalScreen,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        content.addView(
            browserScreen,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        content.addView(
            diagnosticsScreen,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(content, LinearLayout.LayoutParams(1, 0, 1f))
        return root
    }

    private fun createBrowserScreen(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val pageStatus = TextView(this).apply {
            text = "Официальный сайт: $BINODEX_HOST"
            textSize = 12f
            setTextColor(COLOR_MUTED)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setBackgroundColor(COLOR_PANEL)
        }
        container.addView(pageStatus)
        container.addView(
            webView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        return container
    }

    private fun createDiagnosticsScreen(): View {
        val scroll = ScrollView(this).apply {
            setFillViewport(true)
            setBackgroundColor(COLOR_BACKGROUND)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(24))
        }
        scroll.addView(content)

        content.addView(sectionTitle("Состояние страницы"))
        pageStateView = addStatusCard(content, "WebView", pageState)
        pageHostView = addStatusCard(content, "Хост", "Не загружен")
        bridgeStateView = addStatusCard(content, "Нативный мост / WebSocket", "Не подтверждён")
        tickCountValueView = addStatusCard(content, "Проверенные тики", "0")
        lastTickValueView = addStatusCard(content, "Последний серверный тик", "Не получен")

        content.addView(sectionTitle("Рыночные данные"))
        pairValueView = addStatusCard(content, "Активная пара", NOT_DETECTED)
        expiryValueView = addStatusCard(content, "Экспирация", NOT_DETECTED)
        priceValueView = addStatusCard(content, "Текущая цена", NOT_DETECTED)
        sourceValueView = addStatusCard(content, "Источник", "Ожидание диагностики")
        refreshedValueView = addStatusCard(content, "Последняя проверка", "—")

        content.addView(sectionTitle("События"))
        eventLogView = TextView(this).apply {
            text = "Ожидание событий"
            textSize = 12f
            setTextColor(COLOR_MUTED)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(COLOR_PANEL)
        }
        content.addView(
            eventLogView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val refreshButton = Button(this).apply {
            text = "Проверить сейчас"
            setOnClickListener { inspectVisibleMarketData() }
        }
        content.addView(
            refreshButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        )

        val note = TextView(this).apply {
            text = "Мост запускает read-only first-party chart worker только на точном HTTPS-хосте BinoDex и передаёт его события локально в Titan Engine; сессия и секреты не экспортируются. Источник — внутренний контракт сайта, не официальный внешний API. OTC и неподтверждённые/устаревшие тики блокируются. DOM-цена не считается тиком."
            textSize = 13f
            setTextColor(COLOR_MUTED)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(COLOR_PANEL)
        }
        content.addView(
            note,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        )
        return scroll
    }

    private fun createWebView(): WebView {
        return WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (newProgress < 100 && pageState != "Загрузка страницы") {
                        pageState = "Загрузка страницы"
                        updateDiagnostics()
                    }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    pageReady = false
                    pageState = "Загрузка страницы"
                    pageHost = safeHost(url)
                    latestSnapshot = null
                    marketBridgeInstalled = false
                    marketWorkerReady = false
                    marketWorkerPair = null
                    marketDataAdapter.onPageUnavailable()
                    terminalScreen.onMarketDataGap("Страница BinoDex перезагружается; история тиков сброшена.")
                    updateDiagnostics()
                    updateTerminal()
                    recordDiagnosticEvent("Загрузка страницы: ${pageHost.ifBlank { "хост не определён" }}")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    pageReady = true
                    pageState = "Страница загружена"
                    pageHost = safeHost(url)
                    updateDiagnostics()
                    recordDiagnosticEvent("Страница загружена: ${pageHost.ifBlank { "хост не определён" }}")
                    if (isExactBinoDexPage()) {
                        marketDataAdapter.onWorkerUnavailable(
                            "Ожидание first-party chart worker на странице BinoDex."
                        )
                    }
                    if (screen != Screen.BROWSER) inspectVisibleMarketData()
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        pageReady = false
                        pageState = "Ошибка загрузки страницы"
                        marketDataAdapter.onPageUnavailable()
                        updateDiagnostics()
                        updateTerminal()
                        recordDiagnosticEvent("Ошибка загрузки основной страницы, код ${error?.errorCode ?: "неизвестен"}")
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: android.webkit.WebResourceResponse?
                ) {
                    if (request?.isForMainFrame == true) {
                        pageReady = false
                        pageState = "HTTP ${errorResponse?.statusCode ?: "ошибка"}"
                        marketDataAdapter.onPageUnavailable()
                        updateDiagnostics()
                        updateTerminal()
                        recordDiagnosticEvent("HTTP ${errorResponse?.statusCode ?: "ошибка"} при загрузке страницы")
                    }
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: android.net.http.SslError?
                ) {
                    handler?.cancel()
                    pageReady = false
                    pageState = "Ошибка проверки TLS-сертификата"
                    marketDataAdapter.onPageUnavailable()
                    updateDiagnostics()
                    updateTerminal()
                    recordDiagnosticEvent("TLS-проверка не пройдена; загрузка отменена")
                }
            }
        }
    }

    private fun inspectVisibleMarketData(onComplete: (() -> Unit)? = null) {
        if (probeInProgress) {
            if (onComplete != null) {
                mainHandler.postDelayed({ inspectVisibleMarketData(onComplete) }, 250L)
            }
            return
        }
        if (!pageReady) {
            if (::pageStateView.isInitialized) {
                pageStateView.text = "$pageState — мониторинг ждёт загрузки страницы"
            }
            onComplete?.invoke()
            return
        }
        if (!isBinoDexHost(pageHost)) {
            if (::bridgeStateView.isInitialized) {
                bridgeStateView.text = "Диагностика отключена на стороннем сайте"
            }
            onComplete?.invoke()
            return
        }

        probeInProgress = true
        webView.evaluateJavascript(DOM_PROBE) { result ->
            probeInProgress = false
            val snapshot = try {
                parseSnapshot(result)
            } catch (error: JSONException) {
                Log.w(TAG, "DOM diagnostic returned invalid JSON", error)
                recordDiagnosticEvent("Ошибка разбора DOM-диагностики")
                null
            }
            if (snapshot == null) {
                latestSnapshot = null
                syncMarketPair(null)
                updateDiagnostics()
                sourceValueView.text = "Не удалось разобрать результат безопасной DOM-проверки"
                Log.w(TAG, "DOM diagnostic did not return a usable snapshot")
                updateRefreshedTime(System.currentTimeMillis())
                onComplete?.invoke()
                return@evaluateJavascript
            }
            val previous = latestSnapshot
            latestSnapshot = snapshot
            syncMarketPair(snapshot.pair)
            updateDiagnostics()
            if (previous == null || previous.pair != snapshot.pair ||
                previous.expiry != snapshot.expiry || previous.price != snapshot.price
            ) {
                recordDiagnosticEvent(
                    "DOM-проверка: пара=${snapshot.pair ?: "не обнаружена"}, " +
                        "экспирация=${snapshot.expiry ?: "не обнаружена"}, " +
                        "цена=${snapshot.price ?: "не обнаружена"}"
                )
            }
            onComplete?.invoke()
        }
    }

    private fun installMarketBridge() {
        if (!pageReady || !isExactBinoDexPage() || marketPollInProgress) return
        marketPollInProgress = true
        webView.evaluateJavascript(MARKET_BRIDGE_BOOTSTRAP) { result ->
            marketPollInProgress = false
            val envelope = parseMarketBridgeJson(result)
            if (envelope == null) {
                marketBridgeInstalled = false
                marketDataAdapter.onWorkerUnavailable("Не удалось разобрать состояние market worker.")
                updateMarketFeedUi()
                return@evaluateJavascript
            }
            marketBridgeInstalled = envelope.optBoolean("installed")
            if (marketBridgeInstalled) {
                if (envelope.optBoolean("ready")) {
                    marketWorkerReady = true
                    marketDataAdapter.onWorkerReady()
                    syncMarketPair(latestSnapshot?.pair)
                }
            } else {
                marketDataAdapter.onWorkerUnavailable(
                    "Chart worker не загружен. Откройте торговый график BinoDex в WebView."
                )
            }
            updateMarketFeedUi()
        }
    }

    private fun pollMarketBridge() {
        if (!pageReady || !marketBridgeInstalled || marketPollInProgress || !isExactBinoDexPage()) return
        marketPollInProgress = true
        webView.evaluateJavascript(MARKET_BRIDGE_DRAIN) { result ->
            marketPollInProgress = false
            val envelope = parseMarketBridgeJson(result)
            if (envelope == null || !envelope.optBoolean("installed")) {
                if (marketDataAdapter.snapshot().connection == MarketFeedConnection.CONNECTED) {
                    terminalScreen.onMarketDataGap(
                        "Market worker больше не доступен; предыдущая история очищена."
                    )
                }
                marketBridgeInstalled = false
                marketWorkerReady = false
                marketWorkerPair = null
                marketDataAdapter.onWorkerUnavailable("Market worker больше не доступен на странице.")
                updateMarketFeedUi()
                return@evaluateJavascript
            }
            consumeMarketBridgeEnvelope(envelope)
        }
    }

    private fun consumeMarketBridgeEnvelope(envelope: org.json.JSONObject) {
        val previousConnection = marketDataAdapter.snapshot().connection
        val workerError = envelope.optString("error").takeUnless { it.isBlank() || it == "null" }
        if (workerError != null) {
            if (previousConnection == MarketFeedConnection.CONNECTED) {
                terminalScreen.onMarketDataGap("Market worker завершился с ошибкой; история очищена.")
            }
            marketDataAdapter.onWorkerUnavailable(workerError)
            updateMarketFeedUi()
            return
        }
        val ready = envelope.optBoolean("ready")
        if (ready && !marketWorkerReady) {
            marketWorkerReady = true
            marketDataAdapter.onWorkerReady()
            syncMarketPair(latestSnapshot?.pair)
            recordDiagnosticEvent("First-party chart worker готов; секреты страницы не считываются")
        }

        val events = envelope.optJSONArray("events")
        if (events != null) {
            for (index in 0 until events.length()) {
                val event = events.optJSONObject(index) ?: continue
                if (event.optString("type") == "RECONNECT") {
                    val downtimeMs = event.optLong("downMs", 0L).coerceAtLeast(0L)
                    marketDataAdapter.onReconnect()
                    terminalScreen.onMarketDataGap(
                        "Поток восстановлен после перерыва ${downtimeMs} мс; история анализа сброшена."
                    )
                    recordDiagnosticEvent("Market worker восстановил соединение после ${downtimeMs} мс")
                }
            }
        }

        val dropped = envelope.optInt("dropped", 0)
        if (dropped > 0) {
            marketDataAdapter.onDataLoss("Локальная очередь потеряла $dropped рыночных событий.")
            terminalScreen.onMarketDataGap(
                "Очередь рыночных событий переполнена; история сброшена до поступления новых данных."
            )
            if (ready) marketDataAdapter.onWorkerReady()
            recordDiagnosticEvent("Очередь market worker потеряла $dropped событий; история очищена")
        }

        val open = envelope.optBoolean("open")
        val reconnecting = envelope.optBoolean("reconnecting")
        marketDataAdapter.updateConnection(open = open, reconnecting = reconnecting)

        if (events != null) {
            for (index in 0 until events.length()) {
                val event = events.optJSONObject(index) ?: continue
                if (event.optString("type") != "DATA") continue
                val payload = event.optJSONObject("payload") ?: continue
                val tick = marketDataAdapter.acceptTick(
                    symbol = payload.optString("symbol"),
                    price = payload.optDouble("price", Double.NaN),
                    timestampMs = payload.optLong("timestamp", -1L),
                    receivedAtMs = System.currentTimeMillis()
                ) ?: continue
                Log.d(
                    TAG,
                    "Market tick pair=${tick.pair.take(40)} price=${tick.price} timestamp=${tick.timestampMs}"
                )
                terminalScreen.onMarketTick(tick)
            }
        }

        val currentConnection = marketDataAdapter.snapshot().connection
        if (currentConnection != previousConnection) {
            recordDiagnosticEvent("Состояние market worker: ${marketConnectionLabel()}")
        }
        updateMarketFeedUi()
    }

    private fun syncMarketPair(pair: String?) {
        val previousFeed = marketDataAdapter.snapshot()
        val desiredSymbol = marketDataAdapter.selectPair(pair)
        if (desiredSymbol != null && marketWorkerReady &&
            previousFeed.error?.contains("otc=false") == true
        ) {
            marketDataAdapter.onWorkerReady()
        }
        if (!marketBridgeInstalled || desiredSymbol == marketWorkerPair) {
            updateMarketFeedUi()
            return
        }
        val quotedSymbol = org.json.JSONObject.quote(desiredSymbol.orEmpty())
        webView.evaluateJavascript(
            """(() => { const bridge = window.$MARKET_BRIDGE_KEY; if (!bridge || !bridge.setPair) return false; bridge.setPair($quotedSymbol || null); return true; })()"""
        ) { result ->
            val sent = result == "true"
            if (sent) {
                marketWorkerPair = desiredSymbol
                recordDiagnosticEvent(
                    if (desiredSymbol == null) "Подписка worker снята: пара не подтверждена или OTC"
                    else "Подписка worker запрошена для подтверждённой DOM-пары $desiredSymbol"
                )
            } else {
                marketDataAdapter.onWorkerUnavailable("Не удалось передать пару в first-party worker.")
            }
            updateMarketFeedUi()
        }
    }

    private fun parseMarketBridgeJson(encodedResult: String?): org.json.JSONObject? {
        if (encodedResult.isNullOrBlank() || encodedResult == "null") return null
        return try {
            val decoded = JSONTokener(encodedResult).nextValue() as? String ?: return null
            org.json.JSONObject(decoded)
        } catch (error: JSONException) {
            Log.w(TAG, "Market bridge returned invalid JSON", error)
            recordDiagnosticEvent("Ошибка разбора ответа market bridge")
            null
        }
    }

    private fun updateMarketFeedUi() {
        val feed = marketDataAdapter.snapshot()
        if (::bridgeStateView.isInitialized) bridgeStateView.text = marketConnectionLabel()
        if (::tickCountValueView.isInitialized) tickCountValueView.text = feed.tickCount.toString()
        if (::lastTickValueView.isInitialized) {
            lastTickValueView.text = feed.lastTick?.let {
                "${it.pair} · ${it.price} · ${formatTime(it.timestampMs)}"
            } ?: feed.error ?: "Не получен"
        }
        if (::priceValueView.isInitialized) {
            priceValueView.text = feed.lastTick?.let {
                "${it.price} · server tick ${formatTime(it.timestampMs)}"
            } ?: latestSnapshot?.price?.let {
                "$it · DOM-наблюдение, не тик"
            } ?: NOT_DETECTED
        }
        if (::sourceValueView.isInitialized) {
            sourceValueView.text = if (feed.lastTick != null) {
                "BinoDex first-party chart worker; server timestamp"
            } else {
                latestSnapshot?.source ?: "DOM-наблюдение; реальный тик ещё не получен"
            }
        }
        updateTerminal()
    }

    private fun marketConnectionLabel(): String {
        val feed = marketDataAdapter.snapshot()
        val state = when (feed.connection) {
            MarketFeedConnection.WAITING_FOR_PAGE -> "Ожидание страницы BinoDex"
            MarketFeedConnection.WAITING_FOR_WORKER -> "Ожидание chart worker"
            MarketFeedConnection.CONNECTING -> "Market worker подключается"
            MarketFeedConnection.CONNECTED -> "Market worker подключён"
            MarketFeedConnection.RECONNECTING -> "Market worker переподключается"
            MarketFeedConnection.ERROR -> "Market worker недоступен"
        }
        return feed.error?.let { "$state · $it" } ?: state
    }

    private fun isExactBinoDexPage(): Boolean {
        val uri = Uri.parse(webView.url.orEmpty())
        return uri.scheme == "https" && uri.host == BINODEX_HOST
    }

    private fun openPlatformPicker(kind: SelectionKind) {
        val current = latestSnapshot
        if (!pageReady || !isBinoDexHost(pageHost) || current == null) {
            terminalScreen.selectionFailed(
                "Нельзя открыть список: состояние BinoDex не подтверждено",
                pairSelection = kind == SelectionKind.PAIR
            )
            showAvailableOptions(kind)
            return
        }
        val currentValue = when (kind) {
            SelectionKind.PAIR -> current.pair
            SelectionKind.EXPIRY -> current.expiry?.let(MarketValueParser::durationMs)?.toString()
        }
        if (currentValue.isNullOrBlank()) {
            terminalScreen.selectionFailed(
                "Нельзя открыть список: текущий выбор платформы не обнаружен",
                pairSelection = kind == SelectionKind.PAIR
            )
            showAvailableOptions(kind)
            return
        }
        val selector = """'button,[role="button"],[aria-haspopup],[data-pair],[data-symbol],[data-expiry],[data-expiration]'"""
        val target = org.json.JSONObject.quote(currentValue)
        val matcher = if (kind == SelectionKind.PAIR) {
            """(() => { const match = label.match(/(?:[A-Z0-9]{2,12}\s*\/\s*[A-Z0-9]{2,12}|[A-Z]{6,12})(?:[\s_-]+OTC)?/i); return match !== null && normalizePair(match[0]) === normalizePair(target); })()"""
        } else {
            "duration(label) === Number(target)"
        }
        val script = """
            (() => {
              const visible = (el) => {
                const style = getComputedStyle(el);
                const rect = el.getBoundingClientRect();
                return style.display !== 'none' && style.visibility !== 'hidden' &&
                  rect.width > 0 && rect.height > 0;
              };
              const normalizePair = (value) => value.toUpperCase().replace(/[^A-Z0-9]/g, '');
              const duration = (value) => {
                const match = value.toLowerCase().match(
                  /(\d+)\s*(s|sec(?:ond(?:s)?)?|m|min(?:ute(?:s)?)?|h|hr|час(?:а|ов)?|мин(?:ута|уты|ут)?|сек(?:унда|унды|унд)?)/i
                );
                if (!match) return null;
                const unit = match[2].toLowerCase();
                return Number(match[1]) * (unit.startsWith('s') || unit.startsWith('sec') || unit.startsWith('сек')
                  ? 1000 : unit.startsWith('h') || unit.startsWith('hr') || unit.startsWith('час')
                    ? 3600000 : 60000);
              };
              const target = $target;
              const controls = [...document.querySelectorAll($selector)].filter((el) => {
                if (!visible(el)) return false;
                const clickable = el.tagName === 'BUTTON' || el.getAttribute('role') === 'button' ||
                  el.hasAttribute('aria-haspopup');
                if (!clickable) return false;
                const label = (el.getAttribute('data-pair') || el.getAttribute('data-symbol') ||
                  el.getAttribute('data-expiry') || el.getAttribute('data-expiration') ||
                  el.innerText || el.textContent || '').trim();
                return $matcher;
              });
              if (controls.length !== 1) {
                return JSON.stringify({ ok: false, reason: controls.length === 0 ? 'control-not-found' : 'ambiguous' });
              }
              controls[0].click();
              return JSON.stringify({ ok: true });
            })()
        """.trimIndent()
        webView.evaluateJavascript(script) { result ->
            val response = try {
                val decoded = JSONTokener(result).nextValue() as? String
                decoded?.let { org.json.JSONObject(it) }
            } catch (error: JSONException) {
                Log.w(TAG, "Platform picker control returned invalid JSON", error)
                null
            }
            if (response?.optBoolean("ok") != true) {
                val message = if (response?.optString("reason") == "ambiguous") {
                    "Не удалось безопасно открыть список: элемент управления неоднозначен"
                } else {
                    "Страница не раскрывает однозначный видимый переключатель"
                }
                terminalScreen.selectionFailed(message, kind == SelectionKind.PAIR)
                recordDiagnosticEvent(message)
                showAvailableOptions(kind)
                return@evaluateJavascript
            }
            recordDiagnosticEvent("Открыт видимый список BinoDex; ожидание вариантов")
            mainHandler.postDelayed({
                inspectVisibleMarketData {
                    showAvailableOptions(kind)
                }
            }, 350L)
        }
    }

    private fun showAvailableOptions(kind: SelectionKind) {
        if (kind == SelectionKind.PAIR) terminalScreen.showPairOptions()
        else terminalScreen.showExpiryOptions()
    }

    private fun selectPlatformOption(kind: SelectionKind, option: PlatformOption) {
        if (!pageReady || !isBinoDexHost(pageHost)) {
            terminalScreen.selectionFailed(
                "BinoDex не готов: выбор не выполнен",
                pairSelection = kind == SelectionKind.PAIR
            )
            return
        }
        val selector = when (kind) {
            SelectionKind.PAIR -> """'[role="option"],[role="menuitem"],[data-pair],[data-symbol]'"""
            SelectionKind.EXPIRY -> """'[role="option"],[role="menuitem"],[data-expiry],[data-expiration]'"""
        }
        val target = when (kind) {
            SelectionKind.PAIR -> org.json.JSONObject.quote(option.normalizedValue)
            SelectionKind.EXPIRY -> org.json.JSONObject.quote(option.durationMs.toString())
        }
        val script = """
            (() => {
              const visible = (el) => {
                        const style = getComputedStyle(el);
                        const rect = el.getBoundingClientRect();
                        return style.display !== 'none' && style.visibility !== 'hidden' &&
                          rect.width > 0 && rect.height > 0;
              };
              const normalizePair = (value) => value.toUpperCase().replace(/[^A-Z0-9]/g, '');
              const duration = (value) => {
                        const match = value.toLowerCase().match(
                          /(\d+)\s*(s|sec(?:ond(?:s)?)?|m|min(?:ute(?:s)?)?|h|hr|час(?:а|ов)?|мин(?:ута|уты|ут)?|сек(?:унда|унды|унд)?)/i
                        );
                        if (!match) return null;
                        const n = Number(match[1]);
                        const unit = match[2].toLowerCase();
                        return n * (unit.startsWith('s') || unit.startsWith('sec') || unit.startsWith('сек')
                          ? 1000 : unit.startsWith('h') || unit.startsWith('hr') || unit.startsWith('час')
                            ? 3600000 : 60000);
              };
              const target = $target;
              const matches = [...document.querySelectorAll($selector)].filter((el) => {
                        if (!visible(el)) return false;
                        const label = (el.getAttribute('data-pair') || el.getAttribute('data-symbol') ||
                          el.getAttribute('data-expiry') || el.getAttribute('data-expiration') ||
                          el.innerText || el.textContent || '').trim();
                        return ${if (kind == SelectionKind.PAIR) {
                            "(() => { const match = label.match(/(?:[A-Z0-9]{2,12}\\s*\\/\\s*[A-Z0-9]{2,12}|[A-Z]{6,12})(?:[\\s_-]+OTC)?/i); return match !== null && normalizePair(match[0]) === normalizePair(target); })()"
                        } else {
                            "duration(label) === Number(target)"
                        }};
              });
              if (matches.length !== 1) {
                        return JSON.stringify({ ok: false, reason: matches.length === 0 ? 'not-visible' : 'ambiguous' });
              }
              matches[0].click();
              return JSON.stringify({ ok: true });
            })()
        """.trimIndent()
        webView.evaluateJavascript(script) { result ->
            val response = try {
                        val decoded = JSONTokener(result).nextValue() as? String
                        decoded?.let { org.json.JSONObject(it) }
            } catch (error: JSONException) {
                        Log.w(TAG, "Platform selection returned invalid JSON", error)
                        null
            }
            if (response?.optBoolean("ok") != true) {
                        val reason = response?.optString("reason")
                        val message = when (reason) {
                            "ambiguous" -> "Переключение отменено: видимых пунктов несколько"
                            "not-visible" -> "Переключение не выполнено: пункт платформы не виден"
                            else -> "Платформа не подтвердила доступный пункт выбора"
                        }
                        terminalScreen.selectionFailed(
                            message,
                            pairSelection = kind == SelectionKind.PAIR
                        )
                        recordDiagnosticEvent(message)
                        return@evaluateJavascript
            }
            recordDiagnosticEvent("Нажат видимый пункт платформы; ожидание подтверждения выбранного состояния")
            mainHandler.postDelayed({ inspectVisibleMarketData() }, 300L)
            mainHandler.postDelayed({ inspectVisibleMarketData() }, 1_200L)
        }
    }

    private fun parseSnapshot(encodedResult: String?): PlatformSnapshot? {
        if (encodedResult.isNullOrBlank() || encodedResult == "null") return null
        val decoded = JSONTokener(encodedResult).nextValue() as? String ?: return null
        val json = org.json.JSONObject(decoded)
        val pair = json.optString("pair").takeUnless { it.isBlank() || it == "null" }
        val expiry = json.optString("expiry").takeUnless { it.isBlank() || it == "null" }
        val price = json.optString("price").takeUnless { it.isBlank() || it == "null" }
        return PlatformSnapshot(
            pair = pair,
            expiry = expiry,
            price = price,
            pairOptions = parseOptions(json.optJSONArray("pairOptions"), SelectionKind.PAIR),
            expiryOptions = parseOptions(json.optJSONArray("expiryOptions"), SelectionKind.EXPIRY),
            observedAt = System.currentTimeMillis(),
            source = json.optString("source", "WebView DOM")
        )
    }

    private fun parseOptions(
        array: org.json.JSONArray?,
        kind: SelectionKind
    ): List<PlatformOption> {
        if (array == null) return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val label = item.optString("label").trim()
                if (label.isBlank()) continue
                val duration = item.optLong("durationMs").takeIf { it > 0 }
                val value = when (kind) {
                    SelectionKind.PAIR -> item.optString("value", label)
                    SelectionKind.EXPIRY -> duration?.toString() ?: continue
                }
                add(PlatformOption(label, value, duration))
            }
        }
    }

    private fun updateDiagnostics() {
        if (!::pageStateView.isInitialized) return
        pageStateView.text = pageState
        pageHostView.text = pageHost.ifBlank { "Не загружен" }
        val snapshot = latestSnapshot
        pairValueView.text = snapshot?.pair ?: NOT_DETECTED
        expiryValueView.text = snapshot?.expiry ?: NOT_DETECTED
        val feed = marketDataAdapter.snapshot()
        priceValueView.text = feed.lastTick?.price?.toString() ?: snapshot?.price ?: NOT_DETECTED
        sourceValueView.text = if (feed.lastTick != null) {
            "BinoDex first-party chart worker; server timestamp"
        } else {
            snapshot?.source ?: "DOM-наблюдение; реальный тик ещё не получен"
        }
        if (snapshot == null) refreshedValueView.text = "Нет актуального DOM-наблюдения"
        else updateRefreshedTime(snapshot.observedAt)
        if (::bridgeStateView.isInitialized) bridgeStateView.text = marketConnectionLabel()
        if (::tickCountValueView.isInitialized) tickCountValueView.text = feed.tickCount.toString()
        if (::lastTickValueView.isInitialized) {
            lastTickValueView.text = feed.lastTick?.let {
                "${it.pair} · ${it.price} · ${formatTime(it.timestampMs)}"
            } ?: feed.error ?: "Не получен"
        }
        if (::priceValueView.isInitialized) {
            priceValueView.text =
                feed.lastTick?.price?.toString() ?: latestSnapshot?.price ?: NOT_DETECTED
        }
        if (::sourceValueView.isInitialized) {
            sourceValueView.text = if (feed.lastTick != null) {
                "BinoDex first-party chart worker; server timestamp"
            } else {
                latestSnapshot?.source ?: "DOM-наблюдение; реальный тик ещё не получен"
            }
        }
        updateTerminal()
    }

    private fun updateTerminal() {
        if (!::terminalScreen.isInitialized) return
        val feed = marketDataAdapter.snapshot()
        terminalScreen.updatePlatform(
            nextSnapshot = latestSnapshot,
            pageReady = pageReady,
            websocketConnected = feed.connection == MarketFeedConnection.CONNECTED,
            tickCount = feed.tickCount,
            lastTickAt = feed.lastTick?.timestampMs,
            lastTick = feed.lastTick,
            feedStatus = marketConnectionLabel()
        )
    }

    private fun updateRefreshedTime(timestamp: Long) {
        if (!::refreshedValueView.isInitialized) return
        refreshedValueView.text = "Наблюдение ${formatTime(timestamp)} (время чтения, не серверное время тика)"
    }

    private fun recordDiagnosticEvent(message: String) {
        val line = "${formatTime(System.currentTimeMillis())}  $message"
        diagnosticEvents.addFirst(line)
        while (diagnosticEvents.size > MAX_LOG_EVENTS) diagnosticEvents.removeLast()
        if (::eventLogView.isInitialized) {
            eventLogView.text = diagnosticEvents.joinToString(separator = "\n")
        }
        Log.i(TAG, message)
    }

    private fun showScreen(next: Screen) {
        screen = next
        terminalScreen.visibility = if (next == Screen.TERMINAL) View.VISIBLE else View.GONE
        browserScreen.visibility = if (next == Screen.BROWSER) View.VISIBLE else View.GONE
        diagnosticsScreen.visibility = if (next == Screen.DIAGNOSTICS) View.VISIBLE else View.GONE
        mainHandler.removeCallbacks(probeTask)
        mainHandler.removeCallbacks(terminalTimerTask)
        if (next != Screen.BROWSER) {
            updateDiagnostics()
            updateTerminal()
            inspectVisibleMarketData()
            mainHandler.postDelayed(probeTask, PROBE_INTERVAL_MS)
        }
        if (next == Screen.TERMINAL) mainHandler.post(terminalTimerTask)
    }

    private fun addStatusCard(parent: LinearLayout, title: String, initialValue: String): TextView {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(11))
            setBackgroundColor(COLOR_PANEL)
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 12f
            setTextColor(COLOR_MUTED)
        })
        val value = TextView(this).apply {
            text = initialValue
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, dp(4), 0, 0)
        }
        card.addView(value)
        parent.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )
        return value
    }

    private fun sectionTitle(text: String) = TextView(this).apply {
        this.text = text
        textSize = 17f
        setTextColor(Color.WHITE)
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setPadding(0, dp(7), 0, dp(10))
    }

    private fun navButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        textSize = 11f
        minHeight = dp(40)
        minWidth = dp(52)
        setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { action() }
    }

    private fun safeHost(url: String?): String {
        val host = url?.let { Uri.parse(it).host }.orEmpty()
        return if (host.isBlank()) "" else host.take(120)
    }

    private fun isBinoDexHost(host: String): Boolean =
        host == BINODEX_HOST || host.endsWith(".$BINODEX_HOST")

    private fun formatTime(timestamp: Long) =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        webView.onResume()
        mainHandler.removeCallbacks(marketBridgeTask)
        mainHandler.post(marketBridgeTask)
        if (screen != Screen.BROWSER) showScreen(screen)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(probeTask)
        mainHandler.removeCallbacks(terminalTimerTask)
        mainHandler.removeCallbacks(marketBridgeTask)
        webView.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(probeTask)
        mainHandler.removeCallbacks(terminalTimerTask)
        mainHandler.removeCallbacks(marketBridgeTask)
        webView.stopLoading()
        webView.removeAllViews()
        webView.destroy()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (screen != Screen.TERMINAL) {
            showScreen(Screen.TERMINAL)
        } else {
            super.onBackPressed()
        }
    }

    companion object {
        private const val TAG = "BinoDexTerminal"
        private const val BINODEX_HOST = "binodex.app"
        private const val BINODEX_URL = "https://binodex.app/"
        private const val PROBE_INTERVAL_MS = 2_000L
        private const val MARKET_POLL_INTERVAL_MS = 400L
        private const val MARKET_BRIDGE_KEY = "__binoDexSignalTerminalBridge"
        private const val MAX_LOG_EVENTS = 12
        private const val NOT_DETECTED = "Не обнаружено"
        private val COLOR_BACKGROUND = Color.rgb(16, 24, 39)
        private val COLOR_HEADER = Color.rgb(19, 30, 48)
        private val COLOR_PANEL = Color.rgb(27, 40, 60)
        private val COLOR_MUTED = Color.rgb(163, 177, 198)

        private val MARKET_BRIDGE_BOOTSTRAP = """
            (() => {
              const key = '$MARKET_BRIDGE_KEY';
              if (location.origin !== 'https://binodex.app') {
                return JSON.stringify({ installed: false, status: 'origin-rejected' });
              }
              const existing = window[key];
              if (existing && existing.worker) {
                return JSON.stringify({ installed: true, ready: existing.ready });
              }
              const workerEntry = performance.getEntriesByType('resource')
                .map(entry => entry.name)
                .map(name => {
                  try { return new URL(name, location.href); } catch { return null; }
                })
                .find(url => url && url.origin === location.origin &&
                  /^\/assets\/marketStream\.worker-[A-Za-z0-9_-]+\.js$/.test(url.pathname));
              if (!workerEntry) {
                window[key] = {
                  status: 'worker-not-loaded',
                  drain: () => JSON.stringify({
                    installed: false, status: 'worker-not-loaded'
                  })
                };
                return JSON.stringify({ installed: false, status: 'worker-not-loaded' });
              }
              const bridge = {
                worker: null,
                ready: false,
                open: false,
                reconnecting: false,
                hasConnected: false,
                status: 'loading',
                error: null,
                desiredSymbol: null,
                queue: [],
                dropped: 0,
                setPair(symbol) {
                  const next = typeof symbol === 'string' && symbol.trim()
                    ? symbol.trim() : null;
                  if (next === this.desiredSymbol) return;
                  const previous = this.desiredSymbol;
                  this.desiredSymbol = next;
                  if (!this.ready) return;
                  if (previous) this.worker.postMessage({ type: 'UNWATCH', symbol: previous });
                  if (next) this.worker.postMessage({ type: 'WATCH', symbol: next });
                },
                push(event) {
                  this.queue.push(event);
                  if (this.queue.length > 512) {
                    this.queue.shift();
                    this.dropped++;
                  }
                },
                drain() {
                  const result = {
                    installed: true,
                    ready: this.ready,
                    open: this.open,
                    reconnecting: this.reconnecting,
                    status: this.status,
                    error: this.error,
                    expectedSymbol: this.desiredSymbol,
                    events: this.queue,
                    dropped: this.dropped
                  };
                  this.queue = [];
                  this.dropped = 0;
                  return JSON.stringify(result);
                }
              };
              window[key] = bridge;
              try {
                bridge.worker = new Worker(workerEntry.href);
                bridge.worker.onmessage = event => {
                  const message = event.data || {};
                  if (message.type === 'READY') {
                    bridge.ready = true;
                    bridge.status = 'ready';
                    bridge.worker.postMessage({
                      type: 'OPEN', domain: 'api-coins.binodex.app'
                    });
                    if (bridge.desiredSymbol) {
                      bridge.worker.postMessage({
                        type: 'WATCH', symbol: bridge.desiredSymbol
                      });
                    }
                  } else if (message.type === 'STATUS') {
                    bridge.open = message.open === true;
                    bridge.reconnecting = !bridge.open && bridge.hasConnected;
                    if (bridge.open) bridge.hasConnected = true;
                    bridge.status = bridge.open
                      ? 'connected' : (bridge.reconnecting ? 'reconnecting' : 'connecting');
                  } else if (message.type === 'RECONNECT') {
                    bridge.push({
                      type: 'RECONNECT',
                      downMs: Number(message.downMs) || 0
                    });
                  } else if (message.type === 'DATA') {
                    bridge.push({ type: 'DATA', payload: message.payload });
                  }
                };
                bridge.worker.onerror = () => {
                  bridge.status = 'error';
                  bridge.error = 'Chart worker failed to load or run.';
                  bridge.open = false;
                };
                return JSON.stringify({ installed: true, ready: false, status: 'loading' });
              } catch (error) {
                bridge.status = 'error';
                bridge.error = 'Chart worker could not be started.';
                return JSON.stringify({
                  installed: false, status: 'error', error: bridge.error
                });
              }
            })()
        """.trimIndent()

        private val MARKET_BRIDGE_DRAIN = """
            (() => {
              const bridge = window.$MARKET_BRIDGE_KEY;
              return bridge && typeof bridge.drain === 'function'
                ? bridge.drain()
                : JSON.stringify({ installed: false, status: 'missing' });
            })()
        """.trimIndent()

        private val DOM_PROBE = """
            (() => {
              const visible = (el) => {
                const style = window.getComputedStyle(el);
                const rect = el.getBoundingClientRect();
                return style.display !== 'none' && style.visibility !== 'hidden' &&
                  rect.width > 0 && rect.height > 0;
              };
              const selected = (el) => el.matches(
                '[aria-selected="true"],[aria-pressed="true"],[data-selected="true"],[aria-current="true"],:checked'
              );
              const pairPattern = /(?:[A-Z0-9]{2,12}\s*\/\s*[A-Z0-9]{2,12}|[A-Z]{6,12})(?:[\s_-]+OTC)?/i;
              const nonPairWords = new Set(['SECOND', 'SECONDS', 'MINUTE', 'MINUTES', 'HOUR', 'HOURS']);
              const normalizePair = (value) => value.toUpperCase().replace(/[^A-Z0-9]/g, '');
              const parseDuration = (value) => {
                const match = value.match(/(\d+)\s*(s|sec(?:ond(?:s)?)?|m|min(?:ute(?:s)?)?|h|hr|час(?:а|ов)?|мин(?:ута|уты|ут)?|сек(?:унда|унды|унд)?)/i);
                if (!match) return null;
                const amount = Number(match[1]);
                const unit = match[2].toLowerCase();
                const multiplier = unit.startsWith('s') || unit.startsWith('sec') || unit.startsWith('сек')
                  ? 1000
                  : unit.startsWith('h') || unit.startsWith('hr') || unit.startsWith('час')
                    ? 3600000 : 60000;
                return amount * multiplier;
              };
              const pairs = new Map();
              const expiries = new Map();
              const pairValues = new Set();
              const expiryValues = new Set();
              const prices = new Set();
              const selector = '[data-pair],[data-symbol],[data-expiry],[data-expiration],[data-price],[aria-selected="true"],[aria-pressed="true"],[data-selected="true"],[aria-current="true"],:checked,[role="option"],[role="menuitem"]';
              for (const el of document.querySelectorAll(selector)) {
                if (!visible(el)) continue;
                const isCurrent = selected(el) ||
                  el.getAttribute('data-current') === 'true' ||
                  el.getAttribute('data-active') === 'true';
                const dataPair = el.getAttribute('data-pair') || el.getAttribute('data-symbol') || '';
                const text = (el.innerText || el.textContent || '').trim().slice(0, 100);
                const pairMatch = (dataPair || text).match(pairPattern);
                const pairLabel = pairMatch && pairMatch[0].replace(/[\s_-]+/g, ' ').trim();
                const isPair = pairLabel && !nonPairWords.has(pairLabel.toUpperCase());
                const isPairOption = el.matches('[role="option"],[role="menuitem"],[data-pair],[data-symbol]');
                if (isPair && isPairOption) {
                  const label = pairLabel;
                  const value = normalizePair(label);
                  pairs.set(value, { label, value });
                }
                if (isCurrent && isPair) pairValues.add(pairLabel);
                const dataExpiry = el.getAttribute('data-expiry') || el.getAttribute('data-expiration') || '';
                const expiryLabel = dataExpiry || text;
                const durationMs = parseDuration(expiryLabel);
                const isExpiryOption = el.matches('[role="option"],[role="menuitem"],[data-expiry],[data-expiration]');
                if (durationMs !== null && isExpiryOption) {
                  expiries.set(durationMs, { label: expiryLabel.slice(0, 64), value: String(durationMs), durationMs });
                }
                if (isCurrent && durationMs !== null) expiryValues.add(expiryLabel.slice(0, 64));
                const dataPrice = el.getAttribute('data-price');
                if (dataPrice && /^-?\d+(?:[.,]\d+)?$/.test(dataPrice) &&
                    Number.isFinite(Number(dataPrice.replace(',', '.')))) {
                  prices.add(dataPrice);
                }
              }
              return JSON.stringify({
                pair: pairValues.size === 1 ? [...pairValues][0] : '',
                expiry: expiryValues.size === 1 ? [...expiryValues][0] : '',
                price: prices.size === 1 ? [...prices][0] : '',
                pairOptions: [...pairs.values()],
                expiryOptions: [...expiries.values()],
                source: 'Visible WebView DOM observation; no server tick stream'
              });
            })()
        """.trimIndent()
    }
}
