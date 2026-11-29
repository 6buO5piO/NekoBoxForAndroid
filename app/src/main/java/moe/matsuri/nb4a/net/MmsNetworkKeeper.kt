package moe.matsuri.nb4a.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import java.lang.reflect.Field

/**
 * Keeps the cellular MMS APN network (NET_CAPABILITY_MMS, no INTERNET
 * capability) alive by holding a ConnectivityManager network request for the
 * whole service lifetime, and exposes netId lookup for the per-protocol
 * Android network binding implemented in libcore (see dialer.android_bind.go).
 *
 * While the request is held, the MMS PDN is not torn down by the framework;
 * on network changes the current Network object is always returned fresh,
 * so sockets bound at dial time follow network switches automatically.
 */
object MmsNetworkKeeper {

    @Volatile
    private var started = false

    @Volatile
    var mmsNetwork: Network? = null
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mmsNetwork = network
            Logs.i("MMS network available: netId=${netIdOf(network)}")
        }

        override fun onLost(network: Network) {
            if (mmsNetwork == network) {
                mmsNetwork = null
                Logs.i("MMS network lost")
            }
        }
    }

    @Synchronized
    fun start() {
        if (started) return
        started = true
        try {
            val cm =
                app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_MMS)
                .build()
            cm.requestNetwork(request, callback)
            Logs.i("MMS network keeper started")
        } catch (e: Exception) {
            started = false
            Logs.w(e)
        }
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        try {
            val cm =
                app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        mmsNetwork = null
        Logs.i("MMS network keeper stopped")
    }

    /** 0 means "unknown / not available", callers skip binding in that case. */
    fun netIdOf(network: Network?): Int {
        if (network == null) return 0
        try {
            val field: Field = Network::class.java.getDeclaredField("netId")
            field.isAccessible = true
            val netId = field.getInt(network)
            if (netId > 0) return netId
        } catch (_: Throwable) {
            // hidden API access denied, fall back to networkHandle below
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val handle = network.networkHandle
            // framework packs netId into the low 32 bits of the handle
            if (handle > 0) return (handle and 0xFFFFFFFFL).toInt()
        }
        return 0
    }

    /** Logical network name -> netId, called from libcore at dial time. */
    fun resolve(name: String): Int {
        return when (name) {
            "mms" -> netIdOf(mmsNetwork)
            "default" -> netIdOf(SagerNet.underlyingNetwork)
            else -> 0
        }
    }
}
