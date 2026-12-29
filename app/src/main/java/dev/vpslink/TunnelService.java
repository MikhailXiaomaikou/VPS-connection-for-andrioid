package dev.vpslink;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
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
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

public final class TunnelService extends VpnService {
    static final String STOP = "dev.vpslink.STOP";
    static final int OFF = 0, STARTING = 1, CHECKING = 2, ONLINE = 3, UNVERIFIED = 4;
    static volatile int state;
    static volatile long since, up, down;
    static volatile String message = "";
    private final Handler main = new Handler(Looper.getMainLooper());
    private Session current;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            finish("");
        } else if (current == null) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel("vpn", "VPN 连接", NotificationManager.IMPORTANCE_LOW));
            message = "";
            since = up = down = 0;
            state = STARTING;
            startForeground(1, notification("正在建立 VPN"));
            current = new Session(intent.getIntExtra("index", 0));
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
        if (current != null) current.cancel();
        current = null;
        state = OFF;
        since = up = down = 0;
    }

    @Override public void onRevoke() { main.post(() -> finish("VPN 授权已撤销，或其他 VPN 已启动。")); }
    @Override public void onDestroy() { release(); super.onDestroy(); }

    private final class Session extends Thread {
        final int index;
        volatile Process child;
        volatile boolean cancelled;

        Session(int index) { this.index = index; }

        void cancel() {
            cancelled = true;
            interrupt();
            if (child != null) child.destroyForcibly();
        }

        private void update(int value, String text) {
            main.post(() -> {
                if (current != this) return;
                if (value == CHECKING) since = SystemClock.elapsedRealtime();
                if (state != value) getSystemService(NotificationManager.class).notify(1, notification(text));
                message = text;
                state = value;
            });
        }

        @Override public void run() {
            String error = "读取节点失败，请重新导入配置。";
            File home = new File(getNoBackupFilesDir(), "run-" + System.nanoTime());
            String address = "vpslink-" + java.util.UUID.randomUUID();
            try {
                Profiles.Node node = new Vault(TunnelService.this).load().get(index);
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
                    VpnService.Builder builder = new VpnService.Builder().setSession("云渡").setMtu(1500)
                            .addAddress("198.18.0.1", 30).addRoute("0.0.0.0", 0)
                            .addDnsServer("198.18.0.2")
                            .addDisallowedApplication(getPackageName());
                    if (cancelled) return;
                    try (ParcelFileDescriptor tun = builder.establish()) {
                        if (tun == null) throw new IOException();
                        DataOutputStream output = new DataOutputStream(socket.getOutputStream());
                        socket.setFileDescriptorsForSend(new FileDescriptor[]{tun.getFileDescriptor()});
                        output.writeByte('T');
                        socket.setFileDescriptorsForSend(null);
                        byte[] data = node.json().getBytes(StandardCharsets.UTF_8);
                        output.writeInt(data.length);
                        output.write(data);
                        output.flush();
                    }
                    error = "隧道已停止，请重新连接。";
                    BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while (!cancelled && (line = in.readLine()) != null) {
                        if (line.equals("CONFIG")) {
                            error = "节点参数不完整或不受支持，请切换节点。";
                            break;
                        } else if (line.equals("TUN")) {
                            error = "内核无法接管 VPN，请重新连接。";
                            break;
                        } else if (line.equals("READY")) {
                            update(CHECKING, "VPN 已启动，正在验证节点");
                        } else if (line.startsWith("OK ")) {
                            update(ONLINE, "节点检测通过  ·  " + line.substring(3) + " ms");
                        } else if (line.equals("FAIL")) {
                            update(UNVERIFIED, "VPN 已启动，联网检测失败，正在重试");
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
