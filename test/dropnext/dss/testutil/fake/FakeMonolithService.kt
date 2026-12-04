package dropnext.dss.testutil.fake

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.contract.CreateShopifyOrderRequest
import dropnext.dss.contract.ShopifyAccessProblemRequest
import dropnext.dss.contract.ShopifyAccessProblemResponse
import dropnext.dss.contract.PendingInstallationRequest
import dropnext.dss.contract.StorePrivacyRequestRequest
import dropnext.dss.contract.StorePrivacyRequestResponse
import dropnext.dss.contract.StoreUninstallRequest
import dropnext.dss.contract.StoreUninstallResponse
import dropnext.dss.contract.UpdateStoreApiKeyRequest
import dropnext.dss.contract.UpsertProductVariantsRequest
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.domain.ShopifyProductRef
import dropnext.dss.domain.ShopifyShopRef
import dropnext.dss.domain.StoreId
import dropnext.dss.lib.monolith.CreateOrderOutcome
import dropnext.dss.lib.monolith.MonolithError
import dropnext.dss.lib.monolith.MonolithResult
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.monolith.MonolithStore
import dropnext.dss.lib.monolith.PendingInstallation
import dropnext.dss.lib.monolith.UpsertedProductVariants
import dropnext.dss.lib.monolith.monolithError
import java.time.Instant
import kotlin.time.Duration
import kotlinx.coroutines.delay


/** What one [FakeMonolithService.deleteProductVariants] call was asked. */
data class DeleteProductVariantsCall(val shopifySubdomain: String, val productRef: ShopifyProductRef)

/** In-memory [MonolithService] for business-logic tests (no HTTP, no mock frameworks). */
class FakeMonolithService : MonolithService, RecordingFake {
  val createOrderCalls: MutableList<CreateShopifyOrderRequest> = mutableListOf()
  val putStoreApiKeyCalls: MutableList<UpdateStoreApiKeyRequest> = mutableListOf()
  val getStoreCalls: MutableList<String> = mutableListOf()
  val upsertProductVariantsCalls: MutableList<UpsertProductVariantsRequest> = mutableListOf()
  val deleteProductVariantsCalls: MutableList<DeleteProductVariantsCall> = mutableListOf()
  val postShopifyAccessProblemCalls: MutableList<ShopifyAccessProblemRequest> = mutableListOf()
  val postStoreUninstallCalls: MutableList<StoreUninstallRequest> = mutableListOf()
  val postStorePrivacyRequestCalls: MutableList<StorePrivacyRequestRequest> = mutableListOf()
  val putPendingInstallationCalls: MutableList<PendingInstallationRequest> = mutableListOf()
  val getPendingInstallationCalls: MutableList<String> = mutableListOf()

  /** `200` holds the install; anything else is answered as a rejection. */
  var putPendingInstallationStatus: Int = 200

  /** When true, [putPendingInstallation] fails to reach the monolith at all. */
  var putPendingInstallationTransportFailure: Boolean = false

  /** What [getPendingInstallation] answers: null is the monolith's "no such install". */
  var pendingInstallation: PendingInstallation? = null

  /** When true, [getPendingInstallation] fails to reach the monolith at all. */
  var getPendingInstallationTransportFailure: Boolean = false

  /** `200` created, `409` already existed, anything else is answered as a rejection with [createOrderErrorBody]. */
  var createOrderStatus: Int = 200
  var createOrderErrorBody: String? = null

  /** `200` saves, `404` is the monolith's own "store not found"; anything else a rejection with [putStoreApiKeyErrorBody]. */
  var putStoreApiKeyStatus: Int = 200
  var putStoreApiKeyStoreId: Long = 1L

  /** The body a rejection of [putStoreApiKey] carries in place of the contract's envelope, such as a router's page. */
  var putStoreApiKeyErrorBody: String? = null

  /** When true, [putStoreApiKey] fails to reach the monolith at all: the install reports that with no status. */
  var putStoreApiKeyTransportFailure: Boolean = false

  /** When true, [getStore] answers "no such store" — for testing missing-token paths. */
  var getStoreReturnsNotFound: Boolean = false

  /** When true, [getStore] fails to reach the monolith at all, which resolves differently from "no store". */
  var getStoreTransportFailure: Boolean = false
  var getStoreToken: ShopifyAdminToken? = ShopifyAdminToken("shpat_fake")

  /** When the token [getStore] answers expires; null for a non-expiring one. */
  var getStoreTokenExpiresAt: Instant? = null

  /** When set, [getStore] is rejected with this status, as the monolith answers a key it does not accept. */
  var getStoreRejectionStatus: Int? = null

  /** `200` answers the request's own count; anything else is a rejection with that status. */
  var upsertProductVariantsStatus: Int = 200
  var deleteProductVariantsStatus: Int = 200

