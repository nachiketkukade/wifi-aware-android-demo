package com.example.esp_wifi_demo;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.aware.PeerHandle;
import android.net.wifi.aware.PublishDiscoverySession;
import android.net.wifi.aware.WifiAwareNetworkInfo;
import android.net.wifi.aware.WifiAwareNetworkSpecifier;
import android.net.wifi.aware.WifiAwareSession;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import com.example.esp_wifi_demo.library.nan.NanManager;
import com.example.esp_wifi_demo.library.nan.NanServiceInfo;
import com.example.esp_wifi_demo.library.nan.NanUtilities;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * UDP echo server published over Wi-Fi Aware, matching the ESP udp_server example.
 *
 * Publishes "_<type>._<proto>", or "_<subtype>._sub._<type>._<proto>" with a subtype.
 * Answers an empty GSP follow-up with the SRV record (port, instance name), accepts
 * one NDP at a time as responder, and replies "OK: <msg>" to each datagram.
 */
@RequiresApi(api = Build.VERSION_CODES.Q)
public class WifiAwareUdpServer {
    private static final String TAG = "WifiAwareUdpServer";
    public static final String DEFAULT_INSTANCE_NAME = "Android UDP Server";
    public static final int DEFAULT_PORT = 3333;
    private static final int IPPROTO_UDP = 17;
    private static final int SRV_RESPONSE_MESSAGE_ID = 101;

    public interface ServerCallback {
        void onStarted(String nanServiceName);
        void onStartFailed(String reason);
        void onClientConnected(Inet6Address peerIpv6);
        void onClientDisconnected();
        void onMessageReceived(String message);
        void onStopped();
    }

    private final ConnectivityManager connectivityManager;
    private final WifiAwareSession session;
    private NanManager nanManager;
    private NanManager.RegistrationListener registrationListener;
    private PublishDiscoverySession publishSession;
    private ConnectivityManager.NetworkCallback networkCallback;
    private DatagramSocket udpSocket;
    private Thread receiveThread;
    private volatile boolean running;

    private String instanceName;
    private int port;
    private String passphrase;
    private ServerCallback callback;

    public WifiAwareUdpServer(Context context, WifiAwareSession session) {
        this.connectivityManager =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.session = session;
    }

    /** Builds "_<subtype>._sub._<type>._<proto>", or "_<type>._<proto>" without a subtype. */
    public static String nanServiceName(String serviceType, String subtype, String protocol) {
        String name = baseServiceName(serviceType, protocol);
        String sub = subtype == null ? "" : subtype.trim();
        return sub.isEmpty() ? name : underscore(sub) + "._sub." + name;
    }

    private static String baseServiceName(String serviceType, String protocol) {
        return underscore(serviceType) + "." + underscore(protocol).toLowerCase(java.util.Locale.US);
    }

    private static String underscore(String part) {
        String p = part.trim();
        return p.startsWith("_") ? p : "_" + p;
    }

    /**
     * @param passphrase NDP passphrase (8+ chars), or null for an open datapath
     */
    public void start(String serviceType, String subtype, String protocol, String instanceName,
                      int port, String passphrase, ServerCallback callback) {
        this.instanceName = instanceName;
        this.port = port;
        this.passphrase = passphrase;
        this.callback = callback;

        try {
            udpSocket = new DatagramSocket(null);
            udpSocket.setReuseAddress(true);
            udpSocket.bind(new InetSocketAddress(port));
        } catch (IOException e) {
            callback.onStartFailed("UDP port " + port + ": " + e.getMessage());
            return;
        }
        running = true;
        receiveThread = new Thread(this::receiveLoop, "udp-server");
        receiveThread.start();

        String nanName = nanServiceName(serviceType, subtype, protocol);
        NanServiceInfo info = new NanServiceInfo();
        info.setServiceType(baseServiceName(serviceType, protocol));
        info.setServiceName(instanceName);

        nanManager = new NanManager(session);
        registrationListener = new NanManager.RegistrationListener() {
            @Override
            public void onRegistrationFailed(NanServiceInfo serviceInfo, int errorCode) {
                stop();
                callback.onStartFailed(errorCode == NanManager.ERROR_PERMISSION_DENIED
                        ? "Nearby Wi-Fi devices permission missing" : "Publish failed: " + errorCode);
            }

            @Override
            public void onServiceRegistered(NanServiceInfo serviceInfo) {
                publishSession = (PublishDiscoverySession) nanManager.getSession(registrationListener);
                Log.i(TAG, "Publishing " + nanName + " (" + instanceName + ", port " + port
                        + ", secured=" + (passphrase != null && !passphrase.isEmpty())
                        + ", session=" + (publishSession != null) + ")");
                armResponder();
                callback.onStarted(nanName);
            }

            @Override
            public void onServiceUnregistered(NanServiceInfo serviceInfo) {
                Log.w(TAG, "Publish ended");
            }

            @Override
            public void onUnregistrationFailed(NanServiceInfo serviceInfo, int errorCode) { }

            @Override
            public void onServiceDiscoveredByPeer(PeerHandle peerHandle, byte[] ssi) {
                Log.i(TAG, "Subscriber matched our publish, peer=" + peerHandle.hashCode());
            }

            @Override
            public void onMessageReceived(PeerHandle peerHandle, byte[] message) {
                handleFollowUp(peerHandle, message);
            }
        };
        nanManager.registerService(info, nanName, passphrase, NanManager.PROTOCOL_NAN,
                registrationListener);
    }

