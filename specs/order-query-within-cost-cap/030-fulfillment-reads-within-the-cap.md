# 030 — The fulfillment reads within the cap

Status: draft, awaiting human approval.
Depends on: 010.
Parallel with: 020.


## What changes

The shipment sync and the tracking update read different parts of the order, and each gets a query shaped for it.

- **Tracking update.** It needs only the order's fulfillments with their status and tracking numbers.
  A new `GetOrderFulfillments.graphql` and `ShopifyGraphqlService.orderFulfillments(orderGid)` answer exactly that.
  `syncShopifyTrackingEvent` calls it.
- **Shipment sync.** It needs the open fulfillment-order lines and the fulfillments.
  `GetOrderForDss` keeps the order, its fulfillments and `fulfillmentOrders` with `pageInfo`, but loses the nested
  `lineItems` connection. A new `GetFulfillmentOrderLineItems.graphql` pages one fulfillment order's lines
  (`fulfillmentOrder(id) { lineItems(first: $first, after: $after) }`). A workflow function, beside the existing
  `loadShopifyProduct` that pages a product's variants, assembles the snapshot the matcher reads.
- The matcher (`domain/fulfillment/`) reads one snapshot type. Either it takes an assembled snapshot of our own instead
  of the generated `Order`, or the loader assembles a generated-shaped value. Which to prefer is an open question below.


## Behavioral contract

- Every query's requested cost is under `QUERY_COST_WARNING_THRESHOLD`, as 010's check proves.
- The shipment sync and the tracking update answer what they answer today for every order the current query could load.
- They no longer fail for an order with more than 100 lines on one fulfillment order. An order with more than 50
  fulfillment orders still fails as `Truncated`, unless the open question below decides to page those as well.
- The loads of one sync stay inside `SHIPMENT_SYNC_BUDGET`. Each extra page is one more call the budget must allow for,
  so `ShipmentSyncBudget` is asked before each page, as it is before each mutation.
- A page that fails fails the load: the matcher never runs on a partial order, which today's "the whole order or
  nothing" rule (`truncatedConnectionOrNull`) requires.


## Edge cases

- A fulfillment order whose lines change between two pages (the merchant edits the order mid-sync): the next sync
  reloads and the plan is recalculated; the monolith retries.
- Throttling between pages: a `THROTTLED` page is retryable, and `ShopifyReadPacer` already paces runs of reads.
  Whether the sync uses it is part of the design below.
- A closed fulfillment order: it is still listed, and its lines show `remainingQuantity = 0`, as today.


## Reuse inventory

- `loadShopifyProduct` (`workflow/`) is the existing pattern for paging a nested connection to completion.
- `ShopifyReadPacer` for pacing and retrying reads.
- `ShipmentSyncBudget` for the time budget.
- `openFulfillmentLines`, `matchShipmentToFulfillmentOrders`, `planCancels` and `liveFulfillmentsWithTrackingNumber`
  (`domain/fulfillment/`) as the readers that must keep their behavior.
- `FulfillmentOrderFixtures.kt` and `OrderFixtures.kt`.


## Open questions

- **The snapshot type.** Should the domain take our own `OrderSnapshot` (fulfillment orders, lines, fulfillments) instead
  of the generated `Order`? That is more code now, but it frees `domain/fulfillment/` from the generated types and from
  every future split of the query. The recommendation is yes.
- **Page the fulfillment orders too?** 50 fulfillment orders per order is generous for a dropshipping store. Paging them
  as well costs little once the line pages exist.
- **Load `assignedLocation { location { id } }` now?** It is what the multi-location fix needs, and it adds one object
  per fulfillment order.
