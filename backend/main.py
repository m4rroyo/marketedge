import asyncio
from collections import OrderedDict
from contextlib import asynccontextmanager
from decimal import Decimal
import json
import logging
import os
from pathlib import Path
import re
import sqlite3
import time
from uuid import UUID

import httpx
from fastapi import FastAPI, HTTPException, Query, Request
from fastapi.responses import FileResponse, JSONResponse
from fastapi.exceptions import RequestValidationError
from fastapi.exception_handlers import request_validation_exception_handler
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field
from typing import Literal
from urllib.parse import urlsplit

from cryptography.fernet import InvalidToken

from . import forecasting, audit
from .scope import allowed, crypto
from .intelligence import fill, API_KEYS, ECONOMIC_SOURCES, DEFAULTS, SOURCES, MissingSourceKey, economics, forecast, rules_hash, signal, update_weather
from .catalog import Catalog
from .credentials import key_status, save_source_key
from .ledger import Ledger
from .markets import DEMO, Demo, Kalshi, now, parse_time

logger = logging.getLogger("marketedge")


class JsonLog(logging.Formatter):
    def format(self, record):
        return json.dumps({"timestamp": now().isoformat(), "level": record.levelname,
                           "event": record.getMessage()})


if not logger.handlers:
    handler = logging.StreamHandler()
    handler.setFormatter(JsonLog())
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    logger.propagate = False

provider = Demo() if DEMO else Kalshi()
ledger = Ledger()
catalog = Catalog()
catalog_summary = (0, [])
scan = {"markets": {}, "complete": False, "updated_at": None, "error": None}
refresh_lock = asyncio.Lock()
weather_signals = {}
auto_rows = {}
research = {}
issues = {}
event_metadata = {}
events_updated = 0.0
failures = (httpx.HTTPError, ValueError, KeyError, TypeError, AttributeError)
upstream_error = "Market data is unavailable from the configured provider."


async def refresh_events():
    global event_metadata, events_updated
    if events_updated and time.monotonic() - events_updated < 300:
        return
    events = {}
    cursor = ""
    seen = set()
    try:
        while True:
            page, cursor = await provider.events(cursor)
            for event in page:
                if isinstance(event, dict) and isinstance(event.get("event_ticker"), str):
                    events[event["event_ticker"]] = event
            if not cursor:
                break
            if cursor in seen:
                raise ValueError("Repeated event cursor")
            seen.add(cursor)
    except failures as error:
        logger.warning("events_unavailable error_type=%s", type(error).__name__)
        return
    event_metadata = events
    events_updated = time.monotonic()


async def refresh_catalog():
    global catalog_summary
    generation = str(time.time_ns())
    cursor = ""
    cursors = set()
    count = 0
    scan.update(complete=False, error=None)
    try:
        while True:
            page, cursor = await provider.page(cursor)
            page = [row for row in page if allowed(row)]
            auto_rows.update((r["ticker"], r) for r in page if r["ticker"].startswith(forecasting.AUTO))
            await asyncio.to_thread(catalog.store, page, generation)
            count += len(page)
            if not cursor:
                break
            if cursor in cursors:
                raise ValueError("Repeated pagination cursor")
            cursors.add(cursor)
            if count % 10000 < len(page):
                catalog_summary = await asyncio.to_thread(catalog.summary)
        await asyncio.to_thread(catalog.finish, generation)
        scan.update(complete=True, updated_at=now().isoformat())
        logger.info("catalog_scan_complete observations=%d", count)
    except (*failures, OSError, sqlite3.Error) as error:
        scan["error"] = upstream_error
        logger.warning("catalog_scan_failed error_type=%s", type(error).__name__)
    catalog_summary = await asyncio.to_thread(catalog.summary)


def bound_tickers(variable):
    path = os.getenv(variable)
    if not path:
        return []
    try:
        data = json.loads(Path(path).read_text())
        return list(data) if isinstance(data, dict) else []
    except (OSError, ValueError):
        return []


