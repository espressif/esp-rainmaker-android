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

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.NoMatchingRootException
import androidx.test.espresso.NoMatchingViewException
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.lifecycle.Lifecycle
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.pressImeActionButton
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.base.DefaultFailureHandler
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.hasSibling
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.isNotChecked
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.espressif.AppConstants
import com.espressif.provisioning.DeviceConnectionEvent
import com.espressif.provisioning.ESPConstants
import com.espressif.provisioning.ESPDevice
import com.espressif.provisioning.ESPProvisionManager
import com.espressif.provisioning.WiFiAccessPoint
import com.espressif.provisioning.listeners.WiFiScanListener
import com.espressif.rainmaker.R
import com.espressif.ui.activities.BLEProvisionLanding
import com.espressif.ui.activities.MultiDeviceProvisionActivity
import com.espressif.ui.activities.WiFiScanActivity
import com.espressif.ui.adapters.BleDeviceListAdapter
import com.espressif.ui.models.BleDevice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import org.greenrobot.eventbus.EventBus
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Drives the multi-device screens with fake BLE and cloud ports, so neither ESP devices nor a
 * login are needed. The real Wi-Fi screens are used to choose the network.
 *
 * Optional instrumentation arguments: `screenshots=true` saves PNGs to the app's
 * files/screenshots folder, and `night=true` runs in dark mode.
 */
