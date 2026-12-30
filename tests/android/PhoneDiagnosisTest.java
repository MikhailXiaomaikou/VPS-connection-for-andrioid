package dev.vpslink;

import android.app.AlertDialog;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkProperties;
import android.net.RouteInfo;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.ProxyInfo;
import android.os.Looper;

import java.net.InetAddress;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipInputStream;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowNetwork;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

import static android.net.NetworkCapabilities.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, qualifiers = "zh-rCN-w360dp-h720dp")
public class PhoneDiagnosisTest {
    private MainActivity app;
    private ConnectivityManager cm;
    private Network active;
    private final AtomicInteger calls = new AtomicInteger();

    @Before public void setup() {
        RuntimeEnvironment.getApplication().getSharedPreferences("updates", 0).edit()
                .clear().putBoolean("auto", false).commit();
        app = Robolectric.buildActivity(MainActivity.class).setup().get();
        TunnelService.state = TunnelService.OFF;
        TunnelService.latestReport = TunnelService.lastFailure = null;
        TunnelService.inspecting = false;
        cm = app.getSystemService(ConnectivityManager.class);
        active = cm.getActiveNetwork();
        assertNotNull(active);
        capabilities(TRANSPORT_CELLULAR);
        LinkProperties links = new LinkProperties();
        links.setHttpProxy(ProxyInfo.buildDirectProxy("private.example", 7777));
        shadowOf(cm).setLinkProperties(active, links);
        PhoneDiagnosis.Probe stub = n -> {
            assertEquals(active, n);
            calls.incrementAndGet();
            return new DirectProbe.Result("百度直连成功\nPing · 3/3\nDNS · IPv4\nHTTPS · HTTP 200", true);
        };
        ReflectionHelpers.setField(app, "directProbe", stub);
    }

    private void capabilities(int transport) {
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        shadowOf(caps).addTransportType(transport);
        shadowOf(caps).addCapability(NET_CAPABILITY_VALIDATED);
        shadowOf(cm).setNetworkCapabilities(active, caps);
    }

    @After public void reset() {
        TunnelService.latestReport = TunnelService.lastFailure = null;
        TunnelService.state = TunnelService.OFF;
        TunnelService.inspecting = false;
    }

    private AlertDialog open() {
        ReflectionHelpers.callInstanceMethod(app, "diagnosis");
        return ShadowAlertDialog.getLatestAlertDialog();
    }

    private String copy(AlertDialog dialog) {
        assertTrue(dialog.getButton(-3).isEnabled());
        dialog.getButton(-3).performClick();
        return app.getSystemService(ClipboardManager.class)
                .getPrimaryClip().getItemAt(0).getText().toString();
    }

    @Test public void ipv6RouteDoesNotImplyAnIpv4GatewayOrRevealTheAddress() throws Exception {
        assertTrue(PhoneDiagnosis.capture(cm).text(null).contains("IPv6 默认路由未发现"));
        LinkProperties links = new LinkProperties();
        links.setInterfaceName("test0");
        InetAddress address = InetAddress.getByAddress(new byte[16]);
        InetAddress gw = InetAddress.getByName("2001:db8::7");
        RouteInfo route = RouteInfo.class.getConstructor(IpPrefix.class, InetAddress.class, String.class)
                .newInstance(new IpPrefix(address, 0), gw, "test0");
        assertTrue(links.addRoute(route));
        shadowOf(cm).setLinkProperties(active, links);
        String text = PhoneDiagnosis.capture(cm).text(null);
        assertTrue(text.contains("IPv6 默认路由已配置"));
        assertTrue(text.contains("IPv4 网关未发现"));
        assertFalse(text.contains("2001:"));
        assertFalse(text.contains("test0"));
    }

    @Test public void oneTapWithoutVpnNoImplicitProbeAndSafeCopy() throws Exception {
        AlertDialog d = open();
        assertEquals("一键检测", d.getButton(-2).getText().toString());
        assertTrue(shadowOf(d).getMessage().toString().contains("直连 223.5.5.5"));
        assertFalse(d.getButton(-3).isEnabled());
        assertEquals(0, calls.get());
        d.getButton(-2).performClick();
        assertFalse(d.getButton(-2).isEnabled());
        Future<?> task = ReflectionHelpers.getField(app,"phoneTask");
        task.get(3, TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, calls.get());
        assertTrue(d.getButton(-2).isEnabled());
        String report = copy(d);
        assertTrue(report.contains("手机直连"));
        assertTrue(report.contains("移动数据"));
        assertTrue(report.contains("网络代理已配置"));
        assertTrue(report.contains("HTTP 200"));
        assertFalse(report.contains("private.example"));
        assertFalse(report.contains("7777"));
        assertFalse(report.contains("上次节点检测"));
        assertNull(cm.getBoundNetworkForProcess());
    }

    @Test public void existingVpnOrMissingNetworkNeverTriggersDirectRequest() {
        capabilities(TRANSPORT_VPN);
        AlertDialog d = open();
        d.getButton(-2).performClick();
        assertTrue(copy(d).contains("VPN 接管"));
        shadowOf(cm).setActiveNetworkInfo(null);
        d.getButton(-2).performClick();
        assertTrue(copy(d).contains("没有可用"));
        assertEquals(0, calls.get());
    }

