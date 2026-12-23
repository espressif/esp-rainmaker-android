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

import android.content.Context
import androidx.annotation.VisibleForTesting

/** A port, together with the function that releases it when it is no longer needed. */
class PortHandle<T>(val port: T, val release: () -> Unit)

/**
 * Creates the Bluetooth and cloud ports for multi-device provisioning. This is done by hand and
 * not with Hilt, because Hilt 2.44.2 with kapt cannot read Kotlin 2 metadata. Tests replace the
 * ports with fakes through [setTestOverrides].
 */
object MultiProvisionModule {

    @Volatile
    private var bleOverride: ((Map<String, BleTarget>) -> BleProvisioningPort)? = null

    @Volatile
    private var cloudOverride: (() -> CloudProvisioningPort)? = null

    @Volatile
    private var timingsOverride: ProvisioningTimings? = null

    val timings: ProvisioningTimings
        get() = timingsOverride ?: ProvisioningTimings()

    fun createBlePort(context: Context, targets: Map<String, BleTarget>, securityType: Int): PortHandle<BleProvisioningPort> {
        bleOverride?.let { return PortHandle(it(targets)) {} }
        val port = EspBleProvisioningPort(context.applicationContext, targets, securityType)
        port.start()
        return PortHandle(port) { port.stop() }
    }

    fun createCloudPort(context: Context): PortHandle<CloudProvisioningPort> {
        cloudOverride?.let { return PortHandle(it()) {} }
        val port = EspCloudProvisioningPort(context.applicationContext)
        port.start()
        return PortHandle(port) { port.stop() }
    }

    @VisibleForTesting
    fun setTestOverrides(
        ble: ((Map<String, BleTarget>) -> BleProvisioningPort)? = null,
        cloud: (() -> CloudProvisioningPort)? = null,
        timings: ProvisioningTimings? = null,
    ) {
        bleOverride = ble
        cloudOverride = cloud
        timingsOverride = timings
    }

    @VisibleForTesting
    fun clearTestOverrides() = setTestOverrides()
}