async def refresh():
    if refresh_lock.locked():
        return
    async with refresh_lock:
        rows = {}
        cursors = set()
        cursor = ""
        scan.update(complete=False, error=None, limited=False)
        try:
            while True:
                page, cursor = await provider.page(cursor)
                rows.update((row["ticker"], row) for row in page)
                if cursor and not DEMO and len(rows) >= 20000:
                    scan.update(markets=rows, limited=True, updated_at=now().isoformat())
                    logger.info("scan_limited markets=%d", len(rows))
                    return
                if cursor:
                    scan["markets"].update((row["ticker"], row) for row in page)
                else:
                    scan["markets"] = rows
                if not cursor:
                    break
                if cursor in cursors:
                    raise ValueError("Repeated pagination cursor")
                cursors.add(cursor)
            scan.update(complete=True, updated_at=now().isoformat())
            logger.info("scan_complete markets=%d demo=%s", len(rows), DEMO)
        except failures as error:
            scan["error"] = upstream_error
            logger.warning("scan_failed error_type=%s", type(error).__name__)


async def reconcile():
    portfolio = ledger.portfolio()
    pending = set() if DEMO else set(audit.pending())
    for ticker in pending | {e["ticker"] for e in portfolio["entries"] if e["outcome"] is None}:
        try:
            row = await provider.detail(ticker)
            ledger.settle(row)
            if ticker in pending:
                audit.settle(row)
        except failures as error:
            logger.warning("reconcile_failed ticker=%s error_type=%s", ticker, type(error).__name__)


async def research_cycle():
    global research, issues
    configs = forecasting.config()
    manual = set(bound_tickers("MARKETEDGE_EVIDENCE_FILE"))
    for key, value in list(auto_rows.items()):
        if not allowed(value):
            del auto_rows[key]
    automatic = set(auto_rows) - manual - set(configs)
    tickers = set(configs) | set(weather_signals) | manual | automatic
    failed_sources = set()
    stats = {(r["model"], r["category"]): r for r in await asyncio.to_thread(audit.report)}
    settings = ledger.settings()
    issues = {}
    research = {k:v for k,v in research.items() if k in tickers and allowed(v[0], settings["preferred_days"])
                and parse_time(v[1]["expires_at"]) > now()}
    for ticker in sorted(tickers):
        try:
            if not re.fullmatch(r"[A-Za-z0-9_.-]{1,150}", ticker):
                continue
            research.pop(ticker, None)
            if ticker in automatic:
                spec = forecasting.automatic(auto_rows[ticker])
                if spec["source"] in failed_sources:
                    issues[ticker] = "Source unavailable this cycle"
                    continue
                configs[ticker] = spec
            row = await provider.detail(ticker, fresh=True)
            if not allowed(row, settings["preferred_days"]):
                continue
            event = await provider.event(row["event_ticker"])
            row = row | {"category": event.get("category") or row["category"], "event_title": event.get("title")}
            if not row["category"] or crypto(row):
                continue
            evidence = (await forecasting.predict(row, configs[ticker]) if ticker in configs
                        else configured_evidence(row))
            if not evidence:
                issues[ticker] = "No current rule-matched evidence"
                continue
            evidence.setdefault("model", "weather-nws-v1" if ticker in weather_signals else "empirical-v1")
            evidence = audit.calibrate(evidence, stats.get((evidence["model"], row["category"]), {}))
            try:
                book = await provider.book(ticker, fresh=True)
            except failures:
                book = None
            if parse_time(evidence["expires_at"]) <= now() or not allowed(row, settings["preferred_days"]):
                continue
            decision = signal(row, settings, evidence, book)
            audit.record(row, decision, book, settings)
            research[ticker] = (row, evidence, book)
        except failures + (IndexError, ArithmeticError, OSError, sqlite3.Error, InvalidToken) as exc:
            if ticker in automatic and isinstance(exc, MissingSourceKey):
                failed_sources.add(configs[ticker]["source"])
            if ticker in automatic and isinstance(exc, httpx.HTTPStatusError) and exc.request.url.host == "www.tsa.gov":
                failed_sources.add("tsa")
            issues[ticker] = type(exc).__name__
            logger.warning("forecast_failed ticker=%s type=%s", ticker, type(exc).__name__)