@RunWith(AndroidJUnit4::class)
class MultiDeviceProvisionScreensTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val saveScreenshots = arguments.getString("screenshots") == "true"
    private val night = arguments.getString("night") == "true"
    private val cloud = ScreenFakeCloud()

    @Before
    fun setUp() {
        instrumentation.runOnMainSync {
            AppCompatDelegate.setDefaultNightMode(
                if (night) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
        }
        // The real Wi-Fi screens close at once if the library has no ESPDevice, so create one.
        // The config screen also shows its name, which the fake BLE port updates on each connect.
        ESPProvisionManager.getInstance(context)
            .createESPDevice(ESPConstants.TransportType.TRANSPORT_BLE, ESPConstants.SecurityType.SECURITY_1)
            .deviceName = "PROV_8A31C2"
        // The wait helpers below repeat a view check until it passes, so many checks fail on the
        // way. Espresso's default handler would save a screenshot and a view dump for each
        // failure, which makes the tests slow. The error thrown here still contains the view
        // hierarchy if a view was not found.
        Espresso.setFailureHandler { error, _ -> throw error }
    }

    @After
    fun tearDown() {
        Espresso.setFailureHandler(DefaultFailureHandler(context))
        MultiProvisionModule.clearTestOverrides()
        // The Wi-Fi scan screen saves the password it was given for the network.
        context.getSharedPreferences(AppConstants.PREF_FILE_WIFI_NETWORKS, Context.MODE_PRIVATE)
            .edit().remove("Garage").commit()
    }

    @Test
    fun provisionsSeveralDevicesWithOneNetwork() {
        useFakes(
            linkedMapOf(
                A to FakeSpec(noPopNoScan, "node-a"),
                B to FakeSpec(noPop, "node-b"),
                C to FakeSpec(withPop, "node-c", pop = FAKE_POP),
            )
        )

        launch(A, B, C).use {
            // A needs no PoP and cannot scan for Wi-Fi networks, so the user types the network.
            waitForView(withId(R.id.et_ssid_input))
            screenshot("1_network_for_all_devices")
            onView(withId(R.id.et_ssid_input)).perform(replaceText("HomeWiFi"))
            onView(withId(R.id.et_password_input)).perform(replaceText("secret123"), closeSoftKeyboard())
            onView(withId(R.id.btn_next)).perform(pressInPlace())

            waitForText(context.getString(R.string.prov_step_1))
            screenshot("2_run_in_progress")

            // C needs a PoP. The user is asked for it after A and B, while C is connected.
            waitForDialogView(withText(context.getString(R.string.multi_prov_pop_message, "PROV_8A31E6")))
            screenshot("3_pop_on_its_turn")
            assertEquals(listOf("connect:$A", "connect:$B", "connect:$C"), fakes.connects)
            assertEquals(C, fakes.connectedDeviceId)
            onView(withId(R.id.et_input)).inRoot(isDialog()).perform(replaceText(FAKE_POP), closeSoftKeyboard())
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(pressInPlace())

            waitForText(context.getString(R.string.multi_prov_summary_done, 3, 3))
            screenshot("4_all_added")
            // The title of a card stays the Bluetooth name. Once the device is added, its status
            // shows the name from the node details.
            waitForStatus("PROV_8A31C2", context.getString(R.string.multi_prov_stage_success_named, "Kitchen Light"))
            waitForStatus("PROV_8A31E6", context.getString(R.string.multi_prov_stage_success_named, "Switch 1, Switch 2"))
            // B's details had nothing to show: its status is just "Added".
            waitForStatus("PROV_8A31D4", context.getString(R.string.multi_prov_stage_success))
            onView(withText("Kitchen Light")).check(doesNotExist())
            onView(withId(R.id.btn_done)).check(matches(isEnabled()))
            onView(withId(R.id.btn_retry_failed)).check(matches(androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(
                androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)))
        }
    }

    @Test
    fun theFirstDevicesPopIsAskedBeforeTheNetwork() {
        useFakes(
            linkedMapOf(
                A to FakeSpec(withPopNoScan, "node-a", pop = FAKE_POP),
                B to FakeSpec(noPop, "node-b"),
            )
        )

        launch(A, B).use {
            // A is first and needs a PoP. The user is asked for it while A is connected, before
            // they are asked for the network.
            waitForDialogView(withText(context.getString(R.string.multi_prov_pop_message, "PROV_8A31C2")))
            screenshot("10_pop_before_network")
            onView(withId(R.id.et_input)).inRoot(isDialog()).perform(replaceText("wrong"), closeSoftKeyboard())
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(pressInPlace())

            waitForDialogView(withText(context.getString(R.string.multi_prov_pop_rejected, "PROV_8A31C2")))
            screenshot("11_pop_rejected")
            // The keyboard's Done key submits the PoP.
            onView(withId(R.id.et_input)).inRoot(isDialog()).perform(replaceText(FAKE_POP), pressImeActionButton())

            waitForView(withId(R.id.et_ssid_input))
            onView(withId(R.id.et_ssid_input)).perform(replaceText("HomeWiFi"))
            onView(withId(R.id.et_password_input)).perform(replaceText("secret123"), closeSoftKeyboard())
            onView(withId(R.id.btn_next)).perform(pressInPlace())

            waitForText(context.getString(R.string.multi_prov_summary_done, 2, 2))
            assertEquals(listOf("connect:$A", "connect:$B"), fakes.connects)
        }
    }

    @Test
    fun aRunCanBeCancelledFromAPopQuestion() {
        useFakes(
            linkedMapOf(
                A to FakeSpec(noPopNoScan, "node-a"),
                B to FakeSpec(withPop, "node-b", pop = FAKE_POP),
                C to FakeSpec(noPop, "node-c"),
            )
        )

        launch(A, B, C).use {
            waitForView(withId(R.id.et_ssid_input))
            onView(withId(R.id.et_ssid_input)).perform(replaceText("HomeWiFi"))
            onView(withId(R.id.et_password_input)).perform(replaceText("secret123"), closeSoftKeyboard())
            onView(withId(R.id.btn_next)).perform(pressInPlace())

            // Back does nothing while the PoP question is open, so the run is cancelled with
            // "Cancel all".
            val question = withText(context.getString(R.string.multi_prov_pop_message, "PROV_8A31D4"))
            waitForDialogView(question)
            screenshot("12_pop_with_cancel")
            onView(withText(R.string.btn_cancel_all)).inRoot(isDialog()).perform(pressInPlace())

            // "Cancel all" asks for confirmation first. "Continue" shows the PoP question again.
            waitForDialogView(withText(R.string.multi_prov_cancel_message))
            onView(withText(R.string.btn_continue)).inRoot(isDialog()).perform(pressInPlace())
            waitForDialogView(question)

            onView(withText(R.string.btn_cancel_all)).inRoot(isDialog()).perform(pressInPlace())
            waitForDialogView(withText(R.string.multi_prov_cancel_message))
            onView(withText(R.string.btn_cancel_provisioning)).inRoot(isDialog()).perform(pressInPlace())

            waitForText(context.getString(R.string.multi_prov_summary_done, 1, 3))
            val retryText = context.resources.getQuantityString(R.plurals.btn_retry_devices, 2, 2)
            onView(withText(retryText)).check(matches(isDisplayed()))
            assertEquals(listOf("connect:$A", "connect:$B"), fakes.connects)
        }
    }

    @Test
    fun anUnansweredPopQuestionSkipsTheDeviceAndTheRunGoesOn() {
        useFakes(
            linkedMapOf(
                A to FakeSpec(noPopNoScan, "node-a"),
                B to FakeSpec(withPop, "node-b", pop = FAKE_POP),
                C to FakeSpec(noPop, "node-c"),
            ),
            // The app waits 90 s. A few seconds are enough for this test.
            timings = FAST.copy(popAnswerTimeoutMs = 3_000),
        )

        launch(A, B, C).use {
            typeNetwork("HomeWiFi", "secret123")

            // Nobody answers B's question: it closes, B is skipped and C is set up.
            waitForDialogView(withText(context.getString(R.string.multi_prov_pop_message, "PROV_8A31D4")))
            waitForText(context.getString(R.string.multi_prov_summary_done, 2, 3), timeoutMs = 30_000)
            onView(withText(context.getString(R.string.multi_prov_pop_message, "PROV_8A31D4"))).check(doesNotExist())
            waitForStatus("PROV_8A31D4", context.getString(R.string.multi_prov_issue_pop_unanswered))
            screenshot("27_pop_unanswered")
            onView(withText(context.resources.getQuantityString(R.plurals.btn_retry_devices, 1, 1))).check(matches(isDisplayed()))
            assertEquals(listOf("connect:$A", "connect:$B", "connect:$C"), fakes.connects)
        }
    }

    @Test
    fun decidingWhetherToCancelStopsThePopQuestionsClock() {
        useFakes(
            linkedMapOf(A to FakeSpec(noPopNoScan, "node-a"), B to FakeSpec(withPop, "node-b", pop = FAKE_POP)),
            timings = FAST.copy(popAnswerTimeoutMs = 5_000),
        )

        launch(A, B).use {
            typeNetwork("HomeWiFi", "secret123")
            val question = withText(context.getString(R.string.multi_prov_pop_message, "PROV_8A31D4"))
            waitForDialogView(question)

            // The user taps "Cancel all" and then thinks for longer than the 5 s limit of the PoP
            // question. The timer is stopped meanwhile, so B is not skipped.
            onView(withText(R.string.btn_cancel_all)).inRoot(isDialog()).perform(pressInPlace())
            waitForDialogView(withText(R.string.multi_prov_cancel_message))
            Thread.sleep(7_000)
            // "Continue" shows the PoP question again, and its timer starts over.
            onView(withText(R.string.btn_continue)).inRoot(isDialog()).perform(pressInPlace())
            waitForDialogView(question)
            onView(withId(R.id.et_input)).inRoot(isDialog()).perform(replaceText(FAKE_POP), pressImeActionButton())

            waitForText(context.getString(R.string.multi_prov_summary_done, 2, 2), timeoutMs = 30_000)
            assertEquals(listOf("connect:$A", "connect:$B"), fakes.connects)
        }
    }

    @Test
    fun aPopQuestionWaitingBehindTheCancelQuestionKeepsItsTime() {
        val holdB = CompletableDeferred<Unit>()
        useFakes(
            linkedMapOf(A to FakeSpec(noPopNoScan, "node-a"), B to FakeSpec(withPop, "node-b", pop = FAKE_POP, connectGate = holdB)),
            timings = FAST.copy(popAnswerTimeoutMs = 4_000),
        )

        launch(A, B).use {
            typeNetwork("HomeWiFi", "secret123")
            waitForResumed(MultiDeviceProvisionActivity::class.java)
            // A is added and B is connecting when the user taps Cancel.
            waitUntil(15_000) { assertTrue("connect:$B" in fakes.connects) }
            onView(withId(R.id.btn_cancel_run)).perform(pressInPlace())
            waitForDialogView(withText(R.string.multi_prov_cancel_message))

            // B's PoP question comes while the cancel dialog is open, so it is not shown yet. The
            // user takes longer to decide than the 4 s limit of the question.
            holdB.complete(Unit)
            Thread.sleep(7_000)
            onView(withText(R.string.btn_continue)).inRoot(isDialog()).perform(pressInPlace())

            // The question is shown only now, so its timer also starts now. B was not skipped.
            val question = withText(context.getString(R.string.multi_prov_pop_message, "PROV_8A31D4"))
            waitForDialogView(question)
            onView(withId(R.id.et_input)).inRoot(isDialog()).perform(replaceText(FAKE_POP), pressImeActionButton())
            waitForText(context.getString(R.string.multi_prov_summary_done, 2, 2), timeoutMs = 30_000)
        }
    }

    @Test
    fun cancelAsksFirstThenStopsTheRun() {
        val holdB = CompletableDeferred<Unit>()
        useFakes(
            linkedMapOf(
                A to FakeSpec(noPopNoScan, "node-a"),
                B to FakeSpec(noPop, "node-b", connectGate = holdB),
                C to FakeSpec(noPop, "node-c"),
            )
        )

        launch(A, B, C).use {
            typeNetwork("HomeWiFi", "secret123")
            waitForResumed(MultiDeviceProvisionActivity::class.java)
            // A is added and B is still connecting. Cancel is shown in place of Done.
            waitUntil(15_000) { assertTrue("connect:$B" in fakes.connects) }
            onView(withId(R.id.btn_cancel_run)).check(matches(isDisplayed()))
            onView(withId(R.id.btn_done)).check(matches(androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(
                androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)))

            // Back asks the same question as the Cancel button. "Continue" keeps the run going.
            androidx.test.espresso.Espresso.pressBack()
            waitForDialogView(withText(R.string.multi_prov_cancel_message))
            onView(withText(R.string.btn_continue)).inRoot(isDialog()).perform(pressInPlace())
            onView(withId(R.id.btn_cancel_run)).check(matches(isDisplayed()))

            onView(withId(R.id.btn_cancel_run)).perform(pressInPlace())
            waitForDialogView(withText(R.string.multi_prov_cancel_title))
            screenshot("20_cancel_confirm")
            onView(withText(R.string.btn_cancel_provisioning)).inRoot(isDialog()).perform(pressInPlace())

            // No device was half set up, so the run stops at once. B and C are not set up and can
            // be retried.
            waitForText(context.getString(R.string.multi_prov_summary_done, 1, 3))
            waitForStatus("PROV_8A31D4", context.getString(R.string.multi_prov_issue_stopped))
            waitForStatus("PROV_8A31E6", context.getString(R.string.multi_prov_issue_stopped))
            onView(withText(context.resources.getQuantityString(R.plurals.btn_retry_devices, 2, 2))).check(matches(isDisplayed()))
            onView(withId(R.id.btn_done)).check(matches(isDisplayed()))
            onView(withId(R.id.btn_cancel_run)).check(matches(androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(
                androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)))
            screenshot("21_cancelled")
            assertEquals(listOf("connect:$A", "connect:$B"), fakes.connects)
        }
    }

    @Test
    fun cancellingWhileADeviceHasTheCredentialsFinishesItFirst() {
        val holdWifi = CompletableDeferred<Unit>()
        useFakes(
            linkedMapOf(
                A to FakeSpec(noPopNoScan, "node-a"),
                B to FakeSpec(noPop, "node-b", wifiGate = holdWifi),
                C to FakeSpec(noPop, "node-c"),
            )
        )

        launch(A, B, C).use {
            typeNetwork("HomeWiFi", "secret123")
            waitForResumed(MultiDeviceProvisionActivity::class.java)
            // B has the credentials and is joining the network.
            waitUntil(20_000) { status("PROV_8A31D4").check(matches(withText(R.string.prov_step_2))) }

            onView(withId(R.id.btn_cancel_run)).perform(pressInPlace())
            waitForDialogView(withText(context.getString(R.string.multi_prov_cancel_after_title, "PROV_8A31D4")))
            screenshot("22_cancel_after_device")
            onView(withText(R.string.btn_cancel_after_device)).inRoot(isDialog()).perform(pressInPlace())

            // The run waits for B to finish, and the screen says so. Cancel is disabled now.
            waitForText(context.getString(R.string.multi_prov_summary_cancelling))
            onView(withId(R.id.btn_cancel_run)).check(matches(androidx.test.espresso.matcher.ViewMatchers.isNotEnabled()))
            holdWifi.complete(Unit)

            waitForText(context.getString(R.string.multi_prov_summary_done, 2, 3), timeoutMs = 30_000)
            waitForStatus("PROV_8A31E6", context.getString(R.string.multi_prov_issue_stopped))
            assertEquals(listOf("connect:$A", "connect:$B"), fakes.connects)
        }
    }

    @Test
    fun cancellingAtTheFirstPopQuestionClosesTheScreen() {
        useFakes(linkedMapOf(A to FakeSpec(withPopNoScan, "node-a", pop = FAKE_POP), B to FakeSpec(noPop, "node-b")))

        launch(A, B).use { scenario ->
            waitForDialogView(withText(context.getString(R.string.multi_prov_pop_message, "PROV_8A31C2")))
            onView(withText(R.string.btn_cancel_all)).inRoot(isDialog()).perform(pressInPlace())
            // "Cancel all" asks for confirmation first, and says that no device was set up yet.
            waitForDialogView(withText(R.string.multi_prov_cancel_nothing_message))
            onView(withText(R.string.btn_cancel_provisioning)).inRoot(isDialog()).perform(pressInPlace())

            // No network was chosen, so nothing was set up: the screen closes.
            waitUntil(5_000) { assertEquals(Lifecycle.State.DESTROYED, scenario.state) }
            assertEquals(listOf("connect:$A"), fakes.connects)
        }
    }

    @Test
    fun wifiFailuresAndUnreachableDevicesCanBeRetried() {
        useFakes(
            linkedMapOf(
                A to FakeSpec(noPopNoScan, "node-a", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.CONNECTED))),
                B to FakeSpec(noPop, "node-b", unreachable = true),
                C to FakeSpec(noPop, "node-c", wifiResults = ArrayDeque(listOf(WifiResult.NETWORK_NOT_FOUND))),
            )
        )

        launch(A, B, C).use {
            typeNetwork("HomeWiFi", "wrong-pass")

            // No device has joined yet, so the password may be wrong. The user is asked again.
            waitForDialogView(withText(R.string.multi_prov_wifi_password_title))
            screenshot("5_wifi_password_rejected")
            onView(withId(R.id.et_input)).inRoot(isDialog()).perform(replaceText("secret123"), closeSoftKeyboard())
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(pressInPlace())

            // C cannot find the network. It fails without a question. Retry can set it up later.
            waitForText(context.getString(R.string.multi_prov_summary_done, 1, 3))
            waitForStatus("PROV_8A31E6", context.getString(R.string.error_network_not_found))
            screenshot("7_finished_with_failures")
            val retryText = context.resources.getQuantityString(R.plurals.btn_retry_devices, 2, 2)
            onView(withText(retryText)).check(matches(isDisplayed()))
            assertEquals(listOf("wrong-pass", "secret123", "secret123"), fakes.passwords)
            assertEquals(listOf<String?>(A, C), fakes.resets)
        }
    }

    @Test
    fun wifiFailuresDoNotHoldUpTheRun() {
        useFakes(
            linkedMapOf(
                A to FakeSpec(noPopNoScan, "node-a"),
                // A joins with this password, so it is right. When B is refused, the run sends B
                // the password once more before B fails.
                B to FakeSpec(noPop, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.AUTH_FAILED, WifiResult.AUTH_FAILED))),
                C to FakeSpec(noPop, "node-c", wifiResults = ArrayDeque(listOf(WifiResult.NETWORK_NOT_FOUND))),
            )
        )

        launch(A, B, C).use {
            typeNetwork("HomeWiFi", "secret123")
            waitForResumed(MultiDeviceProvisionActivity::class.java)

            // Nobody answers anything: the run gets to the end on its own.
            waitForText(context.getString(R.string.multi_prov_summary_done, 1, 3), timeoutMs = 30_000)
            waitForStatus("PROV_8A31D4", context.getString(R.string.error_authentication_failed))
            waitForStatus("PROV_8A31E6", context.getString(R.string.error_network_not_found))
            screenshot("23_wifi_failures_unattended")
            // The app reset the Wi-Fi of each failed device before disconnecting it. B was
            // refused twice, so it was reset twice.
            assertEquals(listOf<String?>(B, B, C), fakes.resets)
            assertEquals(listOf("secret123", "secret123", "secret123", "secret123"), fakes.passwords)

            // Retry sets both up again from the start, with the same network.
            onView(withId(R.id.btn_retry_failed)).perform(pressInPlace())
            waitForText(context.getString(R.string.multi_prov_summary_done, 3, 3), timeoutMs = 30_000)
            screenshot("24_wifi_failures_retried")
            assertEquals(listOf("connect:$A", "connect:$B", "connect:$C", "connect:$B", "connect:$C"), fakes.connects)
        }
    }

    @Test
    fun aChallengeResponseDeviceThatMissesTheNetworkSaysWhy() {
        useFakes(
            linkedMapOf(
                A to FakeSpec(noPopNoScan, "node-a"),
                // Challenge-response adds B to the account before B gets the Wi-Fi credentials.
                B to FakeSpec(chRespNoScan, "node-b", wifiResults = ArrayDeque(listOf(WifiResult.NETWORK_NOT_FOUND))),
            )
        )

        launch(A, B).use {
            typeNetwork("HomeWiFi", "secret123")
            waitForResumed(MultiDeviceProvisionActivity::class.java)

            waitForText(context.getString(R.string.multi_prov_summary_done, 2, 2), timeoutMs = 30_000)
            val reason = context.getString(R.string.error_network_not_found)
            waitForStatus("PROV_8A31D4", context.getString(R.string.multi_prov_issue_added_without_wifi_reason, reason))
            screenshot("25_added_without_wifi_reason")
            onView(withText(context.resources.getQuantityString(R.plurals.btn_retry_devices, 1, 1))).check(matches(isDisplayed()))
        }
    }

    @Test
    fun theNetworkIsPickedFromTheFirstDevicesOwnScan() {
        grantScanPermissions()
        useFakes(linkedMapOf(A to FakeSpec(noPop, "node-a"), B to FakeSpec(noPopNoScan, "node-b")))
        val library = useFakeLibraryDevice(networks = listOf("HomeWiFi", "Garage"))

        launch(A, B).use {
            // A can scan, so the screen lists the networks A finds.
            waitForResumed(WiFiScanActivity::class.java)
            waitForView(withText(context.resources.getQuantityString(R.plurals.multi_prov_wifi_hint, 2, 2)))
            onView(withId(R.id.spinner_networks)).perform(pressInPlace())
            waitUntil(15_000) { onView(withText("Garage")).inRoot(isPlatformPopup()).check(matches(isDisplayed())) }
            onView(withText("Garage")).inRoot(isPlatformPopup()).perform(click())
            onView(withId(R.id.et_password)).perform(replaceText("garage-pass"), closeSoftKeyboard())
            screenshot("26_network_from_the_first_devices_scan")
            onView(withId(R.id.btn_start)).perform(pressInPlace())

            waitForResumed(MultiDeviceProvisionActivity::class.java)
            waitForText(context.getString(R.string.multi_prov_summary_done, 2, 2))
            onView(withText(context.resources.getQuantityString(R.plurals.multi_prov_header, 2, 2, "Garage"))).check(matches(isDisplayed()))
            assertEquals(listOf("garage-pass", "garage-pass"), fakes.passwords)
            // A scanned for networks once, and stayed connected for its own setup.
            assertEquals(1, library.scans)
            assertEquals(listOf("connect:$A", "connect:$B"), fakes.connects)
        }
    }

    @Test
    fun theRunSurvivesTheScreenBeingRecreated() {
        useFakes(
            linkedMapOf(
                A to FakeSpec(noPopNoScan, "node-a"),
                B to FakeSpec(noPop, "node-b"),
                C to FakeSpec(withPop, "node-c", pop = FAKE_POP),
            )
        )

        launch(A, B, C).use { scenario ->
            waitForView(withId(R.id.et_ssid_input))
            onView(withId(R.id.et_ssid_input)).perform(replaceText("HomeWiFi"))
            onView(withId(R.id.et_password_input)).perform(replaceText("secret123"), closeSoftKeyboard())
            onView(withId(R.id.btn_next)).perform(pressInPlace())
            waitForText(context.getString(R.string.prov_step_1))

            // A theme or font change during the run recreates the activity. The run must go on.
            scenario.recreate()
            val popQuestion = withText(context.getString(R.string.multi_prov_pop_message, "PROV_8A31E6"))
            waitForDialogView(popQuestion, timeoutMs = 30_000)
            scenario.recreate()
            // The PoP question is shown again after the second recreation.
            waitForDialogView(popQuestion)
            onView(withId(R.id.et_input)).inRoot(isDialog()).perform(replaceText(FAKE_POP), closeSoftKeyboard())
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(pressInPlace())

            waitForText(context.getString(R.string.multi_prov_summary_done, 3, 3))
            // A was connected only once, so recreating the screen did not start the run again.
            assertEquals(1, fakes.connects.count { it == "connect:$A" })
        }
    }

    @Test
    fun scanScreenSelectsSeveralDevicesAndStartsTheRun() {
        useFakes(linkedMapOf(A to FakeSpec(noPopNoScan, "node-a"), B to FakeSpec(noPop, "node-b")))

        launchScanScreen().use {
            screenshot("8_scan_list")

            // A tap on the row selects a device, as its checkbox does.
            onView(withText("PROV_8A31C2")).perform(click())
            checkbox("PROV_8A31D4").perform(pressInPlace())
            val provide = context.resources.getQuantityString(R.plurals.btn_provision_selected_devices, 2, 2)
            waitForText(provide)
            screenshot("9_two_selected")

            onView(withId(R.id.btn_provision_selected)).perform(pressInPlace())
            // The run starts at once: it connects A and opens the network screen for it.
            waitForView(withId(R.id.et_ssid_input))
            assertEquals(listOf("connect:$A"), fakes.connects.take(1))

            // Going back from the network screen ends the run and its screen.
            androidx.test.espresso.Espresso.pressBackUnconditionally()
            Thread.sleep(1_000)
        }
    }

    @Test
    fun selectAllTicksEveryListedDeviceAndDeselectAllClearsThem() {
        launchScanScreen().use { scenario ->
            val selectAll = onView(withId(R.id.btn_select_all))
            selectAll.check(matches(withText(R.string.btn_select_all)))

            // One device is selected by hand. "Select all" then selects the others too.
            onView(withText("PROV_8A31D4")).perform(click())
            selectAll.check(matches(withText(R.string.btn_select_all)))
            selectAll.perform(click())
            checkbox("PROV_8A31C2").check(matches(isChecked()))
            checkbox("PROV_8A31D4").check(matches(isChecked()))
            checkbox("PROV_8A31E6").check(matches(isChecked()))
            waitForText(context.resources.getQuantityString(R.plurals.btn_provision_selected_devices, 3, 3))
            selectAll.check(matches(withText(R.string.btn_deselect_all)))
            screenshot("19_select_all")
            // TalkBack reads it as a button.
            scenario.onActivity { activity ->
                val info = activity.findViewById<View>(R.id.btn_select_all).createAccessibilityNodeInfo()
                assertEquals(android.widget.Button::class.java.name, info.className)
            }

            // When one device is deselected by hand, the button changes back to "Select all".
            onView(withText("PROV_8A31E6")).perform(click())
            selectAll.check(matches(withText(R.string.btn_select_all)))
            selectAll.perform(click())
            selectAll.check(matches(withText(R.string.btn_deselect_all)))

            // "Deselect all" clears the selection. The list stays, with only Rescan below it.
            selectAll.perform(click())
            checkbox("PROV_8A31C2").check(matches(isNotChecked()))
            checkbox("PROV_8A31D4").check(matches(isNotChecked()))
            checkbox("PROV_8A31E6").check(matches(isNotChecked()))
            selectAll.check(matches(withText(R.string.btn_select_all)))
            onView(withId(R.id.rv_device_list)).check(matches(isDisplayed()))
            onView(withId(R.id.btn_scan)).check(matches(isDisplayed()))
        }
    }

    @Test
    fun tappingScannedDevicesSelectsThemAndRescanKeepsThem() {
        launchScanScreen().use { scenario ->
            var listHeight = 0
            scenario.onActivity { listHeight = it.findViewById<View>(R.id.rv_device_list).height }
            onView(withText("PROV_8A31C2")).perform(click())
            onView(withText("PROV_8A31E6")).perform(click())
            // Selecting a device does not move the list: Rescan is next to "Provision N devices".
            scenario.onActivity { assertEquals(listHeight, it.findViewById<View>(R.id.rv_device_list).height) }

            // Row taps select the devices rather than opening the single-device flow.
            checkbox("PROV_8A31C2").check(matches(isChecked()))
            checkbox("PROV_8A31D4").check(matches(isNotChecked()))
            checkbox("PROV_8A31E6").check(matches(isChecked()))
            onView(withId(R.id.rv_device_list)).check(matches(isDisplayed()))
            // TalkBack reads each row as the device's checkbox, with its state.
            scenario.onActivity { activity ->
                val rows = activity.findViewById<RecyclerView>(R.id.rv_device_list)
                val first = rows.findViewHolderForAdapterPosition(0)!!.itemView.createAccessibilityNodeInfo()
                val second = rows.findViewHolderForAdapterPosition(1)!!.itemView.createAccessibilityNodeInfo()
                assertTrue(first.isCheckable && first.isChecked)
                assertTrue(second.isCheckable && !second.isChecked)
            }
            val provideTwo = context.resources.getQuantityString(R.plurals.btn_provision_selected_devices, 2, 2)
            waitForText(provideTwo)
            // Rescan stays available while devices are selected.
            onView(allOf(withText(R.string.btn_scan_again), isDescendantOfA(withId(R.id.btn_rescan_selected))))
                .check(matches(isDisplayed()))
            screenshot("18_two_selected_with_rescan")

            // A second tap deselects.
            onView(withText("PROV_8A31E6")).perform(click())
            checkbox("PROV_8A31E6").check(matches(isNotChecked()))
            waitForText(context.resources.getQuantityString(R.plurals.btn_provision_selected_devices, 1, 1))
            onView(withText("PROV_8A31E6")).perform(click())

            // After a rescan, the devices that are found again are still selected.
            onView(withId(R.id.btn_rescan_selected)).perform(pressInPlace())
            waitUntil(20_000) {
                var scanning = true
                scenario.onActivity { scanning = field(it, "isScanning") }
                assertFalse("still scanning", scanning)
            }
            // The rescan found no device here, so "Select all" is hidden.
            onView(withId(R.id.btn_select_all)).check(matches(androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(
                androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)))
            showScanResults(scenario)
            checkbox("PROV_8A31C2").check(matches(isChecked()))
            checkbox("PROV_8A31D4").check(matches(isNotChecked()))
            checkbox("PROV_8A31E6").check(matches(isChecked()))
            waitForText(provideTwo)
        }
    }

    @Test
    fun aDevicesArrowSetsItUpOnItsOwn() {
        launchScanScreen().use { scenario ->
            onView(withText("PROV_8A31C2")).perform(click())

            // The arrows stay visible while devices are selected.
            val arrow = onView(allOf(withId(R.id.iv_arrow), hasSibling(withText("PROV_8A31D4"))))
            arrow.check(matches(isDisplayed()))
            arrow.check(matches(withContentDescription(context.getString(R.string.ble_device_provision_one, "PROV_8A31D4"))))
            arrow.perform(click())

            // The single-device flow starts for B, and A is no longer selected.
            assertSingleDeviceFlowStarted(scenario, "PROV_8A31D4")
        }
    }

    @Test
    fun aDropWhileConnectingIsReportedRatherThanLeavingABlankScreen() {
        launchScanScreen().use {
            onView(allOf(withId(R.id.iv_arrow), hasSibling(withText("PROV_8A31D4")))).perform(click())
            // The library reports most failed connections as DISCONNECTED, not as
            // CONNECTION_FAILED.
            instrumentation.runOnMainSync {
                EventBus.getDefault().post(DeviceConnectionEvent(ESPConstants.EVENT_DEVICE_DISCONNECTED))
            }
            waitForDialogView(withText("Failed to connect with device"))
        }
    }

    @Test
    fun aConnectedEventFromAnotherLinkIsIgnoredWhileConnecting() {
        launchScanScreen().use { scenario ->
            onView(allOf(withId(R.id.iv_arrow), hasSibling(withText("PROV_8A31D4")))).perform(click())
            // Another BLE link in the app connects. The library has not read B's version info
            // yet, so the screen can tell that this event is not for B.
            instrumentation.runOnMainSync {
                EventBus.getDefault().post(DeviceConnectionEvent(ESPConstants.EVENT_DEVICE_CONNECTED))
            }
            scenario.onActivity { activity ->
                assertTrue(field<Boolean>(activity, "isConnecting"))
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.ble_landing_progress_indicator).visibility)
            }
            // B's own result still reaches the screen.
            instrumentation.runOnMainSync {
                EventBus.getDefault().post(DeviceConnectionEvent(ESPConstants.EVENT_DEVICE_DISCONNECTED))
            }
            waitForDialogView(withText("Failed to connect with device"))
        }
    }

    @Test
    fun aTimedOutConnectionIgnoresItsLateEvents() {
        launchScanScreen().use { scenario ->
            onView(allOf(withId(R.id.iv_arrow), hasSibling(withText("PROV_8A31D4")))).perform(click())
            // No ESP device answers here: the 20 s timeout ends the attempt.
            waitForDialogView(withText(R.string.error_device_not_supported), timeoutMs = 30_000)
            scenario.onActivity { assertFalse(field<Boolean>(it, "isConnecting")) }
            // A late result for that attempt adds no second alert.
            instrumentation.runOnMainSync {
                EventBus.getDefault().post(DeviceConnectionEvent(ESPConstants.EVENT_DEVICE_DISCONNECTED))
            }
            onView(withText(R.string.error_device_not_supported)).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText("Failed to connect with device")).check(doesNotExist())
        }
    }

    @Test
    fun aRecreatedScanScreenKeepsItsListAndSelection() {
        launchScanScreen().use { scenario ->
            onView(withText("PROV_8A31C2")).perform(click())
            onView(withText("PROV_8A31E6")).perform(click())

            // A theme, font or display size change recreates the screen.
            scenario.recreate()
            // No scan is running for the recreated screen, so it shows no spinner.
            onView(withId(R.id.ble_landing_progress_indicator)).check(matches(androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(
                androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)))
            checkbox("PROV_8A31C2").check(matches(isChecked()))
            checkbox("PROV_8A31D4").check(matches(isNotChecked()))
            checkbox("PROV_8A31E6").check(matches(isChecked()))
            waitForText(context.resources.getQuantityString(R.plurals.btn_provision_selected_devices, 2, 2))
        }
    }

    @Test
    fun aConnectionInProgressSurvivesTheScreenBeingRecreated() {
        launchScanScreen().use { scenario ->
            onView(allOf(withId(R.id.iv_arrow), hasSibling(withText("PROV_8A31D4")))).perform(click())

            scenario.recreate()
            // The new screen is still connecting, and it still knows that the device is B.
            scenario.onActivity { activity ->
                assertTrue(field<Boolean>(activity, "isConnecting"))
                assertEquals("PROV_8A31D4", field<String>(activity, "connectingDeviceName"))
                assertEquals(View.GONE, activity.findViewById<View>(R.id.rv_device_list).visibility)
            }
            // The new screen gets the result of the connection.
            instrumentation.runOnMainSync {
                EventBus.getDefault().post(DeviceConnectionEvent(ESPConstants.EVENT_DEVICE_DISCONNECTED))
            }
            waitForDialogView(withText("Failed to connect with device"))
            // The old screen's 20 s connection timeout must not fire after that screen is gone.
            // It would show a second, wrong alert over the new screen.
            Thread.sleep(21_000)
            onView(withText("Failed to connect with device")).inRoot(isDialog()).check(matches(isDisplayed()))
        }
    }

    @Test
    fun oneSelectedDeviceIsSetUpOnItsOwn() {
        launchScanScreen().use { scenario ->
            onView(withText("PROV_8A31E6")).perform(click())
            waitForText(context.resources.getQuantityString(R.plurals.btn_provision_selected_devices, 1, 1))
            onView(withId(R.id.btn_provision_selected)).perform(pressInPlace())

            assertSingleDeviceFlowStarted(scenario, "PROV_8A31E6")
        }
    }

    // ---- helpers ------------------------------------------------------------------------

    private lateinit var fakes: ScreenFakeBle

    private fun useFakes(devices: Map<String, FakeSpec>, timings: ProvisioningTimings = FAST) {
        fakes = ScreenFakeBle(context, devices)
        MultiProvisionModule.setTestOverrides(ble = { fakes }, cloud = { cloud }, timings = timings)
    }

    /**
     * Replaces the library's device from setUp with a [FakeLibraryDevice]. WiFiScanActivity scans
     * with the library's device directly, and there is no real ESP device here that could answer.
     */
    private fun useFakeLibraryDevice(networks: List<String>): FakeLibraryDevice {
        val device = FakeLibraryDevice(context, networks).apply { deviceName = "PROV_8A31C2" }
        val field = ESPProvisionManager::class.java.getDeclaredField("espDevice").apply { isAccessible = true }
        field.set(ESPProvisionManager.getInstance(context), device)
        return device
    }

    /**
     * Opens the BLE scan screen with A, B and C in its list. There are no real ESP devices here,
     * so they are added to the list after the library's own scan has stopped.
     */
    private fun launchScanScreen(): ActivityScenario<BLEProvisionLanding> {
        val bluetooth = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        assumeTrue("Bluetooth must be on for the scan screen", bluetooth != null && bluetooth.isEnabled)
        grantScanPermissions()
        val intent = Intent(context, BLEProvisionLanding::class.java)
            .putExtra(AppConstants.KEY_SECURITY_TYPE, AppConstants.SEC_TYPE_1)
        val scenario = ActivityScenario.launch<BLEProvisionLanding>(intent)
        Thread.sleep(7_000) // the library's BLE scan stops itself after 6 s
        showScanResults(scenario)
        return scenario
    }

    /** Adds A, B and C to the scan screen's list, as the real scan does for a device it finds. */
    private fun showScanResults(scenario: ActivityScenario<BLEProvisionLanding>) {
        val bluetooth = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        scenario.onActivity { activity ->
            val list = field<ArrayList<BleDevice>>(activity, "deviceList")
            val uuids = field<HashMap<android.bluetooth.BluetoothDevice, String>>(activity, "bluetoothDevices")
            for ((address, name) in listOf(A to "PROV_8A31C2", B to "PROV_8A31D4", C to "PROV_8A31E6")) {
                val device = bluetooth.getRemoteDevice(address)
                list.add(BleDevice(name, device))
                uuids[device] = SERVICE_UUID
            }
            field<BleDeviceListAdapter>(activity, "adapter").notifyDataSetChanged()
            activity.findViewById<RecyclerView>(R.id.rv_device_list).visibility = View.VISIBLE
            BLEProvisionLanding::class.java.getDeclaredMethod("updateSelectionUi")
                .apply { isAccessible = true }
                .invoke(activity)
        }
    }

    /** The status line of the progress card titled [bluetoothName]. */
    private fun status(bluetoothName: String) =
        onView(allOf(withId(R.id.tv_device_status), hasSibling(withText(bluetoothName))))

    /**
     * Waits until the status line of the card titled [bluetoothName] reads [text]. The cards
     * change through an async list diff, which Espresso does not wait for. So the summary can say
     * "Finished" a moment before the last card shows its final status.
     */
    private fun waitForStatus(bluetoothName: String, text: String, timeoutMs: Long = 5_000) = waitUntil(timeoutMs) {
        status(bluetoothName).check(matches(withText(text)))
    }

    private fun checkbox(deviceName: String) =
        onView(allOf(withId(R.id.cb_select_device), hasSibling(withText(deviceName))))

    /**
     * Checks that the scan screen is connecting to [deviceName] with the single-device flow, and
     * that no device is selected.
     */
    private fun assertSingleDeviceFlowStarted(scenario: ActivityScenario<BLEProvisionLanding>, deviceName: String) {
        try {
            scenario.onActivity { activity ->
                assertEquals(deviceName, field<String>(activity, "connectingDeviceName"))
                assertFalse(field<BleDeviceListAdapter>(activity, "adapter").isSelectionActive)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.rv_device_list).visibility)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.btn_select_all).visibility)
                // A new prefix starts a scan, so the prefix button is disabled while connecting.
                assertFalse(activity.findViewById<View>(R.id.btn_change_prefix).isEnabled)
            }
        } finally {
            // There is no real ESP device here, so end the connection attempt before the screen's
            // timeout shows an alert.
            ESPProvisionManager.getInstance(context).espDevice?.disconnectDevice()
        }
    }

    /** Types the network on the Wi-Fi config screen and taps Next. */
    private fun typeNetwork(ssid: String, password: String) {
        waitForView(withId(R.id.et_ssid_input))
        onView(withId(R.id.et_ssid_input)).perform(replaceText(ssid))
        onView(withId(R.id.et_password_input)).perform(replaceText(password), closeSoftKeyboard())
        onView(withId(R.id.btn_next)).perform(pressInPlace())
    }

    private fun launch(vararg ids: String): ActivityScenario<MultiDeviceProvisionActivity> {
        val bluetooth = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val selected = ArrayList(ids.mapIndexed { i, id ->
            SelectedBleDevice("PROV_8A31${"C2D4E6"[i * 2]}${"C2D4E6"[i * 2 + 1]}", bluetooth.getRemoteDevice(id), SERVICE_UUID)
        })
        val intent = Intent(context, MultiDeviceProvisionActivity::class.java)
            .putParcelableArrayListExtra(MultiDeviceProvisionActivity.EXTRA_SELECTED_DEVICES, selected)
            .putExtra(AppConstants.KEY_SECURITY_TYPE, AppConstants.SEC_TYPE_1)
        return ActivityScenario.launch(intent)
    }

    private fun grantScanPermissions() {
        val automation = instrumentation.uiAutomation
        val permissions = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_SCAN
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        }
        permissions.forEach { automation.grantRuntimePermission(context.packageName, it) }
    }

    private fun <T> field(target: Any, name: String): T {
        val f = target.javaClass.getDeclaredField(name)
        f.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return f.get(target) as T
    }

    /**
     * Clicks the view directly. A tap on screen coordinates can miss while a dialog moves up
     * above the keyboard.
     */
    private fun pressInPlace() = object : ViewAction {
        override fun getConstraints(): Matcher<View> = isEnabled()
        override fun getDescription() = "click the view directly"
        override fun perform(uiController: UiController, view: View) {
            view.performClick()
            uiController.loopMainThreadUntilIdle()
        }
    }

    private fun waitForView(matcher: Matcher<View>, timeoutMs: Long = 15_000) = waitUntil(timeoutMs) {
        onView(matcher).check(matches(isDisplayed()))
    }

    private fun waitForDialogView(matcher: Matcher<View>, timeoutMs: Long = 15_000) = waitUntil(timeoutMs) {
        onView(matcher).inRoot(isDialog()).check(matches(isDisplayed()))
    }

    private fun waitForText(text: String, timeoutMs: Long = 15_000) = waitUntil(timeoutMs) {
        onView(allOf(withText(text), isDisplayed())).check(matches(isDisplayed()))
    }

    /**
     * Waits until an activity of [type] is in the foreground. Right after a tap that opens or
     * closes a screen, a view check can still pick the old screen. Espresso then waits 10 s for
     * that screen to get the window focus, which does not happen.
     */
    private fun waitForResumed(type: Class<out Activity>, timeoutMs: Long = 15_000) = waitUntil(timeoutMs) {
        var resumed = false
        instrumentation.runOnMainSync {
            resumed = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .any { type.isInstance(it) }
        }
        assertTrue("${type.simpleName} is not in the foreground", resumed)
    }

    /**
     * Repeats [check] until it passes or the time is over. Espresso does not know about the
     * delays of a run, so it cannot wait for them itself.
     */
    private fun waitUntil(timeoutMs: Long, check: () -> Unit) {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            try {
                check()
                return
            } catch (e: Throwable) {
                if (e !is NoMatchingViewException && e !is NoMatchingRootException && e !is AssertionError &&
                    e !is RuntimeException
                ) throw e
                if (System.currentTimeMillis() > end) throw e
                Thread.sleep(150)
            }
        }
    }

    private fun screenshot(name: String) {
        if (!saveScreenshots) return
        instrumentation.waitForIdleSync()
        Thread.sleep(500)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        val folder = File(context.filesDir, "screenshots").apply { mkdirs() }
        val file = File(folder, if (night) "multi_${name}_night.png" else "multi_$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val A = "24:0A:C4:8A:31:C2"
        const val B = "24:0A:C4:8A:31:D4"
        const val C = "24:0A:C4:8A:31:E6"
        const val SERVICE_UUID = "021a9004-0382-4aea-bff4-6b3f1c5adfb4"

        /**
         * The fake devices' PoP. The run tries the build's PoP from local.properties first, so
         * this must not be one a developer would set there (the README's example is abcd1234).
         */
        const val FAKE_POP = "fake-pop-8a31"

        val noPop = DeviceCapabilities(listOf("wifi_scan", "no_pop"), securityType = AppConstants.SEC_TYPE_1)
        val noPopNoScan = DeviceCapabilities(listOf("wifi_prov", "no_pop"), securityType = AppConstants.SEC_TYPE_1)
        val withPop = DeviceCapabilities(listOf("wifi_scan"), securityType = AppConstants.SEC_TYPE_1)
        val withPopNoScan = DeviceCapabilities(listOf("wifi_prov"), securityType = AppConstants.SEC_TYPE_1)
        val chRespNoScan = DeviceCapabilities(
            listOf("wifi_prov", "no_pop"), rmakerExtraCaps = listOf("ch_resp"), securityType = AppConstants.SEC_TYPE_1,
        )

        /** Short delays, so that a run takes only seconds but each stage can still be seen. */
        val FAST = ProvisioningTimings(
            connectAttempts = 1,
            connectRetryDelayMs = 100,
            settleAfterDisconnectMs = 150,
            addNodeFirstDelayMs = 300,
            addNodeRetryDelayMs = 100,
            addNodeAttempts = 2,
            associationConfirmTimeoutMs = 1_000,
            nodeDetailsDelayMs = 100,
            nodeStatusPollMs = 100,
            nodeOnlineTimeoutMs = 500,
            wifiResendDelayMs = 300,
            catchUpConfirmMs = 100,
        )
    }
}

