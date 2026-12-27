# BinoDex Signal Terminal

Android Kotlin terminal prototype. The native terminal is the launch screen; the
official BinoDex site and diagnostics are secondary screens.

Current workspace build: `0.2.0-alpha.3` (versionCode 4, debug-signed; not
published). The latest GitHub Release remains `0.2.0-alpha.2`.

## Build and test

```sh
./gradlew clean testDebugUnitTest assembleDebug lintDebug
```

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`.

## Implemented

- Native compact terminal with a header button that sends the app to the
  background without closing its activity; it shows platform status, active
  pair/expiry/visible price,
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
- An origin-restricted, device-local bridge that locates the BinoDex page's
  first-party chart-worker asset, starts that worker inside the official WebView,
  subscribes only to the DOM-confirmed non-OTC pair, and forwards parsed worker
  `DATA` events to Titan Engine. It does not expose a JavaScript interface to
  page scripts or export the browser session to Codespaces.
- Tick acceptance checks the selected symbol, positive finite price, strictly
  increasing server timestamp, a 3-second maximum age, and a 1-second future
  clock-skew bound. Queue overflow and longer worker reconnects clear the
  analytical history. OTC pairs are rejected because the discovered worker
  hard-codes `otc: false`.
- Unit tests for OHLC ordering, invalid/stale data rejection, pair resets,
  directional consensus, separate signal/trade timers, and invalidation.

Model consensus is not a calibrated probability or a promise of trading
performance. Unit-test fixtures are synthetic and are never used as app market
data. Production `TitanEngine` instances reject unverified and test-fixture
ticks; only the authenticated-feed or first-party-worker adapter marker is
accepted. The adapter is wired to the worker, but this environment has not
observed a live authorized-page tick, so the feed must still be treated as
unverified until tested on a device.

## Not confirmed / unavailable in this build

- **A real WebSocket tick feed has not yet been verified end to end.** The
  local bridge starts a second instance of the current page's public chart
  worker; it does not inspect or modify the page's existing socket. The current
  public frontend's [chart worker](https://binodex.app/assets/marketStream.worker-BTn0IPTK.js)
  exposes this contract: Socket.IO connects to `api-coins.binodex.app`, using
  Engine.IO path `/market` and namespace
  `/graphic`; it emits the `graphic` event with
  `{method: "SUBSCRIBE", symbol, interval: "1m", otc: false}` and handles
  `READY`, `STATUS`, `RECONNECT`, and `DATA` messages; the `DATA` payload is
  consumed as `{symbol, price, timestamp}`. This is an implementation detail
  in the public frontend, not a documented external integration. The bridge
  uses the worker only from `https://binodex.app` and relies on the browser's
  own session context; it never reads or logs credentials, cookies, or tokens.
  No live tick from this bridge has yet been observed in the Android app.
- The public frontend's [forex API module](https://binodex.app/assets/forexApi-x7LpRhw8.js)
  also calls `api.binodex.app/v1/forex/instruments` and `/v1/forex/quotes`.
  An unauthenticated read returned quote rows shaped as
  `{s, b, a, t, c, l}`, but all 38 instruments had `l: false` and server
  timestamps roughly 68–86 hours old during the probe. These stale values are
  not ticks and are not fed to Titan Engine.
- The discovered chart worker fixes `otc: false` and a `1m` interval; it does
  not expose an expiry subscription. This does not establish a feed for BinoDex
  OTC instruments or digital-option expirations.
- The current visible DOM price, when present, is only a sampled page value and
  has no server tick timestamp. It is explicitly not counted as a tick. The
  terminal reports zero ticks and blocks signals until a fresh event from the
  first-party worker is accepted.
- The public page does not document a native bridge or an approved quote API.
  WebView's standard Android API does not expose the existing page's raw
  WebSocket frames. The local bridge starts the public chart worker separately
  and receives its decoded market events; it does not tunnel frames to
  Codespaces, patch/intercept the existing socket, or call trading endpoints.
- Pair/expiry choices are available only when corresponding visible options
  exist in the page DOM. Selection is best-effort UI interaction, not a
  BinoDex-supported integration; without a subsequent selected-state
  confirmation the app reports failure. This has not been tested against an
  authenticated live trading page.
- Reconnection and pair resubscription use the first-party worker's bundled
  Socket.IO behavior but have not been exercised against a live authorized
  session. Platform clock synchronization, expiry control through a supported
  API, and server-confirmed trade-open events are not implemented. “Я вошёл в
  сделку” is only a local user acknowledgement.
- Tests are local unit tests; there are no live WebSocket, authenticated-page,
  selector, device-install, or market-performance tests. An Android device and
  Devel Browser Inspector are not connected to this Codespaces session, so no
  APK release is published for this unverified bridge build. Do not treat the
  workspace APK as a confirmed market-data release.

The app intentionally fails closed when pair, expiry, or quote data cannot be
confirmed. It does not open trades.
