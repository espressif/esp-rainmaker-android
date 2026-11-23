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
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.espressif.rainmaker.R
import com.espressif.rainmaker.databinding.ItemMultiDeviceProgressBinding
import com.espressif.ui.Utils

/**
 * Shows one card for each selected device, with its Bluetooth name, its current status and a
 * state icon. Once the device is added, the status contains the name from the node details
 * ("Light Added"), and the device icon shows its type.
 */
class MultiDeviceProgressAdapter : ListAdapter<DeviceRow, MultiDeviceProgressAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemMultiDeviceProgressBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    class Holder(private val binding: ItemMultiDeviceProgressBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: DeviceRow) {
            val context = binding.root.context
            // Show the same name as the scan screen, so the user can match each card to a device.
            binding.tvDeviceName.text = row.device.name
            binding.tvDeviceStatus.text = statusText(context, row)
            // Once the node details are in, use the same icon as the home screen's device tiles.
            val summary = row.summary
            if (summary != null) {
                Utils.setDeviceIcon(binding.ivDeviceType, summary.deviceType)
            } else {
                binding.ivDeviceType.setImageResource(R.drawable.ic_device)
            }

            binding.progressDevice.visibility = if (row.stage.isActive) View.VISIBLE else View.GONE
            val icon = stateIcon(row.stage)
            binding.ivDeviceState.visibility = if (icon == 0) View.GONE else View.VISIBLE
            if (icon != 0) binding.ivDeviceState.setImageResource(icon)

