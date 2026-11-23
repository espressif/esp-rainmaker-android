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

package com.espressif.ui.activities;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.RelativeLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.os.BundleCompat;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.core.widget.ContentLoadingProgressBar;
import androidx.recyclerview.widget.DividerItemDecoration;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.SimpleItemAnimator;

import com.espressif.AppConstants;
import com.espressif.provisioning.DeviceConnectionEvent;
import com.espressif.provisioning.ESPConstants;
import com.espressif.provisioning.ESPDevice;
import com.espressif.provisioning.ESPProvisionManager;
import com.espressif.provisioning.listeners.BleScanListener;
import com.espressif.rainmaker.BuildConfig;
import com.espressif.rainmaker.R;
import com.espressif.ui.Utils;
import com.espressif.ui.adapters.BleDeviceListAdapter;
import com.espressif.ui.models.BleDevice;
import com.espressif.ui.multiprovision.EspBleProvisioningPort;
import com.espressif.ui.multiprovision.SelectedBleDevice;
import com.espressif.utils.BackNavigation;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.card.MaterialCardView;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import android.text.TextUtils;

public class BLEProvisionLanding extends AppCompatActivity implements BleDeviceListAdapter.Listener {

    private static final String TAG = BLEProvisionLanding.class.getSimpleName();

    // Request codes
    private static final int REQUEST_ENABLE_BT = 1;
    private static final int REQUEST_FINE_LOCATION = 2;

    // Time out
    private static final long DEVICE_CONNECT_TIMEOUT = 20000;

    // Keys of the state that is saved when the screen is recreated, for example after a theme,
    // font or display size change.
    private static final String STATE_DEVICES = "scanned_devices";
    private static final String STATE_DEVICE_NAMES = "scanned_device_names";
    private static final String STATE_SERVICE_UUIDS = "scanned_service_uuids";
    private static final String STATE_SELECTED = "selected_addresses";
    private static final String STATE_CONNECTING_DEVICE = "connecting_device";
    private static final String STATE_CONNECTING_NAME = "connecting_device_name";
    private static final String STATE_CONNECTED = "device_connected";
    private static final String STATE_SCANNING = "scanning";

    private MaterialCardView btnScan;
    /* Shown while devices are selected: Rescan next to "Provision N devices". */
    private View layoutSelectedActions;
    private MaterialCardView btnRescanSelected;
    private MaterialCardView btnProvisionSelected;
    private TextView btnPrefix;
    private TextView txtScanBtn;
    private TextView txtProvisionSelectedBtn;
    /* Above the list. Selects all listed devices, or deselects them if all are selected. */
    private TextView btnSelectAll;

