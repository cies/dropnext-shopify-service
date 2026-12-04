package dropnext.dss.workflow

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.contract.ShopifyPrivacyRequestTopic
import dropnext.dss.contract.StorePrivacyRequestRequest
import dropnext.dss.domain.ShopifyWebhookRef
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.monolith.errorLabel
import dropnext.dss.lib.monolith.logMonolithFailure
import dropnext.dss.lib.shopify.webhook.ShopifyPrivacyRequestPayload
import dropnext.dss.lib.shopify.webhook.ShopifyWebhookTopic


/**
 * Hands a compliance webhook to the monolith, which records it and makes the schedule it calls for; acting on it is
 * the monolith's. No Admin token is needed or looked up: a `shop/redact` comes for a shop whose token is long revoked.
 * Only a `200` is recorded: anything else, a `400` for a body the monolith finds incomplete included, is not
 * acknowledged, so Shopify delivers it again.
 */
suspend fun forwardShopifyPrivacyRequestToMonolith(
  monolith: MonolithService,
  topic: ShopifyWebhookTopic.Compliance,
  payload: ShopifyPrivacyRequestPayload,
  webhookRef: ShopifyWebhookRef,
): WebhookMirrorOutcome {
  val request = StorePrivacyRequestRequest(
    topic = topic.contractTopic,
    shopifyShopDomain = payload.shop.normalizedShopifyHost,
    shopifyShopRef = payload.shopRef.value,
    shopifyWebhookRef = webhookRef.value,
    shopifyOrderRefs = payload.orderRefs.map { it.value },
    shopifyDataRequestRef = payload.dataRequestRef?.value,
  )
  return when (val answer = monolith.postStorePrivacyRequest(request)) {
    is Success -> WebhookMirrorOutcome.Mirrored
    is Failure -> {
      logMonolithFailure("postStorePrivacyRequest", answer.reason)
      WebhookMirrorOutcome.PrivacyRequestNotRecorded(answer.reason.errorLabel, answer.reason)
    }
  }
}

private val ShopifyWebhookTopic.Compliance.contractTopic: ShopifyPrivacyRequestTopic
  get() = when (this) {
    ShopifyWebhookTopic.CustomersDataRequest -> ShopifyPrivacyRequestTopic.CUSTOMERS_DATA_REQUEST
    ShopifyWebhookTopic.CustomersRedact -> ShopifyPrivacyRequestTopic.CUSTOMERS_REDACT
    ShopifyWebhookTopic.ShopRedact -> ShopifyPrivacyRequestTopic.SHOP_REDACT
  }
