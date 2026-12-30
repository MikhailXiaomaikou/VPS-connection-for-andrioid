package dev.vpslink;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.*;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static dev.vpslink.TunnelService.*;

public final class MainActivity extends Activity {
    private static final int FILE = 1, VPN = 2, NOTIFY = 3, EXPORT_CHECK = 4;
    private static final int INK = 0xff102f30, SUB = 0xff637977, TEAL = 0xff006c60;
    private static final int FILL = -1, WRAP = -2;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final ExecutorService CHECKS = Executors.newSingleThreadExecutor();
    private final Handler timer = new Handler();
    private List<Profiles.Node> nodes = Collections.emptyList();
    private Vault vault;
    private AppUpdates updates;
    private AlertDialog reportDialog;
    private String shownReport;
    private PhoneDiagnosis.Probe directProbe = DirectProbe::run;
    private PhoneDiagnosis phone;
    private Future<?> phoneTask;
    private Diagnostics beforeCheck, checkedNode;
    private long nodeDeadline;
    private String nodeNote;
    private int selected;
    private boolean busy;
    private Orbit power;
    private TextView status, detail, elapsed, upload, download, title, subtitle, manage, importButton, error;
    private LinearLayout node;

    @Override public void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        vault = new Vault(this);
        selected = getPreferences(0).getInt("index",0);
        layout();
        loadNodes(vault::load,true);
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    private LinearLayout column(boolean vertical) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private void add(LinearLayout parent, View v, int w, int h, int margin, float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w > 0 ? dp(w) : w, h > 0 ? dp(h) : h,weight);
        lp.topMargin = dp(margin);
        parent.addView(v,lp);
    }

    private TextView label(String value, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private GradientDrawable shape(int color, int radius, int border) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(radius));
        d.setColor(color);
        if (border!=0) d.setStroke(dp(1),border);
        return d;
    }

    private TextView metric(LinearLayout row, String name) {
        LinearLayout block = column(true);
        add(block,label(name,12,0xffabd2ca,false),FILL,WRAP,0,0);
        TextView value = label("",15,Color.WHITE,true);
        add(block,value,FILL,WRAP,5,0);
        add(row,block,0,WRAP,0,1);
        return value;
    }

    private void layout() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = column(true);
        body.setPadding(dp(20),dp(12),dp(20),dp(26));
        scroll.addView(body,new ScrollView.LayoutParams(FILL,WRAP));
        LinearLayout header = column(false);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.icon);
        add(header,logo,36,36,0,0);
        TextView brand = label("  云渡",23,INK,true);
        brand.setGravity(Gravity.START);
        add(header,brand,0,WRAP,0,1);
        TextView diagnose = label("连接诊断",14,TEAL,true);
        diagnose.setOnClickListener(v -> diagnosis());
        add(header,diagnose,76,48,0,0);
        TextView info = label("使用帮助",14,TEAL,true);
        info.setOnClickListener(v -> help());
        add(header,info,76,48,0,0);
        add(body,header,FILL,WRAP,0,0);

        TextView updateBanner = label("",14,TEAL,true);
        updateBanner.setBackground(shape(0xffd9f4ea,14,0));
        add(body,updateBanner,FILL,48,8,0);

        FrameLayout hero = new FrameLayout(this);
        hero.addView(new Orbit(this,false), new FrameLayout.LayoutParams(FILL,FILL));
        LinearLayout stack = column(true);
        stack.setGravity(Gravity.CENTER_HORIZONTAL);
        stack.setPadding(dp(12),dp(24),dp(12),dp(22));
        power = new Orbit(this,true);
        power.setOnClickListener(v -> toggle());
        add(stack,power,134,134,0,0);
        status = label("",24,Color.WHITE,true);
        add(stack,status,FILL,WRAP,11,0);
        detail = label("",13,0xffc0e2db,false);
        add(stack,detail,FILL,WRAP,6,0);
        View divider = new View(this);
        divider.setBackgroundColor(0x30ffffff);
        add(stack,divider,FILL,1,22,0);
        LinearLayout stats = column(false);
        upload = metric(stats,"↑  上传");
        elapsed = metric(stats,"连接时长");
        download = metric(stats,"↓  下载");
        add(stack,stats,FILL,WRAP,18,0);
        hero.addView(stack,new FrameLayout.LayoutParams(FILL,WRAP));
        add(body,hero,FILL,WRAP,14,0);

        error = label("",14,0xffa04914,false);
        error.setOnClickListener(v -> {
            if (state == UNVERIFIED) diagnosis();
        });
        error.setVisibility(View.GONE);
        add(body,error,FILL,WRAP,12,0);
        LinearLayout heading = column(false);
        TextView caption = label("当前节点",17,INK,true);
        caption.setGravity(Gravity.START);
        add(heading,caption,0,WRAP,0,1);
        manage = label("",14,TEAL,true);
        manage.setOnClickListener(v -> choose());
        add(heading,manage,WRAP,48,0,0);
        add(body,heading,FILL,WRAP,11,0);
        node = column(false);
        node.setPadding(dp(16),dp(17),dp(16),dp(17));
        node.setBackground(shape(Color.WHITE,18,0xffe0eae7));
        ImageView server = new ImageView(this);
        server.setImageResource(R.drawable.server);
        server.setBackground(shape(0xffe1f5ee,13,0));
        server.setPadding(dp(10),dp(10),dp(10),dp(10));
        add(node,server,46,46,0,0);
        LinearLayout names = column(true);
        names.setPadding(dp(13),0,dp(6),0);
        title = label("",16,INK,true);
        subtitle = label("",12,SUB,false);
        for (TextView text : new TextView[]{title,subtitle}) {
            text.setSingleLine();
            text.setEllipsize(TextUtils.TruncateAt.END);
            text.setGravity(Gravity.START);
            add(names,text,FILL,WRAP,text == title ? 0 : 4,0);
        }
        add(node,names,0,WRAP,0,1);
        add(node,label("›",24,SUB,false),18,WRAP,0,0);
        node.setOnClickListener(v -> choose());
        add(body,node,FILL,WRAP,1,0);
        importButton = label("＋  导入配置",16,Color.WHITE,true);
        importButton.setBackground(shape(TEAL,16,0));
        importButton.setOnClickListener(v -> imports());
        add(body,importButton,FILL,54,16,0);
        add(body,label("应用流量 IPv4 全局代理   ·   配置仅存本机",12,SUB,false),FILL,WRAP,16,0);
        LinearLayout footer = column(false);
        TextView updateAction = label("",14,TEAL,true);
        updates = new AppUpdates(this,updateAction,updateBanner);
        TextView version = label("云渡 " + updates.version,13,SUB,false);
        version.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        updateAction.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        add(footer,version,0,48,0,1);
        add(footer,updateAction,0,48,0,1);
        add(body,footer,FILL,WRAP,6,0);
        setContentView(scroll);
    }

    private String size(long n) {
        int unit = 0;
        double value = n;
        while (value>=1024 && unit<4) { value/=1024; unit++; }
        return String.format(Locale.ROOT,unit==0 ? "%.0f %s" : "%.1f %s",value,
                new String[]{"B","KB","MB","GB","TB"}[unit]);
    }

    private void render() {
        boolean active = state != OFF, empty = nodes.isEmpty();
        power.setState(state);
        power.setContentDescription(active ? "断开 VPN" : empty ? "导入配置" : "连接 VPN");
        String[] states = {"未连接","正在连接","正在检测","已连接","待验证","等待网络","正在重连"};
        status.setText(states[state]);
        detail.setText(active ? (state == STARTING ? "点击电源键取消" : message)
                : busy ? "正在读取配置…" : empty ? "请先导入 Clash 配置" : "点击电源键连接");
        boolean failed = state == UNVERIFIED;
        error.setText(failed ? (inspecting ? "正在复查 · 查看自动诊断  ›" : "查看自动诊断和建议  ›") : message);
        error.setClickable(failed);
        error.setMinHeight(failed ? dp(48) : 0);
        error.setVisibility(failed || (!active && !message.isEmpty()) ? View.VISIBLE : View.GONE);
        long t = since == 0 ? 0 : (SystemClock.elapsedRealtime()-since)/1000;
        elapsed.setText(String.format(Locale.ROOT,"%02d:%02d:%02d",t/3600,t/60%60,t%60));
        upload.setText(size(up));
        download.setText(size(down));
        manage.setText(empty ? "" : nodes.size()+" 个节点  ›");
        Profiles.Node n = empty ? null : nodes.get(selected);
        title.setText(empty ? "尚未添加节点" : n.name);
        subtitle.setText(empty ? "支持粘贴节点、订阅或 YAML" : n.type.toUpperCase(Locale.ROOT)+"   ·   "
                +(n.ipv6Peer.isEmpty() ? n.server : "IPv6 优先 · IPv4 备用"));
        importButton.setText(empty ? "＋  导入配置" : "管理配置");
        importButton.setEnabled(!busy && !active);
        importButton.setAlpha(importButton.isEnabled()?1:.5f);
        refreshDiagnosis();
    }

    private final Runnable refresh = new Runnable() {
        @Override public void run() { render(); timer.postDelayed(this,750); }
    };
    @Override protected void onResume() { super.onResume(); refresh.run(); updates.resume(); }
    @Override protected void onPause() { updates.pause(); timer.removeCallbacks(refresh); super.onPause(); }
    @Override protected void onDestroy() {
        if (reportDialog != null) reportDialog.dismiss();
        updates.destroy();
        super.onDestroy();
    }

    private void diagnosis() {
        if (reportDialog != null) return;
        shownReport = null;
        reportDialog = new AlertDialog.Builder(this).setTitle("连接诊断")
                .setMessage("正在读取…")
                .setPositiveButton("关闭", null)
                .setNegativeButton("一键检测", null)
                .setNeutralButton("复制报告", null).create();
        reportDialog.setOnDismissListener(d -> {
            if (phoneTask != null) phoneTask.cancel(true);
            phoneTask = null;
            phone = null;
            beforeCheck = checkedNode = null;
            nodeDeadline = 0;
            reportDialog = null;
            shownReport = null;
        });
        reportDialog.show();
        reportDialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> runDiagnosis());
        reportDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            refreshDiagnosis();
            String completed = completedReports();
            if (completed.isEmpty() || checkingDiagnosis()) return;
            String report = "云渡 " + updates.version + " · Android API " + Build.VERSION.SDK_INT + "\n" + completed;
            try {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("云渡连接诊断", report));
                toast("诊断已复制，不含节点地址和密码");
            } catch (SecurityException ignored) { toast("系统不允许复制到剪贴板"); }
        });
        refreshDiagnosis();
    }

    private Network activeNetwork() {
        try { return getSystemService(ConnectivityManager.class).getActiveNetwork(); }
        catch (RuntimeException denied) { return null; }
    }

    private boolean checkingDiagnosis() {
        return phone != null && (phone.running() || nodeDeadline != 0);
    }

    private void runDiagnosis() {
        if (checkingDiagnosis()) return;
        PhoneDiagnosis check = PhoneDiagnosis.capture(getSystemService(ConnectivityManager.class));
        phone = check;
        beforeCheck = latestReport;
        checkedNode = null;
        nodeNote = "";
        // Leave time for both site checks, including connection, TLS and response.
        nodeDeadline = SystemClock.elapsedRealtime() + 70000;
        recheck();
        if (check.running()) {
            phoneTask = CHECKS.submit(() -> {
                DirectProbe.Result result;
                try { result = directProbe.run(check.network); }
                catch (RuntimeException e) { result = null; }
                DirectProbe.Result response = result;
                runOnUiThread(() -> {
                    if (phone != check || isDestroyed() || isFinishing()) return;
                    check.finish(activeNetwork(), response);
                    refreshDiagnosis();
                });
            });
        }
        refreshDiagnosis();
    }

    private void updateNodeCheck() {
        if (nodeDeadline == 0) return;
        if (state == OFF) nodeNote = "云渡未连接，本次仅检测手机直连。";
        else if (state == WAITING) nodeNote = "网络已断开，本次节点检测已停止。";
        // Freeze the first new result. A later automatic retry belongs to a different check.
        else if (latestReport != null && latestReport != beforeCheck) checkedNode = latestReport;
        else if (SystemClock.elapsedRealtime() >= nodeDeadline) nodeNote = "未收到本次节点检测结果，请重试。";
        else return;
        nodeDeadline = 0;
    }

    private String completedReports() {
        if (phone != null) {
            if (phone.running()) return "";
            String node = checkedNode == null ? nodeNote : "本次节点检测\n" + checkedNode.text();
            return phone.text(checkedNode) + (node.isEmpty() ? "" : "\n\n" + node);
        }
        String text = latestReport == null ? "" : "最近一次检测\n" + latestReport.text();
        if (lastFailure != null && lastFailure != latestReport) {
            if (!text.isEmpty()) text += "\n\n";
            text += "上次异常\n" + lastFailure.text();
        }
        return text;
    }

    private void refreshDiagnosis() {
        if (reportDialog == null) return;
        if (phone != null && phone.network != null) {
            Network current = activeNetwork();
            phone.checkNetwork(current);
            if (!phone.network.equals(current)) {
                checkedNode = null;
                nodeNote = "";
                nodeDeadline = 0;
            }
            if (!phone.running() && phoneTask != null && !phoneTask.isDone()) phoneTask.cancel(true);
        }
        updateNodeCheck();
        boolean checking = checkingDiagnosis();
        String text = phone == null ? "点「一键检测」将直连 223.5.5.5 和百度，不经过节点。开启云渡时还会复查节点。" : "";
        if (phone != null && phone.running()) text = phone.text(null);
        String note = "";
        if (phone != null) note = nodeDeadline == 0 ? "" : "正在检测节点，完成后可复制报告。";
        else if (state == WAITING) note = "手机暂无可用网络，恢复后会自动检测。";
        else if (state == OFF) note = "云渡未连接，可单独检测手机直连。";
        else if (inspecting) note = "正在检测节点，请稍候…";
        else if (latestReport == null) note = message;
        if (!note.isEmpty()) text += (text.isEmpty() ? "" : "\n\n") + note;
        String completed = completedReports();
        if (!completed.isEmpty()) text += (text.isEmpty() ? "" : "\n\n") + completed;
        if (!text.equals(shownReport)) {
            reportDialog.setMessage(text);
            shownReport = text;
        }
        reportDialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!checking);
        reportDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(!checking && !completed.isEmpty());
    }

    private void toast(String text) { Toast.makeText(this,text,Toast.LENGTH_SHORT).show(); }

    private boolean editable() {
        if (busy) return false;
        if (state == OFF) return true;
        toast("请先断开，再切换节点或更换配置");
        return false;
    }

    private void choose() {
        if (!editable()) return;
        if (nodes.isEmpty()) { imports(); return; }
        String[] items = new String[nodes.size()];
        for (int i=0; i<items.length; i++) {
            Profiles.Node n = nodes.get(i);
            items[i] = n.name + "   ·   " + n.type.toUpperCase(Locale.ROOT);
        }
        new AlertDialog.Builder(this).setTitle("选择节点").setSingleChoiceItems(items,selected,(d,i) -> {
            select(i);
            d.dismiss();
        }).setNegativeButton("取消",null).show();
    }

    private void select(int i) {
        selected = i;
        getPreferences(0).edit().putInt("index",i).apply();
        if (state == OFF) {
            message = "";
            latestReport = lastFailure = null;
        }
        render();
    }

    private void imports() {
        if (!editable()) return;
        String[] items = nodes.isEmpty()
                ? new String[]{"从剪贴板导入","手动粘贴或输入","选择配置文件"}
                : nodes.get(selected).supportsIPv6Peer
                ? new String[]{"从剪贴板导入","手动粘贴或输入","选择配置文件","当前节点的 IPv6","删除本机配置"}
                : new String[]{"从剪贴板导入","手动粘贴或输入","选择配置文件","删除本机配置"};
        new AlertDialog.Builder(this).setTitle(nodes.isEmpty() ? "导入配置" : "管理配置")
                .setItems(items,(d,i) -> {
                    if (i==0) clipboard();
                    else if (i==1) paste();
                    else if (i==2) {
                        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                        startActivityForResult(pick,FILE);
                    } else if (i == 3 && items.length == 5) editIPv6();
                    else new AlertDialog.Builder(this).setTitle("删除全部节点？")
                            .setMessage("仅删除本机保存的配置和加密密钥。")
                            .setNegativeButton("取消",null)
                            .setPositiveButton("删除",(a,b) -> loadNodes(() -> {
                                vault.clear();
                                return Collections.emptyList();
                            }, false)).show();
                }).setNegativeButton("取消",null).show();
    }

    private void editIPv6() {
        if (!editable()) return;
        Profiles.Node current = nodes.get(selected);
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setSaveEnabled(false);
        field.setHint(current.ipv6Peer.isEmpty() ? "公网 IPv6 地址" : "已设置，输入新地址可替换");
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(22), dp(12), dp(22), 0);
        box.addView(field);
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle("当前节点的 IPv6")
                .setMessage("仅填写同一台 Hysteria2 服务器的地址。沿用原端口和证书，IPv6 不通时自动尝试原 IPv4。")
                .setView(box).setNegativeButton("取消", null).setPositiveButton("保存", null);
        if (!current.ipv6Peer.isEmpty()) builder.setNeutralButton("仅用原 IPv4", (d, i) -> savePeer(current, ""));
        AlertDialog dialog = builder.create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String address = field.getText().toString().trim();
            if (address.isEmpty()) {
                field.setError("请填写 IPv6 地址");
                return;
            }
            try {
                savePeer(current, address);
                dialog.dismiss();
            } catch (IllegalArgumentException invalid) {
                field.setError("请填写同一服务器的公网 IPv6 地址，不含端口。");
            }
        });
    }

    private void savePeer(Profiles.Node current, String address) {
        if (!editable() || nodes.get(selected) != current) return;
        List<Profiles.Node> changed = new ArrayList<>(nodes);
        changed.set(selected, current.withIPv6Peer(address));
        message = "";
        latestReport = lastFailure = null;
        loadNodes(() -> {
            vault.save(changed);
            return Collections.unmodifiableList(changed);
        }, true);
    }

    private String replacementWarning() {
        return nodes.isEmpty() ? "" : "\n\n成功导入后会替换当前的 " + nodes.size() + " 个节点。";
    }

    private void clipboard() {
        // Read plain text only on this explicit action. Never resolve a clipboard URI or intent.
        CharSequence contents = null;
        try {
            ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
            if (clip != null && clip.getItemCount()>0) contents = clip.getItemAt(0).getText();
        } catch (SecurityException ignored) {
            // Some devices only allow pasting through the system context menu.
        }
        if (contents==null || contents.toString().trim().isEmpty()) {
            toast("没有读到文字，请长按输入框粘贴");
            paste();
            return;
        }
        String input = contents.toString();
        boolean download = ImportText.subscription(input);
        String info = download ? "将从该 HTTPS 订阅下载节点，不保存链接。"
                : "已读取 " + input.length() + " 个字符。节点内容将在本机解析。";
        new AlertDialog.Builder(this).setTitle(download ? "导入订阅？" : "导入剪贴板文字？")
                .setMessage(info + replacementWarning())
                .setPositiveButton("导入",(d,i) -> importText(input))
                .setNegativeButton("取消",null).show();
    }

    private void paste() {
        EditText field = new EditText(this);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setHint("长按粘贴配置文字或链接");
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setSaveEnabled(false);
        field.setMinLines(2);
        field.setMaxLines(5);
        FrameLayout container = new FrameLayout(this);
        container.setPadding(dp(22),dp(12),dp(22),0);
        container.addView(field);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("粘贴或输入")
                .setMessage("支持 Clash 配置、节点分享链接及 HTTPS 订阅。多条节点链接请每行一条。"
                        + replacementWarning())
                .setView(container).setNegativeButton("取消",null)
                .setPositiveButton("导入",null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String input = field.getText().toString();
            if (input.trim().isEmpty()) {
                field.setError("请先粘贴配置");
                return;
            }
            dialog.dismiss();
            importText(input);
        });
    }

    private void importText(String input) {
        importNodes(() -> ImportText.subscription(input) ? Vault.fetch(input.trim()) : input);
    }

    private interface Source<T> { T read() throws Exception; }

    private void importNodes(Source<String> source) {
        loadNodes(() -> {
            List<Profiles.Node> result = ImportText.parse(source.read(),
                    getApplicationInfo().nativeLibraryDir + "/liblink.so");
            vault.save(result);
            return result;
        }, false);
    }

    private void loadNodes(Source<List<Profiles.Node>> source, boolean restore) {
        busy = true;
        render();
        IO.execute(() -> {
            try {
                List<Profiles.Node> result = source.read();
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    nodes = result;
                    busy = false;
                    if (restore) {
                        if (selected<0 || selected>=nodes.size()) selected=0;
                        render();
                    } else {
                        select(0);
                        toast(nodes.isEmpty() ? "配置已删除" : "已导入 "+nodes.size()+" 个可用节点");
                        if (nodes.size()>1 && hasWindowFocus()) choose();
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    busy = false;
                    if (state==OFF) message = e instanceof Profiles.InputError
                            ? e.getMessage() : "读取失败，请检查网络、文件或订阅地址后重试。";
                    render();
                });
            }
        });
    }

    private void toggle() {
        if (state != OFF) {
            startService(new Intent(this,TunnelService.class).setAction(STOP));
        } else if (!busy) {
            if (nodes.isEmpty()) { imports(); return; }
            if (Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    !=PackageManager.PERMISSION_GRANTED && !getPreferences(0).getBoolean("asked",false)) {
                getPreferences(0).edit().putBoolean("asked",true).apply();
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},NOTIFY);
            } else prepareVpn();
        }
    }

    private void prepareVpn() {
        Intent permission = VpnService.prepare(this);
        if (permission == null) connect();
        else startActivityForResult(permission,VPN);
    }

    private void connect() {
        if (!nodes.isEmpty() && state==OFF) {
            startForegroundService(new Intent(this,TunnelService.class).putExtra("index",selected));
        }
    }

    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results) {
        super.onRequestPermissionsResult(code,permissions,results);
        if (code==NOTIFY) prepareVpn();
    }

    @Override protected void onActivityResult(int code,int result,Intent data) {
        super.onActivityResult(code,result,data);
        if (result!=RESULT_OK) return;
        if (code==FILE && data!=null && data.getData()!=null) {
            Uri uri=data.getData();
            importNodes(() -> ImportText.read(getContentResolver().openInputStream(uri)));
        }
        if (code==VPN) connect();
        if (code==EXPORT_CHECK && data!=null && data.getData()!=null) exportCheck(data.getData());
    }

    private void chooseExport() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, "Yundu-Hotspot.zip");
        try { startActivityForResult(intent, EXPORT_CHECK); }
        catch (RuntimeException e) { toast("找不到文件保存工具"); }
    }

    private void exportCheck(Uri uri) {
        IO.execute(() -> {
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new IOException();
                writeCheck(out);
                runOnUiThread(() -> toast("已导出，传到 Windows 电脑后解压并双击运行"));
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> toast("导出失败，请换个保存位置"));
            }
        });
    }

    // The archive only contains the fixed Windows script, never a profile or report.
    void writeCheck(OutputStream out) throws IOException {
        String file = "Yundu-Hotspot.cmd";
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                getAssets().open(file), StandardCharsets.UTF_8));
             ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry(file));
            String line;
            while ((line = in.readLine()) != null)
                zip.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }

    private void help() {
        new AlertDialog.Builder(this).setTitle("使用帮助")
                .setMessage("1   在手机上复制 Clash 配置文字、单个节点或 HTTPS 订阅地址。点「导入配置」或「管理配置」，选择「从剪贴板导入」，确认后点「导入」。也可以选择配置文件。\n\n"
                        +"2   导入后选择节点，点电源键并允许系统 VPN 请求。仅使用所选节点，不执行原分流规则。\n\n"
                        +"3   切换 Wi-Fi 和移动数据时会自动重连。待验证时 VPN 仍在运行。点「连接诊断」→「一键检测」对比手机直连和节点，完成后可复制报告。\n\n"
                        +"4   电脑连手机热点后无法上网时，可导出 Windows 检测脚本。把 ZIP 传到电脑，退出 Clash，解压后双击运行。手机无法直接检测电脑端的网络。\n\n"
                        +"请信任你的节点运营方。运行期间其他应用的 IPv4 流量交由它转发，IPv6 被阻止。断开后恢复普通网络。\n\n"
                        +"在首页底部点「版本更新」，可检查 GitHub 新版本或关闭自动检查。\n\n"
                        +"云渡 " + updates.version + "    ·    Mihomo v1.19.36 (GPLv3)\nSnakeYAML 2.3 (Apache 2.0)")
                .setNegativeButton("导出电脑检测脚本", (d, i) -> chooseExport())
                .setPositiveButton("知道了",null).show();
    }
}
