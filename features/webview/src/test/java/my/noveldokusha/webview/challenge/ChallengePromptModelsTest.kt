package my.noveldokusha.webview.challenge

import org.junit.Assert.assertEquals
import org.junit.Test

class ChallengePromptModelsTest {

    @Test
    fun `prompt completion callbacks execute at most once`() {
        var confirmCalls = 0
        var dismissCalls = 0
        val confirmPrompt = ChallengePromptRequest.Confirm(
            title = "Confirm",
            message = "Proceed?",
            onConfirm = { confirmCalls++ },
            onDismiss = { dismissCalls++ },
        )

        confirmPrompt.confirm(true)
        confirmPrompt.confirm(false)
        confirmPrompt.dismiss()

        assertEquals(1, confirmCalls)
        assertEquals(0, dismissCalls)

        var authCalls = 0
        val authPrompt = ChallengePromptRequest.Auth(
            title = "Auth",
            message = "Login",
            onConfirm = { _, _ -> authCalls++ },
            onDismiss = {},
        )
        authPrompt.confirm("user", "pass")
        authPrompt.confirm("user2", "pass2")
        assertEquals(1, authCalls)
    }
}
