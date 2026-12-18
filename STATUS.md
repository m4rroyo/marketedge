# Status

See [December 18 forecasting review](CLAUDE_REVIEW.md) for current results. The original MVP verification notes below are historical.

The MVP includes a responsive market explorer, browser-based scanner, contract details, depth-based paper calculator, watchlist, portfolio, and performance and settings screens. The backend scans a seven-day close-time cursor, queries individual events and market history, reconciles finalized contracts, and uses separate fixture and live SQLite ledgers by default.

## Official sources and access

Kalshi's [official starter client](https://github.com/Kalshi/kalshi-starter-code-python) and [official generated Python SDK](https://pypi.org/project/kalshi-python-sync/) were accessible during implementation. The [direct REST documentation](https://docs.kalshi.com/) and the production API were blocked by this cloud workspace's proxy. The scanner implements polling and recent candlesticks with historical fallback. Live responses, market link redirects, and series-level fee schedules remain unverified. Categories depend on upstream metadata.

| Source | Access method used or identified |
| --- | --- |
| [NWS](https://www.weather.gov/documentation/services-web-api) | Public JSON point forecast and station observations. The forecast model uses approved rule bindings. |
| [NOAA](https://www.ncei.noaa.gov/access/search/data-search/daily-summaries) | Public Daily Summaries service adapter. |
| [AAA](https://gasprices.aaa.com/) | Published gasoline and diesel prices. HTML table adapter and reviewed evidence import. |
| [TSA](https://www.tsa.gov/travel/passenger-volumes) | Published checkpoint table. HTML table adapter and reviewed evidence import. |
| [FRED](https://fred.stlouisfed.org/docs/api/fred/series_observations.html) | Series observations adapter. Optional FRED API key needed for requests. |
| [Cleveland Fed](https://www.clevelandfed.org/indicators-and-data/inflation-nowcasting) | Published inflation nowcast. HTML table adapter and reviewed evidence import. |
| [BLS](https://www.bls.gov/developers/api_signature_v2.htm) | Public timeseries adapter. |

Direct requests to these documentation and publication sites returned proxy denials. The independent HTTP adapters and access methods require live confirmation before production use. NOAA, FRED, and BLS adapters are available for separate evidence workflows. Automatic contract forecasts are implemented only for explicitly mapped NWS daily high contracts. Other categories remain browsable and can use reviewed evidence imports. In-app scanner notifications are available. The portfolio currently holds until settlement and performance starts with recorded paper entries.

In a restricted Codex environment, live market polling needs HTTPS access to `api.elections.kalshi.com` and automated NWS forecasts need `api.weather.gov`. Use access to the intended data sources when validating additional adapters.

## Verification

- Backend suite covers market and book normalization, cursor traversal, evidence expiry, weather residual inference, fee math, watchlists, settings, entry idempotency, and finalized settlement.
- TypeScript and Vite production build passed.
- A mobile-width Chromium smoke test searched fixtures, opened contract details, saved a watchlist entry, submitted a paper order, and verified the portfolio.
- Docker Compose built with the managed TLS CA provided as a BuildKit secret and served a healthy fixture catalog.
- Live mode surfaced the proxy failure with an empty catalog and fixture mode disabled.
