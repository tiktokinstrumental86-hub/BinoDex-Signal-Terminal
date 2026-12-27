package app.binodex.signalterminal

import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

// AUTHENTICATED_BINODEX must only be assigned by a verified live-feed adapter.
internal enum class TickProvenance {
    UNVERIFIED,
    TEST_FIXTURE,
    AUTHENTICATED_BINODEX,
    BINODEX_FIRST_PARTY_WORKER
}

internal data class MarketTick(
    val pair: String,
    val price: Double,
    val timestampMs: Long,
    val provenance: TickProvenance = TickProvenance.UNVERIFIED
)

internal data class OhlcCandle(
    val startMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val tickCount: Int
)

internal enum class SignalDirection { BUY, SELL }

internal enum class ExpiryMode { MANUAL, AUTOMATIC }

internal data class TradeExpiry(val label: String, val durationMs: Long) {
    companion object {
        val OPTIONS = listOf(
            TradeExpiry("5 секунд", 5_000),
            TradeExpiry("10 секунд", 10_000),
            TradeExpiry("15 секунд", 15_000),
            TradeExpiry("30 секунд", 30_000),
            TradeExpiry("1 минута", 60_000),
            TradeExpiry("2 минуты", 120_000),
            TradeExpiry("3 минуты", 180_000),
            TradeExpiry("5 минут", 300_000),
            TradeExpiry("10 минут", 600_000),
            TradeExpiry("15 минут", 900_000),
            TradeExpiry("30 минут", 1_800_000),
            TradeExpiry("1 час", 3_600_000)
        )
    }
}

internal data class TitanSignal(
    val pair: String,
    val direction: SignalDirection,
    val entryPrice: Double,
    val modelAgreementPercent: Int,
    val formedAtMs: Long,
    val validUntilMs: Long,
    val tradeExpiry: TradeExpiry,
    val invalidationDistance: Double,
    val rationale: List<String>
)

internal sealed interface TitanAnalysis {
    data class Ready(val signal: TitanSignal) : TitanAnalysis
    data class Rejected(val reason: String) : TitanAnalysis
}

internal class OhlcAggregator(
    private val intervalMs: Long = 1_000,
    private val maxCandles: Int = 600
) {
    private val completed = ArrayDeque<OhlcCandle>()
    private var current: OhlcCandle? = null
    private var lastTimestampMs = -1L

    init {
        require(intervalMs > 0)
        require(maxCandles > 0)
    }

    @Synchronized
    fun add(tick: MarketTick): OhlcCandle? {
        if (!tick.price.isFinite() || tick.price <= 0 ||
            tick.timestampMs < 0 || tick.timestampMs <= lastTimestampMs
        ) {
            return null
        }
        lastTimestampMs = tick.timestampMs
        val bucketStart = tick.timestampMs / intervalMs * intervalMs
        val active = current
        if (active == null) {
            current = OhlcCandle(bucketStart, tick.price, tick.price, tick.price, tick.price, 1)
            return null
        }
        if (bucketStart < active.startMs) return null
        if (bucketStart == active.startMs) {
            current = active.copy(
                high = max(active.high, tick.price),
                low = minOf(active.low, tick.price),
                close = tick.price,
                tickCount = active.tickCount + 1
            )
            return null
        }
        completed.addLast(active)
        while (completed.size > maxCandles) completed.removeFirst()
        current = OhlcCandle(bucketStart, tick.price, tick.price, tick.price, tick.price, 1)
        return active
    }

    @Synchronized
    fun snapshot(includeCurrent: Boolean = true): List<OhlcCandle> =
        buildList(completed.size + if (includeCurrent && current != null) 1 else 0) {
            addAll(completed)
            if (includeCurrent) current?.let(::add)
        }

    @Synchronized
    fun clear() {
        completed.clear()
        current = null
        lastTimestampMs = -1L
    }
}

