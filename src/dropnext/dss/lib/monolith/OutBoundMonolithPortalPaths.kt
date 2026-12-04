package dropnext.dss.lib.monolith


/**
 * The monolith's browser pages the DSS links to, appended to `Config.portalBaseUrl`.
 * Hand-written, unlike `OutBoundMonolithPaths`: no contract describes a page.
 */
@Suppress("ConstPropertyName") // Less shouty field names, as in the generated paths.
object OutBoundMonolithPortalPaths {
  /** The monolith sends a signed-in retailer on to the dashboard, or the onboarding guide; anyone else to sign in. */
  const val retailerPortalRoot = "/retailer-portal"

  /**
   * Where the public app's embedded page sends the merchant to finish an install, with the signed shop link as `token`:
   * the retailer portal's page that adds the store (the monolith's `createShopifyStore`).
   * Change both, or the browser lands on a `404`.
   */
  const val createShopifyStore = "/retailer-portal/settings/stores/new-shopify"
}
