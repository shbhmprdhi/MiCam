package com.example

import com.example.core.data.BootGate
import com.example.core.data.datastore.FastBootCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootGateAndWaterfallTest {

    @Test
    fun bootGateOpensIdempotentlyWithFirstReason() {
        BootGate.resetForColdStart()
        assertFalse(BootGate.isOpen)
        assertTrue(BootGate.open("dual_360p_ready"))
        assertTrue(BootGate.isOpen)
        assertEquals("dual_360p_ready", BootGate.openReason)
        assertFalse(BootGate.open("timeout_3s"))
        assertEquals("dual_360p_ready", BootGate.openReason)
    }

    @Test
    fun isolationAuditCountsLeaksOnlyWhileClosed() {
        BootGate.resetForColdStart()
        BootGate.auditRoomOpen("TestCaller")
        BootGate.auditTelegramCall("TestCaller")
        BootGate.auditMediaPipeLoad("TestCaller")
        BootGate.auditGeminiLoad("TestCaller")
        BootGate.auditWorkMgrInit("TestCaller")
        BootGate.auditRdtCall("TestCaller")

        val duringPhase0 = BootGate.auditSnapshot()
        assertEquals(6, duringPhase0.totalViolations)
        assertEquals(1, duringPhase0.roomOpens)
        assertEquals(1, duringPhase0.tgCalls)

        BootGate.open("timeout_3s")
        BootGate.auditRoomOpen("AfterOpen")
        assertEquals(1, BootGate.auditSnapshot().roomOpens)
    }

    @Test
    fun widgetTitleCaseStripsCityPrefix() {
        assertEquals("Ground Floor", FastBootCache.toWidgetTitleCase("CityA | Ground Floor"))
        assertEquals("Ground Floor", FastBootCache.toWidgetTitleCase("GroundFloor"))
        assertEquals("Main Floor", FastBootCache.toWidgetTitleCase("CityA - MainFloor"))
        assertEquals("Main", FastBootCache.shortLabel("CityA | Main Floor"))
        assertEquals("Ground", FastBootCache.shortLabel("GroundFloor"))
    }
}
