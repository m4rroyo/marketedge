import asyncio
import json
from datetime import timedelta

from fastapi.testclient import TestClient
import pytest

from backend import main
from backend.intelligence import DEFAULTS, economics, forecast, rules_hash, signal
from backend.ledger import Ledger
from backend.markets import Demo, market, normalize_book, now


def test_market_fixed_point_and_invalid_prices():
    row = market({"ticker": "TEST", "event_ticker": "EVENT", "title": "Test",
                  "yes_ask_dollars": "0.4567", "yes_bid": 40, "no_ask_dollars": "NaN",
                  "volume_fp": "200.25"}, "stamp")
    assert row["yes_ask"] == .4567
    assert row["yes_bid"] == .4
    assert row["no_ask"] is None
    assert row["volume"] == 200.25


def test_fill_reads_opposite_side_and_rounds_fees_per_level():
    bids = normalize_book({"orderbook_fp": {
        "yes_dollars": [["0.30", "50"]],
        "no_dollars": [["0.56", "2.00"], ["0.50", "4.50"], ["1.3", "90"]]
    }})
    levels = main.fill({"bids": bids}, "yes", 5)
    assert levels == [(0.44, 2), (0.5, 3)]
    metrics = economics(levels, .7)
    assert metrics["fee"] == .10
    assert metrics["cost"] == 2.48
    assert metrics["break_even"] == pytest.approx(.496)
    assert metrics["expected_value"] == pytest.approx(1.02)
    assert metrics["max_profit"] + metrics["max_loss"] == 5
    with pytest.raises(ValueError, match="depth"):
        main.fill({"bids": bids}, "yes", 7)


@pytest.mark.parametrize(("probability", "action"), [(None, "PASS"), (.83, "BUY"), (.11, "SHORT"), (.55, "PASS")])
def test_signal_uses_executable_price(probability, action):
    row = asyncio.run(Demo().detail("DEMO-ECON"))
    book = asyncio.run(Demo().book("DEMO-ECON"))
    evidence = None if probability is None else {"probability": probability, "sample_size": 120,
        "interval": [probability-.05, probability+.05]}
    result = signal(row, DEFAULTS, evidence, book)
    assert result["action"] == action
    assert result["market_probability"] == pytest.approx(.44)
    if action == "BUY":
        assert result["selected"]["edge"] == pytest.approx(.83-result["selected"]["break_even"])


def test_evidence_is_rule_bound_and_expiring(tmp_path, monkeypatch):
    row = asyncio.run(Demo().detail("DEMO-ECON"))
    path = tmp_path / "evidence.json"
    monkeypatch.setenv("MARKETEDGE_EVIDENCE_FILE", str(path))
    item = {"source": "bls", "url": "https://api.bls.gov/publicAPI/v2/timeseries/data/CUUR0000SA0",
            "observed_at": now().isoformat(), "expires_at": (now()+timedelta(days=1)).isoformat(),
            "rules_hash": rules_hash(row), "methodology": "Test cases for evidence validation only",
            "supporting": ["Synthetic supporting item"], "opposing": ["Synthetic opposing item"],
            "outcomes": [True]*24 + [False]*6}
    path.write_text(json.dumps({row["ticker"]: item}))
    value = forecast(row)
    assert value["probability"] == .8
    assert value["interval"][0] < .8 < value["interval"][1]
    assert forecast(row | {"rules_primary": "Changed rules"}) is None
    item["expires_at"] = item["observed_at"]
    path.write_text(json.dumps({row["ticker"]: item}))
    assert forecast(row) is None


def test_ledger_idempotency_and_settlement(tmp_path):
    ledger = Ledger(f"sqlite:///{tmp_path / 'ledger.db'}")
    ledger.init(DEFAULTS)
    row = economics([(.45, 10)], .7)
    first = ledger.enter("request", "ABC", "yes", row)
    assert ledger.enter("request", "ABC", "yes", row) == first
    assert ledger.portfolio()["cash"] == pytest.approx(1000-row["cost"])
    result = {"ticker": "ABC", "status": "finalized", "result": "yes", "settlement_value": None}
    ledger.settle(result | {"status": "determined"})
    assert ledger.portfolio()["entries"][0]["outcome"] is None
    ledger.settle(result)
    ledger.settle(result)
    data = ledger.portfolio()
    assert data["entries"][0]["payout"] == 10
    assert data["cash"] == pytest.approx(1010-row["cost"])


