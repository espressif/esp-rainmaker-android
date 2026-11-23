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

package com.espressif.ui.multiprovision

import com.espressif.AppConstants
import org.json.JSONException
import org.json.JSONObject

/**
 * What a device reports about itself over BLE before there is a session.
 *
 * The provisioning library reads this information (the proto-ver JSON) while it connects, so all
 * of it is known when the connection event arrives.
 *
 * @param deviceCaps `prov.cap`. Null if the firmware reports no capability list.
 * @param rmakerCaps `rmaker.cap`, such as assisted claiming.
 * @param rmakerExtraCaps `rmaker_extra.cap`, such as challenge-response and BLE local control.
 * @param securityType the AppConstants SEC_TYPE_* value that the device uses.
 */
data class DeviceCapabilities(
    val deviceCaps: List<String>?,
    val rmakerCaps: List<String> = emptyList(),
    val rmakerExtraCaps: List<String> = emptyList(),
    val securityType: Int = AppConstants.SEC_TYPE_DEFAULT,
) {
    companion object {

        /** Builds the capabilities from the library's version info string and device caps. */
        @JvmStatic
        fun from(versionInfo: String?, deviceCaps: List<String>?, securityType: Int): DeviceCapabilities {
            val rmakerCaps = ArrayList<String>()
            val rmakerExtraCaps = ArrayList<String>()
            if (!versionInfo.isNullOrEmpty()) {
                try {
                    val json = JSONObject(versionInfo)
                    json.optJSONObject("rmaker")?.optJSONArray("cap")?.let { caps ->
                        for (i in 0 until caps.length()) rmakerCaps.add(caps.optString(i))
                    }
                    json.optJSONObject("rmaker_extra")?.optJSONArray("cap")?.let { caps ->
                        for (i in 0 until caps.length()) rmakerExtraCaps.add(caps.optString(i))
                    }
                } catch (e: JSONException) {
                    // The version info is not valid JSON (older firmware). As in the
                    // single-device flow, the device then has no RainMaker capabilities.
                }
            }
            return DeviceCapabilities(deviceCaps?.toList(), rmakerCaps, rmakerExtraCaps, securityType)
        }
    }
}

/** Whether a device can take part in a multi-device run, and if not, why. */
enum class Eligibility {
    /** The device gets its Wi-Fi credentials over BLE, which is what the multi-device flow does. */
    SUPPORTED,

    /** Needs assisted claiming first, which only the single-device flow does. */
    NEEDS_CLAIMING,

    /** Thread device: it needs a Thread dataset, not the Wi-Fi credentials of the run. */
    THREAD_ONLY,

    /** BLE local control device with no network provisioning at all. */
    BLE_ONLY,
}

data class DeviceAssessment(
    val eligibility: Eligibility,
    /** The device needs a PoP (proof of possession) before a session can be created. */
    val needsPop: Boolean,
    /** Node association uses challenge-response (cloud) instead of cloud_user_assoc. */
    val challengeResponse: Boolean,
    /** The device can scan Wi-Fi networks for the user to choose from. */
    val hasWifiScan: Boolean,
)

/**
 * The capability rules of the single-device screens (BLEProvisionLanding,
 * ProofOfPossessionActivity, ProvisionActivity), kept in one place so the multi-device flow
 * treats every device exactly as the single-device flow would.
 */
object CapabilityRules {

    /** Same test as BLEProvisionLanding.routeProvisioningByCapabilities. */
    @JvmStatic
    fun needsPop(deviceCaps: List<String>?, securityType: Int): Boolean =
        deviceCaps != null
                && !deviceCaps.contains(AppConstants.CAPABILITY_NO_POP)
                && securityType != AppConstants.SEC_TYPE_0

    @JvmStatic
    fun assess(caps: DeviceCapabilities): DeviceAssessment {
        val deviceCaps = caps.deviceCaps
        return DeviceAssessment(
            eligibility = eligibility(caps),
            needsPop = needsPop(deviceCaps, caps.securityType),
            // ProvisionActivity.checkDeviceCapabilities reads only rmaker_extra for this.
            challengeResponse = caps.rmakerExtraCaps.contains(AppConstants.CAPABILITY_CHALLENGE_RESP),
            hasWifiScan = deviceCaps?.contains(AppConstants.CAPABILITY_WIFI_SCAN) == true,
        )
    }

    private fun eligibility(caps: DeviceCapabilities): Eligibility {
        val deviceCaps = caps.deviceCaps

        if (caps.rmakerCaps.contains(AppConstants.CAPABILITY_CLAIM)
            || caps.rmakerCaps.contains(AppConstants.CAPABILITY_CAMERA_CLAIM)
        ) {
            return Eligibility.NEEDS_CLAIMING
        }

        val hasLocalCtrl = caps.rmakerExtraCaps.contains(AppConstants.CAPABILITY_LOCAL_CTRL)
        val hasChResp = caps.rmakerExtraCaps.contains(AppConstants.CAPABILITY_CHALLENGE_RESP)
                || deviceCaps?.contains(AppConstants.CAPABILITY_CHALLENGE_RESP) == true
        if (hasLocalCtrl && hasChResp && !hasNetworkProvisioning(deviceCaps)) {
            return Eligibility.BLE_ONLY
        }

        // Same order as in BLEProvisionLanding.routeToWifiOrThread: Wi-Fi scan first, then
        // Thread. For all other devices (only wifi_prov, or no capability list), the user types
        // the network.
        if (deviceCaps != null
            && !deviceCaps.contains(AppConstants.CAPABILITY_WIFI_SCAN)
            && (deviceCaps.contains(AppConstants.CAPABILITY_THREAD_SCAN)
                    || deviceCaps.contains(AppConstants.CAPABILITY_THREAD_PROV))
        ) {
            return Eligibility.THREAD_ONLY
        }
        return Eligibility.SUPPORTED
    }

    /** Same as Utils.hasNetworkProvisioningCapability, without the Android dependency. */
    private fun hasNetworkProvisioning(deviceCaps: List<String>?): Boolean =
        deviceCaps != null && (deviceCaps.contains(AppConstants.CAPABILITY_WIFI_SCAN)
                || deviceCaps.contains(AppConstants.CAPABILITY_WIFI_PROV)
                || deviceCaps.contains(AppConstants.CAPABILITY_THREAD_SCAN)
                || deviceCaps.contains(AppConstants.CAPABILITY_THREAD_PROV))
}