async def research_worker():
    global weather_signals
    while True:
        try:
            bound = bound_tickers("MARKETEDGE_WEATHER_FILE")
            rows = {ticker: row for ticker in bound if (row := catalog.get(ticker))}
            weather_signals = await update_weather({k:v for k,v in rows.items() if allowed(v)})
            await research_cycle()
        except Exception:
            logger.exception("research_cycle_failed")
        await asyncio.sleep(ledger.settings()["scan_seconds"])


async def worker():
    while True:
        if DEMO:
            await refresh()
            await refresh_events()
        else:
            await refresh_catalog()
        await reconcile()
        await asyncio.sleep(ledger.settings()["scan_seconds"])


@asynccontextmanager
async def lifespan(app):
    global catalog_summary
    ledger.init(DEFAULTS)
    if not DEMO:
        catalog.init()
        audit.init()
        catalog_summary = catalog.summary()
    tasks = [asyncio.create_task(worker())]
    if not DEMO:
        tasks.append(asyncio.create_task(research_worker()))
    try:
        yield
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


app = FastAPI(title="MarketEdge", lifespan=lifespan)
clients = OrderedDict()


@app.exception_handler(RequestValidationError)
async def validation_error(request, error):
    if request.url.path.startswith("/api/source-credentials/"):
        return JSONResponse({"detail": "Invalid API key settings."}, status_code=422)
    return await request_validation_exception_handler(request, error)


@app.middleware("http")
async def throttle(request: Request, call_next):
    if request.url.path.startswith("/api/"):
        key = request.client.host if request.client else "unknown"
        current = time.monotonic()
        tokens, stamp = clients.get(key, (120., current))
        tokens = min(120., tokens + (current - stamp) * 2)
        if tokens < 1:
            return JSONResponse({"detail": "Rate limit exceeded"}, 429, headers={"Retry-After": "1"})
        clients[key] = (tokens - 1, current)
        clients.move_to_end(key)
        if len(clients) > 4096:
            clients.popitem(last=False)
    return await call_next(request)


def ticker_check(ticker):
    if not re.fullmatch(r"[A-Za-z0-9_.-]{1,150}", ticker):
        raise HTTPException(422, "Invalid ticker")
    return ticker


def configured_evidence(row):
    if DEMO:
        return None
    cached = weather_signals.get(row["ticker"])
    if cached and cached[0] == rules_hash(row):
        expires = parse_time(cached[1]["expires_at"])
        if expires and expires > now():
            return cached[1]
    return forecast(row)


def independent_forecast(row):
    saved = research.get(row["ticker"])
    if saved and not DEMO and allowed(row) and rules_hash(saved[0]) == rules_hash(row):
        if parse_time(saved[1]["expires_at"]) > now():
            return saved[1]
    return None


def with_signal(row, settings, book=None):
    evidence = independent_forecast(row)
    if evidence and book is None:
        row, evidence, book = research[row["ticker"]]
    return row | {"signal": signal(row, settings, evidence, book)}


@app.get("/api/weekly")
def weekly():
    rows = []
    settings = ledger.settings()
    for row, evidence, book in list(research.values()):
        if DEMO or parse_time(evidence["expires_at"]) <= now():
            continue
        recommendation = signal(row, settings, evidence, book)
        selected = recommendation.get("selected")
        if selected:
            rows.append({"ticker": row["ticker"], "rules_primary": row["rules_primary"],
                         "rules_secondary": row["rules_secondary"], "model": evidence["model"],
                         "method": evidence["methodology"], "expires": evidence["expires_at"],
                         "yes": selected["side"] == "yes", "p": selected["probability"],
                         "lower": selected["conservative_edge"] + selected["break_even"],
                         "edge": selected["conservative_edge"]})
    return {"rows": sorted(rows, key=lambda r: -r["edge"])}


