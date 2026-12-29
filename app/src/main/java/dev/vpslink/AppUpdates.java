package dev.vpslink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Foreground-only checks. No alarms, service, profile access, or automatic installation. */
final class AppUpdates {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    interface FeedSource { String fetch() throws IOException; }

    private final Activity activity;
    private final FeedSource source;
    private final SharedPreferences prefs;
    private final TextView action, banner;
    private final long installedCode;
    final String version;
    private UpdateFeed.Release next, ready;
    private boolean checking, manual, resumed, waitingForPermission;
    private AlertDialog progress;
    private Future<?> task;

    AppUpdates(Activity activity, TextView action, TextView banner) {
        this(activity, action, banner, () -> UpdateFeed.fetch(TunnelService.updateRoute()));
    }

    AppUpdates(Activity activity, TextView action, TextView banner, FeedSource source) {
        this.activity = activity;
        this.source = source;
        this.action = action;
        this.banner = banner;
        PackageInfo installed = UpdatePackage.installed(activity);
        installedCode = installed.getLongVersionCode();
        version = installed.versionName;
        prefs = activity.getSharedPreferences("updates", Context.MODE_PRIVATE);
        try {
            UpdateFeed.Release cached = UpdateFeed.parse(prefs.getString("feed", ""), Build.SUPPORTED_ABIS);
            if (cached.code > installedCode) next = cached;
        } catch (UpdateFeed.Invalid ignored) {
            // No cached result on first launch.
        }
        if (prefs.getLong("installed", 0) != installedCode) {
            UpdateProvider.apk(activity).delete();
            prefs.edit().putLong("installed", installedCode).apply();
        }
        action.setOnClickListener(v -> settings());
        banner.setOnClickListener(v -> settings());
        render();
    }

    void resume() {
        resumed = true;
        if (waitingForPermission) {
            waitingForPermission = false;
            if (activity.getPackageManager().canRequestPackageInstalls()) install();
            else toast("未授权安装。可随时点「版本更新」重试。");
        } else if (!checking && progress == null && ready == null
                && UpdateFeed.due(prefs.getBoolean("auto", true),
                    prefs.getLong("last", 0), System.currentTimeMillis())) {
            check(false);
        }
    }

    void pause() { resumed = false; }

    void destroy() {
        if (task != null) task.cancel(true);
        if (progress != null) progress.dismiss();
    }

    private boolean alive() { return !activity.isFinishing() && !activity.isDestroyed(); }

    private void render() {
        action.setText(checking ? "正在检查更新…" : "版本更新  ›");
        banner.setVisibility(next == null ? View.GONE : View.VISIBLE);
        if (next != null) banner.setText(ready == next ? "已下载云渡 " + next.name + "，点此安装  ›"
                : "发现新版本 " + next.name + "，点此查看  ›");
    }

    private void settings() {
        if (progress != null) return;
        Switch auto = new Switch(activity);
        auto.setText("启动时自动检查");
        auto.setChecked(prefs.getBoolean("auto", true));
        auto.setOnCheckedChangeListener((v, enabled) -> prefs.edit().putBoolean("auto", enabled).apply());
        int pad = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        auto.setPadding(pad, pad / 2, pad, pad / 2);
        String info = "当前版本 " + version + "。每 24 小时最多自动检查一次，可随时手动检查。\n\n开启 VPN 时经当前节点访问 GitHub，断开时直连。不会上传节点或订阅。";
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setView(auto)
                .setTitle(next == null ? "版本更新" : "云渡 " + next.name + " 可用")
                .setNegativeButton("关闭", null);
        UpdateFeed.Release shown = next;
        if (shown == null) {
            dialog.setPositiveButton("立即检查", (d, i) -> check(true))
                    .setNeutralButton("GitHub", (d, i) -> releases());
        } else {
            info = String.format(Locale.ROOT, "GitHub  ·  %s  ·  %.1f MB\n可保持 VPN 下载，安装时连接会中断。\n\n",
                    shown.abi, shown.size / 1048576.0) + info;
            dialog.setPositiveButton(ready == shown ? "安装更新" : "下载更新", (d, i) -> {
                // A background check can finish while this dialog is open.
                if (next != shown) settings();
                else if (ready == shown) install();
                else download(shown);
            }).setNeutralButton("重新检查", (d, i) -> check(true));
        }
        dialog.setMessage(info).show();
    }