def test_api_fixture_workflow(tmp_path, monkeypatch):
    monkeypatch.setattr(main, "provider", Demo())
    monkeypatch.setattr(main, "DEMO", True)
    monkeypatch.setattr(main, "ledger", Ledger(f"sqlite:///{tmp_path / 'api.db'}"))
    with TestClient(main.app) as client:
        listing = client.get("/api/markets").json()
        assert listing["complete"]
        assert listing["market_count"] == 8
        assert client.get("/api/markets?q=gasoline").json()["total"] == 1
        detail = client.get("/api/markets/DEMO-ECON").json()
        assert detail["signal"]["forecast"] is None
        assert detail["book"]["bids"]["no"]
        assert len(detail["history"]) == 12
        assert client.get("/api/markets/DEMO-SETTLED").json()["result"] == "yes"
        assert client.put("/api/watchlist/DEMO-ECON?enabled=true").json() == ["DEMO-ECON"]
        assert client.get("/api/markets?view=watch").json()["total"] == 1
        settings = client.put("/api/settings", json=DEFAULTS | {"notifications": True}).json()
        assert settings["notifications"]
        order = {"ticker": "DEMO-ECON", "side": "yes", "quantity": 10, "max_cost": 6,
                 "request_id": "e69e4f3c-d819-48c2-953c-0bc83607ec12"}
        assert client.post("/api/paper/entries", json=order | {"max_cost": 1}).status_code == 409
        assert client.post("/api/paper/entries", json=order).status_code == 200
        assert client.post("/api/paper/entries", json=order).status_code == 200
        portfolio = client.get("/api/paper").json()
        assert len(portfolio["entries"]) == 1
        assert portfolio["cash"] == pytest.approx(995.22)


def test_weather_model_uses_dated_nws_forecast_and_reviewed_residuals():
    from backend.intelligence import WeatherBinding, weather_forecast

    row = asyncio.run(Demo().detail("DEMO-WEATHER"))
    stamp = now().isoformat()
    binding = WeatherBinding(rules_hash=rules_hash(row), lat=40.7, lon=-74, day=now().date(),
                             threshold_f=50, comparator="gte", calibration_errors_f=[-4]*6 + [0]*24,
                             calibration_notes="Comparable residuals for this test only.")

    class TestNws:
        async def retrieve(self, **parameters):
            assert parameters == {"lat": 40.7, "lon": -74}
            return {"properties": {"updateTime": stamp, "periods": [
                {"startTime": stamp, "isDaytime": True, "temperature": 52, "temperatureUnit": "F"}
            ]}}, stamp

    result = asyncio.run(weather_forecast(row, binding, TestNws()))
    assert result["probability"] == .8
    assert result["sample_size"] == 30
    assert asyncio.run(weather_forecast(row | {"rules_secondary": "changed"}, binding, TestNws())) is None


def test_scan_keeps_all_pages_and_enriches_missing_category(monkeypatch):
    demo = Demo()

    class PagedDemo(Demo):
        async def page(self, cursor):
            ticker = "DEMO-ECON" if not cursor else "DEMO-SPORTS"
            return [(await demo.detail(ticker)) | {"category": ""}], "" if cursor else "next"

    monkeypatch.setattr(main, "provider", PagedDemo())
    monkeypatch.setattr(main, "scan", {"markets": {}, "complete": False, "updated_at": None, "error": None})
    monkeypatch.setattr(main, "event_metadata", {})
    monkeypatch.setattr(main, "events_updated", 0)
    asyncio.run(main.refresh())
    asyncio.run(main.refresh_events())
    assert main.scan["complete"]
    assert set(main.scan["markets"]) == {"DEMO-ECON", "DEMO-SPORTS"}
    assert main.event_metadata["DEMO-SPORTS"]["category"] == "Sports"


