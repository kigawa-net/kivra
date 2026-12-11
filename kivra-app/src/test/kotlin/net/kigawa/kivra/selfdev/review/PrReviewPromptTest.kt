package net.kigawa.kivra.selfdev.review

import java.time.Duration
import net.kigawa.kivra.modelgateway.SecretScan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The review prompt wraps untrusted text in `<<<UNTRUSTED-<nonce>-BEGIN>>>`. The nonce must not look like a secret to the gateway's
 * [SecretScan]: a 32-character run of letters and digits crosses its high-entropy rule, and the whole review call is refused as
 * SECRET_DETECTED (the E2E of 2026-12-04/05 failed this way before the nonce was grouped).
 */
class PrReviewPromptTest {
    private val task = PrReviewTask("E2E: Forgejo 経由の自己開発スモーク（docs を 1 ファイル追加）", "docs/example.md を作成してください。")
    private val diff = """
        diff --git a/docs/example.md b/docs/example.md
        new file mode 100644
        --- /dev/null
        +++ b/docs/example.md
        @@ -0,0 +1,3 @@
        +# Example
        +
        +kivra created this file.
    """.trimIndent()

    @Test
    fun `the nonce never forms a long alphanumeric run`() {
        repeat(200) {
            val nonce = PrReviewPrompt.newNonce()
            // The SecretScan candidate rule is a 32+ run of [A-Za-z0-9_+/=-].
            assertFalse(Regex("[A-Za-z0-9_+/=-]{32,}").containsMatchIn("UNTRUSTED-$nonce-BEGIN"), "nonce=$nonce")
        }
    }

    @Test
    fun `the gateway's secret scan accepts the review request`() {
        repeat(50) {
            val request = PrReviewPrompt.request(
                number = 55,
                headSha = "facd0636493620f58bcc1d0b5ead2b7b43511403",
                model = "review-test-model",
                budgetScopes = listOf("default"),
                task = task,
                diff = diff,
                nonce = PrReviewPrompt.newNonce(),
                callTimeout = Duration.ofSeconds(30),
            )
            assertFalse(SecretScan().detects(request), "the review prompt must not be refused as a secret")
        }
    }

    @Test
    fun `a real secret is still detected`() {
        val request = PrReviewPrompt.request(
            number = 1,
            headSha = "0".repeat(40),
            model = "review-test-model",
            budgetScopes = listOf("default"),
            task = PrReviewTask("t", "token: sk-ant-api03-0123456789abcdefghij"),
            diff = diff,
            nonce = PrReviewPrompt.newNonce(),
            callTimeout = Duration.ofSeconds(30),
        )
        assertTrue(SecretScan().detects(request))
    }

    @Test
    fun `a path the gateway would refuse is redacted before the call`() {
        val path = "a/kivra-app/src/test/kotlin/net/kigawa/kivra/selfdev/review/Example2Test.kt"
        val risky = buildString {
            appendLine("diff --git $path b/$path")
            appendLine("--- $path")
            appendLine("+++ b/$path")
            appendLine("@@ -1 +1 @@")
            appendLine("-old")
            appendLine("+new")
        }
        assertTrue(SecretScan().detectsText(path), "the fixture path must be one the gateway refuses")
        val safe = PrReviewPrompt.safeDiff(risky)
        assertFalse(SecretScan().detectsText(safe), "the redacted diff must pass the same rule")
        assertTrue(safe.contains("+new"), "the review still sees the code lines")
        val request = PrReviewPrompt.request(
            number = 9,
            headSha = "a".repeat(40),
            model = "review-test-model",
            budgetScopes = listOf("default"),
            task = task,
            diff = risky,
            nonce = PrReviewPrompt.newNonce(),
            callTimeout = Duration.ofSeconds(30),
        )
        assertFalse(SecretScan().detects(request))
    }

    @Test
    fun `each attempt gets a new requestId so a retry is not refused as reused`() {
        fun request() = PrReviewPrompt.request(
            number = 60,
            headSha = "b".repeat(40),
            model = "review-test-model",
            budgetScopes = listOf("default"),
            task = task,
            diff = diff,
            nonce = PrReviewPrompt.newNonce(),
            callTimeout = Duration.ofSeconds(30),
        )
        val ids = List(5) { request().requestId }
        assertTrue(ids.all { it.startsWith("prreview-60-") }, "the head stays in the id")
        assertEquals(ids.size, ids.toSet().size, "every attempt has its own requestId")
    }
}