@app.get("/api/accuracy")
def accuracy():
    return {"scores": [] if DEMO else audit.report(), "issues": issues, "forecasts": len(research)}


@app.get("/api/health")
def health():
    return {"status": "ok", "demo": DEMO}


@app.get("/api/markets")
def markets(q: str = Query("", max_length=200), category: str = "", view: Literal["all", "signals", "watch"] = "all",
            page: int = Query(1, ge=1), limit: int = Query(15, ge=1, le=100)):
    if not DEMO:
        settings = ledger.settings()
        offset = (page - 1) * limit
        if view == "all":
            rows, total = catalog.page(q, category, limit, offset, settings["preferred_days"])
            rows = [with_signal(row, settings) for row in rows]
        else:
            tickers = ledger.watch() if view == "watch" else set(research)
            rows = [with_signal(row, settings) for ticker in tickers if (row := research[ticker][0] if ticker in research else catalog.get(ticker))
                    and allowed(row, settings["preferred_days"])
                    and (not category or row["category"] == category)
                    and q.casefold() in (row["title"] + " " + row["ticker"]).casefold()]
            if view == "signals":
                rows = [row for row in rows if row["signal"]["action"] != "PASS"]
                rows.sort(key=lambda row: (row["signal"]["selected"]["conservative_edge"], row["signal"]["selected"]["expected_value"]), reverse=True)
            else:
                rows.sort(key=lambda row: (-row["volume"], row["ticker"]))
            total, rows = len(rows), rows[offset:offset + limit]
        count, categories = catalog.summary(settings["preferred_days"])
        return {"rows": rows, "total": total, "market_count": count, "categories": categories, "demo": False,
                **{key: scan[key] for key in ("complete", "updated_at", "error")}}
    source = scan["markets"]
    current = now()
    available = []
    for row in source.values():
        close = parse_time(row["close_time"])
        if not allowed(row, ledger.settings()["preferred_days"], current):
            continue
        event_category = event_metadata.get(row["event_ticker"], {}).get("category")
        available.append(row | {"category": event_category} if not row["category"] and isinstance(event_category, str) else row)
    watch = set(ledger.watch()) if view == "watch" else set()
    rows = [row for row in available if (not category or row["category"] == category)
            and q.casefold() in (row["title"] + " " + row["ticker"]).casefold()
            and (view != "watch" or row["ticker"] in watch)]
    settings = ledger.settings()
    if view == "signals":
        rows = [with_signal(row, settings) for row in rows]
        rows = [row for row in rows if row["signal"]["action"] != "PASS"]
        rows.sort(key=lambda row: (row["signal"]["selected"]["conservative_edge"], row["signal"]["selected"]["expected_value"]), reverse=True)
    else:
        rows.sort(key=lambda row: (-row["volume"], row["ticker"]))
    offset = (page - 1) * limit
    shown = rows[offset:offset + limit]
    if view != "signals":
        shown = [with_signal(row, settings) for row in shown]
    return {"rows": shown, "total": len(rows), "market_count": len(available),
            "categories": sorted({row["category"] for row in available if row["category"]}),
            "demo": DEMO, "limited": scan.get("limited", False), **{k: scan[k] for k in ("complete", "updated_at", "error")}}


@app.get("/api/markets/{ticker}")
async def detail(ticker: str):
    ticker_check(ticker)
    try:
        row = await provider.detail(ticker)
    except KeyError:
        raise HTTPException(404 if DEMO else 502, "Market unavailable")
    except failures:
        raise HTTPException(502, upstream_error)
    names = ("book", "event", "history")
    results = await asyncio.gather(provider.book(ticker), provider.event(row["event_ticker"]), provider.history(row),
                                   return_exceptions=True)
    extras = {name: None if isinstance(result, Exception) else result for name, result in zip(names, results)}
    if extras["event"] and extras["event"].get("category"):
        row["category"] = extras["event"]["category"]
    if extras["event"]:
        row["event_title"] = extras["event"].get("title")
    if crypto(row) or (not row["result"] and not allowed(row, ledger.settings()["preferred_days"])):
        raise HTTPException(404, "Market outside weekly scope")
    return with_signal(row, ledger.settings(), extras["book"]) | extras | {"rules_hash": rules_hash(row), "demo": DEMO}


