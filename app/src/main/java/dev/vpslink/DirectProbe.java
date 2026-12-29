package dev.vpslink;

import android.net.Network;
import android.system.Os;
import android.system.StructPollfd;

import java.io.FileDescriptor;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;

import static android.system.OsConstants.*;

/** Explicit phone-side checks. Every operation stays on the selected Android network. */
final class DirectProbe {
    private static final String HOST = "www.baidu.com";
    // Some Android versions do not interrupt a native resolver call. Limit both the
    // caller's wait and the total number of workers even if the user keeps retrying.
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            3, 3, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<>(3));
    static { WORKERS.allowCoreThreadTimeOut(true); }

    static final class Result {
        final String text;
        final boolean httpsResponded;

        Result(String text, boolean httpsResponded) {
            this.text = text;
            this.httpsResponded = httpsResponded;
        }
    }

    static Result run(Network network) {
        if (network == null) return new Result("暂无可检测的直连网络。", false);
        return check(() -> ping(network), () -> network.getAllByName(HOST),
                () -> (HttpURLConnection) network.openConnection(
                        new URL("https://" + HOST + "/"), Proxy.NO_PROXY), 12000);
    }

    private static final class Step {
        final String text;
        final int value;

        Step(String text, int value) {
            this.text = text;
            this.value = value;
        }
    }

    static Result check(Callable<int[]> echo, Callable<InetAddress[]> resolve,
                        Callable<HttpURLConnection> open, long timeoutMs) {
        try {
            List<Callable<Step>> tasks = Arrays.asList(
                    () -> pingResult(echo.call()), () -> dns(resolve), () -> web(open));
            List<Future<Step>> done = WORKERS.invokeAll(tasks, timeoutMs, TimeUnit.MILLISECONDS);
            Step ping = read(done.get(0), "设备或网络不支持本次检测");
            Step dns = read(done.get(1), "解析失败");
            Step web = read(done.get(2), "请求失败");
            boolean responded = web.value >= 100;
            String summary;
            if (web.value >= 200 && web.value < 300) summary = "百度直连成功";
            else if (responded) summary = "百度直连有响应，返回 HTTP " + web.value;
            else if (dns.value == 0) summary = "百度域名解析和直连检测均未通过";
            else summary = "域名解析成功，百度直连未通过";
            String text = summary + "\nPing · " + ping.text + "\nDNS · " + dns.text
                    + "\nHTTPS · " + web.text;
            if (ping.value == 0) text += "\n单凭 Ping 未通过无法判断断网。";
            return new Result(text, responded);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result("已取消直连检测。", false);
        } catch (RejectedExecutionException e) {
            return new Result("上次直连检测尚未结束，请稍后再试。", false);
        } finally {
            WORKERS.purge();
        }
    }

    private static Step read(Future<Step> step, String failure) throws InterruptedException {
        try {
            return step.get();
        } catch (CancellationException e) {
            return new Step("检测超时", 0);
        } catch (ExecutionException e) {
            // Never include resolver, socket or TLS exception messages in reports.
            return new Step(failure, 0);
        }
    }

    private static int elapsed(long start) {
        return Math.max(1, (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    private static Step dns(Callable<InetAddress[]> resolve) throws Exception {
        long start = System.nanoTime();
        boolean v4 = false, v6 = false;
        for (InetAddress address : resolve.call()) {
            v4 |= address instanceof Inet4Address;
            v6 |= address instanceof Inet6Address;
        }
        if (!v4 && !v6) return new Step("未取得地址", 0);
        String family = v4 ? (v6 ? "IPv4 / IPv6" : "IPv4") : "IPv6";
        return new Step("已解析 " + family + "（" + elapsed(start) + " ms）", 1);
    }

    private static Step web(Callable<HttpURLConnection> open) throws Exception {
        long start = System.nanoTime();
        HttpURLConnection connection = null;
        String error;
        try {
            connection = open.call();
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(4000);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("HEAD");
            int code = connection.getResponseCode();
            if (code >= 100 && code <= 599)
                return new Step("HTTP " + code + "（" + elapsed(start) + " ms）", code);
            error = "未收到有效响应";
        } catch (UnknownHostException e) {
            error = "域名解析失败";
        } catch (SocketTimeoutException e) {
            error = "连接或响应超时";
        } catch (SSLException e) {
            error = "TLS 握手或证书校验失败";
        } catch (IOException e) {
            error = "连接失败";
        } finally {
            if (connection != null) connection.disconnect();
        }
        return new Step(error + "（" + elapsed(start) + " ms）", 0);
    }

    // Linux ping sockets fill the ICMP identifier and checksum. A connected,
    // unprivileged datagram socket accepts replies only from this destination.
    private static int[] ping(Network network) throws Exception {
        InetAddress target = InetAddress.getByAddress(new byte[]{(byte) 223, 5, 5, 5});
        // Android's O_NONBLOCK equals SOCK_NONBLOCK and is public before API 29.
        FileDescriptor fd = Os.socket(AF_INET, SOCK_DGRAM | O_NONBLOCK, IPPROTO_ICMP);
        try {
            network.bindSocket(fd);
            Os.connect(fd, target, 0);
            StructPollfd socket = new StructPollfd();
            socket.fd = fd;
            socket.events = (short) POLLIN;
            StructPollfd[] poll = {socket};
            int[] times = new int[3];
            byte[] reply = new byte[64];
            for (int i = 0; i < times.length; i++) {
                if (i > 0) Thread.sleep(200);
                byte seq = (byte) (i + 1);
                byte[] request = {8, 0, 0, 0, 0, 0, 0, seq};
                long start = System.nanoTime();
                Os.write(fd, request, 0, request.length);
                int remaining = 1500;
                while (remaining > 0 && Os.poll(poll, remaining) > 0) {
                    if ((socket.revents & POLLIN) == 0) throw new IOException();
                    int size = Os.read(fd, reply, 0, reply.length);
                    if (size >= 8 && reply[0] == 0 && reply[1] == 0 && reply[6] == 0 && reply[7] == seq) {
                        times[i] = elapsed(start);
                        break;
                    }
                    remaining = 1500 - elapsed(start);
                }
            }
            return times;
        } finally {
            Os.close(fd);
        }
    }

    private static Step pingResult(int[] times) {
        int received = 0, total = 0;
        for (int ms : times) {
            if (ms <= 0) continue;
            received++;
            total += ms;
        }
        String text = "收到 " + received + "/" + times.length + " 个回包";
        if (received > 0) text += "，平均 " + total / received + " ms";
        return new Step(text, received);
    }
}
