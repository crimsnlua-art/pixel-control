package com.pixelrelay.sender

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.pixelrelay.core.Clock
import com.pixelrelay.core.NetSnapshot
import com.pixelrelay.core.NetworkState
import com.pixelrelay.core.Proto
import com.pixelrelay.ui.SettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.util.Base64

class AndroidNetworkState(private val ctx: Context) : NetworkState {
    override fun snapshot(): NetSnapshot {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return NetSnapshot(false, false, false)
        val caps = cm.getNetworkCapabilities(net) ?: return NetSnapshot(false, false, false)
        val connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val unmeteredWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val roaming = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
        return NetSnapshot(connected, unmeteredWifi, roaming)
    }
}

/** 같은 와이파이에서 찾은 픽셀 한 대. */
data class FoundPixel(val name: String, val host: String, val port: Int)

/**
 * NSD(`_pixelrelay._tcp`)로 픽셀 주소를 찾는다.
 * resolveService 는 플랫폼이 한 번에 하나만 받으므로, find·findAll 이 같은 잠금으로 직렬화한다:
 * 앞 요청의 콜백이 오거나 상한 시간이 지나기 전에는 다음 resolve 를 시작하지 않는다.
 * 시간 초과·취소 때 지원 버전(Android 14+)에서는 진행 중 resolve 를 취소한다.
 */
class NsdFinder(private val ctx: Context) {
    companion object {
        private val resolveLock = kotlinx.coroutines.sync.Mutex()
        private const val RESOLVE_WAIT_MS = 2500L
        /** 취소 요청 뒤 플랫폼 콜백을 기다리는 상한(콜백이 안 와도 영구 대기하지 않게) */
        private const val RESOLVE_DRAIN_MS = 1500L
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveOne(nsd: NsdManager, info: NsdServiceInfo): NsdServiceInfo? = resolveLock.withLock {
        val one = CompletableDeferred<NsdServiceInfo?>()
        val l = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { one.complete(null) }
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) { one.complete(serviceInfo) }
        }
        try {
            nsd.resolveService(info, l)
        } catch (e: Exception) {
            return@withLock null
        }
        try {
            withTimeoutOrNull(RESOLVE_WAIT_MS) { one.await() }
        } finally {
            if (!one.isCompleted) {
                // 시간 초과 또는 화면 종료: 지원되면 취소하고, 앞 요청이 끝날 때까지(상한 안에서) 잠금을 쥔다
                if (android.os.Build.VERSION.SDK_INT >= 34) runCatching { nsd.stopServiceResolution(l) }
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { withTimeoutOrNull(RESOLVE_DRAIN_MS) { one.await() } }
            }
        }
    }

    /** 찾는 동안 resolve 결과를 모아 준다. firstOnly 면 첫 IPv4 결과에서 끝낸다. */
    @Suppress("DEPRECATION")
    private suspend fun discover(timeoutMs: Long, firstOnly: Boolean): List<FoundPixel> {
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
        val queue = kotlinx.coroutines.channels.Channel<NsdServiceInfo>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onServiceFound(info: NsdServiceInfo) { queue.trySend(info) }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { queue.close() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        val found = LinkedHashMap<String, FoundPixel>()
        try {
            nsd.discoverServices(Proto.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            withTimeoutOrNull(timeoutMs) {
                for (info in queue) {
                    val r = resolveOne(nsd, info) ?: continue
                    // 주소는 IPv4 만(QR·짝짓기와 같은 형식). Android 14+ 는 host 가 IPv6 일 수 있어 주소 목록에서 IPv4 를 고른다.
                    val addr = (if (android.os.Build.VERSION.SDK_INT >= 34) r.hostAddresses.firstOrNull { it is java.net.Inet4Address } else null)
                        as? java.net.Inet4Address ?: r.host as? java.net.Inet4Address ?: continue
                    val h = addr.hostAddress ?: continue
                    if (r.port <= 0) continue
                    found.putIfAbsent("$h:${r.port}", FoundPixel(r.serviceName ?: Proto.SERVICE_NAME, h, r.port))
                    if (firstOnly) break
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
            queue.close()
        }
        return found.values.toList()
    }

    /** 같은 와이파이의 픽셀을 모두 찾는다(화면의 "이 픽셀과 연결" 카드용). */
    suspend fun findAll(timeoutMs: Long = 5000): List<FoundPixel> = discover(timeoutMs, false)

    /** 첫 픽셀의 주소. */
    suspend fun find(timeoutMs: Long = 4000): String? = discover(timeoutMs, true).firstOrNull()?.host
}

/**
 * 짝지은 픽셀에 서명된 /status 가 성공하면 연결을 돌려준다.
 * 마지막 IP 를 먼저 시도하고, 안 되면 NSD 로 다시 찾는다.
 * Android 16+ 로컬 네트워크 권한이 필요한 기기에서 권한이 없으면 LAN 을 쓰지 않는다(드라이브만).
 */
class NsdLanConnector(
    private val ctx: Context,
    private val settings: SettingsStore,
    private val clock: Clock,
    private val client: OkHttpClient = HttpPixelApi.defaultClient(),
) : LanConnector {
    override suspend fun connect(): PixelApi? {
        if (!com.pixelrelay.ui.LocalNetworkPermission.granted(ctx)) return null
        val p = settings.pairing() ?: return null
        val key = Base64.getDecoder().decode(p.keyBase64)
        suspend fun tryHost(h: String): PixelApi? {
            val api = HttpPixelApi(h, Proto.PORT, key, clock, client)
            return try { api.status(); api } catch (e: Exception) { null }
        }
        if (p.host.isNotEmpty()) tryHost(p.host)?.let { return it }
        val found = NsdFinder(ctx).find() ?: return null
        val api = tryHost(found) ?: return null
        settings.savePairing(found, p.keyBase64)
        return api
    }
}