private class FakeSpec(
    val caps: DeviceCapabilities,
    val nodeId: String,
    val pop: String? = null,
    val unreachable: Boolean = false,
    val wifiResults: ArrayDeque<WifiResult> = ArrayDeque(listOf(WifiResult.CONNECTED)),
    /** Holds back the connection of the device until this is completed. */
    val connectGate: CompletableDeferred<Unit>? = null,
    /**
     * Holds back the Wi-Fi result of the device until this is completed. The device has accepted
     * the credentials by then.
     */
    val wifiGate: CompletableDeferred<Unit>? = null,
)

/** Fake BLE port for the screens. Most requests take a moment, as with a real device. */
private class ScreenFakeBle(private val context: Context, private val devices: Map<String, FakeSpec>) : BleProvisioningPort {
    val connects = mutableListOf<String>()
    val passwords = mutableListOf<String>()
    /** The device each Wi-Fi reset went to, in order. */
    val resets = mutableListOf<String?>()
    override var connectedDeviceId: String? = null

    override fun connectedCapabilities() = connectedDeviceId?.let { devices.getValue(it).caps }

    override fun isLinkUp() = connectedDeviceId != null

    override suspend fun connect(deviceId: String): DeviceCapabilities {
        connects += "connect:$deviceId"
        delay(600)
        val spec = devices.getValue(deviceId)
        spec.connectGate?.await()
        if (spec.unreachable) throw BleOperationException(BleOperationException.Kind.TIMED_OUT, "not found")
        connectedDeviceId = deviceId
        // Like the library, store the name of the connected device in the ESPDevice. The Wi-Fi
        // config screen shows it.
        ESPProvisionManager.getInstance(context).espDevice?.deviceName = "PROV_" + deviceId.takeLast(8).replace(":", "")
        return spec.caps
    }

