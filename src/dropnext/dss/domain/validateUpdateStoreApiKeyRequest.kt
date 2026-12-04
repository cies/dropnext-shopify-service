package dropnext.dss.domain

import dropnext.dss.contract.UpdateStoreApiKeyRequest


/**
 * The handler caches the token before it does anything else, so a body that decodes but carries
 * nothing usable would replace a working token with a blank one and the shop would answer `401`
 * until the next resolve. Runs through the `RequestValidation` plugin, before the handler.
 */
fun validateUpdateStoreApiKeyRequest(request: UpdateStoreApiKeyRequest): RequestValidation {
  val errors = mutableListOf<String>()
  if (request.shopifySubdomain.isBlank()) errors += "shopify_subdomain is required"
  if (request.apiKey.isBlank()) errors += "api_key is required"
  // Null means "not known"; zero was the old way of saying that and now marks a caller that was not updated.
  val shopRef = request.shopifyShopRef
  if (shopRef != null && shopRef <= 0L) errors += "invalid shopify_shop_ref: must be positive or null"
  // An expiring token is cached until its expiry and handed to the monolith with its refresh token: all of it, or none.
  val expiring = listOf(request.refreshToken, request.expiresIn, request.refreshTokenExpiresIn)
  if (expiring.any { it != null } && expiring.any { it == null }) {
    errors += "refresh_token, expires_in and refresh_token_expires_in come together"
  }
  if (request.refreshToken?.isBlank() == true) errors += "refresh_token must not be blank"
  if ((request.expiresIn ?: 1) <= 0 || (request.refreshTokenExpiresIn ?: 1) <= 0) {
    errors += "expires_in and refresh_token_expires_in must be positive"
  }
  return errors.toRequestValidation()
}
