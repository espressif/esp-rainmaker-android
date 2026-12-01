// Copyright 2026 Espressif Systems (Shanghai) PTE LTD
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.espressif.cloudapi

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

/**
 * Keeps RainMaker cloud requests on a network that can reach the internet.
 *
 * During SoftAP provisioning the provisioning library binds the whole app process to the
 * device's Wi-Fi access point (ConnectivityManager.bindProcessToNetwork). That network has no
 * internet, so any cloud request made while the phone is on it fails. Challenge-response
 * user-node mapping makes two such requests (initiate and verify mapping) before Wi-Fi
 * provisioning, so it cannot work over SoftAP without this.
 *
 * While the process is bound to a network without internet, the socket factory and DNS of this
 * router send cloud connections over another network that has it, such as mobile data, Ethernet
 * or Bluetooth tethering. In every other case they use the platform defaults, so normal requests
 * behave exactly as before. If the phone has no other internet network, requests still go to the
 * bound network and fail as before; [isCloudUnreachable] reports that case.
 */
class CloudNetworkRouter(context: Context) {

    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    private val connectionPool by lazy { ConnectionPool() }

    private val lastBound = AtomicReference<Network?>(null)

    /** Socket factory for the cloud HTTP client. */
    val socketFactory: SocketFactory = RoutingSocketFactory()

    /** DNS resolver for the cloud HTTP client. */
    val dns: Dns = RoutingDns()

    /**
     * Clears idle connections whenever the process binding changes, as the platform does for its
     * own connection pool. Without it, a connection opened over mobile data during provisioning
     * would keep carrying cloud requests after the phone is back on its normal network.
     */
    private val bindingChangeInterceptor = Interceptor { chain ->
        val bound = boundNetwork()
        if (lastBound.getAndSet(bound) != bound) {
            connectionPool.evictAll()
        }
        chain.proceed(chain.request())
    }

    /** Applies the router to the cloud HTTP client. */
    fun applyTo(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
        .socketFactory(socketFactory)
        .dns(dns)
        .connectionPool(connectionPool)
        .addInterceptor(bindingChangeInterceptor)

    /**
     * Returns true when the process is bound to a network without internet and no other network
     * can reach the cloud, for example a phone without mobile data that is on the device's SoftAP.
     */
    fun isCloudUnreachable(): Boolean = currentRoute() is CloudRoute.NoInternet

    /** The network that cloud traffic must use, or null to use the platform default. */
    private fun cloudNetwork(): Network? = when (val route = currentRoute()) {
        is CloudRoute.Via -> route.network
        else -> null
    }

    // Reads the process binding locally, without IPC, so an unbound process (the normal case)
    // pays nothing for the capability lookups in currentRoute().
    private fun boundNetwork(): Network? = try {
        connectivityManager?.boundNetworkForProcess
    } catch (e: RuntimeException) {
        Log.w(TAG, "Could not read the process network binding", e)
        null
    }

    private fun currentRoute(): CloudRoute<Network> {
        val cm = connectivityManager ?: return CloudRoute.UseDefault
        val bound = boundNetwork() ?: return CloudRoute.UseDefault
        return try {
            val route = selectCloudRoute(
                bound = bound,
                active = cm.activeNetwork,
                others = { otherNetworks(cm) },
                hasUsableInternet = { hasUsableInternet(cm, it) }
            )
            logRouteChange(bound, route)
            route
        } catch (e: RuntimeException) {
            // Never let a lookup failure crash an OkHttp thread; fall back to the old behaviour.
            Log.w(TAG, "Could not choose a network for cloud requests", e)
            CloudRoute.UseDefault
        }
    }

    private fun hasUsableInternet(cm: ConnectivityManager, network: Network): Boolean {
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    }

    // Fallback candidates when the default network cannot be used. getAllNetworks() can list
    // networks that do not apply to this app, such as another profile's VPN; a VPN that applies to
    // the app is already the default network, so VPNs are left out here.
    @Suppress("DEPRECATION")
    private fun otherNetworks(cm: ConnectivityManager): List<Network> =
        cm.allNetworks.filter {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true
        }

    private fun logRouteChange(bound: Network, route: CloudRoute<Network>) {
        val key = when (route) {
            is CloudRoute.UseDefault -> return
            is CloudRoute.Via -> "$bound->${route.network}"
            is CloudRoute.NoInternet -> "$bound->none"
        }
        if (key == lastLoggedRoute) return
        lastLoggedRoute = key
        when (route) {
            is CloudRoute.Via -> Log.i(
                TAG, "Process is bound to network $bound without internet, sending cloud " +
                        "requests over network ${route.network} (${transportName(route.network)})"
            )
            else -> Log.w(
                TAG, "Process is bound to network $bound without internet and no other " +
                        "network has internet, cloud requests will fail"
            )
        }
    }

    private fun transportName(network: Network): String {
        val caps = connectivityManager?.getNetworkCapabilities(network) ?: return "unknown"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "Bluetooth"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            else -> "other"
        }
    }

