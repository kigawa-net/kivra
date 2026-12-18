package net.kigawa.kivra.routes

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.core.JobRef
import net.kigawa.kivra.scheduler.InMemoryTriggerDedupStore
import net.kigawa.kivra.scheduler.ScheduleTrigger
import net.kigawa.kivra.scheduler.ScheduleTriggerHandler
import net.kigawa.kivra.scheduler.ScheduleTriggerSink
import net.kigawa.kivra.scheduler.TriggerNotStartedException

/**
 * The ai-scheduler callback entrance. No member auth: the shared secret is the
 * only gate (ai-scheduler has no auth in Phase 1), and the endpoint stays
 * network-limited like ai-scheduler itself.
 */
class ScheduleCallbackRoutesTest {
    private val secret = "s3cr3t"

    private val acceptSink = object : ScheduleTriggerSink {
        override suspend fun onTrigger(trigger: ScheduleTrigger) = Unit
    }

    private val failingSink = object : ScheduleTriggerSink {
        override suspend fun onTrigger(trigger: ScheduleTrigger): Unit = throw RuntimeException("boom")
    }

    private val notStartedSink = object : ScheduleTriggerSink {
        override suspend fun onTrigger(trigger: ScheduleTrigger): Unit = throw TriggerNotStartedException("nothing started")
    }

    private fun deps(secret: String?, vararg sinks: Pair<String, ScheduleTriggerSink>): ScheduleCallbackDeps {
        val targets = sinks.associate { (name, sink) ->
            name to ScheduleCallbackTarget(
                ref = JobRef(name),
                handler = ScheduleTriggerHandler(InMemoryTriggerDedupStore(), allowInMemoryForDev = true, sink = sink),
            )
        }
        return ScheduleCallbackDeps(targets, secret)
    }

    private fun ApplicationTestBuilder.setUp(deps: ScheduleCallbackDeps) {
        application {
            install(ContentNegotiation) { json() }
            routing { configureScheduleCallbackRoutes(deps) }
        }
    }

    private suspend fun ApplicationTestBuilder.callback(
        body: String,
        secret: String? = this@ScheduleCallbackRoutesTest.secret,
    ): HttpResponse = client.post("/api/scheduler/callback") {
        if (secret != null) header(SCHEDULER_CALLBACK_SECRET_HEADER, secret)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun call(job: String, at: Instant, kind: String? = null): String {
        val kindPart = if (kind == null) "" else ""","kind":"$kind""""
        return """{"jobName":"$job","scheduledAt":"$at"$kindPart}"""
    }

    @Test
    fun `accepted triggers run once and redeliveries duplicate`() = testApplication {
        setUp(deps(secret, "test-tick" to acceptSink))
        val at = Instant.now()
        val first = callback(call("test-tick", at))
        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals("accepted", first.json().getValue("outcome").jsonPrimitive.content)

        val second = callback(call("test-tick", at))
        assertEquals(HttpStatusCode.OK, second.status)
        assertEquals("duplicate", second.json().getValue("outcome").jsonPrimitive.content)
    }

    @Test
    fun `unknown jobs and bad input are refused before any side effect`() = testApplication {
        setUp(deps(secret, "test-tick" to acceptSink))
        val unknown = callback(call("no-such-job", Instant.now()))
        assertEquals(HttpStatusCode.NotFound, unknown.status)

        val badTime = callback("""{"jobName":"test-tick","scheduledAt":"not-a-time"}""")
        assertEquals(HttpStatusCode.BadRequest, badTime.status)

        val badKind = callback(call("test-tick", Instant.now(), kind = "BOGUS"))
        assertEquals(HttpStatusCode.BadRequest, badKind.status)

        val badBody = callback("""{"jobName":""}""")
        assertEquals(HttpStatusCode.BadRequest, badBody.status)

        val stale = callback(call("test-tick", Instant.now().minusSeconds(2 * 24 * 3600)))
        assertEquals(HttpStatusCode.BadRequest, stale.status, "a stale wake-up is never started late")

        val future = callback(call("test-tick", Instant.now().plusSeconds(10 * 60)))
        assertEquals(HttpStatusCode.BadRequest, future.status, "a far-future trigger is clock skew, not work")
    }

    @Test
    fun `the secret gates everything and its absence fails closed`() = testApplication {
        setUp(deps(secret, "test-tick" to acceptSink))
        val wrong = callback(call("test-tick", Instant.now()), secret = "wrong")
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        val missing = callback(call("test-tick", Instant.now()), secret = null)
        assertEquals(HttpStatusCode.Unauthorized, missing.status)
    }

    @Test
    fun `without a configured secret every callback is refused`() = testApplication {
        setUp(deps(null, "test-tick" to acceptSink))
        val refused = callback(call("test-tick", Instant.now()))
        assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
    }

    @Test
    fun `failures hold the claim and not-started releases it`() = testApplication {
        setUp(deps(secret, "fail" to failingSink, "retryable" to notStartedSink))
        val at = Instant.now()
        val failed = callback(call("fail", at))
        assertEquals(HttpStatusCode.InternalServerError, failed.status)
        val held = callback(call("fail", at))
        assertEquals(HttpStatusCode.Conflict, held.status)
        assertEquals("held_unknown", held.json().getValue("outcome").jsonPrimitive.content)

        val released = callback(call("retryable", at))
        assertEquals(HttpStatusCode.OK, released.status)
        assertEquals("not_started", released.json().getValue("outcome").jsonPrimitive.content)
        val retried = callback(call("retryable", at))
        assertEquals(HttpStatusCode.OK, retried.status)
        assertEquals("not_started", retried.json().getValue("outcome").jsonPrimitive.content, "a released claim is re-handled, not held")
    }
}