    private void check(boolean explicit) {
        manual |= explicit;
        if (checking || progress != null) return;
        checking = true;
        render();
        prefs.edit().putLong("last", System.currentTimeMillis()).apply();
        task = IO.submit(() -> {
            try {
                String feed = source.fetch();
                UpdateFeed.Release release = UpdateFeed.parse(feed, Build.SUPPORTED_ABIS);
                activity.runOnUiThread(() -> {
                    if (!alive()) return;
                    prefs.edit().putString("feed", feed).apply();
                    if (release.code <= installedCode) next = null;
                    else if (ready != null && ready.code == release.code && ready.hash.equals(release.hash))
                        next = ready;
                    else next = release;
                    if (ready != next) ready = null;
                    finishCheck(null);
                });
            } catch (IOException | RuntimeException e) {
                activity.runOnUiThread(() -> finishCheck(e instanceof UpdateFeed.Invalid
                        ? "没有找到适合本机的有效更新。" : "无法连接 GitHub，请稍后重试。"));
            }
        });
    }

    private void finishCheck(String error) {
        if (!alive()) return;
        checking = false;
        render();
        if (manual && resumed) {
            if (error != null) problem(error);
            else if (next != null) settings();
            else toast("已是最新版本 " + version);
        }
        manual = false;
    }

    private void download(UpdateFeed.Release target) {
        if (checking || progress != null) {
            if (checking) toast("正在检查版本，请稍后重试");
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("下载云渡 " + target.name).setMessage("准备下载…")
                .setNegativeButton("取消", (d, i) -> cancelDownload()).create();
        dialog.setOnCancelListener(d -> cancelDownload());
        progress = dialog;
        dialog.show();
        task = IO.submit(() -> {
            try {
                UpdatePackage.download(activity.getApplicationContext(), target, percent ->
                        activity.runOnUiThread(() -> {
                            if (progress == dialog && alive()) dialog.setMessage(percent < 100
                                    ? "正在下载  " + percent + "%" : "正在核对安装包和签名…");
                        }));
                activity.runOnUiThread(() -> {
                    if (!finishDownload(dialog)) return;
                    ready = target;
                    render();
                    if (resumed) install();
                });
            } catch (IOException | RuntimeException e) {
                activity.runOnUiThread(() -> {
                    if (finishDownload(dialog) && resumed) problem(e instanceof UpdateFeed.Invalid
                            ? "安装包的大小、内容、版本或签名不匹配，已停止安装。"
                            : "下载失败，请检查网络和剩余空间后重试。");
                });
            }
        });
    }

    private void cancelDownload() {
        if (task != null) task.cancel(true);
        progress = null;
    }

    private boolean finishDownload(AlertDialog dialog) {
        if (progress != dialog || !alive()) return false;
        progress = null;
        dialog.dismiss();
        return true;
    }

    private void install() {
        if (ready == null || ready != next) return;
        if (!UpdateProvider.apk(activity).isFile()) {
            ready = null;
            render();
            toast("安装包缓存已被清除，请重新下载");
            return;
        }
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(activity).setTitle("允许云渡发起安装")
                    .setMessage("安装包已通过校验。请在系统设置中允许此来源，然后返回确认安装。安装后可关闭此权限。")
                    .setPositiveButton("去设置", (d, i) -> {
                        waitingForPermission = launch(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName())));
                    }).setNegativeButton("稍后", null).show();
            return;
        }
        launch(new Intent(Intent.ACTION_VIEW).setDataAndType(UpdateProvider.URI, UpdateProvider.MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    private boolean launch(Intent intent) {
        try {
            activity.startActivity(intent);
            return true;
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            toast("系统无法打开此页面，请从 GitHub 手动更新");
            return false;
        }
    }

    private void releases() {
        launch(new Intent(Intent.ACTION_VIEW, Uri.parse(UpdateFeed.RELEASES)));
    }

    private void problem(String reason) {
        new AlertDialog.Builder(activity).setTitle("更新未完成")
                .setMessage(reason + (TunnelService.state == TunnelService.OFF
                        ? "\n直连受限时，先连接可用节点再重试。" : "\n请确认当前节点可用，或切换节点后重试。")
                        + "\n也可以在浏览器中打开 GitHub 发布页。")
                .setPositiveButton("查看发布页", (d, i) -> releases())
                .setNegativeButton("关闭", null).show();
    }

    private void toast(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }
}
