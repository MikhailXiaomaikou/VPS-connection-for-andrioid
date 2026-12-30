package dev.vpslink;

import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static android.net.NetworkCapabilities.*;

/** Track one system-selected physical uplink. Do not pick whichever
 * network happened to send its capabilities most recently. */
final class Uplink extends ConnectivityManager.NetworkCallback {
    static final class Path {
        final long generation;
        final Network network;
        final String name;
        final boolean offline;

        Path(long generation, Network network, String name, boolean offline) {
            this.generation = generation;
            this.network = network;
            this.name = name;
            this.offline = offline;
        }

        Network[] underlying() {
            if (offline) return new Network[0];
            return network == null ? null : new Network[]{network};
        }

        void write(DataOutputStream out) throws IOException {
            out.writeLong(generation);
            out.writeLong(offline ? -1 : network == null ? 0 : network.getNetworkHandle());
            out.flush();
        }
    }

    // One writer for the lifetime of the ready tunnel. Never wait for a core
    // heartbeat to publish a handover, and never write on the UI thread.
    final class Commands {
        private final ExecutorService writer = Executors.newSingleThreadExecutor();
        private final DataOutputStream output;
        private final Runnable failed;

        Commands(DataOutputStream output, Runnable failed) {
            this.output = output;
            this.failed = failed;
        }

        void changed() { post(path, false); }
        void check() { post(path, true); }

        private synchronized void post(Path selected, boolean check) {
            if (writer.isShutdown()) return;
            writer.execute(() -> {
                if (selected != path || (check && selected.offline)) return;
                try {
                    if (check) {
                        output.writeLong(-1);
                        output.writeLong(selected.generation);
                        output.flush();
                    } else selected.write(output);
                } catch (IOException broken) {
                    // An incomplete control frame cannot safely be retried.
                    synchronized (this) {
                        if (writer.isShutdown()) return;
                        writer.shutdownNow();
                    }
                    failed.run();
                }
            });
        }

        synchronized void close() { writer.shutdownNow(); }
    }

    private final Runnable onChange;
    private ConnectivityManager manager;
    private Network pending;
    private boolean closed;
    enum Validation { UNKNOWN, VALIDATED, CAPTIVE, UNCONFIRMED }
    // Validation changes alone must not disconnect live sockets.
    Validation validation = Validation.UNKNOWN;
    volatile Path path = new Path(0, null, "默认网络", false);

    Uplink(Runnable onChange) {
        this.onChange = onChange;
    }

    static NetworkRequest physicalInternet() {
        return new NetworkRequest.Builder()
                .addCapability(NET_CAPABILITY_INTERNET)
                .addCapability(NET_CAPABILITY_NOT_VPN)
                .build();
    }

    void start(ConnectivityManager cm, Handler handler) {
        try {
            // Some systems deliver the VPN itself to the default callback
            // even for its excluded UID. It then never sees physical handovers.
            // Match a single best network without bringing up a second radio.
            if (Build.VERSION.SDK_INT >= 31) {
                cm.registerBestMatchingNetworkCallback(physicalInternet(), this, handler);
            } else {
                cm.registerDefaultNetworkCallback(this, handler);
            }
            manager = cm;
            Network current = cm.getActiveNetwork();
            if (current != null) {
                onAvailable(current);
                onCapabilitiesChanged(current, cm.getNetworkCapabilities(current));
            } else {
                select(null, "等待网络");
            }
        } catch (RuntimeException ignored) {
            // If callbacks are unavailable, inherit the platform default as before.
        }
    }

    @Override public void onAvailable(Network network) {
        pending = network;
        // Android 9+ follows this with the capabilities. Never synchronously query
        // a possibly outdated ConnectivityManager snapshot inside this callback.
    }

    @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
        if (closed || !network.equals(pending) || caps == null
                || caps.hasTransport(TRANSPORT_VPN) || !caps.hasCapability(NET_CAPABILITY_INTERNET)) return;
        validation = caps.hasCapability(NET_CAPABILITY_CAPTIVE_PORTAL) ? Validation.CAPTIVE
                : caps.hasCapability(NET_CAPABILITY_VALIDATED) ? Validation.VALIDATED : Validation.UNCONFIRMED;
        String label = caps.hasTransport(TRANSPORT_CELLULAR) ? "移动数据"
                : caps.hasTransport(TRANSPORT_WIFI) ? "Wi-Fi" : "网络";
        select(network, label);
    }

    @Override public void onLost(Network network) {
        if (closed) return;
        if (network.equals(pending)) pending = null;
        if (network.equals(path.network)) select(null, "等待网络");
    }

    private void select(Network network, String name) {
        if (network == null) validation = Validation.UNKNOWN;
        if (Objects.equals(network, path.network) && name.equals(path.name)) return;
        path = new Path(path.generation + 1, network, name, network == null);
        onChange.run();
    }

    void close() {
        closed = true;
        if (manager != null) {
            try { manager.unregisterNetworkCallback(this); }
            catch (IllegalArgumentException ignored) { }
            manager = null;
        }
    }
}
