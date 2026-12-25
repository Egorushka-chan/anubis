package sgnv.anubis.app.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import sgnv.anubis.app.vpn.chooseVpn
import sgnv.anubis.app.vpn.verifiedOwner

class VpnSelectionTest {
    @Test fun preferDefaultAndRejectAmbiguity() {
        for (handles in listOf(listOf(1L, 2L), listOf(2L, 1L))) {
            assertEquals(2L, chooseVpn(handles, 2L, true)?.handle)
            assertNull(chooseVpn(handles, 3L, false))
        }
        assertNull(chooseVpn(listOf(1L), null, true))
        assertEquals(1L, chooseVpn(listOf(1L), null, false)?.handle)
        assertEquals(false, chooseVpn(emptyList(), null, false)?.active)
    }

    @Test fun stopRequiresSameNetworkAndKnownOwner() = runBlocking {
        assertEquals("B", verifiedOwner(2L, { if (it == 2L) "B" else "A" }) { 2L })
        assertNull(verifiedOwner(2L, { "B" }) { 1L })
        assertNull(verifiedOwner(2L, { "B" }) { null })
        assertNull(verifiedOwner(2L, { null }) { 2L })
    }
}
