package dropnext.dss.lib.shopify.webhook

import dropnext.dss.domain.ShopifyProductRef
import org.junit.jupiter.api.Test


class GraphqlResourceRefFromShopifyWebhookTest {

  @Test
  fun `graphqlResourceRefFromShopifyWebhook returns admin_graphql_api_id when present`() {
    val id = graphqlResourceRefFromShopifyWebhook(
      topic = "orders/create",
      bodyUtf8 = """{"id":1001,"admin_graphql_api_id":"gid://shopify/Order/1001"}""",
    )
    assert(id == "gid://shopify/Order/1001")
  }

  @Test
  fun `graphqlResourceRefFromShopifyWebhook builds gid from numeric id by topic`() {
    val orderRef = graphqlResourceRefFromShopifyWebhook("orders/updated", """{"id":2002}""")
    assert(orderRef == "gid://shopify/Order/2002")
    val productRef = graphqlResourceRefFromShopifyWebhook("products/update", """{"id":3003}""")
    assert(productRef == "gid://shopify/Product/3003")
  }

  @Test
  fun `graphqlResourceRefFromShopifyWebhook returns null on unknown topic without admin_graphql_api_id`() {
    assert(graphqlResourceRefFromShopifyWebhook("customers/create", """{"id":4004}""") == null)
  }

  /** Shopify's `products/delete` body is the id and nothing else. */
  @Test
  fun `productRefFromProductWebhook reads the product id from an id-only body`() {
    assert(productRefFromProductWebhook("""{"id":788032119674292922}""") == ShopifyProductRef(788032119674292922L))
  }

  @Test
  fun `productRefFromProductWebhook reads a quoted id too`() {
    assert(productRefFromProductWebhook("""{"id":"503"}""") == ShopifyProductRef(503L))
  }

  @Test
  fun `productRefFromProductWebhook returns null without a numeric id`() {
    assert(productRefFromProductWebhook("""{"variants":[{"id":101}]}""") == null)
    assert(productRefFromProductWebhook("""{"id":"gid://shopify/Product/503"}""") == null)
    assert(productRefFromProductWebhook("not json") == null)
  }
}
