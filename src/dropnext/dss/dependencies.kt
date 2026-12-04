package dropnext.dss

import dropnext.dss.boot.config.Config
import dropnext.dss.boot.warmup.HttpWarmUpLoopbackService
import dropnext.dss.boot.warmup.Readiness
import dropnext.dss.boot.warmup.WARM_UP_BUDGET
import dropnext.dss.boot.warmup.WarmUp
import dropnext.dss.boot.warmup.WarmUpLoopbackService
import dropnext.dss.boot.warmup.exitRefusingTraffic
import dropnext.dss.boot.warmup.warmUpBeforeTakingTraffic
import dropnext.dss.handler.DiagnosticsHandlers
import dropnext.dss.handler.MAX_CONCURRENT_MIRRORS
import dropnext.dss.handler.MonolithWebhookHandlers
import dropnext.dss.handler.EmbeddedAppHandlers
import dropnext.dss.handler.OAuthHandlers
import dropnext.dss.handler.StoreFormLink
import dropnext.dss.handler.ShopifyWebhookHandlers
import dropnext.dss.handler.WEBHOOK_MIRROR_BUDGET
import dropnext.dss.handler.WEBHOOK_MONOLITH_MAX_RETRIES
import dropnext.dss.handler.WEBHOOK_WRITE_GRACE
import dropnext.dss.handler.ShopifyStoreHandlers
import dropnext.dss.lib.ktor.createMonolithHttpClient
import dropnext.dss.lib.ktor.createSharedHttpClient
import dropnext.dss.lib.monolith.HttpMonolithService
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.monolith.OutBoundMonolithPortalPaths
import dropnext.dss.lib.shopify.graphql.HttpShopifyGraphqlServiceFactory
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlServiceFactory
import dropnext.dss.lib.shopify.oauth.HttpShopifyOAuthService
import dropnext.dss.lib.shopify.oauth.ShopifyOAuthService
import dropnext.dss.lib.shopify.token.InMemoryShopTokenStore
import dropnext.dss.lib.shopify.token.ShopTokenStore
import dropnext.dss.lib.shopify.webhook.ShopifyHmacVerifierService
import dropnext.dss.workflow.SHIPMENT_SYNC_BUDGET
import dropnext.dss.workflow.UnknownProductStatusWarning
import dropnext.dss.workflow.resolveShopTokenFromMonolith
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import java.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore


private val log = KotlinLogging.logger {}

/**
 * Every collaborator the running app needs, wired once.
 *
 * [dssModule] installs the handlers into a Ktor application and closes the graph when the application stops;
 * [main] and the tests both go through it, so the routing under test is the routing in production.
 * Tests assemble the same shape with fakes substituted via the optional [dssDependencies] parameters.
 */
class DssDependencies(
  val config: Config,
  private val httpClient: HttpClient,
  private val monolithHttpClient: HttpClient,
  private val webhookMonolithHttpClient: HttpClient,
  val diagnosticsHandlers: DiagnosticsHandlers,
  val shopifyStoreHandlers: ShopifyStoreHandlers,
  val oauthHandlers: OAuthHandlers,
  val embeddedAppHandlers: EmbeddedAppHandlers,
  val shopifyWebhookHandlers: ShopifyWebhookHandlers,
  val monolithWebhookHandlers: MonolithWebhookHandlers,
  /** What `/health` reads; [dssModule] marks it once the warm-up is done, whatever the outcome. */
  val readiness: Readiness,
  /** The production warm-up over this graph's own clients; `main` hands it to [dssModule], the tests hand in none. */
  val warmUp: WarmUp,
) : AutoCloseable {
  /** Closes every HTTP client with [runCatching] so a single failure doesn't skip the others. */
  override fun close() {
    runCatching { httpClient.close() }
      .onFailure { log.warn(it) { "[shutdown] httpClient.close threw" } }
    runCatching { monolithHttpClient.close() }
      .onFailure { log.warn(it) { "[shutdown] monolithHttpClient.close threw" } }
    runCatching { webhookMonolithHttpClient.close() }
      .onFailure { log.warn(it) { "[shutdown] webhookMonolithHttpClient.close threw" } }
  }
}

