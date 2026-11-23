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
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.espressif.AppConstants
import com.espressif.provisioning.DeviceConnectionEvent
import com.espressif.provisioning.ESPConstants
import com.espressif.provisioning.ESPDevice
import com.espressif.provisioning.ESPProvisionManager
import com.espressif.provisioning.listeners.ProvisionListener
import com.espressif.provisioning.listeners.ResponseListener
import com.espressif.ui.Utils
import com.google.protobuf.ByteString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import rainmaker.EspRmakerUserMapping
import rmaker_ch_resp.EspRmakerChalResp
import java.nio.charset.StandardCharsets

/** What the library needs to connect to a scanned device. */
data class BleTarget(val bluetoothDevice: BluetoothDevice, val serviceUuid: String)

/** Timeouts for requests to the device; the library itself has none. */
data class BleTimeouts(
    val connectMs: Long = 20_000,
    val sessionMs: Long = 20_000,
    val requestMs: Long = 15_000,
    /** Needed because the library keeps polling a "connecting" device every 5 s without a limit. */
    val wifiMs: Long = 90_000,
)

/**
 * Passes the library's connection events on as a flow. They do not say which device they are for.
 * EventBus calls subscribers by reflection, so this class and its method must stay public.
 */
class DeviceConnectionEventRelay {

    // The event types are the ESPConstants.EVENT_DEVICE_* constants, which have the type Short.
    private val _events = MutableSharedFlow<Short>(extraBufferCapacity = 64)
    val events: SharedFlow<Short> = _events.asSharedFlow()

    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onEvent(event: DeviceConnectionEvent) {
        _events.tryEmit(event.eventType)
    }

    fun register() {
        if (!EventBus.getDefault().isRegistered(this)) EventBus.getDefault().register(this)
    }

    fun unregister() {
        if (EventBus.getDefault().isRegistered(this)) EventBus.getDefault().unregister(this)
    }
}

/**
 * The [BleProvisioningPort] that uses ESPProvisionManager, which holds one ESPDevice at a time.
 *
 * The library has no timeouts. If a device disappears during a request, the request never ends
 * and keeps the library's lock, so the next request would block the calling (main) thread. That
 * is why every request here ends when the device answers, when the link drops, or when a timeout
 * is over. After a timeout, nothing more is sent to the device until it has been disconnected.
 *
 * The library reports a dropped link with a DeviceConnectionEvent, which does not say which
 * device it is for. Other Bluetooth connections in the app (the devices that
 * BleLocalControlManager controls) cause the same events. So an event counts for this device only
 * if the system no longer reports the device as connected. BleLocalControlManager finds its
 * dropped devices in a similar way.
 */
