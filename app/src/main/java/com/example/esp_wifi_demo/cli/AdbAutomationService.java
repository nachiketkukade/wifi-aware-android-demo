package com.example.esp_wifi_demo.cli;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;

import com.example.esp_wifi_demo.WifiAwareUdpClient;
import com.example.esp_wifi_demo.WifiAwareUdpServer;
import com.example.esp_wifi_demo.core.WifiAwareController;
import com.example.esp_wifi_demo.library.nan.NanServiceInfo;

import java.util.List;

@RequiresApi(api = Build.VERSION_CODES.Q)
public class AdbAutomationService extends Service {
    private static final String TAG = "AdbAutomationService";

    public static final String ACTION_START_DISCOVERY = "com.example.esp_wifi_demo.START_DISCOVERY";
    public static final String ACTION_CONNECT_PEER = "com.example.esp_wifi_demo.CONNECT_PEER";
    public static final String ACTION_DISCONNECT = "com.example.esp_wifi_demo.DISCONNECT";
    public static final String ACTION_QUERY_PEERS = "com.example.esp_wifi_demo.QUERY_PEERS";
    public static final String ACTION_SEND_MESSAGE = "com.example.esp_wifi_demo.SEND_MESSAGE";
    public static final String ACTION_SEND_TCP = "com.example.esp_wifi_demo.SEND_TCP";
    public static final String ACTION_RUN_IPERF = "com.example.esp_wifi_demo.RUN_IPERF";
    public static final String ACTION_START_SERVER = "com.example.esp_wifi_demo.START_SERVER";
    public static final String ACTION_STOP_SERVER = "com.example.esp_wifi_demo.STOP_SERVER";
    public static final String ACTION_START_PAIRING = "com.example.esp_wifi_demo.START_PAIRING";
    public static final String ACTION_STOP_PAIRING = "com.example.esp_wifi_demo.STOP_PAIRING";

    private WifiAwareController controller;
    private com.example.esp_wifi_demo.WifiAwarePairing pairing;

    private final BroadcastReceiver adbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;

            String action = intent.getAction();
            Log.d(TAG, "Received ADB intent: " + action);

            switch (action) {
                case ACTION_START_DISCOVERY:
                    String passphrase = intent.getStringExtra("passphrase");
                    String serviceType = intent.getStringExtra("service_type");
                    String protocol = intent.getStringExtra("protocol");
                    /* Absent: default subtype. Empty string: no subtype. */
                    String subtype = intent.hasExtra("subtype") ? intent.getStringExtra("subtype")
                            : WifiAwareUdpClient.DiscoverUdpServer.DEFAULT_SUBTYPE;
                    Log.i(TAG, "ADB Command: START_DISCOVERY. Passphrase=" +
                            (passphrase != null ? "***" : "none") + ", ServiceType=" +
                            (serviceType != null ? serviceType : "ESP-Demo") + ", Subtype=" +
                            (subtype != null && !subtype.isEmpty() ? subtype : "none") + ", Protocol=" +
                            (protocol != null ? protocol : "UDP"));
                    controller.startDiscovery(passphrase, serviceType, subtype, protocol);
                    break;

                case ACTION_CONNECT_PEER:
                    String instanceName = intent.getStringExtra("instance_name");
                    Log.i(TAG, "ADB Command: CONNECT_PEER. Instance=" + instanceName);
                    if (instanceName != null && !instanceName.isEmpty()) {
                        controller.connectToPeer(instanceName);
                    } else {
                        Log.e(TAG, "Missing instance_name extra for CONNECT_PEER");
                    }
                    break;

                case ACTION_DISCONNECT:
                    Log.i(TAG, "ADB Command: DISCONNECT");
                    controller.disconnect();
                    break;

                case ACTION_QUERY_PEERS:
                    Log.i(TAG, "ADB Command: QUERY_PEERS");
                    List<NanServiceInfo> peers = controller.getDiscoveredPeers();
                    Log.i(TAG, "Found " + peers.size() + " peers.");
                    for (NanServiceInfo peer : peers) {
                        Log.i(TAG, " - Peer: " + peer.getServiceName() + " (Handle: " +
                                (peer.getPeerHandle() != null ? peer.getPeerHandle().toString() : "null") + ")");
                    }
                    break;

                case ACTION_START_SERVER: {
                    String pass = intent.getStringExtra("passphrase");
                    String type = intent.getStringExtra("service_type");
                    String sub = intent.hasExtra("subtype") ? intent.getStringExtra("subtype")
                            : WifiAwareUdpClient.DiscoverUdpServer.DEFAULT_SUBTYPE;
                    String instance = intent.getStringExtra("instance_name");
                    int port = intent.getIntExtra("port", WifiAwareUdpServer.DEFAULT_PORT);
                    if (type == null || type.isEmpty()) {
                        type = WifiAwareUdpClient.DiscoverUdpServer.DEFAULT_SERVICE_TYPE;
                    }
                    if (instance == null || instance.isEmpty()) {
                        instance = WifiAwareUdpServer.DEFAULT_INSTANCE_NAME;
                    }
                    Log.i(TAG, "ADB Command: START_SERVER. Passphrase=" + (pass != null ? "***" : "none")
                            + ", Service=" + WifiAwareUdpServer.nanServiceName(type, sub, "UDP")
                            + ", Instance=" + instance + ", Port=" + port);
                    controller.startServer(pass, type, sub, "UDP", instance, port);
                    break;
                }

                case ACTION_STOP_SERVER:
                    Log.i(TAG, "ADB Command: STOP_SERVER");
                    controller.stopServer();
                    break;

                case ACTION_START_PAIRING: {
                    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        Log.e(TAG, "START_PAIRING needs Android 14+");
                        break;
                    }
                    String type = intent.getStringExtra("service_type");
                    String sub = intent.hasExtra("subtype") ? intent.getStringExtra("subtype") : "";
                    String pin = intent.getStringExtra("pin");
                    String alias = intent.getStringExtra("alias");
                    int keypad = android.net.wifi.aware.AwarePairingConfig.PAIRING_BOOTSTRAPPING_PIN_CODE_KEYPAD;
                    int local = intent.getIntExtra("local_methods", keypad);
                    int method = intent.getIntExtra("method", keypad);
                    boolean reset = intent.getBooleanExtra("reset", false);
                    boolean ndp = intent.getBooleanExtra("ndp", false);
                    int udpPort = intent.getIntExtra("port", WifiAwareUdpServer.DEFAULT_PORT);
                    if (type == null || type.isEmpty()) {
                        type = WifiAwareUdpClient.DiscoverUdpServer.DEFAULT_SERVICE_TYPE;
                    }
                    String name = WifiAwareUdpServer.nanServiceName(type, sub, "UDP");
                    Log.i(TAG, "ADB Command: START_PAIRING. Service=" + name + ", Pin="
                            + (pin != null ? "***" : "none"));
                    if (pairing == null) {
                        pairing = new com.example.esp_wifi_demo.WifiAwarePairing(context);
                    }
                    pairing.setVerificationEnabled(intent.getBooleanExtra("verify", true));
                    pairing.setNdpAfterVerification(intent.getBooleanExtra("wait_verify", false));
                    pairing.start(name, pin, alias != null ? alias : "ESP", local, method, reset, ndp, udpPort,
                            intent.getStringExtra("ndp_security"), intent.getStringExtra("passphrase"));
                    break;
                }

