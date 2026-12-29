package dev.vpslink;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.VpnService;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

public final class TunnelService extends VpnService {
    static final String STOP = "dev.vpslink.STOP";
    static final int OFF = 0, STARTING = 1, CHECKING = 2, ONLINE = 3, UNVERIFIED = 4;
    static final int WAITING = 5, RECONNECTING = 6;
    static volatile int state;
    static volatile long since, up, down;
    static volatile String message = "";
    // Only the main thread publishes or reads these session diagnostics.
    static Diagnostics latestReport, lastFailure;
    static boolean inspecting;
    private static Runnable requestCheck;

    static boolean canCheck() {
        return requestCheck != null && !inspecting && (state == ONLINE || state == UNVERIFIED);
    }

    static void recheck() {
        if (canCheck()) requestCheck.run();
    }
    private static volatile String updateSocket;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Session current;

    static UpdateFeed.Route updateRoute() {
        // Take one snapshot per operation. Do not switch to direct access
        // halfway through a VPN request, even if the user disconnects.
        if (state == OFF) return UpdateFeed::direct;
        String socketName = updateSocket;
        return address -> {
            if (socketName == null) throw new IOException();
            LocalSocket socket = new LocalSocket();
            boolean opened = false;
            try {
                socket.connect(new LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT));
                if (socket.getPeerCredentials().getUid() != android.os.Process.myUid())
                    throw new IOException();
                socket.setSoTimeout(45000);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                out.writeUTF(address);
                out.flush();
                InputStream response = socket.getInputStream();
                if (response.read() != 1) throw new IOException();
                opened = true;
                return new FilterInputStream(response) {
                    @Override public void close() throws IOException { socket.close(); }
                };
            } finally {
                if (!opened) socket.close();
            }
        };
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            finish("");
        } else if (current == null) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel("vpn", "VPN 连接", NotificationManager.IMPORTANCE_LOW));
            message = "";
            latestReport = lastFailure = null;
            inspecting = true;
            since = up = down = 0;
            state = STARTING;
            startForeground(1, notification("正在建立 VPN"));
            current = new Session(intent.getIntExtra("index", 0));
            current.uplink.start(getSystemService(ConnectivityManager.class), main);
            current.start();
        }
        return START_NOT_STICKY;
    }

    private Notification notification(String text) {
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, TunnelService.class).setAction(STOP), flags);
        return new Notification.Builder(this, "vpn").setSmallIcon(R.drawable.notice)
                .setContentTitle("云渡 · 全局代理").setContentText(text).setContentIntent(open)
                .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .addAction(new Notification.Action.Builder(null, "断开", stop).build()).build();
    }

    private void finish(String error) {
        release();
        message = error;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void release() {
        updateSocket = null;
        requestCheck = null;
        inspecting = false;
        if (current != null) current.cancel();
        current = null;
        state = OFF;
        since = up = down = 0;
    }

    @Override public void onRevoke() { main.post(() -> finish("VPN 授权已撤销，或其他 VPN 已启动。")); }
    @Override public void onDestroy() { release(); super.onDestroy(); }

    static String failureReason(int code) {
        switch (code) {
            case -1: return "地址解析失败";
            case -2: return "证书校验失败";
            case -3: return "连接被重置";
            case -4: return "连接超时";
            case -5: return "无法建立连接";
            case -6: return "连接提前关闭";
            case -7: return "连接被拒绝";
            case -8: return "网络不可达";
            case -9: return "IP 版本不兼容";
            default: return "两个检测站点均未连通";
        }
    }

    private final class Session extends Thread {
        final int index;
        volatile Process child;
        volatile boolean cancelled;
        final Uplink uplink = new Uplink(this::networkChanged);
        final AtomicLong requested = new AtomicLong(-1);
        String protocol;
        boolean wifiPassed, cellularPassed;
        boolean ready;

        Session(int index) { this.index = index; }

        void cancel() {
            uplink.close();
            cancelled = true;
            interrupt();
            if (child != null) child.destroyForcibly();
        }

        // All status and Android network changes are serialized on the main thread.
        private void update(int value, String text) {
            if (state != value || !message.equals(text))
                getSystemService(NotificationManager.class).notify(1, notification(text));
            message = text;
            state = value;
        }

        private void networkChanged() {
            if (current != this || !ready) return;
            Uplink.Path path = uplink.path;
            latestReport = null;
            inspecting = !path.offline;
            try { setUnderlyingNetworks(path.underlying()); }
            catch (RuntimeException ignored) { /* VPN may have just been revoked. */ }
            if (path.offline) update(WAITING, "网络已断开，恢复后将自动重连");
            else update(RECONNECTING, path.name + "  ·  正在重新连接节点");
        }

        private void started(Uplink.Path initial, String address) {
            if (current != this) return;
            updateSocket = address;
            ready = true;
            requestCheck = () -> {
                inspecting = true;
                requested.set(uplink.path.generation);
            };
            since = SystemClock.elapsedRealtime();
            if (initial != uplink.path || initial.offline) networkChanged();
            else update(CHECKING, initial.name + "  ·  正在验证节点");
        }

        private void probe(Diagnostics.Result result) {
            Uplink.Path path = uplink.path;
            if (current != this || !ready || path.offline || path.generation != result.generation) return;
            inspecting = false;
            boolean wifi = path.name.equals("Wi-Fi"), cellular = path.name.equals("移动数据");
            latestReport = new Diagnostics(result, path.name, uplink.validation, protocol,
                    (cellular && wifiPassed) || (wifi && cellularPassed));
            if (result.delay > 0) {
                wifiPassed |= wifi;
                cellularPassed |= cellular;
                String status = result.delay >= 5000 ? "网页响应较慢" : "网页检测通过";
                update(ONLINE, path.name + "  ·  " + status + "  ·  " + result.delay + " ms");
            } else {
                lastFailure = latestReport;
                update(UNVERIFIED, path.name + "  ·  " + latestReport.summary() + "，正在重试");
            }
        }

        @Override public void run() {
            String error = "读取节点失败，请重新导入配置。";
            File home = new File(getNoBackupFilesDir(), "run-" + System.nanoTime());
            String address = "vpslink-" + java.util.UUID.randomUUID();
            try {
                Profiles.Node node = new Vault(TunnelService.this).load().get(index);
                protocol = node.type;
                if (cancelled) return;
                error = "无法启动内核，请检查手机架构或重新安装。";
                if (!home.mkdir()) throw new IOException();
                String core = getApplicationInfo().nativeLibraryDir + "/liblink.so";
                child = new ProcessBuilder(core, address).directory(home)
                        .redirectError(new File("/dev/null")).start();
                if (cancelled) return;
                try (BufferedReader stdout = new BufferedReader(new InputStreamReader(
                        child.getInputStream(), StandardCharsets.UTF_8))) {
                    if (!"LISTEN".equals(stdout.readLine())) throw new IOException();
                }
                if (cancelled) return;
                try (LocalSocket socket = new LocalSocket()) {
                    socket.connect(new LocalSocketAddress(address, LocalSocketAddress.Namespace.ABSTRACT));
                    if (socket.getPeerCredentials().getUid() != android.os.Process.myUid())
                        throw new IOException();
                    socket.setSoTimeout(15000);
                    error = "无法建立 VPN，请检查系统授权或关闭其他 VPN。";
                    Uplink.Path initial = uplink.path;
                    VpnService.Builder builder = new VpnService.Builder().setSession("云渡").setMtu(1280)
                            .setUnderlyingNetworks(initial.underlying())
                            .addAddress("198.18.0.1", 30).addRoute("0.0.0.0", 0)
                            .addDnsServer("198.18.0.2")
                            .addDisallowedApplication(getPackageName());
                    if (cancelled) return;
                    DataOutputStream output = new DataOutputStream(socket.getOutputStream());
                    try (ParcelFileDescriptor tun = builder.establish()) {
                        if (tun == null) throw new IOException();
                        socket.setFileDescriptorsForSend(new FileDescriptor[]{tun.getFileDescriptor()});
                        output.writeByte('T');
                        socket.setFileDescriptorsForSend(null);
                        byte[] data = node.json().getBytes(StandardCharsets.UTF_8);
                        output.writeInt(data.length);
                        output.write(data);
                        initial.write(output);
                    }
                    error = "隧道已停止，请重新连接。";
                    BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    Uplink.Path sentPath = initial;
                    while (!cancelled && (line = in.readLine()) != null) {
                        // The core sends a heartbeat every second even when offline. This
                        // lets one worker own all writes and coalesce quick handovers.
                        Uplink.Path latest = uplink.path;
                        if (sentPath != latest) {
                            latest.write(output);
                            sentPath = latest;
                        }
                        if (requested.getAndSet(-1) == latest.generation && !latest.offline) {
                            output.writeLong(-1);
                            output.writeLong(latest.generation);
                            output.flush();
                        }
                        if (line.equals("CONFIG")) {
                            error = "节点参数不完整或不受支持，请切换节点。";
                            break;
                        } else if (line.equals("TUN")) {
                            error = "内核无法接管 VPN，请重新连接。";
                            break;
                        } else if (line.equals("READY")) {
                            main.post(() -> started(initial, address));
                        } else if (line.startsWith("CHECK ")) {
                            long generation = Long.parseLong(line.substring(6));
                            main.post(() -> {
                                if (current == this && uplink.path.generation == generation) inspecting = true;
                            });
                        } else if (line.startsWith("PROBE ")) {
                            Diagnostics.Result result = Diagnostics.Result.parse(line);
                            if (result != null) main.post(() -> probe(result));
                        } else if (line.startsWith("STATS ")) {
                            String[] fields = line.split(" ");
                            long sent = Long.parseLong(fields[1]), received = Long.parseLong(fields[2]);
                            main.post(() -> {
                                if (current == this) { up = sent; down = received; }
                            });
                        }
                    }
                }
            } catch (Exception ignored) {
                // Never put native diagnostics, credentials, or endpoints in logs or notifications.
            } finally {
                if (child != null) child.destroyForcibly();
                new File(home, "cache.db").delete();
                home.delete();
                String reason = error;
                main.post(() -> { if (current == this) finish(reason); });
            }
        }
    }
}
