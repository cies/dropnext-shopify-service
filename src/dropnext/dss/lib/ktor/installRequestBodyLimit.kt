package dropnext.dss.lib.ktor

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.bodylimit.RequestBodyLimit


/**
 * The webhook body is read before its HMAC is checked, so this caps what an anonymous caller can make us buffer.
 * Every subscribed Shopify topic is id-only and the monolith's bodies are small: 1 MiB leaves ample headroom.
 */
const val MAX_REQUEST_BODY_BYTES: Long = 1L * 1024 * 1024

/** A body over [MAX_REQUEST_BODY_BYTES] aborts the read; `installStatusPages` answers the `413`. */
fun Application.installRequestBodyLimit() {
  install(RequestBodyLimit) {
    bodyLimit { MAX_REQUEST_BODY_BYTES }
  }
}
