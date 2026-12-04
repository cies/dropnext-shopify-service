package dropnext.dss.routing

import dropnext.dss.handler.EmbeddedAppHandlers
import dropnext.dss.path.Paths
import io.ktor.server.routing.Route
import io.ktor.server.routing.get


fun Route.embeddedAppRoutes(handlers: EmbeddedAppHandlers) {
  get(Paths.app) { handlers.handleEmbeddedApp(call) }
  get(Paths.adminApp) { handlers.handleAdminApp(call) }
}
