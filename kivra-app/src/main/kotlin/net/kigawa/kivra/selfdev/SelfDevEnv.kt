package net.kigawa.kivra.selfdev

import net.kigawa.kivra.routes.isBidiControl

/**
 * Shared environment helpers for the self-development surfaces (P4c: the
 * order settings are gone, but roles, goals and tasks still read the AI
 * principal, the root approver and plain env switches).
 */
const val ENV_AI_PRINCIPAL = "KIVRA_SELFDEV_AI_PRINCIPAL"
const val ENV_ROOT_APPROVER = "KIVRA_SELFDEV_ROOT_APPROVER"

internal const val MAX_TITLE_CODE_POINTS = 200
internal const val MAX_POLICY_CODE_POINTS = 8_000

/** An integer setting with a range. Unset or blank is [default]. A value out of range or not an integer is a startup failure. */
internal fun boundedInt(env: Map<String, String>, name: String, default: Int, range: IntRange): Int {
    val raw = env[name]?.trim()?.takeIf { it.isNotEmpty() } ?: return default
    val value = raw.toIntOrNull()
    check(value != null && value in range) { "$name must be an integer from ${range.first} to ${range.last}" }
    return value
}

/**
 * A switch that is exactly `true` or `false`; unset is [default]. Any other value is a startup failure, and the message never shows the value.
 */
internal fun boolFlag(env: Map<String, String>, name: String, default: Boolean): Boolean = when (env[name]?.trim()) {
    null -> default
    "true" -> true
    "false" -> false
    else -> throw IllegalStateException("$name must be true or false")
}

/** An owner key is `<issuer byte length>:<issuer>:<subject>` (see `oidcOwnerKey`). */
private val OWNER_KEY_SHAPE = Regex("[0-9]{1,4}:.+:.+")
private const val MAX_OWNER_KEY_LENGTH = 255

internal fun isOwnerKeyShape(value: String): Boolean =
    value.length <= MAX_OWNER_KEY_LENGTH && OWNER_KEY_SHAPE.matches(value) && value.none { it.isISOControl() }

/**
 * The AI principal's owner key (`KIVRA_SELFDEV_AI_PRINCIPAL`), or null when it is not set. It is read on its own, so it
 * holds whatever the order switch says. Like before, it is read only while the autopilot is on, a set value must be an
 * owner key, a bad value is a startup failure, and the value is never in the failure message.
 */
fun aiPrincipalFromEnv(env: Map<String, String>, autopilot: AutopilotSettings): String? {
    if (!autopilot.enabled) return null
    val ai = env[ENV_AI_PRINCIPAL]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    check(isOwnerKeyShape(ai)) { "$ENV_AI_PRINCIPAL must be an owner key (<length>:<issuer>:<subject>)" }
    return ai
}

/**
 * The root approver's owner key (`KIVRA_SELFDEV_ROOT_APPROVER`), or null when it is not set. Optional now that the
 * orders are gone (it only feeds role seeding and the AI-principal separation check). A set value must be an owner
 * key; a bad value is a startup failure, and the value is never in the failure message.
 */
fun rootApproverFromEnv(env: Map<String, String>, autopilot: AutopilotSettings): String? {
    if (!autopilot.enabled) return null
    val approver = env[ENV_ROOT_APPROVER]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    check(isOwnerKeyShape(approver)) { "$ENV_ROOT_APPROVER must be an owner key (<length>:<issuer>:<subject>)" }
    return approver
}

/** Validates a policy: trimmed, 1 to 8000 code points ([MAX_POLICY_CODE_POINTS]), line breaks and tabs allowed, other control characters refused. Null when invalid. */
internal fun validatedPolicy(raw: String): String? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    if (value.codePointCount(0, value.length) > MAX_POLICY_CODE_POINTS) return null
    if (value.any { (it.isISOControl() && it != '\n' && it != '\t') || isBidiControl(it) }) return null
    return value
}
