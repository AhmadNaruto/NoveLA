package my.noveldokusha.webview.challenge

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * UI-safe representation of a GeckoView [org.mozilla.geckoview.GeckoSession.PromptDelegate] request.
 *
 * Every request wraps its completion callback in an atomic once-guard so the underlying
 * `GeckoResult<PromptResponse>` is never completed twice and is always safely dismissed if
 * the Activity/session is torn down.
 */
sealed interface ChallengePromptRequest {
    val id: String
    val title: String
    val message: String

    fun dismiss()

    class Alert(
        override val id: String = UUID.randomUUID().toString(),
        override val title: String,
        override val message: String,
        private val onDismiss: () -> Unit,
    ) : ChallengePromptRequest {
        private val completed = AtomicBoolean(false)

        override fun dismiss() {
            if (completed.compareAndSet(false, true)) {
                onDismiss()
            }
        }
    }

    class Confirm(
        override val id: String = UUID.randomUUID().toString(),
        override val title: String,
        override val message: String,
        val positiveLabel: String = "OK",
        val negativeLabel: String = "Batal",
        private val onConfirm: (Boolean) -> Unit,
        private val onDismiss: () -> Unit,
    ) : ChallengePromptRequest {
        private val completed = AtomicBoolean(false)

        fun confirm(accepted: Boolean) {
            if (completed.compareAndSet(false, true)) {
                onConfirm(accepted)
            }
        }

        override fun dismiss() {
            if (completed.compareAndSet(false, true)) {
                onDismiss()
            }
        }
    }

    class TextInput(
        override val id: String = UUID.randomUUID().toString(),
        override val title: String,
        override val message: String,
        val defaultValue: String = "",
        private val onConfirm: (String) -> Unit,
        private val onDismiss: () -> Unit,
    ) : ChallengePromptRequest {
        private val completed = AtomicBoolean(false)

        fun confirm(value: String) {
            if (completed.compareAndSet(false, true)) {
                onConfirm(value)
            }
        }

        override fun dismiss() {
            if (completed.compareAndSet(false, true)) {
                onDismiss()
            }
        }
    }

    class Auth(
        override val id: String = UUID.randomUUID().toString(),
        override val title: String,
        override val message: String,
        val onlyPassword: Boolean = false,
        val initialUsername: String = "",
        private val onConfirm: (username: String, password: String) -> Unit,
        private val onDismiss: () -> Unit,
    ) : ChallengePromptRequest {
        private val completed = AtomicBoolean(false)

        fun confirm(username: String, password: String) {
            if (completed.compareAndSet(false, true)) {
                onConfirm(username, password)
            }
        }

        override fun dismiss() {
            if (completed.compareAndSet(false, true)) {
                onDismiss()
            }
        }
    }

    data class ChoiceOption(
        val id: String,
        val label: String,
        val disabled: Boolean,
        val selected: Boolean,
    )

    class Choice(
        override val id: String = UUID.randomUUID().toString(),
        override val title: String,
        override val message: String,
        val multiple: Boolean,
        val options: List<ChoiceOption>,
        private val onConfirm: (List<String>) -> Unit,
        private val onDismiss: () -> Unit,
    ) : ChallengePromptRequest {
        private val completed = AtomicBoolean(false)

        fun confirm(selectedIds: List<String>) {
            if (completed.compareAndSet(false, true)) {
                onConfirm(selectedIds)
            }
        }

        override fun dismiss() {
            if (completed.compareAndSet(false, true)) {
                onDismiss()
            }
        }
    }
}