/**
 * Builds the [DssDependencies] graph from [config]. Every collaborator has a sensible
 * production default; tests swap in fakes by overriding the corresponding parameter. Defaults
 * are evaluated lazily and can reference earlier parameters, so overriding [httpClient] (for
 * example, the rewriting client that pins Shopify calls to a fake server) flows through to the
 * [shopifyGraphqlServiceFactory] and [oauthClient] defaults automatically.
 *
 * Example test setup:
 * ```
 * val deps = dssDependencies(
 *   testConfig(),
 *   httpClient = rewritingClient,
 *   monolithService = FakeMonolithService(),
 *   shopTokens = InMemoryShopTokenStore(mapOf(shop to ShopifyAdminToken("shpat_test"))),
 * )
 * val handler = deps.shopifyWebhookHandlers
 * ```
 */
fun dssDependencies(
  config: Config,
  httpClient: HttpClient = createSharedHttpClient(),
  monolithHttpClient: HttpClient = createMonolithHttpClient(httpClient),
  monolithService: MonolithService = HttpMonolithService(
    httpClient = monolithHttpClient,
    baseUrl = config.monolithBaseUrl,
    apiPathPrefix = config.monolithApiPrefix,
    apiKey = config.dssToMonolithApiKey,
  ),
  /** The webhook handlers' way to the monolith: the same engine, the retries that fit a webhook's budget. */
  webhookMonolithHttpClient: HttpClient = createMonolithHttpClient(httpClient, maxRetries = WEBHOOK_MONOLITH_MAX_RETRIES),
  /**
   * The monolith as the webhook handlers see it. A fake substituted for [monolithService] serves the webhooks too, so
   * what a test records as sent does not depend on which route sent it; the production service gets a sibling over
   * [webhookMonolithHttpClient].
   */
  webhookMonolithService: MonolithService =
    if (monolithService is HttpMonolithService) {
      HttpMonolithService(
        httpClient = webhookMonolithHttpClient,
        baseUrl = config.monolithBaseUrl,
        apiPathPrefix = config.monolithApiPrefix,
        apiKey = config.dssToMonolithApiKey,
      )
    } else {
      monolithService
    },
  /**
   * The wall clock: when a webhook delivery was received, when an access problem was observed, and whether a cached
   * token is about to expire. A test hands in a fixed one to assert what was printed or reported.
   */
  clock: Clock = Clock.systemUTC(),
  shopTokens: ShopTokenStore = InMemoryShopTokenStore(clock = clock) { shop ->
    resolveShopTokenFromMonolith(monolithService, shop)
  },
  shopifyGraphqlServiceFactory: ShopifyGraphqlServiceFactory = HttpShopifyGraphqlServiceFactory(
    httpClient = httpClient,
    tokens = shopTokens,
    apiVersion = Config.SHOPIFY_API_VERSION,
  ),
  oauthClient: ShopifyOAuthService = HttpShopifyOAuthService(
    httpClient = httpClient,
    clientId = config.appClientId,
    clientSecret = config.appClientSecret,
    redirectUrl = config.redirectUrl,
    clock = clock,
  ),
  shopifyHmacVerifierService: ShopifyHmacVerifierService = ShopifyHmacVerifierService(config.appClientSecret),
  webhookMirrorBudget: Duration = WEBHOOK_MIRROR_BUDGET,
  webhookWriteGrace: Duration = WEBHOOK_WRITE_GRACE,
  webhookMirrorSlots: Semaphore = Semaphore(MAX_CONCURRENT_MIRRORS),
  /** What a delivery's `tookMs` is measured with. */
  webhookTimeSource: TimeSource = TimeSource.Monotonic,
  /** How the monolith-facing reads wait for a shop's Shopify bucket; a test hands in one that records instead. */
  shopifyReadPause: suspend (Duration) -> Unit = { delay(it) },
  /** What a shipments sync measures its budget on; a test hands in one it moves on by hand. */
  shipmentSyncTimeSource: TimeSource = TimeSource.Monotonic,
  shipmentSyncBudget: Duration = SHIPMENT_SYNC_BUDGET,
  /** One per process, so a status Shopify adds is warned about once, whichever route maps it first. */
  unknownProductStatusWarning: UnknownProductStatusWarning = UnknownProductStatusWarning(Config.SHOPIFY_API_VERSION),
  readiness: Readiness = Readiness(),
  /** The requests the warm-up sends the service itself: the shared client, to the port the server binds. */
  warmUpLoopback: WarmUpLoopbackService = HttpWarmUpLoopbackService(
    httpClient = httpClient,
    port = config.serverPort,
    hmacVerifier = shopifyHmacVerifierService,
  ),
): DssDependencies = DssDependencies(
  config = config,
  httpClient = httpClient,
  monolithHttpClient = monolithHttpClient,
  webhookMonolithHttpClient = webhookMonolithHttpClient,
  diagnosticsHandlers = DiagnosticsHandlers(config, readiness),
  shopifyStoreHandlers = ShopifyStoreHandlers(
    config.dssBaseUrl,
    shopifyGraphqlServiceFactory,
    monolithService,
    oauthClient,
    shopTokens,
    clock,
  ),
  oauthHandlers = OAuthHandlers(
    config.dssBaseUrl,
    config.portalBaseUrl + OutBoundMonolithPortalPaths.retailerPortalRoot,
    config.appCustom,
    oauthClient,
    shopifyGraphqlServiceFactory,
    monolithService,
    shopTokens,
    shopifyHmacVerifierService,
  ),
  embeddedAppHandlers = EmbeddedAppHandlers(
    // The link key is there exactly when the app is the public one: `Config.from` requires it of the public app alone.
    storeFormLink = config.shopLinkKey?.let { key ->
      StoreFormLink(config.portalBaseUrl + OutBoundMonolithPortalPaths.createShopifyStore, key, clock)
    },
    appClientId = config.appClientId,
    appClientSecret = config.appClientSecret,
    shopifyOAuthService = oauthClient,
    shopTokens = shopTokens,
    dssBaseUrl = config.dssBaseUrl,
    portalUrl = config.portalBaseUrl + OutBoundMonolithPortalPaths.retailerPortalRoot,
    monolithService = monolithService,
    shopifyGraphqlServiceFactory = shopifyGraphqlServiceFactory,
    shopifyHmacVerifierService = shopifyHmacVerifierService,
    clock = clock,
  ),
  shopifyWebhookHandlers = ShopifyWebhookHandlers(
    shopifyGraphqlServiceFactory,
    shopTokens,
    webhookMonolithService,
    shopifyHmacVerifierService,
    unknownProductStatusWarning,
    webhookMirrorBudget,
    webhookWriteGrace,
    webhookMirrorSlots,
    clock,
    webhookTimeSource,
  ),
  monolithWebhookHandlers = MonolithWebhookHandlers(
    shopifyGraphqlServiceFactory,
    monolithService,
    shopTokens,
    shopifyReadPause,
    unknownProductStatusWarning,
    clock,
    shipmentSyncTimeSource,
    shipmentSyncBudget,
  ),
  readiness = readiness,
  // The workflow keeps its own deadline and reports the steps it had to cut short or skip; the module's bound, a
  // second later, is the backstop for a step that ignores its cancellation. The monolith is asked through the
  // webhook service (one retry), so a monolith that is down costs the first step ~10.5 s and the rest still runs.
  // A shared secret the monolith refuses ends the process instead of opening the gate.
  warmUp = WarmUp(
    budget = WARM_UP_BUDGET + 1.seconds,
    refuseTraffic = ::exitRefusingTraffic,
  ) { serverBound, traceId ->
    warmUpBeforeTakingTraffic(
      monolith = webhookMonolithService,
      loopback = warmUpLoopback,
      serverBound = serverBound,
      traceId = traceId,
      budget = WARM_UP_BUDGET,
    ).verdict
  },
)