    /* Enabled while devices are selected. Back then only clears the selection. */
    private final OnBackPressedCallback clearSelectionOnBack = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            adapter.clearSelection();
        }
    };
    private RecyclerView rvBleDevices;
    private ContentLoadingProgressBar progressBar;
    private RelativeLayout prefixLayout;
    private TextView textPrefix;

    private BleDeviceListAdapter adapter;
    private BluetoothAdapter bleAdapter;
    private ArrayList<BleDevice> deviceList;
    private HashMap<BluetoothDevice, String> bluetoothDevices;
    private Handler handler;

    /*
     * The device that is being set up with the single-device flow. It is stored separately from
     * the list, because a rescan must not change which device the next screen is for.
     */
    private BluetoothDevice connectingDevice;
    private String connectingDeviceName;
    /* True if a scan was running when the screen was recreated. onResume then starts it again. */
    private boolean restartScan;
    /* The "Skip Wi-Fi Provisioning?" dialog of a BLE local control device, while it is open. */
    private AlertDialog skipWifiDialog;
    private boolean isDeviceConnected = false, isConnecting = false;
    private SharedPreferences sharedPreferences;
    private boolean isScanning = false;
    private String deviceNamePrefix;
    private int securityType;
    private ESPProvisionManager provisionManager;

    @Override
    protected void onCreate(Bundle savedInstanceState) {

        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_bleprovision_landing);

        BackNavigation.runBeforeDefaultBack(this, () -> {
            if (isScanning) {
                stopScan();
            }
            if (provisionManager.getEspDevice() != null) {
                provisionManager.getEspDevice().disconnectDevice();
            }
        });

        // Use this check to determine whether BLE is supported on the device.  Then you can
        // selectively disable BLE-related features.
        if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            Toast.makeText(this, R.string.error_ble_not_supported, Toast.LENGTH_SHORT).show();
            finish();
        }

        final BluetoothManager bluetoothManager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        bleAdapter = bluetoothManager.getAdapter();

        // Checks if Bluetooth is supported on the device.
        if (bleAdapter == null) {
            Toast.makeText(this, R.string.error_bluetooth_not_supported, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        isConnecting = false;
        isDeviceConnected = false;
        handler = new Handler();
        bluetoothDevices = new HashMap<>();
        deviceList = new ArrayList<>();

        securityType = getIntent().getIntExtra(AppConstants.KEY_SECURITY_TYPE, AppConstants.SEC_TYPE_DEFAULT);
        provisionManager = ESPProvisionManager.getInstance(getApplicationContext());
        sharedPreferences = getSharedPreferences(AppConstants.ESP_PREFERENCES, Context.MODE_PRIVATE);
        if (BuildConfig.isFilterPrefixEditable) {
            deviceNamePrefix = sharedPreferences.getString(AppConstants.KEY_DEVICE_NAME_PREFIX, BuildConfig.DEVICE_NAME_PREFIX);
        } else {
            deviceNamePrefix = BuildConfig.DEVICE_NAME_PREFIX;
        }
        initViews();
        // Added after BackNavigation's callback, so it runs first while it is enabled.
        getOnBackPressedDispatcher().addCallback(this, clearSelectionOnBack);
        EventBus.getDefault().register(this);
        if (savedInstanceState != null) {
            restoreState(savedInstanceState);
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (adapter == null) {
            return;
        }
        ArrayList<BluetoothDevice> devices = new ArrayList<>();
        ArrayList<String> names = new ArrayList<>();
        ArrayList<String> uuids = new ArrayList<>();
        for (BleDevice bleDevice : deviceList) {
            devices.add(bleDevice.getBluetoothDevice());
            names.add(bleDevice.getName());
            uuids.add(bluetoothDevices.get(bleDevice.getBluetoothDevice()));
        }
        outState.putParcelableArrayList(STATE_DEVICES, devices);
        outState.putStringArrayList(STATE_DEVICE_NAMES, names);
        outState.putStringArrayList(STATE_SERVICE_UUIDS, uuids);
        outState.putStringArrayList(STATE_SELECTED, adapter.getSelectedAddresses());
        outState.putBoolean(STATE_SCANNING, isScanning);
        if (connectingDevice != null && (isConnecting || isDeviceConnected)) {
            outState.putParcelable(STATE_CONNECTING_DEVICE, connectingDevice);
            outState.putString(STATE_CONNECTING_NAME, connectingDeviceName);
            outState.putBoolean(STATE_CONNECTED, isDeviceConnected);
        }
    }

    /*
     * Restores the list, the selection and a connection in progress after the screen was
     * recreated. The library has kept the connection going, and this new screen gets its result.
     */
    private void restoreState(Bundle state) {
        ArrayList<BluetoothDevice> devices = BundleCompat.getParcelableArrayList(state, STATE_DEVICES, BluetoothDevice.class);
        ArrayList<String> names = state.getStringArrayList(STATE_DEVICE_NAMES);
        ArrayList<String> uuids = state.getStringArrayList(STATE_SERVICE_UUIDS);
        if (devices != null && names != null && uuids != null
                && devices.size() == names.size() && devices.size() == uuids.size()) {
            for (int i = 0; i < devices.size(); i++) {
                deviceList.add(new BleDevice(names.get(i), devices.get(i)));
                bluetoothDevices.put(devices.get(i), uuids.get(i));
            }
        }
        ArrayList<String> selected = state.getStringArrayList(STATE_SELECTED);
        if (selected != null) {
            adapter.restoreSelection(selected);
        }
        adapter.notifyDataSetChanged();
        rvBleDevices.setVisibility(deviceList.isEmpty() ? View.GONE : View.VISIBLE);

        BluetoothDevice connecting = BundleCompat.getParcelable(state, STATE_CONNECTING_DEVICE, BluetoothDevice.class);
        if (connecting == null || provisionManager.getEspDevice() == null) {
            // Nothing was connecting, or the app's process was restarted and the connection is
            // gone. No scan is running for this screen yet, so hide the spinner until onResume
            // starts one.
            updateProgressAndScanBtn();
            updateSelectionUi();
            restartScan = state.getBoolean(STATE_SCANNING);
            return;
        }
        connectingDevice = connecting;
        connectingDeviceName = state.getString(STATE_CONNECTING_NAME);
        showConnecting();
        if (state.getBoolean(STATE_CONNECTED)) {
            // The device was already connected, and the user was being asked about Wi-Fi
            // provisioning. Ask again. Use the security type of the device, not the one from this
            // screen's intent.
            isDeviceConnected = true;
            securityType = provisionManager.getEspDevice().getSecurityType().ordinal();
            progressBar.setVisibility(View.GONE);
            handler.post(this::checkDeviceCapabilities);
        } else {
            isConnecting = true;
            handler.postDelayed(disconnectDeviceTask, DEVICE_CONNECT_TIMEOUT);
            // The device may have connected while no screen was listening for the event.
            handler.post(this::continueIfAlreadyConnected);
        }
    }

    private void continueIfAlreadyConnected() {
        ESPDevice espDevice = provisionManager.getEspDevice();
        if (isConnecting && espDevice != null && !TextUtils.isEmpty(espDevice.getVersionInfo())
                && EspBleProvisioningPort.isGattConnected(getApplicationContext(), connectingDevice)) {
            onDeviceConnected();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();

        // Ensures Bluetooth is enabled on the device.  If Bluetooth is not currently enabled,
        // fire an intent to display a dialog asking the user to grant permission to enable it.
        if (!bleAdapter.isEnabled()) {

            Intent enableBtIntent = new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE);
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                startActivityForResult(enableBtIntent, REQUEST_ENABLE_BT);
            } else {
                requestLocationAndBtPermission();
            }
        } else if (!hasLocationAndBtPermissions()) {
            // The permissions were revoked while the screen was in the background, or a one-time
            // permission has expired. Ask for them now, because no device can be connected
            // without them.
            requestLocationAndBtPermission();
        } else if (!isDeviceConnected && !isConnecting && (restartScan || !adapter.isSelectionActive())) {
            // If devices are selected when the user comes back to this screen, for example from
            // another app, keep the list and do not scan again. Only a scan that was running when
            // the screen was recreated is started again.
            restartScan = false;
            startScan();
        }
    }

    @Override
    protected void onDestroy() {
        if (EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().unregister(this);
        }
        if (handler != null) {
            // The connection timeout must not show its alert after this screen is gone. A
            // recreated screen starts its own timeout.
            handler.removeCallbacksAndMessages(null);
        }
        if (isScanning && provisionManager != null) {
            // The results would go to this screen, which is gone. A recreated screen scans again.
            try {
                provisionManager.stopBleScan();
            } catch (SecurityException e) {
                Log.w(TAG, "Could not stop the BLE scan: " + e.getMessage());
            }
        }
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {

        super.onActivityResult(requestCode, resultCode, data);
        Log.d(TAG, "onActivityResult, requestCode : " + requestCode + ", resultCode : " + resultCode);

        // User chose not to enable Bluetooth.
        if (requestCode == REQUEST_ENABLE_BT && resultCode == Activity.RESULT_CANCELED) {
            finish();
            return;
        }

        if (requestCode == REQUEST_ENABLE_BT && resultCode == RESULT_OK) {
            startScan();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String permissions[], int[] grantResults) {

        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        switch (requestCode) {

            case REQUEST_FINE_LOCATION: {

                if (requestCode == REQUEST_FINE_LOCATION && grantResults.length > 0) {

                    boolean permissionGranted = true;
                    for (int grantResult : grantResults) {
                        if (grantResult == PackageManager.PERMISSION_DENIED) {
                            Log.e(TAG, "User has denied permission");
                            permissionGranted = false;
                        }
                    }

                    if (permissionGranted) {
                        startScan();
                    } else {
                        finish();
                    }
                }
            }
            break;
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onEvent(DeviceConnectionEvent event) {

        Log.d(TAG, "ON Device Prov Event RECEIVED : " + event.getEventType());
        if (isFinishing()) {
            // The next screen has taken over, so connection events are no longer for this screen.
            return;
        }
        if (!isConnecting && !isDeviceConnected) {
            // This screen has no connection, so the event is for another Bluetooth connection.
            return;
        }

        switch (event.getEventType()) {

            case ESPConstants.EVENT_DEVICE_CONNECTED:
                // Other Bluetooth connections in the app post this event too. The library reads
                // the version info of a device just before it posts the event, so check that this
                // device has it.
                ESPDevice espDevice = provisionManager.getEspDevice();
                if (isConnecting && espDevice != null && !TextUtils.isEmpty(espDevice.getVersionInfo())) {
                    onDeviceConnected();
                }
                break;

            case ESPConstants.EVENT_DEVICE_DISCONNECTED:
            case ESPConstants.EVENT_DEVICE_CONNECTION_FAILED:
                if (EspBleProvisioningPort.isGattConnected(getApplicationContext(), connectingDevice)) {
                    // This device is still connected, so another Bluetooth connection dropped.
                    break;
                }
                // Most failed connections arrive as DISCONNECTED, and only some as
                // CONNECTION_FAILED (for example, with status 133). So both events are handled in
                // the same way.
                connectionFailed(isConnecting ? "Failed to connect with device"
                        : getString(R.string.dialog_msg_ble_device_disconnection));
                break;
        }
    }

    private void onDeviceConnected() {
        Log.e(TAG, "Device Connected Event Received");
        handler.removeCallbacks(disconnectDeviceTask);
        progressBar.setVisibility(View.GONE);
        isConnecting = false;
        isDeviceConnected = true;
        Utils.setSecurityTypeFromVersionInfo(getApplicationContext());
        securityType = provisionManager.getEspDevice().getSecurityType().ordinal();
        checkDeviceCapabilities();
    }

    /*
     * The connection of the single-device flow failed, or it dropped before the next screen
     * opened. Closes the connection and shows an alert. OK in the alert closes this screen.
     */
    private void connectionFailed(String message) {
        handler.removeCallbacks(disconnectDeviceTask);
        progressBar.setVisibility(View.GONE);
        isConnecting = false;
        isDeviceConnected = false;
        if (skipWifiDialog != null) {
            // Both answers in this dialog need the connection, which is gone.
            skipWifiDialog.dismiss();
            skipWifiDialog = null;
        }
        if (provisionManager.getEspDevice() != null) {
            provisionManager.getEspDevice().disconnectDevice();
        }
        alertForDeviceNotSupported(message);
    }

    private void initViews() {

        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        getSupportActionBar().setDisplayShowHomeEnabled(true);
        toolbar.setTitle(R.string.title_activity_connect_device);
        toolbar.setNavigationIcon(R.drawable.ic_arrow_left);
        toolbar.setNavigationOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (adapter.isSelectionActive()) {
                    adapter.clearSelection();
                    return;
                }
                ESPProvisionManager provisionManager = ESPProvisionManager.getInstance(getApplicationContext());
                if (provisionManager.getEspDevice() != null) {
                    provisionManager.getEspDevice().disconnectDevice();
                }
                finish();
            }
        });

        btnScan = findViewById(R.id.btn_scan);
        txtScanBtn = btnScan.findViewById(R.id.text_btn);
        btnScan.findViewById(R.id.iv_arrow).setVisibility(View.GONE);
        txtScanBtn.setText(R.string.btn_scan_again);

        layoutSelectedActions = findViewById(R.id.layout_selected_actions);
        btnRescanSelected = findViewById(R.id.btn_rescan_selected);
        ((TextView) btnRescanSelected.findViewById(R.id.text_btn)).setText(R.string.btn_scan_again);
        // The layout of this button is made for a full-width row. Next to "Provision N devices",
        // it needs padding at the sides.
        View rescanContent = btnRescanSelected.getChildAt(0);
        int sidePadding = Math.round(20 * getResources().getDisplayMetrics().density);
        rescanContent.setPaddingRelative(sidePadding, rescanContent.getPaddingTop(), sidePadding, rescanContent.getPaddingBottom());

        btnProvisionSelected = findViewById(R.id.btn_provision_selected);
        txtProvisionSelectedBtn = btnProvisionSelected.findViewById(R.id.text_btn);
        btnProvisionSelected.findViewById(R.id.iv_arrow).setVisibility(View.GONE);
        btnProvisionSelected.setOnClickListener(v -> provisionSelectedDevices());

        rvBleDevices = findViewById(R.id.rv_device_list);
        progressBar = findViewById(R.id.ble_landing_progress_indicator);
        prefixLayout = findViewById(R.id.prefix_layout);
        prefixLayout.setVisibility(View.GONE);

        btnPrefix = findViewById(R.id.btn_change_prefix);
        textPrefix = findViewById(R.id.prefix_value);
        prefixLayout = findViewById(R.id.prefix_layout);
        textPrefix.setText(deviceNamePrefix);

        // Set visibility of Prefix layout
        if (BuildConfig.isFilterPrefixEditable) {
            prefixLayout.setVisibility(View.VISIBLE);
        } else {
            prefixLayout.setVisibility(View.GONE);
        }

        LinearLayoutManager linearLayoutManager = new LinearLayoutManager(getApplicationContext());
        linearLayoutManager.setOrientation(RecyclerView.VERTICAL);
        rvBleDevices.setLayoutManager(linearLayoutManager);
        DividerItemDecoration itemDecor = new DividerItemDecoration(this, DividerItemDecoration.VERTICAL);
        rvBleDevices.addItemDecoration(itemDecor);
        // When a device is tapped, animate only the tick of its checkbox. By default, the whole
        // row would cross-fade.
        if (rvBleDevices.getItemAnimator() instanceof SimpleItemAnimator) {
            ((SimpleItemAnimator) rvBleDevices.getItemAnimator()).setSupportsChangeAnimations(false);
        }

        adapter = new BleDeviceListAdapter(this, deviceList, this);
        rvBleDevices.setAdapter(adapter);

        btnScan.setOnClickListener(btnScanClickListener);
        btnRescanSelected.setOnClickListener(btnScanClickListener);
        btnPrefix.setOnClickListener(btnPrefixChangeClickListener);

        btnSelectAll = findViewById(R.id.btn_select_all);
        btnSelectAll.setOnClickListener(v -> {
            if (adapter.areAllSelected()) {
                adapter.clearSelection();
            } else {
                adapter.selectAll();
            }
        });
        // Let TalkBack read it as a button, like the other actions on this screen.
        ViewCompat.setAccessibilityDelegate(btnSelectAll, new AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(@NonNull View host, @NonNull AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
    }

    private boolean hasPermissions() {

        if (bleAdapter == null || !bleAdapter.isEnabled()) {

            requestBluetoothEnable();
            return false;

        } else if (!hasLocationAndBtPermissions()) {

            requestLocationAndBtPermission();
            return false;
        }
        return true;
    }

    private void requestBluetoothEnable() {
        Intent enableBtIntent = new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE);
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            startActivityForResult(enableBtIntent, REQUEST_ENABLE_BT);
        } else {
            requestLocationAndBtPermission();
        }
        Log.d(TAG, "Requested user enables Bluetooth.");
    }

    private boolean hasLocationAndBtPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            boolean permissionsGranted = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
            return permissionsGranted;
        } else {
            return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
    }

    private void requestLocationAndBtPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT}, REQUEST_FINE_LOCATION);
        } else {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQUEST_FINE_LOCATION);
        }
    }

    private void startScan() {

        // Do not scan while a device is connecting. A scan clears the list, and the result of the
        // connection is still to come.
        if (isConnecting || !hasPermissions() || isScanning) {
            return;
        }

        isScanning = true;
        deviceList.clear();
        bluetoothDevices.clear();
        // The selection is stored by address, so a device that is found again is still selected.
        adapter.notifyDataSetChanged();
        updateSelectionUi();

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            provisionManager.searchBleEspDevices(deviceNamePrefix, bleScanListener);
            updateProgressAndScanBtn();
        } else {
            Log.e(TAG, "Not able to start scan as Location permission is not granted.");
            Toast.makeText(BLEProvisionLanding.this, "Please give location permission to start BLE scan", Toast.LENGTH_LONG).show();
        }
    }

    private void stopScan() {

        isScanning = false;

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            provisionManager.stopBleScan();
            updateProgressAndScanBtn();
        } else {
            Log.e(TAG, "Not able to stop scan as Location permission is not granted.");
            Toast.makeText(BLEProvisionLanding.this, "Please give location permission to stop BLE scan", Toast.LENGTH_LONG).show();
        }

        if (deviceList.size() <= 0) {
            Toast.makeText(BLEProvisionLanding.this, R.string.error_no_ble_device, Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * This method will update UI (Scan button enable / disable and progressbar visibility)
     */
    private void updateProgressAndScanBtn() {

        if (isScanning) {

            btnScan.setEnabled(false);
            btnScan.setAlpha(0.5f);
            btnRescanSelected.setEnabled(false);
            btnRescanSelected.setAlpha(0.5f);
            progressBar.setVisibility(View.VISIBLE);
            rvBleDevices.setVisibility(View.GONE);

        } else {

            btnScan.setEnabled(true);
            btnScan.setAlpha(1f);
            btnRescanSelected.setEnabled(true);
            btnRescanSelected.setAlpha(1f);
            progressBar.setVisibility(View.GONE);
            rvBleDevices.setVisibility(View.VISIBLE);
        }
    }

    private void alertForDeviceNotSupported(String msg) {

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setCancelable(false);

        builder.setTitle(R.string.error_title);
        builder.setMessage(msg);

        // Set up the buttons
        builder.setPositiveButton(R.string.btn_ok, new DialogInterface.OnClickListener() {

            @Override
            public void onClick(DialogInterface dialog, int which) {

                finish();
            }
        });

        if (!isFinishing()) {
            builder.show();
        }
    }

    private void checkDeviceCapabilities() {

        ESPDevice espDevice = provisionManager.getEspDevice();
        if (espDevice == null) {
            Log.e(TAG, "ESPDevice is null in checkDeviceCapabilities");
            return;
        }

        String versionInfo = espDevice.getVersionInfo();
        if (TextUtils.isEmpty(versionInfo)) {
            Log.e(TAG, "Version info is empty - cannot check capabilities");
            goToWifiScanListActivity();
            return;
        }

        ArrayList<String> rmakerCaps = new ArrayList<>();
        ArrayList<String> rmakerExtraCaps = new ArrayList<>();
        parseRmakerCapsFromVersionInfo(versionInfo, rmakerCaps, rmakerExtraCaps);

        ArrayList<String> deviceCaps = espDevice.getDeviceCapabilities();
        routeProvisioningByCapabilities(rmakerCaps, rmakerExtraCaps, deviceCaps);
    }

    private void parseRmakerCapsFromVersionInfo(
            String versionInfo,
            ArrayList<String> rmakerCaps,
            ArrayList<String> rmakerExtraCaps) {
        try {
            JSONObject jsonObject = new JSONObject(versionInfo);
            Log.d(TAG, "Version Info JSON: " + versionInfo);

            JSONObject rmakerInfo = jsonObject.optJSONObject("rmaker");
            if (rmakerInfo != null) {
                JSONArray rmakerCapabilities = rmakerInfo.optJSONArray("cap");
                if (rmakerCapabilities != null) {
                    for (int i = 0; i < rmakerCapabilities.length(); i++) {
                        rmakerCaps.add(rmakerCapabilities.getString(i));
                    }
                }
            }

            JSONObject rmakerExtraInfo = jsonObject.optJSONObject("rmaker_extra");
            if (rmakerExtraInfo != null) {
                JSONArray rmakerExtraCapabilities = rmakerExtraInfo.optJSONArray("cap");
                if (rmakerExtraCapabilities != null) {
                    for (int i = 0; i < rmakerExtraCapabilities.length(); i++) {
                        String cap = rmakerExtraCapabilities.getString(i);
                        rmakerExtraCaps.add(cap);
                        Log.d(TAG, "rmaker_extra cap: " + cap);
                    }
                }
            }
        } catch (JSONException e) {
            e.printStackTrace();
            Log.e(TAG, "Version Info JSON parsing failed: " + e.getMessage());
        }
    }

    /**
     * Routes provisioning: POP first, then claiming, then BLE local ctrl check, then WiFi/Thread.
     */
    private void routeProvisioningByCapabilities(
            ArrayList<String> rmakerCaps,
            ArrayList<String> rmakerExtraCaps,
            ArrayList<String> deviceCaps) {

        boolean hasClaimCap = false;
        boolean hasCameraClaimCap = false;
        if (!rmakerCaps.isEmpty()) {
            hasClaimCap = rmakerCaps.contains(AppConstants.CAPABILITY_CLAIM);
            hasCameraClaimCap = rmakerCaps.contains(AppConstants.CAPABILITY_CAMERA_CLAIM);
        }

        if (deviceCaps != null
                && !deviceCaps.contains(AppConstants.CAPABILITY_NO_POP)
                && AppConstants.SEC_TYPE_0 != securityType) {
            goToPopActivity();
        } else if (hasClaimCap || hasCameraClaimCap) {
            goToClaimingActivity(hasCameraClaimCap);
        } else if (tryShowBleLocalControlSkipFlow(rmakerExtraCaps, deviceCaps)) {
            return;
        } else {
            routeToWifiOrThread(deviceCaps);
        }
    }

    /**
     * If the device supports BLE local control + challenge response, shows the skip Wi-Fi dialog
     * and returns true so the caller does not continue.
     */
    private boolean tryShowBleLocalControlSkipFlow(
            ArrayList<String> rmakerExtraCaps,
            ArrayList<String> deviceCaps) {

        boolean hasLocalCtrl = rmakerExtraCaps.contains(AppConstants.CAPABILITY_LOCAL_CTRL);
        boolean hasChResp = rmakerExtraCaps.contains(AppConstants.CAPABILITY_CHALLENGE_RESP)
                || (deviceCaps != null && deviceCaps.contains(AppConstants.CAPABILITY_CHALLENGE_RESP));

        Log.d(TAG, "BLE Local Control Check - hasLocalCtrlCap: " + hasLocalCtrl + ", hasChRespCap: " + hasChResp);

        if (!hasLocalCtrl || !hasChResp) {
            return false;
        }

        if (!Utils.hasNetworkProvisioningCapability(deviceCaps)) {
            // BLE-only device: its firmware offers no Wi-Fi or Thread provisioning, so
            // there is nothing to skip and nothing to ask about.
            Log.d(TAG, "BLE-only device, starting BLE local control setup directly");
            startBleLocalCtrlFlow();
            return true;
        }

        Log.d(TAG, "BLE local control capabilities found - showing skip Wi-Fi dialog");
        try {
            showSkipWifiProvisioningDialog();
        } catch (Exception e) {
            Log.e(TAG, "Error showing skip WiFi dialog: " + e.getMessage(), e);
            Toast.makeText(this, "Error: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
        return true;
    }

    private void routeToWifiOrThread(ArrayList<String> deviceCaps) {
        if (deviceCaps != null) {
            if (deviceCaps.contains(AppConstants.CAPABILITY_WIFI_SCAN)) {
                goToWifiScanListActivity();
            } else if (deviceCaps.contains(AppConstants.CAPABILITY_THREAD_SCAN)) {
                goToThreadConfigActivity(true);
            } else if (deviceCaps.contains(AppConstants.CAPABILITY_THREAD_PROV)) {
                goToThreadConfigActivity(false);
            } else {
                goToWiFiConfigActivity();
            }
        } else {
            goToWiFiConfigActivity();
        }
    }

    private View.OnClickListener btnScanClickListener = new View.OnClickListener() {

        @Override
        public void onClick(View v) {

            bluetoothDevices.clear();
            adapter.notifyDataSetChanged();
            startScan();
        }
    };

    private BleScanListener bleScanListener = new BleScanListener() {

        @Override
        public void scanStartFailed() {
            Toast.makeText(BLEProvisionLanding.this, "Please turn on Bluetooth to connect BLE device", Toast.LENGTH_SHORT).show();
        }

        @Override
        public void onPeripheralFound(BluetoothDevice device, ScanResult scanResult) {

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (ActivityCompat.checkSelfPermission(BLEProvisionLanding.this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                    Log.d(TAG, "====== onPeripheralFound ===== " + device.getName());
                }
            } else {
                Log.d(TAG, "====== onPeripheralFound ===== " + device.getName());
            }

            boolean deviceExists = false;
            String serviceUuid = "";

            if (scanResult.getScanRecord().getServiceUuids() != null && scanResult.getScanRecord().getServiceUuids().size() > 0) {
                serviceUuid = scanResult.getScanRecord().getServiceUuids().get(0).toString();
            }
            Log.d(TAG, "Add service UUID : " + serviceUuid);

            if (bluetoothDevices.containsKey(device)) {
                deviceExists = true;
            }

            if (!deviceExists) {
                BleDevice bleDevice = new BleDevice(scanResult.getScanRecord().getDeviceName(), device);
                rvBleDevices.setVisibility(View.VISIBLE);
                bluetoothDevices.put(device, serviceUuid);
                deviceList.add(bleDevice);
                adapter.notifyDataSetChanged();
                updateSelectionUi();
            }
        }

        @Override
        public void scanCompleted() {
            isScanning = false;
            updateProgressAndScanBtn();
        }

        @Override
        public void onFailure(Exception e) {
            Log.e(TAG, e.getMessage());
            e.printStackTrace();
        }
    };

    /** The arrow of a device was tapped: set up only this device, with the single-device flow. */
    @Override
    public void onDeviceClicked(int position) {
        if (!hasLocationAndBtPermissions()) {
            // The permissions were revoked after the scan. Ask again, and keep the selection.
            requestLocationAndBtPermission();
            return;
        }
        adapter.clearSelection();
        deviceClick(position);
    }

    @Override
    public void onSelectionChanged(int selectedCount) {
        updateSelectionUi();
    }

    public void deviceClick(int deviceClickedPosition) {

        if (!hasLocationAndBtPermissions()) {
            // Without these permissions, the connection would never report a result, and the
            // spinner would stay.
            requestLocationAndBtPermission();
            return;
        }
        stopScan();
        isConnecting = true;
        isDeviceConnected = false;
        BleDevice bleDevice = deviceList.get(deviceClickedPosition);
        connectingDevice = bleDevice.getBluetoothDevice();
        connectingDeviceName = bleDevice.getName();
        showConnecting();
        String uuid = bluetoothDevices.get(bleDevice.getBluetoothDevice());
        Log.d(TAG, "=================== Connect to device : " + bleDevice.getName() + " UUID : " + uuid);

        Utils.createESPDevice(getApplicationContext(), ESPConstants.TransportType.TRANSPORT_BLE, securityType);
        provisionManager.getEspDevice().connectBLEDevice(bleDevice.getBluetoothDevice(), uuid);
        handler.postDelayed(disconnectDeviceTask, DEVICE_CONNECT_TIMEOUT);
    }

    /* Shows the spinner, and hides or disables what could start a scan or pick another device. */
    private void showConnecting() {
        btnScan.setVisibility(View.GONE);
        layoutSelectedActions.setVisibility(View.GONE);
        rvBleDevices.setVisibility(View.GONE);
        btnSelectAll.setVisibility(View.GONE);
        progressBar.setVisibility(View.VISIBLE);
        // Changing the prefix starts a scan, which clears the list. So disable the button.
        btnPrefix.setEnabled(false);
        btnPrefix.setAlpha(0.5f);
    }

    private Runnable disconnectDeviceTask = new Runnable() {

        @Override
        public void run() {

            Log.e(TAG, "Disconnect device");

            // The attempt is over. Later events for it must be ignored, and a recreated screen
            // must not wait for it again.
            isConnecting = false;
            if (provisionManager.getEspDevice() != null) {
                provisionManager.getEspDevice().disconnectDevice();
            }
            progressBar.setVisibility(View.GONE);
            alertForDeviceNotSupported(getString(R.string.error_device_not_supported));
        }
    };

    private View.OnClickListener btnPrefixChangeClickListener = new View.OnClickListener() {

        @Override
        public void onClick(View v) {

            askForPrefix();
        }
    };

    private void askForPrefix() {

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setCancelable(true);

        LayoutInflater layoutInflaterAndroid = LayoutInflater.from(this);
        View view = layoutInflaterAndroid.inflate(R.layout.dialog_prefix, null);
        builder.setView(view);
        final EditText etPrefix = view.findViewById(R.id.et_prefix);
        etPrefix.setText(deviceNamePrefix);
        etPrefix.setSelection(etPrefix.getText().length());

        // Set up the buttons
        builder.setPositiveButton(R.string.btn_save, new DialogInterface.OnClickListener() {

            @Override
            public void onClick(DialogInterface dialog, int which) {

                String prefix = etPrefix.getText().toString();

                if (prefix != null) {
                    prefix = prefix.trim();
                }

                SharedPreferences.Editor editor = sharedPreferences.edit();
                editor.putString(AppConstants.KEY_DEVICE_NAME_PREFIX, prefix);
                editor.apply();
                deviceNamePrefix = prefix;
                textPrefix.setText(prefix);
                startScan();
            }
        });

        builder.setNegativeButton(R.string.btn_cancel, new DialogInterface.OnClickListener() {

            @Override
            public void onClick(DialogInterface dialog, int which) {
            }
        });

        builder.show();
    }

    private void goToPopActivity() {
        finish();
        Intent popIntent = new Intent(getApplicationContext(), ProofOfPossessionActivity.class);
        popIntent.putExtras(getIntent());
        popIntent.putExtra(AppConstants.KEY_DEVICE_NAME, connectingDeviceName);
        startActivity(popIntent);
    }

    private void goToWifiScanListActivity() {
        finish();
        Intent wifiListIntent = new Intent(getApplicationContext(), WiFiScanActivity.class);
        wifiListIntent.putExtras(getIntent());
        wifiListIntent.putExtra(AppConstants.KEY_DEVICE_NAME, connectingDeviceName);
        startActivity(wifiListIntent);
    }

    private void goToWiFiConfigActivity() {
        finish();
        Intent wifiConfigIntent = new Intent(getApplicationContext(), WiFiConfigActivity.class);
        wifiConfigIntent.putExtras(getIntent());
        startActivity(wifiConfigIntent);
    }

    private void goToThreadConfigActivity(boolean scanCapAvailable) {
        finish();
        Intent threadConfigIntent = new Intent(getApplicationContext(), ThreadConfigActivity.class);
        threadConfigIntent.putExtras(getIntent());
        threadConfigIntent.putExtra(AppConstants.KEY_DEVICE_NAME, connectingDeviceName);
        threadConfigIntent.putExtra(AppConstants.KEY_THREAD_SCAN_AVAILABLE, scanCapAvailable);
        startActivity(threadConfigIntent);
    }

    private void goToClaimingActivity(boolean isCameraClaim) {
        finish();
        Intent claimingIntent = new Intent(getApplicationContext(), ClaimingActivity.class);
        claimingIntent.putExtras(getIntent());
        claimingIntent.putExtra(AppConstants.KEY_IS_CAMERA_CLAIM, isCameraClaim);
        startActivity(claimingIntent);
    }

    /** Starts BLE-only setup: no Wi-Fi credentials are sent to the device. */
    private void startBleLocalCtrlFlow() {

        /* Get device name and PoP for BLE local control */
        String deviceName = null;

        /* First use the name that the device had in the scan list */
        deviceName = connectingDeviceName;

        /* If not available, try to get from connected device or intent */
        if (TextUtils.isEmpty(deviceName)) {
            ESPDevice espDevice = provisionManager.getEspDevice();
            if (espDevice != null && espDevice.getBluetoothDevice() != null) {
                /* Try to get from Bluetooth device name */
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (ActivityCompat.checkSelfPermission(BLEProvisionLanding.this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                        deviceName = espDevice.getBluetoothDevice().getName();
                    }
                } else {
                    deviceName = espDevice.getBluetoothDevice().getName();
                }
            }

            /* Fallback to intent extra */
            if (TextUtils.isEmpty(deviceName)) {
                deviceName = getIntent().getStringExtra(AppConstants.KEY_DEVICE_NAME);
            }
        }

        /* Get PoP from ESPDevice first (set during connection), then fallback to intent */
        String pop = null;
        ESPDevice espDevice = provisionManager.getEspDevice();
        if (espDevice != null) {
            pop = espDevice.getProofOfPossession();
        }
        if (TextUtils.isEmpty(pop)) {
            pop = getIntent().getStringExtra(AppConstants.KEY_PROOF_OF_POSSESSION);
        }

        Log.d(TAG, "Starting BLE local control flow - deviceName: " + deviceName + ", pop: " + (TextUtils.isEmpty(pop) ? "empty" : "set"));

        /* Go to ProvisionActivity with BLE local control flag */
        Intent provisionIntent = new Intent(getApplicationContext(), ProvisionActivity.class);
        provisionIntent.putExtras(getIntent());
        if (!TextUtils.isEmpty(deviceName)) {
            provisionIntent.putExtra(AppConstants.KEY_DEVICE_NAME, deviceName);
        }
        provisionIntent.putExtra(AppConstants.KEY_PROOF_OF_POSSESSION, pop);
        provisionIntent.putExtra(AppConstants.KEY_BLE_LOCAL_CTRL, true);
        startActivity(provisionIntent);
        finish();
    }

    private void showSkipWifiProvisioningDialog() {
        Log.d(TAG, "showSkipWifiProvisioningDialog() called on thread: " + Thread.currentThread().getName());
        
        /* Ensure we're on UI thread */
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Log.w(TAG, "Not on UI thread, posting to main thread");
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    showSkipWifiProvisioningDialog();
                }
            });
            return;
        }
        
        try {
            AlertDialog.Builder builder = new AlertDialog.Builder(this);
            builder.setCancelable(false);
            builder.setTitle(R.string.skip_wifi_provisioning_title);
            builder.setMessage(R.string.skip_wifi_provisioning_msg);

        builder.setPositiveButton(R.string.btn_yes, new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                startBleLocalCtrlFlow();
            }
        });

        builder.setNegativeButton(R.string.btn_no, new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                ArrayList<String> deviceCaps = provisionManager.getEspDevice().getDeviceCapabilities();
                routeToWifiOrThread(deviceCaps);
            }
        });

            if (!isFinishing()) {
                AlertDialog dialog = builder.create();
                skipWifiDialog = dialog;
                dialog.show();
                Log.d(TAG, "Skip Wi-Fi Provisioning dialog shown");
            } else {
                Log.w(TAG, "Activity is finishing, cannot show dialog");
            }
        } catch (Exception e) {
            Log.e(TAG, "Error showing Skip Wi-Fi Provisioning dialog: " + e.getMessage(), e);
            e.printStackTrace();
            ArrayList<String> deviceCaps = provisionManager.getEspDevice().getDeviceCapabilities();
            routeToWifiOrThread(deviceCaps);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Multi-device provisioning
    // ---------------------------------------------------------------------------------------

    /**
     * Updates the title and the buttons for the current selection. While devices are selected,
     * "Provision N devices" is the main button. Rescan is next to it, so that the user can still
     * look for more devices.
     */
    private void updateSelectionUi() {
        if (adapter == null || btnProvisionSelected == null) {
            return;
        }
        int count = adapter.getSelectedCount();
        boolean selecting = count > 0;
        clearSelectionOnBack.setEnabled(selecting);
        // Shown while devices are listed. Changes to "Deselect all" when all are selected.
        boolean listed = !deviceList.isEmpty() && !isConnecting && !isDeviceConnected;
        btnSelectAll.setVisibility(listed ? View.VISIBLE : View.GONE);
        btnSelectAll.setText(adapter.areAllSelected() ? R.string.btn_deselect_all : R.string.btn_select_all);
        if (getSupportActionBar() != null) {
            if (selecting) {
                getSupportActionBar().setTitle(getResources().getQuantityString(
                        R.plurals.multi_prov_selected_count, count, count));
            } else {
                getSupportActionBar().setTitle(R.string.title_activity_connect_device);
            }
        }
        if (selecting) {
            txtProvisionSelectedBtn.setText(getResources().getQuantityString(
                    R.plurals.btn_provision_selected_devices, count, count));
        }
        if (!isConnecting) {
            layoutSelectedActions.setVisibility(selecting ? View.VISIBLE : View.GONE);
            btnScan.setVisibility(selecting ? View.GONE : View.VISIBLE);
        }
    }

    /**
     * One selected device goes through the usual single-device flow. Several go to
     * MultiDeviceProvisionActivity, which sets them up one after another with one network.
     */
    private void provisionSelectedDevices() {

        List<BleDevice> selected = adapter.getSelectedDevices();
        if (selected.isEmpty()) {
            return;
        }
        if (!hasLocationAndBtPermissions()) {
            // The permissions were revoked after the scan. Ask again, and keep the selection.
            requestLocationAndBtPermission();
            return;
        }
        if (selected.size() == 1) {
            int position = deviceList.indexOf(selected.get(0));
            adapter.clearSelection();
            if (position >= 0) {
                deviceClick(position);
            }
            return;
        }
        if (isScanning) {
            stopScan();
        }

        ArrayList<SelectedBleDevice> devices = new ArrayList<>();
        for (BleDevice bleDevice : selected) {
            BluetoothDevice bluetoothDevice = bleDevice.getBluetoothDevice();
            String uuid = bluetoothDevices.get(bluetoothDevice);
            String name = TextUtils.isEmpty(bleDevice.getName()) ? bluetoothDevice.getAddress() : bleDevice.getName();
            devices.add(new SelectedBleDevice(name, bluetoothDevice, uuid != null ? uuid : ""));
        }
        Log.d(TAG, "Provisioning " + devices.size() + " devices together");

        // The next screen starts connecting at once. Stop listening now, so that this screen does
        // not take those events for its own before it is destroyed.
        EventBus.getDefault().unregister(this);
        Intent intent = new Intent(getApplicationContext(), MultiDeviceProvisionActivity.class);
        intent.putExtras(getIntent());
        intent.putParcelableArrayListExtra(MultiDeviceProvisionActivity.EXTRA_SELECTED_DEVICES, devices);
        finish();
        startActivity(intent);
    }
}
