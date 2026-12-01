package moe.matsuri.nb4a.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import io.nekohasekai.sagernet.ktx.app
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Enumerates and probes candidate values for the rule editor's TCP APN /
 * UDP APN fields.
 *
 * Candidates come from two sources:
 * - static Android capability network names (always offered);
 * - raw APN names read from the device telephony provider via root (offered
 *   only when the user enabled the root switch; the su command runs lazily
 *   at detection time, so no root permission is ever requested while the
 *   switch is off).
 *
 * Each candidate is probed with a temporary ConnectivityManager request.
 * A request that never reaches onAvailable is unregistered after the
 * timeout and reported unavailable - this is what happens with APN-name
 * specifier requests the framework/modem cannot satisfy (they would
 * otherwise stay pending forever).
 */
object ApnDetector {

    data class Candidate(val name: String, val restricted: Boolean = false)

    private const val PROBE_TIMEOUT_MS = 8000L

    /** Static capability-network candidates, always offered. */
    fun capabilityCandidates(): List<Candidate> = listOf(
        Candidate("default"),
        Candidate("mms"),
        Candidate("supl"),
        Candidate("cbs"),
        Candidate("dun"),
        Candidate("ims", restricted = true),
        Candidate("xcap", restricted = true),
        Candidate("ia", restricted = true),
        Candidate("enterprise", restricted = true),
    )

    /**
     * Reads the current APN list through root shell. Returns unique
     * lowercase APN names; empty on failure or when su is denied.
     */
    fun queryApnNamesViaRoot(): List<String> {
        return runCatching {
            val proc = ProcessBuilder(
                "su", "-c",
                "content query --uri content://telephony/carriers" +
                    " --projection apn --where \"current=1\""
            ).start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            Regex("apn=([^\\s]+)").findAll(out)
                .map { it.groupValues[1].lowercase() }
                .filter { it.isNotBlank() }
                .distinct()
                .toList()
        }.getOrDefault(emptyList())
    }

    /**
     * True when a cellular network matching [name] can be established:
     * capability names through the standard capability match, other names
     * through an APN-name specifier request. "default" is always true (it
     * maps to the underlying network, no request involved).
     */
    suspend fun probe(name: String): Boolean {
        if (name == "default") return true
        val cm =
            app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val request = ApnNetworkKeeper.requestBuilderFor(name).build()
        return withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        runCatching { cm.unregisterNetworkCallback(this) }
                        if (cont.isActive) cont.resume(true)
                    }
                }
                cont.invokeOnCancellation {
                    runCatching { cm.unregisterNetworkCallback(callback) }
                }
                runCatching {
                    cm.requestNetwork(request, callback)
                }.onFailure {
                    // e.g. restricted capabilities without carrier privileges
                    if (cont.isActive) cont.resume(false)
                }
            }
        } ?: false
    }

    /**
     * Full detection: capability candidates plus (when [useRoot]) raw APN
     * names from the device, probed serially. Returns candidates paired
     * with availability.
     */
    suspend fun detect(useRoot: Boolean): List<Pair<Candidate, Boolean>> {
        val candidates = capabilityCandidates().toMutableList()
        if (useRoot) {
            for (apn in queryApnNamesViaRoot()) {
                if (candidates.none { it.name == apn }) {
                    candidates.add(Candidate(apn))
                }
            }
        }
        return candidates.map { it to probe(it.name) }
    }
}
