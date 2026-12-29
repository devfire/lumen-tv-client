package com.lumen.tv.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import com.lumen.tv.data.LumenApi

/** mDNS service type for lumen servers (new convention; best-effort). */
const val LUMEN_SERVICE_TYPE = "_lumen._tcp."

/** How long to scan before reporting "no servers found". */
const val SCAN_TIMEOUT_MS = 10_000L

/**
 * Max time to wait for one service resolve before dropping it. Android may
 * never call back for an unresponsive service; without a timeout the serial
 * queue would stall and every later service would be dropped.
 */
const val RESOLVE_TIMEOUT_MS = 2_000L

data class DiscoveredServer(val host: String, val port: Int) {
    val url: String get() = LumenApi.candidateUrl(host, port)
}

/**
 * Serializes service resolution: pre-API-34 `resolveService` allows only one
 * in-flight resolve (`FAILURE_ALREADY_ACTIVE` otherwise). A single consumer
 * coroutine drains the queue, so concurrent `onServiceFound` callbacks never
 * overlap. API 34+ uses `registerServiceInfoCallback`, still one at a time.
 *
 * Pure queue mechanics are unit-tested via [ResolveQueue] with a fake
 * resolver; Android NSD types stay at the boundary.
 */
class ResolveQueue<T>(
    private val scope: CoroutineScope,
    private val resolve: suspend (T) -> Unit,
) {
    private val pending = Channel<T>(Channel.UNLIMITED)
    private val worker: Job = scope.launch {
        for (item in pending) {
            try {
                withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { resolve(item) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // One bad resolve must not stall the queue.
            }
        }
    }

    fun enqueue(item: T) {
        pending.trySend(item)
    }

    fun close() {
        pending.close()
        worker.cancel()
    }
}

private const val TAG = "LumenDiscovery"

/**
 * Best-effort NSD discovery. Manual URL entry is the guaranteed path: the
 * server advertises nothing yet, and bridge-networked compose setups don't
 * carry mDNS to the LAN anyway.
 */
interface LumenDiscovery {
    fun start()
    fun stop()
}

class LumenNsdDiscovery(
    context: Context,
    private val scope: CoroutineScope,
    private val onFound: (DiscoveredServer) -> Unit,
) : LumenDiscovery {
    private val appContext = context.applicationContext
    private val nsd: NsdManager? = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val lock = (appContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager)
        ?.createMulticastLock("lumen-discovery")
        ?.apply { setReferenceCounted(true) }

    private var queue: ResolveQueue<NsdServiceInfo>? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var timeout: Job? = null

    override fun start() {
        val manager = nsd ?: return
        stop()
        lock?.acquire()
        val q = ResolveQueue<NsdServiceInfo>(scope) { info -> resolveOne(manager, info) }
        queue = q
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                if (matchesLumenServiceType(service.serviceType)) q.enqueue(service)
            }
            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "discovery failed: $errorCode")
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "stop failed: $errorCode")
            }
        }
        discoveryListener = listener
        try {
            manager.discoverServices(LUMEN_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "discoverServices rejected", e)
        }
        timeout = scope.launch {
            delay(SCAN_TIMEOUT_MS)
            // Full stop: the multicast lock must not outlive the scan.
            stop()
        }
    }

    override fun stop() {
        timeout?.cancel()
        timeout = null
        stopDiscoveryOnly()
        queue?.close()
        queue = null
        try {
            if (lock?.isHeld == true) lock.release()
        } catch (_: RuntimeException) {
            // Unbalanced release after process death paths; ignore.
        }
    }

    private fun stopDiscoveryOnly() {
        val manager = nsd
        val listener = discoveryListener
        discoveryListener = null
        if (manager != null && listener != null) {
            try {
                manager.stopServiceDiscovery(listener)
            } catch (_: IllegalArgumentException) {
                // Already stopped.
            }
        }
    }

    private suspend fun resolveOne(manager: NsdManager, info: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= 34) resolveModern(manager, info) else resolveLegacy(manager, info)
    }

    private suspend fun resolveLegacy(manager: NsdManager, info: NsdServiceInfo) {
        suspendCancellableCoroutine { cont ->
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    if (cont.isActive) cont.resume(Unit) {}
                }
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    emitHost(serviceInfo)
                    if (cont.isActive) cont.resume(Unit) {}
                }
            }
            try {
                // No protocol overload exists; the two-arg call resolves on all API levels.
                manager.resolveService(info, listener)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "resolve rejected", e)
                if (cont.isActive) cont.resume(Unit) {}
            }
        }
    }

    @RequiresApi(34)
    private suspend fun resolveModern(manager: NsdManager, info: NsdServiceInfo) {
        suspendCancellableCoroutine { cont ->
            val executor = Executor { it.run() }
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    if (cont.isActive) cont.resume(Unit) {}
                }
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    emitHost(serviceInfo)
                    unregister(manager, this)
                    if (cont.isActive) cont.resume(Unit) {}
                }
                override fun onServiceLost() {
                    // invokeOnCancellation only runs on cancellation, not after
                    // a normal resume, so unregister here or the callback leaks.
                    unregister(manager, this)
                    if (cont.isActive) cont.resume(Unit) {}
                }
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            try {
                manager.registerServiceInfoCallback(info, executor, callback)
                cont.invokeOnCancellation { unregister(manager, callback) }
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "register callback rejected", e)
                if (cont.isActive) cont.resume(Unit) {}
            }
        }
    }

    @RequiresApi(34)
    private fun unregister(
        manager: NsdManager,
        callback: NsdManager.ServiceInfoCallback,
    ) {
        try {
            manager.unregisterServiceInfoCallback(callback)
        } catch (_: IllegalArgumentException) {
            // Already unregistered (e.g. callback and cancellation both fire).
        }
    }

    private fun emitHost(info: NsdServiceInfo) {
        val addresses = if (Build.VERSION.SDK_INT >= 34) {
            info.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        val host = selectBestHost(addresses) ?: return
        val port = info.port
        if (port <= 0) return
        scope.launch(Dispatchers.Main.immediate) {
            onFound(DiscoveredServer(host, port))
        }
    }
}

internal fun matchesLumenServiceType(serviceType: String?): Boolean =
    serviceType?.trim()?.trim('.')?.equals(LUMEN_SERVICE_TYPE.trim('.'), ignoreCase = true) == true

internal fun selectBestHost(addresses: List<InetAddress>): String? {
    val chosen = addresses.firstOrNull { it is Inet4Address }
        ?: addresses.firstOrNull { !it.isLinkLocalAddress }
        ?: addresses.firstOrNull()
        ?: return null
    val raw = chosen.hostAddress ?: return null
    return raw.substringBefore('%').takeIf { it.isNotEmpty() }
}
