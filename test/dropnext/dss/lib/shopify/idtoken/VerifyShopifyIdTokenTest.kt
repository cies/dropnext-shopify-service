package dropnext.dss.lib.shopify.idtoken

import dropnext.dss.domain.ShopifyAppSecret
import dropnext.dss.testutil.fixture.ACME_SHOP
import dropnext.dss.testutil.fixture.TEST_APP_SECRET
import dropnext.dss.testutil.helper.ID_TOKEN_HEADER
import dropnext.dss.testutil.helper.TEST_APP_CLIENT_ID
import dropnext.dss.testutil.helper.idTokenClaims
import dropnext.dss.testutil.helper.signedIdToken
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test


/**
 * The ID token is the only proof of the shop on `POST /app/install`, which exchanges it for the shop's token. So every
 * check Shopify lists is a case here, with the reason it is refused for, as the log line names it.
 */
class VerifyShopifyIdTokenTest {

  private val issuedAt = Instant.parse("2026-12-04T12:00:00Z")
  private val expiresAt = issuedAt.plusSeconds(60)
  private val claims = idTokenClaims(issuedAt)

  private fun verify(token: String, now: Instant = issuedAt.plusSeconds(10)): IdTokenVerification =
    verifyShopifyIdToken(token, TEST_APP_CLIENT_ID, ShopifyAppSecret(TEST_APP_SECRET), now)

  private fun refusalOf(token: String, now: Instant = issuedAt.plusSeconds(10)): IdTokenRefusal? =
    (verify(token, now) as? IdTokenVerification.Refused)?.reason

  private fun JsonObject.with(key: String, value: String) = JsonObject(this + (key to JsonPrimitive(value)))
  private fun JsonObject.with(key: String, value: Long) = JsonObject(this + (key to JsonPrimitive(value)))
  private fun JsonObject.without(key: String) = JsonObject(this - key)

