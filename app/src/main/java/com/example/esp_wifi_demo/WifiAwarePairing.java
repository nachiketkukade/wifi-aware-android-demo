package com.example.esp_wifi_demo;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.aware.WifiAwareDataPathSecurityConfig;
import android.net.wifi.aware.WifiAwareNetworkInfo;
import android.net.wifi.aware.WifiAwareNetworkSpecifier;
import android.net.wifi.aware.AttachCallback;
import android.net.wifi.aware.AwarePairingConfig;
import android.net.wifi.aware.Characteristics;
import android.net.wifi.aware.DiscoverySessionCallback;
import android.net.wifi.aware.PeerHandle;
import android.net.wifi.aware.ServiceDiscoveryInfo;
import android.net.wifi.aware.SubscribeConfig;
import android.net.wifi.aware.SubscribeDiscoverySession;
import android.net.wifi.aware.WifiAwareManager;
import android.net.wifi.aware.WifiAwareSession;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * Wi-Fi Aware pairing as subscriber and pairing initiator (Android 14+).
 *
 * Subscribes with a pairing config, sends a bootstrapping request to the first
 * publisher that supports pairing setup, then starts PASN pairing with the PIN.
 * After pairing it can request a datapath secured with the pairing key and
 * send one UDP datagram to the peer. Every step is logged under the tag "WAPair".
 */
