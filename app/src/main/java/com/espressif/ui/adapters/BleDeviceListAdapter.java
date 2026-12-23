// Copyright 2020 Espressif Systems (Shanghai) PTE LTD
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

package com.espressif.ui.adapters;

import android.app.Activity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.espressif.rainmaker.R;
import com.espressif.ui.models.BleDevice;
import com.google.android.material.checkbox.MaterialCheckBox;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * BLE scan results with multi-selection.
 * <p>
 * Tapping a row (or its checkbox, or long-pressing it) selects or deselects the device, so
 * several devices can be set up in one run. A row's arrow sets that device up on its own with
 * the single-device flow. Selections are kept by Bluetooth address, so a device found again by
 * a rescan comes back selected.
 */
public class BleDeviceListAdapter extends RecyclerView.Adapter<BleDeviceListAdapter.BLEDeviceViewHolder> {

    public interface Listener {

        /** The arrow of a row was tapped: set up that device with the single-device flow. */
        void onDeviceClicked(int position);

        /** The set of selected devices changed. */
        void onSelectionChanged(int selectedCount);
    }

    private final Activity context;
    private final ArrayList<BleDevice> bluetoothDevices;
    private final Listener listener;
    // The Bluetooth addresses of the selected devices. An address stays the same across scans.
    private final Set<String> selectedAddresses = new LinkedHashSet<>();

    public BleDeviceListAdapter(Activity context, ArrayList<BleDevice> bluetoothDevices, Listener listener) {
        this.context = context;
        this.bluetoothDevices = bluetoothDevices;
        this.listener = listener;
    }

    @NonNull
    @Override
    public BLEDeviceViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {

        LayoutInflater layoutInflater = LayoutInflater.from(context);
        View v = layoutInflater.inflate(R.layout.item_ble_scan, parent, false);
        return new BLEDeviceViewHolder(v);
    }

    @Override
    public void onBindViewHolder(@NonNull final BLEDeviceViewHolder holder, int position) {

        BleDevice bleDevice = bluetoothDevices.get(position);
        holder.tvBleDeviceName.setText(bleDevice.getName());

        holder.cbSelect.setChecked(isSelected(bleDevice));
        holder.ivArrow.setContentDescription(context.getString(R.string.ble_device_provision_one, bleDevice.getName()));

        holder.cbSelect.setOnClickListener(v -> toggle(holder.getBindingAdapterPosition()));
        holder.itemView.setOnClickListener(v -> toggle(holder.getBindingAdapterPosition()));

        holder.ivArrow.setOnClickListener(v -> {
            int pos = holder.getBindingAdapterPosition();
            if (pos != RecyclerView.NO_POSITION) {
                listener.onDeviceClicked(pos);
            }
        });
        // A long-press selects anywhere on the row, the arrow included.
        holder.ivArrow.setOnLongClickListener(v -> {
            toggle(holder.getBindingAdapterPosition());
            return true;
        });

        // TalkBack reads the row as a checkbox with its state, and the arrow as a button.
        ViewCompat.setAccessibilityDelegate(holder.itemView, new AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(@NonNull View host, @NonNull AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                int pos = holder.getBindingAdapterPosition();
                info.setClassName(CheckBox.class.getName());
                info.setCheckable(true);
                info.setChecked(pos != RecyclerView.NO_POSITION && pos < bluetoothDevices.size()
                        && isSelected(bluetoothDevices.get(pos)));
            }
        });

        holder.itemView.setOnLongClickListener(v -> {
            toggle(holder.getBindingAdapterPosition());
            return true;
        });
    }

    @Override
    public int getItemCount() {
        return bluetoothDevices.size();
    }

    /** Whether at least one listed device is selected. */
    public boolean isSelectionActive() {
        return getSelectedCount() > 0;
    }

    /** How many listed devices are selected. Selected devices that are not listed do not count. */
    public int getSelectedCount() {
        int count = 0;
        for (BleDevice device : bluetoothDevices) {
            if (isSelected(device)) {
                count++;
            }
        }
        return count;
    }

    /** Selected devices in list order. */
    public List<BleDevice> getSelectedDevices() {
        List<BleDevice> selected = new ArrayList<>();
        for (BleDevice device : bluetoothDevices) {
            if (isSelected(device)) {
                selected.add(device);
            }
        }
        return selected;
    }

    /** All selected addresses, listed now or not. Saved when the screen is recreated. */
    public ArrayList<String> getSelectedAddresses() {
        return new ArrayList<>(selectedAddresses);
    }

    /** Restores a selection that was saved with {@link #getSelectedAddresses()}. */
    public void restoreSelection(List<String> addresses) {
        selectedAddresses.clear();
        selectedAddresses.addAll(addresses);
        notifyDataSetChanged();
    }

    /** Selects every listed device. */
    public void selectAll() {
        boolean changed = false;
        for (BleDevice device : bluetoothDevices) {
            String key = keyOf(device);
            if (key != null && selectedAddresses.add(key)) {
                changed = true;
            }
        }
        if (!changed) {
            return;
        }
        notifyDataSetChanged();
        listener.onSelectionChanged(getSelectedCount());
    }

    /** Whether all listed devices are selected. False if no device is listed. */
    public boolean areAllSelected() {
        for (BleDevice device : bluetoothDevices) {
            if (keyOf(device) != null && !isSelected(device)) {
                return false;
            }
        }
        return getSelectedCount() > 0;
    }

    public void clearSelection() {
        if (selectedAddresses.isEmpty()) {
            return;
        }
        selectedAddresses.clear();
        notifyDataSetChanged();
        listener.onSelectionChanged(0);
    }

    private void toggle(int position) {
        if (position == RecyclerView.NO_POSITION || position >= bluetoothDevices.size()) {
            return;
        }
        String key = keyOf(bluetoothDevices.get(position));
        if (key == null) {
            return;
        }
        if (!selectedAddresses.remove(key)) {
            selectedAddresses.add(key);
        }
        notifyItemChanged(position);
        listener.onSelectionChanged(getSelectedCount());
    }

    private boolean isSelected(BleDevice device) {
        String key = keyOf(device);
        return key != null && selectedAddresses.contains(key);
    }

    private static String keyOf(BleDevice device) {
        if (device == null || device.getBluetoothDevice() == null) {
            return null;
        }
        // getAddress() needs no runtime permission, unlike getName().
        return device.getBluetoothDevice().getAddress();
    }

    static class BLEDeviceViewHolder extends RecyclerView.ViewHolder {

        TextView tvBleDeviceName;
        MaterialCheckBox cbSelect;
        ImageView ivArrow;

        public BLEDeviceViewHolder(View itemView) {
            super(itemView);
            tvBleDeviceName = itemView.findViewById(R.id.tv_ble_device_name);
            cbSelect = itemView.findViewById(R.id.cb_select_device);
            ivArrow = itemView.findViewById(R.id.iv_arrow);
        }
    }
}
