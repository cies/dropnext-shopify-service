# Order query within Shopify's cost cap: problem and approach

Status: draft, awaiting human approval.
Repos: DSS only. The monolith contract does not change.


## Problem

`GetOrderForDss` is the one order query, and all four readers of an order run it:
the `orders/create` ingest (`syncShopifyOrderToMonolith`), the shipment sync (`determineShopifyMutations`,
`determineFulfillmentCancels`) and the tracking update (`syncShopifyTrackingEvent`).

It nests `fulfillmentOrders(first: 50)` around `lineItems(first: 100)`.
Shopify prices a connection at two points plus `first` times the cost of one node, and multiplies nested connections.
By that rule the fulfillment-order branch alone asks for about 50 × (2 + 100 × 2) ≈ 10,000 points.
The order's own `lineItems(first: 100)` adds about 500, and `fulfillments(first: 250)` may add more.
Shopify refuses any query whose *requested* cost is over 1,000 points (`SHOPIFY_QUERY_COST_CAP`) with
`MAX_COST_EXCEEDED`, before it runs, whatever the order actually holds.

If that is what happens, then:

- every `orders/create` is answered `200` with nothing mirrored, because `MAX_COST_EXCEEDED` is not retryable
  (`ShopifyError.GraphqlError.isRetryable`), so the orders are lost silently;
- every shipment sync and every tracking update fails permanently.

The estimate has not been checked against a real answer.
If production mirrors orders today, the estimate of Shopify's pricing is wrong, and 010 says so before anything is built.


## Approach

1. **010 — Measure.** Know the real requested cost of every operation, and keep knowing it:
   a captured answer per operation, and a check that fails the build when an operation's requested cost would pass the
   warning threshold.
2. **020 — A lean ingest query.** The ingest needs the order and its line items, nothing about fulfillment.
   The "Fulfillment orders" section of `CLAUDE.md` already says so; the query does not yet.
3. **030 — The fulfillment reads within the cap.** The tracking update needs only the fulfillments and their tracking
   numbers. The shipment sync needs the open fulfillment-order lines, which it pages instead of nesting.

020 and 030 are independent of each other and can be built in parallel once 010 is done.
Each leaves the service working: a reader moves to its new query in the same step that introduces it.


## Out of scope

- The multi-location fulfillment refusal (the matcher can plan one fulfillment across two locations).
  It needs the fulfillment order's `assignedLocation`, which 030's query should make room for, but deciding how a
  shipment that spans locations is handled is its own spec.
- Product query costs (`GetProductById` asks for about 650 points), which are under the cap.
