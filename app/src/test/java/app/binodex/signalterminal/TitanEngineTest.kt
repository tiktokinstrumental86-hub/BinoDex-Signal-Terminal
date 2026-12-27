package app.binodex.signalterminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TitanEngineTest {
    @Test
    fun parsesSupportedExpiryLabelsAndKeepsOtcIdentity() {
        assertEquals(30_000L, MarketValueParser.durationMs("30 seconds"))
        assertEquals(300_000L, MarketValueParser.durationMs("5 минут"))
        assertEquals(3_600_000L, MarketValueParser.durationMs("1 час"))
        assertEquals(null, MarketValueParser.durationMs("неизвестно"))
        assertEquals("EURUSDOTC", MarketValueParser.normalizePair("EUR/USD OTC"))
        assertTrue(
            MarketValueParser.normalizePair("EUR/USD OTC") !=
                MarketValueParser.normalizePair("EUR/USD")
        )
    }

    @Test
    fun aggregatorBuildsOhlcAndIgnoresOutOfOrderTicks() {
        val aggregator = OhlcAggregator(intervalMs = 1_000)
        assertEquals(null, aggregator.add(MarketTick("EUR/USD", 1.1, 1_000)))
        assertEquals(null, aggregator.add(MarketTick("EUR/USD", 1.3, 1_500)))
        assertEquals(null, aggregator.add(MarketTick("EUR/USD", 1.2, 1_200)))
        val closed = aggregator.add(MarketTick("EUR/USD", 1.25, 2_000))

        assertEquals(1.1, closed?.open ?: 0.0, 0.0)
        assertEquals(1.3, closed?.high ?: 0.0, 0.0)
        assertEquals(1.1, closed?.low ?: 0.0, 0.0)
        assertEquals(1.3, closed?.close ?: 0.0, 0.0)
        assertEquals(2, closed?.tickCount)
        assertEquals(2, aggregator.snapshot().size)
    }

    @Test
    fun rejectsInvalidPricesAndOutOfOrderTicks() {
        val engine = testEngine()
        engine.selectPair("EUR/USD")
        assertFalse(engine.onTick(testTick("EUR/USD", Double.NaN, 1_000)))
        assertTrue(engine.onTick(testTick("EUR/USD", 1.1, 1_000)))
        assertFalse(engine.onTick(testTick("EUR/USD", 1.2, 1_000)))
        assertFalse(engine.onTick(testTick("GBP/USD", 1.2, 2_000)))
        assertEquals(1, engine.tickCount())
    }

    @Test
    fun productionEngineRejectsUnverifiedAndTestFixtureTicks() {
        val engine = TitanEngine()
        engine.selectPair("EUR/USD")

        assertFalse(engine.onTick(MarketTick("EUR/USD", 1.1, 1_000)))
        assertFalse(engine.onTick(testTick("EUR/USD", 1.1, 2_000)))
        assertEquals(0, engine.tickCount())
    }

    @Test
    fun rejectsAnalysisWithoutFreshVerifiedHistory() {
        val engine = testEngine()
        engine.selectPair("EUR/USD")
        assertTrue(engine.analyze(10_000, ExpiryMode.AUTOMATIC) is TitanAnalysis.Rejected)
        addRisingTicks(engine, count = 60, startMs = 100_000)
        val stale = engine.analyze(200_000, ExpiryMode.AUTOMATIC)

        assertTrue(stale is TitanAnalysis.Rejected)
    }

    @Test
    fun risingMarketProducesSignalWithSeparateSignalAndTradeTimers() {
        val engine = testEngine()
        engine.selectPair("EUR/USD")
        val lastTimestamp = addRisingTicks(engine, count = 120, startMs = 100_000)

        val result = engine.analyze(
            nowMs = lastTimestamp,
            expiryMode = ExpiryMode.MANUAL,
            manualExpiry = TradeExpiry.OPTIONS.first { it.durationMs == 30_000L }
        )

        assertTrue("Expected a consensus signal, got $result", result is TitanAnalysis.Ready)
        val signal = (result as TitanAnalysis.Ready).signal
        assertEquals(SignalDirection.BUY, signal.direction)
        assertEquals(30_000L, signal.tradeExpiry.durationMs)
        assertTrue(signal.validUntilMs - signal.formedAtMs in 5_000L..60_000L)
        assertTrue(signal.modelAgreementPercent >= 50)
        assertTrue(engine.isValid(signal, lastTimestamp))
    }

    @Test
    fun invalidatesSignalWhenPriceMovesPastEntryTolerance() {
        val engine = testEngine()
        engine.selectPair("EUR/USD")
        val lastTimestamp = addRisingTicks(engine, count = 120, startMs = 100_000)
        val result = engine.analyze(
            lastTimestamp,
            ExpiryMode.MANUAL,
            TradeExpiry.OPTIONS.first { it.durationMs == 30_000L }
        ) as TitanAnalysis.Ready
        val signal = result.signal

        assertTrue(
            engine.onTick(
                testTick(
                    pair = "EUR/USD",
                    price = signal.entryPrice + signal.invalidationDistance * 2,
                    timestampMs = lastTimestamp + 1_000
                )
            )
        )
        assertFalse(engine.isValid(signal, lastTimestamp + 1_000))
        assertFalse(engine.isValid(signal, signal.validUntilMs + 1))
    }

    @Test
    fun automaticExpiryIsIndependentFromSignalLifetime() {
        val engine = testEngine()
        engine.selectPair("EUR/USD")
        val lastTimestamp = addRisingTicks(engine, count = 120, startMs = 100_000)

        val result = engine.analyze(lastTimestamp, ExpiryMode.AUTOMATIC)

        assertTrue(result is TitanAnalysis.Ready)
        val signal = (result as TitanAnalysis.Ready).signal
        assertTrue(TradeExpiry.OPTIONS.any { it == signal.tradeExpiry })
        assertTrue(signal.validUntilMs - signal.formedAtMs in 5_000L..60_000L)
        assertTrue(signal.validUntilMs - signal.formedAtMs != signal.tradeExpiry.durationMs)
    }

    @Test
    fun changingPairClearsPriorTicksAndCandles() {
        val engine = testEngine()
        engine.selectPair("EUR/USD")
        addRisingTicks(engine, count = 3, startMs = 100_000)

        engine.selectPair("GBP/USD")

        assertEquals(0, engine.tickCount())
        assertTrue(engine.candleSnapshot().isEmpty())
        assertFalse(engine.onTick(testTick("EUR/USD", 1.1, 200_000)))
    }

    private fun addRisingTicks(
        engine: TitanEngine,
        count: Int,
        startMs: Long
    ): Long {
        var timestamp = startMs
        repeat(count) { index ->
            timestamp = startMs + index * 500L
            check(engine.onTick(testTick("EUR/USD", 1.1 + index * 0.0001, timestamp)))
        }
        return timestamp
    }

    private fun testEngine() = TitanEngine(acceptTestFixturesForUnitTests = true)

    private fun testTick(pair: String, price: Double, timestampMs: Long) =
        MarketTick(pair, price, timestampMs, TickProvenance.TEST_FIXTURE)
}
