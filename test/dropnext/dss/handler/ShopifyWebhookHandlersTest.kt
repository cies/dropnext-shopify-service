package dropnext.dss.handler

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.boot.config.Config
import dropnext.dss.contract.ShopifyAccessProblemKind
import dropnext.dss.contract.ShopifyPrivacyRequestTopic
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.domain.ShopifyProductRef
import dropnext.dss.lib.shopify.graphql.HttpShopifyGraphqlServiceFactory
import dropnext.dss.lib.shopify.graphql.ShopProduct
import dropnext.dss.lib.shopify.graphql.ShopifyError
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlService
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlServiceFactory
import dropnext.dss.lib.shopify.token.InMemoryShopTokenStore
import dropnext.dss.lib.shopify.token.ShopLookup
import dropnext.dss.lib.slf4j.SHOPIFY_WEBHOOK_REF_MDC_KEY
import dropnext.dss.lib.slf4j.SHOP_MDC_KEY
import dropnext.dss.lib.slf4j.TOPIC_MDC_KEY
import dropnext.dss.path.Paths
import dropnext.dss.testutil.fake.FakeMonolithService
import dropnext.dss.testutil.fake.FakeShopifyGraphqlService
import dropnext.dss.testutil.fixture.ACME_SHOP
import dropnext.dss.testutil.fixture.TEST_APP_SECRET
import dropnext.dss.testutil.fixture.minimalOrder
import dropnext.dss.testutil.fixture.orderWithoutFulfillmentOrders
import dropnext.dss.testutil.fixture.sampleProduct
import dropnext.dss.testutil.fixture.testDependencies
import dropnext.dss.testutil.helper.GLOBAL_LOG_REGISTRY
import dropnext.dss.testutil.helper.MutableTimeSource
import dropnext.dss.testutil.helper.awaitUntil
import dropnext.dss.testutil.helper.base64HmacSha256
import dropnext.dss.testutil.helper.capturingLogs
import dropnext.dss.testutil.helper.mdcOf
import dropnext.dss.testutil.helper.withDssApp
import dropnext.dss.testutil.helper.withFakeShopifyServer
import dropnext.dss.workflow.resolveShopTokenFromMonolith
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock


/**
 * The inbound Shopify webhook through the production module: the HMAC gate, the topic routing and
 * the outbound effect. Signing happens here rather than through our own verifier, so a change to
 * `ShopifyHmacVerifierService` cannot make both sides agree on the wrong thing.
 */
class ShopifyWebhookHandlersTest {

  private val order1001Body = """{"id":1001,"admin_graphql_api_id":"gid://shopify/Order/1001","domain":"acme.myshopify.com"}"""

  /** A product delivery as subscribed, id-only: the product itself is loaded from Shopify. */
  private fun productBody(id: Long) = """{"id":$id,"admin_graphql_api_id":"gid://shopify/Product/$id","domain":"acme.myshopify.com"}"""

  @Test
  fun `rejects request with missing HMAC header as 401`() = withDssApp(testDependencies()) { client ->
    val r = client.post(Paths.webhooksShopify) {
      header("X-Shopify-Topic", "orders/create")
      setBody("""{"id":1}""")
    }
    assert(r.status == HttpStatusCode.Unauthorized)
  }

  @Test
  fun `bad HMAC on orders_create gates out monolith POST`() {
    val monolith = FakeMonolithService()
    withDssApp(testDependencies(monolith = monolith, shopify = FakeShopifyGraphqlService())) { client ->
      val r = client.post(Paths.webhooksShopify) {
        header("X-Shopify-Topic", "orders/create")
        header("X-Shopify-Shop-Domain", "acme.myshopify.com")
        header("X-Shopify-Hmac-Sha256", Base64.getEncoder().encodeToString(ByteArray(32)))
        setBody("""{"id":1001,"admin_graphql_api_id":"gid://shopify/Order/1001"}""")
      }
      assert(r.status == HttpStatusCode.Unauthorized)
      assert(monolith.createOrderCalls.isEmpty())
    }
  }

