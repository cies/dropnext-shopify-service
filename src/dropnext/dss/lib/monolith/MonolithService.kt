package dropnext.dss.lib.monolith

import dev.forkhandles.result4k.Result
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
import java.time.Instant


/** Outbound calls to the main backend (monolith). Path constants in [OutBoundMonolithPaths]. */
interface MonolithService {
  /**
   * `POST` to [OutBoundMonolithPaths.orders] — only from Shopify order webhooks. Body is exactly
   * [CreateShopifyOrderRequest] (those top-level JSON keys — no extras). A `409` means the monolith
   * already has the order and is a success ([CreateOrderOutcome.AlreadyExisted]).
   */
  suspend fun postCreateOrder(request: CreateShopifyOrderRequest): MonolithResult<CreateOrderOutcome>

  /** `PUT` to [OutBoundMonolithPaths.storesApiKey] — persist the Shopify access token after OAuth installation. */
  suspend fun putStoreApiKey(request: UpdateStoreApiKeyRequest): MonolithResult<StoreId>

  /** `GET` to [OutBoundMonolithPaths.stores] with `?shopify_subdomain=…`; a successful `null` means the monolith knows no such store. */
  suspend fun getStore(shopifySubdomain: String): MonolithResult<MonolithStore?>

  /**
   * `POST` to [OutBoundMonolithPaths.productVariants] — upsert product variants from a Shopify products/create or
   * products/update webhook. Answers what the monolith wrote, the variants a complete request replaced included.
   */
  suspend fun upsertProductVariants(request: UpsertProductVariantsRequest): MonolithResult<UpsertedProductVariants>

  /**
   * `DELETE` to [OutBoundMonolithPaths.productVariants] with `?shopify_subdomain=…&shopify_product_ref=…` — soft-delete the
   * variants of a product that no longer exists in Shopify. Answers the deleted count.
   */
  suspend fun deleteProductVariants(shopifySubdomain: String, productRef: ShopifyProductRef): MonolithResult<Int>

  /**
   * `POST` to [OutBoundMonolithPaths.storesShopifyAccessProblems] — Shopify refused the token or a scope for a store, so
   * the monolith can flag it and tell the retailer. A store the monolith does not know is a `404` [MonolithError.Rejected].
   */
  suspend fun postShopifyAccessProblem(request: ShopifyAccessProblemRequest): MonolithResult<ShopifyAccessProblemResponse>

  /**
   * `POST` to [OutBoundMonolithPaths.storesUninstalls] — the app was uninstalled from a shop, so the monolith
   * disconnects its store. Idempotent: a redelivery, a stale uninstall and an unknown shop are a `200` too, answered
   * `disconnected: false`.
   */
  suspend fun postStoreUninstall(request: StoreUninstallRequest): MonolithResult<StoreUninstallResponse>

  /**
   * `POST` to [OutBoundMonolithPaths.storesPrivacyRequests] — Shopify sent a compliance webhook, which the monolith
   * records before it answers. Idempotent by `shopify_webhook_ref`: a redelivery is a `200` with the first recording's ids.
   */
  suspend fun postStorePrivacyRequest(request: StorePrivacyRequestRequest): MonolithResult<StorePrivacyRequestResponse>

  /**
   * `PUT` to [OutBoundMonolithPaths.pendingInstallations] — the public app's OAuth callback hands over an install that
   * no store holds yet, which the monolith keeps until a signed-in retailer user claims it. An upsert by the shop's ref.
   */
  suspend fun putPendingInstallation(request: PendingInstallationRequest): MonolithResult<PendingInstallation>

  /**
   * `GET` to [OutBoundMonolithPaths.pendingInstallations] with `?shopify_subdomain=…`, for the embedded page; a
   * successful `null` means the monolith holds no install of the shop.
   */
  suspend fun getPendingInstallation(shopifySubdomain: String): MonolithResult<PendingInstallation?>
}

/** An install of the public app the monolith holds; [claimed] is whether a retailer was assigned to it. */
data class PendingInstallation(val claimed: Boolean)

/** What every [MonolithService] call returns. */
typealias MonolithResult<T> = Result<T, MonolithError>

/**
 * Why a monolith call produced no answer, in the distinctions a caller can act on: did the monolith
 * answer at all, and could the answer be read? A [Transport] failure is worth retrying; a [Rejected]
 * request gets the same answer next time; an [Undecodable] success is a contract drift or a proxy
 * page, and a human has to look.
 */
sealed interface MonolithError {
  val message: String

  /** No answer: connection refused, timeout, … (after the client's own retries). */
  data class Transport(override val message: String) : MonolithError

  /** The monolith answered with a non-success status; [body] carries its parsed error envelope, including its own trace id. */
  data class Rejected(val status: Int, override val message: String, val body: MonolithErrorBody) : MonolithError

  /** A success status whose body is not the DTO the contract promises; [detail] is the decoder's complaint, never the body. */
  data class Undecodable(val status: Int, val detail: String) : MonolithError {
    override val message: String get() = "unreadable $status body: $detail"
  }
}

/** A short, countable name for the failure, for a `key=value` log field; the counterpart of `ShopifyError.errorLabel`. */
val MonolithError.errorLabel: String
  get() = when (this) {
    is MonolithError.Transport -> "monolith_transport"
    is MonolithError.Rejected -> "monolith_$status"
    is MonolithError.Undecodable -> "monolith_undecodable"
  }

enum class CreateOrderOutcome { Created, AlreadyExisted }

/** The rows an upsert inserted or updated, and the variants a complete one soft-deleted (`0` for any other). */
data class UpsertedProductVariants(val upserted: Int, val deleted: Int)

data class MonolithStore(
  val storeId: StoreId,
  val shopifyShopRef: ShopifyShopRef,
  val apiKey: ShopifyAdminToken?,
  /** When [apiKey] expires; null for a non-expiring token, and for none. */
  val apiKeyExpiresAt: Instant?,
)
