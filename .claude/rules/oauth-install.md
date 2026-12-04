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
`GET /oauth/callback` verifies the callback HMAC and the state, exchanges the code for an expiring offline Admin token
(`expiring=1`, in every environment), its refresh token and the scopes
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

## The public app (`SHOPIFY_APP_CUSTOM` absent or `false`)
Installs start on the app's App Store listing, never on a typed domain. Shopify opens `GET /app` (`EmbeddedAppHandlers`,
the app's `application_url`) in the shop's admin with a signed query, verified as the OAuth callback is and refused
(`401`) when older than `EMBEDDED_APP_REQUEST_MAX_AGE`. `embeddedAppStateOf` decides what it shows, in this order: a
pending installation (`GET /pending-installations`) awaits its claim, also for a shop that has a store (a reinstall, a
re-authorization), since the monolith deletes the row once a store takes it over: the page links to the retailer
portal's `OutBoundMonolithPortalPaths.createShopifyStore` in a new tab, with a shop link token minted for this load
(`StoreFormLink`, `signShopLinkToken`, `SHOPIFY_SHOP_LINK_KEY`, valid `SHOP_LINK_TOKEN_LIFETIME`); a store of the
monolith whose token resolves with no scope missing is connected (a link to the retailer portal in a new tab, and the
checks in a `<details>`); anything else leaves the iframe for `/install?shop=` with its one inline script, allowed by
its hash; a monolith or Shopify that cannot be asked is a `503` page, never an OAuth on a guess. Every answer carries
`frame-ancestors` for the shop and `admin.shopify.com` (the `401`, which has no verified shop, `admin.shopify.com`
alone, so the merchant reads it inside the admin), `Cache-Control: no-store` and `Referrer-Policy: no-referrer`.
The callback then runs `installShop` with `holdAsPendingInstallation`: the identity with the shop's name and country,
`PUT /pending-installations` instead of `PUT /stores/api-key`, the webhooks, no product count, and the token dropped
from the `ShopTokenStore` once the steps are done. The cache holds only a token a store holds: a retailer may discard
the install in the portal, which nobody tells this service of. Once claimed, the monolith's lookup answers the token. Once the monolith holds
the install, the browser is redirected to the app in the shop's admin (`adminAppUrl`), as Shopify asks of an app after
the grant, where the embedded page links on to DropNext; otherwise the install page says the store could not be added.
`/install` and the callback answer `frame-ancestors 'none'`, refusals included: they are only opened at the top level.
`GET /admin-app?shop=` redirects (`302`) to the app in the shop's admin, `https://<shop>/admin/apps/<client id>`: the
monolith's way into the app (its reconnect link, and where a saved store lands), as only this service knows the client
id. The monolith builds the link itself, `<DSS_BASE_URL>/admin-app?shop=<subdomain>.myshopify.com`, and its document
does not describe the route, so this paragraph is its description; the shop is validated as `/install` validates it.
With `SHOPIFY_APP_CUSTOM=true`, `/app` and `/admin-app` are a `404` and the callback is the one described above.

## Shopify app distribution
Staging's Shopify app is custom-distributed, not public: it is not in the App Store, listed or unlisted. Several things this
service leaves out follow from that, and none of them can be switched on later for the same app, because Shopify does
not change an app's distribution method: going public means a new app, with new client credentials, which every shop
installs again.
Production has a public app of its own (above), a new app with its own credentials; staging keeps the custom app, to
which what follows applies.

- **Compliance webhooks are handled, though not required.** `customers/data_request`, `customers/redact` and
  `shop/redact` are required only of App Store apps, and can only be declared in the app configuration, never through
  the Admin API. The custom app declares none, so none arrives; a delivery would be forwarded to the monolith all the
  same (`.claude/rules/webhooks.md`), which records it and schedules what it calls for. Shopify's API Terms still bind
  a custom app: a merchant's data is deleted within 30 days of an uninstall or of an enforceable deletion request. An
  uninstall reaches the monolith (`app/uninstalled`, see `.claude/rules/webhooks.md`), which disconnects the store and
  puts it on its admins' list of buyer data to remove; for an uninstall alone the removal waits for an admin there.
  A `shop/redact` or `customers/redact` is scheduled by the monolith as it arrives, and an admin can only veto it.
- **Expiring offline tokens all the same.** Required only of public apps (and of apps created from 2026-12-01 on), but
  any app may ask for them, and the DSS does everywhere. An access token lives an hour; the monolith keeps its refresh
  token and decides when to refresh it, and this service makes the call to Shopify for it (the client secret is
  this service's only; see `.claude/rules/monolith-api.md`). A shop installed before keeps its non-expiring token until it reconnects.
- **Protected customer data without review.** The order's shipping address, name, phone and email are available to a
  custom app as it is; a public app has to request those fields and pass a review.
- **Installs.** A custom-distribution app installs on one store, or on the stores of one Shopify Plus organization.
- **No `shopify.app.toml`.** The app's settings are kept by hand in the dashboard, as the README's
  "Shopify Partner app" section lists them and says why. Do not propose the file or the Shopify CLI for this app;
  the public app, being a new one, starts with it.
