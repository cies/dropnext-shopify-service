package dropnext.dss.testutil.fixture

import dropnext.dss.boot.config.Config
import dropnext.dss.boot.config.DssMode
import dropnext.dss.domain.DssToMonolithApiKey
import dropnext.dss.domain.MonolithToDssApiKey
import dropnext.dss.domain.ShopifyAppSecret
import dropnext.dss.domain.ShopifyShopLinkKey


/**
 * The configuration every test starts from; override only the parameter the case is about.
 *
 * The two secrets default to the suite's shared ones ([TEST_APP_SECRET], [TEST_MONOLITH_TO_DSS_API_KEY]), so a test
 * that signs a webhook or sends a bearer does not have to configure the same value twice and cannot configure two
 * different ones by accident. The custom app is the default ([appCustom]): it is the flow every test before the public
 * app's was written against, and a public app's case says so.
 */
fun testConfig(
  appClientSecret: String = TEST_APP_SECRET,
  monolithToDssApiKey: String = TEST_MONOLITH_TO_DSS_API_KEY,
  monolithBaseUrl: String = "https://monolith.test",
  dssToMonolithApiKey: String = TEST_DSS_TO_MONOLITH_API_KEY,
  mode: DssMode = DssMode.PROD,
  appCustom: Boolean = true,
): Config =
  Config(
    appClientId = "client-id-test",
    appClientSecret = ShopifyAppSecret(appClientSecret),
    dssBaseUrl = "https://dss.test",
    oauthRedirectPath = "/oauth/callback",
    serverPort = 8080,
    monolithBaseUrl = monolithBaseUrl,
    monolithApiPrefix = null,
    dssToMonolithApiKey = DssToMonolithApiKey(dssToMonolithApiKey),
    allowInsecureMonolithUrl = true,
    monolithToDssApiKey = MonolithToDssApiKey(monolithToDssApiKey),
    // Log shipping stays off in tests: an appender would try to reach Logflare from the flush thread.
    logflareSourceName = null,
    logflareApiKey = null,
    logflareEndpoint = null,
    mode = mode,
    versionTag = "test-version",
    appCustom = appCustom,
    shopLinkKey = if (appCustom) null else ShopifyShopLinkKey(TEST_SHOP_LINK_KEY),
  )
