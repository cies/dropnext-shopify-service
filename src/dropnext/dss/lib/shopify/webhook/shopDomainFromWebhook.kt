package dropnext.dss.lib.shopify.webhook

import dropnext.dss.domain.ShopDomain
import dropnext.dss.lib.json.AppJson
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive


/**
 * Resolves the shop for an inbound webhook.
 * Shopify notoriously puts the domain either in the header or in the JSON body.
 *
 * Prefers the [shopDomainHeader] (`X-Shopify-Shop-Domain`) — Shopify's canonical signal per its
 * webhook delivery contract — and falls back to the optional JSON `domain` field when the header
 * is missing (older topic payloads, or a reverse proxy that strips the header in dev).
 */
fun shopDomainFromWebhook(shopDomainHeader: String?, webhookBody: String?): ShopDomain? {
  shopDomainHeader?.trim()?.takeIf { it.isNotEmpty() }?.let { return ShopDomain.parse(it) }

  if (webhookBody == null) return null
  val root = runCatching { AppJson.parseToJsonElement(webhookBody).jsonObject }.getOrNull()
    ?: return null
  return root["domain"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    ?.let { ShopDomain.parse(it) }
}

/**
 * The shop an `app/uninstalled` webhook is about, from the `myshopify_domain` of the shop object that is its body.
 * The HMAC covers the body alone, so this is the shop Shopify signed for, where the header only claims one:
 * a delivery whose header is missing still disconnects its store, and one whose header names another shop disconnects no other.
 * `domain` never stands in: it is the storefront's host, a custom domain as often as not.
 */
fun shopDomainFromAppUninstalledWebhook(webhookBody: String): ShopDomain? {
  val root = runCatching { AppJson.parseToJsonElement(webhookBody).jsonObject }.getOrNull()
    ?: return null
  return (root["myshopify_domain"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    ?.let { ShopDomain.parse(it) }
}
