# 020 — A lean order query for the ingest

Status: draft, awaiting human approval.
Depends on: 010 (its cost check covers the new operation).
Parallel with: 030.


## What changes

- **New operation** `src/resources/GetOrderForIngest.graphql`: the fields `mapOrderForMonolith` reads and nothing
  else, which are the order's id, name, email, creation time, total, `displayFulfillmentStatus`, shipping address and
  `lineItems(first: $lineItemsFirst)` with each line's id, quantity, names, unit price, `variant { legacyResourceId }`
  and `product { legacyResourceId }`. No fulfillment orders and no fulfillments.
- **New service method** `ShopifyGraphqlService.orderForIngest(orderGid): ShopifyResult<getorderforingest.Order>`,
  implemented in `HttpShopifyGraphqlService`. It refuses a truncated `lineItems` as `ShopifyError.Truncated`, as
  `orderForDss` does today. It gets a `FakeShopifyGraphqlService` result field and a wire-level test with a non-empty
  answer, as `.claude/rules/graphql.md` requires.
- `syncShopifyOrderToMonolith` calls `orderForIngest`.
- `mapOrderForMonolith` takes the new generated `Order`. The generated types live in a per-operation package, so the
  mapper's imports change and nothing else in it should.
- The fixtures `minimalOrder()` and friends build `GetOrderForDss` orders. The ingest tests need an ingest-order
  fixture of their own in `testutil/fixture/OrderFixtures.kt`, named after what it is, not a copy per test.


## Behavioral contract

- The ingest answers what it answers today for every order that fits the query: the same `CreateShopifyOrderRequest`,
  field for field.
- The ingest no longer fails when an order has more than 50 fulfillment orders or a fulfillment order has more than
  100 lines, since it no longer reads them.
- The requested cost is far under the warning threshold: about 2 + 100 × (1 + 3 objects) ≈ 400 by 010's rule.
  010's check pins the number.


## Edge cases

- An order deleted between the webhook and the query: `ShopifyError.NotFound`, as today.
- An order with more than 100 lines: `ShopifyError.Truncated("order.lineItems", …)`, as today.
  Paging it is out of scope.


## Reuse inventory

- `orderForDss` in `HttpShopifyGraphqlService` (the truncation check, the `NotFound`), `truncatedConnectionOrNull`
  (split so the ingest uses only the line-items branch).
- `ORDER_LINE_ITEMS_PAGE_SIZE`.
- `MapOrderForMonolithTest` and `SyncShopifyOrderToMonolithTest`: their assertions stay, and only the fixture type
  changes.
