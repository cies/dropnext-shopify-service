package dropnext.dss.workflow

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.contract.UpdateStoreApiKeyRequest
import dropnext.dss.domain.MonolithPersistOutcome
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopInstallReport
import dropnext.dss.domain.ShopifyAccessScopeReport
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.domain.ShopifyShopRef
import dropnext.dss.lib.monolith.MonolithError
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.monolith.logMonolithFailure
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlService
import dropnext.dss.lib.shopify.token.ShopTokenStore
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.withTimeoutOrNull


private val log = KotlinLogging.logger {}

/**
 * What the steps after the code exchange may take together. A merchant's browser waits for the page, and a refresh
 * re-sends a code Shopify already spent, so the page has to arrive while they are still looking at it.
 */
val INSTALL_BUDGET: Duration = 30.seconds

/**
 * Everything that happens after the OAuth code exchange handed us a shop's Admin token and its scopes: hold the
 * scopes against what the service needs, learn the shop's canonical domain and id, remember the token under that
 * domain, persist it to the monolith, register the webhook subscriptions, and count the catalog as a smoke test.
 *
 * Nothing here fails the installation: each step that cannot be completed is reported on the
 * confirmation page instead, because the token is already ours and a merchant who sees an error
 * page would only reinstall.
 * Each step gets what is left of [budget], so the page renders even when Shopify or the monolith hangs;
 * a step cut short is reported as failed, and the most important steps run first.
 */
suspend fun installShop(
  shopify: ShopifyGraphqlService,
  monolith: MonolithService,
  tokens: ShopTokenStore,
  token: ShopifyAdminToken,
  grantedScopeHandles: List<String>,
  webhookCallbackUrl: String,
  budget: Duration = INSTALL_BUDGET,
): ShopInstallReport {
  val deadline = TimeSource.Monotonic.markNow() + budget
  suspend fun <T : Any> withinBudget(step: String, block: suspend () -> T): T? {
    val answer = withTimeoutOrNull(-deadline.elapsedNow()) { block() }
    if (answer == null) log.warn { "Install step cut short step=$step reason=budget_exhausted budget=$budget" }
    return answer
  }

  val accessScopes = ShopifyAccessScopeReport.from(grantedScopeHandles)
  if (!accessScopes.isComplete) {
    log.warn { "OAuth grant lacks required scopes missing=${accessScopes.missing.joinToString(",") { it.handle }}" }
  }
  val identity = when (val loaded = withinBudget("shop_identity") { shopify.shopIdentity() }) {
    is Success -> loaded.value
    is Failure -> {
      log.warn { "Shop identity lookup failed: ${loaded.reason.message}" }
      null
    }
    null -> null
  }
  val domain = identity?.domain ?: shopify.shop
  tokens.remember(domain, token)
  // The MDC names the shop Shopify redirected for; the canonical domain is worth naming only where it differs.
  val canonical = domain.normalizedShopifyHost.takeIf { it != shopify.shop.normalizedShopifyHost }
  log.info { "OAuth token cached in memory" + canonical?.let { " canonicalShop=$it" }.orEmpty() }

  val monolithPersist = withinBudget("persist_token") {
    persistTokenToMonolith(
      monolith,
      domain,
      identity?.shopRef,
      token,
      grantedAccessScopes = accessScopes.grantedHandles,
      missingAccessScopes = accessScopes.missing.map { it.handle },
    )
  } ?: MonolithPersistOutcome.Failed(httpStatus = null, detail = null, storeNotFound = false)

  val webhooks = withinBudget("register_webhooks") { registerShopifyWebhooks(shopify, webhookCallbackUrl) }
    ?: unfinishedWebhookRegistrationReport()

  val productCount = when (val counted = withinBudget("product_count") { shopify.productCount() }) {
    is Success -> counted.value.also {
      log.info { "Product count after OAuth: products=${it.count} exact=${it.isExact}" }
    }

    is Failure -> {
      log.warn { "Product count after OAuth failed: ${counted.reason.message}" }
      null
    }

    null -> null
  }

  return ShopInstallReport(
    shop = domain,
    shopRef = identity?.shopRef,
    accessScopes = accessScopes,
    monolithPersist = monolithPersist,
    productCount = productCount,
    webhookCallbackUrl = webhookCallbackUrl,
    webhooks = webhooks,
  )
}

/**
 * Persists a Shopify Admin token to the monolith; answers what the page renders. The two scope lists are the grant the
 * token came with, which only an install knows: from them the monolith clears or sets a store's need for
 * re-authorization. A token re-sent without them (`null`) leaves what the monolith knows of the grant as it is.
 */
suspend fun persistTokenToMonolith(
  monolith: MonolithService,
  shop: ShopDomain,
  shopRef: ShopifyShopRef?,
  token: ShopifyAdminToken,
  grantedAccessScopes: List<String>?,
  missingAccessScopes: List<String>?,
): MonolithPersistOutcome {
  val request = UpdateStoreApiKeyRequest(
    shopifySubdomain = shop.subdomainOnly,
    // Null when the identity lookup failed: the monolith keeps the id it has. Zero used to stand in for
    // this and locked a fresh store to shop id zero, so every later, real install of it was a mismatch.
    shopifyShopRef = shopRef?.value,
    apiKey = token.value,
    grantedAccessScopes = grantedAccessScopes,
    missingAccessScopes = missingAccessScopes,
  )
  return when (val result = monolith.putStoreApiKey(request)) {
    is Success -> {
      log.info { "Monolith store api-key updated storeId=${result.value}" }
      MonolithPersistOutcome.Persisted(storeId = result.value)
    }

    is Failure -> {
      logMonolithFailure("putStoreApiKey", result.reason)
      when (val error = result.reason) {
        is MonolithError.Rejected -> {
          val envelope = error.body.takeIf { it.isContractEnvelope }
          MonolithPersistOutcome.Failed(
            httpStatus = error.status,
            detail = envelope?.message,
            storeNotFound = envelope != null && error.status == 404,
          )
        }

        is MonolithError.Undecodable ->
          MonolithPersistOutcome.Failed(httpStatus = error.status, detail = null, storeNotFound = false)

        is MonolithError.Transport ->
          MonolithPersistOutcome.Failed(httpStatus = null, detail = null, storeNotFound = false)
      }
    }
  }
}
