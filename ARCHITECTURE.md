# Architecture

React serves a single-user workspace backed by FastAPI. The market provider uses read-only HTTP calls. The scanner traverses the open-market cursor without a category filter, and the detail view fetches event metadata, depth, and candlesticks on demand. A bounded cache and serialized upstream request pacing limit traffic.

Independent observations and forecasts use separate adapters. A forecast enters the signal engine only through an explicit ticker-and-rules binding with comparable historical cases. The engine reports the observed success rate and a Wilson interval. Unsupported contracts remain visible as PASS. This MVP does not automatically infer settlement mappings from contract titles.

Paper entries consume visible opposite-side bids as offers, reserve cash atomically, and reconcile against finalized market outcomes. The SQLAlchemy ledger uses a portable schema. SQLite is the initial runtime. PostgreSQL needs a driver, migration tooling, and integration validation.