  /** What a `200` on [deleteProductVariants] reports as `deleted`: the request no longer says how many variants there are. */
  var deleteProductVariantsDeleted: Int = 1

  /** `200` answers a first report for store `1`; `404` is a store the monolith does not know; anything else a rejection. */
  var postShopifyAccessProblemStatus: Int = 200

  /** When true, [postShopifyAccessProblem] fails to reach the monolith at all. */
  var postShopifyAccessProblemTransportFailure: Boolean = false

  /** `200` answers store `1` with [postStoreUninstallDisconnected]; anything else is a rejection with that status. */
  var postStoreUninstallStatus: Int = 200
  var postStoreUninstallDisconnected: Boolean = true

  /** `200` records the request as `1`, of store `1`; anything else is a rejection with that status. */
  var postStorePrivacyRequestStatus: Int = 200

  /** When true, [postStorePrivacyRequest] fails to reach the monolith at all. */
  var postStorePrivacyRequestTransportFailure: Boolean = false

  /** Runs while [postStoreUninstall] is in flight: what another request does before the monolith answers. */
  var postStoreUninstallMeanwhile: () -> Unit = {}

  /**
   * How long each write (create order, upsert or delete variants, an access problem report, an uninstall) takes once
   * recorded: a monolith still busy when a budget ends.
   */
  var writeDelay: Duration = Duration.ZERO

  /** A monolith that hangs while an install waits for it. */
  var putStoreApiKeyDelay: Duration = Duration.ZERO


  override suspend fun postCreateOrder(request: CreateShopifyOrderRequest): MonolithResult<CreateOrderOutcome> {
    createOrderCalls.add(request)
    delay(writeDelay)
    return when (createOrderStatus) {
      200 -> Success(CreateOrderOutcome.Created)
      409 -> Success(CreateOrderOutcome.AlreadyExisted)
      else -> Failure(
        rejected(
          createOrderStatus,
          createOrderErrorBody ?: """{"error":"fail","code":"InternalError","trace_id":"fake123"}""",
        ),
      )
    }
  }

  override suspend fun putStoreApiKey(request: UpdateStoreApiKeyRequest): MonolithResult<StoreId> {
    putStoreApiKeyCalls.add(request)
    delay(putStoreApiKeyDelay)
    if (putStoreApiKeyTransportFailure) return Failure(MonolithError.Transport("forced transport failure"))
    val errorBody = putStoreApiKeyErrorBody
    return when {
      putStoreApiKeyStatus == 200 -> Success(StoreId(putStoreApiKeyStoreId))
      errorBody != null -> Failure(rejected(putStoreApiKeyStatus, errorBody))
      putStoreApiKeyStatus == 404 ->
        Failure(rejected(404, """{"error":"Store not found.","code":"NotFound","trace_id":"fake-trace"}"""))
      else -> Failure(
        rejected(putStoreApiKeyStatus, """{"error":"forced fail","code":"StoreError","trace_id":"fake-trace"}"""),
      )
    }
  }

  override suspend fun getStore(shopifySubdomain: String): MonolithResult<MonolithStore?> {
    getStoreCalls.add(shopifySubdomain)
    return when {
      getStoreTransportFailure -> Failure(MonolithError.Transport("forced transport failure"))
      getStoreRejectionStatus != null ->
        Failure(rejected(getStoreRejectionStatus!!, """{"error":"forced fail","code":"Unauthorized","trace_id":"fake-store"}"""))
      getStoreReturnsNotFound -> Success(null)
      else -> Success(
        MonolithStore(
          storeId = StoreId(1L),
          shopifyShopRef = ShopifyShopRef(99L),
          apiKey = getStoreToken,
          apiKeyExpiresAt = getStoreTokenExpiresAt,
        )
      )
    }
  }

  override suspend fun upsertProductVariants(request: UpsertProductVariantsRequest): MonolithResult<UpsertedProductVariants> {
    upsertProductVariantsCalls.add(request)
    delay(writeDelay)
    return when (upsertProductVariantsStatus) {
      200 -> Success(UpsertedProductVariants(upserted = request.productVariants.size, deleted = 0))
      else -> Failure(rejected(upsertProductVariantsStatus, """{"error":"forced fail","code":"VariantError","trace_id":"fake-upsert"}"""))
    }
  }

  override suspend fun deleteProductVariants(shopifySubdomain: String, productRef: ShopifyProductRef): MonolithResult<Int> {
    deleteProductVariantsCalls.add(DeleteProductVariantsCall(shopifySubdomain, productRef))
    delay(writeDelay)
    return when (deleteProductVariantsStatus) {
      200 -> Success(deleteProductVariantsDeleted)
      else -> Failure(rejected(deleteProductVariantsStatus, """{"error":"forced fail","code":"VariantError","trace_id":"fake-delete"}"""))
    }
  }

