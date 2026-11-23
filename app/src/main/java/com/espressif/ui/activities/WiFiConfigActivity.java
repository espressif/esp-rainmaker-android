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

import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.espressif.AppConstants;
import com.espressif.provisioning.DeviceConnectionEvent;
import com.espressif.provisioning.ESPConstants;
import com.espressif.provisioning.ESPDevice;
import com.espressif.provisioning.ESPProvisionManager;
import com.espressif.rainmaker.R;
import com.espressif.ui.multiprovision.EspBleProvisioningPort;
import com.espressif.utils.BackNavigation;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.card.MaterialCardView;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

public class WiFiConfigActivity extends AppCompatActivity {

    private static final String TAG = WiFiConfigActivity.class.getSimpleName();

    private MaterialCardView btnNext;
    private TextView txtNextBtn;

    private EditText etSsid, etPassword;
    private ESPProvisionManager provisionManager;

    /*
     * True if the user is choosing the network for a multi-device run. This screen then returns
     * the network and does not start provisioning.
     */
    private boolean isMultiDeviceFlow;
    private boolean isSourceDisconnected;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_wifi_config);

        BackNavigation.runBeforeDefaultBack(this, () -> {
            if (provisionManager.getEspDevice() != null) {
                provisionManager.getEspDevice().disconnectDevice();
            }
        });

        provisionManager = ESPProvisionManager.getInstance(getApplicationContext());
        isMultiDeviceFlow = getIntent().getBooleanExtra(AppConstants.KEY_MULTI_DEVICE_PROVISIONING, false);
        if (isMultiDeviceFlow && provisionManager.getEspDevice() == null) {
            // The screen was restored after the app's process had been killed, so the
            // multi-device run that needed the network is gone.
            finish();
            return;
        }
        initViews();
        EventBus.getDefault().register(this);
    }

    @Override
    protected void onDestroy() {
        EventBus.getDefault().unregister(this);
        super.onDestroy();
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onEvent(DeviceConnectionEvent event) {

        Log.d(TAG, "On Device Connection Event RECEIVED : " + event.getEventType());

        switch (event.getEventType()) {

            case ESPConstants.EVENT_DEVICE_DISCONNECTED:
                if (isMultiDeviceFlow) {
                    onMultiDeviceSourceDisconnected();
                } else if (!isFinishing()) {
                    showAlertForDeviceDisconnected();
                }
                break;

            case ESPConstants.EVENT_DEVICE_CONNECTION_FAILED:
                // A drop with status 133 or 257 arrives as this event, not as DISCONNECTED.
                if (isMultiDeviceFlow) {
                    onMultiDeviceSourceDisconnected();
                }
                break;
        }
    }

    private View.OnClickListener nextBtnClickListener = new View.OnClickListener() {

        @Override
        public void onClick(View v) {

            String ssid = etSsid.getText().toString();
            String password = etPassword.getText().toString();

            if (TextUtils.isEmpty(ssid)) {
                etSsid.setError(getString(R.string.error_ssid_empty));
                return;
            }

            goToProvisionActivity(ssid, password);
        }
    };

    private void initViews() {

        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        getSupportActionBar().setDisplayShowHomeEnabled(true);
        getSupportActionBar().setTitle(R.string.title_activity_wifi_config);
        toolbar.setNavigationIcon(R.drawable.ic_arrow_left);
        toolbar.setNavigationOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (provisionManager.getEspDevice() != null) {
                    provisionManager.getEspDevice().disconnectDevice();
                }
                finish();
            }
        });

        etSsid = findViewById(R.id.et_ssid_input);
        etPassword = findViewById(R.id.et_password_input);

        String deviceName = provisionManager.getEspDevice().getDeviceName();
        if (!TextUtils.isEmpty(deviceName)) {
            String msg = String.format(getString(R.string.setup_instructions), deviceName);
            int multiDeviceCount = getIntent().getIntExtra(AppConstants.KEY_MULTI_DEVICE_COUNT, 0);
            if (isMultiDeviceFlow && multiDeviceCount > 0) {
                msg = msg + "\n\n" + getResources().getQuantityString(
                        R.plurals.multi_prov_wifi_hint, multiDeviceCount, multiDeviceCount);
            }
            TextView tvInstructionMsg = findViewById(R.id.setup_instructions_view);
            tvInstructionMsg.setText(msg);
        }

        btnNext = findViewById(R.id.btn_next);
        txtNextBtn = findViewById(R.id.text_btn);
        txtNextBtn.setText(R.string.btn_next);
        btnNext.setOnClickListener(nextBtnClickListener);

        etPassword.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                String password = s.toString();
                enableNextButton(password);
            }
        });
    }

    private void goToProvisionActivity(String ssid, String password) {

        if (isMultiDeviceFlow) {
            // MultiDeviceProvisionActivity provisions every selected device with this network.
            Intent result = new Intent();
            result.putExtra(AppConstants.KEY_SSID, ssid);
            result.putExtra(AppConstants.KEY_PASSWORD, password);
            setResult(RESULT_OK, result);
            finish();
            return;
        }
        finish();
        Intent provisionIntent = new Intent(getApplicationContext(), ProvisionActivity.class);
        provisionIntent.putExtras(getIntent());
        provisionIntent.putExtra(AppConstants.KEY_SSID, ssid);
        provisionIntent.putExtra(AppConstants.KEY_PASSWORD, password);
        startActivity(provisionIntent);
    }

    private void enableNextButton(String password) {
        if (!TextUtils.isEmpty(password) && password.length() >= AppConstants.MIN_LEN_PASSWORD) {
            btnNext.setEnabled(true);
            btnNext.setAlpha(1f);
        } else {
            btnNext.setEnabled(false);
            btnNext.setAlpha(0.5f);
        }
    }

    /**
     * Multi-device run: the device disconnected while the user was entering the Wi-Fi details.
     * The disconnect event does not say which device it is for, and other Bluetooth connections
     * in the app send it too, so first check that this device is really disconnected.
     * <p>
     * Unlike the single-device flow, this screen stays open and only shows a message: the user can
     * still finish, and the run connects the device again before setting it up.
     */
    private void onMultiDeviceSourceDisconnected() {
        ESPDevice espDevice = provisionManager.getEspDevice();
        if (isSourceDisconnected || espDevice == null
                || EspBleProvisioningPort.isGattConnected(getApplicationContext(), espDevice.getBluetoothDevice())) {
            return;
        }
        isSourceDisconnected = true;
        Toast.makeText(this, getString(R.string.multi_prov_source_disconnected,
                getIntent().getStringExtra(AppConstants.KEY_DEVICE_NAME)), Toast.LENGTH_LONG).show();
    }

    private void showAlertForDeviceDisconnected() {

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setCancelable(false);
        builder.setTitle(R.string.error_title);
        builder.setMessage(R.string.dialog_msg_ble_device_disconnection);

        // Set up the buttons
        builder.setPositiveButton(R.string.btn_ok, new DialogInterface.OnClickListener() {

            @Override
            public void onClick(DialogInterface dialog, int which) {
                dialog.dismiss();
                finish();
            }
        });
        builder.show();
    }
}
