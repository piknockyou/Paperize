package com.anthonyla.paperize.forkupdate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fork-build update gate: one stored timestamp and one stored skipped build number.
 * These cases pin the edges that are easy to get subtly wrong — a long absence must produce
 * exactly one check (never a catch-up burst), a skipped version must stay skipped while the
 * next higher build is offered, and a manual check must bypass the 48-hour throttle.
 */
class ForkUpdatePolicyTest {

    private val interval = ForkUpdatePolicy.CHECK_INTERVAL_MS
    private val now = 1_800_000_000_000L

    private fun release(versionCode: Int) = ForkUpdatePolicy.LatestForkRelease(
        versionName = "4.3.1",
        versionCode = versionCode,
        apkUrl = "https://example.invalid/paperize.apk",
        releaseName = "Paperize 4.3.1 (fork build)",
    )

    private fun decide(
        lastCheckMs: Long,
        skippedVersionCode: Int = 0,
        installedVersionCode: Int = 100,
        latest: ForkUpdatePolicy.LatestForkRelease? = release(200),
        force: Boolean = false,
        nowMs: Long = now,
    ) = ForkUpdatePolicy.decide(
        nowMs = nowMs,
        installedVersionCode = installedVersionCode,
        lastCheckMs = lastCheckMs,
        skippedVersionCode = skippedVersionCode,
        latest = latest,
        force = force,
    )

    @Test
    fun `a fork release tag parses into name and build number`() {
        assertEquals("4.3.1" to 610010850, ForkUpdatePolicy.parseForkTag("fork-v4.3.1-610010850"))
    }

    @Test
    fun `an upstream tag does not parse as a fork release`() {
        assertNull(ForkUpdatePolicy.parseForkTag("v4.3.1"))
    }

    @Test
    fun `a fresh install is due a check on first open`() {
        assertTrue(decide(lastCheckMs = 0L) is ForkUpdatePolicy.Decision.Offer)
    }

    @Test
    fun `inside 48 hours an automatic check is not due`() {
        assertEquals(
            ForkUpdatePolicy.Decision.NotDue,
            decide(lastCheckMs = now - interval + 1),
        )
    }

    @Test
    fun `at exactly 48 hours an automatic check is due`() {
        assertTrue(decide(lastCheckMs = now - interval) is ForkUpdatePolicy.Decision.Offer)
    }

    /** One comparison decides; a long absence can never queue multiple checks. */
    @Test
    fun `a long absence is still exactly one due check`() {
        assertTrue(decide(lastCheckMs = now - 40 * interval) is ForkUpdatePolicy.Decision.Offer)
    }

    @Test
    fun `a manual check bypasses the throttle`() {
        assertTrue(decide(lastCheckMs = now, force = true) is ForkUpdatePolicy.Decision.Offer)
    }

    @Test
    fun `an equal or lower build is up to date even when forced`() {
        assertEquals(
            ForkUpdatePolicy.Decision.UpToDate,
            decide(lastCheckMs = 0L, installedVersionCode = 200, force = true),
        )
        assertEquals(
            ForkUpdatePolicy.Decision.UpToDate,
            decide(lastCheckMs = 0L, installedVersionCode = 300, force = true),
        )
    }

    @Test
    fun `no fork release yet is up to date`() {
        assertEquals(
            ForkUpdatePolicy.Decision.UpToDate,
            decide(lastCheckMs = 0L, latest = null, force = true),
        )
    }

    @Test
    fun `the skipped build is flagged while a higher build is offered normally`() {
        val skipped = decide(lastCheckMs = 0L, skippedVersionCode = 200)
        assertTrue(skipped is ForkUpdatePolicy.Decision.Offer)
        assertEquals(true, (skipped as ForkUpdatePolicy.Decision.Offer).skippedByUser)

        val higher = decide(lastCheckMs = 0L, skippedVersionCode = 200, latest = release(201))
        assertTrue(higher is ForkUpdatePolicy.Decision.Offer)
        assertEquals(false, (higher as ForkUpdatePolicy.Decision.Offer).skippedByUser)
    }

    // --- stuck-build alarm ---------------------------------------------------------------------------

    @Test
    fun `version names compare numerically, not lexicographically`() {
        assertTrue(ForkUpdatePolicy.compareVersionNames("4.10.0", "4.9.9") > 0)
        assertEquals(0, ForkUpdatePolicy.compareVersionNames("v4.3.1", "4.3.1"))
        assertTrue(ForkUpdatePolicy.compareVersionNames("4.3.1", "4.3.2") < 0)
    }

    private fun upstream(versionName: String, publishedAtMs: Long) =
        ForkUpdatePolicy.UpstreamRelease(versionName = versionName, publishedAtMs = publishedAtMs)

    @Test
    fun `upstream newer than the fork for a full interval is stuck`() {
        assertTrue(
            ForkUpdatePolicy.isUpstreamStuck(
                nowMs = now,
                upstream = upstream("4.4.0", publishedAtMs = now - interval),
                forkLatestVersionName = "4.3.1",
                forkLatestPublishedAtMs = now - 2 * interval,
            ),
        )
    }

    @Test
    fun `inside the grace interval a missing fork build is not yet stuck`() {
        assertEquals(
            false,
            ForkUpdatePolicy.isUpstreamStuck(
                nowMs = now,
                upstream = upstream("4.4.0", publishedAtMs = now - interval + 1),
                forkLatestVersionName = "4.3.1",
                forkLatestPublishedAtMs = now - 2 * interval,
            ),
        )
    }

    @Test
    fun `a fork build of the upstream version clears the alarm`() {
        assertEquals(
            false,
            ForkUpdatePolicy.isUpstreamStuck(
                nowMs = now,
                upstream = upstream("4.4.0", publishedAtMs = now - 2 * interval),
                forkLatestVersionName = "4.4.0",
                forkLatestPublishedAtMs = now - interval,
            ),
        )
    }

    @Test
    fun `only the exact skipped upstream version suppresses the stuck reminder`() {
        assertEquals(true, ForkUpdatePolicy.isStuckVersionSkipped("4.4.0", "4.4.0"))
        assertEquals(false, ForkUpdatePolicy.isStuckVersionSkipped("4.4.1", "4.4.0"))
        assertEquals(false, ForkUpdatePolicy.isStuckVersionSkipped("4.4.0", null))
        assertEquals(false, ForkUpdatePolicy.isStuckVersionSkipped(null, "4.4.0"))
    }

    @Test
    fun `no upstream release or no fork release at all do not misfire`() {
        assertEquals(
            false,
            ForkUpdatePolicy.isUpstreamStuck(
                nowMs = now,
                upstream = null,
                forkLatestVersionName = null,
                forkLatestPublishedAtMs = 0L,
            ),
        )
        assertTrue(
            ForkUpdatePolicy.isUpstreamStuck(
                nowMs = now,
                upstream = upstream("4.4.0", publishedAtMs = now - 2 * interval),
                forkLatestVersionName = null,
                forkLatestPublishedAtMs = 0L,
            ),
        )
    }
}
