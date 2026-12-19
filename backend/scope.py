"""One admission rule for discovery, research, recommendations and paper entry."""
import re
from datetime import timedelta
from .markets import now, parse_time

COINS = re.compile(r'\b(?:crypt\w*|bitcoin|ethereum|ether|solana|dogecoin|stablecoins?|altcoins?|'
                   r'blockchain|memecoins?|btc|eth|xrp|bnb|usdc|usdt|litecoin|cardano|doge|defi|'
                   r'polkadot|shiba inu|digital assets?|token price)\b', re.I)
SERIES = re.compile(r'^(?:KX)?(?:BTC|ETH|SOL(?!AR)|XRP|DOGE|SHIB|BNB|ADA|LTC|AVAX|HYPE|SUI|LINK|'
                    r'CRYPTO|USDC|USDT|TRUMPPRICE|DOGECOIN|BITCOIN|MATIC|DOTPRICE)', re.I)


def crypto(row):
    return bool(COINS.search(" ".join(str(row.get(k, "")) for k in
                                     ("title", "category", "event_title", "rules_primary", "rules_secondary")))
                or any(SERIES.match(row.get(k) or "") for k in ("ticker", "event_ticker", "series_ticker")))


def allowed(row, days=7, at=None):
    at = at or now()
    close = parse_time(row.get("close_time"))
    return bool(close and at < close <= at + timedelta(days=min(days, 7))
                and row.get("status") in ("active", "open") and row.get("market_type") == "binary"
                and not crypto(row))
