from dataclasses import dataclass
from datetime import date, timedelta
from decimal import ROUND_CEILING, Decimal
from html.parser import HTMLParser
import hashlib
import logging
import json
import math
import os
from pathlib import Path
import re

import httpx
from pydantic import BaseModel, Field, HttpUrl

from .credentials import API_KEYS, source_key
from .scope import allowed
from .markets import Kalshi, now, parse_time

log = logging.getLogger("marketedge")


@dataclass(frozen=True)
class Source:
    name: str
    url: str
    method: str


SOURCES = {
    "nws": Source("National Weather Service", "https://api.weather.gov", "JSON point forecast and station observations"),
    "noaa": Source("NOAA NCEI", "https://www.ncei.noaa.gov", "Daily summaries access service"),
    "aaa": Source("AAA Gas Prices", "https://gasprices.aaa.com", "Published gasoline and diesel tables"),
    "tsa": Source("TSA checkpoint counts", "https://www.tsa.gov", "Published historical checkpoint table"),
    "fred": Source("Federal Reserve Economic Data", "https://api.stlouisfed.org", "Series observations API"),
    "cleveland": Source("Cleveland Fed", "https://www.clevelandfed.org", "Published inflation nowcast"),
    "bls": Source("Bureau of Labor Statistics", "https://api.bls.gov", "Public timeseries API with optional registered access"),
    "eia": Source("U.S. Energy Information Administration", "https://api.eia.gov", "Weekly U.S. retail gasoline and diesel prices"),
}


EIA_FUELS = {"gasoline": "EMM_EPMR_PTE_NUS_DPG", "diesel": "EMD_EPD2D_PTE_NUS_DPG"}


class MissingSourceKey(ValueError):
    pass


PUBLISHED_TABLES = {
    "aaa": "/",
    "tsa": "/travel/passenger-volumes",
    "cleveland": "/indicators-and-data/inflation-nowcasting",
}


class PublicationRows(HTMLParser):
    def __init__(self):
        super().__init__()
        self.rows = []
        self.row = None
        self.cell = None

    def handle_starttag(self, tag, attrs):
        if tag == "tr":
            self.row = []
        if tag in ("th", "td") and self.row is not None:
            self.cell = []

    def handle_data(self, data):
        if self.cell is not None:
            self.cell.append(data)

    def handle_endtag(self, tag):
        if tag in ("th", "td") and self.row is not None and self.cell is not None:
            self.row.append(" ".join("".join(self.cell).split()))
            self.cell = None
        if tag == "tr" and self.row is not None:
            if len(self.row) > 1 and any(self.row):
                self.rows.append(self.row)
            self.row = None
            self.cell = None


class IndependentData(Kalshi):
    def __init__(self, key):
        super().__init__()
        self.base = SOURCES[key].url
        self.key = key

    async def retrieve(self, **parameters):
        for key in ("station", "series_id"):
            if key in parameters and not re.fullmatch(r"[A-Za-z0-9_.-]{1,100}", parameters[key]):
                raise ValueError("Invalid source identifier")
        if self.key == "nws":
            if "station" in parameters:
                return await self.get("/stations/" + parameters["station"] + "/observations/latest", ttl=300)
            point, _ = await self.get(f"/points/{parameters['lat']},{parameters['lon']}", ttl=3600)
            url = point["properties"]["forecast"]
            if not isinstance(url, str) or not url.startswith(self.base + "/gridpoints/"):
                raise ValueError("Unexpected NWS forecast URL")
            return await self.get(url[len(self.base):], ttl=300)
        if self.key == "noaa":
            return await self.get("/access/services/data/v1", {"dataset": "daily-summaries", "format": "json", **parameters}, ttl=3600, expected=list)
        if self.key == "bls":
            series = parameters["series_id"]
            key = source_key("bls")
            path = "/publicAPI/v2/timeseries/data/"
            if key:
                payload, stamp = await self.get(path, ttl=3600, body={"seriesid": [series], "registrationkey": key})
            else:
                payload, stamp = await self.get(path + series, ttl=3600)
            if payload.get("status") != "REQUEST_SUCCEEDED":
                raise ValueError("BLS rejected the series request")
            return payload["Results"]["series"], stamp
        if self.key in ("fred", "eia"):
            key = source_key(self.key)
            if not key:
                raise MissingSourceKey(API_KEYS[self.key])
            if self.key == "fred":
                payload, stamp = await self.get("/fred/series/observations", {"series_id": parameters["series_id"],
                    "file_type": "json", "api_key": key, "sort_order": "desc", "limit": parameters.get("limit", 12)}, ttl=3600)
                return payload["observations"], stamp
            fuel = EIA_FUELS[parameters["fuel"]]
            payload, stamp = await self.get("/v2/petroleum/pri/gnd/data/", {"api_key": key, "frequency": "weekly",
                "data[0]": "value", "facets[series][]": fuel, "sort[0][column]": "period",
                "sort[0][direction]": "desc", "length": parameters.get("limit", 12)}, ttl=3600)
            return payload["response"]["data"], stamp
        path = PUBLISHED_TABLES[self.key]
        html, stamp = await self.get(path, ttl=3600, expected=str)
        parser = PublicationRows()
        parser.feed(html)
        if not parser.rows:
            raise ValueError("No server-rendered publication rows were available")
        return {"url": self.base + path, "rows": parser.rows}, stamp


