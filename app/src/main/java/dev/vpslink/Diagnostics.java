package dev.vpslink;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** A snapshot built from codes and durations, never raw exception text or a profile. */
final class Diagnostics {
    private static final int SKIPPED = 0, NODE = 1, TLS = 2, WEB = 3, PASS = 4, STOPPED = 5;

    private static final class Site {
        final int stage, code, nodeMs, tlsMs, totalMs;
        final long rttMs, sent, received, lost;

        Site(String[] fields, int offset, int stats) {
            stage = Integer.parseInt(fields[offset]);
            code = Integer.parseInt(fields[offset + 1]);
            nodeMs = Integer.parseInt(fields[offset + 2]);
            tlsMs = Integer.parseInt(fields[offset + 3]);
            totalMs = Integer.parseInt(fields[offset + 4]);
            boolean measured = fields.length == 22;
            rttMs = measured ? Long.parseLong(fields[stats]) : 0;
            sent = measured ? Long.parseLong(fields[stats + 1]) : 0;
            received = measured ? Long.parseLong(fields[stats + 2]) : 0;
            lost = measured ? Long.parseLong(fields[stats + 3]) : 0;
            if (stage < SKIPPED || stage > STOPPED || code < -9 || code > 599
                    || nodeMs < 0 || tlsMs < 0 || totalMs < 0 || nodeMs > totalMs || tlsMs > totalMs
                    || rttMs < 0 || sent < 0 || received < 0 || lost < 0
                    || (rttMs == 0 && (sent != 0 || received != 0 || lost != 0))
                    || (rttMs != 0 && (stage < TLS || stage > PASS))
                    || (stage == STOPPED && code != 0)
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
            if (stage == STOPPED) return name + " · 另一站点已通过，已停止等待";
            StringBuilder s = new StringBuilder(name).append(" · ").append(reason());
            if (stage == NODE) return s.append("（").append(totalMs).append(" ms）").toString();
            s.append(rttMs > 0 ? "\n打开代理流 " : "\n节点 ").append(nodeMs).append(" ms");
            int remainder = Math.max(0, totalMs - nodeMs - tlsMs);
            s.append("  ·  握手 ").append(stage == TLS ? remainder : tlsMs).append(" ms");
            if (stage != TLS) s.append("  ·  响应 ").append(remainder).append(" ms");
            if (rttMs > 0) {
                s.append("\nQUIC 往返 ").append(rttMs).append(" ms  ·  发 ").append(sent)
                        .append("  收 ").append(received).append("  丢包估计 ").append(lost);
            }
            return s.toString();
        }

        boolean noReply() {
            return rttMs > 0 && sent > 0 && received == 0 && code == -4;
        }
    }

    /** One shared Hysteria2 setup. Its counters belong to neither website individually. */
    private static final class Setup {
        final int attempts;
        final long sent, received, bytes;
        final boolean complete, written;

        Setup(String[] fields) {
            attempts = Integer.parseInt(fields[14]);
            sent = Long.parseLong(fields[15]);
            received = Long.parseLong(fields[16]);
            bytes = Long.parseLong(fields[17]);
            complete = fields[18].equals("1");
            written = fields.length == 20;
            if (written && (!complete || !fields[19].equals("1"))) throw new IllegalArgumentException();
            if (attempts < 1 || attempts > 2 || sent < 0 || received < 0 || bytes < received
                    || (!complete && !fields[18].equals("0"))
                    || (complete && (sent == 0 || received == 0))) throw new IllegalArgumentException();
        }

        String summary() {
            if (written) return "认证请求已写入，等待响应超时";
            if (complete) return "QUIC 已握手，节点会话建立超时";
            if (bytes > 0) return "收到数据，QUIC 握手超时";
            return sent > 0 ? "QUIC 超时，未观察到回包" : "QUIC 超时，未记录到发包";
        }

        String details() {
            return "QUIC 建连尝试 " + attempts + " 次"
                    + "\n尝试发送 " + sent + " 包  ·  收到 " + bytes + " 字节  ·  已处理 " + received + " 包";
        }

        String advice() {
            if (written) return "QUIC 已握手，手机已把认证请求交给传输层，无法确认服务端是否收到。请对照服务端认证日志和双向收发记录，检查回程丢包。";
            if (complete) return "请检查 Hysteria2 服务端的认证日志和负载。";
            if (bytes > 0) return "可查看服务端握手日志，核对 UDP 线路是否丢包。";
            if (sent == 0) return "请确认云渡有权使用当前网络，断开后重新连接。";
            return "同机 SS 节点可能共用故障线路，请先实测 TCP 网页。仅凭超时无法确定故障位置。";
        }
    }

    static final class Result {
        final long generation;
        final int delay, address;
        final Site first, second;
        final Setup setup;

        private Result(String[] f) {
            generation = Long.parseLong(f[1]);
            delay = Integer.parseInt(f[2]);
            address = Integer.parseInt(f[3]);
            first = new Site(f, 4, 14);
            second = new Site(f, 9, 18);
            setup = (f.length == 19 || f.length == 20) ? new Setup(f) : null;
            if (setup != null && (delay != -4 || !nodeTimeout(first) || !nodeTimeout(second)))
                throw new IllegalArgumentException();
            if (generation < 0 || first.stage == SKIPPED
                    || (second.stage == SKIPPED && first.stage != PASS)
                    || (first.stage == STOPPED && second.stage != PASS)
                    || (second.stage == STOPPED && first.stage != PASS)
                    || (first.stage == PASS && second.stage == PASS)
                    || (delay > 0) != (first.stage == PASS || second.stage == PASS))
                throw new IllegalArgumentException();
        }

