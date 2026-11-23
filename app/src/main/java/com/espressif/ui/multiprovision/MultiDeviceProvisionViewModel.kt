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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** A question the run is waiting on. Each one has its own id so it is shown only once. */
sealed class ProvisioningPrompt(val id: Int) {
    class Network(id: Int, val source: BatchDevice, val hasWifiScan: Boolean) : ProvisioningPrompt(id)
    class Pop(id: Int, val device: BatchDevice, val retry: Boolean) : ProvisioningPrompt(id)
    /** The password was refused for [device], and no device has joined [ssid] with it yet. */
    class WifiPassword(id: Int, val device: BatchDevice, val ssid: String) : ProvisioningPrompt(id)
}

data class MultiProvisionUiState(
    val run: RunState,
    val prompt: ProvisioningPrompt?,
    val running: Boolean,
)

/**
 * Owns one multi-device run for MultiDeviceProvisionActivity: the BLE and cloud ports, the
 * [MultiDeviceProvisioner] (the "engine"), and the questions it asks the user. A ViewModel
 * survives configuration changes, so the BLE link and the run stay alive when the screen is
 * recreated.
 */
class MultiDeviceProvisionViewModel(
    devices: List<BatchDevice>,
    private val ble: PortHandle<BleProvisioningPort>,
    private val cloud: PortHandle<CloudProvisioningPort>,
    defaultPop: String?,
    private val timings: ProvisioningTimings,
    log: (String) -> Unit = MultiDeviceProvisioner.androidLog,
) : ViewModel(), ProvisioningPrompter {

    private val prompt = MutableStateFlow<ProvisioningPrompt?>(null)
    private val running = MutableStateFlow(false)
    private var pendingAnswer: CompletableDeferred<Any?>? = null
    private var nextPromptId = 1

    /** The timer of the open PoP question. When it ends, the answer is [PopAnswer.NoAnswer]. */
    private var questionClock: Job? = null

    private val engine = MultiDeviceProvisioner(
        ble = ble.port,
        cloud = cloud.port,
        prompter = this,
        devices = devices,
        defaultPop = defaultPop,
        timings = timings,
        log = log,
    )

    val state: StateFlow<MultiProvisionUiState> =
        combine(engine.state, prompt, running) { run, p, r -> MultiProvisionUiState(run, p, r) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, MultiProvisionUiState(engine.state.value, null, false))

    private var job: Job? = null
    private var followUpJob: Job? = null

    /** Id of the network question that the Wi-Fi screen was opened for, so it opens only once. */
    var networkScreenOpenedFor = 0

    /** Whether the devices of this run were already counted for the in-app review. */
    var reviewTracked = false

    init {
        liveRuns++
        start()
    }

    private fun start() {
        followUpJob?.cancel()
        job = viewModelScope.launch {
            running.value = true
            try {
                engine.run()
            } finally {
                running.value = false
                // While the screen is open, late answers from the cloud still update the cards.
                followUpJob = viewModelScope.launch { engine.followUpPending() }
            }
        }
    }

    // ---- ProvisioningPrompter ---------------------------------------------------------------

    override suspend fun askWifiCredentials(source: BatchDevice, hasWifiScan: Boolean): WifiCredentials? =
        ask(ProvisioningPrompt.Network(nextPromptId++, source, hasWifiScan)) as WifiCredentials?

    override suspend fun askPop(device: BatchDevice, retry: Boolean): PopAnswer =
        ask(ProvisioningPrompt.Pop(nextPromptId++, device, retry)) as PopAnswer? ?: PopAnswer.Skip

    override suspend fun askWifiPassword(device: BatchDevice, ssid: String): WifiPasswordAnswer =
        ask(ProvisioningPrompt.WifiPassword(nextPromptId++, device, ssid)) as WifiPasswordAnswer? ?: WifiPasswordAnswer.Skip

    private suspend fun ask(request: ProvisioningPrompt): Any? {
        val answer = CompletableDeferred<Any?>()
        pendingAnswer = answer
        // Start the timer before the question is published. The screen can stop the timer as soon
        // as it sees the question, and that can be before this function goes on.
        if (request is ProvisioningPrompt.Pop) startQuestionClock(request.id)
        prompt.value = request
        try {
            return answer.await()
        } finally {
            questionClock?.cancel()
            questionClock = null
            pendingAnswer = null
            if (prompt.value?.id == request.id) prompt.value = null
        }
    }

    private fun startQuestionClock(promptId: Int) {
        questionClock?.cancel()
        questionClock = viewModelScope.launch {
            delay(timings.popAnswerTimeoutMs)
            answer(promptId, PopAnswer.NoAnswer)
        }
    }

    /** Stops the timer of the open question while the user decides whether to cancel. */
    fun holdQuestionClock(promptId: Int) {
        if (prompt.value?.id != promptId) return
        questionClock?.cancel()
        questionClock = null
    }

    /** Starts the timer of a PoP question from the beginning. Called when its dialog is shown. */
    fun restartQuestionClock(promptId: Int) {
        val open = prompt.value
        if (open is ProvisioningPrompt.Pop && open.id == promptId) startQuestionClock(promptId)
    }

    // ---- Answers from the screen --------------------------------------------------------------

    fun answerNetwork(promptId: Int, credentials: WifiCredentials?) = answer(promptId, credentials)

    /** Null skips the device. */
    fun answerPop(promptId: Int, pop: String?) = answer(promptId, pop?.let { PopAnswer.Entered(it) } ?: PopAnswer.Skip)

    fun answerWifiPassword(promptId: Int, answer: WifiPasswordAnswer) = answer(promptId, answer)

    private fun answer(promptId: Int, value: Any?) {
        if (prompt.value?.id == promptId) {
            pendingAnswer?.complete(value)
        }
    }

    // ---- Run control --------------------------------------------------------------------------

    /**
     * Stops the run as soon as it is safe. If the current device already has the Wi-Fi
     * credentials, or its node is already on the account, that device is finished first.
     * Otherwise the run stops at once. This is decided now and not when the cancel dialog opened,
     * because the run goes on while the dialog is open.
     */
    fun stop() {
        if (engine.canStopNow) {
            job?.cancel()
        } else {
            engine.requestStop()
        }
    }

    /** Sets up the failed and skipped devices again with the same network. */
    fun retryFailed() {
        if (job?.isActive == true) return
        if (engine.prepareRetry()) start()
    }

    override fun onCleared() {
        job?.cancel()
        ble.release()
        cloud.release()
        liveRuns--
        super.onCleared()
    }

    class Factory(
        private val devices: List<BatchDevice>,
        private val ble: () -> PortHandle<BleProvisioningPort>,
        private val cloud: () -> PortHandle<CloudProvisioningPort>,
        private val defaultPop: String?,
        private val timings: ProvisioningTimings,
        private val log: (String) -> Unit = MultiDeviceProvisioner.androidLog,
    ) : ViewModelProvider.Factory {

        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(MultiDeviceProvisionViewModel::class.java))
            return MultiDeviceProvisionViewModel(devices, ble(), cloud(), defaultPop, timings, log) as T
        }
    }

    companion object {
        /**
         * How many runs exist in this process. This is 0 after process death, so a restored
         * screen can tell that its run and its BLE link are gone. It must not start provisioning
         * again on its own.
         */
        @Volatile
        var liveRuns = 0
            private set
    }
}
