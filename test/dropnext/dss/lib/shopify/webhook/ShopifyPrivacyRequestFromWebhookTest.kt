package dropnext.dss.lib.shopify.webhook

import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyDataRequestRef
import dropnext.dss.domain.ShopifyOrderRef
import dropnext.dss.domain.ShopifyShopRef
import org.junit.jupiter.api.Test


class ShopifyPrivacyRequestFromWebhookTest {

  private val acme = ShopDomain.parse("acme.myshopify.com")!!

  private fun read(topic: ShopifyWebhookTopic.Compliance, body: String) = shopifyPrivacyRequestFromWebhook(topic, body)

  /** The customer's e-mail, phone and id are in the body, and never in what is read of it. */
  @Test
  fun `a data request is read as its shop, its orders and its id, and nothing of the customer`() {
    val body = """
      {"shop_id":548380009,"shop_domain":"acme.myshopify.com","orders_requested":[1001,1002],
       "customer":{"id":7,"email":"buyer@example.com","phone":"+31600000000"},"data_request":{"id":9001}}
    """.trimIndent()

    val reading = read(ShopifyWebhookTopic.CustomersDataRequest, body)

    assert(
      reading == ShopifyPrivacyRequestReading.Read(
        ShopifyPrivacyRequestPayload(
          acme, ShopifyShopRef(548380009L), listOf(ShopifyOrderRef(1001L), ShopifyOrderRef(1002L)), ShopifyDataRequestRef(9001L),
        )
      )
    )
    assert("buyer@example.com" !in reading.toString())
  }

  @Test
  fun `a customers redact is read with the orders to redact, and a shop redact with none`() {
    val redact = read(
      ShopifyWebhookTopic.CustomersRedact,
      """{"shop_id":548380009,"shop_domain":"acme.myshopify.com","customer":{"id":7},"orders_to_redact":[1003]}""",
    )
    val shopRedact = read(ShopifyWebhookTopic.ShopRedact, """{"shop_id":548380009,"shop_domain":"acme.myshopify.com"}""")

    assert(redact == ShopifyPrivacyRequestReading.Read(ShopifyPrivacyRequestPayload(acme, ShopifyShopRef(548380009L), listOf(ShopifyOrderRef(1003L)), null)))
    assert(shopRedact == ShopifyPrivacyRequestReading.Read(ShopifyPrivacyRequestPayload(acme, ShopifyShopRef(548380009L), emptyList(), null)))
  }

  /** A missing or null list names no order; the monolith completes such a request on arrival. */
  @Test
  fun `a customers redact without an order list names no order`() {
    val missing = read(ShopifyWebhookTopic.CustomersRedact, """{"shop_id":1,"shop_domain":"acme.myshopify.com"}""")
    val nullList = read(ShopifyWebhookTopic.CustomersRedact, """{"shop_id":1,"shop_domain":"acme.myshopify.com","orders_to_redact":null}""")

    assert((missing as ShopifyPrivacyRequestReading.Read).payload.orderRefs.isEmpty())
    assert((nullList as ShopifyPrivacyRequestReading.Read).payload.orderRefs.isEmpty())
  }

  @Test
  fun `a body without a usable shop domain names no shop`() {
    listOf(
      """{"shop_id":548380009}""",
      """{"shop_id":548380009,"shop_domain":""}""",
      """{"shop_id":548380009,"shop_domain":"acme.example.com"}""",
      """not json""",
    ).forEach { body ->
      assert(read(ShopifyWebhookTopic.ShopRedact, body) == ShopifyPrivacyRequestReading.Unreadable("no_shop_domain")) { body }
    }
  }

  @Test
  fun `a body the monolith could not take is unreadable`() {
    val unreadable = ShopifyPrivacyRequestReading.Unreadable("unreadable_privacy_request")

    assert(read(ShopifyWebhookTopic.ShopRedact, """{"shop_domain":"acme.myshopify.com"}""") == unreadable)
    assert(read(ShopifyWebhookTopic.CustomersDataRequest, """{"shop_id":1,"shop_domain":"acme.myshopify.com","orders_requested":[]}""") == unreadable)
    assert(read(ShopifyWebhookTopic.CustomersRedact, """{"shop_id":1,"shop_domain":"acme.myshopify.com","orders_to_redact":["x"]}""") == unreadable)
    assert(read(ShopifyWebhookTopic.CustomersRedact, """{"shop_id":1,"shop_domain":"acme.myshopify.com","orders_to_redact":5}""") == unreadable)
  }
}
