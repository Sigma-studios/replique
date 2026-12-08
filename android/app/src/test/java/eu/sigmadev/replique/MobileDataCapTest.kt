package eu.sigmadev.replique

import eu.sigmadev.replique.backup.DailyTime
import eu.sigmadev.replique.backup.MobileDataCap
import eu.sigmadev.replique.proto.Conditions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class MobileDataCapTest {
    @Test
    fun countsOnlyWhatIsSentOnMobileData() {
        var metered = false
        val cap = MobileDataCap(1_000, isMetered = { metered })
        assertFalse(cap.reached(0))
        assertFalse(cap.reached(5_000)) // on Wi-Fi: not counted
        metered = true
        assertFalse(cap.reached(5_600))
        assertEquals(600, cap.sentOnMobile)
        assertTrue(cap.reached(6_000))
    }

    @Test
    fun theLimitOnlyAppliesWhenMobileDataIsAllowed() {
        assertEquals(1_000_000_000L, Conditions(unmeteredOnly = false, mobileDataLimitMb = 1000).mobileDataLimitBytes)
        assertNull(Conditions(unmeteredOnly = true, mobileDataLimitMb = 1000).mobileDataLimitBytes)
        assertNull(Conditions(unmeteredOnly = false, mobileDataLimitMb = null).mobileDataLimitBytes)
    }

    @Test
    fun aLateRunBooksTheNextNightAtItsTime() {
        // The run of 7 December that waited for Wi-Fi until 12:58: the next
        // one is the following night at 04:00, not 24 hours later.
        val zone = ZoneId.of("Europe/Paris")
        val late = ZonedDateTime.of(2026, 12, 7, 12, 58, 41, 0, zone)
        val next = late.plus(DailyTime.delayUntil(LocalTime.of(4, 0), late))
        assertEquals(ZonedDateTime.of(2026, 12, 8, 4, 0, 0, 0, zone), next)
        // A run on time books tomorrow's, not itself again.
        val onTime = ZonedDateTime.of(2026, 12, 8, 4, 0, 20, 0, zone)
        assertEquals(Duration.ofHours(24).minusSeconds(20), DailyTime.delayUntil(LocalTime.of(4, 0), onTime))
    }
}
