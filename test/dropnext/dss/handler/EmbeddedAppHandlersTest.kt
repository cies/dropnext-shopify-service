package dropnext.dss.handler

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.lib.shopify.oauth.OAuthError
import dropnext.dss.domain.ShopifyRefreshToken
import dropnext.dss.lib.shopify.oauth.ShopifyAccessGrant
import dropnext.dss.lib.shopify.oauth.ShopifyTokenExpiry
import dropnext.dss.lib.shopify.webhook.ShopifyWebhookTopic
import dropnext.dss.testutil.fixture.testShopIdentity
import dropnext.dss.domain.ShopifyShopLinkKey
import dropnext.dss.domain.ShopifyAccessScope
import dropnext.dss.lib.crypto.SHOP_LINK_TOKEN_LIFETIME
import dropnext.dss.lib.crypto.cspScriptHash
import dropnext.dss.lib.monolith.OutBoundMonolithPortalPaths
import dropnext.dss.lib.monolith.PendingInstallation
import dropnext.dss.lib.shopify.graphql.ShopifyError
import dropnext.dss.path.Paths
import dropnext.dss.presentation.embeddedAppInstallScript
import dropnext.dss.testutil.fake.FakeMonolithService
import dropnext.dss.testutil.fake.FakeShopifyGraphqlService
import dropnext.dss.testutil.fake.FakeShopifyOAuthService
import dropnext.dss.testutil.fixture.ACME_SHOP
import dropnext.dss.testutil.fixture.TEST_APP_SECRET
import dropnext.dss.testutil.fixture.TEST_SHOP_LINK_KEY
import dropnext.dss.testutil.fixture.testConfig
import dropnext.dss.testutil.fixture.testDependencies
import dropnext.dss.testutil.helper.GLOBAL_LOG_REGISTRY
import dropnext.dss.testutil.helper.capturingLogs
import dropnext.dss.testutil.helper.hexHmacSha256
import dropnext.dss.testutil.helper.idTokenClaims
import dropnext.dss.testutil.helper.signedIdToken
import dropnext.dss.testutil.helper.verifiedShopLinkSubdomain
import dropnext.dss.testutil.helper.withDssApp
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.encodeURLParameter
import io.ktor.http.formUrlEncode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock


/**
 * The public app's embedded page through the production module. Shopify signs the page's query with the app secret,
 * as it signs the OAuth callback; the tests sign it the same way.
 */
class EmbeddedAppHandlersTest {

  private val now = Instant.parse("2026-12-03T12:00:00Z")
  private val clock = Clock.fixed(now, ZoneOffset.UTC)
  private val publicApp = testConfig(appCustom = false, monolithBaseUrl = "https://portal.test/api/shopify-service/v1")

  /** The parameters Shopify loads the page with, but the HMAC. */
  private fun appQuery(signedAt: Instant = now): Map<String, String> = mapOf(
    "embedded" to "1",
    "host" to "YWRtaW4uc2hvcGlmeS5jb20vc3RvcmUvYWNtZQ",
    "shop" to ACME_SHOP.normalizedShopifyHost,
    "timestamp" to signedAt.epochSecond.toString(),
  )

  /** Shopify's HMAC of a query: every parameter but the HMAC, sorted, signed with the app secret. */
  private fun queryHmac(params: Map<String, String>): String =
    hexHmacSha256(TEST_APP_SECRET, params.toSortedMap().entries.joinToString("&") { "${it.key}=${it.value}" })

  /** [sent] as the page is loaded with it, under [hmac]; null sends no `hmac` at all. */
  private fun appUrl(sent: Map<String, String>, hmac: String?): String {
    val query = Parameters.build {
      sent.forEach { (key, value) -> append(key, value) }
      hmac?.let { append("hmac", it) }
    }
    return "${Paths.app}?${query.formUrlEncode()}"
  }

