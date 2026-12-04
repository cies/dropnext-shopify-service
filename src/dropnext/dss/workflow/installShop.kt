package dropnext.dss.workflow

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.contract.PendingInstallationRequest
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
import dropnext.dss.lib.shopify.graphql.ShopIdentityInfo
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlService
import dropnext.dss.lib.shopify.oauth.ShopifyTokenExpiry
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
 * scopes against what the service needs, learn the shop's canonical domain and id, remember the token (and when it
 * expires) under that domain (unless the install is held for a retailer), persist it with its refresh token to the monolith, register the webhook subscriptions, and count the catalog as a smoke test.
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
  /** What makes [token] an expiring one; null for a non-expiring token. Handed to the monolith, never cached. */
  tokenExpiry: ShopifyTokenExpiry? = null,
  /**
   * The public app's install: the monolith holds it as a pending installation (`PUT /pending-installations`) until a
   * signed-in retailer user makes it a store, and nothing is counted, as no store reads the count. The token leaves the
   * cache once the steps are done: it is no store's yet, and a retailer may discard it instead.
   */
  holdAsPendingInstallation: Boolean = false,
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
  if (!holdAsPendingInstallation) {
    tokens.remember(domain, token, tokenExpiry?.expiresAt)
    // The MDC names the shop Shopify redirected for; the canonical domain is worth naming only where it differs.
    val canonical = domain.normalizedShopifyHost.takeIf { it != shopify.shop.normalizedShopifyHost }
    log.info { "OAuth token cached in memory" + canonical?.let { " canonicalShop=$it" }.orEmpty() }
  }

  val monolithPersist = withinBudget("persist_token") {
    if (holdAsPendingInstallation) {
      holdPendingInstallation(monolith, identity, token, accessScopes, tokenExpiry)
    } else {
      persistTokenToMonolith(
        monolith,
        domain,
        identity?.shopRef,
        token,
        grantedAccessScopes = accessScopes.grantedHandles,
        missingAccessScopes = accessScopes.missing.map { it.handle },
        tokenExpiry = tokenExpiry,
      )
    }
  } ?: MonolithPersistOutcome.Failed(httpStatus = null, detail = null, storeNotFound = false)

  val webhooks = withinBudget("register_webhooks") { registerShopifyWebhooks(shopify, webhookCallbackUrl) }
    ?: unfinishedWebhookRegistrationReport()

  // A pending installation is no store yet, so nothing reads the count.
  val productCount = if (holdAsPendingInstallation) null else {
    when (val counted = withinBudget("product_count") { shopify.productCount() }) {
      is Success -> counted.value.also {
        log.info { "Product count after OAuth: products=${it.count} exact=${it.isExact}" }
      }

      is Failure -> {
        log.warn { "Product count after OAuth failed: ${counted.reason.message}" }
        null
      }

      null -> null
    }
  }

  if (holdAsPendingInstallation) {
    // The cache holds only a token a store holds. This one becomes a store's when a retailer claims it, and the
    // monolith's lookup answers it from then on; a discard, which no one tells this service of, leaves nothing behind.
    // The callback remembered it to build the Shopify service, which keeps its own copy until the steps are done.
    tokens.forget(shopify.shop, token)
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
 * Hands the public app's install to the monolith, which holds it until a retailer user claims it: the shop's identity,
 * name and country (which prefill the store form), the token with what makes it expire, and the grant. Without the
 * identity there is nothing to hold it under, so the install is not saved.
 */
suspend fun holdPendingInstallation(
  monolith: MonolithService,
  identity: ShopIdentityInfo?,
  token: ShopifyAdminToken,
  accessScopes: ShopifyAccessScopeReport,
  tokenExpiry: ShopifyTokenExpiry?,
): MonolithPersistOutcome {
  val shopRef = identity?.shopRef
  if (shopRef == null) {
    log.warn { "Pending installation not held: the shop's identity is unknown" }
    return MonolithPersistOutcome.Failed(httpStatus = null, detail = null, storeNotFound = false)
  }
  val request = PendingInstallationRequest(
    shopifyShopDomain = identity.domain.normalizedShopifyHost,
    shopifyShopRef = shopRef.value,
    shopName = identity.name,
    shopCountryCode = identity.countryCode,
    apiKey = token.value,
    refreshToken = tokenExpiry?.refreshToken?.value,
    expiresIn = tokenExpiry?.expiresInSeconds,
    refreshTokenExpiresIn = tokenExpiry?.refreshTokenExpiresInSeconds,
    grantedAccessScopes = accessScopes.grantedHandles,
    missingAccessScopes = accessScopes.missing.map { it.handle },
  )
  return when (val result = monolith.putPendingInstallation(request)) {
    is Success -> {
      log.info { "Monolith holds the pending installation claimed=${result.value.claimed}" }
      MonolithPersistOutcome.HeldForClaim
    }

    is Failure -> {
      logMonolithFailure("putPendingInstallation", result.reason)
      val error = result.reason
      val envelope = (error as? MonolithError.Rejected)?.body?.takeIf { it.isContractEnvelope }
      val status = when (error) {
        is MonolithError.Rejected -> error.status
        is MonolithError.Undecodable -> error.status
        is MonolithError.Transport -> null
      }
      MonolithPersistOutcome.Failed(httpStatus = status, detail = envelope?.message, storeNotFound = false)
    }
  }
}

/**
 * Persists a Shopify Admin token to the monolith; answers what the page renders. The two scope lists are the grant the
 * token came with, which only an install knows: from them the monolith clears or sets a store's need for
 * re-authorization. A token re-sent without them (`null`) leaves what the monolith knows of the grant as it is.
 * An expiring token goes with its [tokenExpiry]: the monolith keeps the refresh token and refreshes the token from then on.
 */
suspend fun persistTokenToMonolith(
  monolith: MonolithService,
  shop: ShopDomain,
  shopRef: ShopifyShopRef?,
  token: ShopifyAdminToken,
  grantedAccessScopes: List<String>?,
  missingAccessScopes: List<String>?,
  tokenExpiry: ShopifyTokenExpiry?,
): MonolithPersistOutcome {
  val request = UpdateStoreApiKeyRequest(
    shopifySubdomain = shop.subdomainOnly,
    // Null when the identity lookup failed: the monolith keeps the id it has. Zero used to stand in for
    // this and locked a fresh store to shop id zero, so every later, real install of it was a mismatch.
    shopifyShopRef = shopRef?.value,
    apiKey = token.value,
    grantedAccessScopes = grantedAccessScopes,
    missingAccessScopes = missingAccessScopes,
    refreshToken = tokenExpiry?.refreshToken?.value,
    expiresIn = tokenExpiry?.expiresInSeconds,
    refreshTokenExpiresIn = tokenExpiry?.refreshTokenExpiresInSeconds,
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