    private inner class RoutingSocketFactory : SocketFactory() {

        // Network.getSocketFactory() binds each socket to that network, which takes precedence
        // over the process binding.
        private fun delegate(): SocketFactory =
            cloudNetwork()?.socketFactory ?: SocketFactory.getDefault()

        override fun createSocket(): Socket = delegate().createSocket()

        override fun createSocket(host: String?, port: Int): Socket =
            delegate().createSocket(host, port)

        override fun createSocket(
            host: String?, port: Int, localHost: InetAddress?, localPort: Int
        ): Socket = delegate().createSocket(host, port, localHost, localPort)

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            delegate().createSocket(host, port)

        override fun createSocket(
            address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int
        ): Socket = delegate().createSocket(address, port, localAddress, localPort)
    }

    private inner class RoutingDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            // Resolve on the same network the socket will use. The system resolver would ask the
            // bound network, which has no internet.
            val network = cloudNetwork() ?: return Dns.SYSTEM.lookup(hostname)
            return network.getAllByName(hostname).toList()
        }
    }

    companion object {
        private const val TAG = "CloudNetworkRouter"

        // Shared by every router instance so a route is logged once, not once per request.
        @Volatile
        private var lastLoggedRoute: String? = null

        /** See [CloudNetworkRouter.isCloudUnreachable]. */
        @JvmStatic
        fun isCloudUnreachable(context: Context): Boolean =
            CloudNetworkRouter(context).isCloudUnreachable()
    }
}

/** Where cloud traffic should go. */
internal sealed class CloudRoute<out T> {
    /** The process is not bound, or is bound to a network with internet: use the defaults. */
    object UseDefault : CloudRoute<Nothing>()

    /** The process is bound to a network without internet: use [network] instead. */
    data class Via<T>(val network: T) : CloudRoute<T>()

    /** The process is bound to a network without internet and no other network has it. */
    object NoInternet : CloudRoute<Nothing>()
}

/**
 * Picks the route for cloud traffic.
 *
 * @param bound network the process is bound to, or null when it is not bound
 * @param active the system default network, which a process binding does not change
 * @param others other networks to try when [active] cannot be used; only called in that case
 * @param hasUsableInternet whether the app can use a network to reach the internet
 */
internal fun <T> selectCloudRoute(
    bound: T?,
    active: T?,
    others: () -> List<T>,
    hasUsableInternet: (T) -> Boolean
): CloudRoute<T> {
    if (bound == null || hasUsableInternet(bound)) {
        return CloudRoute.UseDefault
    }
    if (active != null && active != bound && hasUsableInternet(active)) {
        return CloudRoute.Via(active)
    }
    val candidate = others().firstOrNull { it != bound && hasUsableInternet(it) }
    return if (candidate != null) CloudRoute.Via(candidate) else CloudRoute.NoInternet
}