  private fun signedAppUrl(signedAt: Instant = now, hmac: String? = null): String {
    val params = appQuery(signedAt)
    return appUrl(params, hmac ?: queryHmac(params))
  }

  private fun connectedMonolith() = FakeMonolithService()

  private fun deps(
    monolith: FakeMonolithService,
    shopify: FakeShopifyGraphqlService? = FakeShopifyGraphqlService(ACME_SHOP),
    oauth: FakeShopifyOAuthService = FakeShopifyOAuthService(),
  ) = testDependencies(config = publicApp, monolith = monolith, shopify = shopify, oauthClient = oauth, clock = clock)

  /** An ID token App Bridge would have issued to acme's admin a few seconds ago. */
  private val idToken = signedIdToken(idTokenClaims(issuedAt = now - Duration.ofSeconds(5)))

  /** An expiring grant of every scope, as Shopify's token exchange answers it. */
  private val expiringGrant = ShopifyAccessGrant(
    ShopifyAdminToken("shpat_exchanged"),
    ShopifyAccessScope.entries.map { it.handle },
    ShopifyTokenExpiry(
      expiresAt = now.plusSeconds(3600),
      expiresInSeconds = 3600,
      refreshToken = ShopifyRefreshToken("shprt_must_not_leak"),
      refreshTokenExpiresInSeconds = 7776000,
    ),
  )

