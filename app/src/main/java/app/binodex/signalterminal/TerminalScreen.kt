package app.binodex.signalterminal

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PlatformOption(
    val label: String,
    val normalizedValue: String,
    val durationMs: Long? = null
)

data class PlatformSnapshot(
    val pair: String?,
    val expiry: String?,
    val price: String?,
    val pairOptions: List<PlatformOption>,
    val expiryOptions: List<PlatformOption>,
    val observedAt: Long,
    val source: String
)

class TerminalScreen(
    private val activity: Activity,
    private val openPlatform: () -> Unit,
    private val openDiagnostics: () -> Unit,
    private val revealPairOptions: () -> Unit,
    private val revealExpiryOptions: () -> Unit,
    private val selectPair: (PlatformOption) -> Unit,
    private val selectExpiry: (PlatformOption) -> Unit
) : ScrollView(activity) {
    private val engine = TitanEngine()
    private val pairValue = valueView()
    private val expiryValue = valueView()
    private val priceValue = valueView()
    private val quoteState = valueView()
    private val signalValue = valueView()
    private val signalDetails = valueView()
    private val signalTimer = valueView()
    private val tradeTimer = valueView()
    private val statisticsValue = valueView()
    private val modeButton = actionButton("РЕЖИМ: РУЧНОЙ")
    private val expiryButton = actionButton("ЭКСПИРАЦИЯ")
    private val pairButton = actionButton("ВЫБРАТЬ ПАРУ")
    private val signalButton = actionButton("ПОЛУЧИТЬ СИГНАЛ")
    private val enteredButton = actionButton("Я ВОШЁЛ В СДЕЛКУ")
    private val resultButtons = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
    }

    private var snapshot: PlatformSnapshot? = null
    private var expiryMode = ExpiryMode.MANUAL
    private var selectedExpiry: TradeExpiry? = null
    private var pendingPair: String? = null
    private var pendingExpiry: Long? = null
    private var pendingPairSince: Long? = null
    private var pendingExpirySince: Long? = null
    private var signal: TitanSignal? = null
    private var manualEntryAt: Long? = null
    private var manualExpiresAt: Long? = null
    private var quoteConnected = false
    private var lastObservedPair: String? = null
    private var lastObservedExpiry: String? = null
    private var pairSyncStatus = "Ожидание состояния страницы"
    private var expirySyncStatus = "Ожидание состояния страницы"

    init {
        setFillViewport(true)
        setBackgroundColor(COLOR_BACKGROUND)
        addView(buildContent())
        modeButton.setOnClickListener {
            expiryMode = if (expiryMode == ExpiryMode.MANUAL) {
                ExpiryMode.AUTOMATIC
            } else {
                ExpiryMode.MANUAL
            }
            updateMode()
        }
        pairButton.setOnClickListener { showPairPicker() }
        expiryButton.setOnClickListener { showExpiryPicker() }
        signalButton.setOnClickListener { requestSignal() }
        enteredButton.setOnClickListener { confirmManualEntry() }
        enteredButton.isEnabled = false
        updateMode()
        updateCountdown(System.currentTimeMillis())
    }

    internal fun updatePlatform(
        nextSnapshot: PlatformSnapshot?,
        pageReady: Boolean,
        websocketConnected: Boolean = false,
        tickCount: Int = 0,
        lastTickAt: Long? = null,
        lastTick: MarketTick? = null,
        feedStatus: String? = null
    ) {
        snapshot = nextSnapshot
        quoteConnected = websocketConnected
        val activePair = nextSnapshot?.pair
        if (!activePair.isNullOrBlank()) {
            if (enginePair != activePair) {
                engine.selectPair(activePair)
                enginePair = activePair
                signal = null
            }
        } else if (enginePair != null) {
            engine.clear()
            enginePair = null
            signal = null
        }
        val now = System.currentTimeMillis()
        val observedExpiryMs = nextSnapshot?.expiry?.let(MarketValueParser::durationMs)
        val pairWasPending = pendingPair != null
        if (activePair != lastObservedPair) {
            pairSyncStatus = when {
                lastObservedPair == null && activePair != null ->
                    "Текущее значение прочитано из видимого DOM"
                !pairWasPending -> "Изменение пары замечено на платформе"
                else -> pairSyncStatus
            }
            lastObservedPair = activePair
        }
        val expiryWasPending = pendingExpiry != null
        if (nextSnapshot?.expiry != lastObservedExpiry) {
            expirySyncStatus = when {
                lastObservedExpiry == null && nextSnapshot?.expiry != null ->
                    "Текущее значение прочитано из видимого DOM"
                !expiryWasPending -> "Изменение экспирации замечено на платформе"
                else -> expirySyncStatus
            }
            lastObservedExpiry = nextSnapshot?.expiry
        }
        pendingPair?.let { requested ->
            if (MarketValueParser.normalizePair(activePair.orEmpty()) ==
                MarketValueParser.normalizePair(requested)
            ) {
                pendingPair = null
                pendingPairSince = null
                pairSyncStatus = "Платформа подтвердила выбранную пару"
            } else if (now - (pendingPairSince ?: now) > SELECTION_CONFIRMATION_TIMEOUT_MS) {
                pendingPair = null
                pendingPairSince = null
                pairSyncStatus = "Платформа не подтвердила переключение"
            }
        }
        pairValue.text = buildString {
            append(activePair ?: "Платформа не подтвердила пару")
            append("\n$pairSyncStatus")
            if (pendingPair != null) append("\nОжидание подтверждения платформы…")
        }
        expiryValue.text = buildString {
            append(nextSnapshot?.expiry ?: "Платформа не подтвердила экспирацию")
            pendingExpiry?.let {
                if (observedExpiryMs == it) {
                    pendingExpiry = null
                    pendingExpirySince = null
                    selectedExpiry = TradeExpiry.OPTIONS.firstOrNull { option ->
                        option.durationMs == it
                    }
                    expirySyncStatus = "Платформа подтвердила экспирацию"
                    updateMode()
                } else if (now - (pendingExpirySince ?: now) > SELECTION_CONFIRMATION_TIMEOUT_MS) {
                    pendingExpiry = null
                    pendingExpirySince = null
                    expirySyncStatus = "Платформа не подтвердила переключение"
                } else {
                    append(" · ожидается подтверждение")
                }
            }
            if (pendingExpiry == null && observedExpiryMs != null) {
                selectedExpiry = TradeExpiry.OPTIONS.firstOrNull { it.durationMs == observedExpiryMs }
                if (expirySyncStatus == "Ожидание состояния страницы") {
                    expirySyncStatus = "Текущее значение прочитано из видимого DOM"
                }
            }
            append("\n$expirySyncStatus")
        }
        updateMode()
        priceValue.text = lastTick?.let {
            "${it.price} · тик ${formatTime(it.timestampMs)}"
        } ?: nextSnapshot?.price?.let {
            "$it · DOM-наблюдение ${formatTime(nextSnapshot.observedAt)}"
        } ?: "Цена не обнаружена"
        quoteState.text = buildString {
            append(if (websocketConnected) "WebSocket подключён" else "WebSocket: нет подтверждённого потока")
            feedStatus?.takeIf { it.isNotBlank() }?.let { append("\nИсточник: $it") }
            append("\nТиков: $tickCount")
            append("\nПоследний тик: ")
            append(lastTickAt?.let(::formatTime) ?: "не получен")
            append("\nЗадержка: ")
            append(lastTickAt?.let { "${(System.currentTimeMillis() - it).coerceAtLeast(0)} мс" } ?: "нет данных")
            append("\nСтраница: ")
            append(if (pageReady) "доступна" else "не готова")
            append("\nЦена DOM не считается потоком тиков")
        }
        if (signal != null && !engine.isValid(signal!!, System.currentTimeMillis())) {
            signal = null
            signalValue.text = "СИГНАЛ АННУЛИРОВАН"
            signalDetails.text = "Рыночные данные устарели или цена вышла из допустимого диапазона."
        }
        updateCountdown(System.currentTimeMillis())
    }

    internal fun onMarketTick(tick: MarketTick) {
        val activePair = snapshot?.pair ?: return
        if (MarketValueParser.normalizePair(activePair) !=
            MarketValueParser.normalizePair(tick.pair)
        ) return
        if (enginePair != activePair) {
            engine.selectPair(activePair)
            enginePair = activePair
        }
        if (!engine.onTick(tick)) return
        val current = signal
        if (current != null && !engine.isValid(current, System.currentTimeMillis())) {
            signal = null
            signalValue.text = "СИГНАЛ АННУЛИРОВАН"
            signalDetails.text = "Цена изменилась после формирования сигнала."
            enteredButton.isEnabled = false
        }
        priceValue.text = "${tick.price} · тик ${formatTime(tick.timestampMs)}"
        updateCountdown(System.currentTimeMillis())
    }

    internal fun onMarketDataGap(reason: String) {
        val activePair = snapshot?.pair
        engine.clear()
        enginePair = null
        if (!activePair.isNullOrBlank()) {
            engine.selectPair(activePair)
            enginePair = activePair
        }
        signal = null
        signalValue.text = "АНАЛИЗ СБРОШЕН"
        signalDetails.text = reason
        enteredButton.isEnabled = false
        updateCountdown(System.currentTimeMillis())
    }

    fun selectionFailed(message: String, pairSelection: Boolean) {
        if (pairSelection) {
            pendingPair = null
            pendingPairSince = null
            pairSyncStatus = "Переключение не подтверждено"
        } else {
            pendingExpiry = null
            pendingExpirySince = null
            expirySyncStatus = "Переключение не подтверждено"
        }
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    fun updateCountdown(nowMs: Long) {
        val currentSignal = signal
        if (currentSignal != null && !engine.isValid(currentSignal, nowMs)) {
            signal = null
            signalValue.text = "СИГНАЛ АННУЛИРОВАН"
            signalDetails.text = "Истёк срок сигнала или рынок изменился; повторно проверьте данные."
            enteredButton.isEnabled = false
        }
        val activeSignal = signal
        signalTimer.text = activeSignal?.let {
            "Срок действия сигнала: ${remaining(it.validUntilMs, nowMs)}"
        } ?: "Срок действия сигнала: —"
        tradeTimer.text = manualEntryAt?.let {
            val expiryAt = manualExpiresAt ?: it
            "Экспирация после ручного входа: ${remaining(expiryAt, nowMs)}"
        } ?: "Вход в сделку пользователем не подтверждён"
    }

    private var enginePair: String? = null

    private fun buildContent(): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        content.addView(TextView(activity).apply {
            text = "TITAN ENGINE"
            textSize = 12f
            letterSpacing = 0.12f
            setTextColor(COLOR_ACCENT)
            setPadding(0, 0, 0, dp(4))
        })
        content.addView(TextView(activity).apply {
            text = "Рыночный терминал"
            textSize = 26f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        content.addView(quoteState, cardParams())

        content.addView(sectionLabel("АКТИВНЫЙ ИНСТРУМЕНТ"))
        content.addView(pairValue, cardParams())
        content.addView(pairButton, buttonParams(top = 6))
        content.addView(expiryValue, cardParams(top = 8))
        content.addView(modeButton, buttonParams(top = 6))
        content.addView(expiryButton, buttonParams(top = 6))
        content.addView(sectionLabel("РЫНОЧНАЯ ЦЕНА"))
        content.addView(priceValue, cardParams())

        content.addView(sectionLabel("СЦЕНАРИЙ"))
        val signalPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(20), dp(16), dp(20))
            setBackgroundColor(COLOR_PANEL)
        }
        signalPanel.addView(signalValue.apply {
            text = "ОЖИДАНИЕ ПОДТВЕРЖДЁННЫХ ТИКОВ"
            textSize = 19f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        })
        signalPanel.addView(signalDetails.apply {
            text = "Серверный поток BinoDex не подтверждён. Сигналы без реальных тиков отключены."
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(8), 0, 0)
        })
        signalPanel.addView(signalTimer.apply {
            textSize = 13f
            setTextColor(COLOR_ACCENT)
            setPadding(0, dp(10), 0, 0)
        })
        signalPanel.addView(tradeTimer.apply {
            textSize = 13f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(5), 0, 0)
        })
        content.addView(signalPanel, cardParams(top = 4))
        content.addView(signalButton, buttonParams(top = 14, height = 58))
        content.addView(enteredButton, buttonParams(top = 8))
        resultButtons.apply {
            addView(resultButton("ПЛЮС") { recordResult(true) }, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(resultButton("МИНУС") { recordResult(false) }, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                leftMargin = dp(8)
            })
            visibility = View.GONE
        }
        content.addView(resultButtons, buttonParams(top = 8))
        content.addView(statisticsValue.apply {
            val wins = activity.getPreferences(Activity.MODE_PRIVATE).getInt(KEY_WINS, 0)
            val losses = activity.getPreferences(Activity.MODE_PRIVATE).getInt(KEY_LOSSES, 0)
            text = "Ручная статистика · плюс $wins / минус $losses"
            textSize = 12f
            setTextColor(COLOR_MUTED)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, dp(10), 0, 0)
        })

        val navigation = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(actionButton("ПЛАТФОРМА").apply {
                setOnClickListener { openPlatform() }
            }, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(actionButton("ДИАГНОСТИКА").apply {
                setOnClickListener { openDiagnostics() }
            }, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                leftMargin = dp(8)
            })
        }
        content.addView(navigation, buttonParams(top = 18))
        return content
    }

    private fun showPairPicker() {
        showPairPicker(allowReveal = true)
    }

    fun showPairOptions() {
        showPairPicker(allowReveal = false)
    }

    private fun showPairPicker(allowReveal: Boolean) {
        val options = snapshot?.pairOptions.orEmpty()
            .distinctBy { MarketValueParser.normalizePair(it.normalizedValue) }
        if (options.isEmpty()) {
            if (allowReveal) {
                revealPairOptions()
                return
            }
            AlertDialog.Builder(activity)
                .setTitle("Пары не обнаружены")
                .setMessage(
                    "Текущая страница не раскрыла список видимых вариантов пары. " +
                        "Ничего не будет выбрано или подтверждено вместо платформы."
                )
                .setPositiveButton("Открыть BinoDex") { _, _ -> openPlatform() }
                .setNegativeButton("Закрыть", null)
                .show()
            return
        }
        val displayedOptions = options.sortedBy { it.label.contains("OTC", ignoreCase = true) }
            .associateBy { option ->
                val group = if (option.label.contains("OTC", ignoreCase = true)) "OTC" else "Обычная"
                "$group · ${option.label}"
            }
        showSearchableOptions("Пары BinoDex", displayedOptions.keys.toList()) { selected ->
            val option = displayedOptions.getValue(selected)
            pendingPair = option.normalizedValue
            pendingPairSince = System.currentTimeMillis()
            pairSyncStatus = "Отправлен запрос через видимый пункт интерфейса"
            selectPair(option)
        }
    }

    private fun showExpiryPicker() {
        showExpiryPicker(allowReveal = true)
    }

    fun showExpiryOptions() {
        showExpiryPicker(allowReveal = false)
    }

    private fun showExpiryPicker(allowReveal: Boolean) {
        val options = snapshot?.expiryOptions.orEmpty()
            .filter { it.durationMs != null }
            .filter { option -> TradeExpiry.OPTIONS.any { it.durationMs == option.durationMs } }
            .distinctBy { it.durationMs }
        if (options.isEmpty()) {
            if (allowReveal) {
                revealExpiryOptions()
                return
            }
            AlertDialog.Builder(activity)
                .setTitle("Экспирации не обнаружены")
                .setMessage(
                    "Платформа не раскрыла видимые пункты выбора экспирации. " +
                        "Локальное значение не будет выдано за подтверждённую настройку BinoDex."
                )
                .setPositiveButton("Открыть BinoDex") { _, _ -> openPlatform() }
                .setNegativeButton("Закрыть", null)
                .show()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle("Экспирация BinoDex")
            .setItems(options.map { it.label }.toTypedArray()) { _, index ->
                val option = options[index]
                pendingExpiry = option.durationMs
                pendingExpirySince = System.currentTimeMillis()
                expirySyncStatus = "Отправлен запрос через видимый пункт интерфейса"
                selectExpiry(option)
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showSearchableOptions(
        title: String,
        options: List<String>,
        onSelected: (String) -> Unit
    ) {
        val input = EditText(activity).apply {
            hint = "Поиск"
            setSingleLine()
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        val list = ListView(activity)
        val adapter = ArrayAdapter(activity, android.R.layout.simple_list_item_1, options)
        list.adapter = adapter
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(input)
            addView(list, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(280)
            ))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(container)
            .setNegativeButton("Закрыть", null)
            .create()
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                adapter.filter.filter(s)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        list.setOnItemClickListener { _, _, position, _ ->
            val selected = adapter.getItem(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            onSelected(selected)
        }
        dialog.show()
    }

    private fun requestSignal() {
        val currentPair = snapshot?.pair
        if (!quoteConnected || currentPair.isNullOrBlank()) {
            signal = null
            signalValue.text = "СИГНАЛ НЕ СФОРМИРОВАН"
            signalDetails.text =
                "Нет подтверждённого WebSocket-потока реальных тиков и активной пары. " +
                    "DOM-наблюдение цены тиками не считается."
            Toast.makeText(activity, "Выдача сигнала заблокирована: нет реальных тиков", Toast.LENGTH_LONG).show()
            return
        }
        when (val result = engine.analyze(
            System.currentTimeMillis(),
            expiryMode,
            selectedExpiry
        )) {
            is TitanAnalysis.Rejected -> {
                signal = null
                signalValue.text = "НЕТ ДОСТОВЕРНОГО СЕТАПА"
                signalDetails.text = result.reason
            }
            is TitanAnalysis.Ready -> {
                signal = result.signal
                signalValue.text = when (result.signal.direction) {
                    SignalDirection.BUY -> "BUY · ВВЕРХ"
                    SignalDirection.SELL -> "SELL · ВНИЗ"
                }
                signalDetails.text = buildString {
                    append("${result.signal.pair} · вход ${result.signal.entryPrice}")
                    append("\nСогласие моделей (не вероятность): ${result.signal.modelAgreementPercent}%")
                    append("\nЭкспирация сделки: ${result.signal.tradeExpiry.label}")
                    append("\nВремя: ${formatTime(result.signal.formedAtMs)}")
                    append("\nСигнал действует до: ${formatTime(result.signal.validUntilMs)}")
                    append("\n${result.signal.rationale.joinToString("; ")}")
                }
                enteredButton.isEnabled = true
                updateCountdown(System.currentTimeMillis())
            }
        }
    }

    private fun confirmManualEntry() {
        val current = signal
        if (current == null || !engine.isValid(current, System.currentTimeMillis())) {
            signal = null
            signalValue.text = "СИГНАЛ УСТАРЕЛ"
            signalDetails.text = "Ручной вход не зарегистрирован: обновите анализ."
            enteredButton.isEnabled = false
            return
        }
        manualEntryAt = System.currentTimeMillis()
        manualExpiresAt = manualEntryAt!! + current.tradeExpiry.durationMs
        enteredButton.isEnabled = false
        resultButtons.visibility = View.VISIBLE
        signalDetails.append("\nОтметка пользователя о ручном входе: ${formatTime(manualEntryAt!!)}")
        updateCountdown(manualEntryAt!!)
    }

    private fun recordResult(won: Boolean) {
        if (manualEntryAt == null) return
        val prefs = activity.getPreferences(Activity.MODE_PRIVATE)
        val key = if (won) KEY_WINS else KEY_LOSSES
        prefs.edit().putInt(key, prefs.getInt(key, 0) + 1).apply()
        manualEntryAt = null
        manualExpiresAt = null
        resultButtons.visibility = View.GONE
        enteredButton.isEnabled = false
        tradeTimer.text = if (won) "Ручной результат сохранён: плюс" else "Ручной результат сохранён: минус"
        val wins = prefs.getInt(KEY_WINS, 0)
        val losses = prefs.getInt(KEY_LOSSES, 0)
        statisticsValue.text = "Ручная статистика · плюс $wins / минус $losses"
    }

    private fun updateMode() {
        modeButton.text = if (expiryMode == ExpiryMode.MANUAL) {
            "РЕЖИМ ЭКСПИРАЦИИ: РУЧНОЙ"
        } else {
            "РЕЖИМ ЭКСПИРАЦИИ: АВТО"
        }
        expiryButton.isEnabled = expiryMode == ExpiryMode.MANUAL
        expiryButton.text = selectedExpiry?.let { "ЭКСПИРАЦИЯ ДВИЖКА: ${it.label.uppercase(Locale.getDefault())}" }
            ?: "ВЫБРАТЬ ЭКСПИРАЦИЮ ДВИЖКА"
    }

    private fun resultButton(label: String, action: () -> Unit) = Button(activity).apply {
        text = label
        setOnClickListener { action() }
    }

    private fun sectionLabel(text: String) = TextView(activity).apply {
        this.text = text
        textSize = 11f
        letterSpacing = 0.08f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(COLOR_MUTED)
        setPadding(0, dp(18), 0, dp(6))
    }

    private fun valueView() = TextView(activity).apply {
        textSize = 15f
        setTextColor(Color.WHITE)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setBackgroundColor(COLOR_PANEL)
    }

    private fun actionButton(textValue: String) = Button(activity).apply {
        text = textValue
        textSize = 12f
        minHeight = dp(44)
        setTextColor(Color.WHITE)
        setBackgroundColor(COLOR_BUTTON)
    }

    private fun cardParams(top: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply {
        if (top > 0) topMargin = dp(top)
    }

    private fun buttonParams(top: Int = 0, height: Int = 48) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        dp(height)
    ).apply {
        if (top > 0) topMargin = dp(top)
    }

    private fun remaining(until: Long, now: Long): String {
        val seconds = ((until - now).coerceAtLeast(0) + 999) / 1_000
        return "%02d:%02d".format(seconds / 60, seconds % 60)
    }

    private fun formatTime(timestamp: Long) =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val SELECTION_CONFIRMATION_TIMEOUT_MS = 5_000L
        private const val KEY_WINS = "manual_trade_wins"
        private const val KEY_LOSSES = "manual_trade_losses"
        private val COLOR_BACKGROUND = Color.rgb(12, 18, 31)
        private val COLOR_PANEL = Color.rgb(25, 36, 55)
        private val COLOR_BUTTON = Color.rgb(30, 83, 83)
        private val COLOR_ACCENT = Color.rgb(56, 220, 159)
        private val COLOR_MUTED = Color.rgb(157, 174, 195)
    }
}
