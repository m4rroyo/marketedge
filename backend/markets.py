import asyncio
from collections import OrderedDict
from datetime import datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
import logging
import json
import os
import time
from typing import Protocol
from urllib.parse import quote

import httpx

log = logging.getLogger("marketedge")
DEMO = os.getenv("MARKETEDGE_DEMO") == "1"


def now():
    return datetime.now(timezone.utc)


def number(value, minimum=0, maximum=None):
    try:
        num = Decimal(str(value))
        if num.is_finite() and num >= minimum and (maximum is None or num <= maximum):
            return num
    except (InvalidOperation, ValueError):
        pass
    return None


def dollars(row, key, *, unit_interval=False):
    modern = row.get(key + "_dollars")
    value = number(modern if modern is not None else row.get(key))
    if value is None:
        return None
    value = value if modern is not None else value / 100
    return float(value) if not unit_interval or value <= 1 else None


def parse_time(value):
    try:
        dt = datetime.fromisoformat(str(value).replace("Z", "+00:00"))
        return dt if dt.tzinfo else None
    except ValueError:
        return None


def market(row, stamp):
    if not isinstance(row, dict) or not all(isinstance(row.get(k), str) and row[k] for k in ("ticker", "title", "event_ticker")):
        raise ValueError("Invalid market identity")
    return {
        **{k: row.get(k) if isinstance(row.get(k), str) else "" for k in (
            "ticker", "title", "event_ticker", "close_time", "expiration_time",
            "expected_expiration_time", "status", "result", "rules_primary", "rules_secondary",
            "category", "market_type")},
        **{k: dollars(row, k, unit_interval=True) for k in ("yes_bid", "yes_ask", "no_bid", "no_ask", "last_price", "settlement_value")},
        "volume": float(number(row.get("volume_fp", row.get("volume"))) or 0),
        "liquidity": dollars(row, "liquidity"),
        "observed_at": stamp,
        "link": "https://kalshi.com/markets/" + quote(row["event_ticker"].split("-")[0].lower(), safe="") + "/" + quote(row["event_ticker"].lower(), safe=""),
    }


def normalize_book(payload):
    fixed = payload.get("orderbook_fp")
    book = fixed if isinstance(fixed, dict) else payload.get("orderbook", {})
    output = {}
    for side in ("yes", "no"):
        keys = (side + "_dollars", side, "true" if side == "yes" else "false")
        key = next((key for key in keys if key in book), keys[0])
        levels = []
        for level in book.get(key) or []:
            if not isinstance(level, list) or len(level) != 2:
                continue
            price, size = number(level[0]), number(level[1])
            if price is not None and size is not None:
                price = price if key.endswith("_dollars") else price / 100
                if 0 < price < 1 and size > 0:
                    levels.append((float(price), float(size)))
        output[side] = sorted(levels, reverse=True)
    return output


class MarketProvider(Protocol):
    async def page(self, cursor: str): ...
    async def detail(self, ticker: str, *, fresh=False): ...
    async def book(self, ticker: str, *, fresh=False): ...
    async def events(self, cursor: str): ...
    async def event(self, ticker: str): ...
    async def history(self, market_row: dict): ...


