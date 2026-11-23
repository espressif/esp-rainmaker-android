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

import android.bluetooth.BluetoothDevice
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** One device the user selected on the BLE scan screen. [id] is its Bluetooth address. */
data class BatchDevice(val id: String, val name: String)

/** A device selected on the BLE scan screen, as handed to the multi-device screen. */
@Parcelize
data class SelectedBleDevice(
    val name: String,
    val bluetoothDevice: BluetoothDevice,
    val serviceUuid: String,
) : Parcelable

data class WifiCredentials(val ssid: String, val password: String)

/** Where a device is in the run. The UI maps each value to a status line and an icon. */
enum class DeviceStage(val isActive: Boolean = false, val isFinal: Boolean = false) {
    QUEUED,
    CONNECTING(isActive = true),

    /** Connected, with a session. This is the source device, which provides the network list. */
    READY(isActive = true),

    /** Connected; the user is asked for its PoP. */
    WAITING_FOR_POP(isActive = true),
    SECURING(isActive = true),
    ASSOCIATING(isActive = true),
    SENDING_WIFI(isActive = true),
    CONFIRMING_WIFI(isActive = true),
    WAITING_FOR_PASSWORD(isActive = true),
    CONFIRMING_ASSOCIATION(isActive = true),
    SETTING_UP(isActive = true),
    SUCCESS(isFinal = true),

    /**
     * The node is on the user's account, or about to be, but not every check passed. For example,
     * it is not online yet.
     */
    WARNING(isFinal = true),
    FAILED(isFinal = true),
    SKIPPED(isFinal = true),
}

/** Why a device ended in WARNING, FAILED or SKIPPED. */
enum class DeviceIssue {
    CONNECTION_FAILED,
    DISCONNECTED,
    TIMED_OUT,
    SESSION_FAILED,
    ASSOCIATION_FAILED,
    WIFI_CONFIG_FAILED,
    WIFI_AUTH_FAILED,
    WIFI_NETWORK_NOT_FOUND,
    WIFI_FAILED,
    ADD_NODE_FAILED,
    ASSOCIATION_TIMED_OUT,
    UNEXPECTED,
    BLUETOOTH_OFF,

    // Warnings: the node is (or is about to be) on the account.
    ASSOCIATION_PENDING,
    WIFI_UNCONFIRMED,
    NODE_OFFLINE,
    TIME_ZONE_FAILED,

    /** Challenge-response added the node to the account, but the device then did not join Wi-Fi. */
    ADDED_WITHOUT_WIFI,

    // Skips: the device was not set up, but nothing failed.
    SKIPPED_BY_USER,

    /** Nobody answered the PoP question in time. */
    POP_UNANSWERED,
    STOPPED,
    NEEDS_CLAIMING,
    THREAD_ONLY,
    BLE_ONLY,
    ;

    companion object {
        fun forEligibility(eligibility: Eligibility): DeviceIssue? = when (eligibility) {
            Eligibility.SUPPORTED -> null
            Eligibility.NEEDS_CLAIMING -> NEEDS_CLAIMING
            Eligibility.THREAD_ONLY -> THREAD_ONLY
            Eligibility.BLE_ONLY -> BLE_ONLY
        }
    }
}

/**
 * The names and types of a node's devices, taken from the node details in the cloud. The card of
 * an added device shows them, and the home screen shows the same on its device tiles.
 */
data class NodeSummary(
    /** The node's own name from its config. */
    val nodeName: String?,
    val devices: List<DeviceInfo>,
) {
    data class DeviceInfo(val name: String?, val type: String?)

    /** The names of its devices, or the node's name if they have none. Null if neither is known. */
    val displayName: String?
        get() = devices.mapNotNull { it.name?.takeIf(String::isNotBlank) }
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ")
            ?: nodeName?.takeIf(String::isNotBlank)

    /**
     * The device type for the card's icon. Devices without a type are ignored. Null if the types
     * differ or if no type is known.
     */
    val deviceType: String?
        get() = devices.mapNotNull { it.type?.takeIf(String::isNotBlank) }.distinct().singleOrNull()
}

