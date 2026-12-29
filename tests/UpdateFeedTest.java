package dev.vpslink;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InterruptedIOException;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public final class UpdateFeedTest {
    private static int checks;
    private static final String HASH = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final String ARM = "arm64-v8a 3 " + HASH;
    private static final String X86 = "x86_64 3 " + HASH;
    private static final String TEXT = "3 1.2 tag\n" + ARM + "\n" + X86 + "\n";
    private static final String[] ABIS = {"arm64-v8a", "armeabi-v7a"};

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Failed check " + (checks + 1));
        checks++;
    }

    private interface Attempt { void run() throws Exception; }
    private static void rejected(Attempt action) throws Exception {
        try {
            action.run();
            throw new AssertionError("Invalid update accepted at check " + (checks + 1));
        } catch (UpdateFeed.Invalid expected) { checks++; }
    }

    private static ByteArrayInputStream data(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.US_ASCII));
    }

    public static void main(String[] args) throws Exception {
        long day = 86_400_000L;
        check(!UpdateFeed.due(false, 0, day));
        check(UpdateFeed.due(true, 0, day));
        check(!UpdateFeed.due(true, 100, 100 + day - 1));
        check(UpdateFeed.due(true, 100, 100 + day));
        check(UpdateFeed.due(true, day, 0));
        check(TEXT.equals(UpdateFeed.readFeed(data(TEXT))));
        int[] requests = {0};
        check(TEXT.equals(UpdateFeed.fetch(address -> {
            if (++requests[0] == 1) {
                check(address.equals(UpdateFeed.LATEST));
                throw new IOException("raw host unavailable");
            }
            check(address.equals(UpdateFeed.API) && UpdateFeed.trusted(new URL(address)));
            return data(TEXT);
        })));
        check(requests[0] == 2);
        rejected(() -> UpdateFeed.fetch(address -> {
            check(address.equals(UpdateFeed.LATEST));
            return data("x".repeat(UpdateFeed.MAX_FEED + 1));
        }));
        rejected(() -> UpdateFeed.readFeed(data("A".repeat(UpdateFeed.MAX_FEED + 1))));
        UpdateFeed.Release arm = UpdateFeed.parse(TEXT, ABIS);
        check(arm.code == 3 && arm.name.equals("1.2") && arm.size == 3 && arm.hash.equals(HASH));
        check(arm.url.equals("https://raw.githubusercontent.com/MikhailXiaomaikou/VPS-connection-for-andrioid/refs/tags/v1.2/dist/VPSLink-arm64-v8a.apk"));
        UpdateFeed.Release x86 = UpdateFeed.parse(TEXT.replace("tag", "release").replace("\n", "\r\n"),
                new String[]{"x86_64", "arm64-v8a"});
        check(x86.abi.equals("x86_64"));
        check(x86.alternate == null);
        check(arm.alternate.equals("https://api.github.com/repos/MikhailXiaomaikou/VPS-connection-for-andrioid/contents/dist/VPSLink-arm64-v8a.apk?ref=v1.2"));
        check(x86.url.equals("https://github.com/MikhailXiaomaikou/VPS-connection-for-andrioid/releases/download/v1.2/VPSLink-x86_64.apk"));
        rejected(() -> UpdateFeed.parse(TEXT, new String[]{"x86"}));
        for (String bad : Arrays.asList("", "3 1.2 tag", "3 1.2 tag\n" + X86,
                TEXT.replace("tag", "http"), TEXT.replace("1.2", "../../x"), TEXT.replace("1.2", "2"),
                TEXT.replace("3 1.2", "0 1.2"), TEXT.replace("3 1.2", "9999999999999 1.2"),
                TEXT.replace("x86_64", "arm64-v8a"), TEXT.replace("x86_64", "x86/64"),
                TEXT.replace(" 3 ", " 0 "), TEXT.replace(" 3 ", " -1 "),
                TEXT.replace(" 3 ", " 104857601 "), TEXT.replace(" 3 ", " 9999999999 "),
                TEXT.replace(HASH, "<hash>"), TEXT.replace(HASH, HASH + "0"),
                TEXT + "other\n", TEXT + "\n".repeat(1024))) {
            rejected(() -> UpdateFeed.parse(bad, ABIS));
        }
        for (String url : Arrays.asList(UpdateFeed.LATEST, arm.url, x86.url,
                "https://release-assets.githubusercontent.com/download?key=example",
                "https://objects.githubusercontent.com:443/file")) check(UpdateFeed.trusted(new URL(url)));
        for (String url : Arrays.asList("http://github.com/file", "https://github.com:8080/file",
                "https://github.com.evil.invalid/f", "https://evil.invalid/file",
                "https://github.com@evil.invalid/f", "https://user@github.com/f",
                "file:///tmp/not-an-update", "https://127.0.0.1/")) check(!UpdateFeed.trusted(new URL(url)));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        UpdateFeed.download(arm, out, p -> {}, address -> {
            check(address.equals(arm.url));
            return data("abc");
        });
        check(out.toString("US-ASCII").equals("abc"));
        out.reset();
        requests[0] = 0;
        UpdateFeed.download(arm, out, p -> {}, address -> {
            if (++requests[0] == 1) throw new IOException("raw domain unavailable");
            check(arm.alternate.equals(address));
            return data("abc");
        });
        check(requests[0] == 2 && out.toString("US-ASCII").equals("abc"));
        out.reset();
        rejected(() -> UpdateFeed.download(arm, out, p -> {}, address -> {
            check(arm.url.equals(address));
            return data("not an APK");
        }));
        out.reset();
        int[] progress = {-1};
        UpdateFeed.copyVerified(arm, data("abc"), out, value -> progress[0] = value);
        check(out.toString("US-ASCII").equals("abc") && progress[0] == 100);
        for (String bad : Arrays.asList("ab", "abcd", "abd", "")) {
            rejected(() -> UpdateFeed.copyVerified(arm, data(bad), out, p -> {}));
        }
        try {
            UpdateFeed.copyVerified(arm, data("abc"), out, p -> { throw new InterruptedIOException(); });
            throw new AssertionError("Cancellation ignored");
        } catch (InterruptedIOException expected) { checks++; }

        // Optional offline check of actual release files (feed path, directory with APKs).
        if (args.length == 2) {
            String feed;
            try (var input = Files.newInputStream(Path.of(args[0]))) {
                feed = UpdateFeed.readFeed(input);
            }
            for (String abi : new String[]{"arm64-v8a", "x86_64"}) {
                UpdateFeed.Release release = UpdateFeed.parse(feed, new String[]{abi});
                try (var in = Files.newInputStream(Path.of(args[1], "VPSLink-" + abi + ".apk"))) {
                    UpdateFeed.copyVerified(release, in, java.io.OutputStream.nullOutputStream(), p -> {});
                    check(release.abi.equals(abi));
                }
            }
        }
        if (args.length == 1 && (args[0].equals("--live") || args[0].equals("--live-api"))) {
            boolean simulateRawOutage = args[0].equals("--live-api");
            UpdateFeed.Route route = address -> {
                if (simulateRawOutage && new URL(address).getHost().equals("raw.githubusercontent.com"))
                    throw new IOException("Simulated raw host outage");
                return UpdateFeed.direct(address);
            };
            String feed = UpdateFeed.fetch(route);
            check(feed.equals(Files.readString(Path.of("updates.txt"))));
            for (String abi : new String[]{"arm64-v8a", "x86_64"}) {
                UpdateFeed.Release release = UpdateFeed.parse(feed, new String[]{abi});
                UpdateFeed.download(release, java.io.OutputStream.nullOutputStream(), p -> {}, route);
                System.out.println("Verified GitHub APK " + abi + " " + release.name + " " + release.hash);
            }
        }
        System.out.println("UpdateFeedTest: " + checks + " checks passed");
    }
}
