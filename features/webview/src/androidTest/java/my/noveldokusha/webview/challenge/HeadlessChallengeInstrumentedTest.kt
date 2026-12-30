package my.noveldokusha.webview.challenge

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented UI tests for [InterventionUiChrome] and [ChallengePromptDialog].
 *
 * Full end-to-end GeckoView network scenarios against a live Cloudflare Turnstile page
 * are documented in `features/webview/README.md` because live Turnstile widgets require
 * real network access and human interaction.
 */
@RunWith(AndroidJUnit4::class)
class HeadlessChallengeInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun interventionChrome_displaysTitleAndHandlesCancelAndRetry() {
        var cancelled = false
        var retried = false
        val snapshot = ChallengeSessionSnapshot(
            state = ChallengeState.USER_INTERVENTION_REQUIRED,
            targetUrl = "https://example.com/novel",
            currentUrl = "https://example.com/cdn-cgi/challenge-platform",
            isLoading = false,
            detectionReason = ChallengeDetectionReason.URL_PATTERN,
        )

        composeRule.setContent {
            InterventionUiChrome(
                snapshot = snapshot,
                onCancel = { cancelled = true },
                onRetry = { retried = true },
            )
        }

        composeRule.onNodeWithText("Selesaikan verifikasi keamanan").assertIsDisplayed()
        composeRule.onNodeWithText("example.com").assertIsDisplayed()

        composeRule.onNodeWithText("Retry").performClick()
        assertTrue(retried)

        composeRule.onNodeWithText("Cancel").performClick()
        assertTrue(cancelled)
    }

    @Test
    fun promptDialog_confirmInvokesCallback() {
        var accepted = false
        val prompt = ChallengePromptRequest.Confirm(
            title = "Konfirmasi",
            message = "Lanjutkan aksi?",
            positiveLabel = "Ya",
            negativeLabel = "Tidak",
            onConfirm = { accepted = it },
            onDismiss = {},
        )

        composeRule.setContent {
            ChallengePromptDialog(prompt = prompt)
        }

        composeRule.onNodeWithText("Konfirmasi").assertIsDisplayed()
        composeRule.onNodeWithText("Ya").performClick()
        assertTrue(accepted)
    }
}