  private suspend fun io.ktor.client.HttpClient.postInstall(bearer: String? = idToken): HttpResponse =
    post(Paths.appInstall) { bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") } }

  /** The page with the white space between its tags taken out, so an assertion can name what stands next to what. */
  private suspend fun HttpResponse.page() = bodyAsText().replace(Regex(">\\s+<"), "><")

  @Test
  fun `a connected store's page links to DropNext in a new tab, framed by its shop only, App Bridge first`() =
    withDssApp(deps(connectedMonolith())) { client ->
      val r = client.get(signedAppUrl())

      assert(r.status == HttpStatusCode.OK)
      val csp = r.headers["Content-Security-Policy"]!!
      assert(csp.startsWith("frame-ancestors https://acme.myshopify.com https://admin.shopify.com;"))
      assert(r.headers[HttpHeaders.CacheControl] == "no-store")
      assert(r.headers["Referrer-Policy"] == "no-referrer")
      val page = r.page()
      assert("<h1>Connected to DropNext</h1>" in page)
      assert("""<a href="https://portal.test/retailer-portal" class="button" target="_blank">Open DropNext</a>""" in page)
      val appBridgeFirst = """<head><meta name="shopify-api-key" content="client-id-test">""" +
        """<script src="https://cdn.shopify.com/shopifycloud/app-bridge.js"></script>"""
      assert(appBridgeFirst in page)
      assert("All ${ShopifyAccessScope.entries.size} required access scopes granted." in page)
    }

  /**
   * Where the OAuth callback lands after the grant, and where a merchant who closed the tab comes back to: the page links
   * to the store form with a shop link the monolith accepts, minted for this load.
   */
  @Test
  fun `a pending installation awaits its claim, and the page links to the store form with a fresh shop link`() {
    val monolith = FakeMonolithService().apply {
      getStoreReturnsNotFound = true
      pendingInstallation = PendingInstallation(claimed = false)
    }
    withDssApp(deps(monolith)) { client ->
      val r = client.get(signedAppUrl())

      assert(r.status == HttpStatusCode.OK)
      val page = r.page()
      assert("<h1>Finish connecting to DropNext</h1>" in page)
      // DropNext has no sign-up of its own: an account is requested, as its sign-in says.
      assert("No DropNext account yet? The sign-in page says how to request one." in page)
      // The saved form opens the app in a new admin tab, so this one is told it may go.
      assert("DropNext then opens this app again, connected, in that tab: you can close this one." in page)
      val storeForm = "https://portal.test${OutBoundMonolithPortalPaths.createShopifyStore}?token="
      val link = Regex("""<a href="(${Regex.escape(storeForm)}[^"]*)" class="button" target="_blank">Finish in DropNext</a>""")
      val token = link.find(page)!!.groupValues[1].removePrefix(storeForm)
      assert(verifiedShopLinkSubdomain(token, ShopifyShopLinkKey(TEST_SHOP_LINK_KEY), now) == "acme")
      assert(verifiedShopLinkSubdomain(token, ShopifyShopLinkKey(TEST_SHOP_LINK_KEY), now + SHOP_LINK_TOKEN_LIFETIME) == null)
      assert(monolith.getPendingInstallationCalls.single() == "acme")
    }
  }

  /**
   * A reinstall or a re-authorization of a shop that has a store: the store's token may well still resolve, but the
   * install that matters now waits for its claim. The page must not call that connected.
   */
  @Test
  fun `a pending installation wins over a store whose token resolves`() {
    val monolith = FakeMonolithService().apply { pendingInstallation = PendingInstallation(claimed = false) }
    val shopify = FakeShopifyGraphqlService(ACME_SHOP)
    withDssApp(deps(monolith, shopify)) { client ->
      val page = client.get(signedAppUrl()).page()

      assert("<h1>Finish connecting to DropNext</h1>" in page)
      assert(monolith.getStoreCalls.isEmpty())
      assert(shopify.accessScopeHandlesCalls.isEmpty())
    }
  }

  @Test
  fun `a pending installation the monolith cannot be asked about shows that the status is unknown`() {
    val monolith = FakeMonolithService().apply { getPendingInstallationTransportFailure = true }
    withDssApp(deps(monolith)) { client ->
      val r = client.get(signedAppUrl())

      assert(r.status == HttpStatusCode.ServiceUnavailable)
      assert("<h1>The status cannot be shown right now</h1>" in r.page())
      assert(monolith.getStoreCalls.isEmpty())
    }
  }

  /**
   * The browser runs the inline script only if its bytes hash to what the CSP names, so the script is read from the
   * page exactly as sent: a builder that indented it would leave the page dead in the admin.
   */
  @Test
  fun `a shop without a token gets the script that installs, allowed by the hash of its bytes as sent`() {
    val monolith = FakeMonolithService().apply { getStoreReturnsNotFound = true }
    withDssApp(deps(monolith)) { client ->
      val r = client.get(signedAppUrl())

      assert(r.status == HttpStatusCode.OK)
      val body = r.bodyAsText()
      val sent = Regex("<script>(.*?)</script>", RegexOption.DOT_MATCHES_ALL).findAll(body).single().groupValues[1]
      assert(sent == embeddedAppInstallScript(Paths.appInstall))
      assert("'${cspScriptHash(sent)}'" in r.headers["Content-Security-Policy"]!!)
      assert("fetch(\"/app/install\"" in sent)
      val page = r.page()
      assert("<h1>Connecting to DropNext</h1>" in page)
      assert("""<p id="install-status">Connecting acme.myshopify.com to DropNext…</p>""" in page)
    }
  }

  @Test
  fun `a store whose grant lacks a scope needs an install again`() {
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      accessScopeHandlesResult = Success(ShopifyAccessScope.entries.drop(1).map { it.handle })
    }
    withDssApp(deps(connectedMonolith(), shopify)) { client ->
      val page = client.get(signedAppUrl()).page()

      assert("<h1>Connecting to DropNext</h1>" in page)
    }
  }

