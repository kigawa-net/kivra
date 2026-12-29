package net.kigawa.kivra.ui.api

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import net.kigawa.kivra.ui.nowMillis

/**
 * API の利用状態の全体の共通部分。読み取りと書き込みの双方が [ApiClient] を通るので、ここで一元的に持つ。
 *
 * - [expired]: セッションが切れた(401、またはサインイン画面の HTML が返った)。読み直すまで /api への要求は送らない
 *   (旧 UI の sessionExpired と同じ)。App がバナーを出す。
 * - [holds]: 送信中の書き込みと、開いている書き込みダイアログの数。0 でない間は定期更新を止める。
 */
object ApiSession {
    var expired by mutableStateOf(false)
        private set

    var holds by mutableStateOf(0)
        private set

    fun markExpired() {
        expired = true
        ApiOperationContext.resetOnSessionLost()
    }

    fun hold() {
        holds += 1
    }

    fun unhold() {
        if (holds > 0) holds -= 1
    }
}

/**
 * 操作コンテキスト (V87)。既定は通常モードで、選択した User Activity としてだけ操作できる。
 * 特権モードはサーバ発行の短期トークンを持つ間だけ有効。トークン・選択は応答やログに出さない。
 */
object ApiOperationContext {
    var mode by mutableStateOf("normal")
        private set

    var selectedActivityId by mutableStateOf<String?>(null)
        private set

    var selectedActivityName by mutableStateOf<String?>(null)
        private set

    var privilegedToken by mutableStateOf<String?>(null)
        private set

    var privilegedDeadlineMillis by mutableStateOf<Long?>(null)
        private set

    val isPrivileged: Boolean get() = mode == "privileged" && !privilegedToken.isNullOrEmpty()

    fun selectActivity(id: String?, name: String?) {
        selectedActivityId = id
        selectedActivityName = name
    }

    fun enterPrivileged(token: String, expiresInSeconds: Long) {
        mode = "privileged"
        privilegedToken = token
        privilegedDeadlineMillis = nowMillis().toLong() + expiresInSeconds.coerceAtLeast(0) * 1000
    }

    fun leavePrivileged() {
        mode = "normal"
        privilegedToken = null
        privilegedDeadlineMillis = null
    }

    fun resetOnSessionLost() {
        leavePrivileged()
        selectedActivityId = null
        selectedActivityName = null
    }

    fun isPrivilegeErrorCode(code: String?): Boolean =
        code == "PRIVILEGED_TOKEN_INVALID" || code == "PRIVILEGED_TOKEN_REQUIRED" || code == "PRIVILEGED_FORBIDDEN"
}
