---
paths:
  - "src/dropnext/dss/handler/OAuthHandlers.kt"
  - "src/dropnext/dss/workflow/installShop.kt"
  - "src/dropnext/dss/workflow/registerShopifyWebhooks.kt"
  - "src/dropnext/dss/presentation/**"
  - "src/dropnext/dss/lib/shopify/oauth/**"
  - "src/dropnext/dss/domain/ShopifyAccessScope*.kt"
  - "src/dropnext/dss/domain/ShopInstall*.kt"
---
# Rules for the OAuth install and the Shopify app

Referenced from `CLAUDE.md` ("Where the subsystems are described").

## OAuth install flow
`GET /install?shop=…` redirects to Shopify's authorize URL with a signed `state` and the scopes of
`ShopifyAccessScope` in `domain/` (hardcoded, never a setting: changing them takes a deploy either way).
The monolith builds this link itself, `<DSS_BASE_URL>/install?shop=<subdomain>.myshopify.com`, and shows it as a
store's *Reconnect the DropNext app* button and in its "needs reconnecting" notification. Its document does not
describe the route, since the monolith never calls it, so keep the path and the `shop` parameter as they are: this
section is the description.
`GET /oauth/callback` verifies the callback HMAC and the state, exchanges the code for an Admin token and the scopes
granted with it (`ShopifyOAuthService`) and hands the rest to the `installShop` workflow: hold the granted scopes
against `ShopifyAccessScope` (what is missing is a warn line and a red block on the page), learn the shop's canonical
domain and id, remember the token in the `ShopTokenStore`, persist it to the monolith (`putStoreApiKey`), count the
catalog, register the webhook subscriptions
(`registerShopifyWebhooks`: scans what exists, updates a subscription at our URL whose payload fields, filter or
format differ, repoints one stale HTTPS subscription per missing topic to our URL (resetting the same three), registers
the topics still missing with the fields each topic declares, deletes a subscription at our URL for a topic the
service does not handle, and reports active/added/updated/repointed/not applied/failed/deleted) and answer a `ShopInstallReport` that
`renderOAuthInstallPage` renders. Nothing after the exchange fails the install; each step reports on the page instead.
The steps after the exchange share `INSTALL_BUDGET`, the most important first (identity, the token's persist, the
webhooks, then the product count), so the page renders even when Shopify or the monolith hangs; a step cut short is
reported as failed.
The page addresses the merchant first: it sorts the report into a `ShopInstallOutcome` (`Connected`, `ConnectedWithGaps`,
`UnknownStore` for the monolith's own `404`, never a router's, `NotSaved`), says what that means and what to do, and links *Continue to DropNext*
to the retailer portal (`Config.portalBaseUrl`, the origin of `MONOLITH_BASE_URL`, plus
`OutBoundMonolithPortalPaths.retailerPortalRoot`: the one monolith page the DSS names, hand-written as no contract
describes it). The report follows in a `<details>` element for support, open unless the install is `Connected`, and the
request's trace id closes the page as the reference a support request names.
Of what the monolith answered, the page shows only its own message; a proxy's page or a transport's host stays in the
log. The page is sent with `Cache-Control: no-store` and `Referrer-Policy: no-referrer`, as its URL carries the OAuth code.
It is styled as the monolith's e-mails are, with one style sheet and no inline `style`; its logo,
`src/resources/dropnext-logo.svg`, is a copy of the monolith's `src/resources/static/images/logos/dropnext-logo.svg`,
replaced together with it.
Failures in this flow are plain-text errors (`respondTextError`), not JSON.

## Shopify app distribution
The Shopify app is custom-distributed, not public: it is not in the App Store, listed or unlisted. Several things this
service leaves out follow from that, and none of them can be switched on later for the same app, because Shopify does
not change an app's distribution method: going public means a new app, with new client credentials, which every shop
installs again.

- **No compliance webhooks, no redaction.** `customers/data_request`, `customers/redact` and `shop/redact` are required
  only of App Store apps. They are not subscribed (they can only be declared in the app configuration, never through
  the Admin API), a delivery would be acknowledged as an unhandled topic, and nothing in the monolith redacts the
  customer data it stores. Shopify's API Terms still bind a custom app: a merchant's data is deleted within 30 days of an
  uninstall or of an enforceable deletion request. An uninstall reaches the monolith (`app/uninstalled`, see
  `.claude/rules/webhooks.md`), which disconnects the store and puts it on its admins' list of buyer data to remove;
  the removal itself is an admin's decision there.
- **Non-expiring offline tokens.** Expiring ones are required only of public apps.
- **Protected customer data without review.** The order's shipping address, name, phone and email are available to a
  custom app as it is; a public app has to request those fields and pass a review.
- **Installs.** A custom-distribution app installs on one store, or on the stores of one Shopify Plus organization.
