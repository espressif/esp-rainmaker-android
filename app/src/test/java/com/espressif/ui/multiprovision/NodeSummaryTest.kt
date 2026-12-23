package com.espressif.ui.multiprovision

import com.espressif.AppConstants
import com.espressif.ui.models.Device
import com.espressif.ui.models.EspNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NodeSummaryTest {

    private fun device(name: String?, type: String?) = NodeSummary.DeviceInfo(name, type)

    @Test
    fun singleDeviceGivesItsNameAndType() {
        val summary = NodeSummary("ESP RainMaker Device", listOf(device("Kitchen Light", AppConstants.ESP_DEVICE_LIGHT_BULB)))

        assertEquals("Kitchen Light", summary.displayName)
        assertEquals(AppConstants.ESP_DEVICE_LIGHT_BULB, summary.deviceType)
    }

    @Test
    fun severalDevicesAreListedAndShareTheirTypeOnlyWhenItIsTheSame() {
        val switches = NodeSummary(
            null,
            listOf(device("Switch 1", AppConstants.ESP_DEVICE_SWITCH), device("Switch 2", AppConstants.ESP_DEVICE_SWITCH)),
        )
        val mixed = NodeSummary(
            null,
            listOf(device("Light", AppConstants.ESP_DEVICE_LIGHT_BULB), device("Fan", AppConstants.ESP_DEVICE_FAN)),
        )

        assertEquals("Switch 1, Switch 2", switches.displayName)
        assertEquals(AppConstants.ESP_DEVICE_SWITCH, switches.deviceType)
        assertEquals("Light, Fan", mixed.displayName)
        assertNull(mixed.deviceType)
    }

    @Test
    fun devicesWithoutNamesFallBackToTheNodeName() {
        val summary = NodeSummary("Living Room Node", listOf(device(" ", AppConstants.ESP_DEVICE_FAN), device(null, null)))

        assertEquals("Living Room Node", summary.displayName)
        // A device without a type does not stop the others from setting the icon.
        assertEquals(AppConstants.ESP_DEVICE_FAN, summary.deviceType)
    }

    @Test
    fun nothingKnownGivesNothing() {
        val summary = NodeSummary("", listOf(device(null, "")))

        assertNull(summary.displayName)
        assertNull(summary.deviceType)
    }

    // ---- From the app's node list (EspCloudProvisioningPort) ----------------------------------

    private fun listedDevice(configName: String?, nameParam: String?, type: String?) = Device("node-1").apply {
        deviceName = configName
        userVisibleName = nameParam
        deviceType = type
    }

    @Test
    fun listedNodeUsesTheNamesItsDeviceTilesShow() {
        val node = EspNode("node-1").apply {
            nodeName = "ESP RainMaker Device"
            devices = arrayListOf(
                listedDevice("Light", "Kitchen Light", AppConstants.ESP_DEVICE_LIGHT_BULB),
                // The Name parameter is blank, so the name from the config is used.
                listedDevice("Fan", " ", AppConstants.ESP_DEVICE_FAN),
            )
        }

        val summary = nodeSummaryOf(node)

        assertEquals("Kitchen Light, Fan", summary?.displayName)
        assertNull(summary?.deviceType)
    }

    @Test
    fun listedNodeWithoutNamesOrTypesGivesNoSummary() {
        assertNull(nodeSummaryOf(EspNode("node-1")))
        assertNull(nodeSummaryOf(EspNode("node-1").apply { devices = arrayListOf(listedDevice(null, "", null)) }))
    }
}
