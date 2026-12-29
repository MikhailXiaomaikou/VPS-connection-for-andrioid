package dev.vpslink;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLHandshakeException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30)
public class DirectProbeTest {
    private static final class Reply extends HttpURLConnection {
        boolean closed;

        Reply(int status) throws IOException {
            super(new URL("https://example.invalid/"));
            responseCode = status;
        }

        @Override public int getResponseCode() throws IOException {
            if (responseCode == -1) throw new SSLHandshakeException("private hostname");
            return responseCode;
        }
        @Override public void disconnect() { closed = true; }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() { throw new AssertionError("must stay offline"); }
    }

    private static InetAddress[] addresses() throws UnknownHostException {
        return new InetAddress[]{
            InetAddress.getByAddress(new byte[]{(byte) 192, 0, 2, 5}),
            InetAddress.getByAddress(new byte[16])
        };
    }

    @Test public void filteredIcmpDoesNotInvalidateHttps() throws Exception {
        Reply reply = new Reply(200);
        DirectProbe.Result result = DirectProbe.check(() -> new int[3],
                DirectProbeTest::addresses, () -> reply, 2000);
        assertTrue(result.httpsResponded);
        assertTrue(result.text.startsWith("百度直连成功"));
        assertTrue(result.text.contains("收到 0/3 个回包"));
        assertTrue(result.text.contains("IPv4 / IPv6"));
        assertFalse(result.text.contains("192.0.2.5"));
        assertEquals("HEAD", reply.getRequestMethod());
        assertFalse(reply.getInstanceFollowRedirects());
        assertFalse(reply.getUseCaches());
        assertTrue(reply.getConnectTimeout() > 0 && reply.getReadTimeout() > 0);
        assertTrue(reply.closed);
    }

    @Test public void serverStatusAndUnsupportedPingStayDistinct() throws Exception {
        Reply reply = new Reply(403);
        DirectProbe.Result result = DirectProbe.check(() -> { throw new SecurityException("secret"); },
                DirectProbeTest::addresses, () -> reply, 2000);
        assertTrue(result.httpsResponded);
        assertTrue(result.text.contains("有响应，返回 HTTP 403"));
        assertTrue(result.text.contains("不支持"));
        assertFalse(result.text.contains("secret"));
    }

    @Test public void errorsAreSanitizedAndPingAveragesOnlyReplies() throws Exception {
        Reply reply = new Reply(-1);
        DirectProbe.Result result = DirectProbe.check(() -> new int[]{30, 0, 60},
                () -> { throw new UnknownHostException("secret"); }, () -> reply, 2000);
        assertFalse(result.httpsResponded);
        assertTrue(result.text.contains("2/3 个回包，平均 45 ms"));
        assertTrue(result.text.contains("DNS · 解析失败"));
        assertTrue(result.text.contains("TLS"));
        assertFalse(result.text.contains("secret"));
        assertFalse(result.text.contains("private hostname"));
        assertTrue(reply.closed);
    }

    @Test public void deadlineCancelsOnlyUnfinishedTasks() throws Exception {
        Reply reply = new Reply(204);
        CountDownLatch interrupted = new CountDownLatch(1);
        DirectProbe.Result result = DirectProbe.check(() -> new int[]{1, 1, 2}, () -> {
            try { Thread.sleep(10000); }
            catch (InterruptedException e) { interrupted.countDown(); throw e; }
            return addresses();
        }, () -> reply, 500);
        assertTrue(interrupted.await(1, TimeUnit.SECONDS));
        assertTrue(result.httpsResponded);
        assertTrue(result.text.contains("DNS · 检测超时"));
        assertTrue(result.text.contains("HTTP 204"));
    }

    @Test public void missingNetworkNeverFallsBackToDefault() {
        assertFalse(DirectProbe.run(null).httpsResponded);
    }
}