                case ACTION_STOP_PAIRING:
                    Log.i(TAG, "ADB Command: STOP_PAIRING");
                    if (pairing != null
                            && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        pairing.stop();
                    }
                    break;

                case ACTION_SEND_MESSAGE:
                    String message = intent.getStringExtra("message");
                    Log.i(TAG, "ADB Command: SEND_MESSAGE. Message=" + message);
                    if (message != null && !message.isEmpty()) {
                        controller.sendUdpMessage(message);
                    } else {
                        Log.e(TAG, "Missing message extra for SEND_MESSAGE");
                    }
                    break;

                case ACTION_SEND_TCP:
                    String tcpMessage = intent.getStringExtra("message");
                    Log.i(TAG, "ADB Command: SEND_TCP. Message=" + tcpMessage);
                    if (tcpMessage != null && !tcpMessage.isEmpty()) {
                        controller.sendTcpMessage(tcpMessage);
                    } else {
                        Log.e(TAG, "Missing message extra for SEND_TCP");
                    }
                    break;

                case ACTION_RUN_IPERF:
                    Log.i(TAG, "ADB Command: RUN_IPERF");
                    controller.runIperf(new WifiAwareUdpClient.UdpConnect.IperfListener() {
                        @Override
                        public void onLine(String line) {
                            Log.i(TAG, line);
                        }

                        @Override
                        public void onComplete(boolean success) {
                            Log.i(TAG, "iperf complete success=" + success);
                        }
                    });
                    break;
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "AdbAutomationService created");
        controller = WifiAwareController.getInstance(getApplicationContext());

        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_START_DISCOVERY);
        filter.addAction(ACTION_CONNECT_PEER);
        filter.addAction(ACTION_DISCONNECT);
        filter.addAction(ACTION_QUERY_PEERS);
        filter.addAction(ACTION_SEND_MESSAGE);
        filter.addAction(ACTION_SEND_TCP);
        filter.addAction(ACTION_RUN_IPERF);
        filter.addAction(ACTION_START_SERVER);
        filter.addAction(ACTION_STOP_SERVER);
        filter.addAction(ACTION_START_PAIRING);
        filter.addAction(ACTION_STOP_PAIRING);

        ContextCompat.registerReceiver(this, adbReceiver, filter, ContextCompat.RECEIVER_EXPORTED);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        Log.d(TAG, "AdbAutomationService destroyed");
        try {
            unregisterReceiver(adbReceiver);
        } catch (IllegalArgumentException e) {
            // Ignored
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.d(TAG, "AdbAutomationService started");
        // Keep service running to listen for broadcasts
        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