ECONOMIC_SOURCES = {name: IndependentData(name) for name in API_KEYS}


class Evidence(BaseModel):
    source: str
    url: HttpUrl
    observed_at: str
    expires_at: str
    rules_hash: str
    methodology: str = Field(min_length=20)
    supporting: list[str] = Field(min_length=1)
    opposing: list[str] = Field(min_length=1)
    outcomes: list[bool] = Field(min_length=30, max_length=10000)


def rules_hash(row):
    return hashlib.sha256((row["rules_primary"] + "\n" + row["rules_secondary"]).encode()).hexdigest()


def forecast(row):
    path = os.getenv("MARKETEDGE_EVIDENCE_FILE")
    if not path or not row["rules_primary"]:
        return None
    try:
        data = json.loads(Path(path).read_text())
        evidence = Evidence.model_validate(data[row["ticker"]])
        stamp, expiry = parse_time(evidence.observed_at), parse_time(evidence.expires_at)
        if (evidence.source not in SOURCES or evidence.rules_hash != rules_hash(row)
                or not stamp or not expiry or not stamp <= now() < expiry):
            return None
        source_host = HttpUrl(SOURCES[evidence.source].url).host
        if evidence.url.scheme != "https" or evidence.url.host != source_host:
            return None
    except (OSError, ValueError, KeyError, TypeError):
        return None
    return estimate(evidence.outcomes, evidence.model_dump(mode="json", exclude={"outcomes", "rules_hash"}))


def estimate(outcomes, metadata):
    n = len(outcomes)
    probability = sum(outcomes) / n
    z = 1.959964
    scale = 1 + z*z/n
    center = (probability + z*z/(2*n)) / scale
    radius = z * math.sqrt((probability*(1-probability) + z*z/(4*n))/n) / scale
    return metadata | {
        "probability": probability, "interval": [max(0, center-radius), min(1, center+radius)], "sample_size": n}


class WeatherBinding(BaseModel):
    rules_hash: str
    lat: float = Field(ge=-90, le=90)
    lon: float = Field(ge=-180, le=180)
    day: date
    threshold_f: int = Field(ge=-100, le=155)
    comparator: str
    calibration_errors_f: list[int] = Field(min_length=30, max_length=10000)
    calibration_notes: str = Field(min_length=30)


weather = IndependentData("nws")


async def weather_forecast(row, binding, source=weather):
    if binding.rules_hash != rules_hash(row) or binding.comparator not in ("gte", "gt", "lte", "lt"):
        return None
    payload, stamp = await source.retrieve(lat=binding.lat, lon=binding.lon)
    properties = payload["properties"]
    issued = parse_time(properties.get("updateTime")) or parse_time(properties.get("generatedAt"))
    if not issued or not now() - timedelta(hours=12) <= issued <= now():
        return None
    for period in properties["periods"]:
        start = parse_time(period.get("startTime"))
        temperature = period.get("temperature")
        if (not start or start.date() != binding.day or period.get("isDaytime") is not True
                or period.get("temperatureUnit") != "F" or type(temperature) is not int):
            continue
        # Residuals are observed settlement highs minus the archived NWS forecast.
        samples = [temperature + error for error in binding.calibration_errors_f]
        target = binding.threshold_f
        outcomes = {"gte": lambda x: x >= target, "gt": lambda x: x > target,
                    "lte": lambda x: x <= target, "lt": lambda x: x < target}
        return estimate([outcomes[binding.comparator](sample) for sample in samples], {
            "source": "NWS point forecast and reviewed settlement residuals",
            "url": f"https://api.weather.gov/points/{binding.lat},{binding.lon}",
            "observed_at": issued.isoformat(),
            "expires_at": (issued + timedelta(hours=12)).isoformat(),
            "methodology": "Empirical probability from the current NWS high plus matched historical forecast residuals.",
            "supporting": [f"NWS daytime high: {temperature} °F. Retrieved {stamp}.", binding.calibration_notes],
            "opposing": ["Point forecast and station settlement may differ. The sample interval assumes comparable residuals and does not cover model drift."],
        })
    return None


async def update_weather(rows):
    path = os.getenv("MARKETEDGE_WEATHER_FILE")
    if not path:
        return {}
    try:
        bindings = json.loads(Path(path).read_text())
        if not isinstance(bindings, dict):
            raise ValueError("Expected ticker bindings")
    except (OSError, ValueError):
        log.warning("weather_bindings_invalid")
        return {}
    forecasts = {}
    for ticker in bindings.keys() & rows.keys():
        try:
            binding = WeatherBinding.model_validate(bindings[ticker])
            result = await weather_forecast(rows[ticker], binding)
            if result:
                forecasts[ticker] = (binding.rules_hash, result)
        except (httpx.HTTPError, ValueError, KeyError, TypeError, AttributeError) as error:
            log.warning("weather_forecast_unavailable ticker=%s error_type=%s", ticker, type(error).__name__)
    return forecasts


