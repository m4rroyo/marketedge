import asyncio
from datetime import date, timedelta
from types import SimpleNamespace

import pytest

from backend import audit, forecasting as f, main
from backend.intelligence import DEFAULTS, estimate, rules_hash, signal
from backend.markets import Demo, now
from backend.scope import allowed


@pytest.fixture
def market():
    demo = Demo()
    return asyncio.run(demo.detail("DEMO-ECON")), asyncio.run(demo.book("DEMO-ECON"))


def test_exact_window_and_exclusions(market):
    row, _ = market
    t = now()
    for seconds, ok in [(0, False), (1, True), (604800, True), (604800.001, False)]:
        assert allowed(row | {"close_time": (t+timedelta(seconds=seconds)).isoformat()}, 365, t) == ok
    for key, value in [("close_time", "bad"), ("category", "Crypto"), ("event_ticker", "KXBTC15M-X"),
                       ("title", "Bitcoin target?"), ("rules_primary", "Based on ETH prices")]:
        assert not allowed(row | {key: value})
    assert allowed(row | {"event_ticker": "KXSOLAR-X"})


def test_uncertainty_depth_age_and_price(market):
    row, book = market
    weak = estimate([True]*18+[False]*12, {})
    assert signal(row, DEFAULTS, weak, book)["action"] == "PASS"
    e = estimate([True]*75+[False]*25, {})
    for bad in [None, book | {"observed_at": (now()-timedelta(minutes=3)).isoformat()},
                book | {"bids": {"yes": [[.42, 5]], "no": [[.54, 1]]}}]:
        assert signal(row, DEFAULTS, e, bad)["action"] == "PASS"
    for change in [{"interval": [.4,.9]}, {"paused": True}, {"sample_size": 99}]:
        assert signal(row, DEFAULTS, e | change, book)["action"] == "PASS"
    result = signal(row, DEFAULTS, e, book)["selected"]
    assert result["quantity"] > 1 and 19 < result["cost"] <= 20
    assert result["conservative_edge"] == pytest.approx(e["interval"][0]-result["break_even"])
    assert signal(row, DEFAULTS, e | {"probability": .2, "interval": [.1,.5]}, book)["action"] == "PASS"


def test_published_rounding_and_disjoint_buckets():
    spec = dict(decimals=1, comparator="gt", threshold=3.3)
    samples = [3.25, 3.34, 3.35, 3.45]
    flags, mass = f.distribution(samples, spec)
    assert flags == [False, False, True, True]
    assert mass == {"3.3": .5, "3.4": .25, "3.5": .25}
    assert f.distribution(samples, spec | {"comparator": "between", "upper": 3.4})[0] == [True]*3+[False]


def test_tsa_partial_period_uses_known_counts():
    end = date(2026, 12, 20)
    data = [(end-timedelta(days=400-i), 100) for i in range(399)]
    assert set(f.tsa(data, end, 7)) == {100}
    assert len(f.tsa(data, end, 7)) > 30
    with pytest.raises(ValueError):
        f.tsa(data, end+timedelta(days=8), 1)


def binding(row):
    at = now()
    return dict(rules_hash=rules_hash(row), source="panel", model="cpi", observed_at=at.isoformat(),
                expires_at=(at+timedelta(hours=3)).isoformat(), release_at=(at+timedelta(days=1)).isoformat(),
                url="https://www.bls.gov/", settlement_source="BLS", units="percent", comparator="gt",
                threshold=3.3, decimals=1, current={"nowcast": 3.5},
                history=[dict(as_of=(at-timedelta(days=i+1)).isoformat(),
                              released_at=(at-timedelta(days=i, hours=12)).isoformat(),
                              actual=3.5, nowcast=3.5) for i in range(60, 0, -1)])


@pytest.mark.parametrize("model", list(f.FEATURES))
def test_point_in_time_models(model, market):
    row, _ = market
    spec = binding(row)
    key = f.FEATURES[model][0]
    spec.update(model=model, current={key: 3.5}, rate_choices=[3.25, 3.5], futures_yes=.7)
    for item in spec["history"]:
        item[key] = 3.5
    result = asyncio.run(f.predict(row, spec))
    assert result["probability"] == 1 and result["sample_size"] == 36
    if model == "fed":
        assert result["futures_yes"] == .7
    spec["history"][-1]["released_at"] = (now()+timedelta(hours=1)).isoformat()
    with pytest.raises(ValueError):
        asyncio.run(f.predict(row, spec))


def test_automatic_observations_and_rule_changes(market, monkeypatch):
    row, _ = market
    spec = binding(row)
    day = date(2026, 12, 1)
    spec.update(source="fred", series_id="TEST", latest_date=str(day), target_date="2027-01-01", transform="level")

    async def retrieve(**kwargs):
        assert kwargs["series_id"] == "TEST"
        return [{"date": str(day-timedelta(days=i)), "value": 3.5} for i in range(100)], now().isoformat()

    monkeypatch.setattr(f.CLIENTS["fred"], "retrieve", retrieve)
    assert asyncio.run(f.predict(row, spec))["probability"] == 1
    for change in [{"rules_hash": "invalid"}, {"release_at": now().isoformat()}, {"latest_date": "2000-01-01"}]:
        with pytest.raises(ValueError):
            asyncio.run(f.predict(row, spec | change))