class EspBleProvisioningPort(
    context: Context,
    private val targets: Map<String, BleTarget>,
    private val securityType: Int,
    private val timeouts: BleTimeouts = BleTimeouts(),
) : BleProvisioningPort {

    private val appContext = context.applicationContext
    private val provisionManager = ESPProvisionManager.getInstance(appContext)
    private val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?
    private val relay = DeviceConnectionEventRelay()
    private val mainHandler = Handler(Looper.getMainLooper())

    override var connectedDeviceId: String? = null
        private set
    private var connectedCaps: DeviceCapabilities? = null

    /** The connected device has stopped answering. The library may still be waiting for it. */
    private var unresponsive = false

    /** Starts listening for connection events. Call before connecting anything. */
    fun start() = relay.register()

    /** Stops listening and closes the link. */
    fun stop() {
        disconnect()
        relay.unregister()
    }

    override fun connectedCapabilities(): DeviceCapabilities? = connectedCaps

    override fun isLinkUp(): Boolean {
        val id = connectedDeviceId ?: return false
        val target = targets[id] ?: return true
        return isGattConnected(target)
    }

    override suspend fun connect(deviceId: String): DeviceCapabilities {
        disconnect()
        val target = targets[deviceId]
            ?: throw BleOperationException(BleOperationException.Kind.FAILED, "Unknown device $deviceId")
        if (bluetoothManager?.adapter?.isEnabled != true) {
            // While Bluetooth is off, connectGatt returns null and the library posts no event.
            throw BleOperationException(BleOperationException.Kind.BLUETOOTH_OFF, "Bluetooth is off")
        }

        Utils.createESPDevice(appContext, ESPConstants.TransportType.TRANSPORT_BLE, securityType)
        val espDevice = provisionManager.espDevice

        val event = coroutineScope {
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                relay.events.first {
                    when (it) {
                        // The library posts this event after it has read the device's version
                        // info. If there is no version info yet, the event is for another
                        // Bluetooth connection.
                        ESPConstants.EVENT_DEVICE_CONNECTED -> espDevice.versionInfo != null
                        ESPConstants.EVENT_DEVICE_CONNECTION_FAILED,
                        ESPConstants.EVENT_DEVICE_DISCONNECTED -> !isGattConnected(target)
                        else -> false
                    }
                }
            }
            try {
                espDevice.connectBLEDevice(target.bluetoothDevice, target.serviceUuid)
            } catch (e: RuntimeException) {
                // SecurityException: the BLUETOOTH_CONNECT permission is missing.
                // IllegalArgumentException: the scan result had no service UUID.
                waiter.cancel()
                throw BleOperationException(BleOperationException.Kind.FAILED, "Cannot connect: ${e.message}", e)
            }
            val result = withTimeoutOrNull(timeouts.connectMs) { waiter.await() }
            waiter.cancel()
            result
        }

        if (event != ESPConstants.EVENT_DEVICE_CONNECTED) {
            espDevice.disconnectDevice()
            throw BleOperationException(
                if (event == null) BleOperationException.Kind.TIMED_OUT else BleOperationException.Kind.LINK_LOST,
                "Could not connect ${target.bluetoothDevice.address} (event $event)"
            )
        }

        // Store these in the ESPDevice, so that the Wi-Fi screens can check this device's link.
        espDevice.bluetoothDevice = target.bluetoothDevice
        espDevice.primaryServiceUuid = target.serviceUuid
        // As in BLEProvisionLanding, the version info of the device decides the security type.
        Utils.setSecurityTypeFromVersionInfo(appContext)
        val caps = DeviceCapabilities.from(
            espDevice.versionInfo,
            espDevice.deviceCapabilities,
            espDevice.securityType.ordinal
        )
        connectedDeviceId = deviceId
        connectedCaps = caps
        unresponsive = false
        Log.d(TAG, "Connected $deviceId, caps $caps")
        return caps
    }

    override suspend fun createSession(pop: String?) {
        val espDevice = requireDevice()
        if (pop != null) {
            espDevice.proofOfPossession = pop
        }
        val outcome = request<Unit>(timeouts.sessionMs) { result ->
            espDevice.initSession(object : ResponseListener {
                override fun onSuccess(returnData: ByteArray?) {
                    result.complete(Unit)
                }

                override fun onFailure(e: Exception) {
                    result.completeExceptionally(SessionRejectedException("Session failed: ${e.message}", e))
                }
            })
        }
        outcome.valueOrThrow("create session")
    }

    override suspend fun associateUser(userId: String, secretKey: String): String {
        val request = EspRmakerUserMapping.RMakerConfigPayload.newBuilder()
            .setMsg(EspRmakerUserMapping.RMakerConfigMsgType.TypeCmdSetUserMapping)
            .setCmdSetUserMapping(
                EspRmakerUserMapping.CmdSetUserMapping.newBuilder()
                    .setUserID(userId)
                    .setSecretKey(secretKey)
                    .build()
            )
            .build()
        val response = sendToEndpoint(AppConstants.HANDLER_RM_USER_MAPPING, request.toByteArray())
        val payload = try {
            EspRmakerUserMapping.RMakerConfigPayload.parseFrom(response).respSetUserMapping
        } catch (e: Exception) {
            throw BleOperationException(BleOperationException.Kind.FAILED, "Bad user mapping response", e)
        }
        if (payload.status != EspRmakerUserMapping.RMakerConfigStatus.Success || payload.nodeId.isNullOrEmpty()) {
            throw BleOperationException(BleOperationException.Kind.FAILED, "User mapping status ${payload.status}")
        }
        return payload.nodeId
    }

    override suspend fun signChallenge(challenge: String): SignedChallenge {
        val request = EspRmakerChalResp.RMakerChRespPayload.newBuilder()
            .setMsg(EspRmakerChalResp.RMakerChRespMsgType.TypeCmdChallengeResponse)
            .setStatus(EspRmakerChalResp.RMakerChRespStatus.Success)
            .setCmdChallengeResponsePayload(
                EspRmakerChalResp.CmdCRPayload.newBuilder()
                    .setPayload(ByteString.copyFrom(challenge.toByteArray(StandardCharsets.UTF_8)))
                    .build()
            )
            .build()
        val response = sendToEndpoint(AppConstants.HANDLER_RM_CH_RESP, request.toByteArray())
        val payload = try {
            EspRmakerChalResp.RMakerChRespPayload.parseFrom(response)
        } catch (e: Exception) {
            throw BleOperationException(BleOperationException.Kind.FAILED, "Bad challenge response", e)
        }
        if (payload.status != EspRmakerChalResp.RMakerChRespStatus.Success) {
            throw BleOperationException(BleOperationException.Kind.FAILED, "Challenge status ${payload.status}")
        }
        val signed = payload.respChallengeResponsePayload
        val hex = StringBuilder(signed.payload.size() * 2)
        for (b in signed.payload.toByteArray()) {
            hex.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return SignedChallenge(signed.nodeId, hex.toString())
    }

    override suspend fun provisionWifi(ssid: String, password: String, onApplied: () -> Unit): WifiResult {
        val espDevice = requireDevice()
        val outcome = request<WifiResult>(timeouts.wifiMs) { result ->
            espDevice.provision(ssid, password, object : ProvisionListener {
                override fun createSessionFailed(e: Exception) {
                    result.completeExceptionally(SessionRejectedException("Session failed: ${e.message}", e))
                }

                override fun wifiConfigSent() = Unit

                override fun wifiConfigFailed(e: Exception) {
                    result.complete(WifiResult.CONFIG_FAILED)
                }

                override fun wifiConfigApplied() {
                    mainHandler.post(onApplied)
                }

                override fun wifiConfigApplyFailed(e: Exception) {
                    result.complete(WifiResult.CONFIG_FAILED)
                }

                override fun provisioningFailedFromDevice(failureReason: ESPConstants.ProvisionFailureReason) {
                    result.complete(
                        when (failureReason) {
                            ESPConstants.ProvisionFailureReason.AUTH_FAILED -> WifiResult.AUTH_FAILED
                            ESPConstants.ProvisionFailureReason.NETWORK_NOT_FOUND -> WifiResult.NETWORK_NOT_FOUND
                            ESPConstants.ProvisionFailureReason.DEVICE_DISCONNECTED -> WifiResult.UNCONFIRMED
                            else -> WifiResult.FAILED_UNKNOWN
                        }
                    )
                }

                override fun deviceProvisioningSuccess() {
                    result.complete(WifiResult.CONNECTED)
                }

                override fun onProvisioningFailed(e: Exception) {
                    result.complete(WifiResult.UNCONFIRMED)
                }
            })
        }
        return when (outcome) {
            is Outcome.Value -> outcome.value
            // A device may stop BLE after it has joined the network, before the app has read the
            // status. One that is still "connecting" after the timeout may also join later. So
            // let the cloud steps decide, as ProvisionActivity does when Wi-Fi is not confirmed.
            Outcome.LinkLost, Outcome.TimedOut -> WifiResult.UNCONFIRMED
        }
    }

    override suspend fun resetWifi(): Boolean {
        val espDevice = requireDevice()
        val outcome = request<Boolean>(timeouts.requestMs) { result ->
            espDevice.resetWifiStatus(object : ResponseListener {
                override fun onSuccess(returnData: ByteArray?) {
                    result.complete(true)
                }

                override fun onFailure(e: Exception) {
                    result.complete(false)
                }
            })
        }
        return outcome.valueOrThrow("Wi-Fi reset")
    }

    override fun disconnect() {
        // If a Wi-Fi scan is still waiting for its answer on this link, it ends with the link.
        provisionManager.espDevice?.let { scanEnded(it) }
        try {
            provisionManager.espDevice?.disconnectDevice()
        } catch (e: Exception) {
            Log.w(TAG, "Disconnect failed: ${e.message}")
        }
        connectedDeviceId = null
        connectedCaps = null
        unresponsive = false
    }

    private suspend fun sendToEndpoint(path: String, data: ByteArray): ByteArray {
        val espDevice = requireDevice()
        val outcome = request<ByteArray>(timeouts.requestMs) { result ->
            espDevice.sendDataToCustomEndPoint(path, data, object : ResponseListener {
                override fun onSuccess(returnData: ByteArray?) {
                    if (returnData != null) {
                        result.complete(returnData)
                    } else {
                        result.completeExceptionally(
                            BleOperationException(BleOperationException.Kind.FAILED, "Empty response from $path")
                        )
                    }
                }

                override fun onFailure(e: Exception) {
                    result.completeExceptionally(
                        BleOperationException(BleOperationException.Kind.FAILED, "Request to $path failed: ${e.message}", e)
                    )
                }
            })
        }
        return outcome.valueOrThrow(path)
    }

    private fun requireDevice(): ESPDevice {
        if (unresponsive) {
            throw BleOperationException(BleOperationException.Kind.TIMED_OUT, "Device stopped answering")
        }
        val id = connectedDeviceId
            ?: throw BleOperationException(BleOperationException.Kind.LINK_LOST, "No device connected")
        // The link may have dropped while no request was running, for example during a question
        // or a cloud call. A request on a dropped link never gets a callback, so check first.
        val target = targets[id]
        if (target != null && !isGattConnected(target)) {
            connectedDeviceId = null
            connectedCaps = null
            throw BleOperationException(BleOperationException.Kind.LINK_LOST, "Link to $id is down")
        }
        val espDevice = provisionManager.espDevice
            ?: throw BleOperationException(BleOperationException.Kind.LINK_LOST, "No device connected")
        if (isScanning(espDevice)) {
            // The device has not answered the scan of the Wi-Fi screen. A new request would block
            // the main thread until it does. Report a timeout instead, so that the device is
            // disconnected and connected again.
            unresponsive = true
            throw BleOperationException(BleOperationException.Kind.TIMED_OUT, "Wi-Fi scan still unanswered")
        }
        return espDevice
    }

    private fun isGattConnected(target: BleTarget): Boolean = isGattConnected(bluetoothManager, target.bluetoothDevice)

    private sealed class Outcome<out T> {
        class Value<T>(val value: T) : Outcome<T>()
        object LinkLost : Outcome<Nothing>()
        object TimedOut : Outcome<Nothing>()
    }

    private fun <T> Outcome<T>.valueOrThrow(what: String): T = when (this) {
        is Outcome.Value -> value
        Outcome.LinkLost -> throw BleOperationException(BleOperationException.Kind.LINK_LOST, "Link lost during $what")
        Outcome.TimedOut -> throw BleOperationException(BleOperationException.Kind.TIMED_OUT, "No answer to $what")
    }

    /**
     * Starts a library request and waits until its callback comes, the link drops, or the timeout
     * is over, whichever comes first. The library calls back on Bluetooth threads. That is safe,
     * because a CompletableDeferred is thread-safe and only its first result counts.
     */
    private suspend fun <T> request(timeoutMs: Long, start: (CompletableDeferred<T>) -> Unit): Outcome<T> {
        val result = CompletableDeferred<T>()
        val target = connectedDeviceId?.let { targets[it] }
        val outcome: Outcome<T> = coroutineScope {
            val linkLost = async(start = CoroutineStart.UNDISPATCHED) {
                // A drop with status 133 or 257 arrives as CONNECTION_FAILED, any other as
                // DISCONNECTED.
                relay.events.first {
                    (it == ESPConstants.EVENT_DEVICE_DISCONNECTED || it == ESPConstants.EVENT_DEVICE_CONNECTION_FAILED)
                            && (target == null || !isGattConnected(target))
                }
            }
            try {
                start(result)
            } catch (e: Exception) {
                linkLost.cancel()
                throw BleOperationException(BleOperationException.Kind.FAILED, "Request failed to start", e)
            }
            try {
                withTimeoutOrNull(timeoutMs) {
                    select<Outcome<T>> {
                        result.onAwait { Outcome.Value(it) }
                        linkLost.onAwait { Outcome.LinkLost }
                    }
                } ?: Outcome.TimedOut
            } finally {
                linkLost.cancel()
            }
        }
        when (outcome) {
            Outcome.LinkLost -> {
                Log.w(TAG, "Link lost to $connectedDeviceId")
                connectedDeviceId = null
                connectedCaps = null
            }
            Outcome.TimedOut -> {
                Log.w(TAG, "No answer from $connectedDeviceId within $timeoutMs ms")
                unresponsive = true
            }
            is Outcome.Value -> Unit
        }
        return outcome
    }

    companion object {
        private const val TAG = "EspBleProvisioningPort"

        /**
         * The device that a Wi-Fi scan screen is scanning with, until it has answered the scan.
         *
         * The library can send only one request at a time over a link. A second request blocks
         * its thread until the first one is answered, and that may never happen. It can also
         * break the encryption of the session.
         */
        @Volatile
        private var scanningDevice: ESPDevice? = null

        /** Call this when a Wi-Fi scan screen sends a scan request to [device]. */
        @JvmStatic
        fun scanStarted(device: ESPDevice) {
            scanningDevice = device
        }

        /** Call this when the scan of [device] was answered or failed, or its link was closed. */
        @JvmStatic
        fun scanEnded(device: ESPDevice) {
            if (scanningDevice === device) scanningDevice = null
        }

        /** Whether a scan on [device]'s link is still waiting for its answer. */
        @JvmStatic
        fun isScanning(device: ESPDevice?): Boolean = device != null && scanningDevice === device

        /**
         * Whether the system still has a Bluetooth link to [device]. The library's connection
         * events do not say which device they are for, so this tells whether a disconnect was for
         * [device] or for another Bluetooth connection in the app.
         *
         * Returns true if this cannot be checked. The device then counts as still connected.
         */
        @JvmStatic
        fun isGattConnected(context: Context, device: BluetoothDevice?): Boolean =
            isGattConnected(context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?, device)

        private fun isGattConnected(manager: BluetoothManager?, device: BluetoothDevice?): Boolean {
            if (manager == null || device == null) return true
            return try {
                manager.getConnectionState(device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED
            } catch (e: SecurityException) {
                true
            }
        }
    }
}
