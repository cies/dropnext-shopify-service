package dropnext.dss.testutil.fake

import dropnext.dss.boot.warmup.WarmUpLoopbackService
import dropnext.dss.domain.ShopDomain
import kotlin.time.Duration
import kotlinx.coroutines.delay


/** In-memory [WarmUpLoopbackService]: records which shop and trace id each delivery named and answers the configured status. */
class FakeWarmUpLoopbackService : WarmUpLoopbackService, RecordingFake {
  data class RecordedLoopbackRequest(val shop: ShopDomain, val traceId: String)

  val webhookDeliveryCalls: MutableList<RecordedLoopbackRequest> = mutableListOf()

  /** The status the delivery is answered with; `null` is no answer at all. */
  var webhookDeliveryStatus: Int? = 200

  /** How long each answer takes once recorded: a real suspension, for what the workflow logs after one. */
  var answerDelay: Duration = Duration.ZERO

  override suspend fun webhookDelivery(shop: ShopDomain, traceId: String): Int? {
    webhookDeliveryCalls.add(RecordedLoopbackRequest(shop, traceId))
    delay(answerDelay)
    return webhookDeliveryStatus
  }

  override fun clear() {
    webhookDeliveryCalls.clear()
    webhookDeliveryStatus = 200
    answerDelay = Duration.ZERO
  }
}
