package dropnext.dss.testutil.fixture

import dropnext.dss.domain.ShopifyRateBudget
import dropnext.dss.lib.shopify.graphql.ShopifyError


/**
 * A standard shop's point bucket: a thousand points, refilling at fifty a second.
 * The waits the cases assert are worked out from these two numbers, so they are named once.
 */
internal fun standardBucket(currentlyAvailable: Double = 1000.0): ShopifyRateBudget =
  ShopifyRateBudget(maximumAvailable = 1000.0, currentlyAvailable = currentlyAvailable, restoreRate = 50.0)

/** A query Shopify refused for the shop's bucket, as the Graphql service reads that answer. */
internal fun throttledError(rateBudget: ShopifyRateBudget? = null, requestedCost: Int? = null): ShopifyError.GraphqlError =
  ShopifyError.GraphqlError("Throttled", codes = listOf("THROTTLED"), rateBudget = rateBudget, requestedCost = requestedCost)
