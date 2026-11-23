package com.espressif.ui.multiprovision

import com.espressif.AppConstants
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MultiDeviceProvisionerTest {

    // ---- fakes ----------------------------------------------------------------------------

    private class FakeDevice(
        val caps: DeviceCapabilities,
        val nodeId: String,
        var connectFailures: Int = 0,
        /** Tests change this between two runs, as if the device was reset and got another PoP. */
        var pop: String? = null,
        /** Bluedroid firmware drops the link on a wrong PoP instead of answering. */
        val dropLinkOnWrongPop: Boolean = false,
        val wifiResults: ArrayDeque<WifiResult> = ArrayDeque(listOf(WifiResult.CONNECTED)),
        /** False: the device refuses every Wi-Fi reset. */
        val resetOk: Boolean = true,
        /** How many Wi-Fi resets the device refuses before it accepts one. */
        var resetRefusals: Int = 0,
        /** Operation during which the device drops the link, and how many times it does. */
        val loseLinkDuring: String? = null,
        var linkLosses: Int = 1,
        /** Holds the Wi-Fi request open until completed. */
        val wifiGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
    )

    private class FakeBle(val devices: Map<String, FakeDevice>) : BleProvisioningPort {
        val ops = mutableListOf<String>()
        val passwords = mutableListOf<String>()
        /** Credentials that reached a device, as "device:ssid/password". */
        val sent = mutableListOf<String>()
        var bluetoothOffFrom: String? = null
        override var connectedDeviceId: String? = null
        /**
         * The link dropped while no request was running. As in the real port, the connected id
         * stays set. Only isLinkUp() and the next request notice the drop.
         */
        var linkDown = false

        private val current: FakeDevice
            get() {
                val id = connectedDeviceId ?: throw BleOperationException(BleOperationException.Kind.LINK_LOST, "none")
                if (linkDown) {
                    // The real port checks the link before a request; nothing reaches the device.
                    connectedDeviceId = null
                    throw BleOperationException(BleOperationException.Kind.LINK_LOST, "link to $id is down")
                }
                return devices.getValue(id)
            }

        override fun connectedCapabilities() = connectedDeviceId?.let { devices.getValue(it).caps }

        override fun isLinkUp() = connectedDeviceId != null && !linkDown && bluetoothOffFrom != "*"

        override suspend fun connect(deviceId: String): DeviceCapabilities {
            if (bluetoothOffFrom == deviceId) bluetoothOffFrom = "*"
            if (bluetoothOffFrom == "*") throw BleOperationException(BleOperationException.Kind.BLUETOOTH_OFF, "off")
            ops += "connect:$deviceId"
            val device = devices.getValue(deviceId)
            if (device.connectFailures > 0) {
                device.connectFailures--
                throw BleOperationException(BleOperationException.Kind.LINK_LOST, "133")
            }
            connectedDeviceId = deviceId
            linkDown = false
            return device.caps
        }

        private fun maybeLoseLink(op: String) {
            val device = current
            if (device.loseLinkDuring == op && device.linkLosses > 0) {
                device.linkLosses--
                connectedDeviceId = null
                throw BleOperationException(BleOperationException.Kind.LINK_LOST, "gone during $op")
            }
        }

        override suspend fun createSession(pop: String?) {
            ops += "session:$connectedDeviceId:${pop ?: "-"}"
            val device = current
            if (device.pop != null && device.pop != pop) {
                if (device.dropLinkOnWrongPop) {
                    connectedDeviceId = null
                    throw BleOperationException(BleOperationException.Kind.LINK_LOST, "closed")
                }
                throw SessionRejectedException("wrong pop")
            }
        }

        override suspend fun associateUser(userId: String, secretKey: String): String {
            ops += "associate:$connectedDeviceId"
            maybeLoseLink("associate")
            return current.nodeId
        }

        override suspend fun signChallenge(challenge: String): SignedChallenge {
            ops += "sign:$connectedDeviceId"
            maybeLoseLink("sign")
            return SignedChallenge(current.nodeId, "abcd")
        }

        override suspend fun provisionWifi(ssid: String, password: String, onApplied: () -> Unit): WifiResult {
            ops += "wifi:$connectedDeviceId"
            // The real port checks the link before writing anything.
            maybeLoseLink("wifi")
            passwords += password
            sent += "$connectedDeviceId:$ssid/$password"
            current.wifiGate?.await()
            onApplied()
            return current.wifiResults.removeFirstOrNull() ?: WifiResult.CONNECTED
        }

        override suspend fun resetWifi(): Boolean {
            ops += "reset:$connectedDeviceId"
            maybeLoseLink("reset")
            val device = current
            if (device.resetRefusals > 0) {
                device.resetRefusals--
                return false
            }
            return device.resetOk
        }

        /** Called with the device's id just before its link is closed. */
        var onDisconnect: (String) -> Unit = {}

        override fun disconnect() {
            connectedDeviceId?.let {
                ops += "disconnect:$it"
                onDisconnect(it)
            }
            connectedDeviceId = null
            linkDown = false
        }
    }

    private class FakeCloud : CloudProvisioningPort {
        override val userId = "user-1"
        val ops = mutableListOf<String>()
        val addNodeFailures = mutableMapOf<String, Int>()
        /** Answers of awaitNodeAdded per node, in call order; CONFIRMED once they run out. */
        val confirmations = mutableMapOf<String, ArrayDeque<AddNodeOutcome?>>()
        /** How many more online checks answer "offline", by node id. */
        val offlineChecks = mutableMapOf<String, Int>()
        val timeZones = mutableMapOf<String, TimeZoneTarget>()
        val timeZoneFailures = mutableSetOf<String>()
        var failInitiate = false
        var onAddNode: (String) -> Unit = {}

        override suspend fun initiateChallenge(): Challenge {
            ops += "initiate"
            if (failInitiate) throw CloudCallException("down")
            return Challenge("req-1", "challenge")
        }

        override suspend fun verifyChallenge(requestId: String, nodeId: String, signatureHex: String) {
            ops += "verify:$nodeId"
        }

        override suspend fun addNode(nodeId: String, secretKey: String) {
            ops += "add:$nodeId"
            onAddNode(nodeId)
            val left = addNodeFailures[nodeId] ?: 0
            if (left > 0) {
                addNodeFailures[nodeId] = left - 1
                throw CloudCallException("busy")
            }
        }

        override suspend fun awaitNodeAdded(nodeId: String, timeoutMs: Long): AddNodeOutcome? {
            val queue = confirmations[nodeId] ?: return AddNodeOutcome.CONFIRMED
            return if (queue.isEmpty()) AddNodeOutcome.CONFIRMED else queue.removeFirst()
        }

        /** Each node's summary once its details include the config. By default, one light. */
        val summaries = mutableMapOf<String, NodeSummary?>()

        /**
         * Records from an earlier setup, by node id. The cloud returns such a record as the
         * node's details until the node is back online.
         */
        val previousRecords = mutableMapOf<String, NodeSummary>()

        /** How many more times a node's details are loaded without its config, by node id. */
        val detailsWithoutConfig = mutableMapOf<String, Int>()

        /** The summary of the details last loaded per node, as the app's node list holds them. */
        private val loaded = mutableMapOf<String, NodeSummary?>()
        private val reportedOnline = mutableSetOf<String>()

        override suspend fun refreshNodeDetails(nodeId: String) {
            ops += "details:$nodeId"
            val previous = previousRecords[nodeId]
            if (previous != null && nodeId !in reportedOnline) {
                loaded[nodeId] = previous
                return
            }
            val left = detailsWithoutConfig[nodeId] ?: 0
            if (left > 0) {
                detailsWithoutConfig[nodeId] = left - 1
                return
            }
            loaded[nodeId] = if (nodeId in summaries) {
                summaries[nodeId]
            } else {
                NodeSummary(null, listOf(NodeSummary.DeviceInfo("Light $nodeId", AppConstants.ESP_DEVICE_LIGHT_BULB)))
            }
        }

        override fun nodeSummary(nodeId: String): NodeSummary? = loaded[nodeId]

        override suspend fun isNodeOnline(nodeId: String): Boolean {
            // Like the real port: a node missing from the list has its details loaded again,
            // and cannot be reported online without them.
            if (nodeId !in loaded) {
                refreshNodeDetails(nodeId)
                if (nodeId !in loaded) return false
            }
            val left = offlineChecks[nodeId] ?: 0
            if (left > 0) {
                offlineChecks[nodeId] = left - 1
                return false
            }
            reportedOnline += nodeId
            return true
        }

        override fun timeZoneTarget(nodeId: String) = timeZones[nodeId]

        override suspend fun setTimeZone(nodeId: String, target: TimeZoneTarget, timeZoneId: String, epochSeconds: Long) {
            ops += "tz:$nodeId:${target.serviceName}.${target.tzParamName}=$timeZoneId@$epochSeconds"
            if (nodeId in timeZoneFailures) throw CloudCallException("tz")
        }
    }

    private class FakePrompter(
        val network: WifiCredentials? = WifiCredentials("HomeWiFi", "secret123"),
        /** Answers to the PoP questions, in the order they are asked; null skips the device. */
        pops: List<String?> = emptyList(),
        /** Answers to the Wi-Fi password questions, in the order they are asked. */
        passwordAnswers: List<WifiPasswordAnswer> = emptyList(),
    ) : ProvisioningPrompter {
        val popAnswers = ArrayDeque(pops)
        val wifiPasswordAnswers = ArrayDeque(passwordAnswers)
        val asked = mutableListOf<String>()

        override suspend fun askWifiCredentials(source: BatchDevice, hasWifiScan: Boolean): WifiCredentials? {
            asked += "network:${source.id}:$hasWifiScan"
            return network
        }

        override suspend fun askPop(device: BatchDevice, retry: Boolean): PopAnswer {
            asked += "pop:${device.id}:$retry"
            return popAnswers.removeFirst()?.let { PopAnswer.Entered(it) } ?: PopAnswer.Skip
        }

        override suspend fun askWifiPassword(device: BatchDevice, ssid: String): WifiPasswordAnswer {
            asked += "password:${device.id}:$ssid"
            return wifiPasswordAnswers.removeFirst()
        }
    }

    // ---- helpers --------------------------------------------------------------------------

    private val noPop = DeviceCapabilities(listOf("wifi_scan", "no_pop"), securityType = AppConstants.SEC_TYPE_1)
    private val noPopNoScan = DeviceCapabilities(listOf("wifi_prov", "no_pop"), securityType = AppConstants.SEC_TYPE_1)
    private val withPop = DeviceCapabilities(listOf("wifi_scan"), securityType = AppConstants.SEC_TYPE_1)
    private val chResp = DeviceCapabilities(listOf("wifi_scan", "no_pop"), rmakerExtraCaps = listOf("ch_resp"), securityType = AppConstants.SEC_TYPE_1)
    private val claiming = DeviceCapabilities(listOf("wifi_scan", "no_pop"), rmakerCaps = listOf("claim"), securityType = AppConstants.SEC_TYPE_1)
    private val thread = DeviceCapabilities(listOf("thread_scan", "no_pop"), securityType = AppConstants.SEC_TYPE_1)

    private fun engine(
        ble: FakeBle,
        cloud: FakeCloud = FakeCloud(),
        prompter: ProvisioningPrompter = FakePrompter(),
        defaultPop: String? = null,
    ) = MultiDeviceProvisioner(
        ble = ble,
        cloud = cloud,
        prompter = prompter,
        devices = ble.devices.keys.map { BatchDevice(it, "Device $it") },
        defaultPop = defaultPop,
        timeZoneId = { "Asia/Kolkata" },
        nowEpochSeconds = { 1_700_000_000L },
        log = {},
    )

    private fun RunState.row(id: String) = rows.first { it.device.id == id }
    private fun RunState.stage(id: String) = row(id).stage
    private fun RunState.issue(id: String) = row(id).issue

    // ---- order, and the device that provides the network list --------------------------------

    @Test
    fun devicesAreSetUpInListOrderWithEachPopAskedOnItsTurn() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(withPop, "node-a", pop = "pa"),
                "B" to FakeDevice(noPop, "node-b"),
                "C" to FakeDevice(withPop, "node-c", pop = "pc"),
            )
        )
        val cloud = FakeCloud()
        val prompter = FakePrompter(pops = listOf("pa", "pc"))
        val linkWhenAsked = mutableListOf<String?>()
        val watching = object : ProvisioningPrompter by prompter {
            override suspend fun askPop(device: BatchDevice, retry: Boolean): PopAnswer {
                linkWhenAsked += ble.connectedDeviceId
                return prompter.askPop(device, retry)
            }
        }
        val e = engine(ble, cloud, watching)

        e.run()

        val s = e.state.value
        assertEquals("HomeWiFi", s.ssid)
        assertEquals(listOf(DeviceStage.SUCCESS, DeviceStage.SUCCESS, DeviceStage.SUCCESS), s.rows.map { it.stage })
        // A is first in the list. The user is asked for its PoP and then for the network, and A
        // keeps its link and its session.
        assertEquals(listOf("pop:A:false", "network:A:true", "pop:C:false"), prompter.asked)
        assertEquals(listOf("connect:A", "session:A:pa", "associate:A"), ble.ops.take(3))
        // The user is asked for each PoP while its device is connected. No device connects twice.
        assertEquals(listOf("A", "C"), linkWhenAsked)
        assertEquals(listOf("connect:A", "connect:B", "connect:C"), ble.ops.filter { it.startsWith("connect:") })
        assertEquals(listOf("wifi:A", "wifi:B", "wifi:C"), ble.ops.filter { it.startsWith("wifi:") })
        assertEquals(listOf("secret123", "secret123", "secret123"), ble.passwords)
        // Sequential: A's cloud steps finish before B is set up.
        assertTrue(cloud.ops.indexOf("details:node-a") < cloud.ops.indexOf("add:node-b"))
        assertNull(ble.connectedDeviceId)
        assertTrue(s.finished)
    }

    @Test
    fun devicesThatAllNeedAPopAreEachConnectedOnce() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(withPop, "node-a", pop = "pa"),
                "B" to FakeDevice(withPop, "node-b", pop = "pb"),
            )
        )
        val prompter = FakePrompter(pops = listOf("pa", "pb"))
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(listOf("pop:A:false", "network:A:true", "pop:B:false"), prompter.asked)
        assertEquals(2, e.state.value.added)
        assertEquals(listOf("connect:A", "connect:B"), ble.ops.filter { it.startsWith("connect:") })
        assertTrue("session:A:pa" in ble.ops)
        assertTrue("session:B:pb" in ble.ops)
    }

    @Test
    fun deviceWithoutWifiScanAsksForATypedNetwork() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPopNoScan, "node-a"), "B" to FakeDevice(noPop, "node-b")))
        val prompter = FakePrompter()
        engine(ble, prompter = prompter).run()

        assertEquals(listOf("network:A:false"), prompter.asked)
    }

    @Test
    fun skippingTheFirstDevicesPopTakesTheNetworkFromTheNextDevice() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(withPop, "node-a", pop = "pa"),
                "B" to FakeDevice(noPop, "node-b"),
            )
        )
        val prompter = FakePrompter(pops = listOf(null))
        val e = engine(ble, prompter = prompter)

        e.run()

        val s = e.state.value
        assertEquals(listOf("pop:A:false", "network:B:true"), prompter.asked)
        assertEquals(DeviceIssue.SKIPPED_BY_USER, s.issue("A"))
        assertEquals(DeviceStage.SUCCESS, s.stage("B"))
        assertEquals(listOf("connect:A", "disconnect:A", "connect:B"), ble.ops.take(3))
        assertEquals(1, s.retryable)
    }

    @Test
    fun goingBackFromTheWifiScreenCancelsTheRun() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a"), "B" to FakeDevice(noPop, "node-b")))
        val e = engine(ble, prompter = FakePrompter(network = null))

        e.run()

        val s = e.state.value
        assertTrue(s.cancelled)
        assertTrue(s.finished)
        assertFalse(ble.ops.any { it.startsWith("wifi") || it.startsWith("associate") })
        assertNull(ble.connectedDeviceId)
    }

    @Test
    fun noUsableDeviceEndsWithoutAskingForANetwork() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(claiming, "node-a"), "B" to FakeDevice(thread, "node-b")))
        val prompter = FakePrompter()
        val e = engine(ble, prompter = prompter)

        e.run()

        val s = e.state.value
        assertTrue(prompter.asked.isEmpty())
        assertNull(s.ssid)
        assertEquals(DeviceIssue.NEEDS_CLAIMING, s.issue("A"))
        assertEquals(DeviceIssue.THREAD_ONLY, s.issue("B"))
        assertTrue(s.finished)
        assertFalse(s.cancelled)
    }

    @Test
    fun unreachableDeviceFailsOnceAndCanBeRetried() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a", connectFailures = 2),
                "B" to FakeDevice(noPop, "node-b"),
            )
        )
        val prompter = FakePrompter()
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(DeviceIssue.CONNECTION_FAILED, e.state.value.issue("A"))
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
        assertEquals(2, ble.ops.count { it == "connect:A" })
        assertEquals(1, e.state.value.retryable)

        assertTrue(e.prepareRetry())
        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        // The network is known: the retry does not ask for it again.
        assertEquals(listOf("network:B:true"), prompter.asked)
    }

    // ---- PoP handling ------------------------------------------------------------------------

    @Test
    fun aRejectedPopIsAskedAgainWhileTheDeviceStaysConnected() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a"), "B" to FakeDevice(withPop, "node-b", pop = "right")))
        val prompter = FakePrompter(pops = listOf("wrong", "right"))
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(listOf("network:A:true", "pop:B:false", "pop:B:true"), prompter.asked)
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
        // NimBLE firmware answers a wrong PoP with an error and keeps the link.
        assertEquals(1, ble.ops.count { it == "connect:B" })
    }

    @Test
    fun bluedroidDropsTheLinkOnAWrongPopAndTheDeviceIsReconnected() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(withPop, "node-b", pop = "right", dropLinkOnWrongPop = true),
            )
        )
        val prompter = FakePrompter(pops = listOf("wrong", "right"))
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
        assertTrue("pop:B:true" in prompter.asked)
        // B is connected for its turn, and once more after the drop.
        assertEquals(2, ble.ops.count { it == "connect:B" })
    }

    /** A prompter whose PoP questions take long enough for the device's link to drop. */
    private fun droppingLinkWhileAsked(ble: FakeBle, prompter: FakePrompter, alsoDuringTheWait: () -> Unit = {}) =
        object : ProvisioningPrompter by prompter {
            override suspend fun askPop(device: BatchDevice, retry: Boolean): PopAnswer {
                ble.linkDown = true
                alsoDuringTheWait()
                return prompter.askPop(device, retry)
            }
        }

    @Test
    fun aLinkThatDropsWhileThePopIsAskedIsReconnectedForThatPop() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a"), "B" to FakeDevice(withPop, "node-b", pop = "pb")))
        val prompter = FakePrompter(pops = listOf("pb"))
        val e = engine(ble, prompter = droppingLinkWhileAsked(ble, prompter))

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
        // The user is asked once. The PoP is used on the new link and is not called incorrect.
        assertEquals(listOf("network:A:true", "pop:B:false"), prompter.asked)
        assertEquals(2, ble.ops.count { it == "connect:B" })
        assertEquals(listOf("session:B:pb"), ble.ops.filter { it.startsWith("session:") && it.endsWith(":pb") })
    }

    @Test
    fun aDeviceThatCannotBeReachedAfterItsPopIsAskedFailsAndTheRunGoesOn() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(withPop, "node-b", pop = "pb"),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        val prompter = FakePrompter(pops = listOf("pb"))
        // B goes out of range while the user looks for its PoP.
        val e = engine(ble, prompter = droppingLinkWhileAsked(ble, prompter) { ble.devices.getValue("B").connectFailures = 2 })

        e.run()

        val s = e.state.value
        assertEquals(DeviceStage.FAILED, s.stage("B"))
        assertEquals(DeviceIssue.CONNECTION_FAILED, s.issue("B"))
        assertTrue(s.row("B").isRetryable)
        assertFalse(ble.ops.any { it.startsWith("session:B") })
        assertEquals(DeviceStage.SUCCESS, s.stage("C"))
    }

    @Test
    fun bluetoothTurnedOffDuringAPopQuestionFailsThatDeviceAndTheRest() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(withPop, "node-b", pop = "pb"),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        val prompter = FakePrompter(pops = listOf("pb"))
        val e = engine(ble, prompter = droppingLinkWhileAsked(ble, prompter) { ble.bluetoothOffFrom = "*" })

        e.run()

        val s = e.state.value
        assertEquals(DeviceStage.SUCCESS, s.stage("A"))
        assertEquals(DeviceIssue.BLUETOOTH_OFF, s.issue("B"))
        assertEquals(DeviceIssue.BLUETOOTH_OFF, s.issue("C"))
        // C is not tried while Bluetooth is off.
        assertFalse("connect:C" in ble.ops)
        assertEquals(2, s.retryable)
    }

    @Test
    fun theFirstDeviceIsReconnectedWhenItDropsDuringItsPopQuestionAndStillGivesTheNetwork() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(withPop, "node-a", pop = "pa"), "B" to FakeDevice(noPop, "node-b")))
        val prompter = FakePrompter(pops = listOf("pa"))
        val e = engine(ble, prompter = droppingLinkWhileAsked(ble, prompter))

        e.run()

        val s = e.state.value
        assertEquals(listOf("pop:A:false", "network:A:true"), prompter.asked)
        // A is connected once for the question, and once more after the drop. It then keeps that
        // link for its own setup.
        assertEquals(2, ble.ops.count { it == "connect:A" })
        assertEquals(DeviceStage.SUCCESS, s.stage("A"))
        assertEquals(DeviceStage.SUCCESS, s.stage("B"))
    }

    @Test
    fun aFirstDeviceThatNeededAPopAndDropsLaterIsSetUpAgainWithoutAskingAgain() = runTest {
        // A provides the network list. Its link then drops during association, so A starts over.
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(withPop, "node-a", pop = "pa", loseLinkDuring = "associate", linkLosses = 1),
                "B" to FakeDevice(noPop, "node-b"),
            )
        )
        val prompter = FakePrompter(pops = listOf("pa"))
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertEquals(listOf("pop:A:false", "network:A:true"), prompter.asked)
        assertEquals(2, ble.ops.count { it == "session:A:pa" })
    }

    @Test
    fun aPopQuestionCanBeStoppedAtOnce() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(withPop, "node-b", pop = "pb"),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        val waiting = object : ProvisioningPrompter by FakePrompter() {
            override suspend fun askPop(device: BatchDevice, retry: Boolean): PopAnswer = awaitCancellation()
        }
        val e = engine(ble, prompter = waiting)

        val job = launch { e.run() }
        advanceUntilIdle()
        assertEquals(DeviceStage.WAITING_FOR_POP, e.state.value.stage("B"))
        assertEquals("B", ble.connectedDeviceId)
        // B has not received anything yet, so a cancel on the screen stops the run at once.
        assertTrue(e.canStopNow)

        job.cancel()
        advanceUntilIdle()

        val s = e.state.value
        assertTrue(s.finished)
        assertNull(ble.connectedDeviceId)
        assertEquals(DeviceStage.SUCCESS, s.stage("A"))
        assertEquals(DeviceIssue.STOPPED, s.issue("B"))
        assertEquals(DeviceIssue.STOPPED, s.issue("C"))
        assertEquals(2, s.retryable)
    }

    @Test
    fun anUnansweredPopQuestionSkipsTheDeviceForRetryAndTheRunGoesOn() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(withPop, "node-b", pop = "pb"),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        val prompter = FakePrompter(pops = listOf("pb"))
        var away = true
        // Nobody answers B's question during the run. In the app, the timer in the ViewModel then
        // answers with NoAnswer.
        val unattended = object : ProvisioningPrompter by prompter {
            override suspend fun askPop(device: BatchDevice, retry: Boolean): PopAnswer =
                if (away) PopAnswer.NoAnswer else prompter.askPop(device, retry)
        }
        val e = engine(ble, prompter = unattended)
        // B must be disconnected as soon as its question has timed out, not only when the next
        // device is connected.
        var stageWhenLetGo: DeviceStage? = null
        ble.onDisconnect = { if (it == "B" && stageWhenLetGo == null) stageWhenLetGo = e.state.value.stage("B") }

        e.run()

        val s = e.state.value
        assertEquals(DeviceStage.SKIPPED, s.stage("B"))
        assertEquals(DeviceIssue.POP_UNANSWERED, s.issue("B"))
        assertEquals(DeviceStage.WAITING_FOR_POP, stageWhenLetGo)
        assertEquals(DeviceStage.SUCCESS, s.stage("C"))
        assertEquals(1, s.retryable)

        // Retry asks again, and this time someone answers.
        away = false
        assertTrue(e.prepareRetry())
        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
        assertEquals(listOf("pop:B:false"), prompter.asked.filter { it.startsWith("pop:") })
    }

    @Test
    fun anUnansweredPopOnTheFirstDeviceLetsTheNextOneListTheNetworks() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(withPop, "node-a", pop = "pa"), "B" to FakeDevice(noPop, "node-b")))
        val prompter = FakePrompter()
        val unattended = object : ProvisioningPrompter by prompter {
            override suspend fun askPop(device: BatchDevice, retry: Boolean): PopAnswer = PopAnswer.NoAnswer
        }
        val e = engine(ble, prompter = unattended)

        e.run()

        assertEquals(DeviceIssue.POP_UNANSWERED, e.state.value.issue("A"))
        assertEquals(listOf("network:B:true"), prompter.asked)
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
        assertEquals(1, e.state.value.retryable)
    }

    @Test
    fun skippingAPopSkipsThatDeviceAndTheRunGoesOn() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(withPop, "node-b", pop = "p"),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        val e = engine(ble, prompter = FakePrompter(pops = listOf(null)))

        e.run()

        val s = e.state.value
        assertEquals(DeviceStage.SKIPPED, s.stage("B"))
        assertEquals(DeviceIssue.SKIPPED_BY_USER, s.issue("B"))
        assertEquals(DeviceStage.SUCCESS, s.stage("C"))
        assertEquals(1, s.retryable)
        assertFalse(ble.ops.any { it == "wifi:B" })
        assertTrue(ble.ops.indexOf("disconnect:B") < ble.ops.indexOf("connect:C"))
    }

    @Test
    fun retryUsesThePopTheDeviceAcceptedWithoutAskingAgain() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(
                    withPop, "node-a", pop = "pa",
                    wifiResults = ArrayDeque(listOf(WifiResult.NETWORK_NOT_FOUND, WifiResult.CONNECTED)),
                ),
            )
        )
        val prompter = FakePrompter(pops = listOf("pa"))
        val e = engine(ble, prompter = prompter, defaultPop = "build-pop")

        e.run()
        assertEquals(DeviceIssue.WIFI_NETWORK_NOT_FOUND, e.state.value.issue("A"))
        assertTrue(e.prepareRetry())
        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertEquals(listOf("pop:A:false", "network:A:true"), prompter.asked)
        // The build's PoP was tried in the first run only; Retry went straight to the accepted one.
        assertEquals(listOf("session:A:build-pop", "session:A:pa", "session:A:pa"), ble.ops.filter { it.startsWith("session:") })
    }

    @Test
    fun aPopRejectedOnRetryIsCalledIncorrectWhenTheUserGaveIt() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(
                    withPop, "node-a", pop = "pa",
                    wifiResults = ArrayDeque(listOf(WifiResult.NETWORK_NOT_FOUND, WifiResult.CONNECTED)),
                ),
            )
        )
        val prompter = FakePrompter(pops = listOf("pa", "new"))
        val e = engine(ble, prompter = prompter)

        e.run()
        // Before the Retry, A is reset and gets another PoP.
        ble.devices.getValue("A").pop = "new"
        assertTrue(e.prepareRetry())
        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertEquals("pop:A:true", prompter.asked.last())
    }

    @Test
    fun aBuildPopRejectedOnRetryIsNotCalledIncorrect() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(
                    withPop, "node-a", pop = "build-pop",
                    wifiResults = ArrayDeque(listOf(WifiResult.NETWORK_NOT_FOUND, WifiResult.CONNECTED)),
                ),
            )
        )
        val prompter = FakePrompter(pops = listOf("own"))
        val e = engine(ble, prompter = prompter, defaultPop = "build-pop")

        e.run()
        ble.devices.getValue("A").pop = "own"
        assertTrue(e.prepareRetry())
        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        // The user never typed the PoP that stopped working.
        assertEquals(listOf("network:A:true", "pop:A:false"), prompter.asked)
    }

    @Test
    fun theBuildPopIsTriedBeforeAskingAnyone() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(withPop, "node-a", pop = "abcd1234"),
                "B" to FakeDevice(withPop, "node-b", pop = "other"),
            )
        )
        val prompter = FakePrompter(pops = listOf("other"))
        val e = engine(ble, prompter = prompter, defaultPop = "abcd1234")

        e.run()

        assertEquals(2, e.state.value.added)
        // A accepts the build's PoP and provides the network list. B rejects it, so the user is
        // asked for B's PoP. They have not typed one yet, so they are not told "Incorrect PIN".
        assertEquals(listOf("network:A:true", "pop:B:false"), prompter.asked)
        assertEquals(listOf("session:B:abcd1234", "session:B:other"), ble.ops.filter { it.startsWith("session:B") })
    }

    // ---- Wi-Fi failures ----------------------------------------------------------------------

    /** Wi-Fi, reset and disconnect requests to [id], and the connect of [next], in order. */
    private fun FakeBle.wifiSteps(id: String, next: String? = null) =
        ops.filter { it == "wifi:$id" || it == "reset:$id" || it == "disconnect:$id" || it == "connect:$next" }

    @Test
    fun wrongPasswordBeforeAnySuccessIsRetypedForEveryone() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.CONNECTED))),
                "B" to FakeDevice(noPop, "node-b"),
            )
        )
        val prompter = FakePrompter(
            network = WifiCredentials("HomeWiFi", "bad-pass"),
            passwordAnswers = listOf(WifiPasswordAnswer.Retry("good-pass")),
        )
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(listOf("network:A:true", "password:A:HomeWiFi"), prompter.asked)
        assertEquals(listOf("bad-pass", "good-pass", "good-pass"), ble.passwords)
        // A's Wi-Fi is reset before the question, so that A accepts the new password. A stays
        // connected while the user answers.
        assertEquals(listOf("wifi:A", "reset:A", "wifi:A", "disconnect:A"), ble.wifiSteps("A"))
        assertEquals(1, ble.ops.count { it == "connect:A" })
        assertEquals(2, e.state.value.added)
    }

    @Test
    fun aRetypedPasswordThatIsAlsoRefusedIsAskedForAgain() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(
                    noPop, "node-a",
                    wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.AUTH_FAILED, WifiResult.CONNECTED)),
                ),
                "B" to FakeDevice(noPop, "node-b"),
            )
        )
        val prompter = FakePrompter(
            network = WifiCredentials("HomeWiFi", "bad-pass"),
            passwordAnswers = listOf(WifiPasswordAnswer.Retry("still-bad"), WifiPasswordAnswer.Retry("good-pass")),
        )
        val e = engine(ble, prompter = prompter)

        e.run()

        // No device has joined with the retyped password either, so the user is asked again. The
        // same password is not sent a second time.
        assertEquals(listOf("network:A:true", "password:A:HomeWiFi", "password:A:HomeWiFi"), prompter.asked)
        assertEquals(
            listOf("A:HomeWiFi/bad-pass", "A:HomeWiFi/still-bad", "A:HomeWiFi/good-pass", "B:HomeWiFi/good-pass"),
            ble.sent,
        )
        assertEquals(2, e.state.value.added)
    }

    @Test
    fun aWrongPasswordIsAskedAboutWhileNoDeviceHasJoinedWithIt() = runTest {
        // B is not the first device, but A could not find the network: nothing shows yet that
        // the password is right.
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.NETWORK_NOT_FOUND))),
                "B" to FakeDevice(noPop, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.CONNECTED))),
            )
        )
        val prompter = FakePrompter(passwordAnswers = listOf(WifiPasswordAnswer.Retry("good-pass")))
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(listOf("network:A:true", "password:B:HomeWiFi"), prompter.asked)
        assertEquals(DeviceIssue.WIFI_NETWORK_NOT_FOUND, e.state.value.issue("A"))
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
    }

    @Test
    fun skippingTheWifiPasswordQuestionFailsThatDeviceAndTheRunGoesOn() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED))),
                "B" to FakeDevice(noPop, "node-b"),
            )
        )
        val e = engine(ble, prompter = FakePrompter(passwordAnswers = listOf(WifiPasswordAnswer.Skip)))

        e.run()

        val s = e.state.value
        assertEquals(DeviceIssue.WIFI_AUTH_FAILED, s.issue("A"))
        assertEquals(DeviceStage.SUCCESS, s.stage("B"))
        assertEquals(1, s.retryable)
        assertEquals(listOf("wifi:A", "reset:A", "disconnect:A", "connect:B"), ble.wifiSteps("A", next = "B"))
    }

    @Test
    fun stopFromTheWifiQuestionSkipsTheRest() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED))),
                "B" to FakeDevice(noPop, "node-b"),
            )
        )
        val cloud = FakeCloud()
        val e = engine(ble, cloud, FakePrompter(passwordAnswers = listOf(WifiPasswordAnswer.StopAll)))

        e.run()

        val s = e.state.value
        assertEquals(DeviceIssue.WIFI_AUTH_FAILED, s.issue("A"))
        assertEquals(DeviceStage.SKIPPED, s.stage("B"))
        assertEquals(DeviceIssue.STOPPED, s.issue("B"))
        assertFalse("connect:B" in ble.ops)
        assertTrue(cloud.ops.isEmpty())
    }

    @Test
    fun aPasswordAnotherDeviceJoinedWithIsSentOnceMoreWithoutAsking() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(noPop, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.CONNECTED))),
            )
        )
        val prompter = FakePrompter()
        val sendTimes = mutableListOf<Long>()
        val timed = object : BleProvisioningPort by ble {
            override suspend fun provisionWifi(ssid: String, password: String, onApplied: () -> Unit): WifiResult {
                sendTimes += testScheduler.currentTime
                return ble.provisionWifi(ssid, password, onApplied)
            }
        }
        val e = MultiDeviceProvisioner(timed, FakeCloud(), prompter, ble.devices.keys.map { BatchDevice(it, "Device $it") }, log = {})

        e.run()

        assertEquals(listOf("network:A:true"), prompter.asked)
        // B's Wi-Fi is reset first, so that B accepts the credentials again. They are sent after
        // a pause, because the router may have refused B only for a moment.
        assertEquals(listOf("wifi:B", "reset:B", "wifi:B", "disconnect:B"), ble.wifiSteps("B"))
        assertEquals(ProvisioningTimings().wifiResendDelayMs, sendTimes[2] - sendTimes[1])
        assertEquals(1, ble.ops.count { it == "connect:B" })
        assertEquals(listOf("A:HomeWiFi/secret123", "B:HomeWiFi/secret123", "B:HomeWiFi/secret123"), ble.sent)
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
    }

    @Test
    fun aSecondRefusalOfAPasswordAnotherDeviceJoinedWithFailsTheDeviceReadyForRetry() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(noPop, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.AUTH_FAILED))),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        val prompter = FakePrompter()
        val e = engine(ble, prompter = prompter)

        e.run()

        // The user is not asked, and C is set up after B.
        assertEquals(listOf("network:A:true"), prompter.asked)
        assertEquals(DeviceStage.FAILED, e.state.value.stage("B"))
        assertEquals(DeviceIssue.WIFI_AUTH_FAILED, e.state.value.issue("B"))
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("C"))
        // B's Wi-Fi is reset after each refusal, so B is in provisioning mode when disconnected.
        assertEquals(listOf("wifi:B", "reset:B", "wifi:B", "reset:B", "disconnect:B", "connect:C"), ble.wifiSteps("B", next = "C"))
        assertEquals(1, e.state.value.retryable)

        // Retry sets B up from the start, with the same network. B is refused once, is sent the
        // password again without a question, and joins.
        ble.devices.getValue("B").wifiResults.add(WifiResult.AUTH_FAILED)
        assertTrue(e.prepareRetry())
        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
        assertEquals(listOf("network:A:true"), prompter.asked)
        assertEquals(4, ble.sent.count { it == "B:HomeWiFi/secret123" })
    }

    @Test
    fun aDeviceThatCannotFindTheNetworkIsResetAndLeftForRetryWithoutAsking() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.NETWORK_NOT_FOUND, WifiResult.CONNECTED))),
                "B" to FakeDevice(noPop, "node-b"),
            )
        )
        val prompter = FakePrompter()
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(listOf("network:A:true"), prompter.asked)
        assertEquals(DeviceStage.FAILED, e.state.value.stage("A"))
        assertEquals(DeviceIssue.WIFI_NETWORK_NOT_FOUND, e.state.value.issue("A"))
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
        // A is sent the credentials once. Then its Wi-Fi is reset and A is disconnected, all
        // before B is connected.
        assertEquals(listOf("wifi:A", "reset:A", "disconnect:A", "connect:B"), ble.wifiSteps("A", next = "B"))
        assertEquals(1, e.state.value.retryable)

        assertTrue(e.prepareRetry())
        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertEquals(listOf("network:A:true"), prompter.asked)
    }

    @Test
    fun anUnknownWifiFailureFailsTheDeviceWithoutAsking() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPopNoScan, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.FAILED_UNKNOWN))),
                "B" to FakeDevice(noPop, "node-b"),
            )
        )
        val prompter = FakePrompter()
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(listOf("network:A:false"), prompter.asked)
        assertEquals(DeviceIssue.WIFI_FAILED, e.state.value.issue("A"))
        assertEquals(listOf("wifi:A", "reset:A", "disconnect:A", "connect:B"), ble.wifiSteps("A", next = "B"))
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
    }

    @Test
    fun aRefusalAfterTheUserAskedToCancelEndsTheDeviceWithoutAQuestionOrResend() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                // A has joined with this password. Without the cancel, the run would send it to B
                // once more after B's refusal.
                "B" to FakeDevice(noPop, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED)), wifiGate = gate),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        val prompter = FakePrompter()
        val e = engine(ble, prompter = prompter)

        val job = launch { e.run() }
        advanceUntilIdle()
        assertEquals(DeviceStage.SENDING_WIFI, e.state.value.stage("B"))
        e.requestStop()
        gate.complete(Unit)
        job.join()

        val s = e.state.value
        assertEquals(DeviceIssue.WIFI_AUTH_FAILED, s.issue("B"))
        assertEquals(listOf("wifi:B", "reset:B", "disconnect:B"), ble.wifiSteps("B"))
        assertEquals(DeviceIssue.STOPPED, s.issue("C"))
        assertEquals(listOf("network:A:true"), prompter.asked)
    }

    @Test
    fun aRefusalOfAnUnprovenPasswordAfterTheUserAskedToCancelIsNotAskedAbout() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED)), wifiGate = gate),
                "B" to FakeDevice(noPop, "node-b"),
            )
        )
        val prompter = FakePrompter()
        val e = engine(ble, prompter = prompter)

        val job = launch { e.run() }
        advanceUntilIdle()
        e.requestStop()
        gate.complete(Unit)
        job.join()

        assertEquals(listOf("network:A:true"), prompter.asked)
        assertEquals(DeviceIssue.WIFI_AUTH_FAILED, e.state.value.issue("A"))
        assertTrue("reset:A" in ble.ops)
        assertEquals(DeviceIssue.STOPPED, e.state.value.issue("B"))
    }

    @Test
    fun aNodeThatComesOnlineProvesThePasswordItWasSent() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                // A does not report over BLE whether it joined. Its node coming online shows that
                // the password worked.
                "A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.UNCONFIRMED))),
                "B" to FakeDevice(noPop, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.CONNECTED))),
            )
        )
        val prompter = FakePrompter()
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        // The password is right, so after B's refusal the run sends it to B once more, without
        // asking the user.
        assertEquals(listOf("network:A:true"), prompter.asked)
        assertEquals(2, ble.ops.count { it == "wifi:B" })
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
    }

    @Test
    fun aDeviceThatReportsItJoinedProvesThePasswordThoughItsNodeStaysOffline() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(noPop, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.CONNECTED))),
            )
        )
        val cloud = FakeCloud().apply { offlineChecks["node-a"] = 1_000 }
        val prompter = FakePrompter()
        val e = engine(ble, cloud, prompter)

        e.run()

        assertEquals(DeviceIssue.NODE_OFFLINE, e.state.value.issue("A"))
        // A reported that it joined, so the password is right. After B's refusal, the run sends
        // it to B once more, without asking the user.
        assertEquals(listOf("network:A:true"), prompter.asked)
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("B"))
    }

    @Test
    fun aNodeThatNeverComesOnlineDoesNotProveThePassword() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.UNCONFIRMED))),
                "B" to FakeDevice(noPop, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED))),
            )
        )
        val cloud = FakeCloud().apply { offlineChecks["node-a"] = 1_000 }
        val prompter = FakePrompter(passwordAnswers = listOf(WifiPasswordAnswer.Skip))
        val e = engine(ble, cloud, prompter)

        e.run()

        assertEquals(DeviceIssue.WIFI_UNCONFIRMED, e.state.value.issue("A"))
        assertEquals(listOf("network:A:true", "password:B:HomeWiFi"), prompter.asked)
        assertEquals(DeviceIssue.WIFI_AUTH_FAILED, e.state.value.issue("B"))
    }

    @Test
    fun aLinkDropWhileTheUserAnswersDoesNotUseUpTheDevicesRestart() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                // A's link drops during association. A device is started over only once after a
                // drop, so A has no restart left. Then the password is refused.
                "A" to FakeDevice(
                    noPop, "node-a",
                    loseLinkDuring = "associate", linkLosses = 1,
                    wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.CONNECTED)),
                ),
            )
        )
        val prompter = FakePrompter(
            network = WifiCredentials("HomeWiFi", "bad-pass"),
            passwordAnswers = listOf(WifiPasswordAnswer.Retry("good-pass")),
        )
        // A's link drops again while the user types the password.
        val dropping = object : ProvisioningPrompter by prompter {
            override suspend fun askWifiPassword(device: BatchDevice, ssid: String): WifiPasswordAnswer {
                ble.linkDown = true
                return prompter.askWifiPassword(device, ssid)
            }
        }
        val e = engine(ble, prompter = dropping)

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertEquals(3, ble.ops.count { it == "connect:A" })
        assertEquals(listOf("A:HomeWiFi/bad-pass", "A:HomeWiFi/good-pass"), ble.sent)
    }

    @Test
    fun aRefusedWifiResetIsTriedAgainAndTheUserIsStillAsked() = runTest {
        // Firmware that has reset itself after the failed join refuses the app's reset, but it
        // still accepts new credentials.
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.CONNECTED)), resetOk = false),
            )
        )
        val prompter = FakePrompter(network = WifiCredentials("HomeWiFi", "bad-pass"), passwordAnswers = listOf(WifiPasswordAnswer.Retry("good-pass")))
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(3, ble.ops.count { it == "reset:A" })
        assertTrue("password:A:HomeWiFi" in prompter.asked)
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertEquals(listOf("A:HomeWiFi/bad-pass", "A:HomeWiFi/good-pass"), ble.sent)
    }

    @Test
    fun aCancelDuringTheResendPauseLetsTheDeviceEndWithItsRefusal() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(noPop, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.CONNECTED))),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        val pause = 1_000_000L
        val e = MultiDeviceProvisioner(
            ble, FakeCloud(), FakePrompter(), ble.devices.keys.map { BatchDevice(it, "Device $it") },
            timings = ProvisioningTimings(wifiResendDelayMs = pause), log = {},
        )

        val job = launch { e.run() }
        // Long enough for A to be added and B refused, not for B's pause to end.
        advanceTimeBy(pause / 2)
        assertEquals(listOf("wifi:B", "reset:B"), ble.wifiSteps("B"))
        // B's card still says it is joining, so a cancel lets it finish rather than cutting it off.
        assertEquals(DeviceStage.CONFIRMING_WIFI, e.state.value.stage("B"))
        assertFalse(e.canStopNow)
        e.requestStop()
        job.join()

        val s = e.state.value
        // B fails with the refusal. Its Wi-Fi was reset, but the password was not sent again. C
        // is not started.
        assertEquals(DeviceIssue.WIFI_AUTH_FAILED, s.issue("B"))
        assertEquals(listOf("wifi:B", "reset:B", "disconnect:B"), ble.wifiSteps("B"))
        assertEquals(DeviceIssue.STOPPED, s.issue("C"))
        assertFalse("connect:C" in ble.ops)
    }

    @Test
    fun aLinkDropBeforeTheResendDoesNotGiveTheDeviceAnotherOne() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(noPop, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.AUTH_FAILED))),
            )
        )
        // B's link drops in the pause after its first refusal, before anything is sent again.
        var dropped = false
        val dropping = object : BleProvisioningPort by ble {
            override suspend fun resetWifi(): Boolean {
                val taken = ble.resetWifi()
                if (ble.connectedDeviceId == "B" && !dropped) {
                    dropped = true
                    ble.linkDown = true
                }
                return taken
            }
        }
        val e = MultiDeviceProvisioner(dropping, FakeCloud(), FakePrompter(), ble.devices.keys.map { BatchDevice(it, "Device $it") }, log = {})

        e.run()

        // B is connected again and gets its one extra try. It fails when that is refused too.
        assertEquals(2, ble.ops.count { it == "connect:B" })
        assertEquals(listOf("B:HomeWiFi/secret123", "B:HomeWiFi/secret123"), ble.sent.filter { it.startsWith("B:") })
        assertEquals(DeviceIssue.WIFI_AUTH_FAILED, e.state.value.issue("B"))
    }

    @Test
    fun aChallengeResponseNodeThatCannotFindTheNetworkSaysWhyAndCanBeRetried() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(chResp, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.NETWORK_NOT_FOUND, WifiResult.CONNECTED))),
                "B" to FakeDevice(noPop, "node-b"),
            )
        )
        val prompter = FakePrompter()
        val e = engine(ble, prompter = prompter)

        e.run()

        // A is already on the account, so it ends with a warning and not with a failure. The
        // reason is the same as on the single-device screen.
        val a = e.state.value.row("A")
        assertEquals(DeviceStage.WARNING, a.stage)
        assertEquals(DeviceIssue.ADDED_WITHOUT_WIFI, a.issue)
        assertEquals(DeviceIssue.WIFI_NETWORK_NOT_FOUND, a.wifiIssue)
        assertEquals(listOf("network:A:true"), prompter.asked)
        assertEquals(listOf("wifi:A", "reset:A", "disconnect:A", "connect:B"), ble.wifiSteps("A", next = "B"))
        assertEquals(1, e.state.value.retryable)

        assertTrue(e.prepareRetry())
        e.run()

        val retried = e.state.value.row("A")
        assertEquals(DeviceStage.SUCCESS, retried.stage)
        assertNull(retried.wifiIssue)
        // Retry starts from the beginning, so A goes through challenge-response again.
        assertEquals(2, ble.ops.count { it == "sign:A" })
    }

    @Test
    fun aChallengeResponseNodeRefusedTwiceWithAProvenPasswordSaysWhy() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(chResp, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.AUTH_FAILED))),
            )
        )
        val prompter = FakePrompter()
        val e = engine(ble, prompter = prompter)

        e.run()

        val b = e.state.value.row("B")
        assertEquals(DeviceIssue.ADDED_WITHOUT_WIFI, b.issue)
        assertEquals(DeviceIssue.WIFI_AUTH_FAILED, b.wifiIssue)
        assertEquals(listOf("network:A:true"), prompter.asked)
        assertEquals(listOf("wifi:B", "reset:B", "wifi:B", "reset:B", "disconnect:B"), ble.wifiSteps("B"))
    }

    @Test
    fun aWifiResetRefusedForAMomentIsTakenOnTheNextTry() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.NETWORK_NOT_FOUND)), resetRefusals = 1),
            )
        )
        val e = engine(ble)

        e.run()

        assertEquals(listOf("wifi:A", "reset:A", "reset:A", "disconnect:A"), ble.wifiSteps("A"))
        assertEquals(DeviceIssue.WIFI_NETWORK_NOT_FOUND, e.state.value.issue("A"))
    }

    @Test
    fun aWifiResetWithNoAnswerFailsTheDeviceWithoutAsking() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED)), loseLinkDuring = "reset"),
            )
        )
        val prompter = FakePrompter()
        val e = engine(ble, prompter = prompter)

        e.run()

        assertEquals(DeviceIssue.WIFI_AUTH_FAILED, e.state.value.issue("A"))
        assertEquals(listOf("network:A:true"), prompter.asked)
    }

    // ---- stopping, link loss, Bluetooth ------------------------------------------------------

    @Test
    fun stoppingLetsTheCurrentDeviceFinish() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a"), "B" to FakeDevice(noPop, "node-b")))
        val cloud = FakeCloud()
        lateinit var e: MultiDeviceProvisioner
        cloud.onAddNode = { e.requestStop() }
        e = engine(ble, cloud)

        e.run()

        val s = e.state.value
        assertEquals(DeviceStage.SUCCESS, s.stage("A"))
        assertEquals(DeviceIssue.STOPPED, s.issue("B"))
        assertFalse("connect:B" in ble.ops)
        assertFalse(s.stopping)
    }

    @Test
    fun aDroppedLinkBeforeWifiStartsTheDeviceOverOnce() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(noPop, "node-b", loseLinkDuring = "associate", linkLosses = 1),
                "C" to FakeDevice(noPop, "node-c", loseLinkDuring = "associate", linkLosses = 2),
            )
        )
        val e = engine(ble)

        e.run()

        val s = e.state.value
        assertEquals(DeviceStage.SUCCESS, s.stage("B"))
        assertEquals(2, ble.ops.count { it == "connect:B" })
        assertEquals(DeviceStage.FAILED, s.stage("C"))
        assertEquals(DeviceIssue.DISCONNECTED, s.issue("C"))
    }

    @Test
    fun theSourceDeviceIsReconnectedWhenItDroppedWhileTheUserChoseTheNetwork() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a", loseLinkDuring = "associate", linkLosses = 1)))
        val e = engine(ble)

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertEquals(2, ble.ops.count { it == "connect:A" })
    }

    @Test
    fun bluetoothOffFailsTheRestWithoutTryingThem() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(noPop, "node-b"),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        ble.bluetoothOffFrom = "B"
        val e = engine(ble)

        e.run()

        val s = e.state.value
        assertEquals(DeviceStage.SUCCESS, s.stage("A"))
        assertEquals(DeviceIssue.BLUETOOTH_OFF, s.issue("B"))
        assertEquals(DeviceIssue.BLUETOOTH_OFF, s.issue("C"))
        assertEquals(2, s.retryable)
    }

    @Test
    fun cancellingClosesTheLinkAndMarksWhatDidNotRun() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a"), "B" to FakeDevice(noPop, "node-b")))
        val prompter = object : ProvisioningPrompter {
            override suspend fun askWifiCredentials(source: BatchDevice, hasWifiScan: Boolean) = WifiCredentials("N", "p")
            override suspend fun askPop(device: BatchDevice, retry: Boolean): PopAnswer = PopAnswer.Skip
            override suspend fun askWifiPassword(device: BatchDevice, ssid: String): WifiPasswordAnswer = awaitCancellation()
        }
        ble.devices.getValue("A").wifiResults.apply { clear(); add(WifiResult.AUTH_FAILED) }
        val e = MultiDeviceProvisioner(ble, FakeCloud(), prompter, ble.devices.keys.map { BatchDevice(it, it) }, log = {})

        val job = launch { e.run() }
        advanceUntilIdle()
        assertEquals(DeviceStage.WAITING_FOR_PASSWORD, e.state.value.stage("A"))
        assertEquals("A", ble.connectedDeviceId)
        // A was reset and has no credentials, so cancelling now leaves no device half set up.
        assertTrue(e.canStopNow)

        job.cancel()
        advanceUntilIdle()

        val s = e.state.value
        assertTrue(s.finished)
        assertNull(ble.connectedDeviceId)
        assertEquals(DeviceIssue.STOPPED, s.issue("A"))
        assertEquals(DeviceIssue.STOPPED, s.issue("B"))
    }

    // ---- cloud steps -------------------------------------------------------------------------

    @Test
    fun addedDeviceShowsWhatItsNodeDetailsSay() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a"), "B" to FakeDevice(noPop, "node-b")))
        val cloud = FakeCloud()
        val kitchen = NodeSummary("ESP RainMaker Device", listOf(NodeSummary.DeviceInfo("Kitchen Light", AppConstants.ESP_DEVICE_LIGHT_BULB)))
        cloud.summaries["node-a"] = kitchen
        // B's node details give no name or type, so B gets no summary and its card says "Added".
        cloud.summaries["node-b"] = null
        val e = engine(ble, cloud)
        val samples = mutableListOf<Pair<DeviceStage, NodeSummary?>>()
        val watcher = launch { e.state.collect { samples += it.row("A").stage to it.row("A").summary } }

        e.run()
        runCurrent()
        watcher.cancel()

        val s = e.state.value
        assertEquals(DeviceStage.SUCCESS, s.stage("A"))
        assertEquals(kitchen, s.row("A").summary)
        // A's summary is shown as soon as its details are loaded, before the online check.
        assertTrue(DeviceStage.SETTING_UP to kitchen in samples)
        assertEquals(DeviceStage.SUCCESS, s.stage("B"))
        assertNull(s.row("B").summary)
        // Details are loaded once per device when they come with the config.
        assertEquals(1, cloud.ops.count { it == "details:node-a" })
    }

    @Test
    fun summaryAppearsOnceTheNodeHasReportedItsConfig() = runTest {
        // Challenge-response adds the node to the account before it joins Wi-Fi, so its first
        // details have no config. The online check loads them again.
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(chResp, "node-a")))
        val cloud = FakeCloud()
        cloud.detailsWithoutConfig["node-a"] = 2
        val e = engine(ble, cloud)
        val samples = mutableListOf<Pair<DeviceStage, NodeSummary?>>()
        val watcher = launch { e.state.collect { samples += it.row("A").stage to it.row("A").summary } }

        e.run()
        runCurrent()
        watcher.cancel()

        val s = e.state.value
        assertEquals(DeviceStage.SUCCESS, s.stage("A"))
        // A has no name while its details have no config. Then it gets the name from the details.
        assertTrue(DeviceStage.SETTING_UP to null in samples)
        assertEquals("Light node-a", samples.last().second?.displayName)
        // Four loads: two without the config, one with it, and one more when the node is online.
        assertEquals(4, cloud.ops.count { it == "details:node-a" })
    }

    @Test
    fun challengeResponseNodeShowsWhatItReportsOnceBackOnline() = runTest {
        // A is a factory-reset device that was set up before. Until it connects again, the cloud
        // returns its old details, with its old name.
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(chResp, "node-a")))
        val cloud = FakeCloud()
        cloud.previousRecords["node-a"] =
            NodeSummary(null, listOf(NodeSummary.DeviceInfo("Kitchen Light", AppConstants.ESP_DEVICE_LIGHT_BULB)))
        cloud.summaries["node-a"] = NodeSummary(null, listOf(NodeSummary.DeviceInfo("Light", AppConstants.ESP_DEVICE_LIGHT_BULB)))
        val e = engine(ble, cloud)

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertEquals("Light", e.state.value.row("A").summary?.displayName)
    }

    @Test
    fun deviceThatStaysOfflineStillShowsItsDetails() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a")))
        val cloud = FakeCloud()
        cloud.offlineChecks["node-a"] = Int.MAX_VALUE
        val e = engine(ble, cloud)

        e.run()

        val s = e.state.value
        assertEquals(DeviceStage.WARNING, s.stage("A"))
        assertEquals(DeviceIssue.NODE_OFFLINE, s.issue("A"))
        assertEquals("Light node-a", s.row("A").summary?.displayName)
    }

    @Test
    fun deviceAddedLateGetsItsDetailsInTheFollowUp() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a")))
        val cloud = FakeCloud()
        // The cloud does not confirm A during the run, but does so afterwards.
        cloud.confirmations["node-a"] = ArrayDeque(listOf(null, null))
        val e = engine(ble, cloud)

        e.run()
        assertEquals(DeviceIssue.ASSOCIATION_PENDING, e.state.value.issue("A"))
        assertNull(e.state.value.row("A").summary)

        e.followUpPending()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertEquals("Light node-a", e.state.value.row("A").summary?.displayName)
    }

    @Test
    fun challengeResponseDevicesSkipAddNode() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(chResp, "node-a")))
        val cloud = FakeCloud()
        val e = engine(ble, cloud)

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        // The details are loaded once before the node is online, and again when it is online.
        assertEquals(listOf("initiate", "verify:node-a", "details:node-a", "details:node-a"), cloud.ops)
        assertTrue("sign:A" in ble.ops)
        assertFalse("associate:A" in ble.ops)
    }

    @Test
    fun aChallengeResponseNodeThatMissesWifiIsReportedAsAdded() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(chResp, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.CONFIG_FAILED)))))
        val e = engine(ble)

        e.run()

        val row = e.state.value.row("A")
        assertEquals(DeviceStage.WARNING, row.stage)
        assertEquals(DeviceIssue.ADDED_WITHOUT_WIFI, row.issue)
        assertEquals(DeviceIssue.WIFI_CONFIG_FAILED, row.wifiIssue)
        assertTrue(row.isRetryable)
    }

    @Test
    fun challengeFailureFailsTheDevice() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(chResp, "node-a")))
        val e = engine(ble, FakeCloud().apply { failInitiate = true })

        e.run()

        assertEquals(DeviceIssue.ASSOCIATION_FAILED, e.state.value.issue("A"))
        assertFalse(ble.ops.any { it.startsWith("wifi") })
    }

    @Test
    fun addNodeIsRetriedAndConfirmationOutcomesAreMapped() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(noPop, "node-b"),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        val cloud = FakeCloud().apply {
            addNodeFailures["node-a"] = 2
            addNodeFailures["node-b"] = 100
            confirmations["node-c"] = ArrayDeque(listOf(AddNodeOutcome.TIMED_OUT))
        }
        val e = engine(ble, cloud)

        e.run()

        val s = e.state.value
        assertEquals(DeviceStage.SUCCESS, s.stage("A"))
        assertEquals(3, cloud.ops.count { it == "add:node-a" })
        assertEquals(DeviceIssue.ADD_NODE_FAILED, s.issue("B"))
        assertEquals(7, cloud.ops.count { it == "add:node-b" })
        assertFalse(s.row("B").isRetryable)
        assertEquals(DeviceIssue.ASSOCIATION_TIMED_OUT, s.issue("C"))
    }

    @Test
    fun lateConfirmationsAndLateNodesAreCaughtUpAtTheEnd() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(noPop, "node-b"),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        val cloud = FakeCloud().apply {
            // A: not confirmed in its turn, confirmed by the end.
            confirmations["node-a"] = ArrayDeque(listOf(null, AddNodeOutcome.CONFIRMED))
            // B: offline through its 35 s window (19 checks, every 2 s), online at the end.
            offlineChecks["node-b"] = 19
            // C: never comes online.
            offlineChecks["node-c"] = 1000
            timeZones["node-a"] = TimeZoneTarget("Time", "TZ", null)
        }
        val e = engine(ble, cloud)

        e.run()

        val s = e.state.value
        assertEquals(DeviceStage.SUCCESS, s.stage("A"))
        assertTrue("tz:node-a:Time.TZ=Asia/Kolkata@1700000000" in cloud.ops)
        assertEquals(DeviceStage.SUCCESS, s.stage("B"))
        assertEquals(DeviceStage.WARNING, s.stage("C"))
        assertEquals(DeviceIssue.NODE_OFFLINE, s.issue("C"))
        assertEquals(3, s.added)
    }

    @Test
    fun unconfirmedWifiStillSucceedsWhenTheNodeComesOnline() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.UNCONFIRMED)))))
        val e = engine(ble)

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
    }

    @Test
    fun timeZoneFailureIsAWarning() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a")))
        val cloud = FakeCloud().apply {
            timeZones["node-a"] = TimeZoneTarget("Time", "TZ", "Timestamp")
            timeZoneFailures += "node-a"
        }
        val e = engine(ble, cloud)

        e.run()

        assertEquals(DeviceIssue.TIME_ZONE_FAILED, e.state.value.issue("A"))
        assertEquals(1, e.state.value.added)
    }

    // ---- stopping safely, unconfirmed mappings -----------------------------------------------

    @Test
    fun stoppingAtOnceIsOnlyOfferedBeforeADeviceHasTheCredentials() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a", wifiGate = gate)))
        val e = engine(ble)
        assertTrue(e.canStopNow)

        val job = launch { e.run() }
        advanceUntilIdle()
        assertEquals(DeviceStage.SENDING_WIFI, e.state.value.stage("A"))
        // The credentials are being sent, so cancelling now would leave the device half set up.
        assertFalse(e.canStopNow)

        gate.complete(Unit)
        job.join()
        assertTrue(e.canStopNow)
        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
    }

    @Test
    fun aMappedChallengeResponseNodeIsNotStoppedAtOnce() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(chResp, "node-a", wifiGate = gate)))
        val e = engine(ble)

        val job = launch { e.run() }
        advanceUntilIdle()
        assertFalse(e.canStopNow)
        gate.complete(Unit)
        job.join()
    }

    @Test
    fun anUnconfirmedMappingIsNotCountedAsAddedUntilTheCloudConfirmsIt() = runTest {
        val ble = FakeBle(
            linkedMapOf(
                "A" to FakeDevice(noPop, "node-a"),
                "B" to FakeDevice(noPop, "node-b"),
                "C" to FakeDevice(noPop, "node-c"),
            )
        )
        val cloud = FakeCloud().apply {
            // The cloud confirms no node in its turn or at the end of the run (the first two
            // values). The third value is its answer after the run.
            confirmations["node-a"] = ArrayDeque(listOf(null, null, AddNodeOutcome.CONFIRMED))
            confirmations["node-b"] = ArrayDeque(listOf(null, null, AddNodeOutcome.TIMED_OUT))
            confirmations["node-c"] = ArrayDeque(listOf(null, null, null))
            timeZones["node-a"] = TimeZoneTarget("Time", "TZ", null)
        }
        val e = engine(ble, cloud)

        e.run()

        assertEquals(DeviceIssue.ASSOCIATION_PENDING, e.state.value.issue("A"))
        assertEquals(0, e.state.value.added)

        // While the finished screen is open, the app keeps waiting for late answers from the
        // cloud and updates the cards.
        e.followUpPending()

        val s = e.state.value
        assertEquals(DeviceStage.SUCCESS, s.stage("A"))
        assertTrue("tz:node-a:Time.TZ=Asia/Kolkata@1700000000" in cloud.ops)
        assertEquals(DeviceIssue.ASSOCIATION_TIMED_OUT, s.issue("B"))
        assertEquals(DeviceIssue.ASSOCIATION_PENDING, s.issue("C"))
        assertEquals(1, s.added)
    }

    @Test
    fun aLinkDownBeforeTheCredentialsAreWrittenStillStartsTheDeviceOver() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(chResp, "node-a", loseLinkDuring = "wifi", linkLosses = 1)))
        val e = engine(ble)

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertEquals(2, ble.ops.count { it == "connect:A" })
        assertEquals(listOf("secret123"), ble.passwords)
    }

    @Test
    fun aBluedroidDeviceThatRejectsTheBuildPopIsAskedForItsOwn() = runTest {
        val ble = FakeBle(
            linkedMapOf("A" to FakeDevice(withPop, "node-a", pop = "own", dropLinkOnWrongPop = true))
        )
        val prompter = FakePrompter(pops = listOf("own"))
        val e = engine(ble, prompter = prompter, defaultPop = "build-pop")

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertTrue("session:A:build-pop" in ble.ops)
        assertTrue("session:A:own" in ble.ops)
        assertEquals(listOf("pop:A:false", "network:A:true"), prompter.asked)
    }

    @Test
    fun aStopThatArrivesWhileTheNextDeviceConnectsStopsItBeforeAnythingIsSent() = runTest {
        val ble = FakeBle(linkedMapOf("A" to FakeDevice(noPop, "node-a"), "B" to FakeDevice(noPop, "node-b")))
        lateinit var e: MultiDeviceProvisioner
        // The user cancels just after B's turn has started, while B is connecting.
        val counting = object : BleProvisioningPort by ble {
            override suspend fun connect(deviceId: String): DeviceCapabilities {
                if (deviceId == "B") e.requestStop()
                return ble.connect(deviceId)
            }
        }
        e = MultiDeviceProvisioner(counting, FakeCloud(), FakePrompter(), ble.devices.keys.map { BatchDevice(it, it) }, log = {})

        e.run()

        assertEquals(DeviceStage.SUCCESS, e.state.value.stage("A"))
        assertEquals(DeviceIssue.STOPPED, e.state.value.issue("B"))
        assertFalse("associate:B" in ble.ops)
        assertFalse("wifi:B" in ble.ops)
    }
}
