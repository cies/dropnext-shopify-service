package dropnext.dss.lib.shopify.oauth

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.domain.ShopifyAppSecret
import dropnext.dss.domain.ShopifyRefreshToken
import dropnext.dss.testutil.fake.FakeFlakyServer
import dropnext.dss.testutil.fake.FakeShopifyGraphqlServer
import dropnext.dss.testutil.helper.GLOBAL_LOG_REGISTRY
import dropnext.dss.testutil.helper.capturingLogs
import dropnext.dss.testutil.helper.failureReason
import dropnext.dss.testutil.helper.shopifyRewritingHttpClient
import dropnext.dss.testutil.helper.successValue
import dropnext.dss.testutil.helper.throwingHttpClient
import dropnext.dss.testutil.helper.withFakeShopifyServer
import io.ktor.http.HttpStatusCode
import io.ktor.http.parseQueryString
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock


private val shop = ShopDomain.parse("acme.myshopify.com")!!
private val now = Instant.parse("2026-05-22T12:00:00Z")

class HttpShopifyOAuthServiceTest {

  // The signing and URL cases never reach the network; a client that fails every request says so if one ever does.
  @AutoClose
  private val httpClient = throwingHttpClient(IllegalStateException("the signing and URL cases send no request"))
  private val client = oauthService(secret = "client-secret-xyz")

  private fun oauthService(secret: String) = HttpShopifyOAuthService(
    httpClient = httpClient,
    clientId = "client-id-123",
    clientSecret = ShopifyAppSecret(secret),
    redirectUrl = "https://dss.example.com/oauth/callback",
  )

  // ---------- authorizeUrl ----------

  @Test
  fun `authorizeUrl includes all required parameters`() {
    val url = client.authorizeUrl(shop, "state-xyz")
    assert(url.startsWith("https://acme.myshopify.com/admin/oauth/authorize?"))
    assert("client_id=client-id-123" in url)
    assert("scope=read_products%2Cread_orders%2Cwrite_merchant_managed_fulfillment_orders%2Cwrite_third_party_fulfillment_orders%2Cwrite_fulfillments&" in url)
    assert("redirect_uri=https%3A%2F%2Fdss.example.com%2Foauth%2Fcallback" in url)
    assert("state=state-xyz" in url)
  }

  @Test
  fun `authorizeUrl encodes special characters in state`() {
    val url = client.authorizeUrl(shop, "a b|c")
    assert("state=a+b%7Cc" in url)
  }

  // ---------- signed state ----------

  @Test
  fun `isSignedStateValid accepts a state signed for the same shop`() {
    val state = client.signedState(shop, now)
    assert(client.isSignedStateValid(state, shop, now))
  }

  @Test
  fun `isSignedStateValid accepts a state a few seconds after signing`() {
    val state = client.signedState(shop, now)
    assert(client.isSignedStateValid(state, shop, now.plusSeconds(30)))
  }

  @Test
  fun `isSignedStateValid refuses a state after 5 minutes`() {
    val state = client.signedState(shop, now)
    assert(!client.isSignedStateValid(state, shop, now.plusSeconds(301)))
  }

  @Test
  fun `isSignedStateValid rejects mismatched shop`() {
    val state = client.signedState(shop, now)
    val other = ShopDomain.parse("other.myshopify.com")!!
    assert(!client.isSignedStateValid(state, other, now))
  }

  @Test
  fun `isSignedStateValid rejects wrong secret`() {
    val state = client.signedState(shop, now)
    val otherClient = oauthService(secret = "different-secret")
    assert(!otherClient.isSignedStateValid(state, shop, now))
  }

  @Test
  fun `isSignedStateValid rejects tampered shop portion`() {
    val state = client.signedState(shop, now)
    val parts = state.split('|')
    val tampered = listOf("evil.myshopify.com", parts[1], parts[2], parts[3]).joinToString("|")
    val evil = ShopDomain.parse("evil.myshopify.com")!!
    assert(!client.isSignedStateValid(tampered, evil, now))
  }