DEFAULTS = {"min_probability": .60, "budget": 20, "min_edge": .05, "preferred_days": 7, "max_spread": .05,
            "min_liquidity": 0, "notifications": False, "scan_seconds": 60}


def economics(levels, probability=None, fee_rate=Decimal("0.07")):
    qty = sum(count for _, count in levels)
    prices = [(Decimal(str(price)), count) for price, count in levels]
    premium = sum(p * count for p, count in prices)
    fee = sum((fee_rate * p * (1-p) * count).quantize(Decimal(".01"), rounding=ROUND_CEILING) for p, count in prices)
    cost = premium + fee
    return {"quantity": qty, "premium": float(premium), "fee": float(fee), "cost": float(cost),
            "break_even": float(cost / qty), "max_profit": float(qty - cost), "max_loss": float(cost),
            "return": float((qty - cost) / cost) if cost else None,
            "expected_value": qty * probability - float(cost) if probability is not None else None}


def fill(book, side, quantity):
    remaining = quantity
    levels = []
    for bid, size in book["bids"]["no" if side == "yes" else "yes"]:
        count = min(remaining, int(size))
        if count:
            levels.append((float(1 - Decimal(str(bid))), count))
            remaining -= count
        if not remaining:
            return levels
    raise ValueError("Insufficient visible depth for this quantity")


def price_position(book, side, budget, probability):
    """Require enough depth to exhaust the budget within one additional visible contract."""
    levels = book["bids"]["no" if side == "yes" else "yes"]
    if not levels:
        return None
    depth = sum(int(size) for _, size in levels)
    lo, hi = 0, min(depth, 10000)
    best = None
    while lo < hi:
        qty = (lo + hi + 1) // 2
        metrics = economics(fill(book, side, qty), probability)
        if metrics["cost"] <= budget:
            lo, best = qty, metrics
        else:
            hi = qty - 1
    if not best:
        return None
    if lo == depth and economics(fill(book, side, lo) + [(1-levels[-1][0], 1)], probability)["cost"] <= budget:
        return None
    return best


def signal(row, settings, evidence, book=None):
    bid, ask = row["yes_bid"], row["yes_ask"]
    mid = (bid + ask) / 2 if bid is not None and ask is not None and 0 < bid <= ask < 1 else None
    at = now()
    ok = allowed(row, settings["preferred_days"], at)
    result = {"action": "PASS", "market_probability": mid, "forecast": evidence, "preferred": ok,
              "reason": "Independent probability unavailable for this contract.", "candidates": []}
    if not ok:
        return result | {"reason": "Outside the active weekly market universe."}
    if not evidence:
        return result
    if not row["rules_primary"].strip() or not evidence.get("interval"):
        return result | {"reason": "Settlement rules or uncertainty unavailable."}
    for stamp in (row.get("observed_at"), (book or {}).get("observed_at")):
        ts = parse_time(stamp)
        if not ts or not 0 <= (at-ts).total_seconds() <= min(120, 2*settings["scan_seconds"]):
            return result | {"reason": "Missing or stale market quote or order book."}
    lower, upper = evidence["interval"]
    p_yes = evidence["probability"]
    if not 0 <= lower <= p_yes <= upper <= 1:
        return result | {"reason": "Invalid probability interval."}
    result["reason"] = "Insufficient depth or no uncertainty-adjusted edge at the configured budget."
    for side in ("yes", "no"):
        bids = book["bids"][side]
        offers = book["bids"]["no" if side == "yes" else "yes"]
        if not bids or not offers:
            continue
        bid, ask = bids[0][0], round(1-offers[0][0], 8)
        if not 0 < bid <= ask < 1:
            continue
        p, floor = (p_yes, lower) if side == "yes" else (1-p_yes, 1-upper)
        metrics = price_position(book, side, settings.get("budget", 20), p)
        if metrics:
            result["candidates"].append(metrics | {"side": side, "ask": ask, "probability": p,
                "edge": p-metrics["break_even"], "conservative_edge": floor-metrics["break_even"],
                "spread": ask-bid})
    if evidence.get("sample_size", 0) < evidence.get("minimum_samples", 100):
        return result | {"reason": "Research only. Too few comparable outcomes."}
    if evidence.get("paused"):
        return result | {"reason": "Research only. Recent event-level performance trails the market."}
    eligible = [c for c in result["candidates"] if c["probability"] >= settings["min_probability"]
                and c["edge"] + 1e-12 >= settings["min_edge"] and c["conservative_edge"] > 1e-12
                and c["spread"] <= settings["max_spread"] + 1e-12
                and (row["liquidity"] or 0) >= settings["min_liquidity"]]
    if eligible:
        best = max(eligible, key=lambda c: c["conservative_edge"])
        result.update(action="BUY" if best["side"] == "yes" else "SHORT", selected=best,
                      reason="Positive lower-bound edge after walking visible depth and estimating fees.")
    return result