  override suspend fun postShopifyAccessProblem(request: ShopifyAccessProblemRequest): MonolithResult<ShopifyAccessProblemResponse> {
    postShopifyAccessProblemCalls.add(request)
    delay(writeDelay)
    if (postShopifyAccessProblemTransportFailure) return Failure(MonolithError.Transport("forced transport failure"))
    return when (postShopifyAccessProblemStatus) {
      200 -> Success(ShopifyAccessProblemResponse(storeId = 1L, firstReport = true))
      404 -> Failure(rejected(404, """{"error":"Store not found.","trace_id":"fake-problem"}"""))
      else -> Failure(rejected(postShopifyAccessProblemStatus, """{"error":"forced fail","trace_id":"fake-problem"}"""))
    }
  }


  override suspend fun postStoreUninstall(request: StoreUninstallRequest): MonolithResult<StoreUninstallResponse> {
    postStoreUninstallCalls.add(request)
    postStoreUninstallMeanwhile()
    delay(writeDelay)
    return when (postStoreUninstallStatus) {
      200 -> Success(StoreUninstallResponse(storeId = 1L, disconnected = postStoreUninstallDisconnected))
      else -> Failure(rejected(postStoreUninstallStatus, """{"error":"forced fail","trace_id":"fake-uninstall"}"""))
    }
  }

  override suspend fun postStorePrivacyRequest(request: StorePrivacyRequestRequest): MonolithResult<StorePrivacyRequestResponse> {
    postStorePrivacyRequestCalls.add(request)
    delay(writeDelay)
    if (postStorePrivacyRequestTransportFailure) return Failure(MonolithError.Transport("forced transport failure"))
    return when (postStorePrivacyRequestStatus) {
      200 -> Success(StorePrivacyRequestResponse(shopifyPrivacyRequestId = 1L, storeId = 1L))
      else -> Failure(rejected(postStorePrivacyRequestStatus, """{"error":"forced fail","trace_id":"fake-privacy"}"""))
    }
  }

  override suspend fun putPendingInstallation(request: PendingInstallationRequest): MonolithResult<PendingInstallation> {
    putPendingInstallationCalls.add(request)
    if (putPendingInstallationTransportFailure) return Failure(MonolithError.Transport("forced transport failure"))
    return when (putPendingInstallationStatus) {
      200 -> Success(PendingInstallation(claimed = false))
      else -> Failure(rejected(putPendingInstallationStatus, """{"error":"forced fail","trace_id":"fake-pending"}"""))
    }
  }

  override suspend fun getPendingInstallation(shopifySubdomain: String): MonolithResult<PendingInstallation?> {
    getPendingInstallationCalls.add(shopifySubdomain)
    if (getPendingInstallationTransportFailure) return Failure(MonolithError.Transport("forced transport failure"))
    return Success(pendingInstallation)
  }

  private fun rejected(status: Int, rawBody: String): MonolithError.Rejected {
    val (message, parsed) = monolithError(status, rawBody)
    return MonolithError.Rejected(status, message, parsed)
  }

  override fun clear() {
    createOrderCalls.clear()
    putStoreApiKeyCalls.clear()
    getStoreCalls.clear()
    upsertProductVariantsCalls.clear()
    deleteProductVariantsCalls.clear()
    postShopifyAccessProblemCalls.clear()
    postStoreUninstallCalls.clear()
    postStorePrivacyRequestCalls.clear()
    putPendingInstallationCalls.clear()
    getPendingInstallationCalls.clear()
    putPendingInstallationStatus = 200
    putPendingInstallationTransportFailure = false
    pendingInstallation = null
    getPendingInstallationTransportFailure = false
    createOrderStatus = 200
    createOrderErrorBody = null
    putStoreApiKeyStatus = 200
    putStoreApiKeyStoreId = 1L
    putStoreApiKeyErrorBody = null
    putStoreApiKeyTransportFailure = false
    getStoreReturnsNotFound = false
    getStoreTransportFailure = false
    getStoreToken = ShopifyAdminToken("shpat_fake")
    getStoreTokenExpiresAt = null
    getStoreRejectionStatus = null
    upsertProductVariantsStatus = 200
    deleteProductVariantsStatus = 200
    deleteProductVariantsDeleted = 1
    postShopifyAccessProblemStatus = 200
    postShopifyAccessProblemTransportFailure = false
    postStoreUninstallStatus = 200
    postStoreUninstallDisconnected = true
    postStoreUninstallMeanwhile = {}
    postStorePrivacyRequestStatus = 200
    postStorePrivacyRequestTransportFailure = false
    writeDelay = Duration.ZERO
    putStoreApiKeyDelay = Duration.ZERO
  }

}