  private fun base64Url(text: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

  @Test
  fun `a token App Bridge issued answers the shop it was issued for and when it expires`() {
    val verified = verify(signedIdToken(claims))

    assert(verified == IdTokenVerification.Verified(ACME_SHOP, expiresAt))
  }

  @Test
  fun `a token that is not three base64url segments is malformed`() {
    val token = signedIdToken(claims)
    val (header, payload, signature) = token.split('.')

    assert(refusalOf("$header.$payload") == IdTokenRefusal.MALFORMED)
    assert(refusalOf("$header.$payload.$signature.$signature") == IdTokenRefusal.MALFORMED)
    assert(refusalOf("$header..$signature") == IdTokenRefusal.MALFORMED)
    assert(refusalOf("$header.$payload.$signature=") == IdTokenRefusal.MALFORMED)
    assert(refusalOf("$header.$payload+.$signature") == IdTokenRefusal.MALFORMED)
    assert(refusalOf("") == IdTokenRefusal.MALFORMED)
  }

  @Test
  fun `a token whose header or payload is no JSON object is malformed`() {
    val signature = signedIdToken(claims).substringAfterLast('.')

    assert(refusalOf("${base64Url("not json")}.${base64Url(claims.toString())}.$signature") == IdTokenRefusal.MALFORMED)
    assert(refusalOf("${base64Url(ID_TOKEN_HEADER.toString())}.${base64Url("[1,2]")}.$signature") == IdTokenRefusal.MALFORMED)
  }

  /** Refused before it is decoded: the header is read from the request, which anyone can send. */
  @Test
  fun `a token longer than the limit is malformed`() {
    val padded = claims.with("filler", "x".repeat(ID_TOKEN_MAX_LENGTH))

    assert(refusalOf(signedIdToken(padded)) == IdTokenRefusal.MALFORMED)
  }

  @Test
  fun `a token without a claim it is checked by, or with one of the wrong type, is malformed`() {
    assert(refusalOf(signedIdToken(claims.without("aud"))) == IdTokenRefusal.MALFORMED)
    assert(refusalOf(signedIdToken(claims.without("dest"))) == IdTokenRefusal.MALFORMED)
    assert(refusalOf(signedIdToken(claims.with("exp", "soon"))) == IdTokenRefusal.MALFORMED)
    assert(refusalOf(signedIdToken(claims.without("nbf"))) == IdTokenRefusal.MALFORMED)
  }

  /** The classic forgery: a token that says it needs no signature. */
  @Test
  fun `a token whose algorithm is none, or anything but HS256, is refused for it`() {
    val unsigned = buildJsonObject { put("alg", "none") }
    val stronger = buildJsonObject { put("alg", "HS512") }

    assert(refusalOf(signedIdToken(claims, header = unsigned)) == IdTokenRefusal.WRONG_ALGORITHM)
    assert(refusalOf(signedIdToken(claims, header = stronger)) == IdTokenRefusal.WRONG_ALGORITHM)
    assert(refusalOf(signedIdToken(claims, header = buildJsonObject { })) == IdTokenRefusal.WRONG_ALGORITHM)
  }

  @Test
  fun `a token with header fields beyond the algorithm is verified`() {
    val header = buildJsonObject {
      put("alg", "HS256")
      put("typ", "JWT")
      put("kid", "key-1")
    }

    assert(verify(signedIdToken(claims, header = header)) is IdTokenVerification.Verified)
  }

  @Test
  fun `a token signed with another app's secret, or changed after signing, has a bad signature`() {
    val token = signedIdToken(claims)
    val (header, _, signature) = token.split('.')
    val otherShop = base64Url(idTokenClaims(issuedAt, shop = "other.myshopify.com").toString())

    assert(refusalOf(signedIdToken(claims, secret = "shpss_another_app")) == IdTokenRefusal.BAD_SIGNATURE)
    assert(refusalOf("$header.$otherShop.$signature") == IdTokenRefusal.BAD_SIGNATURE)
  }

  /** Signed with our secret, but issued to another of our apps: staging's and production's share nothing else. */
  @Test
  fun `a token for another audience is refused for it`() {
    assert(refusalOf(signedIdToken(idTokenClaims(issuedAt, audience = "another-client-id"))) == IdTokenRefusal.WRONG_AUDIENCE)
  }

  /** Shopify's tokens live a minute, so a few seconds of clock skew between Shopify and us must not refuse one. */
  @Test
  fun `a token is valid until a few seconds past its expiry, and expired from then on`() {
    val token = signedIdToken(claims)

    assert(verify(token, now = expiresAt.plus(ID_TOKEN_CLOCK_SKEW).minusSeconds(1)) is IdTokenVerification.Verified)
    assert(refusalOf(token, now = expiresAt.plus(ID_TOKEN_CLOCK_SKEW)) == IdTokenRefusal.EXPIRED)
  }

  @Test
  fun `a token is valid from a few seconds before its not-before, and not yet valid earlier`() {
    val token = signedIdToken(claims)

    assert(verify(token, now = issuedAt.minus(ID_TOKEN_CLOCK_SKEW)) is IdTokenVerification.Verified)
    assert(refusalOf(token, now = issuedAt.minus(ID_TOKEN_CLOCK_SKEW).minusSeconds(1)) == IdTokenRefusal.NOT_YET_VALID)
  }

  @Test
  fun `a token whose issuer and destination are on different hosts, or are no https urls, is refused for it`() {
    val otherIssuer = claims.with("iss", "https://other.myshopify.com/admin")
    val plainHttp = claims.with("iss", "http://acme.myshopify.com/admin").with("dest", "http://acme.myshopify.com")
    val notAUrl = claims.with("dest", "acme.myshopify.com")

    assert(refusalOf(signedIdToken(otherIssuer)) == IdTokenRefusal.WRONG_ISSUER)
    assert(refusalOf(signedIdToken(plainHttp)) == IdTokenRefusal.WRONG_ISSUER)
    assert(refusalOf(signedIdToken(notAUrl)) == IdTokenRefusal.WRONG_ISSUER)
  }

  /** The shop is exchanged for a token and handed to the monolith: only a `*.myshopify.com` host is one. */
  @Test
  fun `a token whose destination is no myshopify host names no shop`() {
    val customDomain = claims.with("iss", "https://shop.example.com/admin").with("dest", "https://shop.example.com")
    val bareHandle = claims.with("iss", "https://acme/admin").with("dest", "https://acme")

    assert(refusalOf(signedIdToken(customDomain)) == IdTokenRefusal.NOT_A_SHOP)
    assert(refusalOf(signedIdToken(bareHandle)) == IdTokenRefusal.NOT_A_SHOP)
  }
}
