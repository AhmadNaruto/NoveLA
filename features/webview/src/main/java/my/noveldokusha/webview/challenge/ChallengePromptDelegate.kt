package my.noveldokusha.webview.challenge

import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import timber.log.Timber

/**
 * Integrates [GeckoSession.PromptDelegate] with [ChallengeStateMachine] / [InterventionUi].
 *
 * Important GeckoView behavior:
 * - Turnstile and Cloudflare managed challenges typically render inside an iframe/DOM element
 *   and do NOT trigger native `PromptDelegate` dialogs. Therefore prompt handling complements
 *   (and never replaces) URL/title/progress/DOM challenge detection.
 * - Unsolicited popups (`onPopupPrompt`) in hidden mode are denied safely so background sessions
 *   never spawn hidden windows.
 * - Every `GeckoResult<PromptResponse>` returned by this delegate MUST be completed even if the
 *   Activity is destroyed or the user cancels, otherwise Gecko's content thread remains blocked
 *   waiting for the prompt response.
 */
class ChallengePromptDelegate(
    private val isSessionHidden: () -> Boolean,
    private val onPromptRequested: (ChallengePromptRequest) -> Unit,
    private val onPromptFinished: (String) -> Unit,
) : GeckoSession.PromptDelegate {

    @Volatile
    private var activePrompt: ChallengePromptRequest? = null

    fun dismissActivePrompt() {
        activePrompt?.let { pending ->
            activePrompt = null
            pending.dismiss()
            onPromptFinished(pending.id)
        }
    }

    private fun dispatchPrompt(request: ChallengePromptRequest) {
        // Dismiss any stale prompt before showing a new one so GeckoResult never leaks.
        dismissActivePrompt()
        activePrompt = request
        onPromptRequested(request)
    }

    private fun markFinished(id: String) {
        if (activePrompt?.id == id) {
            activePrompt = null
        }
        onPromptFinished(id)
    }

    override fun onAlertPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.AlertPrompt,
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        var requestId = ""
        val request = ChallengePromptRequest.Alert(
            title = prompt.title.orEmpty().ifBlank { "Peringatan Halaman" },
            message = prompt.message.orEmpty(),
            onDismiss = {
                result.complete(prompt.dismiss())
                markFinished(requestId)
            },
        )
        requestId = request.id
        dispatchPrompt(request)
        return result
    }

    override fun onButtonPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.ButtonPrompt,
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        var requestId = ""
        val request = ChallengePromptRequest.Confirm(
            title = prompt.title.orEmpty().ifBlank { "Konfirmasi" },
            message = prompt.message.orEmpty(),
            onConfirm = { accepted ->
                val type = if (accepted) {
                    GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE
                } else {
                    GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE
                }
                result.complete(prompt.confirm(type))
                markFinished(requestId)
            },
            onDismiss = {
                result.complete(prompt.dismiss())
                markFinished(requestId)
            },
        )
        requestId = request.id
        dispatchPrompt(request)
        return result
    }

    override fun onTextPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.TextPrompt,
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        var requestId = ""
        val request = ChallengePromptRequest.TextInput(
            title = prompt.title.orEmpty().ifBlank { "Input Diperlukan" },
            message = prompt.message.orEmpty(),
            defaultValue = prompt.defaultValue.orEmpty(),
            onConfirm = { value ->
                result.complete(prompt.confirm(value))
                markFinished(requestId)
            },
            onDismiss = {
                result.complete(prompt.dismiss())
                markFinished(requestId)
            },
        )
        requestId = request.id
        dispatchPrompt(request)
        return result
    }

    override fun onAuthPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.AuthPrompt,
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        val onlyPassword = (
            prompt.authOptions.flags and
                GeckoSession.PromptDelegate.AuthPrompt.AuthOptions.Flags.ONLY_PASSWORD
            ) != 0
        var requestId = ""
        val request = ChallengePromptRequest.Auth(
            title = prompt.title.orEmpty().ifBlank { "Autentikasi Diperlukan" },
            message = prompt.message.orEmpty(),
            onlyPassword = onlyPassword,
            initialUsername = prompt.authOptions.username.orEmpty(),
            // Security: credentials are passed directly to GeckoView and never logged.
            onConfirm = { username, password ->
                val response = if (onlyPassword) {
                    prompt.confirm(password)
                } else {
                    prompt.confirm(username, password)
                }
                result.complete(response)
                markFinished(requestId)
            },
            onDismiss = {
                result.complete(prompt.dismiss())
                markFinished(requestId)
            },
        )
        requestId = request.id
        dispatchPrompt(request)
        return result
    }

    override fun onChoicePrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.ChoicePrompt,
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        val rawChoices = prompt.choices.orEmpty()
        val options = rawChoices.map { choice ->
            ChallengePromptRequest.ChoiceOption(
                id = choice.id,
                label = choice.label,
                disabled = choice.disabled,
                selected = choice.selected,
            )
        }
        val byId = rawChoices.associateBy { it.id }
        val isMultiple = prompt.type == GeckoSession.PromptDelegate.ChoicePrompt.Type.MULTIPLE
        var requestId = ""

        val request = ChallengePromptRequest.Choice(
            title = prompt.title.orEmpty().ifBlank { "Pilih Opsi" },
            message = prompt.message.orEmpty(),
            multiple = isMultiple,
            options = options,
            onConfirm = { selectedIds ->
                val selected = selectedIds.mapNotNull { byId[it] }
                val response = when {
                    selected.isEmpty() -> prompt.dismiss()
                    isMultiple -> prompt.confirm(selected.toTypedArray())
                    else -> prompt.confirm(selected.first())
                }
                result.complete(response)
                markFinished(requestId)
            },
            onDismiss = {
                result.complete(prompt.dismiss())
                markFinished(requestId)
            },
        )
        requestId = request.id
        dispatchPrompt(request)
        return result
    }

    override fun onPopupPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.PopupPrompt,
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        val targetRedacted = ChallengeHeuristics.redactUrlForLog(prompt.targetUri)
        if (isSessionHidden()) {
            Timber.d("ChallengePromptDelegate: denying popup while hidden target=%s", targetRedacted)
            return GeckoResult.fromValue(prompt.confirm(AllowOrDeny.DENY))
        }
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        var requestId = ""
        val request = ChallengePromptRequest.Confirm(
            title = "Pop-up Diblokir",
            message = "Halaman ingin membuka jendela baru ($targetRedacted).",
            positiveLabel = "Buka di Sini",
            negativeLabel = "Tolak",
            onConfirm = { accepted ->
                if (accepted && ChallengeHeuristics.isAllowedWebUrl(prompt.targetUri)) {
                    prompt.targetUri?.let { session.loadUri(it) }
                }
                result.complete(prompt.confirm(AllowOrDeny.DENY))
                markFinished(requestId)
            },
            onDismiss = {
                result.complete(prompt.confirm(AllowOrDeny.DENY))
                markFinished(requestId)
            },
        )
        requestId = request.id
        dispatchPrompt(request)
        return result
    }

    override fun onBeforeUnloadPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.BeforeUnloadPrompt,
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        if (isSessionHidden()) {
            return GeckoResult.fromValue(prompt.confirm(AllowOrDeny.ALLOW))
        }
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        var requestId = ""
        val request = ChallengePromptRequest.Confirm(
            title = "Tinggalkan Halaman?",
            message = "Perubahan yang belum disimpan mungkin akan hilang.",
            positiveLabel = "Tinggalkan",
            negativeLabel = "Tetap",
            onConfirm = { accepted ->
                result.complete(
                    prompt.confirm(if (accepted) AllowOrDeny.ALLOW else AllowOrDeny.DENY),
                )
                markFinished(requestId)
            },
            onDismiss = {
                result.complete(prompt.confirm(AllowOrDeny.DENY))
                markFinished(requestId)
            },
        )
        requestId = request.id
        dispatchPrompt(request)
        return result
    }

    override fun onRepostConfirmPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.RepostConfirmPrompt,
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        if (isSessionHidden()) {
            return GeckoResult.fromValue(prompt.confirm(AllowOrDeny.DENY))
        }
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        var requestId = ""
        val request = ChallengePromptRequest.Confirm(
            title = "Kirim Ulang Data Formulir?",
            message = "Memuat ulang halaman akan mengirim ulang data formulir sebelumnya.",
            positiveLabel = "Kirim Ulang",
            negativeLabel = "Batal",
            onConfirm = { accepted ->
                result.complete(
                    prompt.confirm(if (accepted) AllowOrDeny.ALLOW else AllowOrDeny.DENY),
                )
                markFinished(requestId)
            },
            onDismiss = {
                result.complete(prompt.confirm(AllowOrDeny.DENY))
                markFinished(requestId)
            },
        )
        requestId = request.id
        dispatchPrompt(request)
        return result
    }
}
