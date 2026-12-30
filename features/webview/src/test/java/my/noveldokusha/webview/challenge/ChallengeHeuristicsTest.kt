package my.noveldokusha.webview.challenge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChallengeHeuristicsTest {

    @Test
    fun `isAllowedWebUrl permits http and https only`() {
        assertTrue(ChallengeHeuristics.isAllowedWebUrl("https://example.com/path?a=1"))
        assertTrue(ChallengeHeuristics.isAllowedWebUrl("http://localhost:8080/test"))
        assertFalse(ChallengeHeuristics.isAllowedWebUrl(null))
        assertFalse(ChallengeHeuristics.isAllowedWebUrl(""))
        assertFalse(ChallengeHeuristics.isAllowedWebUrl("javascript:alert(1)"))
        assertFalse(ChallengeHeuristics.isAllowedWebUrl("file:///etc/passwd"))
        assertFalse(ChallengeHeuristics.isAllowedWebUrl("data:text/html,<script>alert(1)</script>"))
        assertFalse(ChallengeHeuristics.isAllowedWebUrl("intent://scan/#Intent;end"))
    }

    @Test
    fun `redactUrlForLog strips query parameters and fragments`() {
        val redacted = ChallengeHeuristics.redactUrlForLog(
            "https://example.com/login?token=supersecret&__cf_chl_tk=abc#frag",
        )
        assertEquals("https://example.com/login", redacted)
        assertFalse(redacted.contains("supersecret"))
        assertFalse(redacted.contains("__cf_chl_tk"))
    }

    @Test
    fun `challenge markers detect cloudflare urls, titles, and ip blocks`() {
        assertTrue(ChallengeHeuristics.matchesChallengeUrl("https://site.com/cdn-cgi/challenge-platform/h/g"))
        assertTrue(ChallengeHeuristics.matchesChallengeUrl("https://site.com/?__cf_chl_rt_tk=xyz"))
        assertFalse(ChallengeHeuristics.matchesChallengeUrl("https://site.com/novels/page-1"))

        assertTrue(ChallengeHeuristics.matchesChallengeTitle("Just a moment..."))
        assertTrue(ChallengeHeuristics.matchesChallengeTitle("Attention Required! | Cloudflare"))
        assertFalse(ChallengeHeuristics.matchesChallengeTitle("Chapter 42 - Novel"))

        assertTrue(ChallengeHeuristics.matchesIpBlockedUrl("https://site.com/cdn-cgi/error/1020"))
        assertFalse(ChallengeHeuristics.matchesIpBlockedUrl("https://site.com/home"))
    }
}
