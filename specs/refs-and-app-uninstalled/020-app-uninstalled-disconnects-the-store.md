# 020 — `app/uninstalled` disconnects the store

Status: draft
Author: cies (with Claude)
Date: 2026-11-13
Depends on: [010](010-ids-we-did-not-mint-are-refs.md), and the monolith's
`specs/add-whop-as-a-sales-channel/140-disconnect-a-shopify-store-on-uninstall.md`, which adds the contract route and
says what the monolith does with an uninstall; this is that spec's DSS part.
Takes over the `app/uninstalled` part of
[`shopify-public-app-requirements/020`](../shopify-public-app-requirements/020-compliance-webhooks-and-app-uninstalled.md),
which keeps the compliance topics.
Repos: the DSS, after the monolith's part; deployed together, at once, with downtime.


## Problem

Shopify revokes the app's token when a merchant uninstalls it, and the DSS tells nobody. The DSS keeps the dead token
in its cache until a call answers `401`; the monolith keeps it in `shopify_stores` and keeps queuing work for the shop,
which reads like a broken install. Shopify's API Terms want a merchant's data deleted within 30 days of an uninstall,
custom apps included, and the monolith cannot start on that without knowing.


## Design

- **The topic**: `ShopifyWebhookTopic.AppUninstalled` (`app/uninstalled`, `WebhookSubscriptionTopic.APP_UNINSTALLED`),
  in `known`. `registerShopifyWebhooks` then subscribes it on every install and re-registration, and `/api/check` and
  the install page report a shop that lacks it, as they do for the other topics. Registering through the API answers
  open question 4 of the compliance spec for this topic.
- **The payload**: the shop object, with the owner's name, e-mail and phone. Its `includeFields` are `id` and
  `myshopify_domain`, so nothing else is delivered, verified or parsed.