    override suspend fun createSession(pop: String?) {
        delay(300)
        val spec = devices.getValue(connectedDeviceId!!)
        if (spec.pop != null && spec.pop != pop) throw SessionRejectedException("wrong PoP")
    }

    override suspend fun associateUser(userId: String, secretKey: String): String {
        delay(300)
        return devices.getValue(connectedDeviceId!!).nodeId
    }

    override suspend fun signChallenge(challenge: String) = SignedChallenge(devices.getValue(connectedDeviceId!!).nodeId, "00")

    override suspend fun provisionWifi(ssid: String, password: String, onApplied: () -> Unit): WifiResult {
        passwords += password
        val spec = devices.getValue(connectedDeviceId!!)
        delay(900)
        onApplied()
        spec.wifiGate?.await()
        delay(900)
        return spec.wifiResults.removeFirstOrNull() ?: WifiResult.CONNECTED
    }

    override suspend fun resetWifi(): Boolean {
        resets += connectedDeviceId
        delay(200)
        return true
    }

    override fun disconnect() {
        connectedDeviceId = null
    }
}

/** A fake of the library's ESPDevice for WiFiScanActivity. Its Wi-Fi scan finds [networks]. */
private class FakeLibraryDevice(context: Context, private val networks: List<String>) :
    ESPDevice(context, ESPConstants.TransportType.TRANSPORT_BLE, ESPConstants.SecurityType.SECURITY_1) {

    @Volatile
    var scans = 0

    override fun disconnectDevice() = Unit

    override fun scanNetworks(wifiScanListener: WiFiScanListener) {
        scans++
        val found = ArrayList(networks.mapIndexed { i, ssid ->
            WiFiAccessPoint().apply {
                wifiName = ssid
                rssi = -45 - 10 * i
                security = ESPConstants.WIFI_WPA2_PSK.toInt()
            }
        })
        // The library answers from its own thread once the device has scanned.
        Thread {
            Thread.sleep(500)
            wifiScanListener.onWifiListReceived(found)
        }.start()
    }
}

