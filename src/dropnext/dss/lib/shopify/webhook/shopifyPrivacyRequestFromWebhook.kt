package dropnext.dss.lib.shopify.webhook

import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyDataRequestRef
import dropnext.dss.domain.ShopifyOrderRef
import dropnext.dss.domain.ShopifyShopRef
import dropnext.dss.lib.json.AppJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull


/**
 * What a compliance webhook's signed body says, as the monolith is told it: Shopify's ids only. The customer's e-mail,
 * phone and id are in the body too, and are never read.
 */
data class ShopifyPrivacyRequestPayload(
  val shop: ShopDomain,
  val shopRef: ShopifyShopRef,
  /** `orders_requested` or `orders_to_redact`; empty for a `shop/redact`. */
  val orderRefs: List<ShopifyOrderRef>,
  /** Only a `customers/data_request` has one. */
  val dataRequestRef: ShopifyDataRequestRef?,
)

/** What reading a compliance webhook's body came to: its payload, or the label of what it lacked. */
sealed interface ShopifyPrivacyRequestReading {
  data class Read(val payload: ShopifyPrivacyRequestPayload) : ShopifyPrivacyRequestReading

  /** [label] is countable: `no_shop_domain`, or `unreadable_privacy_request` for a body the monolith could not take. */
  data class Unreadable(val label: String) : ShopifyPrivacyRequestReading
}

/**
 * Reads a compliance webhook's body. The HMAC covers the body alone, so its `shop_domain` and `shop_id` are the shop
 * Shopify signed for; `X-Shopify-Shop-Domain` only claims one, and a redaction aimed by it would be irreversible.
 * A body without either, without the order list its topic has, or a data request without its id, is unreadable:
 * the monolith records nothing of it.
 */
fun shopifyPrivacyRequestFromWebhook(topic: ShopifyWebhookTopic.Compliance, webhookBody: String): ShopifyPrivacyRequestReading {
  val unreadable = ShopifyPrivacyRequestReading.Unreadable("unreadable_privacy_request")
  val root = runCatching { AppJson.parseToJsonElement(webhookBody).jsonObject }.getOrNull()
    ?: return ShopifyPrivacyRequestReading.Unreadable("no_shop_domain")
  val shop = (root["shop_domain"] as? JsonPrimitive)?.contentOrNull?.let(ShopDomain::parse)
    ?: return ShopifyPrivacyRequestReading.Unreadable("no_shop_domain")
  val shopRef = root.positiveLong("shop_id")?.let(::ShopifyShopRef) ?: return unreadable
  val orderRefs = when (topic) {
    ShopifyWebhookTopic.CustomersDataRequest -> root.orderRefs("orders_requested")
    ShopifyWebhookTopic.CustomersRedact -> root.orderRefs("orders_to_redact")
    ShopifyWebhookTopic.ShopRedact -> emptyList()
  } ?: return unreadable
  val dataRequestRef = when (topic) {
    ShopifyWebhookTopic.CustomersDataRequest ->
      ((root["data_request"] as? JsonObject)?.positiveLong("id") ?: return unreadable).let(::ShopifyDataRequestRef)
    ShopifyWebhookTopic.CustomersRedact, ShopifyWebhookTopic.ShopRedact -> null
  }
  return ShopifyPrivacyRequestReading.Read(ShopifyPrivacyRequestPayload(shop, shopRef, orderRefs, dataRequestRef))
}

private fun JsonObject.positiveLong(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }

/** The order ids under [key]; null when one is not a positive number. A missing list names no order. */
private fun JsonObject.orderRefs(key: String): List<ShopifyOrderRef>? {
  val elements: List<JsonElement> = when (val list = this[key]) {
    null, JsonNull -> return emptyList()
    is JsonArray -> list
    else -> return null
  }
  return elements.map { element ->
    val ref = (element as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: return null
    ShopifyOrderRef(ref)
  }
}
