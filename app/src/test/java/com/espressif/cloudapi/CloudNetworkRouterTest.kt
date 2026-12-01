package com.espressif.cloudapi

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tests the route choice of CloudNetworkRouter.
 *
 * During SoftAP provisioning the app process is bound to the device's Wi-Fi, which has no
 * internet. Cloud requests must then go over another network that has internet, and must keep
 * using the defaults otherwise. Networks are plain strings here, so this runs under
 * ./gradlew :app:testDebugUnitTest without Android framework types.
 */
class CloudNetworkRouterTest {

    // Networks with usable internet. "deviceAp" (the device's SoftAP) never has it.
    private val withInternet = setOf("homeWifi", "mobileData", "ethernet")

    private fun route(bound: String?, active: String?, others: List<String>) =
        selectCloudRoute(bound, active, { others }) { it in withInternet }

    @Test
    fun processNotBound_usesDefaults() {
        assertEquals(CloudRoute.UseDefault, route(null, "homeWifi", listOf("homeWifi")))
    }

    @Test
    fun processBoundToNetworkWithInternet_usesDefaults() {
        assertEquals(
            CloudRoute.UseDefault,
            route("homeWifi", "homeWifi", listOf("homeWifi", "mobileData"))
        )
    }

    @Test
    fun boundToDeviceAp_routesOverDefaultNetwork() {
        // QR flow: the device's SoftAP is a local-only network, mobile data stays the default.
        assertEquals(
            CloudRoute.Via("mobileData"),
            route("deviceAp", "mobileData", listOf("deviceAp", "mobileData"))
        )
    }

    @Test
    fun deviceApIsDefaultNetwork_routesOverAnotherNetworkWithInternet() {
        // Manual flow where the device's SoftAP became the default network.
        assertEquals(
            CloudRoute.Via("ethernet"),
            route("deviceAp", "deviceAp", listOf("deviceAp", "ethernet"))
        )
    }

    @Test
    fun prefersDefaultNetworkOverOtherNetworks() {
        // Phones that keep home Wi-Fi connected next to the device's SoftAP.
        assertEquals(
            CloudRoute.Via("homeWifi"),
            route("deviceAp", "homeWifi", listOf("mobileData", "deviceAp", "homeWifi"))
        )
    }

    @Test
    fun usableDefaultNetwork_otherNetworksAreNotQueried() {
        val result = selectCloudRoute(
            "deviceAp", "mobileData",
            { throw AssertionError("other networks must not be queried") }
        ) { it in withInternet }
        assertEquals(CloudRoute.Via("mobileData"), result)
    }

    @Test
    fun noDefaultNetwork_usesAnyNetworkWithInternet() {
        assertEquals(
            CloudRoute.Via("mobileData"),
            route("deviceAp", null, listOf("deviceAp", "mobileData"))
        )
    }

    @Test
    fun noOtherNetworkWithInternet_reportsNoInternet() {
        // Phone without a SIM: the device's SoftAP is the only network.
        assertEquals(CloudRoute.NoInternet, route("deviceAp", "deviceAp", listOf("deviceAp")))
        assertEquals(CloudRoute.NoInternet, route("deviceAp", null, emptyList()))
    }

    @Test
    fun networkWithoutUsableInternet_isNotUsed() {
        assertEquals(
            CloudRoute.NoInternet,
            route("deviceAp", "otherApWithoutInternet", listOf("deviceAp", "otherApWithoutInternet"))
        )
    }
}