@RequiresApi(api = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
public class WifiAwarePairing {
    private static final String TAG = "WAPair";

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private WifiAwareSession awareSession;
    private SubscribeDiscoverySession subscribeSession;
    private PeerHandle peer;
    private boolean bootstrapSent;
    private boolean ndpAfterPairing;
    private int udpPort;
    /** "pasn": NCS-PK-PASN-128 config, "open": no security config, "sk": NCS-SK-128 passphrase. */
    private String ndpSecurity = "open";
    private String ndpPassphrase;
    private boolean verificationEnabled = true;

    /** Pairing verification in the subscribe config. Call before start(). */
    public void setVerificationEnabled(boolean enabled) {
        verificationEnabled = enabled;
    }
    private boolean ndpAfterVerification;

    /** Request the NDP after pairing verification instead of after setup. Call before start(). */
    public void setNdpAfterVerification(boolean enabled) {
        ndpAfterVerification = enabled;
    }
    private ConnectivityManager.NetworkCallback networkCallback;
    private volatile boolean udpSent;

    public WifiAwarePairing(Context context) {
        this.context = context.getApplicationContext();
    }

    /**
     * @param serviceName     NAN service name, e.g. "_ESP-Demo._udp"
     * @param pin             PIN shown by the publisher, used as the PASN password
     * @param alias           name to store the paired peer under
     * @param localMethods    AwarePairingConfig.PAIRING_BOOTSTRAPPING_* bitmap to advertise
     * @param requestMethod   AwarePairingConfig.PAIRING_BOOTSTRAPPING_* method to request
     * @param resetPaired     forget all paired devices first
     */
    @SuppressLint("MissingPermission")
    public void start(String serviceName, String pin, String alias, int localMethods,
                      int requestMethod, boolean resetPaired, boolean ndp, int port,
                      String ndpSec, String passphrase) {
        ndpSecurity = ndpSec == null ? "open" : ndpSec;
        ndpPassphrase = passphrase;
        ndpAfterPairing = ndp;
        udpPort = port;
        WifiAwareManager manager = context.getSystemService(WifiAwareManager.class);
        if (manager == null || !manager.isAvailable()) {
            Log.e(TAG, "Wi-Fi Aware not available");
            return;
        }
        Characteristics ch = manager.getCharacteristics();
        Log.i(TAG, "pairingSupported=" + (ch != null && ch.isAwarePairingSupported())
                + " pairingCiphers=0x" + Integer.toHexString(ch == null ? 0 : ch.getSupportedPairingCipherSuites()));
        if (resetPaired) {
            manager.resetPairedDevices();
            Log.i(TAG, "Paired devices reset");
        }
        stop();
        manager.attach(new AttachCallback() {
            @Override
            public void onAttached(WifiAwareSession session) {
                Log.i(TAG, "Attached");
                awareSession = session;
                subscribe(serviceName, pin, alias, localMethods, requestMethod);
            }

            @Override
            public void onAttachFailed() {
                Log.e(TAG, "Attach failed");
            }
        }, handler);
    }

    @SuppressLint("MissingPermission")
    private void subscribe(String serviceName, String pin, String alias, int localMethods,
                           int requestMethod) {
        AwarePairingConfig pairingConfig = new AwarePairingConfig.Builder()
                .setPairingSetupEnabled(true)
                .setPairingCacheEnabled(true)
                .setPairingVerificationEnabled(verificationEnabled)
                .setBootstrappingMethods(localMethods)
                .build();
        SubscribeConfig config = new SubscribeConfig.Builder()
                .setServiceName(serviceName)
                .setSubscribeType(SubscribeConfig.SUBSCRIBE_TYPE_ACTIVE)
                .setPairingConfig(pairingConfig)
                .build();
        Log.i(TAG, "Subscribing to " + serviceName + " localMethods=0x"
                + Integer.toHexString(localMethods) + " requestMethod=0x"
                + Integer.toHexString(requestMethod) + " verification=" + verificationEnabled);

        awareSession.subscribe(config, new DiscoverySessionCallback() {
            @Override
            public void onSubscribeStarted(@NonNull SubscribeDiscoverySession session) {
                Log.i(TAG, "Subscribe started");
                subscribeSession = session;
            }

            @Override
            public void onSessionConfigFailed() {
                Log.e(TAG, "Subscribe config failed");
            }

            @Override
            public void onServiceDiscovered(@NonNull ServiceDiscoveryInfo info) {
                AwarePairingConfig pc = info.getPairingConfig();
                byte[] ssi = info.getServiceSpecificInfo();
                Log.i(TAG, "Discovered peer=" + info.getPeerHandle().hashCode()
                        + " ssiLen=" + (ssi == null ? 0 : ssi.length)
                        + " cipher=" + info.getPeerCipherSuite()
                        + " pairedAlias=" + info.getPairedAlias()
                        + " pairing=" + (pc == null ? "none" : "setup=" + pc.isPairingSetupEnabled()
                        + " cache=" + pc.isPairingCacheEnabled()
                        + " verify=" + pc.isPairingVerificationEnabled()
                        + " methods=0x" + Integer.toHexString(pc.getBootstrappingMethods())));
                if (bootstrapSent || subscribeSession == null) {
                    return;
                }
                if (pc == null || !pc.isPairingSetupEnabled()) {
                    Log.w(TAG, "Peer does not advertise pairing setup");
                    return;
                }
                if (info.getPairedAlias() != null) {
                    Log.i(TAG, "Peer already paired as " + info.getPairedAlias());
                    return;
                }
                peer = info.getPeerHandle();
                bootstrapSent = true;
                Log.i(TAG, "Bootstrapping request, method=0x" + Integer.toHexString(requestMethod));
                subscribeSession.initiateBootstrappingRequest(peer, requestMethod);
            }

            @Override
            public void onBootstrappingSucceeded(@NonNull PeerHandle peerHandle, int method) {
                Log.i(TAG, "Bootstrapping succeeded, method=0x" + Integer.toHexString(method)
                        + ". Pairing request, cipher=NCS-PK-PASN-128");
                subscribeSession.initiatePairingRequest(peerHandle, alias,
                        Characteristics.WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_128, pin);
            }

            @Override
            public void onBootstrappingFailed(@NonNull PeerHandle peerHandle) {
                Log.e(TAG, "Bootstrapping failed");
                bootstrapSent = false;
            }

            @Override
            public void onPairingSetupSucceeded(@NonNull PeerHandle peerHandle, @NonNull String a) {
                Log.i(TAG, "PAIRING SETUP SUCCEEDED alias=" + a);
                if (ndpAfterPairing && !ndpAfterVerification) {
                    handler.postDelayed(() -> requestDatapath(peerHandle), 1000);
                } else if (ndpAfterPairing) {
                    Log.i(TAG, "Waiting for pairing verification before the NDP request");
                }
            }

            @Override
            public void onPairingSetupFailed(@NonNull PeerHandle peerHandle) {
                Log.e(TAG, "PAIRING SETUP FAILED");
            }

            @Override
            public void onPairingVerificationSucceed(@NonNull PeerHandle peerHandle, @NonNull String a) {
                Log.i(TAG, "PAIRING VERIFICATION SUCCEEDED alias=" + a);
                if (ndpAfterPairing && ndpAfterVerification) {
                    handler.postDelayed(() -> requestDatapath(peerHandle), 1000);
                }
            }

            @Override
            public void onPairingVerificationFailed(@NonNull PeerHandle peerHandle) {
                Log.e(TAG, "PAIRING VERIFICATION FAILED");
            }

            @Override
            public void onPairingSetupRequestReceived(@NonNull PeerHandle peerHandle, int requestId) {
                Log.i(TAG, "Pairing setup request received, id=" + requestId);
            }

            @Override
            public void onMessageReceived(PeerHandle peerHandle, byte[] message) {
                Log.i(TAG, "Follow-up received, len=" + (message == null ? 0 : message.length));
            }

            @Override
            public void onServiceLost(@NonNull PeerHandle peerHandle, int reason) {
                Log.i(TAG, "Service lost, reason=" + reason);
            }

            @Override
            public void onSessionTerminated() {
                Log.w(TAG, "Subscribe session terminated");
                subscribeSession = null;
            }
        }, handler);
    }

    /** Requests an NDP to the paired peer, secured with NCS-PK-PASN-128 (key from pairing). */
    private void requestDatapath(PeerHandle peerHandle) {
        if (subscribeSession == null) {
            Log.e(TAG, "NDP: subscribe session is gone");
            return;
        }
        WifiAwareNetworkSpecifier specifier;
        try {
            WifiAwareNetworkSpecifier.Builder b =
                    new WifiAwareNetworkSpecifier.Builder(subscribeSession, peerHandle);
            if ("pasn".equals(ndpSecurity)) {
                b.setDataPathSecurityConfig(new WifiAwareDataPathSecurityConfig.Builder(
                        Characteristics.WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_128).build());
            } else if ("sk".equals(ndpSecurity)) {
                b.setDataPathSecurityConfig(new WifiAwareDataPathSecurityConfig.Builder(
                        Characteristics.WIFI_AWARE_CIPHER_SUITE_NCS_SK_128)
                        .setPskPassphrase(ndpPassphrase).build());
            }
            specifier = b.build();
        } catch (RuntimeException e) {
            Log.e(TAG, "NDP: cannot build specifier: " + e);
            return;
        }
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
                .setNetworkSpecifier(specifier)
                .build();
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        udpSent = false;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(@NonNull Network network) {
                Log.i(TAG, "NDP AVAILABLE network=" + network);
            }

            @Override
            public void onLinkPropertiesChanged(@NonNull Network network, @NonNull LinkProperties lp) {
                Log.i(TAG, "NDP link: iface=" + lp.getInterfaceName() + " addrs=" + lp.getLinkAddresses());
            }

            @Override
            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities nc) {
                if (!(nc.getTransportInfo() instanceof WifiAwareNetworkInfo)) {
                    return;
                }
                WifiAwareNetworkInfo info = (WifiAwareNetworkInfo) nc.getTransportInfo();
                Inet6Address peerIp = info.getPeerIpv6Addr();
                Log.i(TAG, "NDP peer ipv6=" + peerIp + " port=" + info.getPort()
                        + " proto=" + info.getTransportProtocol()
                        + " channels=" + info.getChannelInfoList());
                if (peerIp != null && !udpSent) {
                    udpSent = true;
                    int port = info.getPort() > 0 ? info.getPort() : udpPort;
                    new Thread(() -> udpEcho(network, peerIp, port)).start();
                }
            }

            @Override
            public void onUnavailable() {
                Log.e(TAG, "NDP UNAVAILABLE (request failed or timed out)");
            }

            @Override
            public void onLost(@NonNull Network network) {
                Log.w(TAG, "NDP LOST");
            }
        };
        Log.i(TAG, "NDP request, security=" + ndpSecurity);
        try {
            cm.requestNetwork(request, networkCallback, 30000);
        } catch (RuntimeException e) {
            Log.e(TAG, "NDP: requestNetwork failed: " + e);
            networkCallback = null;
        }
    }

    private void udpEcho(Network network, Inet6Address peerIp, int port) {
        try (DatagramSocket socket = new DatagramSocket()) {
            network.bindSocket(socket);
            socket.setSoTimeout(3000);
            byte[] out = "hello from android".getBytes(StandardCharsets.UTF_8);
            for (int i = 1; i <= 3; i++) {
                socket.send(new DatagramPacket(out, out.length, new InetSocketAddress(peerIp, port)));
                Log.i(TAG, "UDP sent to [" + peerIp.getHostAddress() + "]:" + port + " try " + i);
                try {
                    byte[] buf = new byte[256];
                    DatagramPacket in = new DatagramPacket(buf, buf.length);
                    socket.receive(in);
                    Log.i(TAG, "UDP REPLY: " + new String(buf, 0, in.getLength(), StandardCharsets.UTF_8));
                    return;
                } catch (java.net.SocketTimeoutException e) {
                    Log.w(TAG, "UDP no reply, try " + i);
                }
            }
            Log.e(TAG, "UDP FAILED: no reply");
        } catch (Exception e) {
            Log.e(TAG, "UDP error: " + e);
        }
    }

    public void stop() {
        if (networkCallback != null) {
            try {
                context.getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networkCallback);
            } catch (RuntimeException e) {
                // already released
            }
            networkCallback = null;
        }
        bootstrapSent = false;
        peer = null;
        if (subscribeSession != null) {
            subscribeSession.close();
            subscribeSession = null;
        }
        if (awareSession != null) {
            awareSession.close();
            awareSession = null;
        }
    }
}