def test_worker_records_passes_and_compares_every_event_once(tmp_path, market, monkeypatch):
    row, _ = market
    monkeypatch.setenv("MARKETEDGE_DATA_DIR", str(tmp_path))
    audit.init()
    monkeypatch.setattr(main, "provider", Demo())
    monkeypatch.setattr(main, "ledger", SimpleNamespace(settings=lambda: DEFAULTS))
    monkeypatch.setattr(main, "DEMO", False)
    monkeypatch.setattr(main, "research", {})
    monkeypatch.setattr(main, "issues", {})
    monkeypatch.setattr(f, "config", lambda: {row["ticker"]: binding(row)})
    asyncio.run(main.research_cycle())
    assert len(main.weekly()["rows"]) == 1
    asyncio.run(main.research_cycle())
    monkeypatch.setattr(f, "config", lambda: {row["ticker"]: binding(row) | {"model": "gas", "current": {"aaa": 3.5},
        "history": [item | {"aaa": 3.5} for item in binding(row)["history"]]}})
    asyncio.run(main.research_cycle())
    assert main.weekly()["rows"] == []
    with audit.db() as cx:
        assert cx.execute("SELECT count(*) FROM forecasts").fetchone()[0] == 3
    audit.settle(row | {"status": "finalized", "result": "no"})
    audit.settle(row | {"status": "finalized", "result": "yes"})
    scores = audit.report()
    assert len(scores) == 2
    for score in scores:
        assert score["events"] == 1 and score["brier"] == 1
        assert score["market_brier"] == pytest.approx(.44**2)


@pytest.mark.parametrize("series,terms,model,threshold", [
    ("KXJOBLESSCLAIMS", "If there are at least 220,000 seasonally adjusted initial jobless claims for the week ending Dec 19, 2026, then the market resolves to Yes.", "claims", 220000),
    ("KXAAAGASW", "If average regular gas prices for United States are strictly greater than $3.3700 on Dec 21, 2026 according to AAA, then the market resolves to Yes.", "gas", 3.37),
    ("KXTSAW", "If weekly average TSA airport screenings are above 2.8 million for the week ending December 20, 2026, according to the TSA, then the market resolves to Yes.", "tsa", 2800000),
    ("KXTSAD", "If the first published number of nationwide TSA passenger screenings on December 18, 2026 is at least 3,200,000 passengers, then the market resolves to Yes.", "tsa", 3200000),
])
def test_exact_templates(series, terms, model, threshold, market):
    row = market[0] | {"ticker": series+"-A", "event_ticker": series+"-EVENT", "rules_primary": terms}
    spec = f.automatic(row)
    assert spec["model"] == model and float(spec["threshold"]) == threshold
    for override in [{"rules_secondary": "exception"}, {"rules_primary": terms+" changed"}]:
        with pytest.raises(ValueError):
            f.automatic(row | override)


def test_event_weighting_drift_pause_and_calibration(market, tmp_path, monkeypatch):
    monkeypatch.setenv("MARKETEDGE_DATA_DIR", str(tmp_path))
    audit.init()
    row, book = market
    e = estimate([True]*90+[False]*10, {"model": "test"})
    for i in range(31):
        r = row | {"ticker": str(i), "event_ticker": str(min(i, 29))}
        audit.record(r, signal(r, DEFAULTS, e, book), book, DEFAULTS)
        audit.settle(r | {"status": "finalized", "result": "no"})
    stats, = audit.report()
    assert stats["contracts"] == 31 and stats["events"] == 30 and stats["paused"]
    adjusted = audit.calibrate(e, stats)
    assert adjusted["probability"] == pytest.approx(.85)
    assert signal(row, DEFAULTS, adjusted, book)["action"] == "PASS"


def test_dated_tsa_archive_uses_publication_timestamp(market, monkeypatch, tmp_path):
    import json
    row, _ = market
    end = now().date()
    path = tmp_path / "counts.json"
    spec = binding(row) | dict(source="tsa", model="tsa", latest_date="reported",
                               target_date=str(end), days=1, decimals=0, threshold=100)
    archive = {"observed_at": now().isoformat(), "rows": [
        [(end-timedelta(days=i)).strftime("%m/%d/%Y"), "123"] for i in range(1, 368)]}
    path.write_text(json.dumps(archive))
    monkeypatch.setenv("MARKETEDGE_TSA_FILE", str(path))
    assert asyncio.run(f.predict(row, spec))["probability"] == 1
    archive["observed_at"] = (now()-timedelta(days=1)).isoformat()
    path.write_text(json.dumps(archive))
    with pytest.raises(ValueError):
        asyncio.run(f.predict(row, spec))


def test_public_market_page_keeps_cursor_window_and_category(monkeypatch):
    from backend.markets import Kalshi
    client = Kalshi()
    calls = []

    async def get(path, params=None, **kwargs):
        if path == "/series":
            return {"series": [{"ticker": "KXTEST", "category": "Markets", "categories": ["Markets", "Crypto"]}]}, ""
        calls.append(params)
        return {"markets": [{"title": "Test", "ticker": "KXTEST-1", "event_ticker": "KXTEST-A"}]}, ""

    monkeypatch.setattr(client, "get", get)
    rows, _ = asyncio.run(client.page(""))
    asyncio.run(client.page("next"))
    assert rows[0]["category"] == "Crypto"
    assert "status" not in calls[0] and calls[0]["min_close_ts"] == calls[1]["min_close_ts"]


def test_live_paper_route_enforces_scope_before_entry(monkeypatch, market):
    from uuid import uuid4
    from fastapi import HTTPException
    row, _ = market

    class Source(Demo):
        async def detail(self, ticker, fresh=False):
            return row | {"close_time": (now()+timedelta(days=8)).isoformat()}

    monkeypatch.setattr(main, "DEMO", False)
    monkeypatch.setattr(main, "provider", Source())
    monkeypatch.setattr(main, "ledger", SimpleNamespace(settings=lambda: DEFAULTS, existing=lambda _: None))
    order = main.Trade(ticker=row["ticker"], side="yes", quantity=1, max_cost=1, request_id=uuid4())
    with pytest.raises(HTTPException) as error:
        asyncio.run(main.buy(order))
    assert error.value.status_code == 409
