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

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.espressif.AppConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Tests the timer of the PoP question, which skips the device if nobody answers in time. The
 * timer is in the ViewModel. The screen tells the ViewModel to stop it while the user decides
 * whether to cancel, and to start it over when the question is shown again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MultiDeviceProvisionViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val timeout = ProvisioningTimings().popAnswerTimeoutMs

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    /**
     * A fake BLE port with one device, whose PoP is "right". No run here goes further than the
     * network question that follows the session, so the later requests are never made.
     */
    private class PopDevice : BleProvisioningPort {
        private val caps = DeviceCapabilities(listOf("wifi_scan"), securityType = AppConstants.SEC_TYPE_1)
        override var connectedDeviceId: String? = null
        override fun connectedCapabilities() = connectedDeviceId?.let { caps }
        override fun isLinkUp() = connectedDeviceId != null

        override suspend fun connect(deviceId: String): DeviceCapabilities {
            connectedDeviceId = deviceId
            return caps
        }

        override suspend fun createSession(pop: String?) {
            if (pop != "right") throw SessionRejectedException("wrong pop")
        }

        override suspend fun associateUser(userId: String, secretKey: String): String = error("not reached")
        override suspend fun signChallenge(challenge: String): SignedChallenge = error("not reached")
        override suspend fun provisionWifi(ssid: String, password: String, onApplied: () -> Unit): WifiResult =
            error("not reached")
        override suspend fun resetWifi(): Boolean = error("not reached")

        override fun disconnect() {
            connectedDeviceId = null
        }
    }

    private object NoCloud : CloudProvisioningPort {
        override val userId = "user-1"
        override suspend fun initiateChallenge(): Challenge = error("not reached")
        override suspend fun verifyChallenge(requestId: String, nodeId: String, signatureHex: String): Unit = error("not reached")
        override suspend fun addNode(nodeId: String, secretKey: String): Unit = error("not reached")
        override suspend fun awaitNodeAdded(nodeId: String, timeoutMs: Long): AddNodeOutcome? = error("not reached")
        override suspend fun refreshNodeDetails(nodeId: String): Unit = error("not reached")
        override fun nodeSummary(nodeId: String): NodeSummary? = null
        override suspend fun isNodeOnline(nodeId: String): Boolean = error("not reached")
        override fun timeZoneTarget(nodeId: String): TimeZoneTarget? = null
        override suspend fun setTimeZone(nodeId: String, target: TimeZoneTarget, timeZoneId: String, epochSeconds: Long): Unit =
            error("not reached")
    }

    /** A run of one device that needs a PoP. */
    private fun newRun(): MultiDeviceProvisionViewModel {
        val factory = MultiDeviceProvisionViewModel.Factory(
            devices = listOf(BatchDevice("A", "PROV_A")),
            ble = { PortHandle<BleProvisioningPort>(PopDevice()) {} },
            cloud = { PortHandle<CloudProvisioningPort>(NoCloud) {} },
            defaultPop = null,
            timings = ProvisioningTimings(settleAfterDisconnectMs = 0),
            // The engine logs to android.util.Log by default, which JVM tests do not have.
            log = {},
        )
        return ViewModelProvider(store, factory)[MultiDeviceProvisionViewModel::class.java]
    }

    /** Starts a run of one device that needs a PoP, and returns it waiting at the question. */
    private fun TestScope.startRun(): Pair<MultiDeviceProvisionViewModel, ProvisioningPrompt.Pop> {
        val vm = newRun()
        runCurrent()
        val question = vm.state.value.prompt
        assertTrue("asked for the PoP: $question", question is ProvisioningPrompt.Pop)
        return vm to question as ProvisioningPrompt.Pop
    }

    private fun MultiDeviceProvisionViewModel.row() = state.value.run.rows.single()

    @Test
    fun aQuestionNobodyAnswersSkipsTheDeviceWhenItsTimeIsUp() = runTest(dispatcher) {
        val (vm, _) = startRun()

        advanceTimeBy(timeout - 1)
        runCurrent()
        assertEquals(DeviceStage.WAITING_FOR_POP, vm.row().stage)

        advanceTimeBy(1)
        runCurrent()
        assertNull(vm.state.value.prompt)
        assertEquals(DeviceStage.SKIPPED, vm.row().stage)
        assertEquals(DeviceIssue.POP_UNANSWERED, vm.row().issue)
    }

    @Test
    fun theClockStopsWhileTheUserDecidesAndStartsOverWhenTheQuestionIsBack() = runTest(dispatcher) {
        val (vm, question) = startRun()

        // The user taps "Cancel all" with 10 s left. However long they then think, the device is
        // not skipped.
        advanceTimeBy(timeout - 10_000)
        vm.holdQuestionClock(question.id)
        advanceTimeBy(10 * timeout)
        runCurrent()
        assertEquals(question.id, vm.state.value.prompt?.id)
        assertEquals(DeviceStage.WAITING_FOR_POP, vm.row().stage)

        // "Continue" shows the question again, with the whole time to answer it.
        vm.restartQuestionClock(question.id)
        advanceTimeBy(timeout - 1)
        runCurrent()
        assertEquals(DeviceStage.WAITING_FOR_POP, vm.row().stage)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(DeviceIssue.POP_UNANSWERED, vm.row().issue)
    }

    @Test
    fun anAnswerInTimeIsUsedAndNothingTimesOutAfterIt() = runTest(dispatcher) {
        val (vm, question) = startRun()

        advanceTimeBy(timeout - 1)
        vm.answerPop(question.id, "right")
        runCurrent()
        // The session is created, so the run asks for the network next, without a time limit.
        advanceTimeBy(10 * timeout)
        runCurrent()
        assertEquals(DeviceStage.READY, vm.row().stage)
        assertTrue(vm.state.value.prompt is ProvisioningPrompt.Network)
    }

    @Test
    fun clockCallsForAnotherQuestionChangeNothing() = runTest(dispatcher) {
        val (vm, question) = startRun()

        vm.holdQuestionClock(question.id + 1)
        advanceTimeBy(timeout - 1)
        vm.restartQuestionClock(question.id + 1)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(DeviceIssue.POP_UNANSWERED, vm.row().issue)
    }
}
