package net.kigawa.kivra.agent

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.kigawa.kivra.agent.docker.DockerSpecException
import net.kigawa.kivra.agent.k8s.HttpKubeApi
import net.kigawa.kivra.agent.k8s.KubeApi
import net.kigawa.kivra.agent.workdir.WorkDirException
import net.kigawa.kivra.agent.backend.RunBackend
import org.slf4j.Logger
import org.slf4j.LoggerFactory

private const val SHUTDOWN_GRACE_SECONDS = 15L
private const val EXIT_CONFIG = 2
private const val EXIT_ALREADY_RUNNING = 3
private const val EXIT_EXECUTOR_CONFIG = 2
/** How often the allowlist is read from kivra when it is not pinned by the environment (ADR 0010 追補 9). */
private const val CLAUDE_ACCOUNT_REFRESH_SECONDS = 60L

fun main() {
    val logger = LoggerFactory.getLogger("net.kigawa.kivra.agent.Main")
    // The messages here name a variable or a fixed condition, never a value.
    val config = try {
        AgentConfig.fromEnv(System.getenv())
    } catch (e: ConfigException) {
        System.err.println("kivra-agent: ${e.message}")
        exitProcess(EXIT_CONFIG)
    }
    try {
        StartupChecks.checkWorkDir(config.workDir)
        StartupChecks.checkSecretFile(config.clientSecretFile)
    } catch (e: ConfigException) {
        System.err.println("kivra-agent: ${e.message}")
        exitProcess(EXIT_CONFIG)
    }
    val lock = try {
        WorkDirLock.acquire(config.workDir)
    } catch (e: AlreadyRunningException) {
        System.err.println("kivra-agent: ${e.message}")
        exitProcess(EXIT_ALREADY_RUNNING)
    } catch (e: IOException) {
        System.err.println("kivra-agent: the lock file could not be opened")
        exitProcess(EXIT_CONFIG)
    }
    lock.use {
        HttpClient(CIO) { agentClientConfig() }.use { http ->
            val tokens = KeycloakTokenSource(http, config.tokenUrl, config.clientId, config.clientSecretFile)
            val client = KivraAgentClient(http, config.kivraUrl, tokens)
            val executor = executorFor(config, client)
            val allowlist = config.realExecutor?.allowedClaudeAccounts?.takeIf { it.isRefreshable }
            // The first refresh runs before the loop claims anything: an account registered on the settings screen is already
            // accepted by the first attempt. A failure keeps the previous set (empty at start) and is not fatal.
            if (allowlist != null) runBlocking { refreshClaudeAccounts(client, allowlist, logger) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val job = scope.launch { AgentLoop(config, client, executor).run() }
            val refresher = allowlist?.let { list ->
                scope.launch {
                    while (true) {
                        delay(CLAUDE_ACCOUNT_REFRESH_SECONDS * 1000)
                        refreshClaudeAccounts(client, list, logger)
                    }
                }
            }
            val done = CountDownLatch(1)
            job.invokeOnCompletion { done.countDown() }
            // SIGTERM: cancel the loop, which reports CANCELLED for a running attempt. Wait for that, within a bounded time.
            Runtime.getRuntime().addShutdownHook(
                Thread {
                    job.cancel()
                    refresher?.cancel()
                    done.await(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)
                },
            )
            logger.info("kivra-agent started")
            done.await()
            logger.info("kivra-agent stopped")
        }
    }
}

/**
 * The executor for this run. The stub unless `KIVRA_AGENT_EXECUTOR=real`. The real executor checks its backend and work root settings
 * when it is built, so an invalid setting ends the start here (exit 2) and no attempt is claimed. The message names no value.
 *
 * The backend and the executor get the same [AttemptPodInputs]: the k8s backend reads each run's input from it, and a second instance
 * would fail every run. [kubeApi] and [pollMillis] are for the tests; the defaults are the cluster and the backend's own poll interval.
 */
internal fun executorFor(
    config: AgentConfig,
    client: KivraAgentClient,
    kubeApi: () -> KubeApi = { HttpKubeApi.inCluster() },
    pollMillis: Long? = null,
): AttemptExecutor {
    val real = config.realExecutor ?: return NotImplementedExecutor
    val podInputs = AttemptPodInputs()
    return try {
        val backend = createRunBackend(config.backend, real, config.workDir, podInputs, pollMillis = pollMillis, kubeApi = kubeApi)
        removeLeftoversOfAPreviousProcess(backend)
        RealAttemptExecutor(client, config.workDir, config.stopFile, real, backend, podInputs)
    } catch (e: DockerSpecException) {
        System.err.println("kivra-agent: the ${AgentConfig.ENV_EXECUTOR}=real settings are invalid")
        exitProcess(EXIT_EXECUTOR_CONFIG)
    } catch (e: WorkDirException) {
        System.err.println("kivra-agent: the ${AgentConfig.ENV_EXECUTOR}=real work directory is invalid")
        exitProcess(EXIT_EXECUTOR_CONFIG)
    } catch (e: ConfigException) {
        System.err.println("kivra-agent: ${e.message}")
        exitProcess(EXIT_EXECUTOR_CONFIG)
    }
}

/**
 * Reads the account ids kivra registers and replaces the refreshed part of [allowlist] (ADR 0010 追補 9). A failure keeps the
 * previous set: the agent keeps running with what it already knows, and a bad answer can never widen the set (the allowlist
 * validates every id). Nothing here logs an id or the cause, which could name a URL.
 */
internal suspend fun refreshClaudeAccounts(
    client: KivraAgentClient,
    allowlist: ClaudeAccountAllowlist,
    logger: Logger,
) {
    val ids = try {
        client.claudeAccountIds()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        logger.info("claude account allowlist refresh failed; keeping the previous set")
        return
    }
    val before = allowlist.size
    if (!allowlist.refresh(ids)) {
        logger.info("claude account refresh refused; keeping the previous set")
    } else if (allowlist.size != before) {
        // Only on a change: the size tells an operator the registry was picked up. It never carries an id.
        logger.info("claude account allowlist refreshed; size={}", allowlist.size)
    }
}

/**
 * At start, nothing of this agent is running: the process that made the Jobs (or the containers) is gone, and the Deployment does not run
 * two of them at once. Whatever the backend finds with this agent's labels is a leftover, for example from a process that was killed in
 * a run. Without this, it would stay (and run the model through the egress proxy) until the next attempt, whose start removes it, or
 * until the Job's own deadline. A failure here is not an error: the next attempt's cleanup tries again.
 */
internal fun removeLeftoversOfAPreviousProcess(backend: RunBackend) {
    val removed = try {
        backend.cleanupOrphans(null)
    } catch (e: Exception) {
        null
    }
    LoggerFactory.getLogger("net.kigawa.kivra.agent.Main").info("leftovers of a previous process removed: {}", removed ?: "unknown")
}
