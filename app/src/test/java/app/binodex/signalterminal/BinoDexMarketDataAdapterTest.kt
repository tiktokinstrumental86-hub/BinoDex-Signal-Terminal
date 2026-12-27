package app.binodex.signalterminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BinoDexMarketDataAdapterTest {
    @Test
    fun acceptsOnlyFreshTicksForConnectedSelectedPair() {
        val adapter = connectedAdapter("EUR/USD")
        val now = 1_000_000L

        assertNull(adapter.acceptTick("GBP/USD", 1.2, now, now))
        assertNull(adapter.acceptTick("EUR/USD", 1.2, now - 3_001, now))
        assertNull(adapter.acceptTick("EUR/USD", 1.2, now + 1_001, now))

        val tick = adapter.acceptTick("EUR/USD", 1.1, now, now)
        assertEquals("EUR/USD", tick?.pair)
        assertEquals(TickProvenance.BINODEX_FIRST_PARTY_WORKER, tick?.provenance)
        assertEquals(1, adapter.snapshot().tickCount)
    }

    @Test
    fun productionEngineAcceptsAdapterTicksButNotWhileDisconnected() {
        val adapter = BinoDexMarketDataAdapter()
        adapter.selectPair("EUR/USD")
        val now = 1_000_000L

        assertNull(adapter.acceptTick("EUR/USD", 1.1, now, now))
        adapter.onWorkerReady()
        adapter.updateConnection(open = true, reconnecting = false)
        val tick = adapter.acceptTick("EUR/USD", 1.1, now, now)

        val engine = TitanEngine()
        engine.selectPair("EUR/USD")
        assertTrue(tick != null && engine.onTick(tick))
        assertEquals(1, engine.tickCount())
    }

    @Test
    fun rejectsOtcPairsBecauseTheFirstPartyWorkerSubscribesWithOtcDisabled() {
        val adapter = BinoDexMarketDataAdapter()

        assertNull(adapter.selectPair("EUR/USD OTC"))
        assertEquals(MarketFeedConnection.ERROR, adapter.snapshot().connection)
        assertFalse(adapter.snapshot().error.isNullOrBlank())
        adapter.updateConnection(open = true, reconnecting = false)
        assertEquals(MarketFeedConnection.ERROR, adapter.snapshot().connection)
    }

    @Test
    fun rejectsNonPositiveAndOutOfOrderPrices() {
        val adapter = connectedAdapter("EUR/USD")
        val now = 1_000_000L

        assertNull(adapter.acceptTick("EUR/USD", 0.0, now, now))
        assertTrue(adapter.acceptTick("EUR/USD", 1.1, now, now) != null)
        assertNull(adapter.acceptTick("EUR/USD", 1.2, now, now))
    }

    @Test
    fun reconnectClearsPriorHistoryUntilFreshConnectionAndTick() {
        val adapter = connectedAdapter("EUR/USD")
        val now = 1_000_000L
        assertTrue(adapter.acceptTick("EUR/USD", 1.1, now, now) != null)

        adapter.onReconnect()
        assertEquals(0, adapter.snapshot().tickCount)
        assertNull(adapter.acceptTick("EUR/USD", 1.2, now + 1_000, now + 1_000))

        adapter.updateConnection(open = true, reconnecting = false)
        assertTrue(adapter.acceptTick("EUR/USD", 1.2, now + 1_000, now + 1_000) != null)
    }

    private fun connectedAdapter(pair: String): BinoDexMarketDataAdapter =
        BinoDexMarketDataAdapter().apply {
            selectPair(pair)
            onWorkerReady()
            updateConnection(open = true, reconnecting = false)
        }
}
