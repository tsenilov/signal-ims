package win.tshm.signalims.control

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOn

internal data class Ports(val pairing: Int? = null, val connect: Int? = null)

internal enum class AdbService(val type: String) {
    PAIRING("_adb-tls-pairing._tcp"),
    CONNECT("_adb-tls-connect._tcp")
}

internal data class ServiceId(val kind: AdbService, val name: String, val network: Long?)

internal fun localPort(port: Int, addresses: List<InetAddress>, assigned: (InetAddress) -> Boolean): Int? {
    if (port !in 1..65535 || addresses.isEmpty()) return null
    return port.takeIf {
        addresses.all { address ->
            !address.isAnyLocalAddress && !address.isMulticastAddress &&
                (address.isLoopbackAddress || assigned(address))
        }
    }
}

// Each announcement has its own identity, even when a service reuses a name.
internal class Announcements<T> {
    class Request<T>(val id: ServiceId, val info: T)

    private val pending = linkedMapOf<ServiceId, Request<T>>()
    private val local = mutableMapOf<ServiceId, Int>()

    fun found(id: ServiceId, info: T) {
        // Do not discard loss events or connect on an ambiguous partial view.
        if (id !in pending && id !in local && pending.size + local.size >= 64)
            throw IOException("Too many discovery results")
        local.remove(id)
        pending[id] = Request(id, info)
    }

    fun lost(id: ServiceId) {
        pending.remove(id)
        local.remove(id)
    }

    fun next() = pending.values.firstOrNull()

    fun resolved(request: Request<T>, lookup: () -> Int?) {
        if (pending[request.id] !== request) return
        pending.remove(request.id)
        lookup()?.let { local[request.id] = it }
    }

    fun ports(): Ports {
        // The first resolution is provisional while another advertisement
        // of the same kind is pending. Pairing and connection are independent.
        fun port(kind: AdbService): Int? {
            if (pending.keys.any { it.kind == kind }) return null
            var candidate: Int? = null
            for ((id, port) in local) {
                if (id.kind != kind) continue
                if (candidate != null && candidate != port) return null
                candidate = port
            }
            return candidate
        }
        return Ports(port(AdbService.PAIRING), port(AdbService.CONNECT))
    }
}

// Android may replay the old endpoint before replacing it after a Wi-Fi switch.
// Keep the original discovery deadline and ignore ambiguous or stale announcements.
internal suspend fun Flow<Ports>.connectionPort(excluding: Int? = null): Int? =
    firstOrNull { it.connect != null && it.connect != excluding }?.connect

internal class LocalDiscovery(context: Context) {
    private val app = context.applicationContext

    private sealed interface Event {
        class Found(val id: ServiceId, val info: NsdServiceInfo) : Event
        class Lost(val id: ServiceId) : Event
        class Result(val info: NsdServiceInfo?) : Event
    }

    @Suppress("DEPRECATION")
    fun observe(includePairing: Boolean = true): Flow<Ports> = flow {
        val nsd = checkNotNull(app.getSystemService(NsdManager::class.java))
        val events = Channel<Event>(64)
        val listeners = mutableListOf<NsdManager.DiscoveryListener>()
        val services = Announcements<NsdServiceInfo>()
        var active: Announcements.Request<NsdServiceInfo>? = null
        var resolver: NsdManager.ResolveListener? = null
        try {
            emit(Ports())
            for (kind in AdbService.entries) {
                if (!includePairing && kind == AdbService.PAIRING) continue
                val listener = discoveryListener(kind, events)
                nsd.discoverServices(kind.type, NsdManager.PROTOCOL_DNS_SD, listener)
                listeners += listener
            }
            // Older Android versions allow only one outstanding resolution per client.
            for (event in events) {
                when (event) {
                    is Event.Found -> services.found(event.id, event.info)
                    is Event.Lost -> services.lost(event.id)
                    is Event.Result -> {
                        val request = checkNotNull(active)
                        active = null
                        resolver = null
                        services.resolved(request) {
                            // A disappeared peer must not cancel resolution of this phone.
                            val info = event.info ?: return@resolved null
                            val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses
                                else listOfNotNull(info.host)
                            localPort(info.port, addresses) { NetworkInterface.getByInetAddress(it) != null }
                        }
                    }
                }
                emit(services.ports())
                if (active == null) {
                    val request = services.next() ?: continue
                    val listener = resolveListener(events)
                    nsd.resolveService(request.info, listener)
                    active = request
                    resolver = listener
                }
            }
        } finally {
            events.cancel()
            if (Build.VERSION.SDK_INT >= 34) {
                resolver?.let { listener -> cleanup { nsd.stopServiceResolution(listener) } }
            }
            listeners.forEach { listener -> cleanup { nsd.stopServiceDiscovery(listener) } }
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun cleanup(stop: () -> Unit) {
        try {
            stop()
        } catch (error: RuntimeException) {
            Log.w("LocalDiscovery", "NSD stop failed", error)
        }
    }

    private fun Channel<Event>.post(event: Event) {
        if (trySend(event).isFailure) close(IOException("Discovery backlog exceeded"))
    }

    private fun discoveryListener(kind: AdbService, events: Channel<Event>) =
        object : NsdManager.DiscoveryListener {
            private fun id(info: NsdServiceInfo) = ServiceId(
                kind, info.serviceName, if (Build.VERSION.SDK_INT >= 33) info.network?.networkHandle else null
            )

            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) {
                events.close(IOException("NSD discovery stopped for ${kind.type}"))
            }

            override fun onStartDiscoveryFailed(type: String, code: Int) {
                events.close(IOException("NSD start ${kind.type} failed ($code)"))
            }

            override fun onStopDiscoveryFailed(type: String, code: Int) {
                Log.w("LocalDiscovery", "NSD stop ${kind.type} failed ($code)")
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                events.post(Event.Found(id(info), info))
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                events.post(Event.Lost(id(info)))
            }
        }

    private fun resolveListener(events: Channel<Event>) = object : NsdManager.ResolveListener {
        override fun onServiceResolved(info: NsdServiceInfo) {
            events.post(Event.Result(info))
        }

        override fun onResolveFailed(info: NsdServiceInfo, code: Int) {
            events.post(Event.Result(null))
        }
    }
}