  /**
   * The expiry is what keeps a leaked redirect from being replayed, so it has to be under the signature: extended, with
   * the shop and the original signature kept, only the signature can refuse it.
   */
  @Test
  fun `isSignedStateValid rejects a state whose expiry was extended after signing`() {
    val parts = client.signedState(shop, now).split('|')
    val later = now.plusSeconds(3_600)
    val extended = listOf(parts[0], later.epochSecond.toString(), parts[2], parts[3]).joinToString("|")
    // Past the original expiry, well before the extended one: the clock alone would accept it.
    assert(!client.isSignedStateValid(extended, shop, now.plusSeconds(600)))
  }

  @Test
  fun `isSignedStateValid rejects a state whose nonce was replaced after signing`() {
    val parts = client.signedState(shop, now).split('|')
    val replaced = listOf(parts[0], parts[1], "another-nonce", parts[3]).joinToString("|")
    assert(!client.isSignedStateValid(replaced, shop, now))
  }

  @Test
  fun `isSignedStateValid rejects malformed state with three segments`() {
    assert(!client.isSignedStateValid("only|three|parts", shop, now))
  }

  @Test
  fun `isSignedStateValid rejects malformed state with five segments`() {
    assert(!client.isSignedStateValid("a|b|c|d|e", shop, now))
  }

  @Test
  fun `isSignedStateValid rejects empty state`() {
    assert(!client.isSignedStateValid("", shop, now))
  }

  @Test
  fun `isSignedStateValid rejects non-numeric expiry`() {
    val state = "${shop.normalizedShopifyHost}|notANumber|nonce|signature"
    assert(!client.isSignedStateValid(state, shop, now))
  }

  @Test
  fun `signedState two consecutive signs produce different nonces`() {
    val a = client.signedState(shop, now)
    val b = client.signedState(shop, now)
    assert(a != b)
  }

  // ---------- exchangeCode, against a fake Shopify ----------

  /** Shopify documents the exchange form-encoded, as it documents the refresh. */
  @Test
  fun `exchangeCode posts the app credentials with the code form-encoded and answers the token`() =
    withFakeShopify { server, service ->
      val result = service.exchangeCode(shop, "abc-code")

      assert(result.successValue().token == ShopifyAdminToken("shpat_fake_admin_token"))
      assert(server.oauthContentTypes.single()?.startsWith("application/x-www-form-urlencoded") == true)
      val sent = parseQueryString(server.oauthCalls.single())
      assert(sent["client_id"] == "client-id-123")
      assert(sent["client_secret"] == "client-secret-xyz")
      assert(sent["code"] == "abc-code")
      assert(sent.names() == setOf("client_id", "client_secret", "code", "expiring"))
    }

  /** Required of a public app, and asked for in every environment: a token of an hour, with a refresh token. */
  @Test
  fun `exchangeCode asks for an expiring offline token`() = withFakeShopify { server, service ->
    service.exchangeCode(shop, "abc-code")

    assert(parseQueryString(server.oauthCalls.single())["expiring"] == "1")
  }

  @Test
  fun `exchangeCode answers an expiring token's expiry and refresh token beside it`() = withFakeShopify { server, service ->
    server.oauthAccessTokenResponse = """
      {
        "access_token": "shpat_fake_admin_token",
        "scope": "read_products",
        "expires_in": 3600,
        "refresh_token": "shprt_fake_refresh_token",
        "refresh_token_expires_in": 7776000
      }
    """.trimIndent()

    val grant = service.exchangeCode(shop, "abc-code").successValue()

    val expected = ShopifyTokenExpiry(
      expiresAt = now.plusSeconds(3600),
      expiresInSeconds = 3600,
      refreshToken = ShopifyRefreshToken("shprt_fake_refresh_token"),
      refreshTokenExpiresInSeconds = 7776000,
    )
    assert(grant.expiry == expected)
    assert("shprt_fake_refresh_token" !in grant.toString())
  }

  /** A Shopify that answered a non-expiring token after all: still a token, which simply does not expire. */
  @Test
  fun `exchangeCode answers a token without the expiring fields as a token without an expiry`() = withFakeShopify { server, service ->
    server.oauthAccessTokenResponse = """{"access_token":"shpat_fake_admin_token","scope":"read_products"}"""

    val grant = service.exchangeCode(shop, "abc-code").successValue()

    assert(grant.token == ShopifyAdminToken("shpat_fake_admin_token"))
    assert(grant.expiry == null)
  }

