package com.ambr.reloaded.meld

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import kotlin.coroutines.resume

/** What the QR code carries: where to reach the host, how to prove it's you, and (maybe) the hotspot. */
data class MeldInvite(
    val hosts: List<String>,
    val port: Int,
    val token: String,
    val name: String,
    val ssid: String? = null,
    val pass: String? = null,
    val wpa3: Boolean = false,
) {
    fun toUri(): String = Uri.Builder().scheme("ambrmeld").authority("join")
        .appendQueryParameter("h", hosts.joinToString(","))
        .appendQueryParameter("p", port.toString())
        .appendQueryParameter("t", token)
        .appendQueryParameter("n", name)
        .apply {
            if (ssid != null) {
                appendQueryParameter("s", ssid)
                appendQueryParameter("k", pass.orEmpty())
                if (wpa3) appendQueryParameter("x", "3")
            }
        }.build().toString()

    companion object {
        fun parse(text: String): MeldInvite? = runCatching {
            val u = Uri.parse(text)
            if (u.scheme != "ambrmeld") return null
            MeldInvite(
                hosts = u.getQueryParameter("h")!!.split(',').filter { it.isNotBlank() },
                port = u.getQueryParameter("p")!!.toInt(),
                token = u.getQueryParameter("t")!!,
                name = u.getQueryParameter("n") ?: "AMBR",
                ssid = u.getQueryParameter("s"),
                pass = u.getQueryParameter("k"),
                wpa3 = u.getQueryParameter("x") == "3",
            )
        }.getOrNull()
    }
}

/** [mhz]: the channel it's broadcasting on (5000+ = 5 GHz), or 0 if Android didn't say. */
data class HotspotInfo(val ssid: String, val pass: String, val wpa3: Boolean, val mhz: Int = 0)

