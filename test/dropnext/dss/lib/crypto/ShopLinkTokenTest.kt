package dropnext.dss.lib.crypto

import dropnext.dss.domain.ShopifyShopLinkKey
import dropnext.dss.testutil.fixture.TEST_SHOP_LINK_KEY
import dropnext.dss.testutil.helper.verifiedShopLinkSubdomain
import java.time.Duration
import java.time.Instant
import java.util.Base64
import org.junit.jupiter.api.Test


class ShopLinkTokenTest {

  private val key = ShopifyShopLinkKey(TEST_SHOP_LINK_KEY)
  private val now = Instant.parse("2026-12-03T11:45:00Z")

  /**
   * A fixed vector, the same one the monolith's own test of its verifier holds: the two services share no code, so
   * this is where a change on one side that the other does not share fails.
   */
  @Test
  fun `the token is the payload and its signature, both base64url without padding`() {
    val token = signShopLinkToken("acme-apparel", Instant.parse("2026-12-03T12:00:00Z"), key.value)

    assert(token == "YWNtZS1hcHBhcmVsOjE3OTYyOTkyMDA.MGomS5NA84VC-sh3hWHt6n3g32NNWKu8DAQGLXV9y6o")
  }

  @Test
  fun `a token round-trips until it expires`() {
    val token = signShopLinkToken("acme-apparel", now + SHOP_LINK_TOKEN_LIFETIME, key.value)

    assert(verifiedShopLinkSubdomain(token, key, now) == "acme-apparel")
    assert(verifiedShopLinkSubdomain(token, key, now + SHOP_LINK_TOKEN_LIFETIME) == null)
  }

  @Test
  fun `a tampered shop and another key are refused`() {
    val token = signShopLinkToken("acme-apparel", now + Duration.ofMinutes(15), key.value)
    val forgedPayload = Base64.getUrlEncoder().withoutPadding()
      .encodeToString("other-shop:${(now + Duration.ofMinutes(15)).epochSecond}".toByteArray())
    val tampered = "$forgedPayload.${token.substringAfter('.')}"

    assert(verifiedShopLinkSubdomain(tampered, key, now) == null)
    assert(verifiedShopLinkSubdomain(token, ShopifyShopLinkKey("another-key-of-at-least-32-characters!!"), now) == null)
  }
}