    /* An empty GSP follow-up is an SRV query from a subscriber without NDPE. */
    private void handleFollowUp(PeerHandle peerHandle, byte[] message) {
        if (message == null || message.length != NanUtilities.SSI_HEADER_SIZE
                || !NanUtilities.isValidGspSsi(message)) {
            Log.d(TAG, "Ignoring follow-up (len=" + (message == null ? 0 : message.length) + ")");
            return;
        }
        byte[] srv = NanUtilities.createSrvRecordSsi(instanceName, port);
        if (publishSession != null && srv != null) {
            publishSession.sendMessage(peerHandle, SRV_RESPONSE_MESSAGE_ID, srv);
            Log.i(TAG, "SRV query received, sent port " + port);
        }
    }

    /* Accept an NDP from any subscriber of this publish. One at a time: a second
     * request with the same specifier would match the network already up. */
    private void armResponder() {
        if (!running || publishSession == null) {
            Log.w(TAG, "Responder not armed: running=" + running
                    + " session=" + (publishSession != null));
            return;
        }
        WifiAwareNetworkSpecifier.Builder spec = new WifiAwareNetworkSpecifier.Builder(publishSession);
        if (passphrase != null && !passphrase.isEmpty()) {
            spec.setPskPassphrase(passphrase);
            /* Port and protocol go in the NDP response SSI; only allowed when secured. */
            spec.setPort(port);
            spec.setTransportProtocol(IPPROTO_UDP);
        }
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
                .setNetworkSpecifier(spec.build())
                .build();

        Log.i(TAG, "Arming NDP responder: " + request);
        final ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            private boolean connected;

            @Override
            public void onAvailable(@NonNull Network network) {
                Log.i(TAG, "NDP available: " + network);
            }

            @Override
            public void onLinkPropertiesChanged(@NonNull Network network,
                                                @NonNull android.net.LinkProperties lp) {
                Log.d(TAG, "NDP link: " + lp.getInterfaceName() + " " + lp.getLinkAddresses());
            }

            @Override
            public void onCapabilitiesChanged(@NonNull Network network,
                                              @NonNull NetworkCapabilities caps) {
                WifiAwareNetworkInfo aware = (WifiAwareNetworkInfo) caps.getTransportInfo();
                Log.d(TAG, "NDP caps: " + caps);
                if (!connected && aware != null && aware.getPeerIpv6Addr() != null) {
                    connected = true;
                    Log.i(TAG, "NDP up, peer " + aware.getPeerIpv6Addr().getHostAddress());
                    callback.onClientConnected(aware.getPeerIpv6Addr());
                }
            }

            @Override
            public void onLost(@NonNull Network network) {
                Log.i(TAG, "NDP lost");
                releaseResponder(this);
                callback.onClientDisconnected();
                armResponder();
            }

            @Override
            public void onUnavailable() {
                Log.w(TAG, "NDP responder request unavailable");
                releaseResponder(this);
            }
        };
        networkCallback = cb;
        try {
            connectivityManager.requestNetwork(request, cb);
        } catch (RuntimeException e) {
            Log.e(TAG, "requestNetwork failed", e);
            networkCallback = null;
        }
    }

    private void releaseResponder(ConnectivityManager.NetworkCallback cb) {
        if (networkCallback == cb) {
            networkCallback = null;
        }
        try {
            connectivityManager.unregisterNetworkCallback(cb);
        } catch (IllegalArgumentException e) {
            // Already unregistered
        }
    }

    private void receiveLoop() {
        byte[] buf = new byte[1024];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                udpSocket.receive(packet);
                String msg = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                Log.d(TAG, "Received " + packet.getLength() + " bytes from " + packet.getAddress());
                callback.onMessageReceived(msg);

                byte[] reply = ("OK: " + msg).getBytes(StandardCharsets.UTF_8);
                udpSocket.send(new DatagramPacket(reply, reply.length, packet.getSocketAddress()));
            } catch (IOException e) {
                if (running) {
                    Log.e(TAG, "UDP error", e);
                }
            }
        }
    }

    public void stop() {
        if (!running && nanManager == null) {
            return;
        }
        running = false;
        if (networkCallback != null) {
            releaseResponder(networkCallback);
        }
        if (nanManager != null && registrationListener != null && publishSession != null) {
            nanManager.unregisterService(registrationListener);
        }
        nanManager = null;
        publishSession = null;
        if (udpSocket != null) {
            udpSocket.close();
        }
        if (receiveThread != null) {
            receiveThread.interrupt();
        }
        if (callback != null) {
            callback.onStopped();
        }
    }
}
