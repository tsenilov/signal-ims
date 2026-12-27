package win.tshm.signalims.control

import java.net.InetAddress
import org.junit.Test
import org.junit.Assert.*
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.flowOf

class LocalDiscoveryTest {
    private val current = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
    private val other = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2))
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val loopback6 = InetAddress.getByAddress(ByteArray(16).apply { this[15] = 1 })
    private val pairing = ServiceId(AdbService.PAIRING, "same", 1L)
    private val connect = ServiceId(AdbService.CONNECT, "same", 1L)
    private val services = Announcements<String>()

    @Test
    fun acceptsOnlyLoopbackOrCurrentlyAssignedAddresses() {
        val addresses = mutableSetOf(current)
        fun check(vararg hosts: InetAddress) = localPort(30001, hosts.toList(), addresses::contains)
        assertEquals(30001, check(loopback, loopback6))
        assertEquals(30001, check(current))
        assertNull(check())
        assertNull(check(other))
        assertNull(check(current, other))
        assertNull(check(loopback, other))
        addresses.clear()
        assertNull(check(current))
    }

    @Test
    fun rejectsInvalidPortsWildcardsAndMulticast() {
        for (port in listOf(-1, 0, 65536)) {
            assertNull(localPort(port, listOf(loopback)) { true })
        }
        val multicast = InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 1))
        for (address in listOf(InetAddress.getByAddress(ByteArray(4)), InetAddress.getByAddress(ByteArray(16)), multicast)) {
            assertNull(localPort(30001, listOf(address)) { true })
        }
    }

    @Test
    fun preservesTheOtherServiceAndIgnoresUnrelatedLoss() {
        assertEquals(Ports(), services.ports())
        services.found(pairing, "p")
        services.found(connect, "c")
        assertEquals("p", services.next()?.info)
        services.resolved(checkNotNull(services.next())) { 30001 }
        assertEquals("c", services.next()?.info)
        services.resolved(checkNotNull(services.next())) { 30002 }
        services.lost(connect.copy(network = 2L))
        assertEquals(Ports(30001, 30002), services.ports())
        services.lost(pairing)
        assertEquals(Ports(connect = 30002), services.ports())
        services.lost(connect)
        assertEquals(Ports(), services.ports())
    }

    @Test
    fun ignoresLateResultsEvenWhenANameIsReused() {
        services.found(pairing, "old")
        val old = checkNotNull(services.next())
        services.lost(pairing)
        services.found(pairing, "new")
        services.resolved(old) { error("Stale callback") }
        assertEquals(Ports(), services.ports())
        services.resolved(checkNotNull(services.next())) { 30001 }
        assertEquals(Ports(pairing = 30001), services.ports())
        services.found(pairing, "changed")
        assertEquals(Ports(), services.ports())
        services.resolved(checkNotNull(services.next())) { null }
        assertNull(services.next())
        assertEquals(Ports(), services.ports())
    }

    @Test
    fun hidesConflictingPortsUntilOnlyOneRemains() {
        val second = connect.copy(name = "other")
        services.found(connect, "first")
        services.resolved(checkNotNull(services.next())) { 30001 }
        services.found(second, "second")
        services.resolved(checkNotNull(services.next())) { 30002 }
        assertEquals(Ports(), services.ports())
        services.lost(second)
        assertEquals(Ports(connect = 30001), services.ports())
    }

    @Test fun noPartialPortWhileAnotherPhoneIsBeingResolved() {
        val peer = connect.copy(name = "peer")
        services.found(pairing, "p")
        services.found(connect, "local")
        services.found(peer, "other")
        services.resolved(checkNotNull(services.next())) { 31000 }
        services.resolved(checkNotNull(services.next())) { 32000 }
        assertEquals(Ports(pairing = 31000), services.ports())
        services.resolved(checkNotNull(services.next())) { null }
        assertEquals(Ports(31000, 32000), services.ports())
        services.found(peer, "other")
        assertNull(services.ports().connect)
        services.lost(peer)
        assertEquals(Ports(31000, 32000), services.ports())
        services.found(pairing.copy(network = 2L), "second")
        assertEquals(Ports(connect = 32000), services.ports())
    }

    @Test fun discoveryCannotImmediatelyRetryTheSameBrokenEndpoint() {
        val tried = mutableListOf<Int>()
        assertThrows(IOException::class.java) {
            runBlocking {
                readSession(31000, { 31000 }) {
                    tried += it
                    throw java.net.ConnectException()
                }
            }
        }
        assertEquals(listOf(31000), tried)
    }

    @Test fun failedNeighbourDoesNotPreventLocalResolution() {
        services.found(connect.copy(name = "neighbour"), "unreachable")
        services.found(connect, "local")
        services.resolved(checkNotNull(services.next())) { null }
        val next = checkNotNull(services.next())
        assertEquals("local", next.info)
        services.resolved(next) { localPort(32100, listOf(current)) { it == current } }
        assertEquals(Ports(connect = 32100), services.ports())
    }

    @Test fun announcementsAreBoundedAndFreedOnLoss() {
        repeat(64) { services.found(connect.copy(name = it.toString()), "peer") }
        assertThrows(IOException::class.java) { services.found(connect, "overflow") }
        services.lost(connect.copy(name = "5"))
        services.found(connect, "new")
        assertEquals(Ports(), services.ports())
    }

    @Test fun oldAnnouncementDoesNotEndRecoveryBeforeReplacementArrives() = runBlocking {
        val tried = mutableListOf<Int>()
        val announcements = flowOf(Ports(connect = 31000), Ports(pairing = 31001),
            Ports(), Ports(connect = 32000), Ports(connect = 33000))
        val accepted = readSession(31000, { announcements.connectionPort(excluding = 31000) }) {
            tried += it
            if (it == 31000) throw java.net.ConnectException()
            false // e.g. an update began during rediscovery
        }
        assertFalse(accepted)
        assertEquals(listOf(31000, 32000), tried)
    }

    @Test fun onlyPairingOrTheFailedPortCannotStartAnotherRead() = runBlocking {
        val announcements = flowOf(Ports(pairing = 32000), Ports(connect = 31000), Ports())
        assertNull(announcements.connectionPort(excluding = 31000))
        assertEquals(31000, announcements.connectionPort())
    }

    @Test fun stalePortRediscoversOnceForReadOnlySession() = runBlocking {
        val tried = mutableListOf<Int>()
        readSession<Unit>(31000, { 32000 }) {
            tried += it
            if (it == 31000) throw java.net.ConnectException()
        }
        assertEquals(listOf(31000,32000), tried)
        readSession(31000, { error("unexpected search") }) { assertEquals(31000, it) }
    }

    @Test fun noRetryLoopOrRetryAfterCancellationOrControlRefusal() {
        for (error in listOf(CancellationException(), ControlError("stop"), java.net.ConnectException())) {
            var attempts = 0
            assertThrows(error.javaClass) {
                runBlocking { readSession(31000, { 32000 }) { attempts++; throw error } }
            }
            assertEquals(if (error is IOException) 2 else 1, attempts)
        }
    }

    @Test fun returnOfWifiHonoursExplicitDisconnectAndCurrentOperations() {
        val state = ControlState(knownPair = true)
        assertTrue(state.canResumeAccess(true))
        assertFalse(state.canResumeAccess(false))
        assertFalse(state.copy(knownPair = false).canResumeAccess(true))
        assertFalse(state.copy(searching = true).canResumeAccess(true))
        assertFalse(state.copy(busy = true).canResumeAccess(true))
        assertFalse(state.copy(watching = 3).canResumeAccess(true))
    }
}
