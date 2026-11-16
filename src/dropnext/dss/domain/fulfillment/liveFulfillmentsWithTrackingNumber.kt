package dropnext.dss.domain.fulfillment

import dropnext.graphql.generated.enums.FulfillmentStatus
import dropnext.graphql.generated.getorderfordss.Fulfillment
import dropnext.graphql.generated.getorderfordss.Order


/**
 * A fulfillment in one of these keeps its tracking number, but the package it named is not on the order:
 * canceled, or a request a fulfillment service refused or never completed.
 */
private val notLiveStatuses = setOf(FulfillmentStatus.CANCELLED, FulfillmentStatus.ERROR, FulfillmentStatus.FAILURE)

/** The order's fulfillments that carry [trackingNumber] and still name a package on the order. */
fun liveFulfillmentsWithTrackingNumber(order: Order, trackingNumber: String): List<Fulfillment> =
  fulfillmentsWithTrackingNumber(order, trackingNumber).filter { it.status !in notLiveStatuses }

/**
 * The order's fulfillments that carry [trackingNumber], whatever their status: whether the order has ever carried the
 * tracking number. Both sides are trimmed; case is kept, because carriers differ on whether it is significant.
 */
fun fulfillmentsWithTrackingNumber(order: Order, trackingNumber: String): List<Fulfillment> {
  val wanted = trackingNumber.trim()
  return order.fulfillments.filter { fulfillment -> fulfillment.trackingInfo.any { it.number?.trim() == wanted } }
}

/** The tracking numbers a fulfillment carries, trimmed the way [fulfillmentsWithTrackingNumber] compares them. */
fun Fulfillment.trackingNumbers(): List<String> = trackingInfo.mapNotNull { it.number?.trim() }
