package dropnext.dss.domain


// Shopify's numeric ("legacy") ids and the monolith's store id, each its own type so that two
// adjacent `Long` parameters cannot be swapped without the build noticing. The contract DTOs keep
// the primitive; handlers and workflows wrap at the boundary.

@JvmInline
value class ShopifyOrderRef(val value: Long) {
  override fun toString() = value.toString()
}

@JvmInline
value class ShopifyShopRef(val value: Long) {
  override fun toString() = value.toString()
}

@JvmInline
value class ShopifyProductRef(val value: Long) {
  override fun toString() = value.toString()
}

@JvmInline
value class ShopifyVariantRef(val value: Long) {
  override fun toString() = value.toString()
}

@JvmInline
value class ShopifyFulfillmentRef(val value: Long) {
  override fun toString() = value.toString()
}

@JvmInline
value class ShopifyFulfillmentEventRef(val value: Long) {
  override fun toString() = value.toString()
}

/** Shopify's id of a customer's data request: the `data_request.id` of a `customers/data_request`. */
@JvmInline
value class ShopifyDataRequestRef(val value: Long) {
  override fun toString() = value.toString()
}

/** One delivery of a Shopify webhook (its `X-Shopify-Webhook-Id`), the same for each redelivery of it. */
@JvmInline
value class ShopifyWebhookRef(val value: String) {
  override fun toString() = value
}

/** The monolith's own id for a store row. */
@JvmInline
value class StoreId(val value: Long) {
  override fun toString() = value.toString()
}
