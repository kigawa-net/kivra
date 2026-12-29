package net.kigawa.kivra.hierarchy

import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import net.kigawa.kivra.core.hierarchy.ActivityId

/**
 * 認証ユーザー (owner key) と User Activity の対応 (V87)。
 * 通常モードで選択できるのは、この対応がある ACTIVE な USER Activity だけである。
 * owner key は秘密ではないが、ログや応答本文には返さない。
 */
interface UserActivityMemberStore {
    fun isMember(activityId: ActivityId, ownerKey: String): Boolean
    fun activityIdsFor(ownerKey: String): List<ActivityId>
    fun membersFor(activityId: ActivityId): List<String>
    fun add(activityId: ActivityId, ownerKey: String, at: Instant)
    fun remove(activityId: ActivityId, ownerKey: String): Boolean
}

class InMemoryUserActivityMemberStore : UserActivityMemberStore {
    private val rows = mutableSetOf<Pair<ActivityId, String>>()

    @Synchronized override fun isMember(activityId: ActivityId, ownerKey: String): Boolean =
        (activityId to ownerKey) in rows

    @Synchronized override fun activityIdsFor(ownerKey: String): List<ActivityId> =
        rows.filter { it.second == ownerKey }.map { it.first }

    @Synchronized override fun membersFor(activityId: ActivityId): List<String> =
        rows.filter { it.first == activityId }.map { it.second }.sorted()

    @Synchronized override fun add(activityId: ActivityId, ownerKey: String, at: Instant) {
        rows.add(activityId to ownerKey)
    }

    @Synchronized override fun remove(activityId: ActivityId, ownerKey: String): Boolean =
        rows.remove(activityId to ownerKey)
}

/** 特権モードの短期付与。サーバはトークンのハッシュだけを保持する。 */
data class OperationModeGrant(
    val tokenHash: String,
    val principal: String,
    val issuedAt: Instant,
    val expiresAt: Instant,
    val revokedAt: Instant? = null,
)

interface OperationModeGrantStore {
    fun create(grant: OperationModeGrant)
    fun find(tokenHash: String): OperationModeGrant?
    fun revoke(tokenHash: String, at: Instant): Boolean
    fun revokeAll(principal: String, at: Instant): Int
}

class InMemoryOperationModeGrantStore : OperationModeGrantStore {
    private val rows = mutableMapOf<String, OperationModeGrant>()

    @Synchronized override fun create(grant: OperationModeGrant) {
        rows[grant.tokenHash] = grant
    }

    @Synchronized override fun find(tokenHash: String): OperationModeGrant? = rows[tokenHash]

    @Synchronized override fun revoke(tokenHash: String, at: Instant): Boolean {
        val current = rows[tokenHash] ?: return false
        if (current.revokedAt != null) return false
        rows[tokenHash] = current.copy(revokedAt = at)
        return true
    }

    @Synchronized override fun revokeAll(principal: String, at: Instant): Int {
        var count = 0
        for ((hash, current) in rows.toList()) {
            if (current.principal == principal && current.revokedAt == null) {
                rows[hash] = current.copy(revokedAt = at)
                count++
            }
        }
        return count
    }
}

/** 操作コンテキストと変更操作の監査記録 (追記のみ)。認証ユーザーは 12 hex の actorRef で区別する。 */
data class OperationAuditEvent(
    val id: Long? = null,
    val occurredAt: Instant,
    val actorRef: String,
    val mode: String,
    val actingActivityId: String?,
    val action: String,
    val target: String?,
    val result: String,
    val detail: String? = null,
)

interface OperationAuditStore {
    fun append(event: OperationAuditEvent)
    fun all(): List<OperationAuditEvent>
}

class InMemoryOperationAuditStore : OperationAuditStore {
    private val rows = CopyOnWriteArrayList<OperationAuditEvent>()
    private var nextId = 1L

    @Synchronized override fun append(event: OperationAuditEvent) {
        rows.add(event.copy(id = nextId++))
    }

    override fun all(): List<OperationAuditEvent> = rows.toList()
}
