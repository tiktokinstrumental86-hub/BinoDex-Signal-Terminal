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
            text = "Диагностика наблюдает только видимые DOM-атрибуты. По явному выбору она может нажать один точно совпадающий видимый пункт интерфейса и затем проверить состояние. Cookies/токены не читаются, WebSocket не перехватывается и не меняется. DOM-цена не является потоком тиков; сигналы заблокированы без подтверждённых реальных тиков."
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
                    updateDiagnostics()
                    updateTerminal()
                    recordDiagnosticEvent("Загрузка страницы: ${pageHost.ifBlank { "хост не определён" }}")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    pageReady = true
                    pageState = "Страница загружена"
                    pageHost = safeHost(url)
                    bridgeStateView.text = "Не подтверждён — WebView не показывает кадры WebSocket нативному коду"
                    updateDiagnostics()
                    recordDiagnosticEvent("Страница загружена: ${pageHost.ifBlank { "хост не определён" }}")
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
                updateDiagnostics()
                sourceValueView.text = "Не удалось разобрать результат безопасной DOM-проверки"
                Log.w(TAG, "DOM diagnostic did not return a usable snapshot")
                updateRefreshedTime(System.currentTimeMillis())
                onComplete?.invoke()
                return@evaluateJavascript
            }
            val previous = latestSnapshot
            latestSnapshot = snapshot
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
        priceValueView.text = snapshot?.price ?: NOT_DETECTED
        sourceValueView.text = snapshot?.source ?: "Видимые DOM-атрибуты; официальный native bridge не подтверждён"
        if (snapshot == null) refreshedValueView.text = "Нет актуального DOM-наблюдения"
        else updateRefreshedTime(snapshot.observedAt)
        updateTerminal()
    }

    private fun updateTerminal() {
        if (!::terminalScreen.isInitialized) return
        terminalScreen.updatePlatform(
            nextSnapshot = latestSnapshot,
            pageReady = pageReady,
            websocketConnected = false,
            tickCount = 0,
            lastTickAt = null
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
        if (screen != Screen.BROWSER) showScreen(screen)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(probeTask)
        mainHandler.removeCallbacks(terminalTimerTask)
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
        private const val MAX_LOG_EVENTS = 12
        private const val NOT_DETECTED = "Не обнаружено"
        private val COLOR_BACKGROUND = Color.rgb(16, 24, 39)
        private val COLOR_HEADER = Color.rgb(19, 30, 48)
        private val COLOR_PANEL = Color.rgb(27, 40, 60)
        private val COLOR_MUTED = Color.rgb(163, 177, 198)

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