  /** The store's token was revoked without an uninstall reaching us: a token exchange gets a new one. */
  @Test
  fun `a store whose token Shopify refuses needs an install again`() {
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      accessScopeHandlesResult = Failure(ShopifyError.TokenRejected(401))
    }
    withDssApp(deps(connectedMonolith(), shopify)) { client ->
      val r = client.get(signedAppUrl())

      assert(r.status == HttpStatusCode.OK)
      assert("<h1>Connecting to DropNext</h1>" in r.page())
    }
  }

  /** A store connected through another app: Shopify refuses its token with a `403` rather than a `401`. */
  @Test
  fun `a store whose token Shopify forbids needs an install again`() {
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      accessScopeHandlesResult = Failure(ShopifyError.HttpError(403))
    }
    withDssApp(deps(connectedMonolith(), shopify)) { client ->
      val r = client.get(signedAppUrl())

      assert(r.status == HttpStatusCode.OK)
      assert("<h1>Connecting to DropNext</h1>" in r.page())
    }
  }

  /** Shopify down says nothing about the token: an exchange on a guess would retire a token that may well work. */
  @Test
  fun `a store whose scopes Shopify cannot answer for now shows that the status is unknown`() {
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      accessScopeHandlesResult = Failure(ShopifyError.HttpError(503))
    }
    withDssApp(deps(connectedMonolith(), shopify)) { client ->
      val r = client.get(signedAppUrl())

      assert(r.status == HttpStatusCode.ServiceUnavailable)
      assert("<h1>The status cannot be shown right now</h1>" in r.page())
    }
  }

  /** A token lookup the monolith did not answer is no answer: a guess could exchange a connected shop's token away. */
  @Test
  fun `a store whose token cannot be looked up shows that the status is unknown`() =
    withDssApp(testDependencies(config = publicApp, tokenSourceUnavailable = true, clock = clock)) { client ->
      val r = client.get(signedAppUrl())

      assert(r.status == HttpStatusCode.ServiceUnavailable)
      assert("<h1>The status cannot be shown right now</h1>" in r.page())
    }

  @Test
  fun `a monolith that cannot be asked shows that the status is unknown, and runs no install script`() {
    val monolith = FakeMonolithService().apply { getStoreTransportFailure = true }
    withDssApp(deps(monolith)) { client ->
      val r = client.get(signedAppUrl())

      assert(r.status == HttpStatusCode.ServiceUnavailable)
      val page = r.page()
      assert("<h1>The status cannot be shown right now</h1>" in page)
      assert("<script>" !in page)
    }
  }

  @Test
  fun `a forged hmac and a query signed over an hour ago are refused`() =
    withDssApp(deps(connectedMonolith())) { client ->
      val forged = client.get(signedAppUrl(hmac = "00".repeat(32)))
      val stale = client.get(signedAppUrl(signedAt = now - Duration.ofMinutes(61)))

      assert(forged.status == HttpStatusCode.Unauthorized)
      assert(forged.bodyAsText() == "Open the app from your Shopify admin again.")
      // Shopify's admin may frame the refusal, so the merchant reads it: there is no verified shop to name besides.
      assert(forged.headers["Content-Security-Policy"] == "frame-ancestors https://admin.shopify.com")
      assert(stale.status == HttpStatusCode.Unauthorized)
    }

  @Test
  fun `a query without an hmac, or without a timestamp, is refused`() =
    withDssApp(deps(connectedMonolith())) { client ->
      val unsigned = client.get(appUrl(appQuery(), hmac = null))
      val undated = appQuery() - "timestamp"
      val withoutTimestamp = client.get(appUrl(undated, queryHmac(undated)))

      assert(unsigned.status == HttpStatusCode.Unauthorized)
      assert(withoutTimestamp.status == HttpStatusCode.Unauthorized)
    }

  /** A clock that runs ahead is no reason to accept a query for longer: the window is an hour either way. */
  @Test
  fun `a query signed more than an hour ahead is refused`() =
    withDssApp(deps(connectedMonolith())) { client ->
      val r = client.get(signedAppUrl(signedAt = now + Duration.ofMinutes(61)))

      assert(r.status == HttpStatusCode.Unauthorized)
    }

  /** Shopify adds parameters such as `id_token`, and signs them with the rest: the check covers whatever it sent. */
  @Test
  fun `an extra parameter Shopify signed is accepted, and one changed after signing is refused`() =
    withDssApp(deps(connectedMonolith())) { client ->
      val withIdToken = appQuery() + ("id_token" to "eyJhbGciOiJIUzI1NiJ9.e30.signature")
      val hmac = queryHmac(withIdToken)
      val signed = client.get(appUrl(withIdToken, hmac))
      val tampered = client.get(appUrl(withIdToken + ("id_token" to "eyJhbGciOiJIUzI1NiJ9.e30.other"), hmac))

      assert(signed.status == HttpStatusCode.OK)
      assert(tampered.status == HttpStatusCode.Unauthorized)
    }

  /** The monolith links into the app without the client id, which only this service holds. */
  @Test
  fun `the admin app link redirects to the app in the shop's admin, under the app's client id`() =
    withDssApp(deps(connectedMonolith())) { client ->
      val r = client.get("${Paths.adminApp}?shop=acme.myshopify.com")

      assert(r.status == HttpStatusCode.Found)
      assert(r.headers[HttpHeaders.Location] == "https://acme.myshopify.com/admin/apps/client-id-test")
    }

  /** A browser reads `evil.com#.myshopify.com` as the host `evil.com`: nothing of the kind is redirected to. */
  @Test
  fun `the admin app link refuses a shop that is no Shopify shop, and one that is missing`() =
    withDssApp(deps(connectedMonolith())) { client ->
      val malformed = client.get("${Paths.adminApp}?shop=${"evil.com#.myshopify.com".encodeURLParameter()}")
      val missing = client.get(Paths.adminApp)

      assert(malformed.status == HttpStatusCode.BadRequest)
      assert(malformed.headers[HttpHeaders.Location] == null)
      assert(malformed.bodyAsText() == "Invalid shop: not a valid Shopify domain")
      assert(missing.status == HttpStatusCode.BadRequest)
    }

  @Test
  fun `the custom app has no admin app link`() =
    withDssApp(testDependencies(config = testConfig(appCustom = true), clock = clock)) { client ->
      val r = client.get("${Paths.adminApp}?shop=acme.myshopify.com")

      assert(r.status == HttpStatusCode.NotFound)
      assert(r.headers[HttpHeaders.Location] == null)
    }

  @Test
  fun `the custom app has no embedded page`() {
    val monolith = FakeMonolithService()
    withDssApp(testDependencies(config = testConfig(appCustom = true), monolith = monolith, clock = clock)) { client ->
      val r = client.get(signedAppUrl())

      assert(r.status == HttpStatusCode.NotFound)
      assert(monolith.getStoreCalls.isEmpty())
    }
  }

  // ---------- POST /app/install ----------

  /** What the OAuth callback used to hand the monolith for the public app, now from the token exchange. */
  @Test
  fun `the install of a shop without a store exchanges the ID token and holds the install for a retailer`() {
    val monolith = FakeMonolithService().apply { getStoreReturnsNotFound = true }
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      shopIdentityResult = Success(testShopIdentity(name = "Acme Apparel", countryCode = "US"))
    }
    val oauth = FakeShopifyOAuthService().apply { exchangeIdTokenResult = Success(expiringGrant) }
    withDssApp(deps(monolith, shopify, oauth)) { client ->
      val r = client.postInstall()

      assert(r.status == HttpStatusCode.OK)
      assert(r.bodyAsText() == """{"state":"awaiting_claim"}""")
      assert(r.headers[HttpHeaders.ContentType]?.startsWith("application/json") == true)
      assert(r.headers[HttpHeaders.CacheControl] == "no-store")
    }
    assert(oauth.exchangeIdTokenCalls.single().shop == ACME_SHOP)
    assert(oauth.exchangeIdTokenCalls.single().idToken == idToken)
    val held = monolith.putPendingInstallationCalls.single()
    assert(held.shopifyShopDomain == "acme.myshopify.com")
    assert(held.shopifyShopRef == 9988L)
    assert(held.shopName == "Acme Apparel")
    assert(held.shopCountryCode == "US")
    assert(held.apiKey == "shpat_exchanged")
    assert(held.refreshToken == "shprt_must_not_leak")
    assert(held.expiresIn == 3600L)
    assert(held.refreshTokenExpiresIn == 7776000L)
    assert(held.grantedAccessScopes == ShopifyAccessScope.entries.map { it.handle })
    assert(held.missingAccessScopes.isEmpty())
    assert(monolith.putStoreApiKeyCalls.isEmpty())
    assert(shopify.registerWebhookCalls.size == ShopifyWebhookTopic.known.size)
    // No store reads a count, so the install does not ask for one.
    assert(shopify.productCountCalls.isEmpty())
  }

  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `the install logs neither the ID token nor the tokens it got, and answers neither`() {
    val monolith = FakeMonolithService().apply { getStoreReturnsNotFound = true }
    val oauth = FakeShopifyOAuthService().apply { exchangeIdTokenResult = Success(expiringGrant) }
    val captured = capturingLogs {
      withDssApp(deps(monolith, oauth = oauth)) { client -> client.postInstall().bodyAsText() }
    }

    assert(captured.isNotEmpty())
    assert(captured.none { idToken in it })
    assert(captured.none { "shpat_exchanged" in it })
    assert(captured.none { "shprt_must_not_leak" in it })
    assert("shprt_must_not_leak" !in captured.value)
    assert(monolith.putPendingInstallationCalls.single().refreshToken == "shprt_must_not_leak")
  }

  /** A replayed or doubled request must never retire a working token. */
  @Test
  fun `the install of a connected store exchanges nothing and answers that it is connected`() {
    val oauth = FakeShopifyOAuthService()
    withDssApp(deps(connectedMonolith(), oauth = oauth)) { client ->
      val r = client.postInstall()

      assert(r.status == HttpStatusCode.OK)
      assert(r.bodyAsText() == """{"state":"connected"}""")
    }
    assert(oauth.exchangeIdTokenCalls.isEmpty())
  }

  @Test
  fun `the install of a store short of a scope puts the new token on the store, connected once the grant is complete`() {
    val monolith = connectedMonolith()
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      accessScopeHandlesResult = Success(ShopifyAccessScope.entries.drop(1).map { it.handle })
    }
    withDssApp(deps(monolith, shopify)) { client ->
      val r = client.postInstall()

      assert(r.status == HttpStatusCode.OK)
      assert(r.bodyAsText() == """{"state":"connected"}""")
    }
    assert(monolith.putStoreApiKeyCalls.single().apiKey == "shpat_fake_admin_token")
  }

  /** The page must not reload into another exchange: it says what is missing instead. */
  @Test
  fun `the install of a store whose new grant still lacks a scope answers so, rather than connected`() {
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      accessScopeHandlesResult = Success(ShopifyAccessScope.entries.drop(1).map { it.handle })
    }
    val oauth = FakeShopifyOAuthService().apply {
      exchangeIdTokenResult = Success(
        ShopifyAccessGrant(ShopifyAdminToken("shpat_short"), ShopifyAccessScope.entries.drop(1).map { it.handle }),
      )
    }
    withDssApp(deps(connectedMonolith(), shopify, oauth)) { client ->
      val r = client.postInstall()

      assert(r.status == HttpStatusCode.OK)
      assert(r.bodyAsText() == """{"state":"grant_incomplete"}""")
    }
  }

  @Test
  fun `the install without a bearer ID token is refused, and exchanges nothing`() {
    val oauth = FakeShopifyOAuthService()
    withDssApp(deps(FakeMonolithService(), oauth = oauth)) { client ->
      val none = client.postInstall(bearer = null)
      val basic = client.post(Paths.appInstall) { header(HttpHeaders.Authorization, "Basic $idToken") }

      assert(none.status == HttpStatusCode.Unauthorized)
      assert(basic.status == HttpStatusCode.Unauthorized)
    }
    assert(oauth.exchangeIdTokenCalls.isEmpty())
  }

  @Test
  fun `the install with an ID token that does not verify is refused, and exchanges nothing`() {
    val oauth = FakeShopifyOAuthService()
    val refused = listOf(
      "not-a-token",
      signedIdToken(idTokenClaims(issuedAt = now), secret = "shpss_another_app"),
      signedIdToken(idTokenClaims(issuedAt = now - Duration.ofMinutes(5))),
      signedIdToken(idTokenClaims(issuedAt = now, audience = "another-client-id")),
    )
    withDssApp(deps(FakeMonolithService(), oauth = oauth)) { client ->
      refused.forEach { token ->
        val r = client.postInstall(token)
        assert(r.status == HttpStatusCode.Unauthorized) { token }
        assert(r.bodyAsText() == "Open the app from your Shopify admin again.") { token }
      }
    }
    assert(oauth.exchangeIdTokenCalls.isEmpty())
  }

  /** The reason is the log's, never the answer's: a forger learns nothing about which check failed. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `a refused ID token is logged with its reason and without the token`() {
    val expired = signedIdToken(idTokenClaims(issuedAt = now - Duration.ofMinutes(5)))
    val lines = capturingLogs {
      withDssApp(deps(FakeMonolithService())) { client -> client.postInstall(expired) }
    }

    assert(lines.single { "the ID token did not verify" in it }.contains("reason=expired"))
    assert(lines.none { expired in it })
  }

  @Test
  fun `an ID token Shopify refuses to exchange is answered 401, so the page asks for a fresh one`() {
    val monolith = FakeMonolithService().apply { getStoreReturnsNotFound = true }
    val oauth = FakeShopifyOAuthService().apply { exchangeIdTokenResult = Failure(OAuthError.IdTokenRejected(400)) }
    withDssApp(deps(monolith, oauth = oauth)) { client ->
      val r = client.postInstall()

      assert(r.status == HttpStatusCode.Unauthorized)
    }
    assert(monolith.putPendingInstallationCalls.isEmpty())
  }

  @Test
  fun `a token endpoint that does not answer is a 502`() {
    val monolith = FakeMonolithService().apply { getStoreReturnsNotFound = true }
    val oauth = FakeShopifyOAuthService().apply {
      exchangeIdTokenResult = Failure(OAuthError.Transport("Shopify answered HTTP 503"))
    }
    withDssApp(deps(monolith, oauth = oauth)) { client ->
      val r = client.postInstall()

      assert(r.status == HttpStatusCode.BadGateway)
    }
  }

  @Test
  fun `a monolith that cannot be asked is a 503, and nothing is exchanged`() {
    val monolith = FakeMonolithService().apply { getPendingInstallationTransportFailure = true }
    val oauth = FakeShopifyOAuthService()
    withDssApp(deps(monolith, oauth = oauth)) { client ->
      val r = client.postInstall()

      assert(r.status == HttpStatusCode.ServiceUnavailable)
    }
    assert(oauth.exchangeIdTokenCalls.isEmpty())
  }

  @Test
  fun `a monolith that does not hold the install is a 502`() {
    val monolith = FakeMonolithService().apply {
      getStoreReturnsNotFound = true
      putPendingInstallationStatus = 500
    }
    withDssApp(deps(monolith)) { client ->
      val r = client.postInstall()

      assert(r.status == HttpStatusCode.BadGateway)
      assert(r.bodyAsText() == "DropNext did not take the store's token")
    }
  }

  @Test
  fun `the custom app has no install route`() {
    val oauth = FakeShopifyOAuthService()
    withDssApp(testDependencies(config = testConfig(appCustom = true), oauthClient = oauth, clock = clock)) { client ->
      val r = client.postInstall()

      assert(r.status == HttpStatusCode.NotFound)
    }
    assert(oauth.exchangeIdTokenCalls.isEmpty())
  }
}
