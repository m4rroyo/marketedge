(() => {
  const fixtures = window.marketedgeFixtures;
  const originalFetch = window.fetch.bind(window);
  const get = (key, fallback) => JSON.parse(localStorage.getItem("marketedge." + key) ?? JSON.stringify(fallback));
  const set = (key, value) => localStorage.setItem("marketedge." + key, JSON.stringify(value));
  const reply = (data, status = 200) => new Response(JSON.stringify(data), {
    status, headers: {"Content-Type": "application/json"}
  });
  const reject = (detail, status) => reply({detail}, status);
  const portfolio = () => {
    const entries = get("entries", []);
    const cash = 1000 - entries.reduce((sum, entry) => sum + entry.cost, 0);
    return {
      bankroll: 1000, cash, entries, realized: 0,
      unrealized: entries.reduce((sum, entry) => sum + entry.pnl, 0),
      unpriced: 0, win_rate: null, brier: null, calibration_count: 0,
      drawdown: 0, curve: [{value: 1000}]
    };
  };
  function record(order) {
    const market = fixtures.markets.find(row => row.ticker === order.ticker);
    if (!market || !["yes", "no"].includes(order.side) || !Number.isInteger(order.quantity)
        || order.quantity < 1 || order.quantity > 10000) {
      return reject("Invalid fixture entry", 422);
    }
    const paper = portfolio();
    const existing = paper.entries.find(entry => entry.request_id === order.request_id);
    if (existing) return reply({id: existing.id});
    let remaining = order.quantity, premium = 0, fee = 0;
    for (const [bid, depth] of market.book.bids[order.side === "yes" ? "no" : "yes"]) {
      const price = Math.round((1 - bid) * 10000);
      const take = Math.min(remaining, Math.floor(depth));
      premium += price * take;
      fee += Math.ceil(7 * price * (10000 - price) * take / 100000000);
      remaining -= take;
      if (!remaining) break;
    }
    if (remaining) return reject("Insufficient fixture depth", 409);
    const cost = (premium + 100 * fee) / 10000;
    if (cost > order.max_cost || cost > paper.cash) return reject("Paper cost exceeds the limit or available cash", 409);
    const id = paper.entries.length + 1;
    const bid = market[order.side + "_bid"];
    set("entries", [...paper.entries, {...order, id, title: market.title, cost, fee: fee / 100,
      outcome: null, pnl: bid * order.quantity - cost, demo: true}]);
    return reply({id});
  }
  window.fetch = async (input, options = {}) => {
    const url = new URL(typeof input === "string" ? input : input.url, location.href);
    if (url.origin !== location.origin || !url.pathname.startsWith("/api/")) return originalFetch(input, options);
    const path = url.pathname.slice(4), params = url.searchParams, method = options.method ?? "GET";
    const saved = get("watch", []);
    if (path === "/markets") {
      const query = (params.get("q") ?? "").toLowerCase();
      const category = params.get("category");
      const view = params.get("view");
      const rows = fixtures.markets.filter(row => (!category || row.category === category)
        && (row.title + " " + row.ticker).toLowerCase().includes(query)
        && view !== "signals" && (view !== "watch" || saved.includes(row.ticker)))
        .sort((a, b) => b.volume - a.volume);
      const size = Number(params.get("limit") ?? 15), page = Number(params.get("page") ?? 1);
      return reply({rows: rows.slice((page - 1) * size, page * size), total: rows.length,
        market_count: fixtures.markets.length, categories: [...new Set(fixtures.markets.map(row => row.category))].sort(),
        complete: true, demo: true, updated_at: null, error: null});
    }
    if (path.startsWith("/markets/")) {
      const row = fixtures.markets.find(item => item.ticker === decodeURIComponent(path.slice(9)));
      return row ? reply(row) : reject("Fixture market unavailable", 404);
    }
    if (path === "/watchlist") return reply(saved);
    if (path.startsWith("/watchlist/") && method === "PUT") {
      const ticker = decodeURIComponent(path.slice(11));
      const next = params.get("enabled") === "true" ? [...new Set([...saved, ticker])] : saved.filter(item => item !== ticker);
      set("watch", next);
      return reply(next);
    }
    if (path === "/settings") {
      if (method === "PUT") set("settings", JSON.parse(options.body));
      return reply(get("settings", fixtures.settings));
    }
    if (path === "/paper") return reply(portfolio());
    if (path === "/paper/entries" && method === "POST") return record(JSON.parse(options.body));
    if (path === "/source-credentials") return reply({});
    if (path === "/sources") return reply(fixtures.sources);
    return reject("This endpoint needs a connected MarketEdge server", 404);
  };
})();
