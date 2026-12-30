package dev.vpslink;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.getField;
import static org.robolectric.util.ReflectionHelpers.setField;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.file.Files;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=30,qualifiers="zh-rCN-w360dp-h720dp")
public class UpdatesTest {
    private MainActivity app;
    private AppUpdates updates;
    private SharedPreferences prefs;
    private TextView banner, action;
    private String feed;
    private int code;
    @Before public void setup() {
        ShadowBuild.setSupportedAbis(new String[]{"arm64-v8a"});
        code=(int)UpdatePackage.installed(RuntimeEnvironment.getApplication()).getLongVersionCode();
        feed=(code+1)+" 99.0 tag\narm64-v8a 3 "+"a".repeat(64)+"\n";
        prefs=RuntimeEnvironment.getApplication().getSharedPreferences("updates",0);
        prefs.edit().clear().putBoolean("auto",false).putString("feed",feed).commit();
        app=Robolectric.buildActivity(MainActivity.class).setup().get();
        updates=getField(app,"updates");
        banner=getField(updates,"banner");
        action=getField(updates,"action");
        assertEquals(UpdatePackage.installed(app).versionName,updates.version);
    }
    private AlertDialog dialog(){
        AlertDialog d=ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(d.isShowing());
        return d;
    }
    private Switch toggle(View v){
        if (v instanceof Switch) return (Switch)v;
        if (v instanceof ViewGroup group) for(int i=0;i<group.getChildCount();i++){
            Switch child=toggle(group.getChildAt(i));
            if(child!=null)return child;
        }
        return null;
    }
    private void click(AlertDialog d,int which){
        d.getButton(which).performClick();
        shadowOf(Looper.getMainLooper()).idle();
    }
    private void waitCheck(AppUpdates controller) throws Exception {
        Future<?> task=getField(controller,"task");
        task.get(20,TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        assertFalse((boolean)getField(controller,"checking"));
    }
    @Test public void dailyCheckAndManualOverride() throws Exception {
        AtomicInteger calls=new AtomicInteger();
        prefs.edit().clear().commit();
        AppUpdates controller=new AppUpdates(app,action,banner,()->{
            calls.incrementAndGet();
            return feed;
        });
        assertEquals(View.GONE,banner.getVisibility());
        controller.resume();
        waitCheck(controller);
        assertEquals(1,calls.get());
        assertEquals(View.VISIBLE,banner.getVisibility());
        assertEquals(feed,prefs.getString("feed",""));
        assertNull(shadowOf(app).getNextStartedActivity());
        controller.pause();
        controller.resume();
        assertFalse((boolean)getField(controller,"checking"));
        action.performClick();
        click(dialog(),-3);
        waitCheck(controller);
        assertEquals(2,calls.get());
        assertEquals("下载更新",dialog().getButton(-1).getText().toString());
        controller.destroy();
    }
    @Test public void disabledCheckAndNetworkFailure() throws Exception {
        prefs.edit().remove("feed").commit();
        AtomicInteger calls=new AtomicInteger();
        AppUpdates controller=new AppUpdates(app,action,banner,()->{
            calls.incrementAndGet();
            throw new IOException();
        });
        controller.resume();
        assertNull(getField(controller,"task"));
        assertEquals(0,calls.get());
        action.performClick();
        click(dialog(),-1);
        waitCheck(controller);
        assertEquals(1,calls.get());
        assertEquals("查看发布页",dialog().getButton(-1).getText().toString());
        assertEquals(View.GONE,banner.getVisibility());
        assertNull(shadowOf(app).getNextStartedActivity());
        controller.destroy();
    }
    @Test public void changedVersionRequiresAnotherConfirmation() throws Exception {
        prefs.edit().putBoolean("auto",true).commit();
        AppUpdates controller=new AppUpdates(app,action,banner,
                () -> feed.replace("99.0", "99.1").replaceFirst("^[0-9]+ ",(code+2)+" "));
        banner.performClick();
        AlertDialog old=dialog();
        controller.resume();
        waitCheck(controller);
        click(old,-1);
        assertNotSame(old,dialog());
        assertEquals("下载更新",dialog().getButton(-1).getText().toString());
        assertNull(getField(controller,"progress"));
        assertNull(shadowOf(app).getNextStartedActivity());
        controller.destroy();
    }
    @Test public void waitingForVpnDoesNotFallBackToDirect() throws Exception {
        int previous = TunnelService.state;
        try {
            TunnelService.state = TunnelService.STARTING;
            UpdateFeed.Route route = TunnelService.updateRoute();
            TunnelService.state = TunnelService.OFF;
            try {
                route.open(UpdateFeed.LATEST);
                fail("Do not switch an in-flight check to a direct connection");
            } catch (IOException expected) { }
        } finally {
            TunnelService.state = previous;
        }
    }
    @Test public void networkDiagnosisAndRecovery() {
        int previous = TunnelService.state;
        String message = TunnelService.message;
        try {
            assertEquals("连接超时", TunnelService.failureReason(-4));
            assertEquals("连接被重置", TunnelService.failureReason(-3));
            assertEquals("地址解析失败", TunnelService.failureReason(-1));
            TunnelService.state = TunnelService.UNVERIFIED;
            TunnelService.message = "移动数据  ·  连接超时，正在重试";
            ReflectionHelpers.callInstanceMethod(app,"render");
            TextView help = getField(app,"error");
            assertEquals(View.VISIBLE, help.getVisibility());
            assertTrue(help.performClick());
            assertTrue(shadowOf(dialog()).getMessage().toString().contains("移动数据"));
            click(dialog(), -1);
            TunnelService.state = TunnelService.ONLINE;
            ReflectionHelpers.callInstanceMethod(app,"render");
            assertEquals(View.GONE, help.getVisibility());
        } finally {
            TunnelService.state = previous;
            TunnelService.message = message;
        }
    }
    private Diagnostics diagnostic(String wire) {
        Diagnostics.Result parsed = Diagnostics.Result.parse(wire);
        assertNotNull(parsed);
        return new Diagnostics(parsed, "移动数据", Uplink.Validation.VALIDATED, "ss", true);
    }
    @Test public void distinctStagesAndNoRawErrorsInReport() {
        Diagnostics entry = diagnostic("PROBE 7 -4 4 1 -4 0 0 5000 1 -4 0 0 9000");
        assertEquals("连接节点超时", entry.summary());
        assertTrue(entry.text().contains("Wi-Fi"));
        assertTrue(entry.text().contains("无需 DNS 解析"));
        assertTrue(entry.text().contains("系统已验证"));
        Diagnostics tls = diagnostic("PROBE 7 -4 4 2 -4 26 0 5011 2 -4 38 0 9001");
        assertEquals("TLS 握手超时", tls.summary());
        assertTrue(tls.text().contains("SS 端口"));
        assertTrue(tls.text().contains("节点 26 ms"));
        Diagnostics web = diagnostic("PROBE 7 -4 4 3 -4 29 300 5005 3 -4 27 200 9001");
        assertEquals("等待响应超时", web.summary());
        assertTrue(web.text().contains("握手 300 ms"));
        Diagnostics dns = diagnostic("PROBE 7 -4 -1 1 -4 0 0 5000 1 -4 0 0 9000");
        assertEquals("节点域名解析失败", dns.summary());
        Diagnostics backup = diagnostic("PROBE 7 345 4 2 -4 21 0 5000 4 204 60 240 345");
        assertEquals("备用站点通过", backup.summary());
        assertNull(Diagnostics.Result.parse("PROBE 7 -4 4 2 -4 26 sensitive 5011 2 -4 38 0 9001"));
        assertNull(Diagnostics.Result.parse("PROBE 7 -4 4 2 -4 26 0 5011"));
        assertNull(Diagnostics.Result.parse("PROBE 7 92 4 2 -4 26 0 5011 2 -4 38 0 9001"));
    }
    @Test public void showActualFamilyAndAvoidAttributingDualFailureToIpv4() {
        Diagnostics ok = diagnostic("PROBE 7 925 6 4 204 480 220 925 0 0 0 0 0");
        assertTrue(ok.text().contains("IPv6，无需 DNS"));
        Diagnostics failed = diagnostic("PROBE 7 -4 46 1 -4 0 0 15000 1 -4 0 0 15000");
        assertTrue(failed.text().contains("IPv4 和 IPv6，本次路径未确认"));
    }

    @Test public void hysteria2DistinguishesSetupFromWebHandshake() {
        Diagnostics mixed = new Diagnostics(Diagnostics.Result.parse(
                "PROBE 8 -4 4 1 -4 0 0 5001 2 -4 7047 0 9000"),
                "移动数据", Uplink.Validation.VALIDATED,"hysteria2", false);
        assertEquals("节点已连，网页握手超时", mixed.summary());
        assertTrue(mixed.text().contains("节点 7047 ms"));
        assertTrue(mixed.text().contains("握手 1953 ms"));
        assertTrue(mixed.text().contains("至少一次已建立 Hysteria2 会话"));
        Diagnostics blocked = new Diagnostics(Diagnostics.Result.parse(
                "PROBE 8 -4 4 1 -4 0 0 15000 1 -4 0 0 15000"),
                "移动数据", Uplink.Validation.VALIDATED,"hysteria2", true);
        assertEquals("QUIC 节点连接超时", blocked.summary());
        assertTrue(blocked.text().contains("UDP 端口"));
        assertTrue(blocked.text().contains("Wi-Fi"));
        Diagnostics slow = new Diagnostics(Diagnostics.Result.parse(
                "PROBE 8 9650 4 4 204 7047 2400 9650 0 0 0 0 0"),
                "移动数据", Uplink.Validation.VALIDATED,"hysteria2", false);
        assertEquals("Google 通过，响应较慢", slow.summary());
        assertTrue(slow.text().contains("可复用会话"));
    }
    @Test public void sharedSetupTimeoutShowsOneSetOfCountersBeforeAnyWebRequest() {
        String base = "PROBE 8 -4 4 1 -4 0 0 15001 1 -4 0 0 13502 ";
        Diagnostics silent = new Diagnostics(Diagnostics.Result.parse(base + "2 11 0 0 0"),
                "移动数据", Uplink.Validation.VALIDATED, "hysteria2", true);
        String text = silent.text();
        assertTrue(silent.summary().contains("未观察到回包"));
        assertTrue(text.contains("同一节点会话"));
        assertTrue(text.contains("尚未向网站发送请求"));
        assertTrue(text.contains("Google 等待 15001 ms"));
        assertTrue(text.contains("Cloudflare 等待 13502 ms"));
        assertTrue(text.contains("QUIC 建连尝试 2 次"));
        assertTrue(text.contains("尝试发送 11 包"));
        assertEquals(text.indexOf("尝试发送"), text.lastIndexOf("尝试发送"));
        assertTrue(text.contains("Wi-Fi"));
        assertTrue(text.contains("SS 节点"));
        assertTrue(text.contains("TCP"));
        assertFalse(text.contains("GFW"));
        for (String stats : new String[]{"1 7 0 81 0", "1 7 3 2487 0"}) {
            Diagnostics partial = new Diagnostics(Diagnostics.Result.parse(base + stats),
                    "移动数据", Uplink.Validation.VALIDATED, "hysteria2", false);
            assertEquals("收到数据，QUIC 握手超时", partial.summary());
            assertTrue(partial.text().contains("QUIC 建连尝试 1 次"));
            assertFalse(partial.text().contains("Wi-Fi"));
        }
        Diagnostics ready = new Diagnostics(Diagnostics.Result.parse(base + "1 8 4 2600 1"),
                "移动数据", Uplink.Validation.VALIDATED, "hysteria2", false);
        assertTrue(ready.summary().contains("节点会话建立超时"));
        assertTrue(ready.text().contains("收到 2600 字节"));
        assertTrue(ready.text().contains("已处理 4 包"));
        assertTrue(ready.text().contains("认证日志"));
        Diagnostics written = new Diagnostics(Diagnostics.Result.parse(base + "1 22 7 3802 1 1"),
                "移动数据", Uplink.Validation.VALIDATED, "hysteria2", false);
        assertTrue(written.summary().contains("认证请求已写入"));
        assertTrue(written.text().contains("无法确认服务端是否收到"));
        assertFalse(ready.text().contains("请求已写入"));
    }
    @Test public void malformedSharedSetupReportsAreRejected() {
        String base = "PROBE 8 -4 4 1 -4 0 0 15001 1 -4 0 0 13502 ";
        for (String stats : new String[]{"0 7 0 0 0", "3 7 0 0 0", "2 -1 0 0 0", "2 7 -1 0 0",
                "1 7 0 -1 0", "1 7 1 0 0", "1 7 0 0 1", "1 7 0 0 2", "1 7 0 0",
                "1 7 1 10 0 1", "1 7 1 10 1 2", "1 7 1 10 1 0",
                "1 7 0 0 0 0", "1 7 private 0 0", "1 7 0 9223372036854775808 0"}) {
            assertNull(stats, Diagnostics.Result.parse(base + stats));
        }
        assertNull(Diagnostics.Result.parse("PROBE 8 -4 4 2 -4 1 0 10501 1 -4 0 0 9001 1 7 0 0 0"));
        assertNull(Diagnostics.Result.parse("PROBE 8 0 4 1 -4 0 0 10501 1 -7 0 0 9001 1 7 0 0 0"));
    }
    @Test public void concurrentDiagnosisShowsSessionCountersAndDistinguishesCancellation() {
        Diagnostics report = new Diagnostics(Diagnostics.Result.parse(
                "PROBE 9 6012 4 5 0 0 0 7512 4 204 1 5287 6012 0 0 0 0 241 13 12 1"),
                "移动数据", Uplink.Validation.VALIDATED, "hysteria2", false);
        assertEquals("Cloudflare 通过，响应较慢", report.summary());
        String details = report.text();
        assertTrue(details.contains("已停止等待"));
        assertFalse(details.contains("超时"));
        assertTrue(details.contains("打开代理流 1 ms"));
        assertTrue(details.contains("握手 5287 ms"));
        assertTrue(details.contains("响应 724 ms"));
        assertTrue(details.contains("QUIC 往返 241 ms"));
        assertTrue(details.contains("发 13  收 12  丢包估计 1"));
        assertTrue(details.contains("网页握手耗时较长"));
        Diagnostics stalled = new Diagnostics(Diagnostics.Result.parse(
                "PROBE 9 -4 4 2 -4 1 0 10029 2 -4 1 0 10001 241 7 0 0 241 8 0 0"),
                "移动数据", Uplink.Validation.VALIDATED, "hysteria2", false);
        assertTrue(stalled.text().contains("均未收到回包"));
        Diagnostics loss = new Diagnostics(Diagnostics.Result.parse(
                "PROBE 9 6012 4 2 -4 1 0 10002 4 204 1 5287 6012 780 28 17 6 600 15 12 3"),
                "移动数据", Uplink.Validation.VALIDATED, "hysteria2", false);
        assertTrue(loss.text().contains("丢包迹象"));
        assertNotNull(Diagnostics.Result.parse("PROBE 9 2001 4 4 204 5 1000 2001 5 0 0 0 500"));
        assertNull(Diagnostics.Result.parse("PROBE 9 -4 4 5 0 0 0 500 2 -4 1 0 10000"));
        assertNull(Diagnostics.Result.parse("PROBE 9 6012 4 5 0 0 0 7512 4 204 1 5287 6012 0 0 0 0 241 -1 12 1"));
        assertNull(Diagnostics.Result.parse("PROBE 9 6012 4 5 0 0 0 7512 4 204 1 5287 6012 0 0 0 0 text 5 12 1"));
    }
    @Test public void reportRefreshesAndCopyExcludesRawDetails() {
        int previous = TunnelService.state;
        boolean wasInspecting = TunnelService.inspecting;
        String previousMessage = TunnelService.message;
        try {
            TunnelService.state = TunnelService.UNVERIFIED;
            TunnelService.message = "private-name user secret 192.0.2.33:1234";
            TunnelService.latestReport = TunnelService.lastFailure =
                    diagnostic("PROBE 9 -4 4 1 -4 0 0 5001 1 -4 0 0 9003");
            ReflectionHelpers.callInstanceMethod(app,"render");
            TextView help = getField(app,"error");
            assertTrue(help.performClick());
            AlertDialog live = dialog();
            assertTrue(shadowOf(live).getMessage().toString().contains("连接节点超时"));
            assertEquals("复制报告", live.getButton(-3).getText().toString());
            TunnelService.inspecting = true;
            ReflectionHelpers.callInstanceMethod(app,"render");
            assertTrue(shadowOf(live).getMessage().toString().contains("正在检测"));
            click(live, -3);
            ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
            String copy = clipboard.getPrimaryClip().getItemAt(0).getText().toString();
            assertTrue(copy.contains("移动数据"));
            assertTrue(copy.contains("最近一次检测"));
            assertFalse(copy.contains("正在检测"));
            assertTrue(copy.contains("9003 ms"));
            assertFalse(copy.contains("192.0.2.33"));
            assertFalse(copy.contains("secret"));
            assertFalse(copy.contains("private-name"));
            TunnelService.state = TunnelService.ONLINE;
            TunnelService.latestReport = diagnostic("PROBE 9 340 4 4 204 10 100 340 0 0 0 0 0");
            ReflectionHelpers.callInstanceMethod(app,"render");
            String updated = shadowOf(live).getMessage().toString();
            assertTrue(updated.contains("检测通过"));
            assertTrue(updated.contains("上次异常"));
            assertTrue(updated.contains("连接节点超时"));
            click(live, -1);
        } finally {
            TunnelService.latestReport = TunnelService.lastFailure = null;
            TunnelService.inspecting = wasInspecting;
            TunnelService.state = previous;
            TunnelService.message = previousMessage;
        }
    }
    @Test public void cachedNewVersionAndPreference() {
        assertEquals(View.VISIBLE,banner.getVisibility());
        assertTrue(banner.getText().toString().contains("99.0"));
        assertTrue(banner.performClick());
        AlertDialog d=dialog();
        assertEquals("下载更新",d.getButton(-1).getText().toString());
        Switch t=toggle(d.getWindow().getDecorView());
        assertNotNull(t);
        assertFalse(t.isChecked());
        t.performClick();
        assertTrue(prefs.getBoolean("auto",false));
        click(d,-2);
        action.performClick();
        assertTrue(toggle(dialog().getWindow().getDecorView()).isChecked());
        assertNull(shadowOf(app).getNextStartedActivity());
    }
    @Test public void currentAndOlderAreHidden() {
        for (int ver : new int[]{code, code-1}) {
            prefs.edit().putString("feed",feed.replaceFirst("^[0-9]+ ",ver+" ")).commit();
            AppUpdates other=new AppUpdates(app,action,banner);
            assertEquals(View.GONE,banner.getVisibility());
            action.performClick();
            AlertDialog d=dialog();
            assertEquals("立即检查",d.getButton(-1).getText().toString());
            click(d,-3);
            Intent next=shadowOf(app).getNextStartedActivity();
            assertEquals(UpdateFeed.RELEASES,next.getDataString());
            other.destroy();
        }
    }
    @Test public void limitedReadOnlyGrant() throws Exception {
        UpdateProvider provider=Robolectric.setupContentProvider(UpdateProvider.class,"dev.vpslink.update");
        File apk=UpdateProvider.apk(app);
        Files.writeString(apk.toPath(),"abc");
        assertEquals(UpdateProvider.MIME,provider.getType(UpdateProvider.URI));
        try (var stream=new ParcelFileDescriptor.AutoCloseInputStream(provider.openFile(UpdateProvider.URI,"r"))){
            assertEquals("abc",new String(stream.readAllBytes()));
        }
        try(var cursor=provider.query(UpdateProvider.URI,null,null,null,null)){
            assertTrue(cursor.moveToFirst());
            assertEquals("VPSLink.apk",cursor.getString(0));
            assertEquals(3,cursor.getLong(1));
        }
        Uri evil=Uri.parse("content://dev.vpslink.update/../nodes.bin");
        assertThrows(FileNotFoundException.class,()->provider.openFile(evil,"r"));
        assertThrows(FileNotFoundException.class,()->provider.openFile(UpdateProvider.URI,"w"));
        assertNull(provider.query(evil,null,null,null,null));
    }
    @Test public void installationAlwaysGoesThroughAndroidSettingsAndInstaller() throws Exception {
        setField(updates,"ready",getField(updates,"next"));
        Files.writeString(UpdateProvider.apk(app).toPath(),"abc");
        ShadowPackageManager pm=shadowOf(app.getPackageManager());
        pm.setCanRequestPackageInstalls(false);
        action.performClick();
        click(dialog(),-1);
        assertNull(shadowOf(app).getNextStartedActivity());
        assertEquals("去设置",dialog().getButton(-1).getText().toString());
        click(dialog(),-1);
        Intent settings=shadowOf(app).getNextStartedActivity();
        assertEquals(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,settings.getAction());
        assertEquals("package:dev.vpslink",settings.getDataString());
        pm.setCanRequestPackageInstalls(true);
        updates.resume();
        Intent installer=shadowOf(app).getNextStartedActivity();
        assertEquals(Intent.ACTION_VIEW, installer.getAction());
        assertEquals(UpdateProvider.URI,installer.getData());
        assertEquals(UpdateProvider.MIME,installer.getType());
        assertTrue((installer.getFlags()&Intent.FLAG_GRANT_READ_URI_PERMISSION)!=0);
        assertEquals(0,installer.getFlags()&Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
    }
    private SigningInfo info(String hex){
        SigningInfo info=ReflectionHelpers.callConstructor(SigningInfo.class);
        ShadowSigningInfo shadow=org.robolectric.shadow.api.Shadow.extract(info);
        shadow.setSignatures(new Signature[]{new Signature(hex)});
        return info;
    }
    @Test public void onlyMatchingPackageSignerVersionAndAbi() throws Exception {
        ShadowPackageManager pm=shadowOf(app.getPackageManager());
        PackageInfo local=UpdatePackage.installed(app);
        local.signingInfo=info("ab01");
        pm.installPackage(local);
        PackageInfo candidate=new PackageInfo();
        candidate.packageName=local.packageName;
        candidate.setLongVersionCode(code+1);
        candidate.versionName="99.0";
        candidate.applicationInfo=new ApplicationInfo();
        candidate.applicationInfo.minSdkVersion=28;
        candidate.signingInfo=info("ab01");
        File apk=UpdateProvider.apk(app);
        try(ZipOutputStream out=new ZipOutputStream(new FileOutputStream(apk))){
            out.putNextEntry(new ZipEntry("lib/arm64-v8a/liblink.so"));
            out.write(42);
            out.closeEntry();
        }
        pm.setPackageArchiveInfo(apk.getAbsolutePath(),candidate);
        UpdateFeed.Release release=getField(updates,"next");
        assertNotNull(UpdatePackage.installed(app).signingInfo);
        UpdatePackage.verify(app,apk,release);
        candidate.signingInfo=info("ab02");
        assertThrows(UpdateFeed.Invalid.class,()-> UpdatePackage.verify(app,apk,release));
        candidate.signingInfo=info("ab01");
        candidate.packageName="dev.wrong";
        assertThrows(UpdateFeed.Invalid.class,()-> UpdatePackage.verify(app,apk,release));
        candidate.packageName=local.packageName;
        candidate.setLongVersionCode(code);
        assertThrows(UpdateFeed.Invalid.class,()-> UpdatePackage.verify(app,apk,release));
        candidate.setLongVersionCode(code+1);
        candidate.applicationInfo.minSdkVersion=35;
        assertThrows(UpdateFeed.Invalid.class,()-> UpdatePackage.verify(app,apk,release));
        candidate.applicationInfo.minSdkVersion=28;
        UpdateFeed.Release wrong=UpdateFeed.parse(feed.replace("arm64-v8a","x86_64"),new String[]{"x86_64"});
        assertThrows(UpdateFeed.Invalid.class,()-> UpdatePackage.verify(app,apk,wrong));
    }
}
