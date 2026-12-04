package dropnext.dss.presentation

import dropnext.dss.domain.EmbeddedAppState
import dropnext.dss.domain.ShopDomain
import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.head
import kotlinx.html.html
import kotlinx.html.img
import kotlinx.html.lang
import kotlinx.html.link
import kotlinx.html.meta
import kotlinx.html.p
import kotlinx.html.script
import kotlinx.html.stream.appendHTML
import kotlinx.html.style
import kotlinx.html.summary
import kotlinx.html.title
import kotlinx.html.unsafe
import kotlinx.html.h1
import kotlinx.html.code
import kotlinx.html.id
import kotlinx.html.noScript


/** Shopify's App Bridge, which an App Store app loads before any other script. */
const val APP_BRIDGE_SCRIPT_URL = "https://cdn.shopify.com/shopifycloud/app-bridge.js"

/**
 * The one script of ours on the embedded page, for a shop without a usable token: it asks App Bridge for an ID token
 * and posts it to [installPath], which exchanges it for the shop's token. On success the page reloads and shows what the
 * shop is now; otherwise it says what to do, with the answer's trace id. A path, not a URL: the page and the route share
 * an origin, and a cross-origin `fetch` with an `Authorization` header would need CORS.
 * The page's content security policy allows the script by its hash, so it is rendered exactly as this returns it.
 * [installPath] is our own constant, so it holds no quote to escape.
 */
fun embeddedAppInstallScript(installPath: String): String = """
  const status = document.getElementById("install-status");
  const say = (text) => { status.textContent = text; };
  const install = (idToken) => fetch("$installPath", { method: "POST", headers: { Authorization: "Bearer " + idToken } })
    .then((response) => response.ok
      ? response.json().then((answer) => answer.state === "grant_incomplete" ? say("$GRANT_INCOMPLETE_TEXT") : location.reload())
      : say(response.status === 401 ? "$REOPEN_TEXT" : "$NOT_CONNECTED_TEXT" + (response.headers.get("X-Trace-Id") || "none")))
    .catch(() => say("$UNREACHABLE_TEXT"));
  Promise.resolve().then(() => shopify.idToken()).then(install, () => say("$OUTSIDE_ADMIN_TEXT"));
""".trimIndent()

private const val GRANT_INCOMPLETE_TEXT = "Shopify has not granted DropNext all the access it needs. " +
  "Approve the update Shopify asks for, then open the app again."
private const val REOPEN_TEXT = "Open the app from your Shopify admin again."
private const val NOT_CONNECTED_TEXT =
  "DropNext could not connect the store. Please open the app again in a few minutes. Reference for support: "
private const val UNREACHABLE_TEXT = "DropNext cannot be reached right now. Please open the app again in a few minutes."
private const val OUTSIDE_ADMIN_TEXT = "Open DropNext from your Shopify admin: this page works only there."

/**
 * The page Shopify shows in the shop's admin when the merchant opens the DropNext app. It says whether the shop is
 * connected to DropNext, links an install nobody claimed yet to [storeFormUrl] (the retailer portal's page that adds
 * the store), or gets the shop a token through [installPath] when it has no usable one. No script of ours runs on it
 * but that one, and it uses no cookies and no local storage, so it works in an iframe whose third-party cookies are
 * blocked. [appClientId] is the app's, which App Bridge reads from its meta tag.
 */
fun renderEmbeddedAppPage(
  state: EmbeddedAppState,
  shop: ShopDomain,
  appClientId: String,
  portalUrl: String,
  installPath: String,
  storeFormUrl: String,
  traceId: String?,
): String {
  val heading = when (state) {
    is EmbeddedAppState.Connected -> "Connected to DropNext"
    EmbeddedAppState.AwaitingClaim -> "Finish connecting to DropNext"
    is EmbeddedAppState.Install -> "Connecting to DropNext"
    EmbeddedAppState.Unavailable -> "The status cannot be shown right now"
  }
  return StringBuilder("<!DOCTYPE html>\n").appendHTML().html {
    lang = "en"
    head {
      // First, as Shopify asks: the app's client id, then App Bridge, before any other script.
      meta { name = "shopify-api-key"; content = appClientId }
      script { src = APP_BRIDGE_SCRIPT_URL }
      meta { charset = "utf-8" }
      meta { name = "viewport"; content = "width=device-width, initial-scale=1" }
      meta { name = "color-scheme"; content = "light" }
      meta { name = "robots"; content = "noindex, nofollow" }
      title { +heading }
      link(rel = "stylesheet", href = INTER_STYLESHEET)
      style { unsafe { raw(STYLE_SHEET) } }
    }
    body {
      div("card") {
        img(alt = "DropNext", src = logoDataUri, classes = "logo")
        h1 { +heading }
        when (state) {
          is EmbeddedAppState.Connected -> connected(state, shop, portalUrl)
          EmbeddedAppState.AwaitingClaim -> awaitingClaim(shop, storeFormUrl)
          is EmbeddedAppState.Install -> install(shop, installPath)
          EmbeddedAppState.Unavailable -> unavailable()
        }
        if (traceId != null && state == EmbeddedAppState.Unavailable) {
          p("reference") {
            +"Reference for support: "
            code { +traceId }
          }
        }
        div("footer") {
          p {
            +"DropNext B.V. · "
            supportLink()
          }
        }
      }
    }
  }.toString()
}

private fun FlowContent.connected(state: EmbeddedAppState.Connected, shop: ShopDomain, portalUrl: String) {
  p {
    +"${shop.normalizedShopifyHost} is connected to DropNext: its products reach DropNext, and DropNext fulfills its "
    +"orders that match an accepted quotation."
  }
  p("actions") {
    // A new tab, the Navigation API's form for an external page that keeps the admin open.
    a(href = portalUrl, classes = "button") {
      target = "_blank"
      +"Open DropNext"
    }
  }
  details {
    summary { +"The connection's checks" }
    p("status-ok") { +"The access token works." }
    renderAccessScopes(state.accessScopes)
    val webhooks = state.webhooks
    if (webhooks == null) {
      p("status-warn") { +"Shopify could not list the webhook subscriptions just now." }
    } else {
      renderWebhookSummary(webhooks)
      renderWebhookTable(webhooks.topics)
    }
  }
}

private fun FlowContent.awaitingClaim(shop: ShopDomain, storeFormUrl: String) {
  p { +"DropNext is installed on ${shop.normalizedShopifyHost}, but the store is not connected to a DropNext account yet." }
  p {
    +"Sign in to DropNext and add the store there. "
    +"DropNext then opens this app again, connected, in that tab: you can close this one."
  }
  p { +"No DropNext account yet? The sign-in page says how to request one." }
  p("actions") {
    // A new tab, the Navigation API's form for an external page that keeps the admin open.
    a(href = storeFormUrl, classes = "button") {
      target = "_blank"
      +"Finish in DropNext"
    }
  }
  p { +"The link expires after a few minutes: open the app again for a fresh one." }
}

private fun FlowContent.install(shop: ShopDomain, installPath: String) {
  p {
    id = "install-status"
    +"Connecting ${shop.normalizedShopifyHost} to DropNext…"
  }
  noScript { p { +"This page needs JavaScript to connect the store." } }
  // After the element it writes to, and after App Bridge, which `<head>` loads first.
  script { unsafe { raw(embeddedAppInstallScript(installPath)) } }
}

private fun FlowContent.unavailable() {
  p { +"DropNext cannot be reached right now, so this page cannot say whether the store is connected." }
  p { +"Please open the app again in a few minutes." }
}
