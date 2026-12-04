---
paths:
  - "src/dropnext/dss/handler/ShopifyWebhookHandlers.kt"
  - "src/dropnext/dss/handler/*Webhook*.kt"
  - "src/dropnext/dss/handler/mirrorWithinBudget.kt"
  - "src/dropnext/dss/workflow/**/*.kt"
  - "src/dropnext/dss/lib/shopify/webhook/**"
  - "test/dropnext/dss/handler/ShopifyWebhook*.kt"
---
# Rules for the inbound Shopify webhooks

Referenced from `CLAUDE.md` ("Where the subsystems are described").

## Inbound Shopify webhook flow
1. Shopify POSTs to `/webhooks/shopify` (`shopifyWebhookRoutes` → `ShopifyWebhookHandlers.handleShopifyWebhook`).
2. The raw body is verified against `X-Shopify-Hmac-Sha256` with the app secret
   (`ShopifyHmacVerifierService.verifyWebhook`, constant-time compare); a mismatch is a `401`.
3. The shop comes from `X-Shopify-Shop-Domain` (or the body; for `app/uninstalled` from the signed body's
   `myshopify_domain` alone, and for a compliance topic from its `shop_domain` alone, as the HMAC does not cover the header) and `ShopifyGraphqlServiceFactory.forShop` resolves its
   Admin token. No token (`ShopLookup.Missing`) → answered `200`, with the delivery's summary line at error level, so
   Shopify does not keep retrying a delivery we cannot act on. A token the monolith could not be asked for (`ShopLookup.Unavailable`: the
   cache is empty after a restart and the monolith does not answer) → `502`, because the shop may well have one and a
   `200` would lose the delivery.
