"""Rule-bound, as-of forecasts. All target values are in settlement units."""
import hashlib
from datetime import date, datetime, timedelta
from decimal import Decimal, ROUND_HALF_UP
from math import cos, sin, tau, isfinite, log, exp
from statistics import fmean, pstdev
import json
import os
from pathlib import Path
from functools import lru_cache

from .intelligence import IndependentData, SOURCES, estimate, rules_hash
from .markets import now, parse_time

# Optional covariates are supplied as point-in-time observations, never future realized inputs.
FEATURES = {
    "tsa": ("weekday", "holiday", "school_break", "cancellations", "disruptions", "year_growth"),
    "gas": ("aaa", "wholesale", "wti", "brent", "utilization", "stocks", "regional_change"),
    "cpi": ("nowcast", "energy", "shelter", "vehicles", "food", "core_goods", "services", "base"),
    "claims": ("seasonal", "holiday", "layoffs"),
    "inventories": ("production", "imports", "exports", "refinery_runs"),
    "fed": ("inflation", "employment", "activity", "communication"),
    "payrolls": ("claims", "openings", "surveys", "adp"),
    "retail": ("cards", "autos", "fuel", "sentiment"),
    "sports": ("team_rating_gap", "home", "rest_gap", "injuries", "player_rating_gap"),
    "box_office": ("presales", "theaters", "genre_average", "daily_gross", "release_day"),
    "index": ("return_1d", "return_5d", "volatility", "futures_return"),
    "weather": ("gfs", "ecmwf", "hrrr", "nws", "cloud", "wind", "dewpoint"),
}
CLIENTS = {key: IndependentData(key) for key in ("tsa", "fred", "bls", "eia")}


def config():
    path = os.getenv("MARKETEDGE_MODELS_FILE")
    if not path:
        return {}
    try:
        data = json.loads(Path(path).read_text())
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def number(value):
    x = float(value)
    if not isfinite(x) or abs(x) > 1e15:
        raise ValueError("Non-finite or out-of-range model input")
    return x


def timestamp(value):
    result = parse_time(value)
    if result is None:
        raise ValueError("Offset timestamp required")
    return result


def ridge(rows, current):
    """Small standardized ridge regression, solved by cyclic coordinate descent."""
    x, y = zip(*rows)
    columns = list(zip(*x))
    means = [fmean(c) for c in columns]
    scales = [pstdev(c) or 1 for c in columns]
    z = [[(v-m)/s for v in col] for col, m, s in zip(columns, means, scales)]
    bias = fmean(y)
    residual = [v-bias for v in y]
    weights = [0.] * len(z)
    for _ in range(12):
        for i, col in enumerate(z):
            norm = sum(t*t for t in col)
            shift = (sum(t*r for t, r in zip(col, residual))-4*weights[i])/(norm+4)
            weights[i] += shift
            residual = [r-shift*t for r, t in zip(residual, col)]
    return bias + sum(w*(v-m)/s for w, v, m, s in zip(weights, current, means, scales))


@lru_cache(maxsize=32)
def walk(samples, current):
    """Each row is (prediction time, release time, inputs, outcome)."""
    errors = []
    past = []
    for cutoff, reported, features, actual in samples:
        training = [(x, y) for _, release, x, y in past if release <= cutoff][-156:]
        if len(training) >= 24:
            errors.append(actual-ridge(training, features))
        past.append((cutoff, reported, features, actual))
    if len(errors) < 30:
        raise ValueError("Insufficient walk-forward errors")
    center = ridge([(x, y) for _, _, x, y in past[-156:]], current)
    return center, tuple(errors[-156:])


def panel(spec, at):
    keys = [key for key in FEATURES[spec["model"]] if key in spec["current"]]
    if not keys:
        raise ValueError("Missing model covariates")

    def vector(row):
        return tuple(number(row[key]) for key in keys)

    rows = []
    for item in spec["history"]:
        cutoff, release = timestamp(item["as_of"]), timestamp(item["released_at"])
        if not cutoff < release <= at or (rows and cutoff <= rows[-1][0]):
            raise ValueError("History must be ordered and known as of forecast time")
        rows.append((cutoff, release, vector(item), number(item["actual"])))
    center, errors = walk(tuple(rows[-320:]), vector(spec["current"]))
    values = [center+e for e in errors]
    if spec["model"] == "sports" and all(y in (0, 1) for _, _, _, y in rows):
        # A continuous residual distribution is inappropriate for binary wins.
        raise ValueError("Use signed scoring margin as the sports target")
    if spec["model"] == "weather" and "observed_extreme" in spec:
        clamp = {"high": max, "low": min}[spec["extreme"]]
        values = [clamp(v, number(spec["observed_extreme"])) for v in values]
    if spec["model"] == "fed":
        choices = [number(v) for v in spec["rate_choices"]]
        values = [min(choices, key=lambda k: abs(k-v)) for v in values]
    return values, {k: spec["current"][k] for k in keys}


