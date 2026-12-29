package dev.vpslink;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** A snapshot built from codes and durations, never raw exception text or a profile. */
final class Diagnostics {
    private static final int SKIPPED = 0, NODE = 1, TLS = 2, WEB = 3, PASS = 4;

    private static final class Site {
        final int stage, code, nodeMs, tlsMs, totalMs;

        Site(String[] fields, int offset) {
            stage = Integer.parseInt(fields[offset]);
            code = Integer.parseInt(fields[offset + 1]);
            nodeMs = Integer.parseInt(fields[offset + 2]);
            tlsMs = Integer.parseInt(fields[offset + 3]);
            totalMs = Integer.parseInt(fields[offset + 4]);
            if (stage < SKIPPED || stage > PASS || code < -9 || code > 599
                    || nodeMs < 0 || tlsMs < 0 || totalMs < 0 || nodeMs > totalMs || tlsMs > totalMs
                    || (stage == PASS && code != 204)) throw new IllegalArgumentException();
        }

        String reason() {
            if (stage == PASS) return "通过";
            if (stage == SKIPPED) return "无需检测";
            if (code > 0) return "返回 HTTP " + code;
            String phase = stage == NODE ? "连接节点" : stage == TLS ? "TLS 握手" : "等待响应";
            if (code == -4) return phase + "超时";
            if (code == 0) return phase + "失败";
            return TunnelService.failureReason(code) + "（" + phase + "）";
        }

        String line(String name) {
            if (stage == SKIPPED) return name + " · 无需检测";
            StringBuilder s = new StringBuilder(name).append(" · ").append(reason());
            if (stage == NODE) return s.append("（").append(totalMs).append(" ms）").toString();
            s.append("\n节点 ").append(nodeMs).append(" ms");
            int remainder = Math.max(0, totalMs - nodeMs - tlsMs);
            if (stage == TLS) return s.append("  ·  握手 ").append(remainder).append(" ms").toString();
            return s.append("  ·  握手 ").append(tlsMs).append(" ms  ·  响应 ")
                    .append(remainder).append(" ms").toString();
        }
    }

    static final class Result {
        final long generation;
        final int delay, address;
        final Site first, second;

        private Result(String[] f) {
            generation = Long.parseLong(f[1]);
            delay = Integer.parseInt(f[2]);
            address = Integer.parseInt(f[3]);
            first = new Site(f, 4);
            second = new Site(f, 9);
            if (generation < 0 || first.stage == SKIPPED || (first.stage == PASS) != (second.stage == SKIPPED)
                    || (delay > 0) != (first.stage == PASS || second.stage == PASS))
                throw new IllegalArgumentException();
        }

        static Result parse(String line) {
            String[] f = line.split(" ");
            if (f.length != 14 || !f[0].equals("PROBE")) return null;
            try { return new Result(f); }
            catch (IllegalArgumentException invalid) { return null; }
        }
    }

    private final Result result;
    private final String network, protocol, time;
    private final Uplink.Validation validation;
    private final boolean otherPassed;

    Diagnostics(Result result, String network, Uplink.Validation validation, String protocol, boolean otherPassed) {
        this.result = result;
        this.network = network;
        this.validation = validation;
        // Both labels are supplied by the app, never the imported node name.
        this.protocol = protocol.toUpperCase(Locale.ROOT);
        this.otherPassed = otherPassed;
        time = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
    }

    private String networkStatus() {
        switch (validation) {
            case VALIDATED: return "系统已验证";
            case CAPTIVE: return "网络需要登录";
            case UNCONFIRMED: return "系统尚未确认可上网";
            default: return "系统状态未知";
        }
    }

    private String addressStatus() {
        switch (result.address) {
            case 4: return "IPv4，无需 DNS 解析";
            case 6: return "IPv6，无需 DNS 解析";
            case -1: return "节点域名复查失败";
            case 1: return "节点域名复查通过";
            default: return "域名，由节点适配器处理";
        }
    }

