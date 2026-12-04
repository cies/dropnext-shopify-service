package dropnext.dss.workflow

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.domain.EmbeddedAppState
import dropnext.dss.domain.InstallReason
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopInstallReport
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlServiceFactory
import dropnext.dss.lib.shopify.oauth.OAuthError
import dropnext.dss.lib.shopify.oauth.ShopifyOAuthService
import dropnext.dss.lib.shopify.token.ShopLookup
import dropnext.dss.lib.shopify.token.ShopTokenStore
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock


private val log = KotlinLogging.logger {}

/** What `POST /app/install` came to: nothing to exchange, an exchange Shopify refused, or an install that ran. */
sealed interface TokenExchangeOutcome {

  /** [state] needed no token (awaiting its claim, connected), or could not be asked ([EmbeddedAppState.Unavailable]). */
  data class NotExchanged(val state: EmbeddedAppState) : TokenExchangeOutcome

  data class ExchangeFailed(val error: OAuthError) : TokenExchangeOutcome

  data class Installed(val report: ShopInstallReport) : TokenExchangeOutcome
}

/**
 * One lock per shop, so two tabs opening the app at once exchange once: the second decides after the first has handed
 * its token to the monolith. In-process only: two instances may still both exchange, and Shopify then keeps the later
 * token (see [installShopByTokenExchange]).
 */
class ShopInstallLocks {
  /** A mutex is a few words, and only shops that opened the app without a token ever get one. */
  private val locks = ConcurrentHashMap<ShopDomain, Mutex>()

  suspend fun <T> withLock(shop: ShopDomain, block: suspend () -> T): T =
    locks.computeIfAbsent(shop) { Mutex() }.withLock { block() }
}

/**
 * The public app's install, which Shopify's managed installation leaves to the embedded page: decide, exchange the ID
 * token App Bridge issued for the shop's token, and run what follows every grant ([installShop]).
 *
 * Shopify keeps one current token per app and shop, and a new one retires the old. So the shop's state is decided again
 * here, under [locks], whatever the page saw when it asked: a pending installation or a connected store is never
 * exchanged for, as a replayed or doubled request would otherwise disconnect a working store at its next refresh.
 *
 * Where the token goes follows from why it was needed. A store whose token works but whose grant lacks a scope gets the
 * new token at once, as the exchange just retired its old one. Anything else is held for a retailer's claim, as a
 * reinstall always was: a store whose token stopped working may be a shop that changed hands after an uninstall.
 */
suspend fun installShopByTokenExchange(
  shop: ShopDomain,
  idToken: String,
  oauth: ShopifyOAuthService,
  monolith: MonolithService,
  shopifyServices: ShopifyGraphqlServiceFactory,
  tokens: ShopTokenStore,
  webhookCallbackUrl: String,
  locks: ShopInstallLocks,
): TokenExchangeOutcome = locks.withLock(shop) {
  val state = embeddedAppStateOf(shop, monolith, shopifyServices, webhookCallbackUrl)
  val reason = (state as? EmbeddedAppState.Install)?.reason
    ?: return@withLock TokenExchangeOutcome.NotExchanged(state)

  val grant = when (val exchanged = oauth.exchangeIdToken(shop, idToken)) {
    is Success -> exchanged.value
    is Failure -> {
      log.warn { "Token exchange failed reason=${reason.label} error=${exchanged.reason.message}" }
      return@withLock TokenExchangeOutcome.ExchangeFailed(exchanged.reason)
    }
  }
  log.info { "Token exchanged reason=${reason.label}" }
  val holdForClaim = reason != InstallReason.GRANT_INCOMPLETE
  if (holdForClaim) warnOfAPendingInstallationMeanwhile(shop, monolith)

  // Remembered so the factory can build the Shopify service the install's steps use, as the OAuth callback does;
  // `installShop` drops it again when it holds the install for a retailer.
  tokens.remember(shop, grant.token, grant.expiry?.expiresAt)
  val shopify = (shopifyServices.forShop(shop) as? ShopLookup.Found)?.value ?: run {
    log.error { "No Shopify service for a token just exchanged and remembered" }
    tokens.forget(shop, grant.token)
    return@withLock TokenExchangeOutcome.NotExchanged(EmbeddedAppState.Unavailable)
  }
  val report = installShop(
    shopify = shopify,
    monolith = monolith,
    tokens = tokens,
    token = grant.token,
    grantedScopeHandles = grant.scopeHandles,
    webhookCallbackUrl = webhookCallbackUrl,
    tokenExpiry = grant.expiry,
    holdAsPendingInstallation = holdForClaim,
  )
  TokenExchangeOutcome.Installed(report)
}

/**
 * Two instances of this service each hold their own lock, so both may exchange. The later token is the one Shopify
 * keeps, and the monolith keeps whichever hold arrives last: when that is the retired one, its first refresh is refused
 * and the store is flagged for reconnecting, which brings the merchant back here. Not prevented, but said, since it is
 * the one way an install made here can end up with a dead token.
 */
private suspend fun warnOfAPendingInstallationMeanwhile(shop: ShopDomain, monolith: MonolithService) {
  val pending = monolith.getPendingInstallation(shop.subdomainOnly)
  if (pending is Success && pending.value != null) {
    log.warn {
      "A pending installation appeared during the token exchange: another instance exchanged too, " +
        "and the later token is the one Shopify keeps"
    }
  }
}

private val InstallReason.label: String get() = name.lowercase()