    @Test public void discardsOldResultsOnHandoverAndComparesOnlyCurrentNetwork() {
        PhoneDiagnosis test = PhoneDiagnosis.capture(cm);
        Diagnostics.Result expired = Diagnostics.Result.parse("PROBE 8 -4 4 1 -4 0 0 5001 2 -4 225 0 10228");
        Diagnostics cell = new Diagnostics(expired, "移动数据", Uplink.Validation.VALIDATED, "ss", false);
        Diagnostics wifi = new Diagnostics(expired, "Wi-Fi", Uplink.Validation.VALIDATED, "ss", false);
        test.finish(active, new DirectProbe.Result("百度直连成功", true));
        assertTrue(test.text(cell).contains("节点检测未通过"));
        assertFalse(test.text(wifi).contains("节点检测未通过"));
        test.checkNetwork(ShadowNetwork.newInstance(9999));
        assertFalse(test.text(cell).contains("百度直连成功"));
        assertTrue(test.text(cell).contains("网络已切换"));
    }

    private AlertDialog waitingForNode() throws Exception {
        TunnelService.state = TunnelService.UNVERIFIED;
        TunnelService.inspecting = true;
        TunnelService.latestReport = TunnelService.lastFailure = new Diagnostics(Diagnostics.Result.parse(
                "PROBE 8 -4 4 1 -4 0 0 15001 1 -4 0 0 13502"),
                "移动数据", Uplink.Validation.VALIDATED, "hysteria2", false);
        AlertDialog d = open();
        d.getButton(-2).performClick();
        Future<?> task = ReflectionHelpers.getField(app, "phoneTask");
        task.get(3, TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        assertFalse(d.getButton(-2).isEnabled());
        assertFalse(d.getButton(-3).isEnabled());
        String pending = shadowOf(d).getMessage().toString();
        assertTrue(pending.contains("百度直连成功"));
        assertTrue(pending.contains("正在检测节点"));
        assertFalse(pending.contains("15001 ms"));
        return d;
    }

    @Test public void combinedReportUsesFreshNodeOnly() throws Exception {
        AlertDialog d = waitingForNode();
        Diagnostics.Result failure = Diagnostics.Result.parse("PROBE 8 -4 4 1 -4 0 0 5001 2 -4 225 0 10228");
        TunnelService.latestReport = new Diagnostics(failure, "移动数据", Uplink.Validation.VALIDATED, "ss", false);
        TunnelService.inspecting = false;
        ReflectionHelpers.callInstanceMethod(app, "refreshDiagnosis");
        assertTrue(d.getButton(-2).isEnabled());
        String both = copy(d);
        assertTrue(both.contains("百度直连有响应，节点检测未通过"));
        assertTrue(both.contains("本次节点检测"));
        assertTrue(both.contains("225 ms"));
        assertFalse(both.contains("15001 ms"));
        TunnelService.latestReport = TunnelService.lastFailure;
        assertEquals(both, copy(d));
    }

    @Test public void disconnectWhileWaitingKeepsOnlyDirectResult() throws Exception {
        AlertDialog d = waitingForNode();
        TunnelService.state = TunnelService.OFF;
        ReflectionHelpers.callInstanceMethod(app, "refreshDiagnosis");
        String report = copy(d);
        assertTrue(report.contains("百度直连成功"));
        assertTrue(report.contains("云渡未连接"));
        assertFalse(report.contains("15001 ms"));
    }

    @Test public void networkChangeCancelsCombinedCheck() throws Exception {
        AlertDialog d = waitingForNode();
        shadowOf(cm).setActiveNetworkInfo(null);
        ReflectionHelpers.callInstanceMethod(app, "refreshDiagnosis");
        assertTrue(d.getButton(-2).isEnabled());
        String report = copy(d);
        assertTrue(report.contains("网络已切换"));
        assertFalse(report.contains("百度直连成功"));
        assertFalse(report.contains("15001 ms"));
    }

    @Test public void lostNodeResultNeverBlocksCopyForever() throws Exception {
        AlertDialog d = waitingForNode();
        ShadowSystemClock.advanceBy(71, TimeUnit.SECONDS);
        ReflectionHelpers.callInstanceMethod(app, "refreshDiagnosis");
        assertTrue(d.getButton(-2).isEnabled());
        String report = copy(d);
        assertTrue(report.contains("未收到本次节点检测结果"));
        assertFalse(report.contains("15001 ms"));
    }

    @Test public void helpExportsOnlyTheFixedWindowsBatchFile() throws Exception {
        ReflectionHelpers.callInstanceMethod(app, "help");
        AlertDialog help = ShadowAlertDialog.getLatestAlertDialog();
        assertEquals("导出电脑检测脚本", help.getButton(-2).getText().toString());
        help.getButton(-2).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        Intent pick = shadowOf(app).getNextStartedActivityForResult().intent;
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, pick.getAction());
        assertEquals("application/zip", pick.getType());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        app.writeCheck(output);
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(output.toByteArray()))) {
            assertEquals("Yundu-Hotspot.cmd", zip.getNextEntry().getName());
            String script = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(script.startsWith("@echo off\r\n"));
            assertFalse(script.replace("\r\n","").contains("\n"));
            for (String tool : new String[]{"ping.exe","nslookup.exe","curl.exe","notepad.exe"})
                assertTrue(script.contains(tool));
            assertNull(zip.getNextEntry());
        }
    }
}
