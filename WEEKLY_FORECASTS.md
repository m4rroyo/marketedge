# Weekly forecasts

## Activation

Run the existing backend and web UI as described in README. The browser scanner starts with a $20 paper budget, 60% minimum side probability, 5 percentage points of net edge, a maximum 5¢ spread and a seven-day closing window. Existing settings survive upgrades. Old windows above seven days are clamped. Planning cash and the paper ledger are separate from the screening budget. Clearing a watchlist or paper journal does not erase forecast history.

On Android, native weather and gas models still work independently. To import additional model picks, use Settings → Weekly forecasts and save the base URL of a trusted private HTTPS reverse proxy serving only GET /api/weekly. Leave it blank for local-only use. The endpoint returns no credentials. The app does not host the backend. Keep the unauthenticated administration and ledger endpoints private. The feed does not need trading permissions. An imported pick must still pass the phone's own price, rule, freshness and budget checks.

## Automatic recognition

| Series | Target | Required observations | Fail-closed conditions |
|---|---|---|---|
| KXJOBLESSCLAIMS | Seasonally adjusted initial claims, inclusive lower threshold | FRED ICSA | Wrong prior Saturday, missing FRED key, different wording |
| KXAAAGASW | Monday U.S. regular AAA price, strict upper threshold | EIA U.S. weekly regular or FRED GASREGW | Wrong prior Monday, no key, unknown qualifiers |
| KXTSAD | First daily passenger count, inclusive lower threshold | TSA Passenger Volumes | Ambiguous publication terms, incomplete comparable history |
| KXTSAW | Weekly passenger average, strict upper threshold | Same TSA series, including known days | Missing period days, stale observations, unexpected expiry terms |

Configure FRED or EIA under Settings → API connections on the server. Android and server credentials are separate. The EIA series is a proxy for AAA. A ±$0.06 stress widens the bounds. No live AAA tracking is implied. FRED data may include revisions. Price estimates use a general fee assumption and require a two-sided book.

If TSA's website blocks retrieval, use an operator-maintained JSON snapshot via MARKETEDGE_TSA_FILE. The file contains an offset-aware observed_at timestamp and rows of two strings, a date formatted MM/DD/YYYY and the first reported nationwide count. Supply at least 30 matching weekdays plus 28 days of lookback. Include complete recent days. Use original publication values and do not redate old observations. A stale or insufficient file yields no pick. Data supplied in this way is trusted input.

## Additional models

Set MARKETEDGE_MODELS_FILE to an operator-reviewed JSON object keyed by ticker. A local model entry takes precedence over automatic templates and legacy evidence. In Compose, mount the file read-only and use its container path. Store all inputs outside version control. Changes are picked up on the next research cycle.

Illustrative structure only. Replace the identifier, hash, dates and series with reviewed values. The rules hash is available on GET /api/markets/{ticker}. Check both rules, period, publisher, release time, units, threshold and comparator. An exact hash prevents silent reuse when the wording changes. It cannot prove a human-entered interpretation.

```json
{
  "EXAMPLE": {
    "model": "cpi",
    "source": "fred",
    "series_id": "CPIAUCSL",
    "transform": "mom",
    "steps": 1,
    "latest_date": "2026-10-01",
    "target_date": "2026-11-01",
    "release_at": "2026-12-10T08:30:00-05:00",
    "expires_at": "2026-12-10T08:29:00-05:00",
    "ttl_hours": 6,
    "settlement_source": "BLS seasonally adjusted CPI-U",
    "units": "percent",
    "decimals": 1,
    "threshold": 0.3,
    "comparator": "gt",
    "rules_hash": "REPLACE_WITH_CURRENT_HASH"
  }
}
```

The dates above are illustrative and deliberately expired. Comparable contracts should share inputs, dates, model and precision. Raw scenarios are rounded half-up before applying gt, gte, lt, lte, eq or inclusive between with an additional upper value. Use the exact publication convention. The raw distribution precedes calibration. Never reuse a seasonally adjusted monthly series for a non-seasonally adjusted annual rule.

Available raw sources include fred, bls, eia and tsa. FRED and BLS need series_id. EIA uses fuel gasoline or diesel. Transforms are level, change, mom and yoy. Percentage transforms assume monthly inputs. Set steps to the exact count of future observations, including trading sessions for an index. TSA uses days from 1 through 7. For calendar-sensitive releases, check holidays and exact reference periods externally before binding.

## Point-in-time panels

For richer models use source panel with the same settlement, release, expiry and precision fields. Replace the series settings with an HTTPS provenance url, observed_at, current and history. Each history entry has as_of, released_at, actual and the same numeric feature names as current. Historical features must reflect information available at as_of. Use increasing forecast cutoffs, valid release timestamps, one target per comparable period, a consistent lead and stable units. A row is available to a training fold only after release. Keep the original files for reproducibility. Only a digest plus a feature summary is saved by the server.

| Model | Possible inputs | Target |
|---|---|---|
| tsa | weekday, holiday, school_break, cancellations, disruptions, year_growth | Passenger count or average |
| gas | aaa, wholesale, wti, brent, utilization, stocks, regional_change | USD per gallon |
| cpi | nowcast, energy, shelter, vehicles, food, core_goods, services, base | Published percentage |
| claims | seasonal, holiday, layoffs | Initial claims |
| inventories | production, imports, exports, refinery_runs | Inventory change in contract units |
| fed | inflation, employment, activity, communication | Target rate, with rate_choices array |
| payrolls | claims, openings, surveys, adp | Published payroll change |
| retail | cards, autos, fuel, sentiment | Retail sales change |
| sports | team_rating_gap, home, rest_gap, injuries, player_rating_gap | Signed scoring margin |
| box_office | presales, theaters, genre_average, daily_gross, release_day | Gross receipts |
| index | return_1d, return_5d, volatility, futures_return | Closing level |
| weather | gfs, ecmwf, hrrr, nws, cloud, wind, dewpoint | Station high or low |

Fed panels may include futures_yes in [0,1] as a separate comparison. Weather panels may include extreme set to high or low and observed_extreme in the same units. Use the settlement station and observation day. Panel inputs need an external data pipeline. These fields do not initiate downloads of sports, futures, ticket sales, private card or weather feeds.

At least 24 available training rows precede scoring. The system needs 100 out-of-sample residuals for most signals, or 30 for TSA and selected low-frequency models. For example a panel with no delayed labels needs 124 rows to meet the 100-error threshold. Unsupported cases stay unscored or PASS.

## Inspection

- GET /api/accuracy returns matched Brier scores, recent model-minus-market gaps, counts and input failures. Negative gaps favor the model.
- GET /api/weekly returns passing candidates for the optional phone feed.
- GET /api/markets?view=signals returns ranked results. Market detail includes probability bounds, underlying scenarios when available and position economics.
- forecast-history.db holds snapshot JSON and separate settlement facts. Back it up with SQLite's online backup facility. Size grows with scan cadence and order-book depth. No automatic deletion is enabled.
- Run python -m pytest -q and, in frontend, npm ci followed by npm run build. The Android workflow runs the JVM math checks and builds the APK.
