package pl.beepoo.ztmwidget

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStatusCheckerTest {
    @Test
    fun disabledStatusBlocksEveryVersion() {
        val gate = AppStatusChecker.evaluate(
            JSONObject("""{"disabled":true,"minVersionCode":0,"message":"Przerwa techniczna"}"""),
            13L
        )

        assertTrue(gate is AppGate.Blocked)
        assertEquals("Przerwa techniczna", (gate as AppGate.Blocked).message)
    }

    @Test
    fun versionBelowMinimumIsBlocked() {
        val gate = AppStatusChecker.evaluate(
            JSONObject("""{"disabled":false,"minVersionCode":14,"message":"Pobierz aktualizację"}"""),
            13L
        )

        assertTrue(gate is AppGate.Blocked)
        assertEquals("Pobierz aktualizację", (gate as AppGate.Blocked).message)
    }

    @Test
    fun currentVersionAtMinimumIsAllowed() {
        val gate = AppStatusChecker.evaluate(
            JSONObject("""{"disabled":false,"minVersionCode":13}"""),
            13L
        )

        assertEquals(AppGate.Allowed, gate)
    }
}
