package dev.connpositor.client

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import dev.connpositor.protocol.DISCOVERY_SERVICE
import dev.connpositor.protocol.Identity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.util.ArrayDeque

/** This device's key and certificate (created once; kept out of backups so it never moves to another device). */
object DeviceIdentity {
    @Volatile private var cached: Identity? = null

    fun get(context: Context): Identity = cached ?: synchronized(this) {
        cached ?: Identity.loadOrCreate(context.noBackupFilesDir, "device", "Connpositor ${Build.MODEL}").also { cached = it }
    }
}

/** A computer this device paired with; [fingerprint] is the host key it must present from now on. */
data class KnownHost(val fingerprint: String, val name: String, val address: String, val port: Int, val lastUsed: Long)

object KnownHosts {
    private const val KEY = "hosts"

    fun load(context: Context): List<KnownHost> {
        val json = prefs(context).getString(KEY, null) ?: return emptyList()
        return runCatching {
            val a = JSONArray(json)
            List(a.length()) {
                val o = a.getJSONObject(it)
                KnownHost(o.getString("fp"), o.getString("name"), o.getString("address"), o.getInt("port"), o.optLong("lastUsed"))
            }
        }.getOrDefault(emptyList()).sortedByDescending { it.lastUsed }
    }

    fun upsert(context: Context, host: KnownHost) = save(context, load(context).filter { it.fingerprint != host.fingerprint } + host)

    fun remove(context: Context, fingerprint: String) = save(context, load(context).filter { it.fingerprint != fingerprint })

    private fun save(context: Context, hosts: List<KnownHost>) {
        val a = JSONArray()
        hosts.forEach {
            a.put(JSONObject().put("fp", it.fingerprint).put("name", it.name).put("address", it.address).put("port", it.port).put("lastUsed", it.lastUsed))
        }
        prefs(context).edit().putString(KEY, a.toString()).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences("connpositor", Context.MODE_PRIVATE)
}

/** A computer announcing connpositor-host on the local network. [fingerprintPrefix]: first 16 hex digits of its key. */
data class FoundHost(val name: String, val address: String, val port: Int, val fingerprintPrefix: String)

/**
 * Finds hosts on the local network (DNS-SD `_connpositor._tcp`, announced through Avahi). Only a
 * convenience: what is found here is trusted only after pairing, by its key.
 */
class HostDiscovery(context: Context) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val _found = MutableStateFlow<List<FoundHost>>(emptyList())
    val found: StateFlow<List<FoundHost>> = _found
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        val nsd = nsd ?: return
        if (listener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "discovery failed: $errorCode")
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) = enqueue(info)
            override fun onServiceLost(info: NsdServiceInfo) {
                _found.value = _found.value.filter { it.name != info.serviceName }
            }
        }
        listener = l
        runCatching { nsd.discoverServices(DISCOVERY_SERVICE, NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure { Log.w(TAG, "cannot start discovery", it); listener = null }
    }

    fun stop() {
        listener?.let { l -> runCatching { nsd?.stopServiceDiscovery(l) } }
        listener = null
    }

    // NsdManager resolves one service at a time before Android 14.
    @Synchronized
    private fun enqueue(info: NsdServiceInfo) {
        pending.add(info)
        if (!resolving) next()
    }

    @Synchronized
    private fun next() {
        val info = pending.pollFirst()
        if (info == null) {
            resolving = false
            return
        }
        resolving = true
        @Suppress("DEPRECATION")
        val ok = runCatching {
            nsd!!.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = next()
                override fun onServiceResolved(r: NsdServiceInfo) {
                    found(r)
                    next()
                }
            })
        }.isSuccess
        if (!ok) resolving = false
    }

    private fun found(r: NsdServiceInfo) {
        @Suppress("DEPRECATION")
        val addresses = if (Build.VERSION.SDK_INT >= 34) r.hostAddresses else listOfNotNull(r.host)
        val address = (addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull())?.hostAddress ?: return
        val fp = r.attributes["fp"]?.toString(Charsets.UTF_8).orEmpty()
        val host = FoundHost(r.serviceName, address, r.port, fp)
        _found.value = _found.value.filter { it.name != host.name } + host
    }

    companion object {
        private const val TAG = "Connpositor"
    }
}
