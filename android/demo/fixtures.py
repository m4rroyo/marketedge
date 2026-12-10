"""Generate Android's bundled market fixtures from the server's demo provider."""
import asyncio
import json

from backend.intelligence import DEFAULTS, SOURCES, signal
from backend.markets import Demo


async def build():
    demo = Demo()
    markets, _ = await demo.page("")
    for market in markets:
        ticker = market["ticker"]
        market.update(signal=signal(market, DEFAULTS, None), book=await demo.book(ticker),
                      event=await demo.event(ticker), history=await demo.history(market), demo=True)
    return {"markets": markets, "settings": DEFAULTS, "sources": {
        key: vars(source) for key, source in SOURCES.items()
    }}


print("window.marketedgeFixtures = " + json.dumps(asyncio.run(build())) + ";")