  /** The App Store refuses a public app's non-expiring token, and only a human can find out why Shopify answered one. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `exchangeCode logs an error for a token without an expiry, and none for an expiring one`() {
    val nonExpiring = capturingLogs {
      withFakeShopify { server, service ->
        server.oauthAccessTokenResponse = """{"access_token":"shpat_fake_admin_token","scope":"read_products"}"""
        service.exchangeCode(shop, "abc-code")
      }
    }
    val expiring = capturingLogs {
      withFakeShopify { server, service ->
        server.oauthAccessTokenResponse = refreshGrantResponse
        service.exchangeCode(shop, "abc-code")
      }
    }

    val expected = "Shopify answered a non-expiring token to a code exchange that asked for an expiring one"
    assert(nonExpiring.single { expected in it }.startsWith("ERROR "))
    assert(expiring.none { expected in it })
  }

  /** Shopify answers the granted scopes comma-separated, and a merchant can grant fewer than were asked for. */
  @Test
  fun `exchangeCode answers the granted scope handles beside the token`() = withFakeShopify { server, service ->
    server.oauthAccessTokenResponse = """{"access_token":"shpat_fake_admin_token","scope":"read_products, write_orders,,write_fulfillments"}"""

    val result = service.exchangeCode(shop, "abc-code")

    val expected = ShopifyAccessGrant(ShopifyAdminToken("shpat_fake_admin_token"), listOf("read_products", "write_orders", "write_fulfillments"))
    assert(result == Success(expected))
  }

  @Test
  fun `exchangeCode answers CodeRejected with the status when Shopify refuses the code`() = withFakeShopify { server, service ->
    server.oauthStatus = HttpStatusCode.BadRequest
    server.oauthAccessTokenResponse = """{"error":"invalid_request","error_description":"code was already used"}"""

    val result = service.exchangeCode(shop, "used-code")

    // Decoding the error body as a token used to make this a network failure, which reads as a blip worth retrying.
    assert(result == Failure(OAuthError.CodeRejected(400)))
  }

  @Test
  fun `exchangeCode answers Transport when Shopify answers a server error`() = withFakeShopify { server, service ->
    server.oauthStatus = HttpStatusCode.ServiceUnavailable
    server.oauthAccessTokenResponse = "<html>maintenance</html>"

    val result = service.exchangeCode(shop, "abc-code")

    assert(result == Failure(OAuthError.Transport("Shopify answered HTTP 503")))
  }

  @Test
  fun `exchangeCode answers Transport when the token response is not JSON`() = withFakeShopify { server, service ->
    server.oauthAccessTokenResponse = "<html>maintenance</html>"

    val result = service.exchangeCode(shop, "abc-code")

    assert(result.failureReason() is OAuthError.Transport)
    assert("client-secret-xyz" !in result.failureReason().message)
  }

  /** A connection Shopify drops is worth sending the merchant back for: the next attempt may well get through. */
  @Test
  fun `exchangeCode answers Transport when the connection is dropped`() = runBlocking {
    FakeFlakyServer().use { flaky ->
      shopifyRewritingHttpClient(URI(flaky.baseUrl).port).use { shopifyClient ->
        val service = HttpShopifyOAuthService(shopifyClient, "client-id-123", ShopifyAppSecret("s"), "https://dss.example.com/oauth/callback")
        val result = service.exchangeCode(shop, "abc-code")
        assert(result.failureReason() is OAuthError.Transport)
      }
    }
  }

  /** Sending the merchant back to Shopify for a bug on our side would fail the same way again. */
  @Test
  fun `exchangeCode lets a failure that is not a transport failure propagate`() = runBlocking {
    throwingHttpClient(IllegalStateException("client misconfigured")).use { broken ->
      val service = HttpShopifyOAuthService(broken, "client-id-123", ShopifyAppSecret("s"), "https://dss.example.com/oauth/callback")
      val thrown = runCatching { service.exchangeCode(shop, "abc-code") }.exceptionOrNull()
      assert(thrown is IllegalStateException)
    }
  }

  /** The decoder quotes the body it could not read, and a token response carries the token. */
  @Test
  fun `exchangeCode keeps a token response it cannot read out of the error message`() = withFakeShopify { server, service ->
    server.oauthAccessTokenResponse = """{"access_token":"shpat_must_not_leak","scope":"""

    val result = service.exchangeCode(shop, "abc-code")

    assert(result.failureReason() is OAuthError.Transport)
    assert("shpat_must_not_leak" !in result.failureReason().message)
  }

