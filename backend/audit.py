"""Append-only predictions and separate settlement facts. Never train on open events."""
from collections import defaultdict
from contextlib import closing
import json
import sqlite3
from statistics import fmean, stdev

from .catalog import data_file
from .markets import now, parse_time
from .intelligence import rules_hash


def db():
    return closing(sqlite3.connect(data_file("forecast-history.db"), timeout=15))


def init():
    with db() as cx:
        cx.executescript("""
          PRAGMA journal_mode=WAL;
          CREATE TABLE IF NOT EXISTS forecasts (
            id INTEGER PRIMARY KEY, ticker TEXT, event TEXT, model TEXT, category TEXT, at REAL,
            closes REAL, p REAL, midpoint REAL, payload TEXT);
          CREATE INDEX IF NOT EXISTS due ON forecasts(closes,ticker);
          CREATE TABLE IF NOT EXISTS results(ticker TEXT PRIMARY KEY, outcome TEXT, recorded REAL);
        """)


def record(row, decision, book, settings):
    e = decision["forecast"]
    at = now()
    close = parse_time(row["close_time"])
    if not e or close <= at:
        return
    payload = dict(signal=decision, settings=settings, book=book, bid=row["yes_bid"], ask=row["yes_ask"],
                   observed_at=row["observed_at"], rules_hash=rules_hash(row), seconds_left=(close-at).total_seconds())
    with db() as cx, cx:
        cx.execute("INSERT INTO forecasts VALUES(NULL,?,?,?,?,?,?,?,?,?)", (
            row["ticker"], row["event_ticker"], e["model"], row["category"], at.timestamp(), close.timestamp(),
            e["probability"], decision["market_probability"], json.dumps(payload, allow_nan=False)))


def pending():
    with db() as cx:
        return [r[0] for r in cx.execute("""SELECT DISTINCT ticker FROM forecasts
            WHERE closes <= ? AND ticker NOT IN (SELECT ticker FROM results)""", (now().timestamp(),))]


def settle(row):
    if row["status"] in ("finalized", "settled") and row["result"] in ("yes", "no", "void", "scalar"):
        with db() as cx, cx:
            cx.execute("INSERT OR IGNORE INTO results VALUES(?,?,?)",
                       (row["ticker"], row["result"], now().timestamp()))


def report():
    # One earliest matched snapshot per contract and model. Equal weight for each event.
    groups = defaultdict(lambda: defaultdict(list))
    with db() as cx:
        for model, event, category, p, mid, outcome, raw in cx.execute("""
            WITH first AS (SELECT MIN(id) AS id FROM forecasts WHERE midpoint IS NOT NULL GROUP BY model,ticker)
            SELECT model,event,category,p,midpoint,outcome,json_extract(payload,'$.signal.forecast.raw_probability')
            FROM first JOIN forecasts USING(id) JOIN results USING(ticker)
            WHERE outcome IN ('yes','no') ORDER BY recorded, id"""):
            y = int(outcome == "yes")
            groups[model, category][event].append(((p-y)**2, (mid-y)**2, y-(raw if raw is not None else p)))
    output = []
    for (model, category), events in groups.items():
        scores = [tuple(map(fmean, zip(*rows))) for rows in events.values()]
        n = len(scores)
        model_bs, market_bs, _ = map(fmean, zip(*scores))
        gaps = [a-b for a, b, _ in scores[-50:]]
        uncertainty = 1.96*stdev(gaps)/len(gaps)**.5 if n >= 2 else None
        bias = sum(s[2] for s in scores[-100:])/(min(n, 100)+50)
        output.append(dict(model=model, category=category, events=n, contracts=sum(map(len, events.values())),
                           brier=model_bs, market_brier=market_bs, recent_gap=fmean(gaps), margin=uncertainty,
                           paused=n >= 30 and fmean(gaps) > uncertainty,
                           offset=max(-.05, min(.05, bias)) if n >= 30 else 0))
    return output


def calibrate(e, stats):
    delta = stats.get("offset", 0)
    raw = e["probability"]
    # Only widen the uncertainty envelope. Never promote a weak lower bound through calibration.
    p = min(1., max(0., raw+delta))
    lo, hi = e["interval"]
    return e | {"raw_probability": raw, "probability": p, "interval": [max(0, lo+min(0, delta)),
                min(1, hi+max(0, delta))], "paused": stats.get("paused", False),
                "events": stats.get("events", 0)}
