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

package com.espressif.ui.activities

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.espressif.AppConstants
import com.espressif.rainmaker.BuildConfig
import com.espressif.rainmaker.R
import com.espressif.rainmaker.databinding.ActivityMultiDeviceProvisionBinding
import com.espressif.rainmaker.databinding.DialogMultiDeviceInputBinding
import com.espressif.ui.multiprovision.BatchDevice
import com.espressif.ui.multiprovision.BleTarget
import com.espressif.ui.multiprovision.DeviceStage
import com.espressif.ui.multiprovision.MultiDeviceProgressAdapter
import com.espressif.ui.multiprovision.MultiDeviceProvisionViewModel
import com.espressif.ui.multiprovision.MultiProvisionModule
import com.espressif.ui.multiprovision.MultiProvisionUiState
import com.espressif.ui.multiprovision.ProvisioningPrompt
import com.espressif.ui.multiprovision.RunState
import com.espressif.ui.multiprovision.SelectedBleDevice
import com.espressif.ui.multiprovision.WifiCredentials
import com.espressif.ui.multiprovision.WifiPasswordAnswer
import com.espressif.utils.InAppReviewManager
import com.espressif.utils.InsetsUtils
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.launch

/**
 * Sets up several BLE devices one after another with the same Wi-Fi network, and shows a card for
 * each device. The BLE scan screen opens it when more than one device is selected.
 *
 * The Wi-Fi screen is opened for the first device that can be set up. All devices then use the
 * network that the user picks, and are set up in the order of the scan list. If a device needs a
 * PoP, the user is asked for it when it is that device's turn.
 *
 * A device that cannot join the network does not stop the others. The user is asked only if the
 * password was refused and no device has joined with it yet, because it may be mistyped. Devices
 * that failed can be set up again with Retry.
 */
class MultiDeviceProvisionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMultiDeviceProvisionBinding
    private lateinit var viewModel: MultiDeviceProvisionViewModel
    private val adapter = MultiDeviceProgressAdapter()

    private var promptDialog: AlertDialog? = null
    private var shownPromptId = 0
    private var stopDialog: AlertDialog? = null

    /** The [stopKey] of the run when the cancel dialog was opened. */
    private var stopDialogKey: String? = null
    private var lastActiveIndex = -1

    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = onBackRequested()
    }

    /** Opens the Wi-Fi scan or config screen, which returns the network that the user chose. */
    private val networkScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (!::viewModel.isInitialized) return@registerForActivityResult
        val prompt = viewModel.state.value.prompt as? ProvisioningPrompt.Network ?: return@registerForActivityResult
        viewModel.answerNetwork(prompt.id, chosenNetwork(result))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMultiDeviceProvisionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val selected = IntentCompat.getParcelableArrayListExtra(
            intent, EXTRA_SELECTED_DEVICES, SelectedBleDevice::class.java
        ).orEmpty()
        if (selected.isEmpty()) {
            finish()
            return
        }
        if (savedInstanceState != null && MultiDeviceProvisionViewModel.liveRuns == 0) {
            // The screen was restored after the app's process had been killed, so the BLE link
            // and the run are gone. Do not start the run again, because the user would not expect
            // that. If the run had already finished, no message is needed: its devices are on the
            // home screen. The saved flag can be out of date (the run may have finished in the
            // background), so the message does not say how the run ended.
            if (savedInstanceState.getBoolean(STATE_RUN_IN_PROGRESS, true)) {
                Toast.makeText(this, R.string.multi_prov_session_expired, Toast.LENGTH_LONG).show()
            }
            finish()
            return
        }

        val devices = selected.map { BatchDevice(it.bluetoothDevice.address, it.name) }
        val targets = selected.associate { it.bluetoothDevice.address to BleTarget(it.bluetoothDevice, it.serviceUuid) }
        val securityType = intent.getIntExtra(AppConstants.KEY_SECURITY_TYPE, AppConstants.SEC_TYPE_DEFAULT)

        initViews()
        viewModel = ViewModelProvider(
            this,
            MultiDeviceProvisionViewModel.Factory(
                devices = devices,
                ble = { MultiProvisionModule.createBlePort(applicationContext, targets, securityType) },
                cloud = { MultiProvisionModule.createCloudPort(applicationContext) },
                defaultPop = BuildConfig.POP,
                timings = MultiProvisionModule.timings,
            )
        )[MultiDeviceProvisionViewModel::class.java]

        // This callback is enabled only during the run, when leaving must be confirmed. After the
        // run, the system handles back, which keeps its predictive back animation.
        onBackPressedDispatcher.addCallback(this, backCallback)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::viewModel.isInitialized) {
            outState.putBoolean(STATE_RUN_IN_PROGRESS, viewModel.state.value.running)
        }
    }

    override fun onDestroy() {
        promptDialog?.dismiss()
        stopDialog?.dismiss()
        super.onDestroy()
    }

    private fun initViews() {
        setSupportActionBar(binding.toolbarLayout.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(false)
        supportActionBar?.setDisplayShowHomeEnabled(false)
        supportActionBar?.setTitle(R.string.title_activity_multi_device_provision)

        binding.rvDevices.layoutManager = LinearLayoutManager(this)
        binding.rvDevices.adapter = adapter
        binding.rvDevices.itemAnimator = null

        binding.btnDone.textBtn.setText(R.string.btn_done)
        binding.btnDone.ivArrow.visibility = View.GONE
        binding.btnDone.root.setOnClickListener { finish() }
        binding.btnCancelRun.textBtn.setText(R.string.btn_cancel)
        binding.btnCancelRun.root.setOnClickListener { askToCancel() }
        binding.btnRetryFailed.root.setOnClickListener { viewModel.retryFailed() }
    }

    private fun render(state: MultiProvisionUiState) {
        val run = state.run
        if (run.cancelled && !state.running) {
            // The user went back from the Wi-Fi screen: nothing was set up.
            finish()
            return
        }

        binding.tvNetwork.text = if (run.ssid == null) {
            resources.getQuantityString(R.plurals.multi_prov_header_checking, run.total, run.total)
        } else {
            resources.getQuantityString(R.plurals.multi_prov_header, run.total, run.total, run.ssid)
        }
        binding.tvSummary.text = when {
            !state.running && run.ssid == null -> getString(R.string.multi_prov_summary_none)
            !state.running -> getString(R.string.multi_prov_summary_done, run.added, run.total)
            run.stopping -> getString(R.string.multi_prov_summary_cancelling)
            run.ssid == null -> getString(R.string.multi_prov_summary_checking)
            else -> getString(R.string.multi_prov_summary_running, run.added, run.total)
        }
        adapter.submitList(run.rows)

        val activeIndex = run.rows.indexOfFirst { it.stage.isActive }
        if (activeIndex >= 0 && activeIndex != lastActiveIndex) {
            binding.rvDevices.smoothScrollToPosition(activeIndex)
        }
        lastActiveIndex = activeIndex

        val done = !state.running
        // During the run, Cancel is shown in place of Done. Once the user has confirmed the
        // cancel, the button is disabled until the current device is finished.
        binding.btnDone.root.visibility = if (done) View.VISIBLE else View.GONE
        binding.btnCancelRun.root.visibility = if (done) View.GONE else View.VISIBLE
        binding.btnCancelRun.root.isEnabled = !run.stopping
        binding.btnCancelRun.root.alpha = if (run.stopping) 0.5f else 1f
        val retryable = if (done) run.retryable else 0
        binding.btnRetryFailed.root.visibility = if (retryable > 0) View.VISIBLE else View.GONE
        if (retryable > 0) {
            binding.btnRetryFailed.textBtn.text = resources.getQuantityString(R.plurals.btn_retry_devices, retryable, retryable)
        }

        backCallback.isEnabled = state.running
        if (stopDialog?.isShowing == true && stopDialogKey != stopKey(run)) {
            // The run has moved on, so the dialog no longer describes what cancelling would do.
            stopDialog?.dismiss()
        }
        if (state.running) {
            // A run can take minutes; keep the screen on so the user can follow it.
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            stopDialog?.dismiss()
            trackReviewOnce(state)
        }
        showPrompt(state.prompt)
    }

    private fun trackReviewOnce(state: MultiProvisionUiState) {
        if (viewModel.reviewTracked || state.run.added == 0) return
        viewModel.reviewTracked = true
        // Count the devices at the end, so that a review request never covers a question during
        // the run.
        val reviews = InAppReviewManager.getInstance(this)
        repeat(state.run.added) { reviews.trackDeviceAddition(this) }
    }

    private fun onBackRequested() {
        if (!viewModel.state.value.running) {
            finish()
            return
        }
        askToCancel()
    }

    /**
     * Asks the user to confirm before the run is cancelled. Used by the Cancel button, by back,
     * and by "Cancel all" in a question.
     *
     * The run goes on while this dialog is open. How it stops is therefore decided when the user
     * confirms: at once if no device has the Wi-Fi credentials, or else after the current device.
     *
     * @param onConfirmed called when the user confirms. By default, the run stops. If no network
     * was chosen yet, the screen closes too, because nothing was set up.
     * @param onKeepGoing called when the user continues. By default, the question that was open
     * before is shown again.
     */
    private fun askToCancel(onConfirmed: () -> Unit = ::cancelRun, onKeepGoing: () -> Unit = ::showCurrentPrompt) {
        val state = viewModel.state.value
        if (!state.running) return
        if (state.run.stopping) {
            Toast.makeText(this, R.string.multi_prov_summary_cancelling, Toast.LENGTH_SHORT).show()
            onKeepGoing()
            return
        }
        if (stopDialog?.isShowing == true) return

        val run = state.run
        val active = run.activeRow
        stopDialogKey = stopKey(run)
        var confirmed = false
        val confirm = { confirmed = true; onConfirmed() }
        val builder = AlertDialog.Builder(this)
        when {
            run.ssid == null -> builder
                .setTitle(R.string.multi_prov_cancel_title)
                .setMessage(R.string.multi_prov_cancel_nothing_message)
                .setPositiveButton(R.string.btn_cancel_provisioning) { _, _ -> confirm() }
            active != null && active.stage in COMMITTED_STAGES -> {
                // If the run stopped now, the device could be on Wi-Fi but not on the account.
                // The dialog uses the same device name as the card.
                val name = active.device.name
                builder
                    .setTitle(getString(R.string.multi_prov_cancel_after_title, name))
                    .setMessage(getString(R.string.multi_prov_cancel_after_message, name))
                    .setPositiveButton(R.string.btn_cancel_after_device) { _, _ -> confirm() }
            }
            else -> builder
                .setTitle(R.string.multi_prov_cancel_title)
                .setMessage(R.string.multi_prov_cancel_message)
                .setPositiveButton(R.string.btn_cancel_provisioning) { _, _ -> confirm() }
        }
        builder.setNegativeButton(R.string.btn_continue, null)
        val dialog = builder.create()
        // The dialog is closed by a button, by back, or because the run moved on. Questions are
        // not shown while this dialog is open, and a button's listener runs before the dialog is
        // closed. So wait for the dismiss before the question is shown again.
        dialog.setOnDismissListener { if (!confirmed) onKeepGoing() }
        stopDialog = dialog
        dialog.show()
    }

    /**
     * Cancels the run as soon as it is safe. Before a network is chosen nothing has been set
     * up, so the screen closes too.
     */
    private fun cancelRun() {
        val noNetworkYet = viewModel.state.value.run.ssid == null
        viewModel.stop()
        if (noNetworkYet) finish()
    }

    private fun showCurrentPrompt() {
        // The cancel dialog is also dismissed when the screen goes away. Show no question then.
        if (isFinishing || isDestroyed) return
        showPrompt(viewModel.state.value.prompt)
    }

    /**
     * Describes what cancelling would do right now. If this changes while the cancel dialog is
     * open, the dialog is out of date and is closed. The dialog that names no device has the same
     * key for every device, so it stays open when the run moves to the next one.
     */
    private fun stopKey(run: RunState): String {
        if (run.ssid == null) return "none"
        val active = run.activeRow
        return if (active != null && active.stage in COMMITTED_STAGES) "after:${active.device.id}" else "now"
    }

    // ---- Questions --------------------------------------------------------------------------

    private fun showPrompt(prompt: ProvisioningPrompt?) {
        if (prompt == null) {
            promptDialog?.dismiss()
            promptDialog = null
            shownPromptId = 0
            return
        }
        // While the cancel dialog is open, questions are not shown. The timer of a PoP question
        // stops meanwhile, because the user has not seen the question yet.
        if (stopDialog?.isShowing == true) {
            if (prompt is ProvisioningPrompt.Pop) viewModel.holdQuestionClock(prompt.id)
            return
        }
        if (prompt is ProvisioningPrompt.Network) {
            openNetworkScreen(prompt)
            return
        }
        if (prompt.id == shownPromptId && promptDialog?.isShowing == true) return
        promptDialog?.dismiss()
        shownPromptId = prompt.id
        val dialog = when (prompt) {
            is ProvisioningPrompt.Pop -> popDialog(prompt)
            is ProvisioningPrompt.WifiPassword -> wifiPasswordDialog(prompt)
            is ProvisioningPrompt.Network -> return
        }
        InsetsUtils.keepDialogAboveKeyboard(dialog)
        promptDialog = dialog
        dialog.show()
        // The timer of a PoP question starts over each time the question is shown, for example
        // after Continue or on a recreated screen.
        viewModel.restartQuestionClock(prompt.id)
    }

    private fun openNetworkScreen(prompt: ProvisioningPrompt.Network) {
        // Open the Wi-Fi screen only once per question. A recreated screen still gets the result
        // through the launcher.
        if (viewModel.networkScreenOpenedFor == prompt.id) return
        viewModel.networkScreenOpenedFor = prompt.id
        val screen = if (prompt.hasWifiScan) WiFiScanActivity::class.java else WiFiConfigActivity::class.java
        val intent = Intent(this, screen)
        intent.putExtra(AppConstants.KEY_DEVICE_NAME, prompt.source.name)
        intent.putExtra(AppConstants.KEY_MULTI_DEVICE_PROVISIONING, true)
        intent.putExtra(AppConstants.KEY_MULTI_DEVICE_COUNT, viewModel.state.value.run.total)
        networkScreen.launch(intent)
    }

    /** The network a Wi-Fi screen returned, or null when the user went back. */
    private fun chosenNetwork(result: ActivityResult): WifiCredentials? {
        val data = result.data ?: return null
        val ssid = data.getStringExtra(AppConstants.KEY_SSID)
        if (result.resultCode != RESULT_OK || ssid.isNullOrEmpty()) return null
        return WifiCredentials(ssid, data.getStringExtra(AppConstants.KEY_PASSWORD) ?: "")
    }

    private fun popDialog(prompt: ProvisioningPrompt.Pop): AlertDialog {
        val input = DialogMultiDeviceInputBinding.inflate(layoutInflater)
        input.tvInputMessage.text = getString(
            if (prompt.retry) R.string.multi_prov_pop_rejected else R.string.multi_prov_pop_message,
            prompt.device.name
        )
        input.etInput.setHint(R.string.hint_pop)
        input.etInput.inputType = InputType.TYPE_CLASS_TEXT
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.title_activity_pop)
            .setView(input.root)
            .setCancelable(false)
            .setPositiveButton(R.string.provision, null)
            .setNegativeButton(R.string.btn_skip_device) { _, _ -> viewModel.answerPop(prompt.id, null) }
            // Back does not work while this dialog is open, so the dialog has its own cancel
            // button. The timer of the question stops while the user decides.
            .setNeutralButton(R.string.btn_cancel_all) { _, _ ->
                askToCancel()
                if (stopDialog?.isShowing == true) viewModel.holdQuestionClock(prompt.id)
            }
            .create()
        dialog.setOnShowListener {
            input.etInput.requestFocus()
            val provide = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            provide.setOnClickListener {
                val pop = input.etInput.text?.toString()?.trim().orEmpty()
                if (pop.isEmpty()) {
                    input.layoutInput.error = getString(R.string.enter_device_key)
                } else {
                    dialog.dismiss()
                    viewModel.answerPop(prompt.id, pop)
                }
            }
            submitOnDone(input, provide)
        }
        return dialog
    }

    /** Makes the keyboard's Done key press [button]. */
    private fun submitOnDone(input: DialogMultiDeviceInputBinding, button: Button) {
        input.etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                button.performClick()
                true
            } else {
                false
            }
        }
    }

    /** Shown when the password was refused and no device has joined with it yet. */
    private fun wifiPasswordDialog(prompt: ProvisioningPrompt.WifiPassword): AlertDialog {
        val input = DialogMultiDeviceInputBinding.inflate(layoutInflater)
        input.tvInputMessage.text = getString(R.string.multi_prov_wifi_password_message, prompt.device.name, prompt.ssid)
        input.etInput.setHint(R.string.hint_password)
        input.etInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        // Setting a password input type in code switches the font to monospace.
        input.etInput.typeface = Typeface.DEFAULT
        input.layoutInput.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.multi_prov_wifi_password_title)
            .setView(input.root)
            .setCancelable(false)
            .setPositiveButton(R.string.btn_retry, null)
            .setNegativeButton(R.string.btn_skip_device) { _, _ ->
                viewModel.answerWifiPassword(prompt.id, WifiPasswordAnswer.Skip)
            }
            .setNeutralButton(R.string.btn_cancel_all) { _, _ ->
                askToCancel(onConfirmed = { viewModel.answerWifiPassword(prompt.id, WifiPasswordAnswer.StopAll) })
            }
            .create()
        dialog.setOnShowListener {
            input.etInput.requestFocus()
            val retry = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            submitOnDone(input, retry)
            retry.setOnClickListener {
                val password = input.etInput.text?.toString().orEmpty()
                if (password.isEmpty()) {
                    input.layoutInput.error = getString(R.string.error_password_empty)
                } else {
                    dialog.dismiss()
                    viewModel.answerWifiPassword(prompt.id, WifiPasswordAnswer.Retry(password))
                }
            }
        }
        return dialog
    }

    companion object {
        /** ArrayList of [SelectedBleDevice], in the order shown on the scan screen. */
        const val EXTRA_SELECTED_DEVICES = "multi_device_selected_devices"

        private const val STATE_RUN_IN_PROGRESS = "run_in_progress"

        /** Stages in which stopping at once could leave the device half set up. */
        private val COMMITTED_STAGES = setOf(
            DeviceStage.SENDING_WIFI,
            DeviceStage.CONFIRMING_WIFI,
            DeviceStage.CONFIRMING_ASSOCIATION,
            DeviceStage.SETTING_UP,
        )
    }
}