def test_publication_extraction_preserves_labels_and_missing_cells():
    from backend.intelligence import PublicationRows

    parser = PublicationRows()
    parser.feed("<table><tr><th>Date</th><th>Count</th></tr><tr><td> 2026-01-01 </td><td></td></tr></table>")
    assert parser.rows == [["Date", "Count"], ["2026-01-01", ""]]


def test_registered_sources_and_public_bls(monkeypatch):
    from backend.intelligence import IndependentData, MissingSourceKey

    requests = []

    async def get(path, params=None, **kwargs):
        requests.append((path, params, kwargs))
        if path.startswith("/publicAPI"):
            return {"status": "REQUEST_SUCCEEDED", "Results": {"series": [{"data": []}]}}, "stamp"
        if path.startswith("/fred"):
            return {"observations": [{"date": "2026-01-01", "value": "325"}]}, "stamp"
        return {"response": {"data": [{"period": "2026-01-05", "value": 3.1}]}}, "stamp"

    def provider(source):
        client = IndependentData(source)
        monkeypatch.setattr(client, "get", get)
        return client

    monkeypatch.delenv("BLS_API_KEY", raising=False)
    bls = provider("bls")
    asyncio.run(bls.retrieve(series_id="CUUR0000SA0"))
    assert requests[-1][0].endswith("/CUUR0000SA0")
    monkeypatch.setenv("BLS_API_KEY", "fixture-bls")
    asyncio.run(bls.retrieve(series_id="CUUR0000SA0"))
    assert requests[-1][2]["body"] == {"seriesid": ["CUUR0000SA0"], "registrationkey": "fixture-bls"}

    fred = provider("fred")
    monkeypatch.delenv("FRED_API_KEY", raising=False)
    with pytest.raises(MissingSourceKey, match="FRED_API_KEY"):
        asyncio.run(fred.retrieve(series_id="CPIAUCSL"))
    monkeypatch.setenv("FRED_API_KEY", "fixture-fred")
    data, _ = asyncio.run(fred.retrieve(series_id="CPIAUCSL"))
    assert data[0]["value"] == "325"
    assert requests[-1][1]["api_key"] == "fixture-fred"

    monkeypatch.setenv("EIA_API_KEY", "fixture-eia")
    data, _ = asyncio.run(provider("eia").retrieve(fuel="diesel"))
    assert data[0]["value"] == 3.1
    assert requests[-1][1]["facets[series][]"] == "EMD_EPD2D_PTE_NUS_DPG"


def test_disk_catalog_keeps_previous_quotes_until_final_page(tmp_path, monkeypatch):
    from backend.catalog import Catalog

    monkeypatch.setenv("MARKETEDGE_DATA_DIR", str(tmp_path))
    store = Catalog()
    store.init()
    first, second = asyncio.run(Demo().page(""))[0][:2]
    store.store([first, second], "old")
    store.store([first], "new")
    assert store.get(second["ticker"]) == second
    rows, total = store.page("daily high", "", 1, 0)
    assert total == 1
    assert rows == [second]
    store.finish("new")
    assert store.get(second["ticker"]) is None
    assert store.summary() == (1, ["Economics"])


def test_credentials_are_encrypted_and_never_returned(tmp_path, monkeypatch):
    from backend.credentials import key_path, source_key

    monkeypatch.setenv("MARKETEDGE_DATA_DIR", str(tmp_path))
    monkeypatch.delenv("FRED_API_KEY", raising=False)
    monkeypatch.setattr(main, "DEMO", False)
    client = TestClient(main.app, base_url="https://marketedge.test")
    path = "/api/source-credentials/fred"
    headers = {"Origin": "https://marketedge.test", "Sec-Fetch-Site": "same-origin"}
    secret = "fakeKey12345"
    assert client.put(path, json={"key": secret}).status_code == 403
    response = client.put(path, headers=headers, json={"key": secret})
    assert response.json() == {"status": "saved"}
    assert client.get("/api/source-credentials").json()["fred"] == "saved"
    assert secret.encode() not in key_path("fred").read_bytes()
    assert source_key("fred") == secret
    invalid = "x" * 300
    assert invalid not in client.put(path, headers=headers, json={"key": invalid}).text
    assert client.put(path, headers=headers, json={"key": None}).json() == {"status": "missing"}
