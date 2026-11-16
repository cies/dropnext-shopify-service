package dropnext.dss.lib.shopify.webhook

import org.junit.jupiter.api.Test


class ShopDomainFromWebhookTest {

  @Test
  fun `prefers X-Shopify-Shop-Domain header`() {
    val shop = shopDomainFromWebhook("DropNext-Staging.myshopify.com", "other.myshopify.com")
    assert(shop?.normalizedShopifyHost == "dropnext-staging.myshopify.com")
  }

  @Test
  fun `falls back to webhook body domain when header missing`() {
    val shop = shopDomainFromWebhook(null, """{"domain":"acme.myshopify.com"}""")
    assert(shop?.normalizedShopifyHost == "acme.myshopify.com")
  }

  @Test
  fun `returns null when neither source is valid`() {
    assert(shopDomainFromWebhook(null, null) == null)
    assert(shopDomainFromWebhook("", "!!!") == null)
  }

  @Test
  fun `an app_uninstalled names its shop in the body's myshopify_domain`() {
    val shop = shopDomainFromAppUninstalledWebhook("""{"id":548380009,"myshopify_domain":"Acme.myshopify.com"}""")
    assert(shop?.normalizedShopifyHost == "acme.myshopify.com")
  }

  /** `domain` is the storefront's host, a custom domain as often as not, so it never stands in. */
  @Test
  fun `an app_uninstalled without a myshopify_domain names no shop`() {
    assert(shopDomainFromAppUninstalledWebhook("""{"id":548380009,"domain":"acme.myshopify.com"}""") == null)
    assert(shopDomainFromAppUninstalledWebhook("""{"id":548380009}""") == null)
    assert(shopDomainFromAppUninstalledWebhook("!!!") == null)
  }
}