- **The handler** (a branch of `ShopifyWebhookHandlers.mirror`) needs no Admin token, as there is none any more:
  1. `ShopTokenStore.forgetAll(shop)` drops every token the cache holds for the shop, before anything else, so no
     request of this task uses the revoked token again, whatever the monolith answers;
  2. it confirms the uninstall with Shopify: the HMAC signs the body alone, and with `id` and `myshopify_domain` as
     the payload every uninstall of a shop has the same body and signature, while `X-Shopify-Triggered-At` and
     `X-Shopify-Webhook-Id` are unsigned, so a captured delivery re-sent with fresh headers would disconnect a store
     installed again since. The shop's current token is resolved past the emptied cache (from the monolith) and probed
     with `ShopIdentity`. Only a `401` (`ShopifyError.TokenRejected`) or no token at the monolith lets the uninstall
     through; a token Shopify accepts is skipped (`UNINSTALL_NOT_CONFIRMED`, a `200` and a warn line); a token the
     monolith could not be asked for, or a probe that failed otherwise, is a failure like any mirror's (a `502` when a
     redelivery can help);
  3. it calls the monolith (`MonolithService.postStoreUninstall`, the contract's `POST /stores/uninstalls`) with the
     shop's subdomain, Shopify's shop id from the payload (a `ShopifyShopRef`, null when the payload lacks it), the
     delivery's `X-Shopify-Triggered-At` as `uninstalled_at`, and its `X-Shopify-Webhook-Id` as `shopify_webhook_ref`;
  4. its outcome is `Mirrored` once the monolith answered `200` (whether it disconnected the store or not), and
     `MonolithFailed` otherwise, which the handler answers with a `502` when a redelivery can help (a `5xx`, a
     transport failure, a refused key) and otherwise with a `200` and `error=`, as for every topic;
  5. the cache is emptied again once the forward returns, as a lookup that ran meanwhile may have cached the dead token.
- **`mirror` gets the two headers**: today it takes the topic, the shop and the body; the uninstall needs the
  delivery's triggered-at and webhook id, which `handleShopifyWebhook` reads already for its report.
- **`forgetAll` and the token-bound `forget`**: `forget(shop, token)` evicts one token on purpose, so a request that
  got its `401` with an old token cannot throw a reinstall's new one away. An uninstall is the one case where every
  token of the shop is dead. If it is stale (an uninstall delivered after a reinstall), evicting the new token costs
  one re-read from the monolith, which holds the current token and ignores the stale uninstall: the cache is only a cache.
- **The delivery report** gets one new skip reason, `UNINSTALL_NOT_CONFIRMED` (at warn); its log line carries
  `disconnected=` from the monolith's answer.


## Behavioral contract

1. A verified `app/uninstalled` that Shopify confirms (it refuses the shop's current token, or the monolith holds
   none) leaves no token of the shop in the DSS's cache, and reaches the monolith once it is answered `200`.
2. A verified `app/uninstalled` while Shopify accepts the shop's current token reaches no monolith and is answered
   `200`, with a warn line.
3. A monolith failure is answered `502` when a redelivery can help (a `5xx`, a transport failure, a refused key),
   otherwise `200` with `error=`; the cache stays emptied either way.
4. A delivery with a bad HMAC is a `401` and reaches nothing, as for every topic.
5. Nothing of the payload but the shop's id and domain is parsed, logged or sent on.
6. A shop that lacks the subscription is reported by `/api/check` and fixed by the existing re-registration.


## Edge cases

- **A shop the DSS caches nothing for**: forgetting is a no-op; the monolith is told all the same.
- **A shop the monolith does not know** (another environment's, a store removed): the monolith answers
  `disconnected: false`; the delivery is `Mirrored`, logged at info.
- **No `X-Shopify-Triggered-At`**: the delivery's receipt time stands in, logged at warn; the monolith's staleness check
  is then the receipt's, which only errs towards disconnecting.
- **Redeliveries**: the monolith ignores a store uninstalled already; the DSS forgets again, which changes nothing.
- **A replayed or stale uninstall**: Shopify accepts the shop's current token, so nothing is forwarded; a reinstall
  that only the monolith has seen is found too, as the probe reads the token from the monolith, not the cache.
- **No `X-Shopify-Webhook-Id`**: `shopify_webhook_ref` is sent as `-` (the contract's field is required), logged at error.
- **The rollout**: existing shops have no `app/uninstalled` subscription until re-registered. After the deploy, an admin
  re-registers every connected store once (the monolith's admin "Re-register webhooks"); the daily status check reports
  the ones left.
- **`shop/redact`**, 48 hours after the uninstall, is a compliance topic and stays the compliance spec's.


## Reuse inventory

- `ShopifyWebhookHandlers` (verification, per-topic dispatch, outcome-based answer, the delivery report),
  `ShopifyWebhookTopic`, `registerShopifyWebhooks`, `/api/check`.
- `ShopTokenStore` and `InMemoryShopTokenStore`, beside the token-bound `forget`.
- `MonolithService`, `HttpMonolithService` and `FakeMonolithService`; `reportShopifyAccessProblem` as the model of a
  monolith call whose answer the webhook's outcome follows.


## Tests

- `ShopifyWebhookHandlersTest`:
  - a verified `app/uninstalled` empties the shop's cache and calls the fake monolith with the subdomain, the shop ref,
    the triggered-at and the webhook ref, also for a shop without a token, and is answered `200`;
  - a monolith failure is a `502`, and the cache stays empty; a monolith `409` is a `200` with `error=monolith_409`;
  - Shopify refusing the token the monolith holds (not the stale cached one) confirms the uninstall; Shopify accepting
    it is a `200` with `reason=uninstall_not_confirmed` at warn, nothing forwarded; a probe Shopify does not answer
    and a token the monolith could not be asked for are a `502`, nothing forwarded;
  - a bad HMAC is a `401` and reaches neither the cache nor the monolith;
  - a payload with the owner's e-mail in it (as Shopify's full payload would carry) puts it in no log line and no call.
- `ForwardAppUninstallToMonolithTest`: each branch of the confirmation, and the cache emptied again after the forward.
- `InMemoryShopTokenStoreTest`: `forgetAll` drops every token of the shop and none of another shop's.
- `HttpMonolithServiceTest`: `postStoreUninstall`'s request and its answer, as `TestSuiteArchitectureTest` requires of
  a new `MonolithService` method.
- `registerShopifyWebhooks`' tests: `APP_UNINSTALLED` is registered with its two fields, and a subscription of it with
  other fields is updated back.
- By hand, on a development store: uninstall the app and follow the delivery through both services by its trace id;
  reinstall it.


## Implementation appendix

- `ShopifyWebhookTopic.AppUninstalled` (in `known`, so registration, `/api/check` and the install page cover it), with
  `includeFields` `id` and `myshopify_domain`.
- `ShopTokenStore.forgetAll(shop)` and `InMemoryShopTokenStore`'s implementation (`tokens.remove(shop)`).
- `ShopifyWebhookHandlers` takes the `ShopTokenStore` (wired in `dependencies.kt`). The headers are read once into a
  private `WebhookDelivery` (webhook ref, triggered-at, receipt time) that `mirror` gets; the uninstall branch writes
  the monolith's `disconnected` into it, and the delivery report's line carries `disconnected=` from there. The lag is
  now computed from the same parsed triggered-at.
- `forwardAppUninstallToMonolith` (`workflow/`) builds the `StoreUninstallRequest`; `Mirrored` on any `200`,
  `MonolithFailed` otherwise (logged through `logMonolithFailure`; the webhook ref is in the MDC). It also owns the
  confirmation: both `forgetAll`s, the token resolved through `ShopifyGraphqlServiceFactory` past the emptied cache,
  and the `ShopIdentity` probe (no new operation: it asks for the shop's id and domain only).
- `MonolithService.postStoreUninstall`, `HttpMonolithService` and `FakeMonolithService`; the budget wrapper counts it as
  a write, so a call already sent gets the write grace.
- `shopRefFromAppUninstalledWebhook` reads only `id` from the body.
- A delivery without `X-Shopify-Webhook-Id` sends `shopify_webhook_ref` `-` (the contract's field is required).
- Tests: the six handler cases, `forgetAll`, three `HttpMonolithServiceTest` cases, two registration cases.
- **For the human**: after the deploy, re-register the webhooks of every connected store once (the monolith's admin
  "Re-register webhooks"), as the spec says; and update any saved Logflare query on `webhook_id` (now
  `shopify_webhook_ref`, the monolith's contract key) and on the summary line's `webhook_ref=`, `lag_ms=` and
  `took_ms=` (now `webhookRef=`, `lagMs=`, `tookMs=`: message keys are camelCase, MDC keys snake_case).
- Review fix: a probe through the monolith's token now precedes the forward, closing a replay of a captured delivery.
