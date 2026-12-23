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

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.TimeZone
import java.util.UUID

/**
 * Sets up the selected devices one after another, all with the same Wi-Fi network. One pass over
 * the devices is called a "run".
 *
 * The provisioning library can handle only one device at a time, so the devices are set up in the
 * order in which the scan screen lists them. Each device is normally connected only once:
 * 1. Connect the devices in order until one is found that can be set up, and create a secure
 *    session with it. This is the "source" device: the user picks the network from its Wi-Fi
 *    scan, or types the network if the device cannot scan. The source device stays connected.
 * 2. Set up the source device first, and then each of the others. Each device goes through the
 *    same steps as in ProvisionActivity (session, node association, Wi-Fi, cloud confirmation,
 *    online check, time zone) before the next one is connected.
 *
 * If a device needs a PoP, the user is asked for it when it is that device's turn, while it is
 * connected, as in the single-device flow. If nobody answers in time, the device is skipped, so
 * the run also goes on when nobody is watching. Retry can set it up later.
 *
 * A Wi-Fi failure does not stop the run (see [sendWifi]). The user is asked in only one case: the
 * password was refused, and no device has joined the network with it yet, so it may be mistyped.
 * Devices that failed can be set up again with Retry.
 *
 * @param defaultPop the fixed PoP of this build, if any. It is tried before the user is asked.
 */
