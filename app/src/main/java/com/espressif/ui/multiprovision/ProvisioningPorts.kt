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

/**
 * The Bluetooth side of provisioning. It handles one device at a time, because the provisioning
 * library cannot handle more.
 *
 * A suspend function throws [BleOperationException] when the link drops or the device does not
 * answer in time, unless its own comment says otherwise. After a
 * [BleOperationException.Kind.TIMED_OUT], the caller must call [disconnect] before anything else.
 * The library may still be waiting for the device, and another request to it would block.
 */
interface BleProvisioningPort {

    /** Id of the device the library is connected to, or null. */
    val connectedDeviceId: String?

    /** Capabilities of the connected device, or null when nothing is connected. */
    fun connectedCapabilities(): DeviceCapabilities?

    /**
     * Whether the link to the connected device is still up. It can drop while no request is
     * running, for example while the user is answering a question.
     */
    fun isLinkUp(): Boolean

    /** Closes any open link, then connects to [deviceId]. Returns the device's capabilities. */
    suspend fun connect(deviceId: String): DeviceCapabilities

    /**
     * Creates the secure session with the connected device. [pop] is null for a device that
     * needs none. Throws [SessionRejectedException] when the device rejects the handshake.
     */
    suspend fun createSession(pop: String?)

    /** Sends the user id and a secret key to the device (cloud_user_assoc). Returns its node id. */
    suspend fun associateUser(userId: String, secretKey: String): String

    /** Lets the device sign the challenge from the cloud (ch_resp). */
    suspend fun signChallenge(challenge: String): SignedChallenge

    /**
     * Sends the Wi-Fi credentials and waits for the result. [onApplied] is called when the device
     * has accepted the credentials and starts to join the network. If the link drops or the time
     * runs out while waiting, this returns [WifiResult.UNCONFIRMED] and does not throw.
     */
    suspend fun provisionWifi(ssid: String, password: String, onApplied: () -> Unit): WifiResult

    /**
     * Clears a failed Wi-Fi attempt on the device, so that new credentials can be sent. Returns
     * false if the device refuses, and throws [BleOperationException] if it does not answer.
     */
    suspend fun resetWifi(): Boolean

    /** Closes the link to the connected device, if any. Safe to call at any time. */
    fun disconnect()
}

/**
 * The cloud side of provisioning. The functions that call the cloud throw [CloudCallException]
 * when the call fails.
 */
interface CloudProvisioningPort {

    val userId: String

    suspend fun initiateChallenge(): Challenge

    suspend fun verifyChallenge(requestId: String, nodeId: String, signatureHex: String)

    /** Asks the cloud to add the node to the user. It confirms this once the node is online. */
    suspend fun addNode(nodeId: String, secretKey: String)

    /** Waits for the result of [addNode]. Returns null if there is no result within [timeoutMs]. */
    suspend fun awaitNodeAdded(nodeId: String, timeoutMs: Long): AddNodeOutcome?

    /** Loads the node's details (config, parameters and status) into the app's node list. */
    suspend fun refreshNodeDetails(nodeId: String)

    /**
     * The names and types of the node's devices, from the details loaded so far. Null until the
     * details include the node's config, which the cloud has only after the node has connected.
     * If the node was set up before, the details can be the old ones until it connects again.
     */
    fun nodeSummary(nodeId: String): NodeSummary?

    /** Asks the cloud whether the node is connected. */
    suspend fun isNodeOnline(nodeId: String): Boolean

    /** The node's time service, or null when it has none. */
    fun timeZoneTarget(nodeId: String): TimeZoneTarget?

    suspend fun setTimeZone(nodeId: String, target: TimeZoneTarget, timeZoneId: String, epochSeconds: Long)
}

/** Questions that only the user can answer. Each function suspends until there is an answer. */
interface ProvisioningPrompter {

    /**
     * Asks for the Wi-Fi network that all devices will use. The user picks it from the networks
     * that [source] finds, or types it if [source] cannot scan. [source] is connected and has a
     * session. Returns null if the user went back.
     */
    suspend fun askWifiCredentials(source: BatchDevice, hasWifiScan: Boolean): WifiCredentials?

    /**
     * Asks for the PoP of [device] when it is that device's turn. The device stays connected
     * meanwhile. [retry] is true if the device rejected the PoP that the user entered before.
     * Returns [PopAnswer.NoAnswer] if nobody answers within
     * [ProvisioningTimings.popAnswerTimeoutMs].
     */
    suspend fun askPop(device: BatchDevice, retry: Boolean): PopAnswer

    /**
     * Asks for the password of [ssid] again. [device] was refused with the current password, and
     * no device has joined with it yet, so it may be mistyped. A new password is used for this
     * device and for the remaining ones. The device stays connected meanwhile.
     */
    suspend fun askWifiPassword(device: BatchDevice, ssid: String): WifiPasswordAnswer
}

/** All delays and timeouts of a run, in one place so that tests can shorten them. */
data class ProvisioningTimings(
    val connectAttempts: Int = 2,
    val connectRetryDelayMs: Long = 1_500,
    /** Pause between closing one link and opening the next, for the BLE stack and the device. */
    val settleAfterDisconnectMs: Long = 1_000,
    /** Pause after Wi-Fi, before the first add-node request. ProvisionActivity waits as long. */
    val addNodeFirstDelayMs: Long = 5_000,
    val addNodeRetryDelayMs: Long = 5_000,
    val addNodeAttempts: Int = 7,
    val associationConfirmTimeoutMs: Long = 90_000,
    val nodeDetailsDelayMs: Long = 1_000,
    val nodeStatusPollMs: Long = 2_000,
    val nodeOnlineTimeoutMs: Long = 35_000,
    /**
     * How long a PoP question waits for an answer. If nobody answers in this time, the device is
     * skipped and the run goes on. So a run that nobody is watching does not stop at a device
     * that needs a PoP. The timer stops while the user decides whether to cancel, and starts over
     * each time the question is shown again.
     */
    val popAnswerTimeoutMs: Long = 90_000,
    /** How often the Wi-Fi reset is tried while the device refuses it, and the pause in between. */
    val wifiResetAttempts: Int = 3,
    val wifiResetRetryDelayMs: Long = 1_000,
    /** Pause before sending a refused password once more, if other devices have joined with it. */
    val wifiResendDelayMs: Long = 2_000,
    /** How long the check at the end of the run waits for the cloud to confirm a device. */
    val catchUpConfirmMs: Long = 1_000,
    /** How long the finished screen keeps waiting for late answers to add-node requests. */
    val followUpTimeoutMs: Long = 10 * 60_000,
)

/**
 * Connects to [device], and tries again if that fails: on Android, the first attempt often fails
 * with status 133. Returns null if every attempt failed. The link is closed then.
 */
suspend fun BleProvisioningPort.connectWithRetry(
    device: BatchDevice,
    timings: ProvisioningTimings,
    log: (String) -> Unit,
): DeviceCapabilities? {
    repeat(timings.connectAttempts) { attempt ->
        disconnect()
        kotlinx.coroutines.delay(if (attempt == 0) timings.settleAfterDisconnectMs else timings.connectRetryDelayMs)
        try {
            return connect(device.id)
        } catch (e: BleOperationException) {
            // No point retrying, or trying the next device, until Bluetooth is back on.
            if (e.kind == BleOperationException.Kind.BLUETOOTH_OFF) throw e
            log("${device.name}: connect attempt ${attempt + 1} failed: ${e.message}")
        }
    }
    disconnect()
    return null
}
