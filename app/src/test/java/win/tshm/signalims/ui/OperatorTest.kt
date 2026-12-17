package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test

class OperatorTest {
    @Test fun carrierIsPresentationOnly() {
        val carrier = "MegaFon VoWifi"
        val operator = identifyOperator(carrier, "250", "ru")
        val sim = SimSummary(1, 1, carrier, true, emptyMap(), operator = operator)
        assertEquals("МегаФон", sim.name)
        assertEquals(carrier, sim.carrier)
        assertEquals(operator, identifyOperator("МЕГАФОН Wi-Fi Calling", "250", null))
        assertEquals("Т2", identifyOperator("Tele2 RU", null, "RU")?.russian)
        assertEquals("Т-Мобайл", identifyOperator("Tinkoff Mobile", "250", "ru")?.russian)
        assertEquals("СберМобайл", identifyOperator("SberMobile VoLTE", "250", "ru")?.russian)
    }

    @Test fun foreignAndUnrecognizedCarriersKeepTheirOwnIdentity() {
        assertNull(identifyOperator("MTS", "257", "ru"))
        assertNull(identifyOperator("T-Mobile", "310", "us"))
        assertNull(identifyOperator("Tele2", null, "kz"))
        assertNull(identifyOperator("MegaFon", null, null))
        assertNull(identifyOperator("Other MTS", "250", "ru"))
        assertNull(identifyOperator("", "250", "ru"))
    }
}
