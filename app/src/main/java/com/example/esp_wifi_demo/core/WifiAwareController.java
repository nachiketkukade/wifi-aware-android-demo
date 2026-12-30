package com.example.esp_wifi_demo.core;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.wifi.aware.AttachCallback;
import android.net.wifi.aware.WifiAwareManager;
import android.net.wifi.aware.WifiAwareSession;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.RequiresApi;

import com.example.esp_wifi_demo.WifiAwareUdpClient;
import com.example.esp_wifi_demo.WifiAwareUdpServer;
import com.example.esp_wifi_demo.library.nan.NanServiceInfo;

import java.net.Inet6Address;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

@RequiresApi(api = Build.VERSION_CODES.Q)
public class WifiAwareController {
    private static final String TAG = "WifiAwareController";

    private static WifiAwareController instance;
    private final Context context;
    private final WifiAwareManager wifiAwareManager;
    private final ConnectivityManager connectivityManager;
    private final Handler mainHandler;

    private WifiAwareSession wifiAwareSession;
    private WifiAwareUdpClient.DiscoverUdpServer discoverUdpServer;
    private WifiAwareUdpClient.UdpConnect udpConnect;
    private WifiAwareUdpServer udpServer;

    private final List<NanServiceInfo> discoveredPeers = new ArrayList<>();
    private final Set<android.net.wifi.aware.PeerHandle> seenPeerHandles = new HashSet<>();

    private final List<WifiAwareStateListener> listeners = new CopyOnWriteArrayList<>();

    private String currentPassphrase;
    private String currentProtocol = WifiAwareUdpClient.DiscoverUdpServer.DEFAULT_PROTOCOL;

    public interface WifiAwareStateListener {
        void onDiscoveryStarted();
        void onDiscoveryFailed(String reason);
        void onPeerDiscovered(NanServiceInfo service);
        void onDiscoveryComplete(List<NanServiceInfo> services);

        void onConnecting(String instanceName);
        void onConnected(String instanceName, Inet6Address peerIpv6, int peerPort);
        void onConnectionFailed(String error);
        void onDisconnected();

        void onUdpMessageReceived(String message);
        void onMessageSent(String status);
        void onMessageSendFailed(String error);

        default void onServerStarted(String nanServiceName) { }
        default void onServerFailed(String reason) { }
        default void onServerClientConnected(Inet6Address peerIpv6) { }
        default void onServerClientDisconnected() { }
        default void onServerStopped() { }
    }

    private WifiAwareController(Context context) {
        this.context = context.getApplicationContext();
        this.wifiAwareManager = (WifiAwareManager) this.context.getSystemService(Context.WIFI_AWARE_SERVICE);
        this.connectivityManager = (ConnectivityManager) this.context.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.mainHandler = new Handler(Looper.getMainLooper());
    }

    public static synchronized WifiAwareController getInstance(Context context) {
        if (instance == null) {
            instance = new WifiAwareController(context);
        }
        return instance;
    }

