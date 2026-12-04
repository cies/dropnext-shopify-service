package dropnext.dss.routing

import dropnext.dss.handler.EmbeddedAppHandlers
import dropnext.dss.path.Paths
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post


fun Route.embeddedAppRoutes(handlers: EmbeddedAppHandlers) {
  get(Paths.app) { handlers.handleEmbeddedApp(call) }
  post(Paths.appInstall) { handlers.handleInstall(call) }
  get(Paths.adminApp) { handlers.handleAdminApp(call) }
}
