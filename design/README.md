# MarketEdge design studies

Open [the interactive prototype](index.html) in a browser. It uses illustrative data and can run directly from the downloaded HTML.

![Three MarketEdge design directions compared](comparison.png)

- **Signal Brief** starts with the verdict, model estimate, break-even threshold, and a visual sensitivity range.
- **Event Desk** starts with categories and grouped outcomes. Tap Weather, Economy, or Sports to change the event list.
- **Scenario Lab** starts with a position-size slider and shows how cash changes in both settlement outcomes.

The prototype is for design review. The native app is in [android](../android), with the separate web backend in [backend](../backend). The mockups use rounded illustrative prices and a flat estimated fee per contract. The native calculator walks the visible order book and applies the estimated fee by fill level.

For review, compare which direction makes it easiest to answer three questions: What is the contract? Why is there an edge? What happens to my cash if I am wrong?