class Settings(BaseModel):
    min_probability: float = Field(.60, ge=.5, le=1)
    budget: float = Field(20, ge=1, le=10000)
    min_edge: float = Field(.05, ge=0, le=1)
    preferred_days: int = Field(7, ge=1, le=7)
    max_spread: float = Field(.05, ge=0, le=1)
    min_liquidity: float = Field(0, ge=0, le=1e9)
    notifications: bool = False
    scan_seconds: int = Field(60, ge=30, le=3600)


@app.get("/api/settings")
def settings():
    return ledger.settings()


@app.put("/api/settings")
def save_settings(body: Settings):
    return ledger.settings(body.model_dump())


@app.get("/api/sources")
def sources():
    return SOURCES


@app.get("/api/source-credentials")
def source_credentials():
    return {source: key_status(source) for source in API_KEYS} if not DEMO else {}


class SourceCredential(BaseModel):
    key: str | None = Field(max_length=256, default=None)


@app.put("/api/source-credentials/{source}")
def change_source_credential(source: Literal["fred", "bls", "eia"], body: SourceCredential, request: Request):
    if DEMO:
        raise HTTPException(409, "Connect to a live MarketEdge server to manage API keys.")
    origin = urlsplit(request.headers.get("origin", ""))
    if request.headers.get("sec-fetch-site") != "same-origin" or not (
        origin.scheme == "https" or origin.hostname in ("localhost", "127.0.0.1", "::1")
    ):
        raise HTTPException(403, "Use the private MarketEdge HTTPS page to manage API keys.")
    if body.key is not None and not re.fullmatch(r"[A-Za-z0-9_-]{8,256}", body.key):
        raise HTTPException(422, "Enter a valid API key.")
    save_source_key(source, body.key)
    ECONOMIC_SOURCES[source].cache.clear()
    return {"status": key_status(source)}


@app.get("/api/sources/{source}/sample")
async def source_sample(source: Literal["fred", "bls", "eia"], fuel: Literal["gasoline", "diesel"] = "gasoline"):
    params = {"fred": {"series_id": "CPIAUCSL"}, "bls": {"series_id": "CUUR0000SA0"}, "eia": {"fuel": fuel}}[source]
    try:
        data, stamp = await ECONOMIC_SOURCES[source].retrieve(**params)
        if not isinstance(data, list) or not data:
            raise ValueError("No observations")
        if source == "bls":
            rows = [{"period": f"{row['year']}-{row['period']}", "value": row["value"]}
                    for row in data[0]["data"] if row["period"] != "M13"][:12]
        else:
            period = "date" if source == "fred" else "period"
            rows = [{"period": row[period], "value": row["value"]} for row in data[:12]]
        if not rows or any(not isinstance(row["period"], str) or
                           type(row["value"]) not in (str, int, float, type(None)) for row in rows):
            raise ValueError("Unexpected observations")
    except MissingSourceKey:
        raise HTTPException(503, f"Set {API_KEYS[source]} in the backend environment.")
    except (*failures, InvalidToken, OSError) as error:
        logger.warning("source_unavailable source=%s error_type=%s", source, type(error).__name__)
        raise HTTPException(502, f"{source.upper()} observations are unavailable.")
    return {"source": source, "series": params, "observed_at": stamp, "observations": rows,
            "key_configured": key_status(source) != "missing"}


@app.get("/api/watchlist")
def watchlist():
    days = ledger.settings()["preferred_days"]
    return [t for t in ledger.watch() if (r := scan["markets"].get(t) if DEMO else catalog.get(t))
            and allowed(r, days)]


@app.put("/api/watchlist/{ticker}")
def watch(ticker: str, enabled: bool):
    ticker_check(ticker)
    if enabled:
        row = scan["markets"].get(ticker) if DEMO else catalog.get(ticker)
        if not row or not allowed(row, ledger.settings()["preferred_days"]):
            raise HTTPException(409, "Outside weekly scope")
    ledger.watch(ticker, enabled)
    return watchlist()


