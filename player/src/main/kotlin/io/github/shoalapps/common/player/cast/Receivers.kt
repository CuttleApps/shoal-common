package io.github.shoalapps.common.player.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetAddress

/** A TV, or a box on one, that can play what the phone sends. */
class Tv internal constructor(val name: String, val kind: Kind, internal val host: String, internal val port: Int, internal val records: Map<String, String>) {
    enum class Kind(val label: String) { GOOGLE_CAST("Google Cast"), AIRPLAY("AirPlay") }
    /** Stays the same when its address changes. */
    val id: String = "${kind.name}:${records["id"] ?: records["deviceid"] ?: name}"
    override fun equals(other: Any?) = other is Tv && other.id == id && other.host == host && other.port == port && other.name == name
    override fun hashCode() = id.hashCode()
}

/** Looks for TVs on the home network, for as long as it's asked to. Everything here is on the main thread. */
internal class Receivers(context: Context, private val found: (List<Tv>) -> Unit) {
    private val app = context.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())
    private val tvs = LinkedHashMap<String, Tv>()
    private val waiting = ArrayDeque<Pair<NsdServiceInfo, Tv.Kind>>()
    private var resolving = false
    private var stopped = false
    private val looks = listOf(look(Tv.Kind.GOOGLE_CAST), look(Tv.Kind.AIRPLAY))
    // Some phones throw away the answers TVs shout to everyone, unless told that somebody is listening.
    private val shouts = (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.createMulticastLock("casting")

    init {
        runCatching { shouts?.setReferenceCounted(false); shouts?.acquire() }
        listOf("_googlecast._tcp", "_airplay._tcp").forEachIndexed { i, type -> runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, looks[i]) } }
    }

    private fun look(kind: Tv.Kind) = object : NsdManager.DiscoveryListener {
        override fun onServiceFound(service: NsdServiceInfo) { main.post { waiting.addLast(service to kind); next() } }
        override fun onServiceLost(service: NsdServiceInfo) { main.post { if (tvs.remove("$kind${service.serviceName}") != null) tell() } }
        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStartDiscoveryFailed(type: String, error: Int) = Unit
        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
    }

    /** Older Androids only look up one address at a time. */
    @Suppress("DEPRECATION")
    private fun next() {
        if (resolving || stopped) return
        val (service, kind) = waiting.removeFirstOrNull() ?: return
        resolving = true
        fun done() { main.post { resolving = false; next() } }
        try {
            nsd.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, error: Int) = done()
                override fun onServiceResolved(info: NsdServiceInfo) {
                    main.post { tv(info, kind)?.let { tvs["$kind${service.serviceName}"] = it; tell() } }
                    done()
                }
            })
        } catch (_: RuntimeException) { done() }
    }

    @Suppress("DEPRECATION")
    private fun tv(info: NsdServiceInfo, kind: Tv.Kind): Tv? {
        val addresses: List<InetAddress> = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
        // The older kind of address where there's a choice: every TV can fetch from one.
        val host = (addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull())?.hostAddress ?: return null
        val records = info.attributes.orEmpty().entries.associate { (k, v) -> k.lowercase(java.util.Locale.ROOT) to v?.toString(Charsets.UTF_8).orEmpty() }
        val name = when (kind) {
            // Speakers have no picture.
            Tv.Kind.GOOGLE_CAST -> { if ((records["ca"]?.toLongOrNull() ?: 1L) and 1L == 0L) return null; records["fn"] ?: info.serviceName }
            Tv.Kind.AIRPLAY -> { AirPlayFeatures(records).run { if (!playsVideo || closedToOthers) return null }; info.serviceName }
        }
        return Tv(name, kind, host, info.port, records)
    }

    private fun tell() { if (!stopped) found(tvs.values.sortedBy { it.name.lowercase() }) }

    fun stop() {
        if (stopped) return
        stopped = true
        looks.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        runCatching { shouts?.release() }
    }
}