  /** A rotated app secret or a subscription another app left behind is invisible without this line. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `a failed HMAC is logged at warn without the signature or the body`() {
    val forgedSignature = Base64.getEncoder().encodeToString(ByteArray(32))
    val lines = capturingLogs {
      withDssApp(testDependencies()) { client ->
        val r = client.post(Paths.webhooksShopify) {
          header("X-Shopify-Topic", "orders/create")
          header("X-Shopify-Shop-Domain", "acme.myshopify.com")
          header("X-Shopify-Hmac-Sha256", forgedSignature)
          setBody("""{"id":1001,"note":"do-not-log"}""")
        }
        assert(r.status == HttpStatusCode.Unauthorized)
      }
    }
    val line = lines.single { "HMAC mismatch" in it }
    assert(line.startsWith("WARN"))
    assert("topic=orders/create" in line)
    assert("shopDomainHeader=acme.myshopify.com" in line)
    assert("hmacHeaderPresent=true" in line)
    assert(forgedSignature !in line)
    assert("do-not-log" !in line)
  }

  /** The shop has a service, so a topic routed to a workflow by mistake would show up as a Shopify read. */
  @Test
  fun `a verified delivery for a topic the service never handled is acknowledged as not mirrored`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService()
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("shop/update", """{"id":1,"domain":"acme.myshopify.com"}""")
      assert(r.status == HttpStatusCode.OK)
      assert(r.body<WebhookDeliveryResponse>().reason == "topic_not_mirrored")
      assert(shopify.productByIdCalls.isEmpty())
      assert(shopify.orderForDssCalls.isEmpty())
      assert(monolith.upsertProductVariantsCalls.isEmpty())
    }
  }

  /** Every shop has a service here, so only the missing shop can stop the body's product id from being loaded. */
  @Test
  fun `a product delivery naming no shop is skipped without Graphql or the monolith`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService()
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("products/create", """{"id":1}""", shopDomain = null)
      assert(r.status == HttpStatusCode.OK)
      assert(r.body<WebhookDeliveryResponse>().reason == "no_shop_domain")
      assert(shopify.productByIdCalls.isEmpty())
      assert(monolith.upsertProductVariantsCalls.isEmpty())
    }
  }

  /** Neither `admin_graphql_api_id` nor `id`: there is no order to load, so Shopify must not be asked for one. */
  @Test
  fun `an orders_create delivery without an order id is skipped without Graphql or the monolith`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Success(minimalOrder()) }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("orders/create", """{"domain":"acme.myshopify.com"}""")
      assert(r.status == HttpStatusCode.OK)
      assert(r.body<WebhookDeliveryResponse>().reason == "no_resource_ref")
      assert(shopify.orderForDssCalls.isEmpty())
      assert(monolith.createOrderCalls.isEmpty())
    }
  }

  /** The summary line is the one line a skipped delivery leaves: at error level for a shop without a token, and nothing else. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `a delivery for a shop without a token leaves one error line and no other`() {
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = FakeMonolithService())) { client ->
        val r = client.signedWebhook("products/create", """{"id":1,"domain":"acme.myshopify.com"}""")
        assert(r.status == HttpStatusCode.OK)
      }
    }
    val done = lines.single { "Webhook done" in it }
    assert(done.startsWith("ERROR"))
    assert("outcome=skipped reason=no_admin_token" in done)
    assert(lines.none { "no Admin token" in it })
  }

  @Test
  fun `orders_create end-to-end POSTs the mapped order to the monolith`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Success(minimalOrder()) }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("orders/create", order1001Body)
      assert(r.status == HttpStatusCode.OK)
      val forwarded = monolith.createOrderCalls.single()
      assert(forwarded.shopifyOrderRef == 1001L)
      assert(forwarded.shopifySubdomain == "acme")
      assert(forwarded.lineItems.single().shopifyVariantRef == 101L)
      assert(shopify.orderForDssCalls.single() == "gid://shopify/Order/1001")
    }
  }

  /** Shopify routes an order into fulfillment orders after creating it; a delivery that lands first must still carry the order. */
  @Test
  fun `orders_create for an order not yet routed into fulfillment orders POSTs it with its lines`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Success(orderWithoutFulfillmentOrders()) }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("orders/create", order1001Body)
      assert(r.status == HttpStatusCode.OK)
      assert(r.body<WebhookDeliveryResponse>().outcome == "mirrored")
      assert(monolith.createOrderCalls.single().lineItems.single().shopifyVariantRef == 101L)
    }
  }

  // ---------- product webhook flows ----------

  @Test
  fun `products_create loads the product and upserts mapped variants to the monolith`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply {
      productByIdResult = Success(ShopProduct(sampleProduct(legacyResourceId = "501", variantRef = "9001"), "EUR"))
    }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("products/create", productBody(501))
      assert(r.status == HttpStatusCode.OK)
      assert(shopify.productByIdCalls.single() == "gid://shopify/Product/501")
      val upsert = monolith.upsertProductVariantsCalls.single()
      assert(upsert.shopifySubdomain == "acme")
      assert(upsert.productVariants.single().shopifyVariantRef == 9001L)
      assert(upsert.productVariants.single().priceCurrency == "EUR")
    }
  }

  @Test
  fun `products_update routes through the same upsert path as products_create`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply {
      productByIdResult = Success(ShopProduct(sampleProduct(legacyResourceId = "502", variantRef = "9002"), "USD"))
    }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("products/update", productBody(502))
      assert(r.status == HttpStatusCode.OK)
      assert(monolith.upsertProductVariantsCalls.single().productVariants.single().shopifyVariantRef == 9002L)
    }
  }

  @Test
  fun `products_create skips monolith call when Shopify returns no product`() {
    val monolith = FakeMonolithService()
    // The fake's default productByIdResult is a successful `null`.
    val shopify = FakeShopifyGraphqlService()
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("products/create", productBody(999))
      assert(r.status == HttpStatusCode.OK)
      assert(shopify.productByIdCalls.size == 1)
      assert(monolith.upsertProductVariantsCalls.isEmpty())
    }
  }

  /** Shopify's `products/delete` body is the product id and nothing else; the shop comes from the header. */
  @Test
  fun `products_delete asks the monolith to delete the product's variants from the id-only body`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService()
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("products/delete", """{"id":503}""")
      assert(r.status == HttpStatusCode.OK)
      val deleteReq = monolith.deleteProductVariantsCalls.single()
      assert(deleteReq.shopifySubdomain == "acme")
      assert(deleteReq.productRef == ShopifyProductRef(503L))
      // The product is gone from Shopify: nothing to fetch.
      assert(shopify.productByIdCalls.isEmpty())
    }
  }

  /** A delete needs no Shopify Admin token, so a shop without one must not lose its deletes. */
  @Test
  fun `products_delete reaches the monolith when no token is available for the shop`() {
    val monolith = FakeMonolithService()
    withDssApp(testDependencies(monolith = monolith)) { client ->
      val r = client.signedWebhook("products/delete", """{"id":503}""")
      assert(r.status == HttpStatusCode.OK)
      assert(monolith.deleteProductVariantsCalls.single().productRef == ShopifyProductRef(503L))
    }
  }

  @Test
  fun `products_delete without a product id in the body skips the monolith call`() {
    val monolith = FakeMonolithService()
    withDssApp(testDependencies(monolith = monolith, shopify = FakeShopifyGraphqlService())) { client ->
      val r = client.signedWebhook("products/delete", """{"admin_graphql_api_id":"gid://shopify/Product/503"}""")
      assert(r.status == HttpStatusCode.OK)
      assert(monolith.deleteProductVariantsCalls.isEmpty())
    }
  }

  /** A shop installed before the service stopped subscribing to `orders/updated` keeps delivering it until it is registered again. */
  @Test
  fun `a delivery for a topic the service no longer subscribes to is acknowledged without work`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService()
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("orders/updated", order1001Body)
      assert(r.status == HttpStatusCode.OK)
      assert(monolith.createOrderCalls.isEmpty())
      assert(r.body<WebhookDeliveryResponse>().reason == "topic_not_mirrored")
      assert(shopify.orderForDssCalls.isEmpty())
    }
  }

  /**
   * After an uninstall every webhook for the shop hits a `401` at Shopify. The delivery is still acknowledged, and the
   * body Shopify stores with it names the token rather than the network, because that is all whoever opens the
   * delivery log gets. The workflow's own line is pinned in `SyncShopifyOrderToMonolithTest`.
   */
  @Test
  fun `orders_create with a rejected token is acknowledged with 200 and named as a token problem`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Failure(ShopifyError.TokenRejected(401)) }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("orders/create", order1001Body)
      assert(r.status == HttpStatusCode.OK)
      assert(r.body<WebhookDeliveryResponse>().error == "shopify_token_rejected")
      assert(monolith.createOrderCalls.isEmpty())
    }
  }

  // ---------- what Shopify is told to do next ----------

  /** A monolith deploy window must not lose orders: a 5xx from it becomes a 502 to Shopify, which redelivers. */
  @Test
  fun `orders_create with the monolith down is answered 502 so Shopify redelivers`() {
    val monolith = FakeMonolithService().apply { createOrderStatus = 503 }
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Success(minimalOrder()) }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("orders/create", order1001Body)
      assert(r.status == HttpStatusCode.BadGateway)
      assert(monolith.createOrderCalls.size == 1)
    }
  }

  @Test
  fun `products_update with Shopify unreachable is answered 502 so Shopify redelivers`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply { productByIdResult = Failure(ShopifyError.Network("connection reset")) }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("products/update", productBody(502))
      assert(r.status == HttpStatusCode.BadGateway)
      assert(monolith.upsertProductVariantsCalls.isEmpty())
    }
  }

  /**
   * A redelivery loads the same first page, so asking Shopify for one only burns the eight attempts it allows before it
   * drops the subscription. The delivery is acknowledged and the countable label is what an operator alerts on.
   */
  @Test
  fun `products_update on a product with more variants than we load is acknowledged with 200`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply {
      productByIdResult = Failure(ShopifyError.Truncated("product.variants", 100))
    }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("products/update", productBody(502))
      assert(r.status == HttpStatusCode.OK)
      assert(r.body<WebhookDeliveryResponse>().error == "shopify_truncated")
      assert(monolith.upsertProductVariantsCalls.isEmpty())
    }
  }

  /** A request the monolith refuses gets the same answer on every redelivery, so Shopify is not asked for one. */
  @Test
  fun `orders_create the monolith refuses with a 4xx is acknowledged with 200`() {
    val monolith = FakeMonolithService().apply { createOrderStatus = 400 }
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Success(minimalOrder()) }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("orders/create", order1001Body)
      assert(r.status == HttpStatusCode.OK)
      assert(monolith.createOrderCalls.size == 1)
    }
  }

  /**
   * A monolith that refuses our key is a key rotation that has not reached both sides yet: once it has, a redelivery
   * goes through. So the delivery is kept for Shopify's four-hour redelivery window rather than acknowledged and lost,
   * and someone has to act, so it is an error.
   */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `orders_create the monolith refuses with a 401 is answered 502 and logged as an error`() {
    val monolith = FakeMonolithService().apply { createOrderStatus = 401 }
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Success(minimalOrder()) }
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
        val r = client.signedWebhook("orders/create", order1001Body)
        assert(r.status == HttpStatusCode.BadGateway)
      }
    }
    assert(monolith.createOrderCalls.size == 1)
    val done = lines.single { "Webhook done" in it }
    assert(done.startsWith("ERROR"))
    assert(" transient=true error=monolith_401 " in done)
  }

  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `products_update the monolith refuses with a 403 is answered 502 and logged as an error`() {
    val monolith = FakeMonolithService().apply { upsertProductVariantsStatus = 403 }
    val shopify = FakeShopifyGraphqlService().apply {
      productByIdResult = Success(ShopProduct(sampleProduct(legacyResourceId = "502", variantRef = "9002"), "EUR"))
    }
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
        val r = client.signedWebhook("products/update", productBody(502))
        assert(r.status == HttpStatusCode.BadGateway)
      }
    }
    assert(monolith.upsertProductVariantsCalls.size == 1)
    val done = lines.single { "Webhook done" in it }
    assert(done.startsWith("ERROR"))
    assert(" transient=true error=monolith_403 " in done)
  }

  /** After a restart the token is only at the monolith; a monolith that does not answer must not cost the order. */
  @Test
  fun `orders_create whose token the monolith could not be asked for is answered 502 so Shopify redelivers`() {
    val monolith = FakeMonolithService()
    withDssApp(testDependencies(monolith = monolith, tokenSourceUnavailable = true)) { client ->
      val r = client.signedWebhook("orders/create", order1001Body)
      assert(r.status == HttpStatusCode.BadGateway)
      assert(monolith.createOrderCalls.isEmpty())
    }
  }

  /**
   * Shopify stops waiting after five seconds. A read still running when the budget ends is cancelled however long the
   * write grace is: nothing has changed yet, and the redelivery asks again.
   */
  @Test
  fun `orders_create whose Shopify read outlives the time budget is answered 502 without waiting out the write grace`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply {
      orderForDssResult = Success(minimalOrder())
      orderForDssDelay = 2.seconds
    }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify, webhookMirrorBudget = 50.milliseconds, webhookWriteGrace = 5.seconds)) { client ->
      val r = client.signedWebhook("orders/create", order1001Body)
      assert(r.status == HttpStatusCode.BadGateway)
      assert(monolith.createOrderCalls.isEmpty())
    }
  }

  /** A delivery that finds every mirror slot taken is answered before any work, so a burst cannot queue up behind itself. */
  @Test
  fun `a delivery arriving while every mirror slot is taken is answered 502 without work`() {
    val monolith = FakeMonolithService()
    val gate = CompletableDeferred<Unit>()
    val shopify = FakeShopifyGraphqlService().apply {
      orderForDssResult = Success(minimalOrder())
      orderForDssGate = gate
    }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify, webhookMirrorSlots = Semaphore(1))) { client ->
      coroutineScope {
        val first = async { client.signedWebhook("orders/create", order1001Body) }
        // The first delivery holds the one slot once it is inside its order load, waiting at the gate.
        assert(awaitUntil { shopify.orderForDssCalls.isNotEmpty() })

        val second = client.signedWebhook("orders/create", order1001Body)
        assert(second.status == HttpStatusCode.BadGateway)
        assert(shopify.orderForDssCalls.size == 1)

        gate.complete(Unit)
        assert(first.await().status == HttpStatusCode.OK)
      }
      assert(monolith.createOrderCalls.size == 1)
    }
  }

  /**
   * A missing scope is fixed by the merchant approving it, after which a redelivery goes through: a `502` keeps the
   * delivery within Shopify's four-hour redelivery window instead of losing it. Someone has to act, so it is an error.
   */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `orders_create that Shopify refuses for a missing scope is answered 502 and logged as an error naming the scope`() {
    val monolith = FakeMonolithService()
    val denied = ShopifyError.AccessDenied("Access denied for order field.", listOf("read_orders"))
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Failure(denied) }
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
        val r = client.signedWebhook("orders/create", order1001Body)
        assert(r.status == HttpStatusCode.BadGateway)
      }
    }
    assert(monolith.createOrderCalls.isEmpty())
    val done = lines.single { "Webhook done" in it }
    assert(done.startsWith("ERROR"))
    assert("transient=true error=shopify_access_denied requiredScopes=read_orders" in done)
  }

  /**
   * No merchant's click grants a scope the install never asks for, so a redelivery cannot go differently before a
   * deploy adds it: acknowledged, so Shopify keeps the subscription, and an error, since someone has to deploy.
   */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `orders_create refused for a scope the install does not ask for is acknowledged, logged as an error and not reported`() {
    val monolith = FakeMonolithService()
    val denied = ShopifyError.AccessDenied("Access denied for customer field.", listOf("read_customers"))
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Failure(denied) }
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
        val r = client.signedWebhook("orders/create", order1001Body)
        assert(r.status == HttpStatusCode.OK)
        assert(r.body<WebhookDeliveryResponse>().error == "shopify_access_denied")
      }
    }
    assert(monolith.postShopifyAccessProblemCalls.isEmpty())
    val done = lines.single { "Webhook done" in it }
    assert(done.startsWith("ERROR"))
    assert("transient=false error=shopify_access_denied requiredScopes=read_customers" in done)
  }

  // ---------- what the monolith is told of a broken installation ----------

  @Test
  fun `orders_create with a rejected token reports it to the monolith and is still acknowledged with 200`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Failure(ShopifyError.TokenRejected(401)) }
    val observedAt = Instant.parse("2026-11-04T12:00:00Z")
    val deps = testDependencies(monolith = monolith, shopify = shopify, clock = Clock.fixed(observedAt, ZoneOffset.UTC))
    withDssApp(deps) { client ->
      val r = client.signedWebhook("orders/create", order1001Body)
      assert(r.status == HttpStatusCode.OK)
    }
    val reported = monolith.postShopifyAccessProblemCalls.single()
    assert(reported.shopifySubdomain == "acme")
    assert(reported.kind == ShopifyAccessProblemKind.TOKEN_REJECTED)
    assert(reported.observedDuring == "orders/create webhook")
    assert(reported.observedAt == "2026-11-04T12:00:00Z")
  }

  @Test
  fun `products_update refused for a missing scope reports the scope and is still answered 502`() {
    val monolith = FakeMonolithService()
    val denied = ShopifyError.AccessDenied("Access denied for product field.", listOf("read_products"))
    val shopify = FakeShopifyGraphqlService().apply { productByIdResult = Failure(denied) }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("products/update", """{"id":101,"admin_graphql_api_id":"gid://shopify/Product/101"}""")
      assert(r.status == HttpStatusCode.BadGateway)
    }
    val reported = monolith.postShopifyAccessProblemCalls.single()
    assert(reported.kind == ShopifyAccessProblemKind.ACCESS_SCOPE_MISSING)
    assert(reported.missingAccessScopes == listOf("read_products"))
    assert(reported.observedDuring == "products/update webhook")
  }

  /** The monolith's next check carries the same fact, so a report it refuses changes nothing Shopify is told. */
  @Test
  fun `a report the monolith refuses changes neither answer`() {
    val monolith = FakeMonolithService().apply { postShopifyAccessProblemStatus = 500 }
    val rejected = FakeShopifyGraphqlService().apply { orderForDssResult = Failure(ShopifyError.TokenRejected(401)) }
    withDssApp(testDependencies(monolith = monolith, shopify = rejected)) { client ->
      assert(client.signedWebhook("orders/create", order1001Body).status == HttpStatusCode.OK)
    }
    val denied = FakeShopifyGraphqlService().apply {
      orderForDssResult = Failure(ShopifyError.AccessDenied("Access denied for order field.", listOf("read_orders")))
    }
    withDssApp(testDependencies(monolith = monolith, shopify = denied)) { client ->
      assert(client.signedWebhook("orders/create", order1001Body).status == HttpStatusCode.BadGateway)
    }
    assert(monolith.postShopifyAccessProblemCalls.size == 2)
  }

  @Test
  fun `a Shopify failure that is not about the installation is not reported`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Failure(ShopifyError.Network("connection reset")) }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      assert(client.signedWebhook("orders/create", order1001Body).status == HttpStatusCode.BadGateway)
    }
    assert(monolith.postShopifyAccessProblemCalls.isEmpty())
  }

  /** A mirror that used up the webhook's budget leaves the report out rather than outliving Shopify's five seconds. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `a report with no mirror budget left is skipped and logged`() {
    val timeSource = MutableTimeSource()
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Failure(ShopifyError.TokenRejected(401)) }
    val factory = object : ShopifyGraphqlServiceFactory {
      override suspend fun forShop(shop: ShopDomain): ShopLookup<ShopifyGraphqlService> {
        timeSource += WEBHOOK_MIRROR_BUDGET + 1.milliseconds
        return ShopLookup.Found(shopify)
      }
    }
    val deps = testDependencies(monolith = monolith, shopifyGraphqlServiceFactory = factory, webhookTimeSource = timeSource)
    val lines = capturingLogs {
      withDssApp(deps) { client ->
        assert(client.signedWebhook("orders/create", order1001Body).status == HttpStatusCode.OK)
      }
    }
    assert(monolith.postShopifyAccessProblemCalls.isEmpty())
    assert("reason=budget_exhausted" in lines.single { "Shopify access problem not reported" in it })
  }

  // ---------- what the delivery log and the Partner Dashboard get to read ----------

  /** Shopify stores the body of every delivery, so a skipped one says why, with the trace id that finds our log line. */
  @Test
  fun `a skipped delivery answers 200 with its reason and the trace id in the body`() {
    // The default graph resolves no service for the shop, so `forShop` answers `Missing`.
    val monolith = FakeMonolithService()
    withDssApp(testDependencies(monolith = monolith)) { client ->
      val r = client.signedWebhook("products/create", """{"id":1,"domain":"acme.myshopify.com"}""")
      assert(r.status == HttpStatusCode.OK)
      val body = r.body<WebhookDeliveryResponse>()
      assert(body.outcome == "skipped")
      assert(body.reason == "no_admin_token")
      assert(body.traceId == r.headers["X-Trace-Id"])
      assert(monolith.upsertProductVariantsCalls.isEmpty())
    }
  }

  @Test
  fun `a mirrored delivery answers 200 with the outcome in the body`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Success(minimalOrder()) }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("orders/create", order1001Body)
      assert(r.body<WebhookDeliveryResponse>() == WebhookDeliveryResponse(outcome = "mirrored", traceId = r.headers["X-Trace-Id"]))
    }
  }

  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `every verified delivery ends in one summary line with the webhook id and the lag`() {
    val monolith = FakeMonolithService().apply { createOrderStatus = 503 }
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Success(minimalOrder()) }
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
        client.post(Paths.webhooksShopify) {
          val body = """{"id":1001,"admin_graphql_api_id":"gid://shopify/Order/1001"}"""
          header("X-Shopify-Topic", "orders/create")
          header("X-Shopify-Shop-Domain", "acme.myshopify.com")
          header("X-Shopify-Webhook-Id", "delivery-42")
          header("X-Shopify-Triggered-At", "2020-01-01T00:00:00Z")
          header("X-Shopify-Hmac-Sha256", base64HmacSha256(TEST_APP_SECRET, body.toByteArray(StandardCharsets.UTF_8)))
          setBody(body)
        }
      }
    }
    val line = lines.single { "Webhook done" in it }
    assert(line.startsWith("WARN"))
    assert("topic=orders/create webhookRef=delivery-42" in line)
    assert(mdcOf(line)[SHOP_MDC_KEY] == "acme.myshopify.com")
    assert("outcome=failed transient=true error=monolith_503" in line)
    assert("answered=502" in line)
  }

  /**
   * `lagMs` is how long a delivery sat between Shopify triggering it and this service reading it, which is the field
   * an operator watches when deliveries start arriving late. Measured against the real clock a test can only assert
   * that the field is present, which passes for any number it could possibly hold.
   */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `the summary line reports the lag between Shopify's trigger and the receipt`() {
    val receivedAt = Instant.parse("2026-09-16T10:00:00Z")
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Success(minimalOrder()) }
    val lines = capturingLogs {
      withDssApp(testDependencies(shopify = shopify, clock = Clock.fixed(receivedAt, ZoneOffset.UTC))) { client ->
        client.signedWebhook(
          "orders/create",
          order1001Body,
          triggeredAt = "2026-09-16T09:59:59.250Z",
        )
      }
    }
    assert("lagMs=750" in lines.single { "Webhook done" in it })
  }

  /** `tookMs` has to be what the handler measured over the delivery, not a constant that would read the same if it never did. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `the summary line reports how long the mirror took, as the handler measured it`() {
    val timeSource = MutableTimeSource()
    val shopify = FakeShopifyGraphqlService().apply { orderForDssResult = Success(minimalOrder()) }
    // Resolving the shop's service is the one point inside the measured window a test can reach, so time passes there.
    val factory = object : ShopifyGraphqlServiceFactory {
      override suspend fun forShop(shop: ShopDomain): ShopLookup<ShopifyGraphqlService> {
        timeSource += 250.milliseconds
        return ShopLookup.Found(shopify)
      }
    }
    val lines = capturingLogs {
      withDssApp(testDependencies(shopifyGraphqlServiceFactory = factory, webhookTimeSource = timeSource)) { client ->
        client.signedWebhook("orders/create", order1001Body)
      }
    }
    assert("tookMs=250" in lines.single { "Webhook done" in it })
  }

  // ---------- what every line of a delivery carries ----------

  /**
   * The lines between two summaries are what an incident is made of, so the shop, the topic and the delivery id are
   * fields on each of them. The workflow's line comes after the Shopify read suspended, where a value put in the
   * thread-local MDC would be gone or, worse, another delivery's.
   */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `every line of a verified delivery carries the shop, the topic and the webhook id in its MDC`() {
    val shopify = FakeShopifyGraphqlService().apply {
      orderForDssResult = Failure(ShopifyError.TokenRejected(401))
      orderForDssDelay = 20.milliseconds
    }
    val lines = capturingLogs {
      withDssApp(testDependencies(shopify = shopify)) { client ->
        val r = client.signedWebhook("orders/create", """{"id":1001,"admin_graphql_api_id":"gid://shopify/Order/1001"}""", webhookRef = "wh-1")
        assert(r.status == HttpStatusCode.OK)
      }
    }
    val workflowLine = mdcOf(lines.single { "could not load order" in it })
    assert(workflowLine[SHOP_MDC_KEY] == "acme.myshopify.com")
    assert(workflowLine[TOPIC_MDC_KEY] == "orders/create")
    assert(workflowLine[SHOPIFY_WEBHOOK_REF_MDC_KEY] == "wh-1")
    val summaryLine = mdcOf(lines.single { "Webhook done" in it })
    assert(summaryLine[SHOP_MDC_KEY] == "acme.myshopify.com")
    assert(summaryLine[TOPIC_MDC_KEY] == "orders/create")
    assert(summaryLine[SHOPIFY_WEBHOOK_REF_MDC_KEY] == "wh-1")
  }

  /** The shop header is unverified until the HMAC is, so the rejection names no `shop`; the topic and the id are what Shopify's headers said. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `a delivery with a bad HMAC logs its rejection with the topic and the webhook id but no shop`() {
    val lines = capturingLogs {
      withDssApp(testDependencies()) { client ->
        val r = client.post(Paths.webhooksShopify) {
          header("X-Shopify-Topic", "orders/create")
          header("X-Shopify-Shop-Domain", "acme.myshopify.com")
          header("X-Shopify-Webhook-Id", "wh-1")
          header("X-Shopify-Hmac-Sha256", Base64.getEncoder().encodeToString(ByteArray(32)))
          setBody("""{"id":1001}""")
        }
        assert(r.status == HttpStatusCode.Unauthorized)
      }
    }
    val rejection = mdcOf(lines.single { "HMAC mismatch" in it })
    assert(rejection[TOPIC_MDC_KEY] == "orders/create")
    assert(rejection[SHOPIFY_WEBHOOK_REF_MDC_KEY] == "wh-1")
    assert(SHOP_MDC_KEY !in rejection)
  }

  // ---------- helpers ----------

  /** As subscribed: the shop object, cut to its id and its domain. */
  private val uninstalledBody = """{"id":548380009,"myshopify_domain":"acme.myshopify.com"}"""

  @Test
  fun `a verified app_uninstalled forgets the shop's tokens and tells the monolith`() {
    val monolith = FakeMonolithService()
    val shop = ShopDomain.parse("acme.myshopify.com")!!
    val other = ShopDomain.parse("other.myshopify.com")!!
    val tokens = InMemoryShopTokenStore(mapOf(shop to ShopifyAdminToken("shpat_old"), other to ShopifyAdminToken("shpat_x")))
    withDssApp(testDependencies(monolith = monolith, shopTokens = tokens)) { client ->
      val r = client.signedWebhook(
        "app/uninstalled", uninstalledBody, webhookRef = "wh-uninstall", triggeredAt = "2026-11-13T09:30:00Z",
      )
      assert(r.status == HttpStatusCode.OK)
      assert(r.body<WebhookDeliveryResponse>().outcome == "mirrored")
    }
    assert(tokens.cached(shop) == null)
    assert(tokens.cached(other) == ShopifyAdminToken("shpat_x"))
    val call = monolith.postStoreUninstallCalls.single()
    assert(call.shopifySubdomain == "acme")
    assert(call.shopifyShopRef == 548380009L)
    assert(call.uninstalledAt == "2026-11-13T09:30:00Z")
    assert(call.shopifyWebhookRef == "wh-uninstall")
  }

  /** There is no token any more, so a shop the DSS holds none for is told about all the same. */
  @Test
  fun `an app_uninstalled reaches the monolith for a shop without a token`() {
    val monolith = FakeMonolithService()
    withDssApp(testDependencies(monolith = monolith, shopify = null)) { client ->
      val r = client.signedWebhook("app/uninstalled", uninstalledBody, webhookRef = "wh-1", triggeredAt = "2026-11-13T09:30:00Z")
      assert(r.status == HttpStatusCode.OK)
      assert(r.body<WebhookDeliveryResponse>().outcome == "mirrored")
    }
    assert(monolith.postStoreUninstallCalls.single().shopifySubdomain == "acme")
  }

  /** The HMAC covers the body alone, so the body's shop is the one Shopify signed for; the header only claims one. */
  @Test
  fun `an app_uninstalled disconnects the shop its signed body names, whatever the shop header says`() {
    listOf(null, "other.myshopify.com").forEach { shopHeader ->
      val monolith = FakeMonolithService()
      val shop = ShopDomain.parse("acme.myshopify.com")!!
      val other = ShopDomain.parse("other.myshopify.com")!!
      val tokens = InMemoryShopTokenStore(mapOf(shop to ShopifyAdminToken("shpat_old"), other to ShopifyAdminToken("shpat_x")))
      withDssApp(testDependencies(monolith = monolith, shopTokens = tokens)) { client ->
        val r = client.signedWebhook(
          "app/uninstalled", uninstalledBody, shopDomain = shopHeader, webhookRef = "wh-1", triggeredAt = "2026-11-13T09:30:00Z",
        )
        assert(r.status == HttpStatusCode.OK)
        assert(r.body<WebhookDeliveryResponse>().outcome == "mirrored")
      }
      assert(monolith.postStoreUninstallCalls.single().shopifySubdomain == "acme")
      assert(tokens.cached(shop) == null)
      assert(tokens.cached(other) == ShopifyAdminToken("shpat_x"))
    }
  }

  /** A signed body of another topic replayed as an uninstall names no shop, so it disconnects none. */
  @Test
  fun `an app_uninstalled whose body names no shop is skipped, whatever the shop header says`() {
    val monolith = FakeMonolithService()
    withDssApp(testDependencies(monolith = monolith)) { client ->
      val r = client.signedWebhook("app/uninstalled", """{"id":548380009}""", webhookRef = "wh-1", triggeredAt = "2026-11-13T09:30:00Z")
      assert(r.status == HttpStatusCode.OK)
      assert(r.body<WebhookDeliveryResponse>().reason == "no_shop_domain")
    }
    assert(monolith.postStoreUninstallCalls.isEmpty())
  }

  @Test
  fun `an app_uninstalled the monolith fails is a 502, and the tokens stay forgotten`() {
    val monolith = FakeMonolithService().apply { postStoreUninstallStatus = 503 }
    val shop = ShopDomain.parse("acme.myshopify.com")!!
    val tokens = InMemoryShopTokenStore(mapOf(shop to ShopifyAdminToken("shpat_old")))
    withDssApp(testDependencies(monolith = monolith, shopTokens = tokens)) { client ->
      val r = client.signedWebhook("app/uninstalled", uninstalledBody, webhookRef = "wh-1", triggeredAt = "2026-11-13T09:30:00Z")
      assert(r.status == HttpStatusCode.BadGateway)
    }
    assert(monolith.postStoreUninstallCalls.size == 1)
    assert(tokens.cached(shop) == null)
  }

  /** The monolith refused what we sent, which a redelivery would not change: acknowledged, with the refusal on the line. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `an app_uninstalled the monolith answers 409 is acknowledged with the error`() {
    val monolith = FakeMonolithService().apply { postStoreUninstallStatus = 409 }
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = monolith)) { client ->
        val r = client.signedWebhook("app/uninstalled", uninstalledBody, webhookRef = "wh-1", triggeredAt = "2026-11-13T09:30:00Z")
        assert(r.status == HttpStatusCode.OK)
        assert(r.body<WebhookDeliveryResponse>().error == "monolith_409")
      }
    }
    assert(monolith.postStoreUninstallCalls.size == 1)
    val summary = lines.single { "Webhook done topic=app/uninstalled" in it }
    assert(summary.startsWith("ERROR"))
    assert("transient=false error=monolith_409" in summary)
  }

  /**
   * The cache holds a token a reinstall has since replaced, which Shopify refuses as well; the monolith holds the
   * current one, and only Shopify refusing that one confirms the uninstall.
   */
  @Test
  fun `an app_uninstalled is confirmed by Shopify refusing the token the monolith holds`() {
    val monolith = FakeMonolithService().apply { getStoreToken = ShopifyAdminToken("shpat_current") }
    withFakeShopifyServer { shopify, rewritingClient ->
      shopify.stubRaw("ShopIdentity", """{"errors":"[API] Invalid API key or access token"}""", HttpStatusCode.Unauthorized)
      val tokens = monolithBackedTokens(monolith)
      withDssApp(probingDependencies(monolith, tokens, rewritingClient)) { client ->
        val r = client.signedWebhook("app/uninstalled", uninstalledBody, webhookRef = "wh-1", triggeredAt = "2026-11-13T09:30:00Z")
        assert(r.status == HttpStatusCode.OK)
        assert(r.body<WebhookDeliveryResponse>().outcome == "mirrored")
      }
      assert(shopify.calls.single().authorization == "shpat_current")
      assert(monolith.postStoreUninstallCalls.single().shopifyWebhookRef == "wh-1")
      assert(tokens.cached(ACME_SHOP) == null)
    }
  }

  /** A captured delivery re-sent with fresh headers carries a valid signature; Shopify accepting the token gives it away. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `an app_uninstalled while Shopify still accepts the shop's token is acknowledged and not forwarded, with a warning`() {
    val monolith = FakeMonolithService().apply { getStoreToken = ShopifyAdminToken("shpat_current") }
    withFakeShopifyServer { shopify, rewritingClient ->
      shopify.stubRaw(
        "ShopIdentity",
        """{"data":{"shop":{"id":"gid://shopify/Shop/548380009","myshopifyDomain":"acme.myshopify.com","name":"Acme Apparel","shopAddress":{"countryCodeV2":"US"}}}}""",
      )
      val tokens = monolithBackedTokens(monolith)
      val lines = capturingLogs {
        withDssApp(probingDependencies(monolith, tokens, rewritingClient)) { client ->
          val r = client.signedWebhook("app/uninstalled", uninstalledBody, webhookRef = "wh-replayed", triggeredAt = "2026-11-14T09:30:00Z")
          assert(r.status == HttpStatusCode.OK)
          assert(r.body<WebhookDeliveryResponse>().reason == "uninstall_not_confirmed")
        }
      }
      assert(monolith.postStoreUninstallCalls.isEmpty())
      assert(tokens.cached(ACME_SHOP) == ShopifyAdminToken("shpat_current"))
      val summary = lines.single { "Webhook done topic=app/uninstalled" in it }
      assert(summary.startsWith("WARN"))
      assert("outcome=skipped reason=uninstall_not_confirmed" in summary)
    }
  }

  @Test
  fun `an app_uninstalled whose probe Shopify does not answer is a 502, not forwarded`() {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService().apply { shopIdentityResult = Failure(ShopifyError.Network("connection reset")) }
    withDssApp(testDependencies(monolith = monolith, shopify = shopify)) { client ->
      val r = client.signedWebhook("app/uninstalled", uninstalledBody, webhookRef = "wh-1", triggeredAt = "2026-11-13T09:30:00Z")
      assert(r.status == HttpStatusCode.BadGateway)
    }
    assert(shopify.shopIdentityCalls.size == 1)
    assert(monolith.postStoreUninstallCalls.isEmpty())
  }

  @Test
  fun `an app_uninstalled whose token the monolith could not be asked for is a 502, not forwarded`() {
    val monolith = FakeMonolithService()
    withDssApp(testDependencies(monolith = monolith, tokenSourceUnavailable = true)) { client ->
      val r = client.signedWebhook("app/uninstalled", uninstalledBody, webhookRef = "wh-1", triggeredAt = "2026-11-13T09:30:00Z")
      assert(r.status == HttpStatusCode.BadGateway)
    }
    assert(monolith.postStoreUninstallCalls.isEmpty())
  }

  /** The store as production wires it: a stale token cached, the monolith behind it. */
  private fun monolithBackedTokens(monolith: FakeMonolithService) = InMemoryShopTokenStore(
    mapOf(ACME_SHOP to ShopifyAdminToken("shpat_replaced_by_reinstall")),
    fallback = { shop -> resolveShopTokenFromMonolith(monolith, shop) },
  )

  /** The production factory over [tokens], talking to the fake Shopify that [rewritingClient] reaches. */
  private fun probingDependencies(monolith: FakeMonolithService, tokens: InMemoryShopTokenStore, rewritingClient: HttpClient) =
    testDependencies(
      httpClient = rewritingClient,
      monolith = monolith,
      shopTokens = tokens,
      shopifyGraphqlServiceFactory = HttpShopifyGraphqlServiceFactory(rewritingClient, tokens, Config.SHOPIFY_API_VERSION),
    )

  @Test
  fun `an app_uninstalled with a bad HMAC reaches neither the token cache nor the monolith`() {
    val monolith = FakeMonolithService()
    val shop = ShopDomain.parse("acme.myshopify.com")!!
    val tokens = InMemoryShopTokenStore(mapOf(shop to ShopifyAdminToken("shpat_old")))
    withDssApp(testDependencies(monolith = monolith, shopTokens = tokens)) { client ->
      val r = client.post(Paths.webhooksShopify) {
        header("X-Shopify-Topic", "app/uninstalled")
        header("X-Shopify-Shop-Domain", "acme.myshopify.com")
        header("X-Shopify-Hmac-Sha256", Base64.getEncoder().encodeToString(ByteArray(32)))
        setBody(uninstalledBody)
      }
      assert(r.status == HttpStatusCode.Unauthorized)
    }
    assert(tokens.cached(shop) == ShopifyAdminToken("shpat_old"))
    assert(monolith.postStoreUninstallCalls.isEmpty())
  }

  /** Shopify's full payload (a subscription made by hand) carries the owner's e-mail; it goes nowhere. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `an app_uninstalled payload's personal data reaches no log line and no call`() {
    val monolith = FakeMonolithService().apply { postStoreUninstallDisconnected = false }
    val fullBody = """{"id":548380009,"myshopify_domain":"acme.myshopify.com","email":"owner@example.com",""" +
      """"shop_owner":"Ann Owner","phone":"+31612345678"}"""
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = monolith)) { client ->
        val r = client.signedWebhook("app/uninstalled", fullBody, webhookRef = "wh-pii", triggeredAt = "2026-11-13T09:30:00Z")
        assert(r.status == HttpStatusCode.OK)
      }
    }
    assert(lines.none { "owner@example.com" in it || "Ann Owner" in it || "+31612345678" in it })
    assert(monolith.postStoreUninstallCalls.single().toString().let { "owner@example.com" !in it && "Ann Owner" !in it })
    val summary = lines.single { "Webhook done topic=app/uninstalled" in it }
    assert("webhookRef=wh-pii outcome=mirrored disconnected=false" in summary)
  }

  /** The monolith's staleness check then reads the receipt, which only errs towards disconnecting. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `an app_uninstalled without X-Shopify-Triggered-At is timed by its receipt, with a warning`() {
    val monolith = FakeMonolithService()
    val receivedAt = Instant.parse("2026-11-13T10:00:00Z")
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = monolith, clock = Clock.fixed(receivedAt, ZoneOffset.UTC))) { client ->
        val r = client.signedWebhook("app/uninstalled", uninstalledBody, webhookRef = "wh-1")
        assert(r.status == HttpStatusCode.OK)
      }
    }
    assert(monolith.postStoreUninstallCalls.single().uninstalledAt == "2026-11-13T10:00:00Z")
    assert(lines.single { "without a readable X-Shopify-Triggered-At" in it }.startsWith("WARN"))
  }

  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `an app_uninstalled without X-Shopify-Webhook-Id is forwarded with the placeholder ref, with an error`() {
    val monolith = FakeMonolithService()
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = monolith)) { client ->
        val r = client.signedWebhook("app/uninstalled", uninstalledBody, triggeredAt = "2026-11-13T09:30:00Z")
        assert(r.status == HttpStatusCode.OK)
      }
    }
    assert(monolith.postStoreUninstallCalls.single().shopifyWebhookRef == "-")
    assert(lines.single { "without an X-Shopify-Webhook-Id" in it }.startsWith("ERROR"))
  }

  // ---------- compliance topics ----------

  private val dataRequestBody = """
    {"shop_id":548380009,"shop_domain":"acme.myshopify.com","orders_requested":[1001,1002],
     "customer":{"id":7,"email":"buyer@example.com","phone":"+31600000000"},"data_request":{"id":9001}}
  """.trimIndent()

  private val customersRedactBody = """
    {"shop_id":548380009,"shop_domain":"acme.myshopify.com",
     "customer":{"id":7,"email":"buyer@example.com","phone":"+31600000000"},"orders_to_redact":[1003]}
  """.trimIndent()

  private val shopRedactBody = """{"shop_id":548380009,"shop_domain":"acme.myshopify.com"}"""

  /**
   * Each topic reaches the monolith with the signed body's shop and Shopify's ids, and nothing of the customer. None
   * looks up a token: the factory here could not answer one, which would be a `502`.
   */
  @Test
  fun `each compliance topic is forwarded to the monolith with the body's shop and ids, without a token`() {
    val monolith = FakeMonolithService()
    withDssApp(testDependencies(monolith = monolith, tokenSourceUnavailable = true)) { client ->
      listOf(
        "customers/data_request" to dataRequestBody,
        "customers/redact" to customersRedactBody,
        "shop/redact" to shopRedactBody,
      ).forEachIndexed { index, (topic, body) ->
        val r = client.signedWebhook(topic, body, webhookRef = "wh-privacy-$index")
        assert(r.status == HttpStatusCode.OK) { topic }
        assert(r.body<WebhookDeliveryResponse>().outcome == "mirrored") { topic }
      }
    }
    val (dataRequest, redact, shopRedact) = monolith.postStorePrivacyRequestCalls
    assert(dataRequest.topic == ShopifyPrivacyRequestTopic.CUSTOMERS_DATA_REQUEST)
    assert(dataRequest.shopifyShopDomain == "acme.myshopify.com")
    assert(dataRequest.shopifyShopRef == 548380009L)
    assert(dataRequest.shopifyWebhookRef == "wh-privacy-0")
    assert(dataRequest.shopifyOrderRefs == listOf(1001L, 1002L))
    assert(dataRequest.shopifyDataRequestRef == 9001L)
    assert(redact.topic == ShopifyPrivacyRequestTopic.CUSTOMERS_REDACT)
    assert(redact.shopifyOrderRefs == listOf(1003L))
    assert(redact.shopifyDataRequestRef == null)
    assert(shopRedact.topic == ShopifyPrivacyRequestTopic.SHOP_REDACT)
    assert(shopRedact.shopifyOrderRefs.isEmpty())
    assert("buyer@example.com" !in monolith.postStorePrivacyRequestCalls.toString())
    assert(monolith.getStoreCalls.isEmpty())
  }

  @Test
  fun `a compliance delivery with a bad HMAC, or none, is a 401 and reaches nothing`() {
    val monolith = FakeMonolithService()
    withDssApp(testDependencies(monolith = monolith)) { client ->
      listOf("customers/data_request", "customers/redact", "shop/redact").forEach { topic ->
        val forged = client.post(Paths.webhooksShopify) {
          header("X-Shopify-Topic", topic)
          header("X-Shopify-Webhook-Id", "wh-forged")
          header("X-Shopify-Hmac-Sha256", Base64.getEncoder().encodeToString(ByteArray(32)))
          setBody(shopRedactBody)
        }
        val unsigned = client.post(Paths.webhooksShopify) {
          header("X-Shopify-Topic", topic)
          header("X-Shopify-Webhook-Id", "wh-unsigned")
          setBody(shopRedactBody)
        }
        assert(forged.status == HttpStatusCode.Unauthorized) { topic }
        assert(unsigned.status == HttpStatusCode.Unauthorized) { topic }
      }
    }
    assert(monolith.postStorePrivacyRequestCalls.isEmpty())
  }

  /** The HMAC covers the body alone: a redaction aimed by the header would be irreversible. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `a compliance delivery whose header names another shop forwards the body's shop and warns with both`() {
    val monolith = FakeMonolithService()
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = monolith)) { client ->
        val r = client.signedWebhook("shop/redact", shopRedactBody, shopDomain = "other.myshopify.com", webhookRef = "wh-1")
        assert(r.status == HttpStatusCode.OK)
      }
    }
    assert(monolith.postStorePrivacyRequestCalls.single().shopifyShopDomain == "acme.myshopify.com")
    val warning = lines.single { "another shop than its signed body" in it }
    assert(warning.startsWith("WARN"))
    assert("bodyShop=acme.myshopify.com" in warning)
    assert("headerShop=other.myshopify.com" in warning)
  }

  /** Acknowledging it would record nothing: Shopify is asked to deliver it again, and the line asks a human to look. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `a compliance delivery without a shop domain, or without a webhook id, is a 502 and forwards nothing`() {
    val monolith = FakeMonolithService()
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = monolith)) { client ->
        val noShop = client.signedWebhook("shop/redact", """{"shop_id":548380009}""", webhookRef = "wh-1")
        val noWebhookRef = client.signedWebhook("customers/redact", customersRedactBody, webhookRef = null)
        assert(noShop.status == HttpStatusCode.BadGateway)
        assert(noWebhookRef.status == HttpStatusCode.BadGateway)
      }
    }
    assert(monolith.postStorePrivacyRequestCalls.isEmpty())
    val noShopLine = lines.single { "Webhook done topic=shop/redact" in it }
    assert(noShopLine.startsWith("ERROR"))
    assert("error=no_shop_domain" in noShopLine)
    val noRefLine = lines.single { "Webhook done topic=customers/redact" in it }
    assert(noRefLine.startsWith("ERROR"))
    assert("error=no_webhook_ref" in noRefLine)
  }

  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `a compliance delivery the monolith does not record is a 502, a 400 included, which is logged at error`() {
    val outage = FakeMonolithService().apply { postStorePrivacyRequestTransportFailure = true }
    val refusal = FakeMonolithService().apply { postStorePrivacyRequestStatus = 400 }
    val lines = capturingLogs {
      withDssApp(testDependencies(monolith = outage)) { client ->
        assert(client.signedWebhook("shop/redact", shopRedactBody, webhookRef = "wh-outage").status == HttpStatusCode.BadGateway)
      }
      withDssApp(testDependencies(monolith = refusal)) { client ->
        assert(client.signedWebhook("customers/redact", customersRedactBody, webhookRef = "wh-400").status == HttpStatusCode.BadGateway)
      }
    }
    assert(outage.postStorePrivacyRequestCalls.size == 1)
    assert(refusal.postStorePrivacyRequestCalls.size == 1)
    val outageLine = lines.single { "Webhook done topic=shop/redact" in it }
    assert(outageLine.startsWith("WARN"))
    assert("transient=true error=monolith_transport" in outageLine)
    val refusalLine = lines.single { "Webhook done topic=customers/redact" in it }
    assert(refusalLine.startsWith("ERROR"))
    assert("transient=true error=monolith_400" in refusalLine)
  }

  /** A webhook signed the way Shopify signs one: base64 HMAC-SHA256 over the exact body bytes. */
  private suspend fun HttpClient.signedWebhook(
    topic: String,
    body: String,
    shopDomain: String? = "acme.myshopify.com",
    webhookRef: String? = null,
    triggeredAt: String? = null,
  ): HttpResponse = post(Paths.webhooksShopify) {
    header("X-Shopify-Topic", topic)
    shopDomain?.let { header("X-Shopify-Shop-Domain", it) }
    webhookRef?.let { header("X-Shopify-Webhook-Id", it) }
    triggeredAt?.let { header("X-Shopify-Triggered-At", it) }
    header("X-Shopify-Hmac-Sha256", base64HmacSha256(TEST_APP_SECRET, body.toByteArray(StandardCharsets.UTF_8)))
    setBody(body)
  }
}