object MeldNet {
    /**
     * Every private IPv4 address this phone has (Wi-Fi, hotspot…). Normally Wi-Fi first; with
     * [hotspotFirst], the hotspot's own address (Wi-Fi Direct "p2p…", Samsung "swlan…", "ap…") leads,
     * since that's the one people joining the hotspot can reach.
     */
    fun localAddresses(hotspotFirst: Boolean = false): List<String> = runCatching {
        fun isHotspot(name: String) = name.startsWith("p2p") || name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap")
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.map { ni.name to it.hostAddress!! } }
            .sortedBy { (name, _) ->
                when {
                    hotspotFirst && isHotspot(name) -> 0
                    name.startsWith("wlan") -> 1
                    else -> 2
                }
            }
            .map { it.second }
            .distinct()
    }.getOrDefault(emptyList())

    fun freePort(preferred: Int = 8787): Int =
        runCatching { ServerSocket(preferred).use { it.localPort } }.getOrElse { ServerSocket(0).use { it.localPort } }

    fun onWifi(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    // ---------------------------------------------------------------- hotspot

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var p2p: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null

    /**
     * Starts a private hotspot for Mind Meld (no internet sharing, random name + password).
     *
     * First choice: a Wi-Fi Direct group on 5 GHz. Apps can ask for the band there, and 5 GHz is
     * several times faster for big videos. Other phones and computers join it like any Wi-Fi.
     * Fallback: Android's "local-only hotspot", where Android picks the band (often 2.4 GHz).
     */
    suspend fun startHotspot(context: Context): HotspotInfo {
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching { startFastGroup(context) }
                .onFailure { android.util.Log.w("AMBR", "Wi-Fi Direct hotspot failed, falling back", it) }
                .getOrNull()?.let { return it }
        }
        return startLocalOnly(context)
    }

    @androidx.annotation.RequiresApi(29)
    @SuppressLint("MissingPermission")
    private suspend fun startFastGroup(context: Context): HotspotInfo? {
        val mgr = context.getSystemService(WifiP2pManager::class.java) ?: return null
        val ch = mgr.initialize(context.applicationContext, Looper.getMainLooper(), null) ?: return null
        p2p = mgr; p2pChannel = ch
        val rnd = java.security.SecureRandom()
        val chars = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        fun random(n: Int) = (1..n).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
        // Android requires the "DIRECT-xy" prefix for Wi-Fi Direct network names.
        val config = WifiP2pConfig.Builder()
            .setNetworkName("DIRECT-${random(2)}-AMBR")
            .setPassphrase(random(12))
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
            .build()
        val created = suspendCancellableCoroutine { cont ->
            mgr.createGroup(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { if (cont.isActive) cont.resume(true) }
                override fun onFailure(reason: Int) { if (cont.isActive) cont.resume(false) }
            })
        }
        if (!created) { closeP2p(); return null }
        // Wait for the group to come up (it reports its name, password and channel).
        val group = withTimeoutOrNull(8_000) {
            var g: WifiP2pGroup? = null
            while (g == null || !g.isGroupOwner || g.passphrase.isNullOrEmpty()) {
                g = suspendCancellableCoroutine { cont -> mgr.requestGroupInfo(ch) { cont.resume(it) } }
                if (g == null || !g.isGroupOwner) kotlinx.coroutines.delay(250)
            }
            g
        }
        if (group == null) { stopP2pGroup(); return null }
        return HotspotInfo(group.networkName, group.passphrase.orEmpty(), wpa3 = false, mhz = group.frequency)
    }

    private fun stopP2pGroup() {
        val mgr = p2p ?: return
        val ch = p2pChannel ?: return
        runCatching { mgr.removeGroup(ch, null) }
        closeP2p()
    }

    private fun closeP2p() {
        if (Build.VERSION.SDK_INT >= 27) runCatching { p2pChannel?.close() }
        p2pChannel = null; p2p = null
    }

    /** Android's own private hotspot. Android chooses the band. */
    @SuppressLint("MissingPermission")
    private suspend fun startLocalOnly(context: Context): HotspotInfo = suspendCancellableCoroutine { cont ->
        val wm = context.applicationContext.getSystemService(WifiManager::class.java)
        wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                reservation = res
                val info = if (Build.VERSION.SDK_INT >= 30) {
                    val c = res.softApConfiguration
                    val ssid = if (Build.VERSION.SDK_INT >= 33) c.wifiSsid?.toString()?.trim('"') else @Suppress("DEPRECATION") c.ssid
                    HotspotInfo(ssid.orEmpty(), c.passphrase.orEmpty(), c.securityType == android.net.wifi.SoftApConfiguration.SECURITY_TYPE_WPA3_SAE)
                } else {
                    @Suppress("DEPRECATION") val c = res.wifiConfiguration
                    HotspotInfo(c?.SSID.orEmpty(), c?.preSharedKey.orEmpty(), false)
                }
                if (cont.isActive) cont.resume(info)
            }
            override fun onFailed(reason: Int) {
                if (cont.isActive) cont.resumeWith(Result.failure(IllegalStateException(
                    when (reason) {
                        ERROR_TETHERING_DISALLOWED -> "This phone doesn't allow hotspots"
                        ERROR_INCOMPATIBLE_MODE -> "Turn off your normal hotspot first"
                        else -> "Couldn't start a hotspot (error $reason)"
                    },
                )))
            }
        }, Handler(Looper.getMainLooper()))
    }

    fun stopHotspot() {
        runCatching { reservation?.close() }
        reservation = null
        stopP2pGroup()   // only ever our own group: p2p is set only after we created one
    }

    /** The channel frequency (MHz) of the Wi-Fi network [net], or null if Android won't say. */
    fun frequencyOf(context: Context, net: Network): Int? = runCatching {
        if (Build.VERSION.SDK_INT >= 31) {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            (cm.getNetworkCapabilities(net)?.transportInfo as? android.net.wifi.WifiInfo)?.frequency
        } else {
            @Suppress("DEPRECATION")
            context.applicationContext.getSystemService(WifiManager::class.java).connectionInfo?.frequency
        }
    }.getOrNull()?.takeIf { it > 0 }

    // ------------------------------------------------------- joining hotspots

    private var joinCallback: ConnectivityManager.NetworkCallback? = null

    /**
     * Joins the host's hotspot (Android 10+ shows a one-tap "Connect" prompt) and routes AMBR's
     * traffic through it. Returns null on older phones: they join from Wi-Fi settings instead.
     */
    suspend fun joinHotspot(context: Context, ssid: String, pass: String, wpa3: Boolean): Network? {
        if (Build.VERSION.SDK_INT < 29) return null
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
            if (wpa3) setWpa3Passphrase(pass) else setWpa2Passphrase(pass)
        }.build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        return withTimeoutOrNull(60_000) {
            suspendCancellableCoroutine { cont ->
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        cm.bindProcessToNetwork(network)
                        if (cont.isActive) cont.resume(network)
                    }
                    override fun onUnavailable() {
                        if (cont.isActive) cont.resume(null)
                    }
                }
                joinCallback = cb
                cm.requestNetwork(req, cb)
            }
        }
    }

    fun leaveHotspot(context: Context) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm.bindProcessToNetwork(null)
        joinCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        joinCallback = null
    }

    // ------------------------------------------------------------- discovery

    const val SERVICE = "_ambrmeld._tcp."
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null

    /** Advertises us on the local Wi-Fi so nearby AMBR phones can find us without a QR code. */
    fun advertise(context: Context, name: String, port: Int) {
        val nsd = context.getSystemService(NsdManager::class.java)
        val info = NsdServiceInfo().apply { serviceName = name; serviceType = SERVICE; this.port = port }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        registration = l
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }
    }

    fun stopAdvertising(context: Context) {
        val nsd = context.getSystemService(NsdManager::class.java)
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
    }

    /** Finds AMBR phones on this Wi-Fi. [onFound] gets (name, host, port). */
    @Suppress("DEPRECATION")
    fun discover(context: Context, onFound: (String, String, Int) -> Unit) {
        val nsd = context.getSystemService(NsdManager::class.java)
        stopDiscovery(context)
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceLost(i: NsdServiceInfo) {}
            override fun onServiceFound(i: NsdServiceInfo) {
                runCatching {
                    nsd.resolveService(i, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(i: NsdServiceInfo, e: Int) {}
                        override fun onServiceResolved(r: NsdServiceInfo) {
                            val host = r.host?.hostAddress ?: return
                            if (host in localAddresses()) return
                            onFound(r.serviceName, host, r.port)
                        }
                    })
                }
            }
        }
        discovery = l
        runCatching { nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, l) }
    }

    fun stopDiscovery(context: Context) {
        val nsd = context.getSystemService(NsdManager::class.java)
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
    }
}
