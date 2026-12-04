package dropnext.dss.lib.shopify.idtoken

import dropnext.dss.domain.ShopDomain
import java.time.Instant


/** What [verifyShopifyIdToken] made of an ID token: the shop it proves, or the first check it failed. */
sealed interface IdTokenVerification {

  /** [shop] is the token's `dest`; [expiresAt] its `exp`. */
  data class Verified(val shop: ShopDomain, val expiresAt: Instant) : IdTokenVerification

  data class Refused(val reason: IdTokenRefusal) : IdTokenVerification
}

/** The check an ID token failed, in the order they run: for the log line, never for the answer's body. */
enum class IdTokenRefusal {
  /** Not three unpadded base64url segments of JSON objects, too long, or a claim missing or of the wrong type. */
  MALFORMED,
  WRONG_ALGORITHM,
  BAD_SIGNATURE,
  WRONG_AUDIENCE,
  EXPIRED,
  NOT_YET_VALID,
  /** `iss` and `dest` are not `https` URLs on one host. */
  WRONG_ISSUER,
  /** That host is no `*.myshopify.com` shop. */
  NOT_A_SHOP,
}