    public void addListener(WifiAwareStateListener listener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeListener(WifiAwareStateListener listener) {
        listeners.remove(listener);
    }

    public List<NanServiceInfo> getDiscoveredPeers() {
        return new ArrayList<>(discoveredPeers);
    }

    public String getCurrentProtocol() {
        return currentProtocol;
    }

    public void startDiscovery(String passphrase) {
        startDiscovery(passphrase, WifiAwareUdpClient.DiscoverUdpServer.DEFAULT_SERVICE_TYPE,
                WifiAwareUdpClient.DiscoverUdpServer.DEFAULT_PROTOCOL);
    }

    public void startDiscovery(String passphrase, String serviceType, String protocol) {
        startDiscovery(passphrase, serviceType,
                WifiAwareUdpClient.DiscoverUdpServer.DEFAULT_SUBTYPE, protocol);
    }

    public void startDiscovery(String passphrase, String serviceType, String subtype,
                               String protocol) {
        this.currentPassphrase = passphrase;
        this.currentProtocol = protocol;
        discoveredPeers.clear();
        seenPeerHandles.clear();

        if (wifiAwareManager == null) {
            notifyDiscoveryFailed("WiFi Aware is not supported on this device");
            return;
        }

        String[] missing = WifiAwarePermissions.missing(context);
        if (missing.length > 0) {
            String reason = "Missing permissions: " + String.join(", ", missing)
                    + " (open the app and grant them)";
            Log.e(TAG, reason);
            notifyDiscoveryFailed(reason);
            return;
        }

        try {
            wifiAwareManager.attach(new AttachCallback() {
                @Override
                public void onAttached(WifiAwareSession session) {
                    super.onAttached(session);
                    wifiAwareSession = session;
                    Log.d(TAG, "WiFi Aware attached");

                    mainHandler.post(() -> startUdpServiceDiscovery(serviceType, subtype, protocol));
                }

                @Override
                public void onAttachFailed() {
                    super.onAttachFailed();
                    notifyDiscoveryFailed("WiFi Aware attach failed");
                }
            }, null, mainHandler);
        } catch (SecurityException e) {
            notifyDiscoveryFailed("Permission denied");
        }
    }

    private void startUdpServiceDiscovery(String serviceType, String subtype, String protocol) {
        discoverUdpServer = new WifiAwareUdpClient.DiscoverUdpServer(wifiAwareSession);

        discoverUdpServer.discover(serviceType, subtype, protocol, 120000,
                new WifiAwareUdpClient.DiscoverUdpServer.DiscoverCallback() {
            @Override
            public void onDiscoverStarted() {
                notifyDiscoveryStarted();
            }

            @Override
            public void onDiscoverFailed(String reason) {
                notifyDiscoveryFailed(reason);
            }

            @Override
            public void onServiceFound(NanServiceInfo service) {
                mainHandler.post(() -> {
                    if (!seenPeerHandles.contains(service.getPeerHandle())) {
                        seenPeerHandles.add(service.getPeerHandle());
                        discoveredPeers.add(service);
                        notifyPeerDiscovered(service);
                    }
                });
            }

            @Override
            public void onPeersDiscovered(List<NanServiceInfo> services) {
                notifyDiscoveryComplete(new ArrayList<>(discoveredPeers));
            }
        });
    }

    public void connectToPeer(String instanceName) {
        NanServiceInfo target = null;
        for (NanServiceInfo service : discoveredPeers) {
            if (instanceName.equals(service.getServiceName())) {
                target = service;
                break;
            }
        }

        if (target == null && !discoveredPeers.isEmpty()) {
            target = discoveredPeers.get(0);
        }

        if (target == null) {
            notifyConnectionFailed("No peers available to connect");
            return;
        }

        connectToPeer(target);
    }

    public void connectToPeer(NanServiceInfo service) {
        if (udpConnect != null) {
            // A second connect would replace udpConnect while the first one still owns
            // the NDP and the UDP socket, so sends would fail with "socket not ready".
            Log.w(TAG, "connectToPeer: already connecting or connected, ignored");
            return;
        }

        notifyConnecting(service.getServiceName());

        final WifiAwareUdpClient.UdpConnect connect = new WifiAwareUdpClient.UdpConnect(context);
        udpConnect = connect;

        if (currentPassphrase != null) {
            connect.getTransport().setPskPassphrase(currentPassphrase);
        }

        connect.connect(discoverUdpServer, service,
                new WifiAwareUdpClient.UdpConnect.UdpCallback() {

            @Override
            public void onConnected(Inet6Address peerIpv6, int peerPort) {
                notifyConnected(service.getServiceName(), peerIpv6, peerPort);
            }

            @Override
            public void onMessageReceived(String message) {
                notifyUdpMessageReceived(message);
            }

            @Override
            public void onError(String error) {
                releaseConnect(connect);
                notifyConnectionFailed(error);
            }

            @Override
            public void onDisconnected() {
                releaseConnect(connect);
                notifyDisconnected();
            }
        });
    }

    /** Drops a finished connection so a new connect is allowed. */
    private void releaseConnect(WifiAwareUdpClient.UdpConnect connect) {
        mainHandler.post(() -> {
            if (udpConnect == connect) {
                udpConnect = null;
                connect.release();
            }
        });
    }

    public void runIperf(WifiAwareUdpClient.UdpConnect.IperfListener listener) {
        if (udpConnect == null) {
            listener.onLine("Not connected");
            listener.onComplete(false);
            return;
        }
        boolean tcp = currentProtocol != null && currentProtocol.equalsIgnoreCase("TCP");
        udpConnect.runIperf(tcp, listener);
    }

    public void sendTcpMessage(String message) {
        if (udpConnect != null) {
            udpConnect.sendTcpMessage(message, new WifiAwareUdpClient.UdpConnect.UdpCallback() {
                @Override
                public void onConnected(Inet6Address peerIpv6, int peerPort) { }
                @Override
                public void onMessageReceived(String msg) {
                    notifyMessageSent(msg);
                }
                @Override
                public void onError(String error) {
                    notifyMessageSendFailed(error);
                }
                @Override
                public void onDisconnected() { }
            });
        } else {
            notifyMessageSendFailed("Not connected");
        }
    }

    public void sendUdpMessage(String message) {
        if (udpConnect != null) {
            udpConnect.sendUdpMessage(message, new WifiAwareUdpClient.UdpConnect.UdpCallback() {
                @Override
                public void onConnected(Inet6Address peerIpv6, int peerPort) { }
                @Override
                public void onMessageReceived(String msg) { } // Handled by main receive loop
                @Override
                public void onError(String error) {
                    notifyMessageSendFailed(error);
                }
                @Override
                public void onDisconnected() { }
            });
        } else {
            notifyMessageSendFailed("Not connected");
        }
    }

    public boolean isServerRunning() {
        return udpServer != null;
    }

    /**
     * Publish a UDP echo server. Received datagrams go to onUdpMessageReceived().
     *
     * @param passphrase NDP passphrase, or null for an open datapath
     */
    public void startServer(String passphrase, String serviceType, String subtype, String protocol,
                            String instanceName, int port) {
        if (udpServer != null) {
            Log.w(TAG, "startServer: server already running, ignored");
            return;
        }
        if (wifiAwareManager == null) {
            notifyServerFailed("WiFi Aware is not supported on this device");
            return;
        }
        String[] missing = WifiAwarePermissions.missing(context);
        if (missing.length > 0) {
            notifyServerFailed("Missing permissions: " + String.join(", ", missing)
                    + " (open the app and grant them)");
            return;
        }
        if (wifiAwareSession != null) {
            startUdpServer(passphrase, serviceType, subtype, protocol, instanceName, port);
            return;
        }
        try {
            wifiAwareManager.attach(new AttachCallback() {
                @Override
                public void onAttached(WifiAwareSession session) {
                    wifiAwareSession = session;
                    startUdpServer(passphrase, serviceType, subtype, protocol, instanceName, port);
                }

                @Override
                public void onAttachFailed() {
                    notifyServerFailed("WiFi Aware attach failed");
                }
            }, null, mainHandler);
        } catch (SecurityException e) {
            notifyServerFailed("Permission denied");
        }
    }

    private void startUdpServer(String passphrase, String serviceType, String subtype,
                                String protocol, String instanceName, int port) {
        final WifiAwareUdpServer server = new WifiAwareUdpServer(context, wifiAwareSession);
        udpServer = server;
        server.start(serviceType, subtype, protocol, instanceName, port, passphrase,
                new WifiAwareUdpServer.ServerCallback() {
            @Override
            public void onStarted(String nanServiceName) {
                post(l -> l.onServerStarted(nanServiceName));
            }

            @Override
            public void onStartFailed(String reason) {
                mainHandler.post(() -> {
                    if (udpServer == server) udpServer = null;
                });
                notifyServerFailed(reason);
            }

            @Override
            public void onClientConnected(Inet6Address peerIpv6) {
                post(l -> l.onServerClientConnected(peerIpv6));
            }

            @Override
            public void onClientDisconnected() {
                post(WifiAwareStateListener::onServerClientDisconnected);
            }

            @Override
            public void onMessageReceived(String message) {
                notifyUdpMessageReceived(message);
            }

            @Override
            public void onStopped() {
                post(WifiAwareStateListener::onServerStopped);
            }
        });
    }

    public void stopServer() {
        if (udpServer != null) {
            WifiAwareUdpServer server = udpServer;
            udpServer = null;
            server.stop();
        }
    }

    public void disconnect() {
        Log.d(TAG, "disconnect: Starting cleanup...");

        stopServer();

        if (connectivityManager != null) {
            connectivityManager.bindProcessToNetwork(null);
        }

        if (udpConnect != null) {
            udpConnect.release();
            udpConnect = null;
        }

        if (discoverUdpServer != null) {
            discoverUdpServer.stop();
            discoverUdpServer = null;
        }

        if (wifiAwareSession != null) {
            wifiAwareSession.close();
            wifiAwareSession = null;
        }

        discoveredPeers.clear();
        seenPeerHandles.clear();

        notifyDisconnected();
    }

    // --- Notification Helpers (running on main thread) ---

    private void post(java.util.function.Consumer<WifiAwareStateListener> event) {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) event.accept(listener);
        });
    }

    private void notifyServerFailed(String reason) {
        Log.e(TAG, "Server failed: " + reason);
        post(l -> l.onServerFailed(reason));
    }

    private void notifyDiscoveryStarted() {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) listener.onDiscoveryStarted();
        });
    }

    private void notifyDiscoveryFailed(String reason) {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) listener.onDiscoveryFailed(reason);
        });
    }

    private void notifyPeerDiscovered(NanServiceInfo service) {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) listener.onPeerDiscovered(service);
        });
    }

    private void notifyDiscoveryComplete(List<NanServiceInfo> services) {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) listener.onDiscoveryComplete(services);
        });
    }

    private void notifyConnecting(String instanceName) {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) listener.onConnecting(instanceName);
        });
    }

    private void notifyConnected(String instanceName, Inet6Address peerIpv6, int peerPort) {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) listener.onConnected(instanceName, peerIpv6, peerPort);
        });
    }

    private void notifyConnectionFailed(String error) {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) listener.onConnectionFailed(error);
        });
    }

    private void notifyDisconnected() {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) listener.onDisconnected();
        });
    }

    private void notifyUdpMessageReceived(String message) {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) listener.onUdpMessageReceived(message);
        });
    }

    private void notifyMessageSent(String status) {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) listener.onMessageSent(status);
        });
    }

    private void notifyMessageSendFailed(String error) {
        mainHandler.post(() -> {
            for (WifiAwareStateListener listener : listeners) listener.onMessageSendFailed(error);
        });
    }
}
