package dropnext.dss.path


/**
 * Inbound HTTP paths this service exposes. Single source of truth for route definitions,
 * log strings, UI text, and the `/webhooks/shopify` callback URL we register with Shopify.
 *
 * Canonical contract for DSS-internal endpoints: `src/resources/monolith-dss-openapi.json` (the checked-in
 * copy of the spec the monolith serves at `/openapi.json`).
 * Keep these in sync with the spec — [dropnext.dss.lib.monolith.OutBoundMonolithPaths] is generated
 * from it; see [dropnext.dss.lib.shopify.oauth.OutBoundShopifyOAuthPaths] for the other outbound paths.
 */
@Suppress("ConstPropertyName") // Less shouty field names.
object Paths {
  // --- Diagnostics ---
  const val index = "/"
  const val health = "/health"
  const val api = "/api"
  const val apiRedirectUrl = "/api/redirect-url"

  // --- Shopify OAuth ---
  const val install = "/install"

  /** The public app's `application_url`: the page Shopify shows in the shop's admin (`shopify.app.toml`). */
  const val app = "/app"

  /** Where the embedded page posts an ID token to get the shop's token, by Shopify's token exchange. */
  const val appInstall = "/app/install"

  /** Redirects to the app in the shop's admin, which only this service can name: its address holds the client id. */
  const val adminApp = "/admin-app"

  /** Default OAuth callback path; the actual value comes from `Config.oauthRedirectPath` (env `OAUTH_REDIRECT_PATH`). */
  const val defaultOAuthCallback = "/oauth/callback"

  // --- Shopify webhooks ---
  const val webhooksShopify = "/webhooks/shopify"

  // --- DSS internal REST (called by monolith) ---
  const val storesApiKey = "/stores/api-key"
  const val syncShipmentsWithFulfillments = "/sync-shipments-with-fulfillments"
  const val trackingUpdate = "/tracking-update"
  const val productsCatalog = "/products/catalog"
  const val productsFetch = "/products/fetch"
  const val storesShopifyStatus = "/stores/shopify-status"
  const val storesShopifyWebhooksRegister = "/stores/shopify-webhooks/register"
  const val storesShopifyTokenRefresh = "/stores/shopify-token/refresh"
}