        private static boolean nodeTimeout(Site site) {
            return site.stage == NODE && site.code == -4 && site.totalMs > 0
                    && site.nodeMs == 0 && site.tlsMs == 0;
        }

        static Result parse(String line) {
            String[] f = line.split(" ");
            if ((f.length != 14 && f.length != 19 && f.length != 20 && f.length != 22) || !f[0].equals("PROBE")) return null;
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

    boolean onNetwork(String name) { return network.equals(name); }
    boolean passed() { return result.delay > 0; }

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
            case 46: return "已配置 IPv4 和 IPv6，本次路径未确认";
            case -1: return "节点域名复查失败";
            case 1: return "节点域名复查通过";
            default: return "域名，由节点适配器处理";
        }
    }

    String summary() {
        if (result.delay >= 5000) return result.first.stage == PASS ? "Google 通过，响应较慢" : "Cloudflare 通过，响应较慢";
        if (result.first.stage == STOPPED) return "Cloudflare 检测通过";
        if (result.delay > 0) return result.first.stage == PASS ? "检测通过" : "备用站点通过";
        if (validation == Uplink.Validation.CAPTIVE) return "网络需要登录";
        if (result.address == -1) return "节点域名解析失败";
        Site a = result.first, b = result.second;
        if (a.code == -2 || b.code == -2) return "证书校验失败";
        if (protocol.equals("HYSTERIA2") && a.code == -4 && b.code == -4) {
            if (result.setup != null) return result.setup.summary();
            if (a.stage == NODE && b.stage == NODE) return "QUIC 节点连接超时";
            if (a.noReply() && b.noReply()) return "QUIC 暂无回包";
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
        Site passed = a.stage == PASS ? a : b;
        if (result.delay <= 0) {
            if (validation == Uplink.Validation.CAPTIVE) return "请先完成当前网络的网页登录，再重新检测。";
            if (a.code == -2 || b.code == -2) return "请检查手机日期、时间和服务端证书。不要关闭证书校验。";
        }
        if (hy2 && result.delay > 0 && passed.nodeMs > 5000)
            return "Hysteria2 建立会话用时较长，网页检测已通过。同一网络下后续请求可复用会话。";
        if (hy2 && a.noReply() && b.noReply())
            return "两次检测期间，手机发出了 QUIC 数据包，均未收到回包。请在同一地点对比 Wi-Fi 和移动数据，并核对服务端收发记录。无法据此确定是否有网络过滤。";
        if (hy2 && (result.delay <= 0 || result.delay >= 5000)
                && (a.lost >= 3 || b.lost >= 3 || a.rttMs >= 1000 || b.rttMs >= 1000))
            return "手机与节点之间的 QUIC 往返较慢或出现丢包迹象。请对比同一节点在 Wi-Fi 下的表现，核对移动网络的上行与回程。";
        if (result.delay >= 5000) {
            String phase = passed.tlsMs >= 5000 ? "网页握手" : passed.nodeMs >= 5000 ? "连接节点" : "网页检测";
            return "已通过代理收到网页响应，但" + phase + "耗时较长。若实际浏览也慢，请对比其他网页和同一网络下的其他节点。";
        }
        if (a.stage == STOPPED || b.stage == STOPPED)
            return "已通过代理收到网页响应。另一站点提前停止，未判定为超时。";
        if (result.delay > 0) return a.stage == PASS ? "本次经节点的 HTTPS 请求已通过。"
                : "备用站点已通过，当前节点可用。首个站点可能暂时不可达。";
        if (result.address == -1) return "手机未能解析节点域名。请核对配置中的服务器地址，换网络后重试。";
        if (a.code == -9 || b.code == -9) return "请检查节点的 IP 版本与当前网络是否匹配。有同一服务器的双栈地址时，可为 IPv4 节点设置 IPv6。";
        if (a.code == -7 && b.code == -7) return "连接被拒绝。请检查 VPS 上的代理服务是否运行、端口是否与配置一致。";
        String compare = otherPassed ? "同一节点曾在" + (network.equals("移动数据") ? " Wi-Fi " : "移动数据")
                + "下通过。" : "";
        if (hy2 && result.setup != null) return compare + result.setup.advice();
        if (otherPassed) compare += "请在当前网络换另一节点对比。";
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
            return compare + "至少一次已建立 Hysteria2 会话。网页握手还需要节点连到目标站点。若仅移动数据失败，请对比上行、回程和服务器出口，同机 SS 也可能受影响。";
        return compare + "节点连接已建立，但未完成网页加密握手。请核对节点参数、服务端出口和线路。"
                + (protocol.equals("SS") ? "SS 端口能连接也不能证明密码和加密方式正确。" : "");
    }

    String text() {
        String sites = protocol.equals("HYSTERIA2") && result.setup != null
                ? "两项检测都在等待同一节点会话，尚未向网站发送请求。"
                    + "\nGoogle 等待 " + result.first.totalMs + " ms  ·  Cloudflare 等待 " + result.second.totalMs + " ms"
                    + "\n\n" + result.setup.details()
                : result.first.line("Google") + "\n" + result.second.line("Cloudflare");
        return summary() + "  ·  " + time + "\n" + network + " · " + networkStatus()
                + "\n" + protocol + " · " + addressStatus()
                + "\n\n" + sites
                + (result.first.rttMs > 0 || result.second.rttMs > 0
                ? "\n\nQUIC 往返为平滑估计。收发和丢包为各次网页检测期间共享会话的统计，包含其他应用流量，不能相加。" : "")
                + "\n\n" + advice();
    }
}
