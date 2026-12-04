package dropnext.dss.testutil.helper

import dropnext.dss.testutil.fixture.ACME_SHOP
import dropnext.dss.testutil.fixture.TEST_APP_SECRET
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put


/** The client id `testConfig()` gives the app, which an ID token names as its audience. */
internal const val TEST_APP_CLIENT_ID = "client-id-test"

/** The header App Bridge's ID tokens carry. */
internal val ID_TOKEN_HEADER: JsonObject = buildJsonObject {
  put("alg", "HS256")
  put("typ", "JWT")
}

/**
 * The claims of an ID token App Bridge would issue to [shop]'s admin at [issuedAt], valid for a minute as Shopify's are.
 * A case about one claim builds these and replaces it.
 */
internal fun idTokenClaims(
  issuedAt: Instant,
  shop: String = ACME_SHOP.normalizedShopifyHost,
  audience: String = TEST_APP_CLIENT_ID,
): JsonObject = buildJsonObject {
  put("iss", "https://$shop/admin")
  put("dest", "https://$shop")
  put("aud", audience)
  put("sub", "42")
  put("exp", issuedAt.epochSecond + 60)
  put("nbf", issuedAt.epochSecond)
  put("iat", issuedAt.epochSecond)
  put("jti", "00000000-0000-0000-0000-000000000000")
  put("sid", "session-id")
}

/** [claims] under [header], signed with [secret] as Shopify signs an ID token. */
internal fun signedIdToken(
  claims: JsonObject,
  header: JsonObject = ID_TOKEN_HEADER,
  secret: String = TEST_APP_SECRET,
): String {
  val signingInput = "${base64Url(header.toString())}.${base64Url(claims.toString())}"
  return "$signingInput.${base64UrlHmacSha256(secret, signingInput)}"
}

private fun base64Url(json: String): String =
  Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
