# Roadmap

1. Verify production market access, category metadata, direct market URLs, archived history, and series-specific fee schedules with live exchanges.
2. Validate NWS settlement mappings against archived forecasts and station reports. Backtest out of sample by station, season, lead time, and threshold. Publish forecast coverage and calibration.
3. Automate collection for approved AAA, TSA, and Cleveland Fed publications. Add independent release-specific forecasting for BLS, FRED, and NOAA on exact settlement definitions.
4. Add historical snapshot storage, walk-forward backtesting, and depth-aware marks. Add PostgreSQL migrations and test transaction semantics against both databases.
5. Add authenticated workspaces and durable notification delivery before broader deployment.