def parse_series(source, data):
    if source == "tsa":
        pairs = []
        for row in data["rows"]:
            try:
                day = datetime.strptime(row[0].strip(), "%m/%d/%Y").date()
                count = number(row[1].replace(",", ""))
                if count > 0:
                    pairs.append((day, count))
            except (IndexError, ValueError):
                continue
    elif source == "bls":
        pairs = [(date(int(r["year"]), int(r["period"][1:]), 1), number(r["value"]))
                 for r in data[0]["data"] if r["period"].startswith("M") and r["period"] != "M13"]
    else:
        pairs = [(date.fromisoformat(r.get("date") or r["period"]), number(r["value"]))
                 for r in data if r.get("value") not in (None, ".")]
    if len(dict(pairs)) != len(pairs):
        raise ValueError("Duplicate observations")
    return sorted(pairs)


def tsa(values, end, length):
    if not 1 <= length <= 7:
        raise ValueError("Bad aggregation period")
    left = (end-values[-1][0]).days
    if not 1 <= left <= 7:
        raise ValueError("Missing baseline or period already reported")
    series = dict(values)

    def predict(day):
        # Forecast each missing weekday from its four prior peers and trailing trend.
        trend = fmean(series[day-timedelta(days=i)] for i in range(7)) / fmean(
            series[day-timedelta(days=i)] for i in range(28))
        fixed = sum(series[day-timedelta(days=i)] for i in range(max(0, length-left)))
        missing = sum(fmean(series[day+timedelta(days=i-7*j)] for j in range(1, 5))
                      for i in range(max(1, left-length+1), left+1))
        return (fixed+missing*trend)/length

    center = predict(values[-1][0])
    errors = []
    for d, _ in values[:-left]:
        if d.weekday() != values[-1][0].weekday():
            continue
        try:
            actual = fmean(series[d+timedelta(days=left-i)] for i in range(length))
            errors.append(actual-predict(d))
        except KeyError:
            continue
    return [center+e for e in errors]


def univariate(spec, values):
    model = spec["model"]
    end = date.fromisoformat(spec["target_date"])
    if values[-1][0].isoformat() != spec["latest_date"] or end <= values[-1][0]:
        raise ValueError("Unexpected observation vintage")
    if model == "tsa":
        return tsa(values, end, int(spec["days"]))
    steps = int(spec.get("steps", 1))
    if not 1 <= steps <= 7:
        raise ValueError("Invalid horizon")
    y = [v for _, v in values]
    transform = spec["transform"]
    if transform in ("yoy", "mom", "change"):
        lag = 12 if transform == "yoy" else 1
        y = [v-old if transform == "change" else 100*(v/old-1) for v, old in zip(y[lag:], y)]
        values = values[lag:]
    elif transform != "level":
        raise ValueError("Unknown transform")
    if model == "index":
        returns = [log(b/a) for a, b in zip(y, y[steps:])]
        vol = pstdev(returns[-20:])
        return [y[-1]*exp(v*vol/(pstdev(returns[i-20:i]) or 1))
                for i, v in enumerate(returns) if i >= 20]
    def features(i):
        angle = tau*values[i][0].timetuple().tm_yday/365.25
        return (y[i], y[i]-y[i-1], fmean(y[i-3:i+1]), fmean(y[i-11:i+1]), sin(angle), cos(angle))
    samples = tuple((values[i][0], values[i+steps][0], features(i), y[i+steps])
                    for i in range(11, len(y)-steps))
    center, errors = walk(samples, features(len(y)-1))
    return [center+e for e in errors]