  // ---------- refreshAccessToken, against a fake Shopify ----------

  private val refreshGrantResponse = """
    {
      "access_token": "shpat_refreshed",
      "scope": "read_products",
      "expires_in": 3600,
      "refresh_token": "shprt_refreshed",
      "refresh_token_expires_in": 7776000
    }
  """.trimIndent()

  /** Shopify documents the refresh form-encoded; the credentials are the app's, which only this service holds. */
  @Test
  fun `refreshAccessToken posts the refresh token grant form-encoded, with the app credentials`() = withFakeShopify { server, service ->
    server.oauthAccessTokenResponse = refreshGrantResponse

    service.refreshAccessToken(shop, ShopifyRefreshToken("shprt_old"))

    assert(server.oauthContentTypes.single()?.startsWith("application/x-www-form-urlencoded") == true)
    val sent = parseQueryString(server.oauthCalls.single())
    assert(sent["client_id"] == "client-id-123")
    assert(sent["client_secret"] == "client-secret-xyz")
    assert(sent["grant_type"] == "refresh_token")
    assert(sent["refresh_token"] == "shprt_old")
    assert(sent.names() == setOf("client_id", "client_secret", "grant_type", "refresh_token"))
  }

  @Test
  fun `refreshAccessToken answers the new pair, with the expiry counted from Shopify's answer`() = withFakeShopify { server, service ->
    server.oauthAccessTokenResponse = refreshGrantResponse

    val refreshed = service.refreshAccessToken(shop, ShopifyRefreshToken("shprt_old")).successValue()

    assert(refreshed.token == ShopifyAdminToken("shpat_refreshed"))
    val expected = ShopifyTokenExpiry(
      expiresAt = now.plusSeconds(3600),
      expiresInSeconds = 3600,
      refreshToken = ShopifyRefreshToken("shprt_refreshed"),
      refreshTokenExpiresInSeconds = 7776000,
    )
    assert(refreshed.expiry == expected)
    assert("shpat_refreshed" !in refreshed.toString())
    assert("shprt_refreshed" !in refreshed.toString())
  }

  /** A refresh's answer is not documented to carry `scope`; the code exchange's decoder must not refuse it for that. */
  @Test
  fun `refreshAccessToken takes an answer without the scope`() = withFakeShopify { server, service ->
    server.oauthAccessTokenResponse = """
      {"access_token": "shpat_refreshed", "expires_in": 3600,
       "refresh_token": "shprt_refreshed", "refresh_token_expires_in": 7776000}
    """.trimIndent()

    val refreshed = service.refreshAccessToken(shop, ShopifyRefreshToken("shprt_old")).successValue()

    assert(refreshed.token == ShopifyAdminToken("shpat_refreshed"))
  }

  /** The scope is what the install checks the grant against, so a code exchange without it is no token. */
  @Test
  fun `exchangeCode answers Transport for an answer without the scope`() = withFakeShopify { server, service ->
    server.oauthAccessTokenResponse = """{"access_token": "shpat_fake_admin_token"}"""

    val result = service.exchangeCode(shop, "abc-code")

    assert(result.failureReason() is OAuthError.Transport)
  }

  /** Shopify's one answer for an expired, used, unknown or revoked refresh token: the store has to be reconnected. */
  @Test
  fun `refreshAccessToken reads Shopify's 401 invalid_request as the final refusal`() = withFakeShopify { server, service ->
    server.oauthStatus = HttpStatusCode.Unauthorized
    server.oauthAccessTokenResponse =
      """{"error": "invalid_request", "error_description": "This request requires an active refresh_token"}"""

    val result = service.refreshAccessToken(shop, ShopifyRefreshToken("shprt_old"))

    assert(result == Failure(OAuthError.RefreshTokenRefused))
  }