class MultiDeviceProvisioner(
    private val ble: BleProvisioningPort,
    private val cloud: CloudProvisioningPort,
    private val prompter: ProvisioningPrompter,
    devices: List<BatchDevice>,
    private val defaultPop: String? = null,
    private val timings: ProvisioningTimings = ProvisioningTimings(),
    private val timeZoneId: () -> String = { TimeZone.getDefault().id },
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    private val log: (String) -> Unit = androidLog,
) {

    private val _state = MutableStateFlow(RunState(devices.map { DeviceRow(it) }))
    val state: StateFlow<RunState> = _state.asStateFlow()

    /** The password that the user entered for the Wi-Fi network [RunState.ssid]. */
    private var password = ""

    /**
     * Credentials with which at least one device has joined the network. If another device is
     * refused with the same credentials later, the password is not the problem.
     */
    private val provenNetworks = HashSet<WifiCredentials>()

    /**
     * The credentials last sent to each device, by device id. If a device comes online, it has
     * joined the network with these credentials.
     */
    private val sentNetworks = HashMap<String, WifiCredentials>()

    /** The PoP that each device accepted, by device id. Retry uses it instead of asking again. */
    private val pops = HashMap<String, String>()

    /**
     * Devices that have used their one extra try with a refused password. Starting a device over
     * after a link drop does not give it another extra try, but Retry does.
     */
    private val resentAfterRefusal = HashSet<String>()

    @Volatile
    private var stopRequested = false
    private var bluetoothOff = false

    /** How far the current attempt to set up a device has got. */
    private class Attempt {
        /**
         * The device has the Wi-Fi credentials, or is about to be sent them. While this is true,
         * a cancel waits until the device is finished, and a dropped link does not start the
         * device over. If sending fails before anything was written, this is set back to false,
         * so that the device can still be started over.
         */
        @Volatile
        var wifiSent = false

        /** Challenge-response has already added the node to the user's account. */
        @Volatile
        var mapped = false

        /**
         * The link dropped while the user was answering the Wi-Fi password question. No request
         * was running then, so starting the device over does not use up its one restart.
         */
        @Volatile
        var droppedWhileAsking = false
    }

    /** The attempt that is running now, if any. */
    @Volatile
    private var currentAttempt: Attempt? = null

    /**
     * Whether the run can be cancelled right now without leaving a device half set up. This is
     * false while the current device has the Wi-Fi credentials or is about to be sent them, and
     * after challenge-response has added its node to the account.
     */
    val canStopNow: Boolean
        get() = currentAttempt?.let { !it.wifiSent && !it.mapped } ?: true

    /**
     * Stops the run after the current device is finished. If the run stopped after a device has
     * joined Wi-Fi but before the cloud has confirmed it, only a factory reset would help.
     */
    fun requestStop() {
        stopRequested = true
        _state.update { it.copy(stopping = true) }
    }

    /** Puts every retryable device back in the queue. Returns false if there is none. */
    fun prepareRetry(): Boolean {
        if (_state.value.retryable == 0 || _state.value.cancelled) return false
        _state.update { s -> s.copy(rows = s.rows.map { if (it.isRetryable) DeviceRow(it.device) else it }) }
        return true
    }

    /**
     * Sets up every queued device, until each one has a final stage. Cancelling the coroutine
     * stops the run at once and closes the link. After [prepareRetry], call this again to set up
     * the devices that were put back in the queue.
     */
    suspend fun run() {
        stopRequested = false
        bluetoothOff = false
        _state.update { it.copy(finished = false, stopping = false) }
        try {
            if (_state.value.ssid == null) {
                val credentials = chooseNetwork() ?: return
                password = credentials.password
                _state.update { it.copy(ssid = credentials.ssid) }
            }

            // Set up the devices in list order. If the network was chosen just now, the source
            // device comes first, because every device above it is already done. It keeps its
            // link and its session.
            val queue = _state.value.rows.filter { it.stage == DeviceStage.QUEUED }.map { it.device }
            for (device in queue) {
                provision(device)
            }

            if (!stopRequested) {
                catchUp()
            }
        } finally {
            ble.disconnect()
            // Some devices may not have had their turn, because the run was stopped or Bluetooth
            // was turned off. Say so on their cards. Otherwise the finished screen would still
            // show them with a spinner or as "Waiting".
            val leftover = if (bluetoothOff) DeviceIssue.BLUETOOTH_OFF else DeviceIssue.STOPPED
            val leftoverStage = if (bluetoothOff) DeviceStage.FAILED else DeviceStage.SKIPPED
            _state.update { s ->
                s.copy(
                    rows = s.rows.map { if (it.stage.isFinal) it else it.copy(stage = leftoverStage, issue = leftover) },
                    finished = true,
                    stopping = false,
                )
            }
        }
    }

    // ---- Step 1: find the source device and ask for the network ----------------------------

    /**
     * Finds the source device and asks the user for the network. Returns null if no device can be
     * set up, or if the user went back without choosing a network.
     */
    private suspend fun chooseNetwork(): WifiCredentials? {
        val source = findSource() ?: return null
        val hasWifiScan = ble.connectedCapabilities()?.let { CapabilityRules.assess(it).hasWifiScan } ?: false
        val credentials = prompter.askWifiCredentials(source, hasWifiScan)
        if (credentials == null) {
            _state.update { it.copy(cancelled = true) }
            return null
        }
        // Put the source device back in the queue. It is set up first and keeps its session.
        set(source, DeviceStage.QUEUED)
        return credentials
    }

    /**
     * Connects the queued devices in list order until one can be set up, and creates a session
     * with it. If it needs a PoP, the user is asked for it. By then, every device above it is
     * done (not reachable, not supported or skipped), so this device is set up first.
     */
    private suspend fun findSource(): BatchDevice? {
        for (row in _state.value.rows) {
            if (row.stage != DeviceStage.QUEUED) continue
            val device = row.device
            if (bluetoothOff) {
                finish(device, DeviceStage.FAILED, DeviceIssue.BLUETOOTH_OFF)
                continue
            }
            try {
                val caps = connectOrNull(device)
                if (caps == null) {
                    // One unreachable device must not stop the others. Retry can set it up later.
                    finish(device, DeviceStage.FAILED, DeviceIssue.CONNECTION_FAILED)
                    continue
                }
                val assessment = CapabilityRules.assess(caps)
                val skipReason = DeviceIssue.forEligibility(assessment.eligibility)
                if (skipReason != null) {
                    ble.disconnect()
                    finish(device, DeviceStage.SKIPPED, skipReason)
                    continue
                }
                if (secure(device, assessment)) {
                    set(device, DeviceStage.READY)
                    return device
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BleOperationException) {
                ble.disconnect()
                if (e.kind == BleOperationException.Kind.BLUETOOTH_OFF) bluetoothOff = true
                finish(device, DeviceStage.FAILED, issueFor(e))
            }
        }
        return null
    }

    // ---- Step 2: set up one device ----------------------------------------------------------

    private suspend fun provision(device: BatchDevice) {
        if (bluetoothOff) return finish(device, DeviceStage.FAILED, DeviceIssue.BLUETOOTH_OFF)
        if (stopRequested) {
            if (ble.connectedDeviceId == device.id) ble.disconnect()
            return finish(device, DeviceStage.SKIPPED, DeviceIssue.STOPPED)
        }

        var restarted = false
        resentAfterRefusal -= device.id
        while (true) {
            val attempt = Attempt()
            currentAttempt = attempt
            try {
                return provisionOnce(device, attempt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: BleOperationException) {
                log("${device.name}: BLE ${e.kind}: ${e.message}")
                ble.disconnect()
                if (e.kind == BleOperationException.Kind.BLUETOOTH_OFF) {
                    bluetoothOff = true
                    return finish(device, DeviceStage.FAILED, DeviceIssue.BLUETOOTH_OFF)
                }
                // If the link drops before the credentials are sent, nothing is lost: the device
                // still waits to be provisioned. So start it over, but only once. A drop while
                // the user was answering a question does not count.
                val free = attempt.droppedWhileAsking
                if (!attempt.wifiSent && (free || !restarted) && e.kind != BleOperationException.Kind.FAILED) {
                    if (!free) restarted = true
                    log("${device.name}: starting over")
                    continue
                }
                return failAfter(device, attempt, issueFor(e))
            } catch (e: Exception) {
                log("${device.name}: unexpected failure: $e")
                ble.disconnect()
                return failAfter(device, attempt, DeviceIssue.UNEXPECTED)
            } finally {
                currentAttempt = null
            }
        }
    }

    private suspend fun provisionOnce(device: BatchDevice, attempt: Attempt) {

        // 1. Connect, unless this is the source device. That one is already connected and has a
        // session, which was created with its PoP if it needed one.
        val isSource = ble.connectedDeviceId == device.id
        val caps: DeviceCapabilities = if (isSource) {
            ble.connectedCapabilities()
                ?: throw BleOperationException(BleOperationException.Kind.LINK_LOST, "Source device gone")
        } else {
            connectOrNull(device) ?: return fail(device, DeviceIssue.CONNECTION_FAILED)
        }

        val assessment = CapabilityRules.assess(caps)
        DeviceIssue.forEligibility(assessment.eligibility)?.let { reason ->
            ble.disconnect()
            return finish(device, DeviceStage.SKIPPED, reason)
        }

        // 2. Create the secure session. If the device needs a PoP, the user is asked for it now.
        if (!isSource && !secure(device, assessment)) return

        // The user cancelled while this device was connecting. Its setup has not started yet, so
        // stop here.
        if (stopRequested) {
            ble.disconnect()
            return finish(device, DeviceStage.SKIPPED, DeviceIssue.STOPPED)
        }

        // 3. Associate the node with the user. As in ProvisionActivity, this uses
        // challenge-response if the firmware supports it, or else cloud_user_assoc.
        set(device, DeviceStage.ASSOCIATING)
        val secretKey = UUID.randomUUID().toString()
        val nodeId = try {
            if (assessment.challengeResponse) {
                val challenge = cloud.initiateChallenge()
                val signed = ble.signChallenge(challenge.challenge)
                cloud.verifyChallenge(challenge.requestId, signed.nodeId, signed.signatureHex)
                attempt.mapped = true
                signed.nodeId
            } else {
                ble.associateUser(cloud.userId, secretKey)
            }
        } catch (e: CloudCallException) {
            log("${device.name}: association failed: ${e.message}")
            return fail(device, DeviceIssue.ASSOCIATION_FAILED)
        } catch (e: BleOperationException) {
            if (e.kind != BleOperationException.Kind.FAILED) throw e
            return fail(device, DeviceIssue.ASSOCIATION_FAILED)
        }
        _state.update { s -> s.copy(rows = s.rows.map { if (it.device.id == device.id) it.copy(nodeId = nodeId) else it }) }

        // 4. Send the Wi-Fi credentials. If the user has cancelled, stop before that, unless the
        // node is already on the account: it would then stay there without Wi-Fi.
        if (stopRequested && !attempt.mapped) {
            ble.disconnect()
            return finish(device, DeviceStage.SKIPPED, DeviceIssue.STOPPED)
        }
        val wifiConfirmed = sendWifi(device, attempt) ?: return
        // The remaining steps need only the cloud, so close the Bluetooth link now.
        ble.disconnect()

        // 5. Add the node in the cloud and wait for the confirmation. With challenge-response,
        // the node was already added in step 3.
        if (!assessment.challengeResponse) {
            set(device, DeviceStage.CONFIRMING_ASSOCIATION)
            delay(timings.addNodeFirstDelayMs)
            if (!addNodeWithRetries(device, nodeId, secretKey)) {
                return finish(device, DeviceStage.FAILED, DeviceIssue.ADD_NODE_FAILED)
            }
            when (cloud.awaitNodeAdded(nodeId, timings.associationConfirmTimeoutMs)) {
                AddNodeOutcome.CONFIRMED -> Unit
                AddNodeOutcome.TIMED_OUT -> return finish(device, DeviceStage.FAILED, DeviceIssue.ASSOCIATION_TIMED_OUT)
                null -> return finish(device, DeviceStage.WARNING, DeviceIssue.ASSOCIATION_PENDING)
            }
        }

        // 6. Check that the node is online and set its time zone, as ProvisionActivity does.
        set(device, DeviceStage.SETTING_UP)
        setUpNode(
            device, nodeId, wifiConfirmed, timings.nodeOnlineTimeoutMs,
            reloadWhenOnline = assessment.challengeResponse,
        )
    }

    private suspend fun connectOrNull(device: BatchDevice): DeviceCapabilities? {
        set(device, DeviceStage.CONNECTING)
        return ble.connectWithRetry(device, timings, log)
    }

    /**
     * Creates the secure session with the connected device.
     *
     * @return false if the device cannot go on: it rejected the session, it was skipped (by the
     * user, or because nobody answered in time), or it could not be reached again.
     */
    private suspend fun secure(device: BatchDevice, assessment: DeviceAssessment): Boolean {
        if (assessment.needsPop) return createSessionWithPop(device)
        set(device, DeviceStage.SECURING)
        try {
            ble.createSession(null)
        } catch (e: SessionRejectedException) {
            fail(device, DeviceIssue.SESSION_FAILED)
            return false
        }
        return true
    }

    /**
     * Creates the session with a PoP: the one that the device accepted before (on Retry), or else
     * the fixed PoP of this build. If there is neither, or if the device rejects it, the user is
     * asked for the PoP while the device stays connected. If nobody answers in time
     * ([PopAnswer.NoAnswer]), the device is skipped, and Retry can set it up later.
     *
     * Bluedroid firmware does not answer a wrong PoP with an error, but drops the link. So a link
     * that is lost here counts as a rejected PoP, and the device is connected again.
     *
     * @return false if the device was skipped or could not be reached again.
     */
    private suspend fun createSessionWithPop(device: BatchDevice): Boolean {
        val buildPop = defaultPop?.takeIf { it.isNotEmpty() }
        var pop = pops[device.id] ?: buildPop
        var userPopRejected = false
        while (true) {
            val typed = pop == null
            val tried = pop ?: run {
                set(device, DeviceStage.WAITING_FOR_POP)
                val answer = when (val reply = prompter.askPop(device, userPopRejected)) {
                    is PopAnswer.Entered -> reply.pop
                    PopAnswer.Skip -> {
                        ble.disconnect()
                        finish(device, DeviceStage.SKIPPED, DeviceIssue.SKIPPED_BY_USER)
                        return false
                    }
                    PopAnswer.NoAnswer -> {
                        // Nobody answered in time. The run goes on, and Retry asks again.
                        log("${device.name}: PoP not entered in time")
                        ble.disconnect()
                        finish(device, DeviceStage.SKIPPED, DeviceIssue.POP_UNANSWERED)
                        return false
                    }
                }
                // The link may have dropped while the user was looking for the PoP. In that case,
                // connect again. The device has not seen this PoP yet, so the drop does not mean
                // that the PoP is wrong.
                if (!ble.isLinkUp() && connectOrNull(device) == null) {
                    fail(device, DeviceIssue.CONNECTION_FAILED)
                    return false
                }
                answer
            }
            set(device, DeviceStage.SECURING)
            try {
                ble.createSession(tried)
                pops[device.id] = tried
                return true
            } catch (e: SessionRejectedException) {
                log("${device.name}: PoP rejected")
            } catch (e: BleOperationException) {
                if (e.kind == BleOperationException.Kind.BLUETOOTH_OFF) throw e
                log("${device.name}: link lost while securing: ${e.message}")
                if (connectOrNull(device) == null) {
                    fail(device, DeviceIssue.CONNECTION_FAILED)
                    return false
                }
            }
            pops.remove(device.id)
            // Say that the PoP was incorrect only if the user entered it, not if it was the fixed
            // PoP of this build.
            userPopRejected = typed || tried != buildPop
            pop = null
        }
    }

    /**
     * Sends the Wi-Fi credentials to the device and waits for the result.
     *
     * If the device cannot join the network, its Wi-Fi state is reset, as in ProvisionActivity.
     * It then stays in provisioning mode, so a scan can find it and it accepts new credentials.
     * What happens next depends on the failure. The user is asked only in the first case:
     * - The password was refused, and no device has joined with it yet. The user may have
     *   mistyped it, so they are asked for it again.
     * - The password was refused, but another device has joined with it, so it is right. The
     *   router may have refused it only for a moment, so it is sent once more. If it is refused
     *   again, the device fails.
     * - The network was not found, or there was any other failure. The device fails at once, and
     *   the user can set it up later with Retry or in a new run.
     * - The user has already asked to cancel. The device fails at once, whatever the reason is.
     *
     * @return true if the device confirmed that it joined the network, false if the result is not
     * known, or null if the device failed and is finished.
     */
    private suspend fun sendWifi(device: BatchDevice, attempt: Attempt): Boolean? {
        while (true) {
            val network = runNetwork ?: return null
            set(device, DeviceStage.SENDING_WIFI)
            attempt.wifiSent = true
            sentNetworks[device.id] = network
            val result = try {
                ble.provisionWifi(network.ssid, network.password) { set(device, DeviceStage.CONFIRMING_WIFI) }
            } catch (e: BleOperationException) {
                // This is thrown only if nothing was sent, for example because the link was
                // already down. So the device can still be started over.
                attempt.wifiSent = false
                throw e
            } catch (e: SessionRejectedException) {
                // The library had to create a session first, and that failed. So nothing was sent
                // here either.
                attempt.wifiSent = false
                ble.disconnect()
                failAfter(device, attempt, DeviceIssue.SESSION_FAILED)
                return null
            }
            val issue = when (result) {
                WifiResult.CONNECTED -> {
                    provenNetworks += network
                    return true
                }
                WifiResult.UNCONFIRMED -> return false
                WifiResult.CONFIG_FAILED -> {
                    ble.disconnect()
                    failAfter(device, attempt, DeviceIssue.WIFI_CONFIG_FAILED)
                    return null
                }
                WifiResult.AUTH_FAILED -> DeviceIssue.WIFI_AUTH_FAILED
                WifiResult.NETWORK_NOT_FOUND -> DeviceIssue.WIFI_NETWORK_NOT_FOUND
                WifiResult.FAILED_UNKNOWN -> DeviceIssue.WIFI_FAILED
            }

            val reset = try {
                resetWifiPatiently()
            } catch (e: BleOperationException) {
                // The link dropped, or the device stopped answering. Nothing more can be sent.
                ble.disconnect()
                failAfter(device, attempt, issue)
                return null
            }
            if (!reset) {
                // Some firmware resets itself after a failed join, and then refuses the app's
                // reset (network_provisioning before 1.2.1, with app_network's default reset on
                // failure). It still accepts new credentials, so treat it as reset.
                log("${device.name}: Wi-Fi reset refused")
            }
            val passwordRefused = issue == DeviceIssue.WIFI_AUTH_FAILED && !stopRequested
            when {
                passwordRefused && network !in provenNetworks -> {
                    // No device has joined with this password yet, so it may be mistyped. This
                    // device has not joined either, so a cancel while the question is open leaves
                    // nothing half set up.
                    attempt.wifiSent = false
                    set(device, DeviceStage.WAITING_FOR_PASSWORD)
                    when (val answer = prompter.askWifiPassword(device, network.ssid)) {
                        is WifiPasswordAnswer.Retry -> {
                            password = answer.password
                            // The link may have dropped while the user decided.
                            attempt.droppedWhileAsking = !ble.isLinkUp()
                        }
                        WifiPasswordAnswer.Skip -> {
                            ble.disconnect()
                            failAfter(device, attempt, issue)
                            return null
                        }
                        WifiPasswordAnswer.StopAll -> {
                            requestStop()
                            ble.disconnect()
                            failAfter(device, attempt, issue)
                            return null
                        }
                    }
                }
                passwordRefused && device.id !in resentAfterRefusal -> {
                    resentAfterRefusal += device.id
                    log("${device.name}: a password other devices joined with was refused; sending it once more")
                    // During this pause, the card still says that the device is joining. So
                    // wifiSent stays true, and a cancel waits for this device to finish.
                    delay(timings.wifiResendDelayMs)
                    if (stopRequested) {
                        ble.disconnect()
                        failAfter(device, attempt, issue)
                        return null
                    }
                }
                else -> {
                    // The device stays in provisioning mode, so Retry can set it up later. The
                    // run goes on.
                    ble.disconnect()
                    failAfter(device, attempt, issue)
                    return null
                }
            }
        }
    }

    /**
     * Resets the Wi-Fi state of the device after a failed join. Firmware that is still retrying
     * the join refuses the reset for a moment, so the reset is tried a few times. Returns false
     * if the device refused it every time.
     */
    private suspend fun resetWifiPatiently(): Boolean {
        repeat(timings.wifiResetAttempts - 1) {
            if (ble.resetWifi()) return true
            delay(timings.wifiResetRetryDelayMs)
        }
        return ble.resetWifi()
    }

    /** The chosen network with its current password. Null until the user has chosen a network. */
    private val runNetwork: WifiCredentials?
        get() = _state.value.ssid?.let { WifiCredentials(it, password) }

    /**
     * Waits for the node to come online, then sets its time zone.
     *
     * @param reloadWhenOnline whether to load the node details again once the node is online.
     * With challenge-response, the node is added to the account before it joins Wi-Fi. So its
     * first details can still be from an earlier setup (a factory-reset or second-hand device),
     * and not what the device reports now.
     */
    private suspend fun setUpNode(
        device: BatchDevice,
        nodeId: String,
        wifiConfirmed: Boolean,
        onlineWaitMs: Long,
        reloadWhenOnline: Boolean = false,
    ) {
        try {
            cloud.refreshNodeDetails(nodeId)
        } catch (e: CloudCallException) {
            log("${device.name}: node details failed, checking status anyway")
        }
        showSummary(device, nodeId)
        delay(timings.nodeDetailsDelayMs)
        val online = waitUntilOnline(nodeId, onlineWaitMs)
        if (online && reloadWhenOnline) {
            // The node sends its parameters when it connects. Give them time to reach the cloud.
            delay(timings.nodeDetailsDelayMs)
            try {
                cloud.refreshNodeDetails(nodeId)
            } catch (e: CloudCallException) {
                log("${device.name}: node details reload failed")
            }
        }
        // If the node was not connected before, its first details had no config. The online check
        // has loaded the details again since then, so update the card.
        showSummary(device, nodeId)
        if (!online) {
            val issue = if (wifiConfirmed) DeviceIssue.NODE_OFFLINE else DeviceIssue.WIFI_UNCONFIRMED
            return finish(device, DeviceStage.WARNING, issue)
        }
        sentNetworks[device.id]?.let { provenNetworks += it }
        cloud.timeZoneTarget(nodeId)?.let { target ->
            try {
                cloud.setTimeZone(nodeId, target, timeZoneId(), nowEpochSeconds())
            } catch (e: CloudCallException) {
                return finish(device, DeviceStage.WARNING, DeviceIssue.TIME_ZONE_FAILED)
            }
        }
        return finish(device, DeviceStage.SUCCESS, null)
    }

    /**
     * Checks some devices once more at the end of the run: those that the cloud had not
     * confirmed, or that were not online, when their turn ended. They may be ready by now, and
     * they still need their node details and their time zone.
     */
    private suspend fun catchUp() {
        val pending = _state.value.rows.filter {
            it.stage == DeviceStage.WARNING && it.nodeId != null && it.issue in CATCH_UP_ISSUES
        }
        for (row in pending) {
            if (stopRequested) return
            val nodeId = row.nodeId ?: continue
            val previous = row.issue
            if (previous == DeviceIssue.ASSOCIATION_PENDING) {
                when (cloud.awaitNodeAdded(nodeId, timings.catchUpConfirmMs)) {
                    AddNodeOutcome.CONFIRMED -> Unit
                    AddNodeOutcome.TIMED_OUT -> {
                        finish(row.device, DeviceStage.FAILED, DeviceIssue.ASSOCIATION_TIMED_OUT)
                        continue
                    }
                    null -> continue
                }
            }
            // The card keeps its warning during this check. With an active stage, a cancel now
            // would show the device as "Not set up", although it is on the account.
            try {
                setUpNode(row.device, nodeId, previous != DeviceIssue.WIFI_UNCONFIRMED, onlineWaitMs = 0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("${row.device.name}: catch-up failed: $e")
            }
            // The node is still not online, so keep the result of the device's own turn.
            val now = rowOf(row.device)
            if (now.stage != DeviceStage.SUCCESS && now.issue != DeviceIssue.TIME_ZONE_FAILED) {
                finish(row.device, DeviceStage.WARNING, previous)
            }
        }
    }

    /**
     * After the run, keeps waiting for the devices that the cloud has not confirmed yet, as the
     * single-device screen does. When the cloud confirms a device, its setup is finished (node
     * details, time zone). Ends when it is cancelled, or after [timeoutMs].
     */
    suspend fun followUpPending(timeoutMs: Long = timings.followUpTimeoutMs) = coroutineScope {
        val pending = _state.value.rows.filter {
            it.stage == DeviceStage.WARNING && it.issue == DeviceIssue.ASSOCIATION_PENDING && it.nodeId != null
        }
        for (row in pending) {
            val nodeId = row.nodeId ?: continue
            launch {
                when (cloud.awaitNodeAdded(nodeId, timeoutMs)) {
                    AddNodeOutcome.CONFIRMED -> try {
                        setUpNode(row.device, nodeId, wifiConfirmed = true, onlineWaitMs = timings.nodeOnlineTimeoutMs)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("${row.device.name}: follow-up failed: $e")
                    }
                    AddNodeOutcome.TIMED_OUT -> finish(row.device, DeviceStage.FAILED, DeviceIssue.ASSOCIATION_TIMED_OUT)
                    null -> Unit
                }
            }
        }
    }

    private suspend fun addNodeWithRetries(device: BatchDevice, nodeId: String, secretKey: String): Boolean {
        for (attempt in 1..timings.addNodeAttempts) {
            try {
                cloud.addNode(nodeId, secretKey)
                return true
            } catch (e: CloudCallException) {
                log("${device.name}: add node attempt $attempt failed: ${e.message}")
                if (attempt < timings.addNodeAttempts) delay(timings.addNodeRetryDelayMs)
            }
        }
        return false
    }

    private suspend fun waitUntilOnline(nodeId: String, timeoutMs: Long): Boolean {
        var waited = 0L
        while (true) {
            try {
                if (cloud.isNodeOnline(nodeId)) return true
            } catch (e: CloudCallException) {
                log("Node status failed: ${e.message}")
            }
            if (waited >= timeoutMs) return false
            delay(timings.nodeStatusPollMs)
            waited += timings.nodeStatusPollMs
        }
    }

    private fun rowOf(device: BatchDevice): DeviceRow = _state.value.rows.first { it.device.id == device.id }

    /** Shows the names and types of the node's devices on the card, once its details are known. */
    private fun showSummary(device: BatchDevice, nodeId: String) {
        val summary = cloud.nodeSummary(nodeId) ?: return
        _state.update { s ->
            s.copy(rows = s.rows.map { if (it.device.id == device.id) it.copy(summary = summary) else it })
        }
    }

    private fun set(device: BatchDevice, stage: DeviceStage) {
        _state.update { s ->
            s.copy(rows = s.rows.map {
                if (it.device.id == device.id) it.copy(stage = stage, issue = null, wifiIssue = null) else it
            })
        }
    }

    private fun finish(device: BatchDevice, stage: DeviceStage, issue: DeviceIssue?, wifiIssue: DeviceIssue? = null) {
        log("${device.name}: $stage ${issue ?: ""} ${wifiIssue ?: ""}")
        _state.update { s ->
            s.copy(rows = s.rows.map {
                if (it.device.id == device.id) it.copy(stage = stage, issue = issue, wifiIssue = wifiIssue) else it
            })
        }
    }

    private fun fail(device: BatchDevice, issue: DeviceIssue) {
        ble.disconnect()
        finish(device, DeviceStage.FAILED, issue)
    }

    /**
     * Ends a device that failed. If challenge-response has already added its node to the account,
     * the card must say that, together with the reason, instead of only "failed".
     */
    private fun failAfter(device: BatchDevice, attempt: Attempt, issue: DeviceIssue) {
        if (attempt.mapped) {
            finish(device, DeviceStage.WARNING, DeviceIssue.ADDED_WITHOUT_WIFI, wifiIssue = issue)
        } else {
            finish(device, DeviceStage.FAILED, issue)
        }
    }

    private fun issueFor(e: BleOperationException): DeviceIssue = when (e.kind) {
        BleOperationException.Kind.LINK_LOST -> DeviceIssue.DISCONNECTED
        BleOperationException.Kind.TIMED_OUT -> DeviceIssue.TIMED_OUT
        BleOperationException.Kind.FAILED -> DeviceIssue.UNEXPECTED
        BleOperationException.Kind.BLUETOOTH_OFF -> DeviceIssue.BLUETOOTH_OFF
    }

    companion object {
        private const val TAG = "MultiDeviceProvisioner"

        /** The default log function. It writes to the Android log, and JVM tests pass their own. */
        val androidLog: (String) -> Unit = { message -> Log.d(TAG, message) }

        private val CATCH_UP_ISSUES = setOf(
            DeviceIssue.ASSOCIATION_PENDING,
            DeviceIssue.NODE_OFFLINE,
            DeviceIssue.WIFI_UNCONFIRMED,
        )
    }
}
