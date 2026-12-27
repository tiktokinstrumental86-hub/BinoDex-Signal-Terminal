# BinoDex Signal Terminal

Android Kotlin terminal prototype. The native terminal is the launch screen; the
official BinoDex site and diagnostics are secondary screens.

Current artifact: `0.2.0-alpha.2` (debug build; not a production-signed APK).

## Build and test

```sh
./gradlew clean testDebugUnitTest assembleDebug
```

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`.

## Implemented

- Native compact terminal with platform status, active pair/expiry/visible price,
  manual/automatic expiry mode, signal area, separate signal/trade timers,
  manual-entry acknowledgement, and locally saved outcome counters.
- Embedded official BinoDex site for ordinary user sign-in.
- Read-only DOM observation of unambiguous selected pair, expiry, and visible
  `data-price` values. Visible platform options can be requested from the
  terminal; selection clicks only one exact, visible option after an explicit
  user action. The new selection is shown as confirmed only if a subsequent DOM
  observation reports the matching selected state.
- Local Titan Engine core: ordered tick validation, OHLC aggregation, trend and
  momentum votes, volatility-aware signal lifetime, range breakout/failed
  breakout, support/resistance, candle body/wick analysis, automatic/manual
  expiry selection, and signal invalidation.
- Unit tests for OHLC ordering, invalid/stale data rejection, pair resets,
  directional consensus, separate signal/trade timers, and invalidation.

Model consensus is not a calibrated probability or a promise of trading
performance. Unit-test fixtures are synthetic and are never used as app market
data. Production `TitanEngine` instances reject unverified and test-fixture
ticks; only an authenticated BinoDex provenance marker is accepted. No live
adapter currently produces that marker, so the application receives no ticks.

## Not confirmed / unavailable in this build

- **No real WebSocket tick feed is connected.** The known `/market/` endpoint
  has not yielded market events without an authenticated supported subscription.
  The separate Broker Socket contract rejected an unauthenticated request with
  `Invalid token`; that contract has not been shown to apply to `/market/`.
- The current visible DOM price, when present, is only a sampled page value and
  has no server tick timestamp. It is explicitly not counted as a tick. The
  terminal therefore reports zero ticks and blocks signals.
- The public page does not document a native bridge or an approved quote API.
  WebView's standard Android API does not expose page WebSocket frames. The app
  does not read credentials, cookies, or tokens, patch/intercept the socket, or
  call hidden trading endpoints.
- Pair/expiry choices are available only when corresponding visible options
  exist in the page DOM. Selection is best-effort UI interaction, not a
  BinoDex-supported integration; without a subsequent selected-state
  confirmation the app reports failure. This has not been tested against an
  authenticated live trading page.
- No automatic reconnect, live signal generation, platform clock sync, or
  server-confirmed trade-open event is implemented. “Я вошёл в сделку” is only a
  local user acknowledgement.
- Tests cover the local analytics core only; there are no live WebSocket,
  authenticated-page, selector, device-install, or market-performance tests.

The app intentionally fails closed when pair, expiry, or quote data cannot be
confirmed. It does not open trades.
