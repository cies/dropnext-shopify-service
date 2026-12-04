package dropnext.dss.lib.crypto

import java.time.Duration
import java.time.Instant
import java.util.Base64


/**
 * How long a shop link is good for: long enough for a sign-in, a forgotten password excepted. Not single-use: within
 * these minutes it only lets a signed-in retailer user add that one shop.
 */
val SHOP_LINK_TOKEN_LIFETIME: Duration = Duration.ofMinutes(15)

private val base64Url = Base64.getUrlEncoder().withoutPadding()

/**
 * The token the retailer portal reads the shop from after the public app's OAuth, so it never asks the merchant for a
 * domain and nobody can name another shop: `base64url(<subdomain>:<expiry epoch seconds>)`, a `.`, and
 * `base64url(HMAC-SHA256(key, <that same payload string>))`, both without padding. The monolith verifies it; it signs
 * nobody in. [key] is `SHOPIFY_SHOP_LINK_KEY`.
 */
fun signShopLinkToken(subdomain: String, expiresAt: Instant, key: String): String {
  val payload = "$subdomain:${expiresAt.epochSecond}"
  val signature = base64Url.encodeToString(hmacSha256(key, payload))
  return "${base64Url.encodeToString(payload.toByteArray(Charsets.UTF_8))}.$signature"
}
