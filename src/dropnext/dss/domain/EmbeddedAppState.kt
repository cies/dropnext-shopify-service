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

  /** No usable token anywhere, or a grant short of a scope: Shopify's OAuth comes first, for an install and a reinstall. */
  data object StartOAuth : EmbeddedAppState

  /** The monolith or Shopify could not be asked: no OAuth is started on a guess. */
  data object Unavailable : EmbeddedAppState
}
