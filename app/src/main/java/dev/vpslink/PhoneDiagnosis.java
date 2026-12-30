package dev.vpslink;

import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;

import java.net.Inet4Address;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import static android.net.NetworkCapabilities.*;

/** A single, user-requested check on the app's physical default network. */
final class PhoneDiagnosis {
    interface Probe { DirectProbe.Result run(Network network); }

    final Network network;
    final String transport;
    private final String header;
    private DirectProbe.Result result;
    private String problem;

    private PhoneDiagnosis(Network network, String transport, String status, String problem) {
        this.network = network;
        this.transport = transport;
        this.header = "手机直连  ·  " + new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date())
                + "\n" + status;
        this.problem = problem;
    }

    static PhoneDiagnosis capture(ConnectivityManager cm) {
        try {
            // The VPN excludes this UID. Never pick an arbitrary secondary network
            // or try to bypass an unrelated VPN used by the device.
            Network active = cm.getActiveNetwork();
            NetworkCapabilities caps = active == null ? null : cm.getNetworkCapabilities(active);
            if (caps == null) return unavailable("手机没有可用的默认网络，请连接 Wi-Fi 或开启移动数据。");
            if (caps.hasTransport(TRANSPORT_VPN)) return unavailable("当前网络由 VPN 接管，无法单独验证直连。");
            String name = caps.hasTransport(TRANSPORT_CELLULAR) ? "移动数据"
                    : caps.hasTransport(TRANSPORT_WIFI) ? "Wi-Fi" : "其他网络";
            String validation = caps.hasCapability(NET_CAPABILITY_CAPTIVE_PORTAL) ? "需要网页登录"
                    : caps.hasCapability(NET_CAPABILITY_VALIDATED) ? "系统已验证" : "系统尚未验证";
            LinkProperties links = cm.getLinkProperties(active);
            String gateway = "未知", proxy = "未知", ipv6 = "未知";
            if (links != null) {
                gateway = "未发现";
                ipv6 = "未发现";
                for (RouteInfo route : links.getRoutes()) {
                    if (route.isDefaultRoute() && route.getGateway() instanceof Inet4Address
                            && !route.getGateway().isAnyLocalAddress()) {
                        gateway = "已配置";
                    }
                    if (route.isDefaultRoute() && route.getDestination().getAddress()
                            instanceof java.net.Inet6Address) ipv6 = "已配置";
                }
                proxy = links.getHttpProxy() == null ? "未配置" : "已配置";
            }
            return new PhoneDiagnosis(active, name, name + " · " + validation
                    + "\nIPv4 网关" + gateway + "  ·  IPv6 默认路由" + ipv6 + "\n网络代理" + proxy, null);
        } catch (RuntimeException e) {
            return unavailable("无法读取手机网络状态，请稍后重试。");
        }
    }

    private static PhoneDiagnosis unavailable(String message) {
        return new PhoneDiagnosis(null, "", "", message);
    }

    boolean running() { return result == null && problem == null; }

    void finish(Network current, DirectProbe.Result response) {
        checkNetwork(current);
        if (!running()) return;
        if (response == null) problem = "未能完成检测，请重试。";
        else result = response;
    }

    void checkNetwork(Network current) {
        if (problem == null && !network.equals(current)) {
            result = null;
            problem = "网络已切换，请再次点「一键检测」。";
        }
    }

    String text(Diagnostics node) {
        if (problem != null) return "手机直连\n" + problem;
        if (running()) return header + "\n正在检测 Ping、DNS 和百度 HTTPS…";
        String comparison = "";
        if (node != null && node.onNetwork(transport)) {
            if (result.httpsResponded && !node.passed())
                comparison = "\n\n百度直连有响应，节点检测未通过。请对比同一节点在另一网络下的结果。";
            else if (!result.httpsResponded && !node.passed())
                comparison = "\n\n直连和节点检测均未通过。请先检查手机网络和联网权限。";
            else if (!result.httpsResponded)
                comparison = "\n\n节点检测通过，百度直连未通过。可用其他网站确认直连情况。";
            else comparison = "\n\n百度直连和节点检测均有响应。";
        }
        return header + "\n" + result.text + comparison;
    }
}
