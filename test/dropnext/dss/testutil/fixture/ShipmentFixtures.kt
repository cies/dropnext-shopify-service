package dropnext.dss.testutil.fixture

import dropnext.dss.contract.Shipment
import dropnext.dss.contract.ShipmentLineItem
import dropnext.dss.contract.SyncShipmentsWithFulfillmentsRequest
import dropnext.dss.contract.TrackingUpdateRequest


/**
 * The monolith's shipment as the sync endpoint receives it. Add a parameter here rather than a
 * fifth private copy in a test class: the four that existed had drifted into four signatures for
 * the same object.
 */
internal fun shipment(
  variantId: Long = 101L,
  quantity: Int = 1,
  tracking: String = "1Z999",
  trackingCompany: String? = "UPS",
  trackingUrl: String? = null,
  /** Overrides [variantId] and [quantity] for a parcel that carries more than one variant. */
  lines: List<Pair<Long, Int>> = listOf(variantId to quantity),
): Shipment =
  Shipment(
    trackingNumber = tracking,
    trackingCompany = trackingCompany,
    trackingUrl = trackingUrl,
    lineItems = lines.map { (id, qty) -> ShipmentLineItem(productVariantId = id, quantity = qty) },
  )

/** The sync endpoint's body for order 1001 of the acme shop; one per suite, for the reason [shipment] gives. */
internal fun syncRequest(
  shipments: List<Shipment> = listOf(shipment()),
  shopifyOrderId: Long = 1001L,
  retiredTrackingNumbers: List<String>? = null,
): SyncShipmentsWithFulfillmentsRequest =
  SyncShipmentsWithFulfillmentsRequest(
    shopifySubdomain = "acme",
    shopifyOrderId = shopifyOrderId,
    shipments = shipments,
    retiredTrackingNumbers = retiredTrackingNumbers,
  )

/** The tracking endpoint's body: the default [shipment]'s tracking number, in transit. */
internal fun trackingUpdateRequest(
  trackingNumber: String = "1Z999",
  status: String = "in_transit",
  happenedAt: String = "2026-04-02T08:30:00Z",
  message: String? = null,
  shopifyOrderId: Long = 1001L,
): TrackingUpdateRequest =
  TrackingUpdateRequest(
    shopifySubdomain = "acme",
    shopifyOrderId = shopifyOrderId,
    trackingNumber = trackingNumber,
    status = status,
    happenedAt = happenedAt,
    message = message,
  )
