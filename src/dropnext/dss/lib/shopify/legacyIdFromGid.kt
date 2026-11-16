package dropnext.dss.lib.shopify

import dropnext.dss.domain.ShopifyFulfillmentRef
import dropnext.dss.domain.ShopifyOrderRef
import dropnext.dss.domain.ShopifyProductRef


/** Numeric REST-style id from a Shopify Admin Graphql GID (`gid://shopify/Resource/123`). */
fun legacyIdFromGid(gid: String): Long? =
  gid.substringAfterLast('/').takeIf { it.isNotEmpty() }?.toLongOrNull()

fun orderGid(orderRef: ShopifyOrderRef): String = "gid://shopify/Order/${orderRef.value}"

fun productGid(productRef: ShopifyProductRef): String = "gid://shopify/Product/${productRef.value}"

fun fulfillmentGid(fulfillmentRef: ShopifyFulfillmentRef): String = "gid://shopify/Fulfillment/${fulfillmentRef.value}"