class Trade(BaseModel):
    ticker: str
    side: Literal["yes", "no"]
    quantity: int = Field(ge=1, le=10000)
    max_cost: float = Field(gt=0, le=20000)
    request_id: UUID


@app.post("/api/paper/entries")
async def buy(order: Trade):
    ticker_check(order.ticker)
    request_id = str(order.request_id)
    existing = ledger.existing(request_id)
    if existing:
        return {"id": existing}
    try:
        row = await provider.detail(order.ticker, fresh=True)
        if not DEMO:
            event = await provider.event(row["event_ticker"])
            row["category"] = event.get("category") or row["category"]
            row["event_title"] = event.get("title")
            if not row["category"]:
                raise HTTPException(409, "Missing category")
        book = await provider.book(order.ticker, fresh=True)
    except failures:
        raise HTTPException(502, upstream_error)
    if not allowed(row, ledger.settings()["preferred_days"]):
        raise HTTPException(409, "Market is unavailable for binary paper entries")
    try:
        evidence = independent_forecast(row)
        probability = evidence["probability"] if evidence else None
        if probability is not None and order.side == "no":
            probability = 1 - probability
        metrics = economics(fill(book, order.side, order.quantity), probability)
        if Decimal(str(metrics["cost"])) > Decimal(str(order.max_cost)):
            raise ValueError("Current depth exceeds the authorized paper cost")
        metadata = metrics | {"title": row["title"], "entry_time": now().isoformat(),
                              "probability": probability, "demo": DEMO, "book_at": book["observed_at"]}
        return {"id": ledger.enter(request_id, order.ticker, order.side, metadata)}
    except ValueError as error:
        raise HTTPException(409, str(error))


@app.get("/api/paper")
def portfolio():
    data = ledger.portfolio()
    settled = []
    unrealized = 0.
    unpriced = 0
    for row in data["entries"]:
        row["pnl"] = None
        if row["outcome"]:
            row["pnl"] = row["payout"] - row["cost"]
            settled.append(row)
        else:
            market = scan["markets"].get(row["ticker"]) if DEMO else catalog.get(row["ticker"])
            bid = market.get(row["side"] + "_bid") if market else None
            stamp = parse_time(market["observed_at"]) if market else None
            if not bid or not stamp or (now()-stamp).total_seconds() > 2 * ledger.settings()["scan_seconds"]:
                unpriced += 1
                continue
            row["pnl"] = bid * row["quantity"] - row["cost"]
            unrealized += row["pnl"]
    equity = peak = data["bankroll"]
    drawdown = 0.
    curve = [{"time": None, "value": equity}]
    for row in sorted(settled, key=lambda row: (row["settled_at"], row["id"])):
        equity += row["pnl"]
        peak = max(peak, equity)
        drawdown = max(drawdown, (peak - equity) / peak)
        curve.append({"time": row["settled_at"], "value": equity})
    binary = [r for r in settled if r["outcome"] in ("yes", "no")]
    wins = [r for r in binary if r["outcome"] == r["side"]]
    errors = [(r["probability"] - int(r["outcome"] == r["side"]))**2 for r in binary if r["probability"] is not None]
    return data | {"realized": equity-data["bankroll"], "unrealized": unrealized, "unpriced": unpriced,
                   "win_rate": len(wins)/len(binary) if binary else None, "brier": sum(errors)/len(errors) if errors else None,
                   "calibration_count": len(errors), "drawdown": drawdown, "curve": curve}


dist = Path(__file__).resolve().parents[1] / "frontend" / "dist"
if (dist / "index.html").exists():
    app.mount("/assets", StaticFiles(directory=dist / "assets"), name="assets")

    @app.get("/{path:path}", include_in_schema=False)
    def frontend(path: str):
        if path.startswith("api/"):
            raise HTTPException(404)
        return FileResponse(dist / "index.html")
