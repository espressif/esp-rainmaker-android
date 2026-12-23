package com.espressif.ui.multiprovision

import com.espressif.AppConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityRulesTest {

    private fun caps(
        deviceCaps: List<String>?,
        rmaker: List<String> = emptyList(),
        extra: List<String> = emptyList(),
        sec: Int = AppConstants.SEC_TYPE_1,
    ) = DeviceCapabilities(deviceCaps, rmaker, extra, sec)

    @Test
    fun noPopCapabilityMeansNoPop() {
        assertFalse(CapabilityRules.needsPop(listOf("wifi_scan", "no_pop"), AppConstants.SEC_TYPE_1))
        assertFalse(CapabilityRules.needsPop(listOf("wifi_scan", "no_pop"), AppConstants.SEC_TYPE_2))
    }

    @Test
    fun missingNoPopNeedsPopUnlessSecurity0() {
        assertTrue(CapabilityRules.needsPop(listOf("wifi_scan"), AppConstants.SEC_TYPE_1))
        assertTrue(CapabilityRules.needsPop(listOf("wifi_scan"), AppConstants.SEC_TYPE_2))
        assertFalse(CapabilityRules.needsPop(listOf("wifi_scan"), AppConstants.SEC_TYPE_0))
    }

    @Test
    fun nullCapabilityListNeedsNoPop() {
        // BLEProvisionLanding skips the PoP screen when the device reports no capability list.
        assertFalse(CapabilityRules.needsPop(null, AppConstants.SEC_TYPE_2))
    }

    @Test
    fun wifiDevicesAreSupported() {
        assertEquals(Eligibility.SUPPORTED, CapabilityRules.assess(caps(listOf("wifi_scan", "no_pop"))).eligibility)
        assertEquals(Eligibility.SUPPORTED, CapabilityRules.assess(caps(listOf("wifi_prov"))).eligibility)
        assertEquals(Eligibility.SUPPORTED, CapabilityRules.assess(caps(null)).eligibility)
        assertEquals(Eligibility.SUPPORTED, CapabilityRules.assess(caps(emptyList())).eligibility)
    }

    @Test
    fun wifiScanWinsOverThread() {
        val a = CapabilityRules.assess(caps(listOf("wifi_scan", "thread_scan")))
        assertEquals(Eligibility.SUPPORTED, a.eligibility)
        assertTrue(a.hasWifiScan)
    }

    @Test
    fun threadDevicesAreNotSupported() {
        assertEquals(Eligibility.THREAD_ONLY, CapabilityRules.assess(caps(listOf("thread_scan"))).eligibility)
        assertEquals(Eligibility.THREAD_ONLY, CapabilityRules.assess(caps(listOf("thread_prov", "no_pop"))).eligibility)
        // Same order as routeToWifiOrThread: without wifi_scan, a Thread capability wins.
        assertEquals(Eligibility.THREAD_ONLY, CapabilityRules.assess(caps(listOf("wifi_prov", "thread_prov"))).eligibility)
    }

    @Test
    fun claimingDevicesAreNotSupported() {
        assertEquals(
            Eligibility.NEEDS_CLAIMING,
            CapabilityRules.assess(caps(listOf("wifi_scan", "no_pop"), rmaker = listOf("claim"))).eligibility
        )
        assertEquals(
            Eligibility.NEEDS_CLAIMING,
            CapabilityRules.assess(caps(listOf("wifi_scan"), rmaker = listOf("camera_claim"))).eligibility
        )
    }

    @Test
    fun bleOnlyLocalControlDevicesAreNotSupported() {
        val a = CapabilityRules.assess(caps(listOf("no_pop"), extra = listOf("local_ctrl", "ch_resp")))
        assertEquals(Eligibility.BLE_ONLY, a.eligibility)
        val b = CapabilityRules.assess(caps(listOf("no_pop", "ch_resp"), extra = listOf("local_ctrl")))
        assertEquals(Eligibility.BLE_ONLY, b.eligibility)
    }

    @Test
    fun localControlDevicesWithWifiAreProvisionedOverWifi() {
        val a = CapabilityRules.assess(caps(listOf("wifi_scan", "no_pop"), extra = listOf("local_ctrl", "ch_resp")))
        assertEquals(Eligibility.SUPPORTED, a.eligibility)
        assertTrue(a.challengeResponse)
    }

    @Test
    fun challengeResponseComesFromRmakerExtraOnly() {
        assertTrue(CapabilityRules.assess(caps(listOf("wifi_scan"), extra = listOf("ch_resp"))).challengeResponse)
        // ProvisionActivity ignores a ch_resp in prov.cap when deciding the association method.
        assertFalse(CapabilityRules.assess(caps(listOf("wifi_scan", "ch_resp"))).challengeResponse)
    }
}
