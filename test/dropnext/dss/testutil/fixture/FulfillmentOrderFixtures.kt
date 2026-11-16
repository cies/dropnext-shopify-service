package dropnext.dss.testutil.fixture

import dropnext.dss.contract.Shipment
import dropnext.dss.contract.ShipmentLineItem
import dropnext.graphql.generated.enums.FulfillmentOrderStatus
import dropnext.graphql.generated.getorderfordss.FulfillmentOrder
import dropnext.graphql.generated.getorderfordss.FulfillmentOrderConnection
import dropnext.graphql.generated.getorderfordss.FulfillmentOrderEdge
import dropnext.graphql.generated.getorderfordss.FulfillmentOrderLineItem
import dropnext.graphql.generated.getorderfordss.FulfillmentOrderLineItemConnection
import dropnext.graphql.generated.getorderfordss.FulfillmentOrderLineItemEdge
import dropnext.graphql.generated.getorderfordss.Order
import dropnext.graphql.generated.getorderfordss.ProductVariant


/** Builds an order whose open fulfillment orders mirror the diagram cross-FO scenario (LI1 + LI5). */
internal fun diagramCrossFoOrder(): Order {
  val fo1 =
    openFulfillmentOrder(
      foId = 301L,
      lineItemRef = 401L,
      variantRef = 1L,
      remaining = 5,
    )
  val fo2 =
    openFulfillmentOrder(
      foId = 302L,
      lineItemRef = 402L,
      variantRef = 5L,
      remaining = 5,
    )
  return minimalOrder().copy(
    fulfillmentOrders =
      FulfillmentOrderConnection(
        pageInfo = COMPLETE_PAGE,
        edges = listOf(FulfillmentOrderEdge(node = fo1), FulfillmentOrderEdge(node = fo2)),
      ),
  ).withLineItemsOfItsFulfillmentOrders()
}

internal fun diagramCrossFoShipment(): Shipment =
  Shipment(
    trackingNumber = "TRK-A",
    trackingCompany = "UPS",
    trackingUrl = null,
    lineItems = listOf(
      ShipmentLineItem(shopifyVariantRef = 1L, quantity = 1),
      ShipmentLineItem(shopifyVariantRef = 5L, quantity = 1),
    ),
  )

internal fun openFulfillmentOrder(
  variantRef: Long,
  remaining: Int,
  foId: Long = 301L,
  lineItemRef: Long = 401L,
  status: FulfillmentOrderStatus = FulfillmentOrderStatus.OPEN,
): FulfillmentOrder =
  FulfillmentOrder(
    id = "gid://shopify/FulfillmentOrder/$foId",
    status = status,
    lineItems = foLineItemConnection(variantRef, remaining, lineItemRef),
  )

internal fun foLineItemConnection(
  variantRef: Long,
  remaining: Int,
  lineItemRef: Long = 401L,
): FulfillmentOrderLineItemConnection =
  FulfillmentOrderLineItemConnection(
    pageInfo = COMPLETE_PAGE,
    edges =
      listOf(
        FulfillmentOrderLineItemEdge(
          node =
            FulfillmentOrderLineItem(
              id = "gid://shopify/FulfillmentOrderLineItem/$lineItemRef",
              remainingQuantity = remaining,
              variant = ProductVariant(legacyResourceId = variantRef.toString()),
            ),
        ),
      ),
  )

/** An order whose fulfillment orders are [fos], and whose line items are the variants they carry. */
internal fun orderWithFulfillmentOrders(vararg fos: FulfillmentOrder): Order =
  minimalOrder().copy(
    fulfillmentOrders =
      FulfillmentOrderConnection(
        pageInfo = COMPLETE_PAGE,
        edges = fos.map { FulfillmentOrderEdge(node = it) },
      ),
  ).withLineItemsOfItsFulfillmentOrders()
