package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.sse.SSEServerContent
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.hierarchy.HierarchyChangeHub
import kotlinx.serialization.Serializable

@Serializable
private data class HierarchyEventError(val error: String)

/**
 * Hierarchy の変更を SSE で通知する (`GET /api/hierarchy/events`、docs/design/19 §6.4)。
 *
 * 認証は他の Hierarchy API と同じで、READ 権限が要る。接続直後に `event: ready` を送り、
 * 変更があれば `event: refresh` を送る。一定時間変更が無ければ SSE コメントの heartbeat を送る。
 * ペイロードは更新の合図だけで、エンティティの内容は含めない (内容は既存の GET API で取り直す)。
 */
internal fun Route.configureHierarchyEventRoutes(
    identity: TaskApiIdentity,
    guard: PermissionGuard = offPermissionGuard(),
    heartbeatMs: Long = 15_000L,
) {
    get("/api/hierarchy/events") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyEventError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_events")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyEventError("forbidden"))
            return@get
        }
        call.respond(
            SSEServerContent(call) {
                send(ServerSentEvent(data = """{"action":"connected"}""", event = "ready"))
                while (true) {
                    val changed = withTimeoutOrNull(heartbeatMs) { HierarchyChangeHub.events.first() }
                    if (changed == null) {
                        send(ServerSentEvent(comments = "heartbeat"))
                    } else {
                        send(ServerSentEvent(data = """{"action":"refresh","seq":$changed}""", event = "refresh"))
                    }
                }
            },
        )
    }
}
