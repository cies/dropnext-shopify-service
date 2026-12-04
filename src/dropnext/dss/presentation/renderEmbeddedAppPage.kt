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


/** Shopify's App Bridge, which an App Store app loads before any other script. */
const val APP_BRIDGE_SCRIPT_URL = "https://cdn.shopify.com/shopifycloud/app-bridge.js"

/**
 * The one script of ours on the embedded page: it leaves the admin's iframe for [installUrl], as Shopify documents for an
 * external page. The page's content security policy allows it by its hash, so it is rendered exactly as this returns it.
 * [installUrl] is built from our own base URL and a shop domain that parsed, so it holds no quote to escape.
 */
fun embeddedAppOAuthScript(installUrl: String): String = "open('$installUrl', '_top')"

/**
 * The page Shopify shows in the shop's admin when the merchant opens the DropNext app, and where the OAuth callback lands
 * after the grant. It says whether the shop is connected to DropNext, links an install nobody claimed yet to
 * [storeFormUrl] (the retailer portal's page that adds the store), or sends the browser to OAuth when it has no usable
 * token. No script of ours runs on it but the
 * one line that leaves the iframe, and it uses no cookies and no local storage, so it works in an iframe whose
 * third-party cookies are blocked. [appClientId] is the app's, which App Bridge reads from its meta tag.
 */
fun renderEmbeddedAppPage(
  state: EmbeddedAppState,
  shop: ShopDomain,
  appClientId: String,
  portalUrl: String,
  installUrl: String,
  storeFormUrl: String,
  traceId: String?,
): String {
  val heading = when (state) {
    is EmbeddedAppState.Connected -> "Connected to DropNext"
    EmbeddedAppState.AwaitingClaim -> "Finish connecting to DropNext"
    EmbeddedAppState.StartOAuth -> "Connecting to DropNext"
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
      if (state == EmbeddedAppState.StartOAuth) {
        script { unsafe { raw(embeddedAppOAuthScript(installUrl)) } }
      }
    }
    body {
      div("card") {
        img(alt = "DropNext", src = logoDataUri, classes = "logo")
        h1 { +heading }
        when (state) {
          is EmbeddedAppState.Connected -> connected(state, shop, portalUrl)
          EmbeddedAppState.AwaitingClaim -> awaitingClaim(shop, storeFormUrl)
          EmbeddedAppState.StartOAuth -> startOAuth(installUrl)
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

private fun FlowContent.startOAuth(installUrl: String) {
  p { +"Shopify asks you to approve DropNext's access to this store first." }
  p {
    +"Nothing happens? "
    a(href = installUrl) {
      target = "_top"
      +"Continue to Shopify's approval"
    }
  }
}

private fun FlowContent.unavailable() {
  p { +"DropNext cannot be reached right now, so this page cannot say whether the store is connected." }
  p { +"Please open the app again in a few minutes." }
}
