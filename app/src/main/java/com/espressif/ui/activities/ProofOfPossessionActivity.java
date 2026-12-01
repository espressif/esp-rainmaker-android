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
import android.text.TextUtils;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.espressif.AppConstants;
import com.espressif.provisioning.DeviceConnectionEvent;
import com.espressif.provisioning.ESPConstants;
import com.espressif.provisioning.ESPProvisionManager;
import com.espressif.provisioning.listeners.ResponseListener;
import com.espressif.rainmaker.BuildConfig;
import com.espressif.rainmaker.R;
import com.espressif.ui.Utils;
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

public class ProofOfPossessionActivity extends AppCompatActivity {

    private static final String TAG = ProofOfPossessionActivity.class.getSimpleName();

    private MaterialCardView btnNext;
    private TextView txtNextBtn;

    private String deviceName = "";
    private TextView tvPopInstruction, tvPopError;
    private EditText etPop;
    private ESPProvisionManager provisionManager;
    private boolean isOnNetworkFlow = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_pop);

        BackNavigation.runBeforeDefaultBack(this, () -> {
            if (provisionManager.getEspDevice() != null) {
                provisionManager.getEspDevice().disconnectDevice();
            }
        });

        provisionManager = ESPProvisionManager.getInstance(getApplicationContext());
        initViews();
        EventBus.getDefault().register(this);

        deviceName = getIntent().getStringExtra(AppConstants.KEY_DEVICE_NAME);
        isOnNetworkFlow = getIntent().hasExtra(AppConstants.KEY_ON_NETWORK_DEVICE);
        if (TextUtils.isEmpty(deviceName)) {
            if (provisionManager.getEspDevice() != null) {
                deviceName = provisionManager.getEspDevice().getDeviceName();
            } else if (isOnNetworkFlow) {
                com.espressif.ui.models.OnNetworkDevice device = 
                    (com.espressif.ui.models.OnNetworkDevice) getIntent().getSerializableExtra(AppConstants.KEY_ON_NETWORK_DEVICE);
                if (device != null) {
                    deviceName = device.getNodeId();
                }
            }
        }

        if (!TextUtils.isEmpty(deviceName)) {
            String popText = getString(R.string.pop_instruction) + " " + deviceName;
            tvPopInstruction.setText(popText);
        }

        btnNext.setOnClickListener(nextBtnClickListener);

        if (!TextUtils.isEmpty(BuildConfig.POP)) {

            etPop.setText(BuildConfig.POP);
            etPop.setSelection(etPop.getText().length());
        }
        etPop.requestFocus();

        etPop.setOnEditorActionListener(new TextView.OnEditorActionListener() {

            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {

                if (actionId == EditorInfo.IME_ACTION_GO) {
                    nextBtnClick();
                }
                return false;
            }
        });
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
                if (!isFinishing()) {
                    showAlertForDeviceDisconnected();
                }
                break;
        }
    }

    private View.OnClickListener nextBtnClickListener = new View.OnClickListener() {

        @Override
        public void onClick(View v) {

            nextBtnClick();
        }
    };

    private void initViews() {

        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        getSupportActionBar().setDisplayShowHomeEnabled(true);
        toolbar.setTitle(R.string.title_activity_pop);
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

        tvPopInstruction = findViewById(R.id.tv_pop);
        tvPopError = findViewById(R.id.tv_error_pop);
        etPop = findViewById(R.id.et_pop);

        btnNext = findViewById(R.id.btn_next);
        txtNextBtn = findViewById(R.id.text_btn);

        txtNextBtn.setText(R.string.btn_next);
        btnNext.setOnClickListener(nextBtnClickListener);
    }

    private void nextBtnClick() {

        final String pop = etPop.getText().toString();
        Log.d(TAG, "Set POP : " + pop);
        tvPopError.setVisibility(View.INVISIBLE);
        
        // Handle on-network flow differently
        if (isOnNetworkFlow) {
            Intent resultIntent = new Intent();
            resultIntent.putExtra(AppConstants.KEY_ON_NETWORK_DEVICE, 
                getIntent().getSerializableExtra(AppConstants.KEY_ON_NETWORK_DEVICE));
            resultIntent.putExtra(AppConstants.KEY_POP, pop);
            setResult(RESULT_OK, resultIntent);
            finish();
            return;
        }
        
        provisionManager.getEspDevice().setProofOfPossession(pop);

        provisionManager.getEspDevice().initSession(new ResponseListener() {

            @Override
            public void onSuccess(byte[] returnData) {

                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Utils.setSecurityTypeFromVersionInfo(getApplicationContext());

                        ArrayList<String> rmakerCaps = new ArrayList<>();
                        ArrayList<String> deviceCaps = provisionManager.getEspDevice().getDeviceCapabilities();

                        try {
                            String versionInfo = provisionManager.getEspDevice().getVersionInfo();
                            JSONObject jsonObject = new JSONObject(versionInfo);
                            JSONObject rmakerInfo = jsonObject.optJSONObject("rmaker");

                            if (rmakerInfo != null) {

                                JSONArray rmakerCapabilities = rmakerInfo.optJSONArray("cap");
                                if (rmakerCapabilities != null) {
                                    for (int i = 0; i < rmakerCapabilities.length(); i++) {
                                        String cap = rmakerCapabilities.getString(i);
                                        rmakerCaps.add(cap);
                                    }
                                }
                            }
                        } catch (JSONException e) {
                            e.printStackTrace();
                            Log.d(TAG, "Version Info JSON not available.");
                        }

                        boolean hasClaimCap = false, hasCameraClaimCap = false;
                        if (!rmakerCaps.isEmpty()) {
                            hasClaimCap = rmakerCaps.contains(AppConstants.CAPABILITY_CLAIM);
                            hasCameraClaimCap = rmakerCaps.contains(AppConstants.CAPABILITY_CAMERA_CLAIM);
                        }
                        
                        if (hasClaimCap || hasCameraClaimCap) {
                            goToClaimingActivity(hasCameraClaimCap);
                        } else if (checkAndShowBleLocalCtrlFlow()) {
                            return;
                        } else {
                            routeToWifiOrThread(deviceCaps);
                        }
                    }
                });
            }

            @Override
            public void onFailure(Exception e) {
                e.printStackTrace();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        tvPopError.setVisibility(View.VISIBLE);
                    }
                });
            }
        });
    }

    private void goToClaimingActivity(boolean isCameraClaim) {

        finish();
        Intent claimingIntent = new Intent(getApplicationContext(), ClaimingActivity.class);
        claimingIntent.putExtras(getIntent());
        claimingIntent.putExtra(AppConstants.KEY_SSID, getIntent().getStringExtra(AppConstants.KEY_SSID));
        claimingIntent.putExtra(AppConstants.KEY_IS_CAMERA_CLAIM, isCameraClaim);
        startActivity(claimingIntent);
    }

    private void goToWiFiScanListActivity() {

        finish();
        Intent wifiListIntent = new Intent(getApplicationContext(), WiFiScanActivity.class);
        wifiListIntent.putExtras(getIntent());
        wifiListIntent.putExtra(AppConstants.KEY_SSID, getIntent().getStringExtra(AppConstants.KEY_SSID));
        startActivity(wifiListIntent);
    }

    private void goToWiFiConfigActivity() {

        finish();
        Intent wifiConfigIntent = new Intent(getApplicationContext(), WiFiConfigActivity.class);
        wifiConfigIntent.putExtras(getIntent());
        wifiConfigIntent.putExtra(AppConstants.KEY_SSID, getIntent().getStringExtra(AppConstants.KEY_SSID));
        startActivity(wifiConfigIntent);
    }

    private void goToThreadConfigActivity(boolean scanCapAvailable) {
        finish();
        Intent threadConfigIntent = new Intent(getApplicationContext(), ThreadConfigActivity.class);
        threadConfigIntent.putExtras(getIntent());
        threadConfigIntent.putExtra(AppConstants.KEY_THREAD_SCAN_AVAILABLE, scanCapAvailable);
        startActivity(threadConfigIntent);
    }

    private void routeToWifiOrThread(ArrayList<String> deviceCaps) {
        if (deviceCaps != null) {
            if (deviceCaps.contains(AppConstants.CAPABILITY_WIFI_SCAN)) {
                goToWiFiScanListActivity();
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

    private boolean checkAndShowBleLocalCtrlFlow() {
        try {
            String versionInfo = provisionManager.getEspDevice().getVersionInfo();
            if (TextUtils.isEmpty(versionInfo)) return false;

            ArrayList<String> rmakerExtraCaps = new ArrayList<>();
            JSONObject jsonObject = new JSONObject(versionInfo);
            JSONObject rmakerExtraInfo = jsonObject.optJSONObject("rmaker_extra");
            if (rmakerExtraInfo != null) {
                JSONArray caps = rmakerExtraInfo.optJSONArray("cap");
                if (caps != null) {
                    for (int i = 0; i < caps.length(); i++) {
                        rmakerExtraCaps.add(caps.getString(i));
                    }
                }
            }

            boolean hasLocalCtrl = rmakerExtraCaps.contains(AppConstants.CAPABILITY_LOCAL_CTRL);
            ArrayList<String> deviceCaps = provisionManager.getEspDevice().getDeviceCapabilities();
            boolean hasChResp = rmakerExtraCaps.contains(AppConstants.CAPABILITY_CHALLENGE_RESP)
                    || (deviceCaps != null && deviceCaps.contains(AppConstants.CAPABILITY_CHALLENGE_RESP));

            if (hasLocalCtrl && hasChResp) {
                // BLE local control needs a BLE connection. Since challenge-response also runs over
                // SoftAP, a SoftAP device must not be offered "skip Wi-Fi provisioning" here, or it
                // would never receive Wi-Fi credentials. Matches AddDeviceActivity.
                if (provisionManager.getEspDevice().getTransportType() != ESPConstants.TransportType.TRANSPORT_BLE) {
                    return false;
                }
                if (!Utils.hasNetworkProvisioningCapability(deviceCaps)) {
                    // BLE-only device: its firmware offers no Wi-Fi or Thread provisioning,
                    // so there is nothing to skip and nothing to ask about.
                    Log.d(TAG, "BLE-only device, starting BLE local control setup directly");
                    startBleLocalCtrlFlow();
                    return true;
                }
                showSkipWifiProvisioningDialog();
                return true;
            }
        } catch (Exception e) {
            Log.e(TAG, "Error checking BLE local ctrl caps: " + e.getMessage());
        }
        return false;
    }

    /** Starts BLE-only setup: no Wi-Fi credentials are sent to the device. */
    private void startBleLocalCtrlFlow() {

        String pop = provisionManager.getEspDevice().getProofOfPossession();
        String devName = provisionManager.getEspDevice().getDeviceName();

        Intent provisionIntent = new Intent(getApplicationContext(), ProvisionActivity.class);
        provisionIntent.putExtras(getIntent());
        if (!TextUtils.isEmpty(devName)) {
            provisionIntent.putExtra(AppConstants.KEY_DEVICE_NAME, devName);
        }
        provisionIntent.putExtra(AppConstants.KEY_PROOF_OF_POSSESSION, pop);
        provisionIntent.putExtra(AppConstants.KEY_BLE_LOCAL_CTRL, true);
        startActivity(provisionIntent);
        finish();
    }

    private void showSkipWifiProvisioningDialog() {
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
            builder.show();
        }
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
