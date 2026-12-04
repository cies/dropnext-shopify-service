package dropnext.dss.lib.monolith

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.contract.ProductStatus
import dropnext.dss.contract.ProductVariantItem
import dropnext.dss.contract.ShopifyAccessProblemKind
import dropnext.dss.contract.ShopifyAccessProblemRequest
import dropnext.dss.contract.ShopifyAccessProblemResponse
import dropnext.dss.contract.ShopifyPrivacyRequestTopic
import dropnext.dss.contract.PendingInstallationRequest
import dropnext.dss.contract.StorePrivacyRequestRequest
import dropnext.dss.contract.StorePrivacyRequestResponse
import dropnext.dss.contract.StoreUninstallRequest
import dropnext.dss.contract.StoreUninstallResponse
import dropnext.dss.contract.UpdateStoreApiKeyRequest
import dropnext.dss.contract.UpsertProductVariantsRequest
import dropnext.dss.domain.DssToMonolithApiKey
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.domain.ShopifyProductRef
import dropnext.dss.domain.ShopifyShopRef
import dropnext.dss.domain.StoreId
import dropnext.dss.lib.json.MonolithJson
import dropnext.dss.lib.ktor.createMonolithHttpClient
import dropnext.dss.testutil.fake.FakeFlakyServer
import dropnext.dss.testutil.fake.FakeMonolithHttpServer
import dropnext.dss.testutil.fixture.TEST_DSS_TO_MONOLITH_API_KEY
import dropnext.dss.testutil.fixture.minimalOrder
import dropnext.dss.testutil.helper.failureReason
import dropnext.dss.testutil.helper.orderToCreateShopifyOrderRequest
import dropnext.dss.testutil.helper.successValue
import dropnext.dss.testutil.helper.testHttpClient
import dropnext.dss.testutil.helper.withFakeMonolithServer
import io.ktor.callid.withCallId
import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test


class HttpMonolithServiceTest {

  /** A monolith per test, started and stopped by the shared helper: no lifecycle pair and nothing to reset between them. */
  private fun withMonolith(block: suspend (FakeMonolithHttpServer, HttpClient, String) -> Unit) =
    withFakeMonolithServer { server, baseUrl ->
      val httpClient = testHttpClient()
      try {
        runBlocking { block(server, httpClient, baseUrl) }
      } finally {
        httpClient.close()
      }
    }

  private fun service(
    httpClient: HttpClient,
    baseUrl: String,
    apiPrefix: String? = null,
    apiKey: DssToMonolithApiKey = DssToMonolithApiKey(TEST_DSS_TO_MONOLITH_API_KEY),
  ): HttpMonolithService =
    HttpMonolithService(
      httpClient = httpClient,
      baseUrl = baseUrl,
      apiPathPrefix = apiPrefix,
      apiKey = apiKey,
    )

  private fun rejectedOrNull(result: MonolithResult<*>): MonolithError.Rejected? =
    ((result as? Failure)?.reason as? MonolithError.Rejected)

  // ---------- postCreateOrder ----------

