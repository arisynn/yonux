package io.yonuxos.shell2000

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TermShellSecurityTest {

    @Test(expected = SecurityException::class)
    fun rejectsForeignCallerUid() {
        val service = TermShellBinderServiceImpl(
            expectedAppUid = 10250,
            callingUidProvider = { 10999 }, // foreign untrusted app
            myUidProvider = { 2000 },
            commandRunner = { "SHOULD_NOT_RUN" }
        )
        service.execCommand("id")
    }

    @Test
    fun permitsExpectedAppUid() {
        val service = TermShellBinderServiceImpl(
            expectedAppUid = 10250,
            callingUidProvider = { 10250 },
            myUidProvider = { 2000 },
            commandRunner = { "uid=2000(shell)" }
        )
        assertEquals(2000, service.getUid())
        assertEquals("uid=2000(shell)", service.execCommand("id"))
    }

    @Test
    fun watchdogAlwaysDisablesAdbWifiEvenOnException() {
        val toggles = mutableListOf<Boolean>()
        val rebootstrapper = WirelessAdbRebootstrapper(
            setAdbWifiEnabled = { toggles.add(it) },
            maxWindowMs = 5_000L
        )
        val ok = rebootstrapper.runWithWatchdog {
            throw RuntimeException("mDNS timeout simulated")
        }
        assertFalse(ok)
        assertEquals(listOf(true, false), toggles)
        assertTrue(!toggles.last())
    }
}
