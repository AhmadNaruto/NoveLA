package my.noveldokusha.webview.challenge

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChallengeStateMachineTest {

    private val testConfig = ChallengeSessionConfig(
        loadTimeoutMs = 10_000L,
        stalledProgressThresholdMs = 3_000L,
        userInterventionTimeoutMs = 30_000L,
        verifyingTimeoutMs = 5_000L,
        maxRetries = 2,
    )

    @Test
    fun `normal page completes headless without revealing UI`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machine = ChallengeStateMachine(config = testConfig, dispatcher = dispatcher)

        assertEquals(ChallengeState.IDLE, machine.snapshot.value.state)
        assertFalse(machine.snapshot.value.isViewVisible)

        machine.dispatch(ChallengeEvent.Start("https://example.com/novel/1"))
        assertEquals(ChallengeState.LOADING, machine.snapshot.value.state)
        assertFalse(machine.snapshot.value.isViewVisible)

        machine.dispatch(ChallengeEvent.PageStarted("https://example.com/novel/1"))
        machine.dispatch(ChallengeEvent.ProgressChanged(60))
        machine.dispatch(ChallengeEvent.TitleChanged("Chapter 1 - Example"))
        machine.dispatch(ChallengeEvent.ProgressChanged(100))
        machine.dispatch(ChallengeEvent.PageStopped(success = true))

        assertEquals(ChallengeState.SUCCESS, machine.snapshot.value.state)
        assertFalse(machine.snapshot.value.isViewVisible)
        machine.close()
    }

    @Test
    fun `challenge detected via url and title reveals UI then hides after verification`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machine = ChallengeStateMachine(config = testConfig, dispatcher = dispatcher)

        machine.dispatch(ChallengeEvent.Start("https://example.com/"))
        machine.dispatch(ChallengeEvent.PageStarted("https://example.com/cdn-cgi/challenge-platform/h/b"))
        machine.dispatch(ChallengeEvent.TitleChanged("Just a moment..."))
        machine.dispatch(ChallengeEvent.PageStopped(success = true))

        val interventionSnap = machine.snapshot.value
        assertEquals(ChallengeState.USER_INTERVENTION_REQUIRED, interventionSnap.state)
        assertTrue(interventionSnap.isViewVisible)
        assertEquals(ChallengeDetectionReason.URL_PATTERN, interventionSnap.detectionReason)

        // User completes Turnstile -> page transitions and cf_clearance cookie arrives
        machine.dispatch(ChallengeEvent.PageStarted("https://example.com/"))
        machine.dispatch(ChallengeEvent.TitleChanged("Example Home"))
        machine.dispatch(ChallengeEvent.PageStopped(success = true))
        machine.dispatch(ChallengeEvent.CookieUpdated(hasCfClearance = true))

        assertEquals(ChallengeState.VERIFYING, machine.snapshot.value.state)
        assertFalse(machine.snapshot.value.isViewVisible)

        machine.dispatch(ChallengeEvent.VerificationProbeResult(isClear = true))
        assertEquals(ChallengeState.SUCCESS, machine.snapshot.value.state)
        assertFalse(machine.snapshot.value.isViewVisible)
        machine.close()
    }

    @Test
    fun `dom turnstile marker triggers user intervention immediately`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machine = ChallengeStateMachine(config = testConfig, dispatcher = dispatcher)

        machine.dispatch(ChallengeEvent.Start("https://example.com/"))
        machine.dispatch(ChallengeEvent.PageStarted("https://example.com/"))
        machine.dispatch(
            ChallengeEvent.DomMarkersObserved(
                detected = true,
                markers = setOf("turnstile_iframe", "cf_turnstile_widget"),
            ),
        )

        val snap = machine.snapshot.value
        assertEquals(ChallengeState.USER_INTERVENTION_REQUIRED, snap.state)
        assertTrue(snap.isViewVisible)
        assertEquals(ChallengeDetectionReason.DOM_TURNSTILE_MARKER, snap.detectionReason)
        machine.close()
    }

    @Test
    fun `stalled progress on challenge page promotes to user intervention`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machine = ChallengeStateMachine(config = testConfig, dispatcher = dispatcher)

        machine.dispatch(ChallengeEvent.Start("https://example.com/"))
        machine.dispatch(ChallengeEvent.TitleChanged("Just a moment..."))
        machine.dispatch(ChallengeEvent.ProgressChanged(35))
        runCurrent()

        advanceTimeBy(3_100L)
        runCurrent()

        val snap = machine.snapshot.value
        assertEquals(ChallengeState.USER_INTERVENTION_REQUIRED, snap.state)
        assertTrue(snap.isViewVisible)
        machine.close()
    }

    @Test
    fun `user cancel transitions to CANCELLED and never auto retries`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var reloadCount = 0
        val machine = ChallengeStateMachine(
            config = testConfig,
            dispatcher = dispatcher,
            onRequestReload = { reloadCount++ },
        )

        machine.dispatch(ChallengeEvent.Start("https://example.com/"))
        machine.dispatch(ChallengeEvent.ManualInterventionRequested())
        assertEquals(ChallengeState.USER_INTERVENTION_REQUIRED, machine.snapshot.value.state)

        machine.dispatch(ChallengeEvent.UserCancel)
        assertEquals(ChallengeState.CANCELLED, machine.snapshot.value.state)
        assertFalse(machine.snapshot.value.isViewVisible)

        // Advance past all timeouts; must remain CANCELLED with zero auto-reloads.
        advanceTimeBy(200_000L)
        runCurrent()
        machine.dispatch(ChallengeEvent.TitleChanged("Just a moment..."))
        assertEquals(ChallengeState.CANCELLED, machine.snapshot.value.state)
        assertEquals(0, reloadCount)
        machine.close()
    }

    @Test
    fun `expired or rejected clearance re-surfaces UI up to maxRetries then fails`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        machineWithRepeatedFailures(dispatcher)
    }

    private fun kotlinx.coroutines.test.TestScope.machineWithRepeatedFailures(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ) {
        val machine = ChallengeStateMachine(config = testConfig, dispatcher = dispatcher)
        machine.dispatch(ChallengeEvent.Start("https://example.com/"))
        machine.dispatch(ChallengeEvent.ManualInterventionRequested())

        // Attempt 1 fails verification -> re-prompts user (retryCount = 1)
        machine.dispatch(ChallengeEvent.CookieUpdated(hasCfClearance = true))
        machine.dispatch(ChallengeEvent.PageStopped(success = true))
        assertEquals(ChallengeState.VERIFYING, machine.snapshot.value.state)

        machine.dispatch(ChallengeEvent.VerificationProbeResult(isClear = false, reason = "Expired"))
        assertEquals(ChallengeState.USER_INTERVENTION_REQUIRED, machine.snapshot.value.state)
        assertEquals(1, machine.snapshot.value.retryCount)
        assertEquals(ChallengeDetectionReason.REPEAT_CHALLENGE, machine.snapshot.value.detectionReason)

        // Attempt 2 fails verification -> re-prompts user (retryCount = 2 == maxRetries)
        machine.dispatch(ChallengeEvent.CookieUpdated(hasCfClearance = true))
        assertEquals(ChallengeState.VERIFYING, machine.snapshot.value.state)
        machine.dispatch(ChallengeEvent.VerificationProbeResult(isClear = false, reason = "Expired"))
        assertEquals(ChallengeState.USER_INTERVENTION_REQUIRED, machine.snapshot.value.state)
        assertEquals(2, machine.snapshot.value.retryCount)

        // Attempt 3 fails verification -> maxRetries reached -> FAILED (no infinite loop)
        machine.dispatch(ChallengeEvent.CookieUpdated(hasCfClearance = true))
        assertEquals(ChallengeState.VERIFYING, machine.snapshot.value.state)
        machine.dispatch(ChallengeEvent.VerificationProbeResult(isClear = false, reason = "Still challenged"))
        assertEquals(ChallengeState.FAILED, machine.snapshot.value.state)
        assertFalse(machine.snapshot.value.isViewVisible)
        machine.close()
    }

    @Test
    fun `user retry increments retryCount and requests reload`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var reloadCalls = 0
        val machine = ChallengeStateMachine(
            config = testConfig,
            dispatcher = dispatcher,
            onRequestReload = { reloadCalls++ },
        )

        machine.dispatch(ChallengeEvent.Start("https://example.com/"))
        machine.dispatch(ChallengeEvent.ManualInterventionRequested())
        machine.dispatch(ChallengeEvent.UserRetry)

        assertEquals(ChallengeState.LOADING, machine.snapshot.value.state)
        assertEquals(1, machine.snapshot.value.retryCount)
        assertEquals(1, reloadCalls)
        machine.close()
    }

    @Test
    fun `unsafe url scheme fails immediately`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val machine = ChallengeStateMachine(config = testConfig, dispatcher = dispatcher)

        machine.dispatch(ChallengeEvent.Start("javascript:alert(1)"))
        assertEquals(ChallengeState.FAILED, machine.snapshot.value.state)
        assertFalse(machine.snapshot.value.isViewVisible)
        machine.close()
    }
}