  @Test
  fun `postCreateOrder answers Created on 200`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"shopify_order_ref":1001}""")
    val req = orderToCreateShopifyOrderRequest("acme", minimalOrder())
    val result = service(httpClient, baseUrl).postCreateOrder(req)
    assert(result == Success(CreateOrderOutcome.Created))
    val recorded = server.requests.single()
    assert(recorded.method == "POST")
    assert(recorded.path == "/orders")
    assert(recorded.contentType()?.startsWith("application/json") == true)
  }

  @Test
  fun `postCreateOrder treats 409 as AlreadyExisted (idempotent duplicate)`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.Conflict, """{"error":"Order already exists."}""")
    val req = orderToCreateShopifyOrderRequest("acme", minimalOrder())
    assert(service(httpClient, baseUrl).postCreateOrder(req) == Success(CreateOrderOutcome.AlreadyExisted))
  }

  @Test
  fun `postCreateOrder maps non-2xx, non-409 to Rejected with parsed body`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.BadRequest, """{"error":"bad","code":"InvalidOrder","trace_id":"t-1"}""")
    val req = orderToCreateShopifyOrderRequest("acme", minimalOrder())
    val rejected = rejectedOrNull(service(httpClient, baseUrl).postCreateOrder(req))
    assert(rejected != null)
    assert(rejected!!.status == 400)
    assert(rejected.message == "bad")
    assert(rejected.body.monolithTraceId == "t-1")
  }

  @Test
  fun `postCreateOrder answers Transport on connection failure`() = withMonolith { server, httpClient, baseUrl ->
    // A server that accepts and then resets, rather than a just-freed port that another test's
    // `port = 0` bind could claim between the close and the connect.
    FakeFlakyServer().use { unreachable ->
      val deadService = HttpMonolithService(httpClient, unreachable.baseUrl, null, DssToMonolithApiKey(TEST_DSS_TO_MONOLITH_API_KEY))
      val req = orderToCreateShopifyOrderRequest("acme", minimalOrder())
      val result = deadService.postCreateOrder(req)
      assert(result is Failure)
      assert(result.failureReason() is MonolithError.Transport)
    }
  }

  /**
   * A monolith that does not answer in time makes the client throw a timeout. Only because that is an `IOException` is
   * it a transport failure, which the caller answers with a `502`, rather than an escaped exception and a `500`.
   */
  @Test
  fun `a call that times out is Transport`() = runBlocking {
    FakeFlakyServer(stallFirstConnections = Int.MAX_VALUE).use { hung ->
      val baseClient = testHttpClient()
      val monolithClient = createMonolithHttpClient(baseClient, requestTimeoutMillis = 300)
      try {
        val result = HttpMonolithService(monolithClient, hung.baseUrl, null, DssToMonolithApiKey(TEST_DSS_TO_MONOLITH_API_KEY)).getStore("acme")
        assert(result.failureReason() is MonolithError.Transport)
      } finally {
        monolithClient.close()
        baseClient.close()
      }
    }
  }

  // ---------- postStoreUninstall ----------

  private val uninstall = StoreUninstallRequest(
    shopifySubdomain = "acme",
    uninstalledAt = "2026-11-13T09:30:00Z",
    shopifyWebhookRef = "wh-uninstall",
    shopifyShopRef = 548380009L,
  )

  @Test
  fun `postStoreUninstall sends the uninstall as the contract's JSON and decodes the answer`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":42,"disconnected":true}""")
    val result = service(httpClient, baseUrl).postStoreUninstall(uninstall)
    assert(result == Success(StoreUninstallResponse(storeId = 42L, disconnected = true)))
    val recorded = server.requests.single()
    assert(recorded.method == "POST")
    assert(recorded.path == "/stores/uninstalls")
    val body = MonolithJson.parseToJsonElement(recorded.body).jsonObject
    assert(body["shopify_subdomain"]!!.jsonPrimitive.content == "acme")
    assert(body["shopify_shop_ref"]!!.jsonPrimitive.content == "548380009")
    assert(body["uninstalled_at"]!!.jsonPrimitive.content == "2026-11-13T09:30:00Z")
    assert(body["shopify_webhook_ref"]!!.jsonPrimitive.content == "wh-uninstall")
  }

  /** A shop the monolith does not know is done too: no store, nothing disconnected. */
  @Test
  fun `postStoreUninstall decodes the answer for a shop the monolith does not know`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":null,"disconnected":false}""")
    val result = service(httpClient, baseUrl).postStoreUninstall(uninstall.copy(shopifyShopRef = null))
    assert(result == Success(StoreUninstallResponse(storeId = null, disconnected = false)))
  }

  @Test
  fun `postStoreUninstall on 409 is Rejected with the monolith's message`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.Conflict, """{"error":"The store of the subdomain holds another Shopify shop.","trace_id":"t-409"}""")
    val rejected = rejectedOrNull(service(httpClient, baseUrl).postStoreUninstall(uninstall))
    assert(rejected?.status == 409)
    assert(rejected?.body?.monolithTraceId == "t-409")
  }

  // ---------- postStorePrivacyRequest ----------

  private val privacyRequest = StorePrivacyRequestRequest(
    topic = ShopifyPrivacyRequestTopic.CUSTOMERS_DATA_REQUEST,
    shopifyShopDomain = "acme.myshopify.com",
    shopifyShopRef = 548380009L,
    shopifyWebhookRef = "wh-privacy",
    shopifyOrderRefs = listOf(1001L, 1002L),
    shopifyDataRequestRef = 9001L,
  )

  @Test
  fun `postStorePrivacyRequest sends every field as the contract's JSON and decodes the answer`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"shopify_privacy_request_id":7,"store_id":42}""")
    val result = service(httpClient, baseUrl).postStorePrivacyRequest(privacyRequest)
    assert(result == Success(StorePrivacyRequestResponse(shopifyPrivacyRequestId = 7L, storeId = 42L)))
    val recorded = server.requests.single()
    assert(recorded.method == "POST")
    assert(recorded.path == "/stores/privacy-requests")
    assert(recorded.contentType()?.startsWith("application/json") == true)
    val body = MonolithJson.parseToJsonElement(recorded.body).jsonObject
    assert(body["topic"]!!.jsonPrimitive.content == "customers_data_request")
    assert(body["shopify_shop_domain"]!!.jsonPrimitive.content == "acme.myshopify.com")
    assert(body["shopify_shop_ref"]!!.jsonPrimitive.content == "548380009")
    assert(body["shopify_webhook_ref"]!!.jsonPrimitive.content == "wh-privacy")
    assert(body["shopify_order_refs"]!!.jsonArray.map { it.jsonPrimitive.content } == listOf("1001", "1002"))
    assert(body["shopify_data_request_ref"]!!.jsonPrimitive.content == "9001")
  }

  /** A shop the monolith does not know is recorded all the same, without a store. */
  @Test
  fun `postStorePrivacyRequest decodes the answer for a shop the monolith does not know`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"shopify_privacy_request_id":8,"store_id":null}""")
    val request = privacyRequest.copy(
      topic = ShopifyPrivacyRequestTopic.SHOP_REDACT, shopifyOrderRefs = emptyList(), shopifyDataRequestRef = null,
    )
    val result = service(httpClient, baseUrl).postStorePrivacyRequest(request)
    assert(result == Success(StorePrivacyRequestResponse(shopifyPrivacyRequestId = 8L, storeId = null)))
    val body = MonolithJson.parseToJsonElement(server.requests.single().body).jsonObject
    assert(body["topic"]!!.jsonPrimitive.content == "shop_redact")
    assert(body["shopify_order_refs"]!!.jsonArray.isEmpty())
  }

  @Test
  fun `postStorePrivacyRequest on 400 is Rejected with the monolith's message`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.BadRequest, """{"error":"A shop_redact names no orders.","trace_id":"t-400"}""")
    val rejected = rejectedOrNull(service(httpClient, baseUrl).postStorePrivacyRequest(privacyRequest))
    assert(rejected?.status == 400)
    assert(rejected?.body?.monolithTraceId == "t-400")
  }

  // ---------- putPendingInstallation and getPendingInstallation ----------

  private val pendingInstallationRequest = PendingInstallationRequest(
    shopifyShopDomain = "acme.myshopify.com",
    shopifyShopRef = 548380009L,
    shopName = "Acme Apparel",
    shopCountryCode = "US",
    apiKey = "shpat_pending",
    refreshToken = "shprt_pending",
    expiresIn = 3600L,
    refreshTokenExpiresIn = 7776000L,
    grantedAccessScopes = listOf("read_orders"),
    missingAccessScopes = listOf("read_products"),
  )

  @Test
  fun `putPendingInstallation sends every field as the contract's JSON and decodes the answer`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"shopify_shop_domain":"acme.myshopify.com","claimed":true}""")
    val result = service(httpClient, baseUrl).putPendingInstallation(pendingInstallationRequest)
    assert(result == Success(PendingInstallation(claimed = true)))
    val recorded = server.requests.single()
    assert(recorded.method == "PUT")
    assert(recorded.path == "/pending-installations")
    val body = MonolithJson.parseToJsonElement(recorded.body).jsonObject
    assert(body["shopify_shop_domain"]!!.jsonPrimitive.content == "acme.myshopify.com")
    assert(body["shopify_shop_ref"]!!.jsonPrimitive.content == "548380009")
    assert(body["shop_name"]!!.jsonPrimitive.content == "Acme Apparel")
    assert(body["shop_country_code"]!!.jsonPrimitive.content == "US")
    assert(body["api_key"]!!.jsonPrimitive.content == "shpat_pending")
    assert(body["refresh_token"]!!.jsonPrimitive.content == "shprt_pending")
    assert(body["expires_in"]!!.jsonPrimitive.content == "3600")
    assert(body["refresh_token_expires_in"]!!.jsonPrimitive.content == "7776000")
    assert(body["granted_access_scopes"]!!.jsonArray.map { it.jsonPrimitive.content } == listOf("read_orders"))
    assert(body["missing_access_scopes"]!!.jsonArray.map { it.jsonPrimitive.content } == listOf("read_products"))
  }

  @Test
  fun `putPendingInstallation on 400 is Rejected with the monolith's message`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.BadRequest, """{"error":"shopify_shop_domain is not a myshopify.com domain.","trace_id":"t-p"}""")
    val rejected = rejectedOrNull(service(httpClient, baseUrl).putPendingInstallation(pendingInstallationRequest))
    assert(rejected?.status == 400)
    assert(rejected?.body?.monolithTraceId == "t-p")
  }

  @Test
  fun `getPendingInstallation asks by subdomain and decodes the answer`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"shopify_shop_domain":"acme.myshopify.com","claimed":false}""")
    val result = service(httpClient, baseUrl).getPendingInstallation("acme")
    assert(result == Success(PendingInstallation(claimed = false)))
    val recorded = server.requests.single()
    assert(recorded.method == "GET")
    assert(recorded.path == "/pending-installations")
    assert(recorded.query["shopify_subdomain"] == listOf("acme"))
  }

  @Test
  fun `getPendingInstallation answers none for the monolith's 404, and no answer for a router's`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.NotFound, """{"error":"No install of the shop is pending.","trace_id":"t-404"}""")
    server.enqueue(HttpStatusCode.NotFound, "<html>Not Found</html>")
    val none = service(httpClient, baseUrl).getPendingInstallation("acme")
    val routers = service(httpClient, baseUrl).getPendingInstallation("acme")
    assert(none == Success(null))
    assert(rejectedOrNull(routers)?.status == 404)
  }

  // ---------- postShopifyAccessProblem ----------

  private val accessProblem = ShopifyAccessProblemRequest(
    shopifySubdomain = "acme",
    kind = ShopifyAccessProblemKind.ACCESS_SCOPE_MISSING,
    missingAccessScopes = listOf("read_orders", "write_fulfillments"),
    observedDuring = "orders/create webhook",
    observedAt = "2026-11-04T12:00:00Z",
  )

  @Test
  fun `postShopifyAccessProblem sends the report as the contract's JSON and decodes the answer`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":42,"first_report":true}""")
    val result = service(httpClient, baseUrl).postShopifyAccessProblem(accessProblem)
    assert(result == Success(ShopifyAccessProblemResponse(storeId = 42L, firstReport = true)))
    val recorded = server.requests.single()
    assert(recorded.method == "POST")
    assert(recorded.path == "/stores/shopify-access-problems")
    assert(recorded.contentType()?.startsWith("application/json") == true)
    val body = MonolithJson.parseToJsonElement(recorded.body).jsonObject
    assert(body["shopify_subdomain"]!!.jsonPrimitive.content == "acme")
    assert(body["kind"]!!.jsonPrimitive.content == "access_scope_missing")
    assert(body["missing_access_scopes"]!!.jsonArray.map { it.jsonPrimitive.content } == listOf("read_orders", "write_fulfillments"))
    assert(body["observed_during"]!!.jsonPrimitive.content == "orders/create webhook")
    assert(body["observed_at"]!!.jsonPrimitive.content == "2026-11-04T12:00:00Z")
  }

  @Test
  fun `postShopifyAccessProblem encodes a rejected token's kind`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":42,"first_report":false}""")
    val request = accessProblem.copy(kind = ShopifyAccessProblemKind.TOKEN_REJECTED, missingAccessScopes = emptyList())
    val result = service(httpClient, baseUrl).postShopifyAccessProblem(request)
    assert(result.successValue().firstReport == false)
    val body = MonolithJson.parseToJsonElement(server.requests.single().body).jsonObject
    assert(body["kind"]!!.jsonPrimitive.content == "token_rejected")
    assert(body["missing_access_scopes"]!!.jsonArray.isEmpty())
  }

  @Test
  fun `postShopifyAccessProblem on 404 is Rejected with the monolith's message`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.NotFound, """{"error":"Store not found.","trace_id":"t-404"}""")
    val rejected = rejectedOrNull(service(httpClient, baseUrl).postShopifyAccessProblem(accessProblem))
    assert(rejected?.status == 404)
    assert(rejected?.message == "Store not found.")
    assert(rejected?.body?.monolithTraceId == "t-404")
  }

  @Test
  fun `postShopifyAccessProblem answers Transport on connection failure`() = withMonolith { _, httpClient, _ ->
    FakeFlakyServer().use { unreachable ->
      val deadService = HttpMonolithService(httpClient, unreachable.baseUrl, null, DssToMonolithApiKey(TEST_DSS_TO_MONOLITH_API_KEY))
      val result = deadService.postShopifyAccessProblem(accessProblem)
      assert(result.failureReason() is MonolithError.Transport)
    }
  }

  // ---------- putStoreApiKey ----------

  @Test
  fun `putStoreApiKey on 200 deserializes the storeId`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":42}""")
    val result =
      service(httpClient, baseUrl).putStoreApiKey(
        UpdateStoreApiKeyRequest(shopifySubdomain = "acme", shopifyShopRef = 99L, apiKey = "shpat_x"),
      )
    assert(result == Success(StoreId(42L)))
    val recorded = server.requests.single()
    assert(recorded.method == "PUT")
    assert(recorded.path == "/stores/api-key")
    assert("\"api_key\":\"shpat_x\"" in recorded.body)
  }

  /** The install's grant travels beside the token; a re-sent token carries `null` for both, which the monolith reads as "no news". */
  @Test
  fun `putStoreApiKey sends the granted and missing scopes, and null for a token without them`() = withMonolith { server, httpClient, baseUrl ->
    val monolith = service(httpClient, baseUrl)
    server.enqueue(HttpStatusCode.OK, """{"store_id":42}""")
    val withGrant = UpdateStoreApiKeyRequest(
      shopifySubdomain = "acme",
      shopifyShopRef = 99L,
      apiKey = "shpat_x",
      grantedAccessScopes = listOf("read_products"),
      missingAccessScopes = listOf("write_fulfillments"),
    )
    assert(monolith.putStoreApiKey(withGrant) == Success(StoreId(42L)))
    server.enqueue(HttpStatusCode.OK, """{"store_id":42}""")
    monolith.putStoreApiKey(UpdateStoreApiKeyRequest("acme", 99L, "shpat_x"))

    val (installed, resent) = server.requests.map { MonolithJson.parseToJsonElement(it.body).jsonObject }
    assert(installed["granted_access_scopes"]!!.jsonArray.map { it.jsonPrimitive.content } == listOf("read_products"))
    assert(installed["missing_access_scopes"]!!.jsonArray.map { it.jsonPrimitive.content } == listOf("write_fulfillments"))
    assert(resent["granted_access_scopes"] == JsonNull)
    assert(resent["missing_access_scopes"] == JsonNull)
  }

  /** A proxy's maintenance page or a drifted contract is an expected failure, not a bug to answer a 500 for. */
  @Test
  fun `putStoreApiKey sends an expiring token's refresh token and lifetimes`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":42}""")
    val request = UpdateStoreApiKeyRequest(
      shopifySubdomain = "acme",
      shopifyShopRef = 99L,
      apiKey = "shpat_x",
      refreshToken = "shprt_x",
      expiresIn = 3600L,
      refreshTokenExpiresIn = 7776000L,
    )
    service(httpClient, baseUrl).putStoreApiKey(request)
    val sent = MonolithJson.parseToJsonElement(server.requests.single().body).jsonObject
    assert(sent["refresh_token"]?.jsonPrimitive?.content == "shprt_x")
    assert(sent["expires_in"]?.jsonPrimitive?.content == "3600")
    assert(sent["refresh_token_expires_in"]?.jsonPrimitive?.content == "7776000")
  }

  @Test
  fun `putStoreApiKey on a 200 with an unreadable body is Undecodable, not an exception`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, "<html>maintenance</html>")
    val result = service(httpClient, baseUrl).putStoreApiKey(UpdateStoreApiKeyRequest("acme", 99L, "shpat_x"))
    val error = result.failureReason()
    assert(error is MonolithError.Undecodable)
    assert((error as MonolithError.Undecodable).status == 200)
    assert("<html>" !in error.message)
  }

  /**
   * A contract that drifted answers well-formed JSON of the wrong shape, which fails in the decoder rather than the
   * parser. The complaint names what is missing and carries nothing of the body, which may hold what the log must not.
   */
  @Test
  fun `putStoreApiKey on a 200 whose JSON lacks store_id is Undecodable`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"storeId":42,"note":"not-for-the-log"}""")
    val result = service(httpClient, baseUrl).putStoreApiKey(UpdateStoreApiKeyRequest("acme", 99L, "shpat_x"))
    val error = result.failureReason()
    assert(error is MonolithError.Undecodable)
    assert((error as MonolithError.Undecodable).status == 200)
    assert("store_id" in error.detail)
    assert("not-for-the-log" !in error.detail)
  }

  @Test
  fun `every request asks the monolith for JSON`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":42}""")
    service(httpClient, baseUrl).putStoreApiKey(UpdateStoreApiKeyRequest("acme", 99L, "shpat_x"))
    assert(server.requests.single().headers["Accept"] == listOf("application/json"))
  }

  @Test
  fun `putStoreApiKey on 500 is Rejected`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.InternalServerError, """{"error":"boom"}""")
    val result = service(httpClient, baseUrl).putStoreApiKey(UpdateStoreApiKeyRequest("acme", 99L, "shpat_x"))
    assert(rejectedOrNull(result)?.status == 500)
  }

  // ---------- getStore ----------

  @Test
  fun `getStore on 200 deserializes the StoreResponse`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":1,"shopify_shop_ref":99,"api_key":"shpat_x","api_key_expires_at":null}""")
    val result = service(httpClient, baseUrl).getStore("acme")
    assert(result == Success(MonolithStore(StoreId(1L), ShopifyShopRef(99L), ShopifyAdminToken("shpat_x"), apiKeyExpiresAt = null)))
    val recorded = server.requests.single()
    assert(recorded.method == "GET")
    assert(recorded.path == "/stores")
    assert(recorded.query["shopify_subdomain"] == listOf("acme"))
  }

  @Test
  fun `getStore on 200 without a token answers a store without one`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":1,"shopify_shop_ref":99,"api_key":null,"api_key_expires_at":null}""")
    assert(service(httpClient, baseUrl).getStore("acme") == Success(MonolithStore(StoreId(1L), ShopifyShopRef(99L), null, null)))
  }

  @Test
  fun `getStore on 200 answers when an expiring token expires`() = withMonolith { server, httpClient, baseUrl ->
    val body = """{"store_id":1,"shopify_shop_ref":99,"api_key":"shpat_x","api_key_expires_at":"2026-12-03T13:00:00Z"}"""
    server.enqueue(HttpStatusCode.OK, body)
    val store = service(httpClient, baseUrl).getStore("acme").successValue()
    assert(store?.apiKeyExpiresAt == Instant.parse("2026-12-03T13:00:00Z"))
  }

  /** Cached as a token that never expires, it would be handed out past its hour. */
  @Test
  fun `getStore on 200 with an expiry that is no point in time is Undecodable`() = withMonolith { server, httpClient, baseUrl ->
    val body = """{"store_id":1,"shopify_shop_ref":99,"api_key":"shpat_x","api_key_expires_at":"in an hour"}"""
    server.enqueue(HttpStatusCode.OK, body)
    val failure = service(httpClient, baseUrl).getStore("acme").failureReason()
    assert(failure is MonolithError.Undecodable)
    assert("shpat_x" !in failure.message)
  }

  @Test
  fun `getStore on 404 is a successful null`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.NotFound, """{"error":"missing"}""")
    assert(service(httpClient, baseUrl).getStore("acme") == Success(null))
  }

  @Test
  fun `getStore on 500 is Rejected`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.InternalServerError, """{"error":"boom"}""")
    assert(rejectedOrNull(service(httpClient, baseUrl).getStore("acme"))?.status == 500)
  }

  // ---------- upsertProductVariants ----------

  @Test
  fun `upsertProductVariants on 200 answers the upserted and deleted counts`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"upserted":3,"deleted":1}""")
    val request =
      UpsertProductVariantsRequest(shopifySubdomain = "acme", productVariants = listOf(sampleVariantItem()))
    val result = service(httpClient, baseUrl).upsertProductVariants(request)
    assert(result == Success(UpsertedProductVariants(upserted = 3, deleted = 1)))
    val recorded = server.requests.single()
    assert(recorded.method == "POST")
    assert(recorded.path == "/product-variants")
  }

  @Test
  fun `upsertProductVariants on 502 is Rejected`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.BadGateway, "")
    val result = service(httpClient, baseUrl).upsertProductVariants(UpsertProductVariantsRequest("acme", listOf(sampleVariantItem())))
    assert(rejectedOrNull(result)?.status == 502)
  }

  // ---------- deleteProductVariants ----------

  @Test
  fun `deleteProductVariants on 200 answers the deleted count`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"deleted":2}""")
    val result =
      service(httpClient, baseUrl).deleteProductVariants("acme", ShopifyProductRef(8000000001L))
    assert(result == Success(2))
    val recorded = server.requests.single()
    assert(recorded.method == "DELETE")
    assert(recorded.path == "/product-variants")
    assert(recorded.query == mapOf("shopify_subdomain" to listOf("acme"), "shopify_product_ref" to listOf("8000000001")))
    // A body on a `DELETE` has no defined meaning, and an intermediary may drop it or refuse the request.
    assert(recorded.body == "")
    assert(recorded.contentType() == null)
  }

  @Test
  fun `deleteProductVariants on 500 is Rejected`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.InternalServerError, """{"error":"nope"}""")
    val result = service(httpClient, baseUrl).deleteProductVariants("acme", ShopifyProductRef(1L))
    assert(rejectedOrNull(result)?.status == 500)
  }

  // ---------- the bodies as the monolith's parser sees them ----------

  /**
   * The body is the contract: snake_case keys and every nullable field written out, because the
   * monolith's parser treats a missing key and a `null` differently. Pinned key by key, so a
   * regenerated DTO or a changed `MonolithJson` fails here rather than in the monolith.
   */
  @Test
  fun `postCreateOrder sends the order as the contract's snake_case JSON with explicit nulls`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"shopify_order_ref":1001}""")
    service(httpClient, baseUrl).postCreateOrder(orderToCreateShopifyOrderRequest("acme", minimalOrder()))

    val sent = MonolithJson.parseToJsonElement(server.requests.single().body).jsonObject
    assert(
      sent.keys == setOf(
        "shopify_subdomain", "shopify_order_ref", "name",
        "created_at", "shipping_address", "line_items", "total_as_string", "currency", "email",
      ),
    )
    assert(sent["shopify_order_ref"]?.jsonPrimitive?.long == 1001L)
    assert(sent["email"] == JsonNull)
    assert(sent["total_as_string"]?.jsonPrimitive?.content == "39.98")
    val line = sent["line_items"]!!.jsonArray.single().jsonObject
    assert(
      line.keys == setOf(
        "shopify_line_item_ref", "shopify_variant_ref", "quantity",
        "snapshot_of_variant_title", "snapshot_of_product_title", "snapshot_of_price_as_string",
        "shopify_product_ref",
      ),
    )
    assert(line["shopify_product_ref"]?.jsonPrimitive?.content == "501")
    assert(line["snapshot_of_price_as_string"]?.jsonPrimitive?.content == "19.99")
    val address = sent["shipping_address"]!!.jsonObject
    assert(address["first_name"] == JsonNull)
    assert(address["country_code"]?.jsonPrimitive?.content == "")
  }

  @Test
  fun `upsertProductVariants sends every variant field in snake_case with explicit nulls`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"upserted":1,"deleted":0}""")
    val request = UpsertProductVariantsRequest(
      shopifySubdomain = "acme",
      productVariants = listOf(sampleVariantItem()),
      productVariantsComplete = true,
    )
    service(httpClient, baseUrl).upsertProductVariants(request)

    val sent = MonolithJson.parseToJsonElement(server.requests.single().body).jsonObject
    assert(sent.keys == setOf("shopify_subdomain", "product_variants", "product_variants_complete"))
    assert(sent["product_variants_complete"]?.jsonPrimitive?.content == "true")
    val variant = sent["product_variants"]!!.jsonArray.single().jsonObject
    assert(
      variant.keys == setOf(
        "shopify_variant_ref", "shopify_product_ref", "product_title", "product_description", "product_vendor",
        "product_type", "product_tags", "product_status", "product_images", "product_published_at",
        "product_created_at", "product_updated_at", "title", "sku", "price_as_string", "price_currency",
        "selected_options", "image_url",
      ),
    )
    assert(variant["product_status"]?.jsonPrimitive?.content == "active")
    assert(variant["sku"] == JsonNull)
    assert(variant["product_published_at"] == JsonNull)
    assert(variant["price_as_string"]?.jsonPrimitive?.content == "19.95")
  }

  // ---------- MonolithErrorBody integration ----------


  @Test
  fun `monolith trace_id is parsed and propagated through the rejection`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(
      HttpStatusCode.InternalServerError,
      """{"error":"backend boom","code":"InternalError","trace_id":"mt-9bf3"}""",
    )
    val req = orderToCreateShopifyOrderRequest("acme", minimalOrder())
    val rejected = rejectedOrNull(service(httpClient, baseUrl).postCreateOrder(req))
    assert(rejected != null)
    assert(rejected!!.status == 500)
    assert(rejected.message == "backend boom")
    assert(rejected.body.monolithTraceId == "mt-9bf3")
    assert(rejected.body.code == "InternalError")
  }

  @Test
  fun `monolith trace_id is parsed for getStore errors too`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(
      HttpStatusCode.InternalServerError,
      """{"error":"unavailable","code":"DbDown","trace_id":"mt-store"}""",
    )
    assert(rejectedOrNull(service(httpClient, baseUrl).getStore("acme"))?.body?.monolithTraceId == "mt-store")
  }

  // ---------- url composition & headers ----------

  @Test
  fun `apiPathPrefix is inserted between baseUrl and path`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":1,"shopify_shop_ref":99,"api_key":null}""")
    service(httpClient, baseUrl, apiPrefix = "api/v1").getStore("acme")
    assert(server.requests.single().path == "/api/v1/stores")
  }

  @Test
  fun `apiPathPrefix with surrounding slashes is normalized`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":1,"shopify_shop_ref":99,"api_key":null}""")
    service(httpClient, baseUrl, apiPrefix = "/api/v1/").getStore("acme")
    assert(server.requests.single().path == "/api/v1/stores")
  }

  /** The monolith binds its whole DSS API behind the bearer, so a request without it is a `401` whatever it asks. */
  @Test
  fun `every request carries the key as a bearer token`() = withMonolith { server, httpClient, baseUrl ->
    val monolith = service(httpClient, baseUrl)
    server.enqueue(HttpStatusCode.OK, """{"shopify_order_ref":1001}""")
    monolith.postCreateOrder(orderToCreateShopifyOrderRequest("acme", minimalOrder()))
    server.enqueue(HttpStatusCode.OK, """{"store_id":42}""")
    monolith.putStoreApiKey(UpdateStoreApiKeyRequest("acme", 99L, "shpat_x"))
    server.enqueue(HttpStatusCode.OK, """{"store_id":1,"shopify_shop_ref":99,"api_key":null}""")
    monolith.getStore("acme")
    server.enqueue(HttpStatusCode.OK, """{"upserted":1,"deleted":0}""")
    monolith.upsertProductVariants(UpsertProductVariantsRequest("acme", listOf(sampleVariantItem())))
    server.enqueue(HttpStatusCode.OK, """{"deleted":1}""")
    monolith.deleteProductVariants("acme", ShopifyProductRef(1L))
    server.enqueue(HttpStatusCode.OK, """{"store_id":42,"first_report":true}""")
    monolith.postShopifyAccessProblem(accessProblem)
    assert(server.requests.size == 6)
    assert(server.requests.map { it.authorization() }.distinct() == listOf("Bearer $TEST_DSS_TO_MONOLITH_API_KEY"))
  }

  /**
   * Forwarding the trace id is the production client's job, not the service's: the server's `CallId` plugin
   * puts the id in the coroutine context and `createMonolithHttpClient` reads it from there. These two cases
   * pin the combination the service runs with.
   */
  @Test
  fun `the current trace id is forwarded as X-Trace-Id`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":1,"shopify_shop_ref":99,"api_key":null}""")
    withProductionClient(httpClient, baseUrl) { service -> withCallId("trace-42") { service.getStore("acme") } }
    assert(server.requests.single().headers["X-Trace-Id"] == listOf("trace-42"))
  }

  @Test
  fun `no X-Trace-Id is sent outside a request`() = withMonolith { server, httpClient, baseUrl ->
    server.enqueue(HttpStatusCode.OK, """{"store_id":1,"shopify_shop_ref":99,"api_key":null}""")
    withProductionClient(httpClient, baseUrl) { service -> service.getStore("acme") }
    assert(server.requests.single().headers["X-Trace-Id"] == null)
  }

  private suspend fun withProductionClient(
    httpClient: HttpClient,
    baseUrl: String,
    block: suspend (HttpMonolithService) -> Unit,
  ) {
    val monolithClient = createMonolithHttpClient(httpClient)
    try {
      block(HttpMonolithService(monolithClient, baseUrl, null, DssToMonolithApiKey(TEST_DSS_TO_MONOLITH_API_KEY)))
    } finally {
      monolithClient.close()
    }
  }

  private fun sampleVariantItem(): ProductVariantItem =
    ProductVariantItem(
      shopifyVariantRef = 1L,
      shopifyProductRef = 10L,
      productTitle = "T-Shirt",
      productDescription = "",
      productVendor = "",
      productType = "",
      productTags = emptyList(),
      productStatus = ProductStatus.ACTIVE,
      productImages = emptyList(),
      productPublishedAt = null,
      productCreatedAt = "2026-04-01T00:00:00Z",
      productUpdatedAt = "2026-04-01T00:00:00Z",
      title = "Default",
      sku = null,
      priceAsString = "19.95",
      priceCurrency = "USD",
      selectedOptions = emptyList(),
      imageUrl = null,
    )
}