/**
 * The device names and types that the cloud has for the added nodes: node-a has one device, and
 * node-c has two of the same type. node-b has no details, so it is not listed.
 */
private val SUMMARIES = mapOf(
    "node-a" to NodeSummary(null, listOf(NodeSummary.DeviceInfo("Kitchen Light", AppConstants.ESP_DEVICE_LIGHT_BULB))),
    "node-c" to NodeSummary(
        null,
        listOf(
            NodeSummary.DeviceInfo("Switch 1", AppConstants.ESP_DEVICE_SWITCH),
            NodeSummary.DeviceInfo("Switch 2", AppConstants.ESP_DEVICE_SWITCH),
        ),
    ),
)

/** Fake cloud port for the screens. Every node is added and is online. */
private class ScreenFakeCloud : CloudProvisioningPort {
    override val userId = "user-1"
    override suspend fun initiateChallenge() = Challenge("req", "challenge")
    override suspend fun verifyChallenge(requestId: String, nodeId: String, signatureHex: String) = Unit
    override suspend fun addNode(nodeId: String, secretKey: String) = delay(200)
    override suspend fun awaitNodeAdded(nodeId: String, timeoutMs: Long): AddNodeOutcome {
        delay(300)
        return AddNodeOutcome.CONFIRMED
    }

    override suspend fun refreshNodeDetails(nodeId: String) = delay(200)
    override fun nodeSummary(nodeId: String) = SUMMARIES[nodeId]
    override suspend fun isNodeOnline(nodeId: String) = true
    override fun timeZoneTarget(nodeId: String): TimeZoneTarget? = null
    override suspend fun setTimeZone(nodeId: String, target: TimeZoneTarget, timeZoneId: String, epochSeconds: Long) = Unit
}
