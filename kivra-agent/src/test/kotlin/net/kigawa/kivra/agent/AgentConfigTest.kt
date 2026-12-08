package net.kigawa.kivra.agent

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentConfigTest {
    private val dir = Files.createTempDirectory("kivra-agent-cfg")
    private val secret = dir.resolve("secret").toString()

    private fun env(vararg overrides: Pair<String, String?>): Map<String, String> {
        val base = mutableMapOf(
            AgentConfig.ENV_KIVRA_URL to "https://kivra.example",
            AgentConfig.ENV_TOKEN_URL to "https://auth.example/token",
            AgentConfig.ENV_CLIENT_ID to "kivra-agent-pc1",
            AgentConfig.ENV_CLIENT_SECRET_FILE to secret,
            AgentConfig.ENV_WORK_DIR to dir.toString(),
        )
        for ((k, v) in overrides) if (v == null) base.remove(k) else base[k] = v
        return base
    }

    private fun rejected(vararg overrides: Pair<String, String?>): ConfigException =
        assertFailsWith<ConfigException> { AgentConfig.fromEnv(env(*overrides)) }

    @Test
    fun validEnvironmentGivesDefaults() {
        val config = AgentConfig.fromEnv(env())
        assertEquals("https://kivra.example", config.kivraUrl)
        assertEquals(5_000L, config.pollInterval.toMillis())
        assertEquals(30_000L, config.heartbeatInterval.toMillis())
        assertEquals(dir.resolve("STOP").normalize(), config.stopFile)
        assertEquals(1, config.maxConcurrent)
    }

    @Test
    fun backendDefaultsToDocker() {
        assertEquals(AgentConfig.Backend.DOCKER, AgentConfig.fromEnv(env()).backend)
        assertEquals(AgentConfig.Backend.DOCKER, AgentConfig.fromEnv(env(AgentConfig.ENV_BACKEND to null)).backend)
        assertEquals(AgentConfig.Backend.DOCKER, AgentConfig.fromEnv(env(AgentConfig.ENV_BACKEND to "")).backend)
    }

    @Test
    fun backendDockerIsAcceptedWithEitherExecutor() {
        assertEquals(AgentConfig.Backend.DOCKER, AgentConfig.fromEnv(env(AgentConfig.ENV_BACKEND to "docker")).backend)
        val real = AgentConfig.fromEnv(
            env(
                AgentConfig.ENV_BACKEND to "docker",
                AgentConfig.ENV_EXECUTOR to "real",
                AgentConfig.ENV_DOCKER_BIN to "/usr/bin/docker",
                AgentConfig.ENV_DOCKER_NETWORK to "kivra-agent-internal",
                AgentConfig.ENV_DOCKER_IMAGE to "kivra-agent-runtime:local",
                AgentConfig.ENV_DOCKER_PROXY_URL to "http://kivra-agent-proxy:8080",
                AgentConfig.ENV_GIT_BIN to "/usr/bin/git",
                AgentConfig.ENV_REPO to "kigawa-net/kivra",
            ),
        )
        assertEquals(AgentConfig.Backend.DOCKER, real.backend)
        assertEquals(AgentConfig.ExecutorMode.REAL, real.executorMode)
    }

    /** The k8s settings of a real executor, with the docker settings left out (k8s does not read them). */
    private val k8sReal = arrayOf(
        AgentConfig.ENV_BACKEND to "k8s",
        AgentConfig.ENV_EXECUTOR to "real",
        AgentConfig.ENV_K8S_NAMESPACE to "kivra-agent-runs",
        AgentConfig.ENV_K8S_IMAGE to "kivra-agent-runtime:local",
        AgentConfig.ENV_K8S_PROXY_URL to "http://kivra-agent-proxy:8080",
        AgentConfig.ENV_REPO to "kigawa-net/kivra",
    )

    @Test
    fun backendK8sIsAcceptedWithItsSettingsAndNeedsNoDockerSettings() {
        val config = AgentConfig.fromEnv(env(*k8sReal))
        assertEquals(AgentConfig.Backend.K8S, config.backend)
        val real = assertNotNull(config.realExecutor)
        assertEquals("kivra-agent-runs", real.k8s!!.namespace)
        assertEquals(net.kigawa.kivra.agent.k8s.K8sNames.ownerLabel("kivra-agent-pc1"), real.k8s!!.ownerLabel)
        assertEquals("kivra-agent-runtime:local", real.image)
        assertEquals("http://kivra-agent-proxy:8080", real.proxyUrl)
        assertNull(real.dockerBinary)
        assertNull(real.network)
        assertNull(real.gitBinary)
    }

    @Test
    fun backendK8sWithTheStubIsAcceptedWithoutItsSettings() {
        assertEquals(AgentConfig.Backend.K8S, AgentConfig.fromEnv(env(AgentConfig.ENV_BACKEND to "k8s")).backend)
    }

    @Test
    fun backendK8sRefusesAMissingOrInvalidSettingByName() {
        for (name in listOf(AgentConfig.ENV_K8S_NAMESPACE, AgentConfig.ENV_K8S_IMAGE, AgentConfig.ENV_K8S_PROXY_URL)) {
            val e = rejected(*k8sReal.map { if (it.first == name) it.first to null else it }.toTypedArray())
            assertEquals("$name is required", e.message)
        }
        val badNamespace = rejected(*k8sReal.map { if (it.first == AgentConfig.ENV_K8S_NAMESPACE) it.first to "Bad_NS-SECRETVALUE" else it }.toTypedArray())
        assertEquals("${AgentConfig.ENV_K8S_NAMESPACE} must be a Kubernetes namespace name", badNamespace.message)
        assertFalse(badNamespace.message!!.contains("SECRETVALUE"))
        val badImage = rejected(*k8sReal.map { if (it.first == AgentConfig.ENV_K8S_IMAGE) it.first to "bad image" else it }.toTypedArray())
        assertEquals("${AgentConfig.ENV_K8S_IMAGE} must be an image name", badImage.message)
        val badProxy = rejected(*k8sReal.map { if (it.first == AgentConfig.ENV_K8S_PROXY_URL) it.first to "https://proxy" else it }.toTypedArray())
        assertEquals("${AgentConfig.ENV_K8S_PROXY_URL} must be http://host:port", badProxy.message)
    }

    @Test
    fun backendK8sAcceptsADottedProxyHostButDockerDoesNot() {
        val dotted = "http://kivra-agent-proxy-svc.kigawa-net-kivra-dev-agent.svc:8080"
        val config = AgentConfig.fromEnv(env(*k8sReal.map { if (it.first == AgentConfig.ENV_K8S_PROXY_URL) it.first to dotted else it }.toTypedArray()))
        assertEquals(dotted, config.realExecutor!!.proxyUrl)
    }

    @Test
    fun dockerSettingsAreNotReadForK8sAndTheDockerBackendIsUnchanged() {
        val docker = AgentConfig.fromEnv(
            env(
                AgentConfig.ENV_BACKEND to "docker",
                AgentConfig.ENV_EXECUTOR to "real",
                AgentConfig.ENV_DOCKER_BIN to "/usr/bin/docker",
                AgentConfig.ENV_DOCKER_NETWORK to "kivra-agent-internal",
                AgentConfig.ENV_DOCKER_IMAGE to "kivra-agent-runtime:local",
                AgentConfig.ENV_DOCKER_PROXY_URL to "http://kivra-agent-proxy:8080",
                AgentConfig.ENV_GIT_BIN to "/usr/bin/git",
                AgentConfig.ENV_REPO to "kigawa-net/kivra",
            ),
        )
        assertNull(docker.realExecutor!!.k8s)
        assertEquals("kivra-agent-internal", docker.realExecutor!!.network)
        // The k8s variables mean nothing to the docker backend, so setting them does not change it.
        val withK8sVars = AgentConfig.fromEnv(
            env(
                AgentConfig.ENV_EXECUTOR to "real",
                AgentConfig.ENV_DOCKER_BIN to "/usr/bin/docker",
                AgentConfig.ENV_DOCKER_NETWORK to "kivra-agent-internal",
                AgentConfig.ENV_DOCKER_IMAGE to "kivra-agent-runtime:local",
                AgentConfig.ENV_DOCKER_PROXY_URL to "http://kivra-agent-proxy:8080",
                AgentConfig.ENV_GIT_BIN to "/usr/bin/git",
                AgentConfig.ENV_REPO to "kigawa-net/kivra",
                AgentConfig.ENV_K8S_NAMESPACE to "not a namespace",
            ),
        )
        assertEquals(AgentConfig.Backend.DOCKER, withK8sVars.backend)
        assertNull(withK8sVars.realExecutor!!.k8s)
    }

    @Test
    fun backendAnyOtherValueIsRefusedWithoutTheValue() {
        for (bad in listOf("Docker", "podman", "kubernetes", "docker,k8s", "k8s-docker")) {
            val e = rejected(AgentConfig.ENV_BACKEND to bad)
            assertEquals("${AgentConfig.ENV_BACKEND} must be docker or k8s", e.message)
        }
    }

    @Test
    fun missingVariableIsRejectedByNameOnly() {
        val e = rejected(AgentConfig.ENV_TOKEN_URL to null)
        assertEquals("${AgentConfig.ENV_TOKEN_URL} is required", e.message)
    }

    @Test
    fun plainHttpIsRejectedExceptForLocalhost() {
        val e = rejected(AgentConfig.ENV_KIVRA_URL to "http://kivra.example")
        assertFalse(e.message!!.contains("kivra.example"), "the error must not echo the value")
        assertEquals(AgentConfig.ENV_KIVRA_URL, e.message!!.substringBefore(" "))
        AgentConfig.fromEnv(env(AgentConfig.ENV_KIVRA_URL to "http://localhost:8080"))
        AgentConfig.fromEnv(env(AgentConfig.ENV_TOKEN_URL to "http://127.0.0.1:8081/token"))
    }

    @Test
    fun urlsWithUserInfoQueryOrFragmentAreRejected() {
        for (bad in listOf("https://u:p@kivra.example", "https://kivra.example?x=1", "https://kivra.example#f", "ftp://kivra.example", "not a url")) {
            assertTrue(rejected(AgentConfig.ENV_KIVRA_URL to bad).message!!.startsWith(AgentConfig.ENV_KIVRA_URL))
        }
    }

    @Test
    fun relativePathsAreRejected() {
        assertTrue(rejected(AgentConfig.ENV_CLIENT_SECRET_FILE to "secret").message!!.contains("absolute"))
        assertTrue(rejected(AgentConfig.ENV_WORK_DIR to "relative/dir").message!!.contains("absolute"))
        assertTrue(rejected(AgentConfig.ENV_STOP_FILE to "STOP").message!!.contains("absolute"))
    }

    @Test
    fun intervalsAreBoundedAndNonNumericIsRejected() {
        assertEquals(AgentConfig.ENV_POLL_INTERVAL_MS, rejected(AgentConfig.ENV_POLL_INTERVAL_MS to "10").message!!.substringBefore(" "))
        assertEquals(
            AgentConfig.ENV_HEARTBEAT_INTERVAL_MS,
            rejected(AgentConfig.ENV_HEARTBEAT_INTERVAL_MS to "1000").message!!.substringBefore(" "),
        )
        assertEquals(AgentConfig.ENV_POLL_INTERVAL_MS, rejected(AgentConfig.ENV_POLL_INTERVAL_MS to "fast").message!!.substringBefore(" "))
        val ok = AgentConfig.fromEnv(env(AgentConfig.ENV_HEARTBEAT_INTERVAL_MS to "5000"))
        assertEquals(5_000L, ok.heartbeatInterval.toMillis())
    }

    @Test
    fun clientIdShapeIsChecked() {
        assertTrue(rejected(AgentConfig.ENV_CLIENT_ID to "bad id with spaces").message!!.contains("not a valid client id"))
    }

    @Test
    fun toStringShowsNoValue() {
        val config = AgentConfig.fromEnv(env())
        assertEquals("AgentConfig(***)", config.toString())
        assertFalse(config.toString().contains("kivra.example"))
    }

    @Test
    fun executorIsTheStubUnlessRealIsAskedFor() {
        val config = AgentConfig.fromEnv(env())
        assertEquals(AgentConfig.ExecutorMode.STUB, config.executorMode)
        assertEquals(null, config.realExecutor)
        assertEquals(AgentConfig.ExecutorMode.STUB, AgentConfig.fromEnv(env(AgentConfig.ENV_EXECUTOR to "stub")).executorMode)
    }

    @Test
    fun unknownExecutorValueIsRejectedByNameOnly() {
        val error = rejected(AgentConfig.ENV_EXECUTOR to "docker")
        assertEquals("KIVRA_AGENT_EXECUTOR must be stub or real", error.message)
    }

    @Test
    fun realExecutorReadsItsSettingsOnlyWhenAskedFor() {
        val real = env(
            AgentConfig.ENV_EXECUTOR to "real",
            AgentConfig.ENV_DOCKER_BIN to "/usr/bin/docker",
            AgentConfig.ENV_DOCKER_NETWORK to "kivra-agent-internal",
            AgentConfig.ENV_DOCKER_IMAGE to "kivra-agent-runtime:local",
            AgentConfig.ENV_DOCKER_PROXY_URL to "http://kivra-agent-proxy:8080",
            AgentConfig.ENV_GIT_BIN to "/usr/bin/git",
            AgentConfig.ENV_REPO to "kigawa-net/kivra",
        )
        val config = AgentConfig.fromEnv(real)
        assertEquals(AgentConfig.ExecutorMode.REAL, config.executorMode)
        assertEquals("kivra-agent-internal", config.realExecutor!!.network)
        assertFalse(config.toString().contains("kivra-agent-internal"))
    }

    private fun realEnv(vararg extra: Pair<String, String?>): Map<String, String> = env(
        AgentConfig.ENV_EXECUTOR to "real",
        AgentConfig.ENV_DOCKER_BIN to "/usr/bin/docker",
        AgentConfig.ENV_DOCKER_NETWORK to "kivra-agent-internal",
        AgentConfig.ENV_DOCKER_IMAGE to "kivra-agent-runtime:local",
        AgentConfig.ENV_DOCKER_PROXY_URL to "http://kivra-agent-proxy:8080",
        AgentConfig.ENV_GIT_BIN to "/usr/bin/git",
        AgentConfig.ENV_REPO to "kigawa-net/kivra",
        *extra,
    )

    @Test
    fun claudeAccountIsOptionalAndValidatedAtStartup() {
        val key = AgentConfig.ENV_CLAUDE_ACCOUNT
        val unset = AgentConfig.fromEnv(realEnv()).realExecutor!!
        assertNull(unset.claudeAccount)
        assertTrue(unset.allowedClaudeAccounts.isEmpty())
        val configured = AgentConfig.fromEnv(realEnv(key to "repo-a")).realExecutor!!
        assertEquals("repo-a", configured.claudeAccount)
        assertEquals(setOf("repo-a"), configured.allowedClaudeAccounts)
        for (id in listOf("Repo-a", "-repo", "../repo", "repo%2fa", "repo?a", "a".repeat(64), "sk-ant-example")) {
            val error = assertFailsWith<ConfigException> { AgentConfig.fromEnv(realEnv(key to id)) }
            assertEquals("$key must be a valid Claude account id", error.message)
        }
    }

    @Test
    fun allowedClaudeAccountsIgnoreEmptyEntriesAndDuplicates() {
        val key = AgentConfig.ENV_ALLOWED_CLAUDE_ACCOUNTS
        val longest = "a".repeat(63)
        val settings = AgentConfig.fromEnv(realEnv(key to " repo-a,,$longest,repo-a, ")).realExecutor!!
        assertEquals(setOf("repo-a", longest), settings.allowedClaudeAccounts)
        assertNull(settings.claudeAccount)
        assertTrue(AgentConfig.fromEnv(realEnv(key to ", ,")).realExecutor!!.allowedClaudeAccounts.isEmpty())
    }

    @Test
    fun allowedClaudeAccountsIncludeTheConfiguredDefault() {
        val settings = AgentConfig.fromEnv(
            realEnv(
                AgentConfig.ENV_CLAUDE_ACCOUNT to "repo-a",
                AgentConfig.ENV_ALLOWED_CLAUDE_ACCOUNTS to "repo-b,repo-c",
            ),
        ).realExecutor!!
        assertEquals("repo-a", settings.claudeAccount)
        assertEquals(setOf("repo-a", "repo-b", "repo-c"), settings.allowedClaudeAccounts)
    }

    @Test
    fun allowedClaudeAccountsArePinnedWhenTheEnvironmentSetsThem() {
        val pinned = AgentConfig.fromEnv(realEnv(AgentConfig.ENV_ALLOWED_CLAUDE_ACCOUNTS to "repo-a")).realExecutor!!
        assertFalse(pinned.allowedClaudeAccounts.isRefreshable)
        val notPinned = AgentConfig.fromEnv(realEnv()).realExecutor!!
        assertTrue(notPinned.allowedClaudeAccounts.isRefreshable)
        val fallback = AgentConfig.fromEnv(realEnv(AgentConfig.ENV_CLAUDE_ACCOUNT to "repo-a")).realExecutor!!
        assertTrue(fallback.allowedClaudeAccounts.isRefreshable)
        assertTrue("repo-a" in fallback.allowedClaudeAccounts)
    }

    @Test
    fun invalidAllowedClaudeAccountsFailAtStartupWithoutEchoingTheInput() {
        val key = AgentConfig.ENV_ALLOWED_CLAUDE_ACCOUNTS
        for (id in listOf("Repo-a", "-repo", "repo/a", "repo b", "a".repeat(64), "sk-ant-example")) {
            val error = assertFailsWith<ConfigException> { AgentConfig.fromEnv(realEnv(key to "repo-a,$id")) }
            assertTrue(error.message.orEmpty().startsWith("$key must contain comma-separated Claude account ids"))
            assertFalse(error.message.orEmpty().contains(id))
        }
        assertFailsWith<ConfigException> { AgentConfig.fromEnv(env(key to "Repo-a")) }
    }

    @Test
    fun modelAndBudgetDefaultToHaikuAndFiftyCents() {
        val config = AgentConfig.fromEnv(realEnv())
        assertEquals("claude-haiku-5-5", config.realExecutor!!.model)
        assertEquals("0.50", config.realExecutor!!.budgetUsd)
    }

    @Test
    fun modelAndBudgetAreReadFromTheEnvironment() {
        val config = AgentConfig.fromEnv(realEnv(AgentConfig.ENV_MODEL to "claude-sonnet-5-0", AgentConfig.ENV_MAX_BUDGET_USD to "5"))
        assertEquals("claude-sonnet-5-0", config.realExecutor!!.model)
        assertEquals("5.00", config.realExecutor!!.budgetUsd, "the budget is written with two decimals")
        assertEquals("0.50", AgentConfig.fromEnv(realEnv(AgentConfig.ENV_MAX_BUDGET_USD to "0.5")).realExecutor!!.budgetUsd)
        assertEquals("20.00", AgentConfig.fromEnv(realEnv(AgentConfig.ENV_MAX_BUDGET_USD to "20")).realExecutor!!.budgetUsd)
    }

    @Test
    fun invalidModelAndBudgetAreRejectedByNameOnly() {
        for (budget in listOf("0", "0.00", "0.001", "20.01", "21", "-1", "abc", "1e2", "1.")) {
            val e = assertFailsWith<ConfigException> { AgentConfig.fromEnv(realEnv(AgentConfig.ENV_MAX_BUDGET_USD to budget)) }
            assertEquals("KIVRA_AGENT_MAX_BUDGET_USD must be a dollar amount from 0.01 to 20.00 with at most two decimals", e.message, budget)
        }
        for (model in listOf("Claude-Haiku", "claude haiku", "claude/x", "-x", "a".repeat(65))) {
            val e = assertFailsWith<ConfigException> { AgentConfig.fromEnv(realEnv(AgentConfig.ENV_MODEL to model)) }
            assertEquals("KIVRA_AGENT_MODEL must be a model id (letters, digits, dots, hyphens)", e.message, model)
        }
    }

    @Test
    fun modelAndBudgetAreIgnoredWhenTheStubIsUsed() {
        // They are read only for KIVRA_AGENT_EXECUTOR=real, so an invalid value does not stop the stub.
        val config = AgentConfig.fromEnv(env(AgentConfig.ENV_MAX_BUDGET_USD to "999", AgentConfig.ENV_MODEL to "BAD MODEL"))
        assertEquals(null, config.realExecutor)
    }

    @Test
    fun newErrorCodesAreOffByDefaultAndOnlyOneEnablesThem() {
        assertFalse(AgentConfig.fromEnv(realEnv()).realExecutor!!.newErrorCodes)
        assertFalse(AgentConfig.fromEnv(realEnv(AgentConfig.ENV_NEW_ERROR_CODES to "0")).realExecutor!!.newErrorCodes)
        assertTrue(AgentConfig.fromEnv(realEnv(AgentConfig.ENV_NEW_ERROR_CODES to "1")).realExecutor!!.newErrorCodes)
    }

    @Test
    fun newErrorCodesRejectsAnyOtherValueByNameOnly() {
        for (value in listOf("yes", "true", "2", "on", " 11 ")) {
            val e = assertFailsWith<ConfigException> { AgentConfig.fromEnv(realEnv(AgentConfig.ENV_NEW_ERROR_CODES to value)) }
            assertEquals("KIVRA_AGENT_NEW_ERROR_CODES must be 1 or 0", e.message, value)
        }
    }

    @Test
    fun newErrorCodesIsIgnoredWhenTheStubIsUsed() {
        assertEquals(null, AgentConfig.fromEnv(env(AgentConfig.ENV_NEW_ERROR_CODES to "yes")).realExecutor)
    }

    @Test
    fun monitorEventsIsOffByDefaultAndOnlyOneEnablesIt() {
        assertFalse(AgentConfig.fromEnv(realEnv()).realExecutor!!.monitorEvents)
        assertFalse(AgentConfig.fromEnv(realEnv(AgentConfig.ENV_MONITOR_EVENTS to "0")).realExecutor!!.monitorEvents)
        assertTrue(AgentConfig.fromEnv(realEnv(AgentConfig.ENV_MONITOR_EVENTS to "1")).realExecutor!!.monitorEvents)
    }

    @Test
    fun monitorEventsRejectsAnyOtherValueByNameOnly() {
        for (value in listOf("yes", "true", "2", "on", " 11 ")) {
            val e = assertFailsWith<ConfigException> { AgentConfig.fromEnv(realEnv(AgentConfig.ENV_MONITOR_EVENTS to value)) }
            assertEquals("KIVRA_AGENT_MONITOR_EVENTS must be 1 or 0", e.message, value)
        }
    }

    @Test
    fun monitorEventsIsIgnoredWhenTheStubIsUsed() {
        assertEquals(null, AgentConfig.fromEnv(env(AgentConfig.ENV_MONITOR_EVENTS to "yes")).realExecutor)
    }

    @Test
    fun debugKeepIsOffByDefaultAndOnlyOneEnablesIt() {
        assertFalse(AgentConfig.fromEnv(realEnv()).realExecutor!!.debugKeep)
        assertFalse(AgentConfig.fromEnv(realEnv(AttemptDebugKeep.ENV_DEBUG_KEEP to "0")).realExecutor!!.debugKeep)
        assertTrue(AgentConfig.fromEnv(realEnv(AttemptDebugKeep.ENV_DEBUG_KEEP to "1")).realExecutor!!.debugKeep)
    }

    @Test
    fun debugKeepRejectsAnyOtherValueByNameOnly() {
        for (value in listOf("yes", "true", "2", "on", " 11 ")) {
            val e = assertFailsWith<ConfigException> { AgentConfig.fromEnv(realEnv(AttemptDebugKeep.ENV_DEBUG_KEEP to value)) }
            assertEquals("KIVRA_AGENT_DEBUG_KEEP must be 1 or 0", e.message, value)
        }
    }

    @Test
    fun debugKeepIsIgnoredWhenTheStubIsUsed() {
        // Read only for KIVRA_AGENT_EXECUTOR=real, so even an invalid value does not stop the stub.
        assertEquals(null, AgentConfig.fromEnv(env(AttemptDebugKeep.ENV_DEBUG_KEEP to "yes")).realExecutor)
    }

    @Test
    fun realExecutorRequiresItsSettings() {
        val base = arrayOf(
            AgentConfig.ENV_EXECUTOR to "real",
            AgentConfig.ENV_DOCKER_BIN to "/usr/bin/docker",
            AgentConfig.ENV_DOCKER_NETWORK to "kivra-agent-internal",
            AgentConfig.ENV_DOCKER_IMAGE to "kivra-agent-runtime:local",
            AgentConfig.ENV_DOCKER_PROXY_URL to "http://kivra-agent-proxy:8080",
            AgentConfig.ENV_GIT_BIN to "/usr/bin/git",
            AgentConfig.ENV_REPO to "kigawa-net/kivra",
        )
        assertEquals("KIVRA_AGENT_DOCKER_IMAGE is required", rejected(*base.map { if (it.first == AgentConfig.ENV_DOCKER_IMAGE) it.first to null else it }.toTypedArray()).message)
        assertEquals("KIVRA_AGENT_DOCKER_PROXY_URL must be http://host:port", rejected(*base.map { if (it.first == AgentConfig.ENV_DOCKER_PROXY_URL) it.first to "https://proxy.example" else it }.toTypedArray()).message)
        assertEquals("KIVRA_AGENT_REPO must be owner/repo", rejected(*base.map { if (it.first == AgentConfig.ENV_REPO) it.first to "kivra" else it }.toTypedArray()).message)
        assertEquals("KIVRA_AGENT_DOCKER_BIN must be an absolute path", rejected(*base.map { if (it.first == AgentConfig.ENV_DOCKER_BIN) it.first to "docker" else it }.toTypedArray()).message)
    }
}
