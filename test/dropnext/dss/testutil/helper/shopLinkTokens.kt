package dropnext.dss.testutil.helper

import dropnext.dss.domain.ShopifyShopLinkKey
import dropnext.dss.lib.crypto.constantTimeEquals
import dropnext.dss.lib.crypto.hmacSha256
import java.time.Instant
import java.util.Base64


/**
 * The shop a shop link names, checked as the monolith checks it: its signature under [key] and its expiry at [now].
 * Null for a link the monolith would refuse. Only the monolith verifies in production; the tests do it here to see
 * what the DSS minted.
 */
internal fun verifiedShopLinkSubdomain(token: String, key: ShopifyShopLinkKey, now: Instant): String? {
  val (encodedPayload, encodedSignature) = token.split('.').takeIf { it.size == 2 } ?: return null
  val payload = runCatching { String(Base64.getUrlDecoder().decode(encodedPayload), Charsets.UTF_8) }.getOrNull()
    ?: return null
  val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(hmacSha256(key.value, payload))
  if (!constantTimeEquals(expected, encodedSignature)) return null
  val expiresAt = payload.substringAfterLast(':').toLongOrNull() ?: return null
  if (now.epochSecond >= expiresAt) return null
  return payload.substringBeforeLast(':')
}