def distribution(values, spec):
    unit = Decimal(1).scaleb(-int(spec["decimals"]))
    threshold = Decimal(str(spec["threshold"]))
    counts = {}
    outcomes = []
    for sample in values:
        value = Decimal(str(number(sample))).quantize(unit, rounding=ROUND_HALF_UP)
        counts[str(value)] = counts.get(str(value), 0)+1
        compare = spec["comparator"]
        if compare == "between":
            upper = Decimal(str(spec["upper"]))
            if upper <= threshold:
                raise ValueError("Invalid bracket")
            yes = threshold <= value <= upper
        else:
            yes = {"gt": value > threshold, "gte": value >= threshold, "eq": value == threshold,
                   "lt": value < threshold, "lte": value <= threshold}[compare]
        outcomes.append(yes)
    return outcomes, {k: v/len(values) for k, v in sorted(counts.items(), key=lambda t: Decimal(t[0]))}


async def predict(row, spec):
    import asyncio
    model = spec["model"]
    at = now()
    release = timestamp(spec["release_at"])
    expires = min(release, timestamp(spec["expires_at"]))
    if (model not in FEATURES or not row["rules_primary"].strip() or spec["rules_hash"] != rules_hash(row)
            or not at < expires or not spec["units"] or not spec["settlement_source"]
            or not 0 <= int(spec["decimals"]) <= 6):
        raise ValueError("Invalid binding or release time")
    source = spec["source"]
    if source == "panel":
        observed = timestamp(spec["observed_at"])
        values, inputs = await asyncio.to_thread(panel, spec, observed)
        url = spec["url"]
        if not url.startswith("https://"):
            raise ValueError("Expected HTTPS provenance")
    else:
        if model not in ("tsa", "gas", "cpi", "claims", "inventories", "payrolls", "retail", "index"):
            raise ValueError("Model requires point-in-time inputs")
        if (source == "tsa") != (model == "tsa"):
            raise ValueError("Mismatched TSA data")
        archive = os.getenv("MARKETEDGE_TSA_FILE") if source == "tsa" else None
        if archive:
            data = json.loads(Path(archive).read_text())
            stamp = data["observed_at"]
        else:
            data, stamp = await CLIENTS[source].retrieve(series_id=spec.get("series_id", "default"),
                                                         fuel=spec.get("fuel", "gasoline"), limit=550)
        observed = timestamp(stamp)
        series = parse_series(source, data)
        if model == "tsa" and spec["latest_date"] == "reported":
            if (at.date()-series[-1][0]).days not in range(4):
                raise ValueError("Unexpected TSA publication lag")
            spec = spec | {"latest_date": str(series[-1][0])}
        values = await asyncio.to_thread(univariate, spec, series)
        inputs = {"latest": series[-1][1], "date": spec["latest_date"], "series": spec.get("series_id", source)}
        url = SOURCES[source].url
    expiry = min(expires, observed+timedelta(hours=min(24, number(spec.get("ttl_hours", 6)))))
    if not observed <= now() < expiry or len(values) < 30:
        raise ValueError("Stale data or insufficient residuals")
    outcomes, mass = distribution(values, spec)
    result = estimate(outcomes, {
        "model": model+"-"+source+"-v1", "source": source, "url": url, "inputs": inputs,
        "distribution": mass, "units": spec["units"], "release_at": release.isoformat(),
        "observed_at": observed.isoformat(), "expires_at": expiry.isoformat(),
        "minimum_samples": 30 if model in ("fed", "cpi", "payrolls", "retail", "tsa") else 100,
        "methodology": f"{model} • walk-forward scenarios rounded to {spec['units']} before settlement.",
        "supporting": [f"Settlement source: {spec['settlement_source']}", f"Inputs: {inputs}"],
        "opposing": ["Historical errors may be correlated. Revisions, unexpected news or source differences can invalidate this estimate."],
    })
    if "basis_stress" in spec:
        for sign in (-1, 1):
            shifted, _ = distribution([x+sign*number(spec["basis_stress"]) for x in values], spec)
            lo, hi = estimate(shifted, {})["interval"]
            result["interval"] = [min(lo, result["interval"][0]), max(hi, result["interval"][1])]
        result["opposing"].append("Weekly EIA prices proxy AAA. Bounds include a ±6 cent basis stress, not an empirically guaranteed bound.")
    result["inputs_digest"] = hashlib.sha256(json.dumps(
        spec if source == "panel" else [spec, data], sort_keys=True).encode()).hexdigest()
    if model == "fed" and "futures_yes" in spec:
        ref = number(spec["futures_yes"])
        if not 0 <= ref <= 1:
            raise ValueError("Invalid futures estimate")
        result["futures_yes"] = ref
        result["supporting"].append(f"Separate futures benchmark {ref:.1%}. Model gap {result['probability']-ref:+.1%}.")
    return result


