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

import android.content.Context
import android.os.Bundle
import com.espressif.AppConstants
import com.espressif.AppConstants.Companion.UpdateEventType
import com.espressif.EspApplication
import com.espressif.cloudapi.ApiManager
import com.espressif.cloudapi.ApiResponseListener
import com.espressif.ui.models.EspNode
import com.espressif.ui.models.UpdateEvent
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Collects the results of add-node requests. ApiManager checks all pending requests and posts one
 * UpdateEvent for each result, with the node id in its data. EventBus calls subscribers by
 * reflection, so this class and its method must stay public.
 */
class AddNodeEventRelay {

    val outcomes = ConcurrentHashMap<String, AddNodeOutcome>()
    val updates = MutableSharedFlow<String>(extraBufferCapacity = 16)

    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onEvent(event: UpdateEvent) {
        val outcome = when (event.eventType) {
            UpdateEventType.EVENT_DEVICE_ADDED -> AddNodeOutcome.CONFIRMED
            UpdateEventType.EVENT_ADD_DEVICE_TIME_OUT -> AddNodeOutcome.TIMED_OUT
            else -> return
        }
        val nodeId = event.data?.getString(AppConstants.KEY_NODE_ID) ?: return
        outcomes[nodeId] = outcome
        updates.tryEmit(nodeId)
    }

    fun register() {
        if (!EventBus.getDefault().isRegistered(this)) EventBus.getDefault().register(this)
    }

    fun unregister() {
        if (EventBus.getDefault().isRegistered(this)) EventBus.getDefault().unregister(this)
    }
}

/** The names and types to show on the card of [node]. Null if the node has neither. */
internal fun nodeSummaryOf(node: EspNode): NodeSummary? {
    val devices = node.devices.orEmpty().map { device ->
        NodeSummary.DeviceInfo(
            // Use the Name parameter, because the home screen shows it on the device tile. If it
            // is empty, use the device name from the config.
            name = device.userVisibleName?.takeIf { it.isNotBlank() } ?: device.deviceName,
            type = device.deviceType,
        )
    }
    return NodeSummary(node.nodeName, devices).takeIf { it.displayName != null || it.deviceType != null }
}

/**
 * The [CloudProvisioningPort] that uses ApiManager. It makes the same calls as ProvisionActivity.
 */
class EspCloudProvisioningPort(context: Context) : CloudProvisioningPort {

    private val appContext = context.applicationContext
    private val apiManager = ApiManager.getInstance(appContext)
    private val espApp = appContext as EspApplication
    private val addNodeEvents = AddNodeEventRelay()

    override val userId: String
        get() = ApiManager.userId

    fun start() = addNodeEvents.register()

    fun stop() = addNodeEvents.unregister()

    override suspend fun initiateChallenge(): Challenge {
        val data = call { apiManager.initiateMapping(it) }
        try {
            val json = JSONObject(data?.getString(AppConstants.KEY_RESPONSE) ?: "")
            val challenge = json.optString(AppConstants.KEY_CHALLENGE)
            val requestId = json.optString(AppConstants.KEY_REQUEST_ID)
            if (challenge.isEmpty() || requestId.isEmpty()) {
                throw CloudCallException("Challenge response without challenge or request id")
            }
            return Challenge(requestId, challenge)
        } catch (e: JSONException) {
            throw CloudCallException("Bad challenge response", e)
        }
    }

    override suspend fun verifyChallenge(requestId: String, nodeId: String, signatureHex: String) {
        call { apiManager.verifyUserNodeMapping(requestId, nodeId, signatureHex, it) }
    }

    override suspend fun addNode(nodeId: String, secretKey: String) {
        addNodeEvents.outcomes.remove(nodeId)
        call { apiManager.addNode(nodeId, secretKey, it) }
    }

    override suspend fun awaitNodeAdded(nodeId: String, timeoutMs: Long): AddNodeOutcome? =
        withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                // Start listening before looking at the stored results. Otherwise a result that
                // arrives in between would be missed.
                val next = async(start = CoroutineStart.UNDISPATCHED) {
                    addNodeEvents.updates.first { it == nodeId }
                }
                addNodeEvents.outcomes[nodeId]?.let {
                    next.cancel()
                    return@coroutineScope it
                }
                next.await()
                addNodeEvents.outcomes[nodeId]
            }
        }

    override suspend fun refreshNodeDetails(nodeId: String) {
        call { apiManager.getNodeDetails(nodeId, it) }
    }

    // getNodeDetails adds a node to the list only if the response contains its config.
    override fun nodeSummary(nodeId: String): NodeSummary? = espApp.nodeMap[nodeId]?.let(::nodeSummaryOf)

    override suspend fun isNodeOnline(nodeId: String): Boolean {
        if (espApp.nodeMap[nodeId] == null) {
            // getNodeStatus updates only nodes already in the list. Without its details, this
            // node would never be reported as online. The details contain the status too.
            try {
                refreshNodeDetails(nodeId)
            } catch (e: CloudCallException) {
                return false
            }
            espApp.nodeMap[nodeId]?.let { if (it.isOnline) return true } ?: return false
        }
        call { apiManager.getNodeStatus(nodeId, it) }
        return espApp.nodeMap[nodeId]?.isOnline == true
    }

    override fun timeZoneTarget(nodeId: String): TimeZoneTarget? {
        val node = espApp.nodeMap[nodeId] ?: return null
        for (service in node.services ?: return null) {
            if (service.type != AppConstants.SERVICE_TYPE_TIME) continue
            var tzName: String? = null
            var timestampName: String? = null
            for (param in service.params ?: continue) {
                when (param.paramType) {
                    AppConstants.PARAM_TYPE_TZ -> tzName = param.name
                    AppConstants.PARAM_TYPE_TIMESTAMP -> timestampName = param.name
                }
            }
            if (!tzName.isNullOrEmpty() && !service.name.isNullOrEmpty()) {
                return TimeZoneTarget(service.name, tzName, timestampName)
            }
        }
        return null
    }

    override suspend fun setTimeZone(nodeId: String, target: TimeZoneTarget, timeZoneId: String, epochSeconds: Long) {
        val params = JsonObject()
        params.addProperty(target.tzParamName, timeZoneId)
        target.timestampParamName?.let { params.addProperty(it, epochSeconds) }
        val body = JsonObject()
        body.add(target.serviceName, params)
        call { apiManager.updateParamValue(nodeId, body, it) }
    }

    private suspend fun call(block: (ApiResponseListener) -> Unit): Bundle? =
        suspendCancellableCoroutine { cont ->
            block(object : ApiResponseListener {
                override fun onSuccess(data: Bundle?) {
                    if (cont.isActive) cont.resume(data)
                }

                override fun onResponseFailure(exception: Exception) {
                    if (cont.isActive) cont.resumeWithException(CloudCallException(exception.message ?: "Request failed", exception))
                }

                override fun onNetworkFailure(exception: Exception) {
                    if (cont.isActive) cont.resumeWithException(CloudCallException(exception.message ?: "Network failure", exception))
                }
            })
        }
}
