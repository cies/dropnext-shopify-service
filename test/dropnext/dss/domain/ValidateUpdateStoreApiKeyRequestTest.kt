package dropnext.dss.domain

import dropnext.dss.contract.UpdateStoreApiKeyRequest
import org.junit.jupiter.api.Test


class ValidateUpdateStoreApiKeyRequestTest {

  private fun request(
    shopifySubdomain: String = "acme",
    shopifyShopRef: Long? = 99L,
    apiKey: String = "shpat_test",
  ) = UpdateStoreApiKeyRequest(shopifySubdomain = shopifySubdomain, shopifyShopRef = shopifyShopRef, apiKey = apiKey)

  private fun messagesOf(validation: RequestValidation): List<String> =
    (validation as RequestValidation.Invalid).messages

  @Test
  fun `a complete request is valid`() {
    assert(validateUpdateStoreApiKeyRequest(request()) == RequestValidation.Valid)
  }

  /** Null is how the DSS says it could not learn the id; the monolith then keeps the one it has. */
  @Test
  fun `a null shopify_shop_ref is valid`() {
    assert(validateUpdateStoreApiKeyRequest(request(shopifyShopRef = null)) == RequestValidation.Valid)
  }

  @Test
  fun `a blank api_key is refused`() {
    assert(messagesOf(validateUpdateStoreApiKeyRequest(request(apiKey = "   "))) == listOf("api_key is required"))
  }

  @Test
  fun `a blank shopify_subdomain is refused`() {
    assert(messagesOf(validateUpdateStoreApiKeyRequest(request(shopifySubdomain = ""))) == listOf("shopify_subdomain is required"))
  }

  /** Zero was the old sentinel for "unknown"; a caller still sending it has to be told, not silently stored. */
  @Test
  fun `a zero or negative shopify_shop_ref is refused`() {
    assert(messagesOf(validateUpdateStoreApiKeyRequest(request(shopifyShopRef = 0L))).single().startsWith("invalid shopify_shop_ref"))
    assert(messagesOf(validateUpdateStoreApiKeyRequest(request(shopifyShopRef = -5L))).single().startsWith("invalid shopify_shop_ref"))
  }

  @Test
  fun `every problem is reported together`() {
    val messages = messagesOf(validateUpdateStoreApiKeyRequest(request(shopifySubdomain = " ", shopifyShopRef = 0L, apiKey = "")))
    assert(messages.size == 3)
  }
}
