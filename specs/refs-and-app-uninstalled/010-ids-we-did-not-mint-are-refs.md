# 010 — An id we did not mint is a ref

Status: draft
Author: cies (with Claude)
Date: 2026-11-13
Depends on: the monolith's `specs/add-whop-as-a-sales-channel/120-ids-we-did-not-mint-are-refs.md`, which renames the
contract's keys; this is that spec's DSS part.
Followed by: [020](020-app-uninstalled-disconnects-the-store.md).
Repos: the DSS. Built in the same session as the monolith's part, and deployed with it at once, with downtime: no
compatibility with a monolith that still sends or expects the old keys.


## Problem

Almost every identifier the DSS handles is someone else's: it has no database, so it mints none. Two systems' ids meet
in it, the monolith's (`store_id`) and Shopify's (everything else), and their names do not tell them apart.
The contract's `product_variant_id` is Shopify's variant id here and DropNext's key in the monolith's tables; its
`product_id`, `fulfillment_id` and `shopify_order_id` sit beside `store_id` with the same suffix.

The workspace adopts one rule for both repos (the monolith's spec 120 states it in full):

- an `_id` (Kotlin: `Id`) is minted by DropNext, the monolith counting as "us" here;
- a `_ref` (Kotlin: `Ref`) is minted by another system: Shopify, here.

It names identifiers: Kotlin types, properties, parameters and functions, the contract's keys, and the `key=` details
of log lines. Prose keeps the natural words, and Shopify's own names stay Shopify's: its Graphql types and queries
(generated from its schema), its webhook headers (`X-Shopify-Webhook-Id`) and payload keys, and OAuth's parameter
names (`client_id`).


## What changes

- **Value classes** (`domain/ShopifyIds.kt`): `ShopifyOrderId`, `ShopifyShopId`, `ShopifyProductId`,
  `ShopifyVariantId`, `ShopifyFulfillmentId` and `ShopifyFulfillmentEventId` become `…Ref`. `StoreId` stays.
- **The contract's copy** (`src/resources/monolith-dss-openapi.json`) is replaced by the monolith's newly rendered
  document (`./gradlew renderDssOpenApi` there); `openApiGenerate` regenerates `dropnext.dss.contract` from it. The
  keys that change, in both directions and in the `webhooks` the monolith sends:

  | From | To |
  |---|---|
  | `shopify_shop_id` | `shopify_shop_ref` |
  | `shopify_order_id` | `shopify_order_ref` |
  | `shopify_line_item_id` | `shopify_line_item_ref` |
  | `shopify_product_id`, `shopify_product_ids` | `shopify_product_ref`, `shopify_product_refs` |
  | `product_id` (Shopify's product) | `shopify_product_ref` |
  | `product_variant_id`, `product_variant_ids` (Shopify's variant) | `shopify_variant_ref`, `shopify_variant_refs` |
  | `fulfillment_id`, `fulfillment_event_id` | `shopify_fulfillment_ref`, `shopify_fulfillment_event_ref` |
  | `missing_product_ids`, `unfetched_product_ids` | `missing_shopify_product_refs`, `unfetched_shopify_product_refs` |

  `store_id` and `trace_id` stay. `checkMonolithContractCopy` then reports the copy equal to the monolith's document.
- **The code that builds and reads the generated DTOs** (the mappers, `HttpMonolithService`, the workflows) follows
  the generated property names, and its own names follow the types: `productIdFromProductWebhook` becomes
  `productRefFromProductWebhook`, `MonolithService.deleteProductVariants(shopifySubdomain, productRef)`, and so on.
  `graphqlResourceIdFromShopifyWebhook` becomes `graphqlResourceRefFromShopifyWebhook`: a Graphql global id
  (`gid://shopify/Product/…`) is Shopify's too.
- **Log lines**: the details `product_id=`, `variant_id=` and `webhook_id=` become `product_ref=`, `variant_ref=` and
  `webhook_ref=`; `store_id=` and `monolith_trace_id=` stay. `WebhookDeliveryReport.webhookId` becomes `webhookRef`,
  and so does the key of the delivery's answer body that carries it.
- **The fakes and the tests** (`FakeMonolithService`, the fixtures, `HttpMonolithServiceTest`'s wire cases) follow the
  new names and keys.
- **Docs**: `CLAUDE.md` ("Naming", one line pointing at the check), `.claude/rules/monolith-api.md` and
  `.claude/rules/webhooks.md` where they name an identifier.


## Enforcement

`test/dropnext/dss/ArchitectureTest.kt` gains two rules, each with a line in its index:

- a value class whose name starts with `Shopify` and names an identifier ends in `Ref`, never in `Id`
  (`ShopifyAdminToken` and `ShopifyAppSecret` are secrets, not identifiers: the rule matches the `Id`/`Ref` suffix);
- every property key of the contract's copy that ends in `_id` or `_ids` is on a short list of DropNext's ids
  (`store_id`, `trace_id`, and any the monolith adds), so a Shopify id the monolith's document names `…_id` fails here
  as well as there.

The monolith's spec 120 has the same rules for its side, and a schema audit for its columns.


## Behavioral contract

1. No behavior changes: every webhook, install, check and monolith call does what it did, under the new names.
2. No Kotlin identifier, contract key or log key of the DSS names a Shopify id `…Id`/`…_id`.
3. The architecture rules fail on a new `Shopify…Id` value class and on a contract key `…_id` that is not DropNext's.


## Edge cases

- **The OAuth install** reads and sends `client_id`, `shop` and Shopify's other parameter names as OAuth and Shopify
  define them: untouched.
- **Shopify's webhook headers and payloads** keep their keys; the code that reads `X-Shopify-Webhook-Id` maps it onto a
  `…Ref` name.
- **The monolith's job messages** are no concern of the DSS: none of them reaches it.


## Reuse inventory

- `./gradlew openApiGenerate generateOutBoundMonolithPaths` and `checkMonolithContractCopy`.
- `ArchitectureTest`'s existing Konsist scope and its text-reading rules as the model of the two new ones.


## Tests

- The full suite passes with no assertion changed but the names and keys in it.
- `ArchitectureTest`'s two rules, each with a fixture case that breaks it (a `ShopifyThingId`, a document key
  `shopify_thing_id`) in the style of its other rules.
- `HttpMonolithServiceTest`: the wire cases send and read the new keys.
- `checkMonolithContractCopy` passes against the monolith's rendered document.


## Implementation appendix

- **Contract copy** replaced by the monolith's rendered document; the generated DTOs follow its keys
  (`VariantIdsResponse` is now `VariantRefsResponse` there too).
- **Value classes**: `ShopifyOrderRef`, `ShopifyShopRef`, `ShopifyProductRef`, `ShopifyVariantRef`,
  `ShopifyFulfillmentRef`, `ShopifyFulfillmentEventRef` (plus `ShopifyWebhookRef` for 020).
- **Our own names** that hold a Shopify id were renamed with them, beyond the value classes: `variantRef`, `orderRef`,
  `fulfillmentRef(s)`, `lineItemRef`, `shopRef`, `subscriptionRef` and the prefixed forms (`firstVariantRef`,
  `canceledFulfillmentRefs`, …). Shopify's generated Graphql names were left alone (`FulfillmentEventInput.fulfillmentId`,
  `FulfillmentOrderLineItemsInput.fulfillmentOrderId`, `deletedWebhookSubscriptionId`), and so were the quoted keys of
  Graphql variables in the tests.
- **`WebhookSkipReason.NO_RESOURCE_ID` became `NO_RESOURCE_REF`**, so the `reason=` label Shopify stores with a
  delivery reads `no_resource_ref` now. Not in the spec's list; it names a Shopify id, so the rule covers it.
- **Log keys**: `product_ref=`, `variant_ref=`, `webhook_ref=`; the camelCase details in the sync-shipments and
  tracking lines follow (`orderRef=`, `fulfillmentRef=`, `fulfillmentRefs=[…]`, `eventRef=`). The MDC key
  `webhook_id` became `webhook_ref` (`WEBHOOK_REF_MDC_KEY`): it is a Logflare field, so a saved Logflare query on
  `webhook_id` has to be updated by hand. The monolith has no such MDC key, so nothing is out of step.
- **Review fixes, later**: message detail keys are camelCase now (`productRef=`, `webhookRef=`, `tookMs=`, …), MDC
  keys stay snake_case, and the MDC key is `shopify_webhook_ref` (`SHOPIFY_WEBHOOK_REF_MDC_KEY`), the monolith's
  contract key for the value. A bare `id=` holding a gid is `orderGid=`, `productGid=` or `subscriptionGid=`. The last
  `Id` names went: `OrderLineItemOmission.UNPARSEABLE_VARIANT_REF` / `UNPARSEABLE_LINE_ITEM_REF` (log values
  `reason=…`, never sent to the monolith), `variantRefsOnOrder`, `productVariantRefsPage` and its operation
  `GetProductVariantRefsPage`, `WARM_UP_WEBHOOK_REF`, `ShortLine.shopifyVariantRef`, and locals and test names.
- **A real contract bug the rename surfaced**: the `DELETE /product-variants` query parameter is hand-written in
  `HttpMonolithService` (the generator only gives the path), and still said `product_id`. It now sends
  `shopify_product_ref`, and `HttpMonolithServiceTest` pins it. `checkMonolithContractCopy` compares documents, so it
  could not have caught this.
- **`ArchitectureTest`** gained the two rules, an index of them in the class KDoc, and one fixture test for both.