  /**
   * A wrong client secret is ours to fix, not the merchant's: read as final, it would clear every store's token. So any
   * refusal but the one above is a [OAuthError.RefreshRejected], which the monolith retries, and nothing more.
   */
  @Test
  fun `refreshAccessToken reads any other refusal as no final refusal`() = withFakeShopify { server, service ->
    val refusals = listOf(
      HttpStatusCode.Unauthorized to """{"error": "invalid_client"}""",
      HttpStatusCode.Unauthorized to "<html>nope</html>",
      HttpStatusCode.BadRequest to """{"error": "invalid_request"}""",
      HttpStatusCode.Forbidden to """{"error": "invalid_request"}""",
    )

    refusals.forEach { (status, body) ->
      server.oauthStatus = status
      server.oauthAccessTokenResponse = body
      val reason = service.refreshAccessToken(shop, ShopifyRefreshToken("shprt_old")).failureReason()
      assert(reason is OAuthError.RefreshRejected && reason.httpStatus == status.value) { "$status $body: $reason" }
    }
  }

  @Test
  fun `refreshAccessToken reads a 5xx, throttling and a timeout as no answer`() = withFakeShopify { server, service ->
    listOf(HttpStatusCode.ServiceUnavailable, HttpStatusCode.TooManyRequests, HttpStatusCode.RequestTimeout).forEach { status ->
      server.oauthStatus = status
      server.oauthAccessTokenResponse = """{"errors": "later"}"""
      val reason = service.refreshAccessToken(shop, ShopifyRefreshToken("shprt_old")).failureReason()
      assert(reason is OAuthError.Transport) { "$status: $reason" }
    }
  }

  /** A refresh always answers a new pair; a body without it is nothing the monolith could store. */
  @Test
  fun `refreshAccessToken reads an answer without the new pair as no answer, and quotes no token`() = withFakeShopify { server, service ->
    server.oauthAccessTokenResponse = """{"access_token": "shpat_must_not_leak", "scope": "read_products"}"""

    val reason = service.refreshAccessToken(shop, ShopifyRefreshToken("shprt_old")).failureReason()

    assert(reason is OAuthError.Transport)
    assert("shpat_must_not_leak" !in reason.message)
  }

  @Test
  fun `refreshAccessToken answers Transport when the connection is dropped`() = runBlocking {
    FakeFlakyServer().use { flaky ->
      shopifyRewritingHttpClient(URI(flaky.baseUrl).port).use { shopifyClient ->
        val service = HttpShopifyOAuthService(shopifyClient, "client-id-123", ShopifyAppSecret("s"), "https://dss.example.com/oauth/callback")
        val result = service.refreshAccessToken(shop, ShopifyRefreshToken("shprt_old"))
        assert(result.failureReason() is OAuthError.Transport)
      }
    }
  }

  // ---------- exchangeIdToken, against a fake Shopify ----------

  /** Shopify's token exchange: the ID token App Bridge issued, traded for an expiring offline token, form-encoded. */
  @Test
  fun `exchangeIdToken posts the token exchange form-encoded, with the app credentials and the ID token`() =
    withFakeShopify { server, service ->
      server.oauthAccessTokenResponse = refreshGrantResponse

      service.exchangeIdToken(shop, "id-token-abc")

      assert(server.oauthContentTypes.single()?.startsWith("application/x-www-form-urlencoded") == true)
      val sent = parseQueryString(server.oauthCalls.single())
      assert(sent["client_id"] == "client-id-123")
      assert(sent["client_secret"] == "client-secret-xyz")
      assert(sent["grant_type"] == "urn:ietf:params:oauth:grant-type:token-exchange")
      assert(sent["subject_token"] == "id-token-abc")
      assert(sent["subject_token_type"] == "urn:ietf:params:oauth:token-type:id_token")
      assert(sent["requested_token_type"] == "urn:shopify:params:oauth:token-type:offline-access-token")
      assert(sent["expiring"] == "1")
      val expectedNames = setOf(
        "client_id", "client_secret", "grant_type", "subject_token", "subject_token_type", "requested_token_type", "expiring",
      )
      assert(sent.names() == expectedNames)
    }

  @Test
  fun `exchangeIdToken answers the token with its scopes and its expiry`() = withFakeShopify { server, service ->
    server.oauthAccessTokenResponse = """
      {
        "access_token": "shpat_exchanged",
        "scope": "read_products,read_orders",
        "expires_in": 3600,
        "refresh_token": "shprt_exchanged",
        "refresh_token_expires_in": 7776000
      }
    """.trimIndent()

    val grant = service.exchangeIdToken(shop, "id-token-abc").successValue()

    val expiry = ShopifyTokenExpiry(
      expiresAt = now.plusSeconds(3600),
      expiresInSeconds = 3600,
      refreshToken = ShopifyRefreshToken("shprt_exchanged"),
      refreshTokenExpiresInSeconds = 7776000,
    )
    assert(grant == ShopifyAccessGrant(ShopifyAdminToken("shpat_exchanged"), listOf("read_products", "read_orders"), expiry))
  }

