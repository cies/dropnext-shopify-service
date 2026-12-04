package dropnext.dss.domain


/** What the embedded page (`/app`) found for the shop that opened it in its Shopify admin, in the order it asks. */
sealed interface EmbeddedAppState {

  /**
   * The monolith holds an install of the shop that no retailer has made a store yet, a reinstall's or a re-authorization's
   * included: the merchant finishes connecting in DropNext.
   */
  data object AwaitingClaim : EmbeddedAppState

  /**
   * The monolith has a store for the shop, its token resolves and its grant lacks no scope. [webhooks] is the read-only
   * scan of the subscriptions, null when Shopify could not list them: a connected store stays connected without it.
   */
  data class Connected(
    val accessScopes: ShopifyAccessScopeReport,
    val webhooks: WebhookRegistrationReport?,
  ) : EmbeddedAppState

  /**
   * No usable token anywhere, or a grant short of a scope: the page gets one by Shopify's token exchange, for an install
   * and a reinstall. [reason] decides where the new token goes.
   */
  data class Install(val reason: InstallReason) : EmbeddedAppState

  /** The monolith or Shopify could not be asked: nothing is exchanged on a guess, as that would retire a working token. */
  data object Unavailable : EmbeddedAppState
}

/** Why the shop needs a token exchange. */
enum class InstallReason {
  /** The monolith has no store for the shop: a first install. */
  NO_STORE,

  /** The store holds no token, or none that resolves: disconnected by an uninstall or a final refusal. */
  NO_TOKEN,

  /** Shopify refuses the store's token: revoked, or issued to another app. */
  TOKEN_REFUSED,

  /**
   * Shopify accepts the store's token, but its grant lacks a scope the service asks for. The only reason whose new token
   * goes straight onto the store: the exchange retires the store's working one.
   */
  GRANT_INCOMPLETE,
}
