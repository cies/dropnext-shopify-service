package dropnext.dss.domain

import dropnext.dss.contract.ShopifyTokenRefreshRequest
import org.junit.jupiter.api.Test


class ValidateShopifyTokenRefreshRequestTest {

  @Test
  fun `a request naming a subdomain and a refresh token is valid`() {
    val request = ShopifyTokenRefreshRequest(shopifySubdomain = "acme", refreshToken = "shprt_old")
    assert(validateShopifyTokenRefreshRequest(request) == RequestValidation.Valid)
  }

  @Test
  fun `a blank shopify_subdomain and a blank refresh_token are both refused`() {
    val validation = validateShopifyTokenRefreshRequest(ShopifyTokenRefreshRequest(shopifySubdomain = " ", refreshToken = ""))
    val expected = listOf("shopify_subdomain is required", "refresh_token is required")
    assert((validation as RequestValidation.Invalid).messages == expected)
  }
}