            // Outline the device being set up so it stands out in a long list.
            binding.cardDevice.strokeColor = ContextCompat.getColor(
                context, if (row.stage.isActive) R.color.colorPrimary else R.color.color_border
            )
            binding.root.contentDescription = "${binding.tvDeviceName.text}, ${binding.tvDeviceStatus.text}"
        }
    }

    companion object {

        /** Wi-Fi failures that are shown with their reason, as on the single-device screen. */
        private val WIFI_REASONS = setOf(
            DeviceIssue.WIFI_AUTH_FAILED,
            DeviceIssue.WIFI_NETWORK_NOT_FOUND,
            DeviceIssue.WIFI_CONFIG_FAILED,
        )

        private val DIFF = object : DiffUtil.ItemCallback<DeviceRow>() {
            override fun areItemsTheSame(oldItem: DeviceRow, newItem: DeviceRow) = oldItem.device.id == newItem.device.id
            override fun areContentsTheSame(oldItem: DeviceRow, newItem: DeviceRow) = oldItem == newItem
        }

        private fun stateIcon(stage: DeviceStage): Int = when (stage) {
            DeviceStage.QUEUED -> R.drawable.ic_checkbox_unselected
            DeviceStage.SUCCESS -> R.drawable.ic_checkbox_on
            DeviceStage.WARNING, DeviceStage.SKIPPED -> R.drawable.ic_alert
            DeviceStage.FAILED -> R.drawable.ic_error
            else -> 0
        }

        fun statusText(context: Context, row: DeviceRow): String {
            // If the node is on the account but did not join Wi-Fi, also show the reason, as the
            // single-device screen does.
            val wifiReason = row.wifiIssue?.takeIf { row.issue == DeviceIssue.ADDED_WITHOUT_WIFI && it in WIFI_REASONS }
            if (wifiReason != null) {
                return context.getString(R.string.multi_prov_issue_added_without_wifi_reason, context.getString(issueText(wifiReason)))
            }
            row.issue?.let { return context.getString(issueText(it)) }
            if (row.stage == DeviceStage.SUCCESS) return addedText(context, row)
            return context.getString(
                when (row.stage) {
                    DeviceStage.QUEUED -> R.string.multi_prov_stage_queued
                    DeviceStage.CONNECTING -> R.string.multi_prov_stage_connecting
                    DeviceStage.READY -> R.string.multi_prov_stage_ready
                    DeviceStage.WAITING_FOR_POP -> R.string.multi_prov_stage_waiting_for_pop
                    DeviceStage.SECURING -> R.string.multi_prov_stage_securing
                    DeviceStage.ASSOCIATING -> R.string.multi_prov_stage_associating
                    DeviceStage.SENDING_WIFI -> R.string.prov_step_1
                    DeviceStage.CONFIRMING_WIFI -> R.string.prov_step_2
                    DeviceStage.WAITING_FOR_PASSWORD -> R.string.multi_prov_stage_waiting_for_password
                    DeviceStage.CONFIRMING_ASSOCIATION -> R.string.prov_step_4
                    DeviceStage.SETTING_UP -> R.string.prov_step_5
                    DeviceStage.SUCCESS -> R.string.multi_prov_stage_success
                    DeviceStage.WARNING, DeviceStage.FAILED -> R.string.multi_prov_issue_unexpected
                    DeviceStage.SKIPPED -> R.string.multi_prov_issue_skipped
                }
            )
        }

        /** "Light Added" with the name from the node details, or just "Added" without a name. */
        private fun addedText(context: Context, row: DeviceRow): String {
            val name = row.summary?.displayName
            return if (name != null) {
                context.getString(R.string.multi_prov_stage_success_named, name)
            } else {
                context.getString(R.string.multi_prov_stage_success)
            }
        }

        fun issueText(issue: DeviceIssue): Int = when (issue) {
            DeviceIssue.CONNECTION_FAILED -> R.string.multi_prov_issue_connection_failed
            DeviceIssue.DISCONNECTED -> R.string.dialog_msg_ble_device_disconnection
            DeviceIssue.TIMED_OUT -> R.string.multi_prov_issue_timed_out
            DeviceIssue.SESSION_FAILED -> R.string.error_session
            DeviceIssue.ASSOCIATION_FAILED -> R.string.error_prov_step_1
            DeviceIssue.WIFI_CONFIG_FAILED -> R.string.error_prov_step_2
            DeviceIssue.WIFI_AUTH_FAILED -> R.string.error_authentication_failed
            DeviceIssue.WIFI_NETWORK_NOT_FOUND -> R.string.error_network_not_found
            DeviceIssue.WIFI_FAILED -> R.string.multi_prov_issue_wifi_failed
            DeviceIssue.ADD_NODE_FAILED -> R.string.multi_prov_issue_add_node_failed
            DeviceIssue.ASSOCIATION_TIMED_OUT -> R.string.error_prov_step_4
            DeviceIssue.UNEXPECTED -> R.string.multi_prov_issue_unexpected
            DeviceIssue.BLUETOOTH_OFF -> R.string.multi_prov_issue_bluetooth_off
            DeviceIssue.ADDED_WITHOUT_WIFI -> R.string.multi_prov_issue_added_without_wifi
            DeviceIssue.STOPPED -> R.string.multi_prov_issue_stopped
            DeviceIssue.ASSOCIATION_PENDING -> R.string.multi_prov_issue_association_pending
            DeviceIssue.WIFI_UNCONFIRMED -> R.string.multi_prov_issue_wifi_unconfirmed
            DeviceIssue.NODE_OFFLINE -> R.string.multi_prov_issue_node_offline
            DeviceIssue.TIME_ZONE_FAILED -> R.string.multi_prov_issue_time_zone_failed
            DeviceIssue.SKIPPED_BY_USER -> R.string.multi_prov_issue_skipped
            DeviceIssue.POP_UNANSWERED -> R.string.multi_prov_issue_pop_unanswered
            DeviceIssue.NEEDS_CLAIMING -> R.string.multi_prov_issue_needs_claiming
            DeviceIssue.THREAD_ONLY -> R.string.multi_prov_issue_thread_only
            DeviceIssue.BLE_ONLY -> R.string.multi_prov_issue_ble_only
        }
    }
}
