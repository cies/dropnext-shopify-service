package dropnext.dss.domain

import dropnext.dss.contract.ShopifyTokenRefreshRequest


/** A blank refresh token would cost a call to Shopify that can only be refused; a blank subdomain names no shop. */
fun validateShopifyTokenRefreshRequest(request: ShopifyTokenRefreshRequest): RequestValidation {
  val errors = mutableListOf<String>()
  if (request.shopifySubdomain.isBlank()) errors += "shopify_subdomain is required"
  if (request.refreshToken.isBlank()) errors += "refresh_token is required"
  return errors.toRequestValidation()
}