internal class TitanEngine(
    private val candleIntervalMs: Long = 1_000,
    private val maxTicks: Int = 600,
    private val acceptTestFixturesForUnitTests: Boolean = false
) {
    private val ticks = ArrayDeque<MarketTick>()
    private val candles = OhlcAggregator(candleIntervalMs, maxTicks)
    private var activePair: String? = null

    @Synchronized
    fun selectPair(pair: String) {
        val normalized = pair.trim()
        require(normalized.isNotEmpty())
        if (activePair != normalized) {
            activePair = normalized
            ticks.clear()
            candles.clear()
        }
    }

    @Synchronized
    fun clear() {
        activePair = null
        ticks.clear()
        candles.clear()
    }

    @Synchronized
    fun onTick(tick: MarketTick): Boolean {
        val pair = activePair ?: return false
        val sourceAllowed = tick.provenance == TickProvenance.AUTHENTICATED_BINODEX ||
            tick.provenance == TickProvenance.BINODEX_FIRST_PARTY_WORKER ||
            (acceptTestFixturesForUnitTests && tick.provenance == TickProvenance.TEST_FIXTURE)
        if (!sourceAllowed) return false
        val previous = ticks.peekLast()
        if (tick.pair != pair || !tick.price.isFinite() || tick.price <= 0 ||
            tick.timestampMs < 0 || (previous != null && tick.timestampMs <= previous.timestampMs)
        ) {
            return false
        }
        ticks.addLast(tick)
        while (ticks.size > maxTicks) ticks.removeFirst()
        candles.add(tick)
        return true
    }

    @Synchronized
    fun tickCount(): Int = ticks.size

    @Synchronized
    fun candleSnapshot(): List<OhlcCandle> = candles.snapshot()

    @Synchronized
    fun analyze(
        nowMs: Long,
        expiryMode: ExpiryMode,
        manualExpiry: TradeExpiry? = null
    ): TitanAnalysis {
        val pair = activePair ?: return TitanAnalysis.Rejected("Не подтверждена валютная пара")
        val data = ticks.toList()
        if (data.size < MIN_TICKS) {
            return TitanAnalysis.Rejected("Недостаточно тиков: требуется минимум $MIN_TICKS")
        }
        val last = data.last()
        if (nowMs < last.timestampMs || nowMs - last.timestampMs > MAX_TICK_AGE_MS) {
            return TitanAnalysis.Rejected("Рыночные данные устарели")
        }
        if (last.timestampMs - data.first().timestampMs < MIN_HISTORY_MS) {
            return TitanAnalysis.Rejected("Недостаточна длительность истории тиков")
        }

        val returns = data.zipWithNext { first, second ->
            (second.price - first.price) / first.price
        }
        val recentReturns = returns.takeLast(20)
        val tickVolatility = standardDeviation(recentReturns)
        if (!tickVolatility.isFinite() || tickVolatility <= 0.0) {
            return TitanAnalysis.Rejected("Недостаточно движения цены для оценки рынка")
        }

        val shortReturn = percentChange(data, 10_000)
        val mediumReturn = percentChange(data, 30_000)
        val trendVote = directionOf(shortReturn, tickVolatility * 2) *
            directionOf(mediumReturn, tickVolatility * 3)
        val trend = if (trendVote > 0) directionOf(mediumReturn, 0.0) else 0

        val momentumMean = recentReturns.average()
        val momentum = directionOf(momentumMean, tickVolatility * 0.2)

        val prior = data.dropLast(3).takeLast(20)
        val priorHigh = prior.maxOfOrNull { it.price } ?: last.price
        val priorLow = prior.minOfOrNull { it.price } ?: last.price
        val breakout = when {
            last.price > priorHigh + last.price * tickVolatility * 0.5 -> 1
            last.price < priorLow - last.price * tickVolatility * 0.5 -> -1
            else -> 0
        }
        val lastThree = data.takeLast(3)
        val tailHigh = lastThree.maxOf { it.price }
        val tailLow = lastThree.minOf { it.price }
        val failedBreakout = when {
            tailHigh > priorHigh && last.price < priorHigh -> -1
            tailLow < priorLow && last.price > priorLow -> 1
            else -> 0
        }
        val priorRange = max(priorHigh - priorLow, last.price * tickVolatility * 4)
        val nearSupport = last.price - priorLow <= priorRange * 0.15
        val nearResistance = priorHigh - last.price <= priorRange * 0.15
        val shortReversal = last.price - data[data.lastIndex - 3].price
        val supportResistanceVote = when {
            nearSupport && shortReversal > last.price * tickVolatility * 2 -> 1
            nearResistance && shortReversal < -last.price * tickVolatility * 2 -> -1
            else -> 0
        }

        val recentCandles = candles.snapshot().takeLast(5)
        val candleBodyRatio = recentCandles.mapNotNull { candle ->
            val range = candle.high - candle.low
            if (range <= 0) null else (candle.close - candle.open) / range
        }.average()
        val candleVote = directionOf(candleBodyRatio, 0.15)
        val lastCandle = recentCandles.lastOrNull()
        val wickVote = if (lastCandle == null) {
            0
        } else {
            val candleRange = lastCandle.high - lastCandle.low
            val upperWick = lastCandle.high - max(lastCandle.open, lastCandle.close)
            val lowerWick = minOf(lastCandle.open, lastCandle.close) - lastCandle.low
            when {
                nearSupport && candleRange > 0 && lowerWick / candleRange >= 0.6 -> 1
                nearResistance && candleRange > 0 && upperWick / candleRange >= 0.6 -> -1
                else -> 0
            }
        }

        if (abs(shortReturn) < tickVolatility && abs(mediumReturn) < tickVolatility * 2 &&
            momentum == 0 && breakout == 0
        ) {
            return TitanAnalysis.Rejected("Боковой рынок: направленного движения недостаточно")
        }

        val votes = listOf(
            trend,
            momentum,
            breakout,
            failedBreakout,
            supportResistanceVote,
            candleVote,
            wickVote
        ).filter { it != 0 }
        val positive = votes.count { it > 0 }
        val negative = votes.count { it < 0 }
        val agreeing = max(positive, negative)
        val direction = when {
            agreeing < MIN_AGREEING_MODELS -> return TitanAnalysis.Rejected(
                "Модели не подтвердили общее направление"
            )
            positive == negative -> return TitanAnalysis.Rejected("Сигналы моделей противоречат друг другу")
            positive > negative -> SignalDirection.BUY
            else -> SignalDirection.SELL
        }

        val volatilityPerMinute = tickVolatility * sqrt(60.0) * 100
        val signalTtlMs = (60_000.0 / (1.0 + volatilityPerMinute))
            .toLong()
            .coerceIn(MIN_SIGNAL_TTL_MS, MAX_SIGNAL_TTL_MS)
        val chosenExpiry = when (expiryMode) {
            ExpiryMode.MANUAL -> manualExpiry
                ?: return TitanAnalysis.Rejected("В ручном режиме выберите экспирацию")
            ExpiryMode.AUTOMATIC -> automaticExpiry(abs(shortReturn), tickVolatility)
        }
        val reason = buildList {
            if (trend != 0) add("краткосрочный и среднесрочный тренд согласованы")
            if (momentum != 0) add("импульс подтверждает направление")
            if (breakout != 0) add("обнаружен выход из локального диапазона")
            if (failedBreakout != 0) add("ложный пробой и возврат в диапазон")
            if (supportResistanceVote != 0) add("отскок от локального уровня")
            if (candleVote != 0) add("направление подтверждено OHLC-свечами")
            if (wickVote != 0) add("тень свечи подтверждает отказ цены от уровня")
            add("волатильность учтена при расчёте срока сигнала")
        }
        return TitanAnalysis.Ready(
            TitanSignal(
                pair = pair,
                direction = direction,
                entryPrice = last.price,
                modelAgreementPercent = (agreeing * 100 / MODEL_COUNT).coerceAtMost(100),
                formedAtMs = nowMs,
                validUntilMs = nowMs + signalTtlMs,
                tradeExpiry = chosenExpiry,
                invalidationDistance = max(last.price * tickVolatility * 3, priorRange * 0.15),
                rationale = reason
            )
        )
    }

    @Synchronized
    fun isValid(signal: TitanSignal, nowMs: Long): Boolean {
        val last = ticks.peekLast() ?: return false
        return activePair == signal.pair &&
            nowMs <= signal.validUntilMs &&
            nowMs >= last.timestampMs &&
            nowMs - last.timestampMs <= MAX_TICK_AGE_MS &&
            abs(last.price - signal.entryPrice) <= signal.invalidationDistance
    }

    private fun percentChange(data: List<MarketTick>, windowMs: Long): Double {
        val last = data.last()
        val first = data.lastOrNull { last.timestampMs - it.timestampMs >= windowMs } ?: data.first()
        return (last.price - first.price) / first.price
    }

    private fun automaticExpiry(momentum: Double, volatility: Double): TradeExpiry {
        val targetMs = when {
            momentum >= volatility * 8 -> 30_000L
            momentum >= volatility * 4 -> 60_000L
            momentum >= volatility * 2 -> 120_000L
            else -> 300_000L
        }
        return TradeExpiry.OPTIONS.minBy { abs(it.durationMs - targetMs) }
    }

    private fun standardDeviation(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        val mean = values.average()
        return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
    }

    private fun directionOf(value: Double, threshold: Double): Int = when {
        value > threshold -> 1
        value < -threshold -> -1
        else -> 0
    }

    companion object {
        private const val MIN_TICKS = 30
        private const val MIN_HISTORY_MS = 20_000L
        private const val MAX_TICK_AGE_MS = 3_000L
        private const val MIN_SIGNAL_TTL_MS = 5_000L
        private const val MAX_SIGNAL_TTL_MS = 60_000L
        private const val MODEL_COUNT = 7
        private const val MIN_AGREEING_MODELS = MODEL_COUNT / 2 + 1
    }
}
