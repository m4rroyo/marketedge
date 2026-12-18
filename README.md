# MarketEdge

MarketEdge is a single-user Kalshi intelligence and paper-trading workspace. It screens active non-crypto binary contracts closing within 168 hours. Market prices, independent probabilities, and simulated fills are displayed separately.

## Run

```sh
docker compose up --build
```

Open http://127.0.0.1:8000. The default polls the public Kalshi API. For an isolated fixture portfolio with eight synthetic contracts:

```sh
MARKETEDGE_DEMO=1 docker compose up --build
```

Both modes use a persistent named volume with separate SQLite files. The paper bankroll defaults to **$1,000**. Set `PAPER_BANKROLL` before first startup for each ledger. See [.env.example](.env.example) for optional variables. Keep the app on a trusted machine. It has a shared, unauthenticated single-user ledger.

## Local development

```sh
python -m venv .venv
.venv/bin/python -m pip install -r requirements-dev.txt
(cd frontend && npm ci && npm run build)
MARKETEDGE_DEMO=1 .venv/bin/uvicorn backend.main:app --port 8000
.venv/bin/python -m pytest -q
```

For hot reload, run `npm run dev` in `frontend`. Vite proxies API calls to port 8000. FastAPI serves the compiled UI when `frontend/dist` exists.

For a Docker build behind a managed TLS proxy, supply its trusted combined CA bundle as a BuildKit secret named `build_ca`. For example, run `docker build --secret id=build_ca,src=/etc/ssl/certs/ca-certificates.crt .`. If the runtime also uses the proxy, mount its CA bundle read-only, set `SSL_CERT_FILE`, and use the organization's configured proxy environment.

## Independent forecasts

See [weekly forecasting](WEEKLY_FORECASTS.md) and the [review and change log](CLAUDE_REVIEW.md) for scope, activation, model limitations and tests. BUY means purchasing YES. SHORT means purchasing NO. PASS covers missing evidence, stale quotes, closed markets, and thresholds that fail. Supported weekly gas, jobless claims and TSA rule templates activate when matching contracts and current data are available. Other forecasts need reviewed bindings.

Market details show the settlement rules hash via the API. The hash binds a local evidence record to both rule fields. Edit bindings only after validating exact dates, station or release, units, comparator, forecast horizon, and settlement source.

- `MARKETEDGE_WEATHER_FILE` points to an operator-reviewed JSON object keyed by ticker. Each entry contains `rules_hash`, `lat`, `lon`, `day` in local ISO date format, `threshold_f`, `comparator` (gte, gt, lte or lt), `calibration_errors_f` (at least 30 comparable historical observed-minus-forecast high errors), and `calibration_notes`. The scanner retrieves the matching recent NWS daytime forecast and evaluates the settlement comparator against each residual-adjusted high. Source data is never substituted with fixtures in live mode.
- `MARKETEDGE_EVIDENCE_FILE` points to a separate JSON object keyed by ticker. Each entry contains `source` (nws, noaa, aaa, tsa, fred, cleveland, bls), an official HTTPS `url` on that source's host, `observed_at` and `expires_at` with offsets, `rules_hash`, `methodology`, lists of `supporting` and `opposing` observations, and at least 30 boolean `outcomes` from comparable historical cases. Those outcomes must represent the YES rule. The file is a trust boundary and must remain operator-controlled. With Compose, bind-mount reviewed files read-only and set the container paths in the environment.

The method uses the empirical success proportion and a 95% Wilson interval. The interval describes sampling uncertainty under comparable, independent cases. Selection bias, model drift, correlated cases, and source revisions can invalidate it. This release includes no validated calibration dataset.

The YES quote midpoint estimates the displayed market probability. Net edge is independent side probability minus estimated position break-even. Break-even is premium plus estimated fees divided by quantity. Net EV is expected payout minus entry cost. A positive EV is required. The closing window is a hard cap. The scanner ranks positive stressed edges first and uses total position EV as a tiebreaker. Fees use the general estimated taker formula of 7% × quantity × price × (1 − price), rounded up to a cent per simulated fill level. Product-specific schedules and waivers can differ.

Paper fills re-fetch the book, consume the opposite-side bid ladder, enforce the confirmed cost ceiling, and debit the ledger once per request ID. The app marks open positions at available best bid before exit fees and records finalized payouts independently of marked P/L. See [STATUS.md](STATUS.md) for validation and limitations.

### FRED, BLS, and EIA API keys

For Docker Compose, copy `.env.example` to the Git-ignored `.env` beside `docker-compose.yml` and set `FRED_API_KEY`, `BLS_API_KEY`, and `EIA_API_KEY`. Compose passes them to the backend. For a directly launched backend, supply the same variable names through its process environment. BLS also works without a key using public access.

The read-only sample endpoints are `/api/sources/fred/sample` (seasonally adjusted CPI), `/api/sources/bls/sample` (unadjusted CPI-U), and `/api/sources/eia/sample` (weekly U.S. regular gasoline, or diesel with `?fuel=diesel`). These observations do not generate automatic trading signals. In a restricted environment allow HTTPS to `api.stlouisfed.org`, `api.bls.gov`, and `api.eia.gov`.

## Android

The main app is now the native Android app. It runs on its own (no server needed), and GitHub builds a fresh APK on every push. See [android/README.md](android/README.md) for downloads, features and API keys.

## Preferences and trade planning

Choose Graphite, Midnight blue, or Deep forest in **Settings → Appearance**. Set **Planning cash** there to see cost, maximum loss and gain, cash kept aside, and the projected balance for a single hypothetical trade. The calculator uses visible order-book depth and estimated fees. The theme and planning cash are stored in the current browser or Android installation.

**Settings → API connections** supports saving, removing, and testing FRED, BLS, and EIA credentials on the live server. Use the private authenticated HTTPS preview or your own authenticated HTTPS deployment. Saved keys are encrypted in the server data directory with a separate permission-restricted local encryption key. Keep that directory private. Removing a saved key falls back to any configured environment key. A successful sample request verifies access to observations. It does not configure a forecasting model for a specific contract.

The live catalog upserts one upstream cursor page at a time into SQLite. A scan can take several minutes. Completed pages are immediately searchable. Rows from the prior scan are pruned only after the final page succeeds. The SQLite file grows with the catalog and uses the same writable data directory as local API settings.

## Android design review

The [three interactive design studies](design/index.html) and [review notes](design/README.md) compare a verdict-first scanner, event-first browsing, and a cash-first calculator using the same illustrative scenario.
