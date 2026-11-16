package dropnext.dss.workflow

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyProductRef
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.monolith.logMonolithFailure
import io.github.oshai.kotlinlogging.KotlinLogging


private val log = KotlinLogging.logger {}

/**
 * The variants of a product Shopify deleted get soft-deleted in the monolith too. Only the product
 * id is known: the webhook carries nothing else and the product can no longer be looked up, so the
 * monolith resolves the variants from its own copy. Needs no Shopify Admin token.
 */
suspend fun deleteShopifyProductFromMonolith(
  monolith: MonolithService,
  shop: ShopDomain,
  productRef: ShopifyProductRef,
): WebhookMirrorOutcome {
  return when (val result = monolith.deleteProductVariants(shop.subdomainOnly, productRef)) {
    is Success -> {
      log.info { "Monolith delete variants ok: ${result.value} deleted productRef=$productRef" }
      WebhookMirrorOutcome.Mirrored
    }
    is Failure -> {
      logMonolithFailure("deleteProductVariants", result.reason, "productRef=$productRef")
      WebhookMirrorOutcome.MonolithFailed(result.reason)
    }
  }
}