  /** An ID token lives a minute: a refused one is not retried, the page asks App Bridge for a fresh one. */
  @Test
  fun `exchangeIdToken reads Shopify's 400, and any other refusal but throttling and a timeout, as a refused ID token`() =
    withFakeShopify { server, service ->
      listOf(HttpStatusCode.BadRequest, HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden).forEach { status ->
        server.oauthStatus = status
        server.oauthAccessTokenResponse = """{"error":"invalid_subject_token"}"""
        val reason = service.exchangeIdToken(shop, "id-token-abc").failureReason()
        assert(reason == OAuthError.IdTokenRejected(status.value)) { "$status: $reason" }
      }
    }

  @Test
  fun `exchangeIdToken reads a 5xx, throttling and a timeout as no answer`() = withFakeShopify { server, service ->
    listOf(HttpStatusCode.ServiceUnavailable, HttpStatusCode.TooManyRequests, HttpStatusCode.RequestTimeout).forEach { status ->
      server.oauthStatus = status
      server.oauthAccessTokenResponse = """{"errors": "later"}"""
      val reason = service.exchangeIdToken(shop, "id-token-abc").failureReason()
      assert(reason is OAuthError.Transport) { "$status: $reason" }
    }
  }

  @Test
  fun `exchangeIdToken answers Transport when the connection is dropped`() = runBlocking {
    FakeFlakyServer().use { flaky ->
      shopifyRewritingHttpClient(URI(flaky.baseUrl).port).use { shopifyClient ->
        val service = HttpShopifyOAuthService(shopifyClient, "client-id-123", ShopifyAppSecret("s"), "https://dss.example.com/oauth/callback")
        val result = service.exchangeIdToken(shop, "id-token-abc")
        assert(result.failureReason() is OAuthError.Transport)
      }
    }
  }

  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `exchangeIdToken logs an error for a token without an expiry, and none for an expiring one`() {
    val nonExpiring = capturingLogs {
      withFakeShopify { server, service ->
        server.oauthAccessTokenResponse = """{"access_token":"shpat_fake_admin_token","scope":"read_products"}"""
        service.exchangeIdToken(shop, "id-token-abc")
      }
    }
    val expiring = capturingLogs {
      withFakeShopify { server, service ->
        server.oauthAccessTokenResponse = refreshGrantResponse
        service.exchangeIdToken(shop, "id-token-abc")
      }
    }

    val expected = "Shopify answered a non-expiring token to a token exchange that asked for an expiring one"
    assert(nonExpiring.single { expected in it }.startsWith("ERROR "))
    assert(expiring.none { expected in it })
  }

  /** The ID token proves a shop to whoever holds it for its minute; the client secret is the app's. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `exchangeIdToken logs neither the ID token nor the client secret, refused or not`() {
    val lines = capturingLogs {
      withFakeShopify { server, service ->
        server.oauthAccessTokenResponse = refreshGrantResponse
        service.exchangeIdToken(shop, "id-token-must-not-leak")
        server.oauthStatus = HttpStatusCode.BadRequest
        server.oauthAccessTokenResponse = """{"error":"invalid_subject_token"}"""
        service.exchangeIdToken(shop, "id-token-must-not-leak")
      }
    }

    assert(lines.none { "id-token-must-not-leak" in it })
    assert(lines.none { "client-secret-xyz" in it })
  }

  /** A fake Shopify serving the token exchange, reached through the shared helper so the service keeps its real URL. */
  private fun withFakeShopify(block: suspend (FakeShopifyGraphqlServer, ShopifyOAuthService) -> Unit) =
    withFakeShopifyServer { server, shopifyClient ->
      val service = HttpShopifyOAuthService(
        httpClient = shopifyClient,
        clientId = "client-id-123",
        clientSecret = ShopifyAppSecret("client-secret-xyz"),
        redirectUrl = "https://dss.example.com/oauth/callback",
        clock = Clock.fixed(now, ZoneOffset.UTC),
      )
      runBlocking { block(server, service) }
    }
}