    String summary() {
        if (result.delay > 0) return result.first.stage == PASS ? "检测通过" : "备用站点通过";
        if (validation == Uplink.Validation.CAPTIVE) return "网络需要登录";
        if (result.address == -1) return "节点域名解析失败";
        Site a = result.first, b = result.second;
        if (a.code == -2 || b.code == -2) return "证书校验失败";
        if (protocol.equals("HYSTERIA2") && a.code == -4 && b.code == -4) {
            if (a.stage == NODE && b.stage == NODE) return "QUIC 节点连接超时";
            if (a.stage != WEB && b.stage != WEB) return "节点已连，网页握手超时";
        }
        if (a.stage == b.stage && a.code == b.code) return a.reason();
        if (a.stage == NODE && b.stage == NODE) return "无法连接节点";
        if (a.stage == WEB || b.stage == WEB) return "网页检测未通过";
        return "代理连接不稳定";
    }

    private String advice() {
        Site a = result.first, b = result.second;
        boolean hy2 = protocol.equals("HYSTERIA2");
        if (hy2 && result.delay > 0 && Math.max(a.nodeMs, b.nodeMs) > 5000)
            return "Hysteria2 建立会话用时较长，网页检测已通过。同一网络下后续请求可复用会话。";
        if (result.delay > 0) return a.stage == PASS ? "本次经节点的 HTTPS 请求已通过。"
                : "备用站点已通过，当前节点可用。首个站点可能暂时不可达。";
        if (validation == Uplink.Validation.CAPTIVE) return "请先完成当前网络的网页登录，再重新检测。";
        if (a.code == -2 || b.code == -2) return "请检查手机日期、时间和服务端证书。不要关闭证书校验。";
        if (result.address == -1) return "手机未能解析节点域名。请核对配置中的服务器地址，换网络后重试。";
        if (a.code == -9 || b.code == -9) return "请检查节点地址的 IP 版本，优先尝试支持 IPv4 的节点。";
        if (a.code == -7 && b.code == -7) return "连接被拒绝。请检查 VPS 上的代理服务是否运行、端口是否与配置一致。";
        String compare = otherPassed ? "同一节点曾在" + (network.equals("移动数据") ? " Wi-Fi " : "移动数据")
                + "下通过。请在当前网络换另一节点对比。" : "";
        if (a.stage == NODE && b.stage == NODE) {
            if (validation == Uplink.Validation.UNCONFIRMED && !otherPassed)
                return "系统也未确认网络可用。先断开 VPN 检查普通网页，若能上网，再核对节点端口和服务状态。";
            if (hy2 && a.code == -4 && b.code == -4)
                return compare + "Hysteria2 通过 UDP 建立 QUIC 会话。请对比 Wi-Fi 和移动数据，检查服务器的 UDP 端口与防火墙。仅凭超时无法确定是否有网络过滤。";
            String next = otherPassed ? compare : "请换网络对比同一节点，并检查 VPS 服务和防火墙。";
            return next + "运营商路由或网络过滤也可能造成此现象，无法仅凭超时判断是否为 GFW。";
        }
        if (a.stage == WEB || b.stage == WEB)
            return compare + "至少一次已完成 TLS 握手。请试开其他网页，核对节点出口和检测站点是否可用。";
        if (hy2)
            return compare + "至少一次已建立 Hysteria2 会话。网页握手还需要节点连到目标站点。若仅移动数据失败，可在同一网络试用 SS 节点，对比 UDP 线路和服务器出口。";
        return compare + "节点连接已建立，但未完成网页加密握手。请核对节点参数、服务端出口和线路。"
                + (protocol.equals("SS") ? "SS 端口能连接也不能证明密码和加密方式正确。" : "");
    }

    String text() {
        return summary() + "  ·  " + time + "\n" + network + " · " + networkStatus()
                + "\n" + protocol + " · " + addressStatus()
                + "\n\n" + result.first.line("Google") + "\n" + result.second.line("Cloudflare")
                + "\n\n" + advice();
    }
}