4. Dispatch on `ShopifyWebhookTopic`, each case one workflow function:
   - `products/create`, `products/update`: `syncShopifyProductToMonolith` — `loadShopifyProduct` (`productById`
     page by page, at most `WEBHOOK_MAX_VARIANT_PAGES`, so a larger product is refused as truncated rather than
     outliving the webhook's budget), map with `mapProductForMonolith`, upsert the variants on the monolith
     (`upsertProductVariants`). The request is marked `product_variants_complete` unless the mapper dropped a
     variant, and then the monolith soft-deletes the product's variants it leaves out. Subscribed id-only
     (`id`, `admin_graphql_api_id`), like `orders/create`: the product is loaded anyway.
   - `products/delete`: `deleteShopifyProductFromMonolith` — the product id from the body (the only thing the
     body carries; the product can no longer be fetched), soft-delete its variants on the monolith
     (`deleteProductVariants`). Needs no Admin token, so it runs even for a shop without one.
   - `orders/create`: `syncShopifyOrderToMonolith` — `orderForDss`, `mapOrderForMonolith` (keyed by the id the webhook's gid carries;
     each line carries its product's id, so the monolith can hold a line for a variant it has not mirrored yet),
     `postCreateOrder` (a `409` from the monolith is `CreateOrderOutcome.AlreadyExisted`, a success).
   - `app/uninstalled`: `forwardAppUninstallToMonolith` confirms the uninstall with Shopify, then tells the monolith
     (`postStoreUninstall`), which disconnects the store. The HMAC signs the body alone, and every uninstall of a shop
     has the same body (and so the same signature), while `X-Shopify-Triggered-At` and `X-Shopify-Webhook-Id` are
     unsigned: a captured delivery re-sent with fresh headers would disconnect a store installed again since. So
     `ShopTokenStore.forgetAll` drops every token of the shop first, the factory then resolves the shop's current token
     from the monolith, and `shopIdentity()` probes Shopify with it. Only Shopify refusing it
     (`ShopifyError.TokenRejected`) or a monolith that holds no token lets the uninstall through. A token Shopify accepts
     is a stale or replayed delivery: skipped (`uninstall_not_confirmed`, a `200`, the summary line at warn), nothing
     forwarded. A token the monolith could not be asked for, or a probe that fails otherwise, is answered like any
     other mirror's failure (below). Once forwarded, `Mirrored` on any `200` of the monolith, `MonolithFailed`
     otherwise; the cache is emptied again when the forward returns, as a lookup that ran meanwhile may have cached the
     dead token, and the summary line carries `disconnected=`. Subscribed with `id` and `myshopify_domain` only: the
     payload is the shop, its owner's name, e-mail and phone included. The shop is the body's `myshopify_domain`, never
     the header's: a body without one is skipped (`no_shop_domain`). A missing `X-Shopify-Triggered-At` is replaced by
     the receipt time, with a warning. A missing `X-Shopify-Webhook-Id` is sent as `shopify_webhook_ref` `-`, as the
     contract requires a value, with an error line: Shopify always sends one, so a human should look.
   - `customers/data_request`, `customers/redact`, `shop/redact` (`ShopifyWebhookTopic.Compliance`, subscribed in the
     app's configuration only, so their `subscriptionTopic` is null and the registration neither registers nor deletes
     them): `forwardShopifyPrivacyRequestToMonolith` sends `POST /stores/privacy-requests` with Shopify's ids only
     (`shopifyPrivacyRequestFromWebhook` reads `shop_domain`, `shop_id`, the order list and `data_request.id`, never the
     customer's e-mail, phone or id). The shop is the signed body's, never `X-Shopify-Shop-Domain`; a header naming
     another shop is a warn line naming both. No Admin token is looked up. Every compliance delivery is recorded by the
     monolith or redelivered by Shopify: a body without a usable shop (`error=no_shop_domain`) or without what the
     contract needs (`error=unreadable_privacy_request`), a delivery without `X-Shopify-Webhook-Id`
     (`error=no_webhook_ref`, the ref that makes a redelivery idempotent) and any monolith answer but a `200`, a `400`
     included, are `WebhookMirrorOutcome.PrivacyRequestNotRecorded`: always a `502`, the line an error unless the
     monolith did not answer or answered a `5xx`.
   - Anything else: logged and acknowledged. That includes `orders/updated`, which the service no longer subscribes to
     but a shop registered before may still deliver until its subscriptions are registered again.
5. Every workflow answers a `WebhookMirrorOutcome`, and the handler chooses the status from it (`isTransient`): `200`
   when a redelivery could not go better (mirrored, nothing to mirror, no token, a token, a request or a query that is
   refused, a monolith `4xx` other than a refused key, such as a `409` or a `400`, which the line and the body name as
   `error=monolith_409`, a scope the install does not ask for (`AccessDenied.needsDeploy`), an answer that no longer
   decodes), `502` when Shopify or the monolith did not answer, throttled, answered a `5xx`, refused an access scope the grant lacks
   (`ShopifyError.AccessDenied`: the redelivery window covers the merchant re-authorizing the app), the monolith refused
   our key with a `401` or `403` (a key rotation that has not reached both sides; the redelivery window covers the
   redeploy), or the work outlived `WEBHOOK_MIRROR_BUDGET` (four seconds, inside Shopify's five; a monolith write already
   sent gets `WEBHOOK_WRITE_GRACE`, 0.7 s more, before it is canceled, so a commit that lands late is still a `200`),
   or every mirror slot was taken when the delivery arrived (`MAX_CONCURRENT_MIRRORS`: answered before any work, so
   a burst cannot queue up behind itself). Whether a Shopify failure
   is worth a retry is decided where it is recognized (`ShopifyError.isRetryable`, for a Graphql error from its
   `extensions.code`, since those arrive with HTTP `200`). Shopify redelivers a non-2xx, or
   no answer within five seconds, up to eight times in four hours with a growing interval, so that is the retry;
   the monolith's idempotent handling makes it safe. After repeated failures within 24 hours Shopify removes the
   subscription, which `/stores/shopify-status` then reports as `missing`
   ([Shopify: troubleshoot webhooks](https://shopify.dev/docs/apps/build/webhooks/troubleshooting-webhooks)).
6. Every verified delivery ends in one `WebhookDeliveryReport`: the `Webhook done …` summary line (info for a
   mirrored delivery and for a skip that is the normal shape of things, error for a skip that repeats until someone
   acts, such as a shop without a token, warn for a transient failure, error for a permanent one, for a missing
   access scope, whose line adds `requiredScopes=`, and for a monolith that refuses our key, `error=monolith_401` or
   `error=monolith_403`) with the webhook
   ref, the delivery lag and a countable `reason=` or `error=` label, and the `200` body that says the same, which
   Shopify stores with the delivery in the Partner Dashboard. It is the one line a delivery leaves in the log, but
   for the report below.
7. A mirror that ends in `ShopifyError.TokenRejected` or `ShopifyError.AccessDenied` is reported to the monolith
   (`reportShopifyAccessProblem`, see "Shopify access problems") through the webhook monolith service, after the
   mirror and inside what is left of `WEBHOOK_MIRROR_BUDGET`; with nothing left it is skipped and logged
   (`reason=budget_exhausted`). The report never changes the status Shopify is answered.

Deduplication of Shopify's at-least-once delivery is **not implemented**: the service runs as a single instance and
relies on the monolith's idempotent handling.

## Shopify access problems
A token Shopify refuses (`ShopifyError.TokenRejected`) or a grant that lacks a scope (`ShopifyError.AccessDenied`) needs
the merchant, so the DSS tells the monolith the moment it sees one: `reportShopifyAccessProblem` (`workflow/`) sends
`POST /stores/shopify-access-problems` (`ShopifyAccessProblemRequest`: the kind, the handles Shopify named, the operation
it was seen during and when, and `token_fingerprint`, which names the token Shopify refused) and ignores every other
failure. The fingerprint is the first 16 lowercase hex characters of the token's SHA-256 (`shopifyTokenFingerprint` in
`lib/crypto/`), carried on `ShopifyError.TokenRejected` and `AccessDenied` by the service that held the token. The monolith
computes the same of the token it holds and drops a report about a token a reinstall has since replaced, whatever
either clock says. A scope the install does not ask for is not reported
either (`AccessDenied.needsDeploy`): no reconnect grants it, so the line is an error naming the scopes
(`reason=scope_not_requested`), for whoever deploys. It is called after an `orders/create` or product webhook's
mirror; from `sync-shipments-with-fulfillments`, `tracking-update`, `products/catalog` and `products/fetch` before
their `401` or `403` (and from a fetch that answered some products, for what stopped it); from the store status when
its access scopes query finds the token refused, or its scan is refused; and from the webhook registration when its
scan is refused. Each call is bounded by what its caller has left (the webhook's budget; the shipments sync's, the
catalog walk's or the fetch's, at most `ACCESS_PROBLEM_REPORT_BUDGET`, five seconds; or those five seconds), and a
report that finds no time left is a `warn` with `reason=budget_exhausted`. The report never changes an answer: a failure goes through
`logMonolithFailure` (a `404` for a store the monolith does not know is a warn), and the monolith's own `401`/`403` and
its next check carry the same fact. The install's side is `persistTokenToMonolith`, which sends the granted and missing
scope lists with the token, from which the monolith clears or sets the store's need for re-authorization.
