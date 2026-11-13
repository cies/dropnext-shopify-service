package dropnext.dss.boot.warmup

import dropnext.dss.domain.ShopDomain


/**
 * The request the warm-up sends the service itself, so the inbound pipeline (the parser, the plugins, the HMAC, the
 * JSON answer) runs once end to end before the first real delivery does. It answers the status that came back, or
 * `null` when no answer came; the caller decides what an answer means.
 *
 * Production wires [HttpWarmUpLoopbackService] (plain HTTP to `127.0.0.1`); tests wire `FakeWarmUpLoopbackService`.
 */
interface WarmUpLoopbackService {
  /** A self-signed delivery for a topic the service does not subscribe to, which the handler acknowledges without work: the request shape the load balancer sends first. */
  suspend fun webhookDelivery(shop: ShopDomain, traceId: String): Int?
}
