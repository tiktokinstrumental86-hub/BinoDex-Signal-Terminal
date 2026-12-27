package app.binodex.signalterminal

internal enum class MarketFeedConnection {
    WAITING_FOR_PAGE,
    WAITING_FOR_WORKER,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR
}

internal data class MarketFeedSnapshot(
    val connection: MarketFeedConnection,
    val pair: String?,
    val tickCount: Int,
    val lastTick: MarketTick?,
    val error: String?
)

internal class BinoDexMarketDataAdapter(
    private val maxTickAgeMs: Long = MAX_TICK_AGE_MS,
    private val maxFutureSkewMs: Long = MAX_FUTURE_SKEW_MS
) {
    private var connection = MarketFeedConnection.WAITING_FOR_PAGE
    private var selectedPair: String? = null
    private var tickCount = 0
    private var lastTick: MarketTick? = null
    private var error: String? = null

    fun selectPair(pair: String?): String? {
        val nextPair = pair?.trim()?.takeIf(String::isNotEmpty)
        if (nextPair != selectedPair) {
            selectedPair = nextPair
            tickCount = 0
            lastTick = null
        }

        if (nextPair == null) {
            connection = MarketFeedConnection.WAITING_FOR_PAGE
            error = null
            return null
        }

        if (MarketValueParser.normalizePair(nextPair).contains("OTC")) {
            connection = MarketFeedConnection.ERROR
            error = "The first-party market worker subscribes with otc=false; OTC data is unsupported."
            return null
        }

        if (connection != MarketFeedConnection.ERROR) error = null
        return nextPair
    }

    fun onPageUnavailable() {
        connection = MarketFeedConnection.WAITING_FOR_PAGE
        selectedPair = null
        tickCount = 0
        lastTick = null
        error = null
    }

    fun onWorkerUnavailable(reason: String) {
        connection = MarketFeedConnection.ERROR
        tickCount = 0
        lastTick = null
        error = reason
    }

    fun onWorkerReady() {
        if (selectedPair != null && !isOtcSelected()) {
            connection = MarketFeedConnection.CONNECTING
            error = null
        }
    }

    fun onReconnect() {
        if (selectedPair == null || isOtcSelected()) return
        connection = MarketFeedConnection.CONNECTING
        tickCount = 0
        lastTick = null
        error = null
    }

    fun updateConnection(open: Boolean, reconnecting: Boolean) {
        if (isOtcSelected() || connection == MarketFeedConnection.ERROR) return
        connection = when {
            open -> MarketFeedConnection.CONNECTED
            reconnecting -> MarketFeedConnection.RECONNECTING
            else -> MarketFeedConnection.CONNECTING
        }
        error = null
    }

    fun acceptTick(
        symbol: String,
        price: Double,
        timestampMs: Long,
        receivedAtMs: Long
    ): MarketTick? {
        val pair = selectedPair ?: return null
        if (connection != MarketFeedConnection.CONNECTED || isOtcSelected()) return null
        if (MarketValueParser.normalizePair(symbol) != MarketValueParser.normalizePair(pair)) {
            return null
        }
        if (!price.isFinite() || price <= 0.0 || timestampMs <= 0L) return null
        if (timestampMs > receivedAtMs + maxFutureSkewMs) return null
        if (receivedAtMs - timestampMs > maxTickAgeMs) return null
        if (lastTick?.timestampMs?.let { timestampMs <= it } == true) return null

        val tick = MarketTick(
            pair = pair,
            price = price,
            timestampMs = timestampMs,
            provenance = TickProvenance.BINODEX_FIRST_PARTY_WORKER
        )
        lastTick = tick
        tickCount++
        return tick
    }

    fun onDataLoss(reason: String) {
        connection = MarketFeedConnection.ERROR
        tickCount = 0
        lastTick = null
        error = reason
    }

    fun snapshot() = MarketFeedSnapshot(
        connection = connection,
        pair = selectedPair,
        tickCount = tickCount,
        lastTick = lastTick,
        error = error
    )

    private fun isOtcSelected() =
        selectedPair?.let { MarketValueParser.normalizePair(it).contains("OTC") } == true

    private companion object {
        const val MAX_TICK_AGE_MS = 3_000L
        const val MAX_FUTURE_SKEW_MS = 1_000L
    }
}
