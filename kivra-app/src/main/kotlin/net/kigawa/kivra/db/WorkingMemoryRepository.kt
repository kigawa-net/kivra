package net.kigawa.kivra.db

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.kigawa.kivra.memory.AccessContext
import net.kigawa.kivra.memory.CitationId
import net.kigawa.kivra.memory.HandoffRecord
import net.kigawa.kivra.memory.MemoryErrorKind
import net.kigawa.kivra.memory.MemoryException
import net.kigawa.kivra.memory.SecretFilter
import net.kigawa.kivra.memory.SourceRef
import net.kigawa.kivra.memory.SourceType
import net.kigawa.kivra.memory.WorkingMemoryStore
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greater
import org.jetbrains.exposed.sql.SqlExpressionBuilder.lessEq
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Durable Working Memory (V64, design #6 section 5.5). It is a rebuildable scratch space, never a source of truth:
 * the Core keeps working when it is lost, and it never goes to recl. Secrets are refused on write, quotas are
 * enforced per execution, and [purgeExpired] removes rows after their retention window.
 *
 * Handoffs are stored as JSON and carry references only (memory ids and artifact SourceRefs, never the content).
 */
class DbWorkingMemoryStore(
    private val database: Database,
    private val clock: Clock = Clock.systemUTC(),
    private val finishedTtl: Duration = Duration.ofHours(24),
    private val failedTtl: Duration = Duration.ofDays(7),
    /** Safety net for executions that never call [finish]. */
    private val activeTtl: Duration = Duration.ofDays(7),
    private val maxValueBytes: Int = 64 * 1024,
    private val maxKeysPerExecution: Int = 256,
    private val maxBytesPerExecution: Int = 1024 * 1024,
) : WorkingMemoryStore {
    init {
        require(!finishedTtl.isNegative && !finishedTtl.isZero) { "finished ttl must be positive" }
        require(!failedTtl.isNegative && !failedTtl.isZero) { "failed ttl must be positive" }
        require(!activeTtl.isNegative && !activeTtl.isZero) { "active ttl must be positive" }
        require(maxValueBytes > 0 && maxKeysPerExecution > 0 && maxBytesPerExecution > 0) { "quotas must be positive" }
    }

    override suspend fun put(executionId: String, key: String, value: String) {
        require(executionId.isNotBlank() && key.isNotBlank() && key.length <= 200) { "invalid execution id or key" }
        rejectSecrets(listOf(value))
        val bytes = value.toByteArray(Charsets.UTF_8).size
        if (bytes > maxValueBytes) throw MemoryException(MemoryErrorKind.REJECTED, "working memory value too large")
        transaction(database) {
            val now = clock.instant()
            val live = WorkingMemoryTable.selectAll()
                .where { (WorkingMemoryTable.executionId eq executionId) and (WorkingMemoryTable.expiresAtMs greater now.toEpochMilli()) }
                .toList()
            val existing = live.firstOrNull { it[WorkingMemoryTable.entryKey] == key }
            val others = live.filter { it[WorkingMemoryTable.entryKey] != key }
            if (existing == null && others.size >= maxKeysPerExecution) {
                throw MemoryException(MemoryErrorKind.REJECTED, "too many working memory keys")
            }
            if (others.sumOf { it[WorkingMemoryTable.valueBytes] } + bytes > maxBytesPerExecution) {
                throw MemoryException(MemoryErrorKind.REJECTED, "working memory quota exceeded")
            }
            val expiresAt = existing?.get(WorkingMemoryTable.expiresAtMs) ?: now.plus(activeTtl).toEpochMilli()
            if (existing != null) {
                WorkingMemoryTable.update({
                    (WorkingMemoryTable.executionId eq executionId) and (WorkingMemoryTable.entryKey eq key)
                }) {
                    it[valueText] = value
                    it[valueBytes] = bytes
                    it[WorkingMemoryTable.expiresAtMs] = expiresAt
                }
            } else {
                WorkingMemoryTable.insert {
                    it[WorkingMemoryTable.executionId] = executionId
                    it[entryKey] = key
                    it[valueText] = value
                    it[valueBytes] = bytes
                    it[WorkingMemoryTable.expiresAtMs] = expiresAt
                }
            }
        }
    }

    override suspend fun get(executionId: String, key: String): String? = transaction(database) {
        WorkingMemoryTable.selectAll()
            .where {
                (WorkingMemoryTable.executionId eq executionId) and
                    (WorkingMemoryTable.entryKey eq key) and
                    (WorkingMemoryTable.expiresAtMs greater clock.instant().toEpochMilli())
            }
            .firstOrNull()?.get(WorkingMemoryTable.valueText)
    }

    override suspend fun putHandoff(record: HandoffRecord) {
        rejectSecrets(
            listOf(record.goal, record.doneSummary, record.checkpointRef ?: "") + record.openQuestions + record.constraints,
        )
        val payload = encodeHandoff(record)
        transaction(database) {
            WorkingMemoryHandoffTable.deleteWhere { WorkingMemoryHandoffTable.handoffId eq record.handoffId }
            WorkingMemoryHandoffTable.insert {
                it[handoffId] = record.handoffId
                it[fromExecutionId] = record.fromExecutionId
                it[toExecutionId] = record.toExecutionId
                it[taskId] = record.taskId
                it[this.payload] = payload
                it[createdAtMs] = record.createdAt.toEpochMilli()
                it[expiresAtMs] = record.expiresAt.toEpochMilli()
            }
        }
    }

    override suspend fun getHandoff(handoffId: String, ctx: AccessContext): HandoffRecord? = transaction<HandoffRecord?>(database) {
        val row = WorkingMemoryHandoffTable.selectAll()
            .where { WorkingMemoryHandoffTable.handoffId eq handoffId }
            .firstOrNull() ?: return@transaction null
        // The same fail-closed binding as the in-memory store: bound receiver, same task, not expired.
        if (row[WorkingMemoryHandoffTable.toExecutionId] != ctx.executionId) return@transaction null
        if (row[WorkingMemoryHandoffTable.taskId] != ctx.taskId) return@transaction null
        if (row[WorkingMemoryHandoffTable.expiresAtMs] <= clock.instant().toEpochMilli()) return@transaction null
        decodeHandoff(row[WorkingMemoryHandoffTable.payload])
    }

    override suspend fun finish(executionId: String, failed: Boolean) {
        transaction(database) {
            val expiresAt = clock.instant().plus(if (failed) failedTtl else finishedTtl).toEpochMilli()
            WorkingMemoryTable.update({ WorkingMemoryTable.executionId eq executionId }) {
                it[WorkingMemoryTable.expiresAtMs] = expiresAt
            }
        }
    }

    override suspend fun purgeExpired(): Int = transaction(database) {
        val now = clock.instant().toEpochMilli()
        val values = WorkingMemoryTable.deleteWhere { WorkingMemoryTable.expiresAtMs lessEq now }
        val handoffs = WorkingMemoryHandoffTable.deleteWhere { WorkingMemoryHandoffTable.expiresAtMs lessEq now }
        values + handoffs
    }

    /**
     * A synchronous read for the agent claim path, which runs on a repository-style call. Same expiry rule as [get]; null when the
     * key is absent or expired.
     */
    fun getNow(executionId: String, key: String): String? = transaction(database) {
        WorkingMemoryTable.selectAll()
            .where {
                (WorkingMemoryTable.executionId eq executionId) and
                    (WorkingMemoryTable.entryKey eq key) and
                    (WorkingMemoryTable.expiresAtMs greater System.currentTimeMillis())
            }
            .firstOrNull()?.get(WorkingMemoryTable.valueText)
    }

    /** Live keys of [executionId]. Ids only: used by the tests and by the diagnostics of the purge worker. */
    fun liveKeys(executionId: String): List<String> = transaction(database) {
        WorkingMemoryTable.selectAll()
            .where {
                (WorkingMemoryTable.executionId eq executionId) and
                    (WorkingMemoryTable.expiresAtMs greater clock.instant().toEpochMilli())
            }
            .map { it[WorkingMemoryTable.entryKey] }
    }

    private fun rejectSecrets(texts: List<String>) {
        val kinds = texts.flatMap { SecretFilter.scan(it) }.map { it.kind }.toSet()
        if (kinds.isNotEmpty()) {
            throw MemoryException(MemoryErrorKind.REJECTED, "working memory must not contain secrets (detected: $kinds)")
        }
    }

    // ------------------------------------------------------------------ handoff codec (references only)

    private fun encodeHandoff(r: HandoffRecord): String = buildJsonObject {
        put("handoffId", r.handoffId)
        put("fromExecutionId", r.fromExecutionId)
        put("toExecutionId", r.toExecutionId)
        put("taskId", r.taskId)
        put("createdAt", r.createdAt.toString())
        put("ttlSeconds", r.ttl.seconds)
        put("goal", r.goal)
        put("doneSummary", r.doneSummary)
        put("openQuestions", JsonArray(r.openQuestions.map(::JsonPrimitive)))
        put("constraints", JsonArray(r.constraints.map(::JsonPrimitive)))
        put("memoryRefs", JsonArray(r.memoryRefs.map { JsonPrimitive(it.value) }))
        put("checkpointRef", r.checkpointRef?.let(::JsonPrimitive) ?: JsonNull)
        put(
            "artifactRefs",
            buildJsonArray {
                for (s in r.artifactRefs) {
                    add(
                        buildJsonObject {
                            put("type", s.type.name)
                            put("uri", s.uri)
                            put("locator", s.locator?.let(::JsonPrimitive) ?: JsonNull)
                            put("retrievedAt", s.retrievedAt.toString())
                            put("contentHash", s.contentHash?.let(::JsonPrimitive) ?: JsonNull)
                        },
                    )
                }
            },
        )
    }.toString()

    private fun decodeHandoff(payload: String): HandoffRecord? = try {
        val o = Json.parseToJsonElement(payload).jsonObject
        HandoffRecord(
            handoffId = o.str("handoffId"),
            fromExecutionId = o.str("fromExecutionId"),
            toExecutionId = o.str("toExecutionId"),
            taskId = o.str("taskId"),
            createdAt = Instant.parse(o.str("createdAt")),
            ttl = Duration.ofSeconds(o["ttlSeconds"]!!.jsonPrimitive.content.toLong()),
            goal = o.str("goal"),
            doneSummary = o.str("doneSummary"),
            openQuestions = o.strings("openQuestions"),
            artifactRefs = o["artifactRefs"]!!.jsonArray.map { a ->
                val s = a.jsonObject
                SourceRef(
                    type = SourceType.valueOf(s.str("type")),
                    uri = s.str("uri"),
                    locator = s.optionalString("locator"),
                    retrievedAt = Instant.parse(s.str("retrievedAt")),
                    contentHash = s.optionalString("contentHash"),
                )
            },
            memoryRefs = o.strings("memoryRefs").map(::CitationId),
            constraints = o.strings("constraints"),
            checkpointRef = o.optionalString("checkpointRef"),
        )
    } catch (e: Exception) {
        // A row that no longer parses is treated as absent; nothing is half-applied.
        null
    }

    private fun JsonObject.str(name: String): String = this[name]!!.jsonPrimitive.content
    private fun JsonObject.optionalString(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    private fun JsonObject.strings(name: String): List<String> =
        (this[name] as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList()

}

internal object WorkingMemoryTable : Table("working_memory") {
    val executionId = varchar("execution_id", 200)
    val entryKey = varchar("entry_key", 200)
    val valueText = text("value_text")
    val valueBytes = integer("value_bytes")
    val expiresAtMs = long("expires_at_ms")
    override val primaryKey = PrimaryKey(executionId, entryKey)
}

internal object WorkingMemoryHandoffTable : Table("working_memory_handoff") {
    val handoffId = varchar("handoff_id", 200)
    val fromExecutionId = varchar("from_execution_id", 200)
    val toExecutionId = varchar("to_execution_id", 200)
    val taskId = varchar("task_id", 200)
    val payload = text("payload")
    val createdAtMs = long("created_at_ms")
    val expiresAtMs = long("expires_at_ms")
    override val primaryKey = PrimaryKey(handoffId)
}