AUTO = ("KXJOBLESSCLAIMS-", "KXTSAD-", "KXTSAW-", "KXAAAGASW-")


def automatic(row):
    """Only exact, unit-tested templates. A changed qualifier invalidates the match."""
    import re
    from .credentials import source_key

    series = row["ticker"].split("-")[0]
    text = row["rules_primary"]
    secondary = row["rules_secondary"].strip()
    if (secondary and series not in ("KXTSAW", "KXTSAD")) or not row["event_ticker"].startswith(series+"-"):
        raise ValueError("Ambiguous rules")
    base = dict(rules_hash=rules_hash(row), expires_at=row["close_time"], release_at=row["close_time"],
                decimals=0, transform="level", comparator="gte")
    if series == "KXJOBLESSCLAIMS":
        match = re.fullmatch(r"If there are at least ([\d,]+) seasonally adjusted initial jobless claims for the week ending (\w+ \d+, \d{4}), then the market resolves to Yes\.", text)
        if not match:
            raise ValueError("Unknown claims terms")
        target = datetime.strptime(match[2], "%b %d, %Y").date()
        return base | dict(model="claims", source="fred", series_id="ICSA", units="claims",
                           settlement_source="US initial claims", threshold=int(match[1].replace(",", "")),
                           target_date=str(target), latest_date=str(target-timedelta(days=7)))
    if series == "KXAAAGASW":
        match = re.fullmatch(r"If average regular gas prices for United States are strictly greater than \$(\d+\.\d+) on (\w+ \d+, \d{4}) according to AAA, then the market resolves to Yes\.", text)
        if not match:
            raise ValueError("Unknown AAA terms")
        target = datetime.strptime(match[2], "%b %d, %Y").date()
        if target.weekday() != 0:
            raise ValueError("Requires Monday weekly comparison")
        return base | dict(model="gas", source="eia" if source_key("eia") else "fred", series_id="GASREGW",
                           units="USD per gallon", settlement_source="AAA", comparator="gt", decimals=3,
                           threshold=match[1], target_date=str(target), latest_date=str(target-timedelta(days=7)),
                           basis_stress=.06)
    if series == "KXTSAD":
        match = re.fullmatch(r"If the first published number of nationwide TSA passenger screenings on (\w+ \d+, \d{4}) is at least ([\d,]+) passengers, then the market resolves to Yes\.", text)
        if not match:
            raise ValueError("Unknown TSA terms")
        day, threshold, days = match[1], int(match[2].replace(",", "")), 1
    elif series == "KXTSAW":
        match = re.fullmatch(r"If weekly average TSA airport screenings are above (\d+(?:\.\d+)?) million for the week ending (\w+ \d+, \d{4}), according to the TSA, then the market resolves to Yes\.", text)
        if not match:
            raise ValueError("Unknown weekly TSA terms")
        day, threshold, days = match[2], int(Decimal(match[1])*1000000), 7
        base.update(comparator="gt", decimals=6)
    else:
        raise ValueError("Unrecognized series")
    # Pin the reviewed Dec 18 2026 publication/expiry qualifiers. Only the target date varies.
    if secondary:
        approved = {"KXTSAW": "a7c5cb0140156156f9a3fd33e393b1e2b8ac0ace18b4536138f85ece8bd09c16",
                    "KXTSAD": "51d7085958bdb7cc33300de050135484e5d4e48381bc0aa6061b5aa19ac7e577"}
        if hashlib.sha256(secondary.replace(day, "{date}").encode()).hexdigest() != approved[series]:
            raise ValueError("Unreviewed TSA publication terms")
    target = datetime.strptime(day, "%B %d, %Y").date()
    return base | dict(model="tsa", source="tsa", units="passengers", settlement_source="TSA",
                       threshold=threshold, days=days, target_date=str(target), latest_date="reported")
