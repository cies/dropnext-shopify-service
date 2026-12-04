package dropnext.dss.workflow

import dropnext.dss.lib.monolith.MonolithError
import dropnext.dss.lib.shopify.graphql.ShopifyError


/**
 * What mirroring one Shopify webhook into the monolith came to. The handler answers Shopify from
 * this: a `200` when redelivering the same webhook could not go better, a `5xx` when it could, so
 * Shopify's own redelivery (up to eight times in four hours, with a growing interval) is the retry.
 */
sealed interface WebhookMirrorOutcome {
  /** The monolith has what the webhook announced, whether it was new to it or not. */
  data object Mirrored : WebhookMirrorOutcome

  /** Nothing to mirror, or nothing this service can do about it: a redelivery would end the same way. */
  data class Skipped(val reason: WebhookSkipReason) : WebhookMirrorOutcome

  data class ShopifyFailed(val error: ShopifyError) : WebhookMirrorOutcome

  data class MonolithFailed(val error: MonolithError) : WebhookMirrorOutcome

  /** The shop's token is not in memory and the monolith, which holds it, could not be asked: not a shop without one. */
  data object TokenUnavailable : WebhookMirrorOutcome

  /** The work outlived the time Shopify waits for an answer and was cancelled; the redelivery starts it again. */
  data object TimedOut : WebhookMirrorOutcome

  /** Every mirror slot was taken when the delivery arrived, so no work was started; the redelivery finds a quieter service. */
  data object Overloaded : WebhookMirrorOutcome

  /**
   * A compliance request the monolith did not record. It is never acknowledged, whatever the cause: a `200` would lose
   * a privacy request for good, where a redelivery may yet be recorded. [label] counts it: what the delivery lacked
   * (`no_shop_domain`, `no_webhook_ref`), or the monolith's failure ([monolithError]), a `400` included.
   */
  data class PrivacyRequestNotRecorded(val label: String, val monolithError: MonolithError? = null) : WebhookMirrorOutcome
}

/**
 * Why a delivery was skipped, as a closed set so a log query or a dashboard filter can count each kind. The delivery's
 * summary line is the one line a skip leaves, so the reasons an operator has to act on are logged at error level there.
 */
enum class WebhookSkipReason {
  /** Neither the header nor the body named a shop: a subscription made by hand, or Shopify changed its delivery. */
  NO_SHOP_DOMAIN,

  /**
   * No Admin token in memory nor at the monolith. Every delivery of the shop ends here until someone completes the
   * OAuth install or persists a token through `PUT /stores/api-key`.
   */
  NO_ADMIN_TOKEN,

  /** The body carries no id to load the resource by. */
  NO_RESOURCE_REF,

  /** Shopify no longer has the product the webhook announced; its `products/delete` follows. */
  PRODUCT_GONE,

  /** No variant-backed line: a tip or custom-line order, nothing the monolith could match. */
  NO_MAPPABLE_LINES,

  /** A topic the service does not subscribe to, such as a delivery for a subscription an earlier version left behind: acknowledged, not mirrored. */
  TOPIC_NOT_MIRRORED,

  /**
   * An `app/uninstalled` while Shopify still accepts the shop's current token: an uninstall delivered after a
   * reinstall, or a captured delivery replayed, since the signature covers the body alone and the body is the same
   * for every uninstall of a shop. Forwarding it would disconnect a store that is installed.
   */
  UNINSTALL_NOT_CONFIRMED,
}

/**
 * Whether a redelivery has a chance: Shopify or the monolith not answering (in time), throttling, answering a `5xx`, or
 * a scope the grant lacks (a redelivery after the merchant approved it goes through) passes; a token Shopify refuses, a
 * request either side refuses, a scope the install does not ask for, a resource that is gone or an answer that no
 * longer reads does not, and answering a `5xx` for those would only make Shopify hammer a closed door. An answer that no
 * longer reads is judged the same on both sides: a success whose body is not the contract's DTO is the contract having
 * drifted, which only a deploy fixes, and the next attempt reads the same.
 *
 * The monolith refusing our key ([refusesOurKey]) passes too: it is a key rotation that has not reached both sides yet,
 * and a redelivery after the DSS is redeployed with the new key goes through, where a `200` would lose the delivery.
 */
val WebhookMirrorOutcome.isTransient: Boolean
  get() = when (this) {
    is WebhookMirrorOutcome.Mirrored, is WebhookMirrorOutcome.Skipped -> false
    is WebhookMirrorOutcome.ShopifyFailed -> error.isRetryable
    is WebhookMirrorOutcome.MonolithFailed -> when (val error = error) {
      is MonolithError.Transport -> true
      is MonolithError.Rejected -> error.status >= 500 || error.refusesOurKey
      is MonolithError.Undecodable -> false
    }
    is WebhookMirrorOutcome.TokenUnavailable, is WebhookMirrorOutcome.TimedOut, is WebhookMirrorOutcome.Overloaded,
    is WebhookMirrorOutcome.PrivacyRequestNotRecorded,
      -> true
  }

/** A `401` or a `403`: the monolith does not take the key we sent, which no redelivery fixes before someone acts. */
val MonolithError.Rejected.refusesOurKey: Boolean
  get() = status == 401 || status == 403