data class DeviceRow(
    val device: BatchDevice,
    val stage: DeviceStage = DeviceStage.QUEUED,
    val issue: DeviceIssue? = null,
    /** The node id, once the device has reported it. The final checks use it. */
    val nodeId: String? = null,
    /** The names and types of the node's devices. Null until its details include the config. */
    val summary: NodeSummary? = null,
    /** Why the device did not join Wi-Fi, if challenge-response had already added its node. */
    val wifiIssue: DeviceIssue? = null,
) {
    /**
     * Whether "Retry" can set this device up again. This is the case after failures that most
     * likely leave the device in provisioning mode. If a device fails after the Wi-Fi step, it
     * has already joined Wi-Fi and stopped its BLE provisioning service, so it needs a factory
     * reset instead.
     */
    val isRetryable: Boolean
        get() = when (stage) {
            DeviceStage.FAILED -> issue in RETRYABLE_FAILURES
            DeviceStage.SKIPPED -> issue == DeviceIssue.SKIPPED_BY_USER || issue == DeviceIssue.STOPPED ||
                    issue == DeviceIssue.POP_UNANSWERED
            DeviceStage.WARNING -> issue == DeviceIssue.ADDED_WITHOUT_WIFI
            else -> false
        }

    private companion object {
        val RETRYABLE_FAILURES = setOf(
            DeviceIssue.CONNECTION_FAILED,
            DeviceIssue.DISCONNECTED,
            DeviceIssue.TIMED_OUT,
            DeviceIssue.SESSION_FAILED,
            DeviceIssue.ASSOCIATION_FAILED,
            DeviceIssue.WIFI_CONFIG_FAILED,
            DeviceIssue.WIFI_AUTH_FAILED,
            DeviceIssue.WIFI_NETWORK_NOT_FOUND,
            DeviceIssue.WIFI_FAILED,
            DeviceIssue.BLUETOOTH_OFF,
        )
    }
}

data class RunState(
    val rows: List<DeviceRow>,
    /** Null until the user has chosen the network. */
    val ssid: String? = null,
    val finished: Boolean = false,
    /** The user left the Wi-Fi screen without choosing a network: nothing was provisioned. */
    val cancelled: Boolean = false,
    /** The user asked to stop: the current device finishes, the rest are not started. */
    val stopping: Boolean = false,
) {
    val total: Int get() = rows.size

    /**
     * How many devices are on the user's account. Devices with a warning count too, except those
     * that the cloud has not confirmed yet: they are not on the account until it does.
     */
    val added: Int
        get() = rows.count {
            it.stage == DeviceStage.SUCCESS ||
                    (it.stage == DeviceStage.WARNING && it.issue != DeviceIssue.ASSOCIATION_PENDING)
        }
    val activeRow: DeviceRow? get() = rows.firstOrNull { it.stage.isActive }
    val retryable: Int get() = rows.count { it.isRetryable }
}

/** The answer to a PoP question. */
sealed class PopAnswer {
    data class Entered(val pop: String) : PopAnswer()

    /** The user skipped the device. */
    object Skip : PopAnswer()

    /** Nobody answered in time. The device is skipped, and Retry can set it up later. */
    object NoAnswer : PopAnswer()
}

/** The user's answer when the Wi-Fi password was refused and no device has joined with it yet. */
sealed class WifiPasswordAnswer {
    /** Try again with [password], which is used for the remaining devices too. */
    data class Retry(val password: String) : WifiPasswordAnswer()
    object Skip : WifiPasswordAnswer()

    /** Give up on this device and do not start the remaining ones. */
    object StopAll : WifiPasswordAnswer()
}

/** Result of sending Wi-Fi credentials to one device. */
enum class WifiResult {
    /** The device reported it joined the network. */
    CONNECTED,

    /**
     * It is not known whether the device joined. It dropped the BLE link, the library reported a
     * general failure, or the device was still "connecting" when the app's timeout was over. The
     * setup then goes on with the cloud steps, as in the single-device flow.
     */
    UNCONFIRMED,
    AUTH_FAILED,
    NETWORK_NOT_FOUND,
    FAILED_UNKNOWN,

    /** The credentials could not be sent to the device, or the device could not apply them. */
    CONFIG_FAILED,
}

data class SignedChallenge(val nodeId: String, val signatureHex: String)

data class Challenge(val requestId: String, val challenge: String)

/** The time service of a node, read from its config, for the time zone step. */
data class TimeZoneTarget(val serviceName: String, val tzParamName: String, val timestampParamName: String?)

enum class AddNodeOutcome { CONFIRMED, TIMED_OUT }

/** A BLE operation could not complete. */
class BleOperationException(val kind: Kind, message: String, cause: Throwable? = null) :
    Exception(message, cause) {

    enum class Kind {
        /** The device dropped the BLE link. */
        LINK_LOST,

        /** The device did not answer in time. The library may still hold the link, so close it. */
        TIMED_OUT,

        /** The device answered with an error. The link is still usable. */
        FAILED,

        /** Bluetooth is switched off: no device can be reached until it is back on. */
        BLUETOOTH_OFF,
    }
}

/** The device rejected the session, usually because of a wrong PoP. The link is still usable. */
class SessionRejectedException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A cloud call failed. */
class CloudCallException(message: String, cause: Throwable? = null) : Exception(message, cause)
