package moe.matsuri.nb4a.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps named cellular APN networks alive by holding ConnectivityManager
 * network requests for the whole service lifetime, and exposes Android
 * network handle lookup for the per-protocol Android network binding
 * implemented in libcore (see dialer.android_bind.go).
 *
 * Supported names:
 *  - "default": the current underlying (VPN outer) default network.
 *  - "mms", "supl", "cbs", "dun", "ims", "ia", "enterprise", "xcap": the
 *    cellular network that carries that Android capability, as configured
 *    by the carrier (mms/supl/cbs/dun may share the default APN).
 *  - anything else: a raw APN name, matched against the cellular APN list;
 *    the framework brings the dedicated PDN up on demand if the carrier
 *    profile allows it.
 *
 * While a request is held, the framework does not tear the PDN down; the
 * current Network object is always returned fresh, so sockets bound at dial
 * time follow network switches automatically. A request the device cannot
 * satisfy (unknown capability, carrier-restricted APN) simply never yields
 * a network and binding falls back to default routing.
 */
object ApnNetworkKeeper {

    private const val RETRY_INTERVAL_MS = 30_000L

    private class Entry(val name: String) {
        @Volatile
        var network: Network? = null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                this@Entry.network = network
                Logs.i("APN network available: name=$name handle=${handleOf(network)}")
            }

            override fun onLost(network: Network) {
                if (this@Entry.network == network) {
                    this@Entry.network = null
                    Logs.i("APN network lost: name=$name")
                }
            }
        }
    }

    @Volatile
    private var started = false

    private val entries = ConcurrentHashMap<String, Entry>()

    /** names whose requestNetwork threw recently; retried after RETRY_INTERVAL_MS */
    private val failedUntil = ConcurrentHashMap<String, Long>()

    private fun capabilityOf(name: String): Int? = when (name) {
        "mms" -> NetworkCapabilities.NET_CAPABILITY_MMS
        "supl" -> NetworkCapabilities.NET_CAPABILITY_SUPL
        "cbs" -> NetworkCapabilities.NET_CAPABILITY_CBS
        "dun" -> NetworkCapabilities.NET_CAPABILITY_DUN
        "ims" -> NetworkCapabilities.NET_CAPABILITY_IMS
        "ia" -> NetworkCapabilities.NET_CAPABILITY_IA
        "enterprise" -> NetworkCapabilities.NET_CAPABILITY_ENTERPRISE
        "xcap" -> NetworkCapabilities.NET_CAPABILITY_XCAP
        else -> null
    }

    internal fun requestBuilderFor(name: String): NetworkRequest.Builder {
        val builder =
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        val capability = capabilityOf(name)
        if (capability != null) {
            builder.addCapability(capability)
        } else {
            // raw APN name: the specifier is matched against the cellular
            // APN list (case-insensitive on the framework side)
            builder.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(name.lowercase())
        }
        return builder
    }

    /** Registers (once) the keep-alive request for name; null if unavailable. */
    @Synchronized
    private fun ensureEntry(name: String): Entry? {
        if (!started) return null
        entries[name]?.let { return it }
        if (failedUntil[name]?.let { it > SystemClock.elapsedRealtime() } == true) {
            return null
        }
        return try {
            val cm =
                app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val entry = Entry(name)
            cm.requestNetwork(requestBuilderFor(name).build(), entry.callback)
            entries[name] = entry
            Logs.i("APN network request registered: name=$name")
            entry
        } catch (e: Exception) {
            failedUntil[name] = SystemClock.elapsedRealtime() + RETRY_INTERVAL_MS
            Logs.w(e)
            null
        }
    }

    @Synchronized
    fun start() {
        if (started) return
        started = true
        // keep the MMS network alive eagerly: it is the most common split
        // target and may take seconds to come up on first dial
        ensureEntry("mms")
        Logs.i("APN network keeper started")
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        try {
            val cm =
                app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (entry in entries.values) {
                try {
                    cm.unregisterNetworkCallback(entry.callback)
                } catch (_: Exception) {
                }
                entry.network = null
            }
        } catch (_: Exception) {
        }
        entries.clear()
        failedUntil.clear()
        Logs.i("APN network keeper stopped")
    }

    /** 0 means "unknown / not available", callers skip binding in that case. */
    fun handleOf(network: Network?): Long {
        if (network == null) return 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // The handle is consumed verbatim by android_setsocknetwork(),
            // the native bind used by libcore. It is opaque: do not unpack
            // netId from it ourselves (the packing is the framework's own).
            return network.networkHandle
        }
        // android_setsocknetwork() requires API 23+ (Android 6.0),
        // so networks on older devices cannot be bound to.
        return 0
    }

    /** Logical network name -> network handle, called from libcore at dial time. */
    fun resolve(name: String): Long {
        if (name == "default") {
            return handleOf(SagerNet.underlyingNetwork)
        }
        val entry = entries[name]
        if (entry != null) {
            return handleOf(entry.network)
        }
        // unknown name: lazily register a keep-alive request for it, so a
        // rule can reference any APN the carrier profile provides
        return handleOf(ensureEntry(name)?.network)
    }
}