class Kalshi:
    def __init__(self):
        self.base = os.getenv("KALSHI_API_BASE", "https://api.elections.kalshi.com/trade-api/v2").rstrip("/")
        self.cache = OrderedDict()
        self.gate = asyncio.Lock()
        self.last_request = 0.0

    async def get(self, path, params=None, ttl=30, expected=dict, *, body=None):
        key = (path, tuple(sorted((params or {}).items())), json.dumps(body, sort_keys=True))
        cached = self.cache.get(key)
        if ttl and cached and time.monotonic() - cached[0] < ttl:
            return cached[1:]
        async with self.gate:
            cached = self.cache.get(key)
            if ttl and cached and time.monotonic() - cached[0] < ttl:
                return cached[1:]
            async with httpx.AsyncClient(timeout=12) as client:
                for attempt in range(3):
                    await asyncio.sleep(max(0, self.last_request + 0.2 - time.monotonic()))
                    self.last_request = time.monotonic()
                    try:
                        response = await client.request("POST" if body is not None else "GET", self.base + path, params=params, json=body, headers={"User-Agent": "MarketEdge/0.1", "Accept": "text/html" if expected is str else "application/json"})
                        if response.status_code not in (429, 500, 502, 503, 504) or attempt == 2:
                            response.raise_for_status()
                            data = response.text if expected is str else response.json()
                            if not isinstance(data, expected):
                                raise ValueError("Unexpected response shape")
                            stamp = now().isoformat()
                            self.cache[key] = (time.monotonic(), data, stamp)
                            self.cache.move_to_end(key)
                            if len(self.cache) > 24:
                                self.cache.popitem(last=False)
                            return data, stamp
                        retry_after = number(response.headers.get("Retry-After"), maximum=30)
                    except (httpx.TimeoutException, httpx.NetworkError):
                        if attempt == 2:
                            raise
                        retry_after = None
                    await asyncio.sleep(float(retry_after) if retry_after is not None else 0.5 * 2**attempt)

    async def page(self, cursor):
        # Kalshi close-time filters cannot be combined with status=open.
        if not cursor:
            self.window = int(now().timestamp())
            self.categories = {}
            try:
                series, _ = await self.get("/series", ttl=3600)
                for item in series["series"]:
                    names = (item.get("categories") or []) + [item.get("category") or ""]
                    self.categories[item["ticker"]] = next((n for n in names if "crypto" in n.lower()),
                                                              item.get("category") or "")
            except (httpx.HTTPError, ValueError, KeyError, TypeError, AttributeError):
                log.warning("series_metadata_unavailable")
                raise ValueError("Missing series metadata")
        payload, stamp = await self.get("/markets", {"limit": 1000, "min_close_ts": self.window,
            "max_close_ts": self.window + 604801, "mve_filter": "exclude", **({"cursor": cursor} if cursor else {})})
        rows = []
        for row in payload["markets"]:
            try:
                parsed = market(row, stamp)
                category = self.categories.get(parsed["event_ticker"].split("-")[0])
                if category and ("crypto" in category.lower() or not parsed["category"]):
                    parsed["category"] = category
                if parsed["category"]:
                    rows.append(parsed)
            except ValueError:
                log.warning("invalid_market_record")
        return rows, payload.get("cursor") or ""

    async def detail(self, ticker, *, fresh=False):
        path = "/markets/" + quote(ticker, safe="")
        try:
            payload, stamp = await self.get(path, ttl=0 if fresh else 20)
        except httpx.HTTPStatusError as error:
            if error.response.status_code != 404:
                raise
            payload, stamp = await self.get("/historical" + path, ttl=0 if fresh else 120)
        return market(payload["market"], stamp)

    async def book(self, ticker, *, fresh=False):
        payload, stamp = await self.get("/markets/" + quote(ticker, safe="") + "/orderbook", ttl=0 if fresh else 10)
        return {"bids": normalize_book(payload), "observed_at": stamp}

    async def events(self, cursor):
        payload, _ = await self.get("/events", {"limit": 200, "status": "open",
                                                **({"cursor": cursor} if cursor else {})}, ttl=300)
        return payload["events"], payload.get("cursor") or ""

    async def event(self, ticker):
        payload, _ = await self.get("/events/" + quote(ticker, safe=""), ttl=300)
        event = payload["event"]
        return {key: event.get(key) for key in ("title", "category", "series_ticker", "event_ticker")}

    async def history(self, row):
        event = await self.event(row["event_ticker"])
        ticker = quote(row["ticker"], safe="")
        series = quote(event["series_ticker"], safe="")
        end = min(now(), parse_time(row["close_time"]) or now())
        params = {"start_ts": int((end - timedelta(days=7)).timestamp()), "end_ts": int(end.timestamp()), "period_interval": 60}
        try:
            data, _ = await self.get(f"/series/{series}/markets/{ticker}/candlesticks", params, ttl=120)
        except httpx.HTTPStatusError as error:
            if error.response.status_code != 404:
                raise
            data, _ = await self.get(f"/historical/markets/{ticker}/candlesticks", params, ttl=120)
        return data["candlesticks"]


class Demo:
    names = [
        ("ECON", "Will US headline CPI rise by more than 0.3% this month?", "Economics", 0.44),
        ("WEATHER", "Will the daily high in New York reach 50°F?", "Weather", 0.58),
        ("ENERGY", "Will the US average gasoline price exceed $3.20?", "Energy", 0.36),
        ("SPORTS", "Will the home team win the championship?", "Sports", 0.66),
        ("POLITICS", "Will the bill pass before the end of the week?", "Politics", 0.27),
        ("TRAVEL", "Will TSA screen over 2.5 million passengers Friday?", "Travel", 0.49),
        ("FINANCE", "Will the S&P 500 finish the week higher?", "Financials", 0.53),
        ("SCIENCE", "Will the next orbital launch occur this week?", "Science", 0.72),
    ]
    created = now()

    async def page(self, cursor):
        return [await self.detail(f"DEMO-{name[0]}") for name in self.names], ""

    async def detail(self, ticker, *, fresh=False):
        for key, title, category, p in self.names + [("SETTLED", "Archived example", "Economics", 0.5)]:
            if ticker == f"DEMO-{key}":
                end = self.created + timedelta(days=-1 if key == "SETTLED" else 3)
                return market({
                    "ticker": ticker, "event_ticker": ticker, "title": title, "category": category,
                    "market_type": "binary", "status": "finalized" if key == "SETTLED" else "active",
                    "close_time": end.isoformat(), "expiration_time": (end + timedelta(hours=6)).isoformat(),
                    "result": "yes" if key == "SETTLED" else "",
                    "yes_bid_dollars": str(round(p - .02, 2)), "yes_ask_dollars": str(round(p + .02, 2)),
                    "no_bid_dollars": str(round(1 - p - .02, 2)), "no_ask_dollars": str(round(1 - p + .02, 2)),
                    "last_price_dollars": str(p), "volume": 1400 + int(p * 16000), "liquidity_dollars": "2000",
                    "rules_primary": "Synthetic development fixture. No official settlement rule or real contract.",
                }, now().isoformat()) | {"link": None}
        raise KeyError(ticker)

    async def book(self, ticker, *, fresh=False):
        row = await self.detail(ticker)
        return {"bids": {side: [[row[side + "_bid"], 120], [round(row[side + "_bid"] - .02, 2), 240]] for side in ("yes", "no")},
                "observed_at": now().isoformat()}

    async def events(self, cursor):
        return [await self.event("DEMO-" + item[0]) for item in self.names], ""

    async def event(self, ticker):
        row = await self.detail(ticker)
        return {"title": row["title"], "category": row["category"], "event_ticker": ticker}

    async def history(self, row):
        return [{"end_period_ts": int(now().timestamp()) - (11 - i) * 3600,
                 "price": {"close_dollars": str(round(row["last_price"] + ((i * 7 % 9) - 4) / 100, 2))}}
                for i in range(12)]
