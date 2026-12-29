package dev.vpslink;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import javax.net.ssl.HttpsURLConnection;

/** The feed contains numbers and hashes only. Never follow a URL supplied by the feed. */
final class UpdateFeed {
    private static final String REPO = "MikhailXiaomaikou/VPS-connection-for-andrioid";
    private static final String RAW = "https://raw.githubusercontent.com/" + REPO;
    private static final String PROJECT = "https://github.com/" + REPO;
    static final String RELEASES = PROJECT + "/releases/latest";
    static final String LATEST = RAW + "/main/updates.txt";
    private static final String CONTENTS = "https://api.github.com/repos/" + REPO + "/contents/";
    static final String API = CONTENTS + "updates.txt?ref=main";
    static final int MAX_FEED = 1024;
    private static final int MAX_APK = 100 * 1024 * 1024;
    private static final long DAY = 24 * 60 * 60 * 1000L;

    static boolean due(boolean enabled, long last, long now) {
        return enabled && (last <= 0 || now < last || now - last >= DAY);
    }

    static final class Release {
        final int code, size;
        final String name, abi, hash, url, alternate;

        private Release(int code, String name, String abi, int size, String hash, String source) {
            this.code = code;
            this.name = name;
            this.abi = abi;
            this.size = size;
            this.hash = hash;
            String base = source.equals("tag") ? RAW + "/refs/tags/v" + name + "/dist/"
                    : PROJECT + "/releases/download/v" + name + "/";
            url = base + "VPSLink-" + abi + ".apk";
            alternate = source.equals("tag")
                    ? CONTENTS + "dist/VPSLink-" + abi + ".apk?ref=v" + name : null;
        }
    }

    static final class Invalid extends IOException {}

    // Format: versionCode versionName tag|release, then one "ABI bytes SHA256" row per APK.
    static Release parse(String text, String[] supported) throws Invalid {
        if (text.length() > MAX_FEED) throw new Invalid();
        String[] lines = text.split("\\r?\\n");
        if (lines.length < 2 || lines.length > 3) throw new Invalid();
        String[] header = lines[0].split(" ", -1);
        if (header.length != 3 || !header[0].matches("[1-9][0-9]{0,8}")
                || !header[1].matches("[0-9]{1,6}(\\.[0-9]{1,6}){1,2}")
                || !(header[2].equals("tag") || header[2].equals("release"))) throw new Invalid();
        int code = Integer.parseInt(header[0]);
        java.util.Map<String, Release> versions = new java.util.HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String[] row = lines[i].split(" ", -1);
            if (row.length != 3 || !(row[0].equals("arm64-v8a") || row[0].equals("x86_64"))
                    || !row[1].matches("[1-9][0-9]{0,8}") || !row[2].matches("[a-f0-9]{64}")
                    || versions.containsKey(row[0])) throw new Invalid();
            int size = Integer.parseInt(row[1]);
            if (size > MAX_APK) throw new Invalid();
            versions.put(row[0], new Release(code, header[1], row[0], size, row[2], header[2]));
        }
        for (String abi : supported) {
            if (versions.containsKey(abi)) return versions.get(abi);
        }
        throw new Invalid();
    }

    static boolean trusted(URL url) {
        String host = url.getHost();
        return "https".equals(url.getProtocol()) && url.getUserInfo() == null
                && (url.getPort() == -1 || url.getPort() == 443)
                && ("raw.githubusercontent.com".equals(host) || "github.com".equals(host) || "api.github.com".equals(host)
                    || "release-assets.githubusercontent.com".equals(host)
                    || "objects.githubusercontent.com".equals(host));
    }

    interface Route {
        InputStream open(String address) throws IOException;
    }

    static InputStream direct(String address) throws IOException {
        URL url = new URL(address);
        for (int i = 0; i <= 3; i++) {
            if (!trusted(url)) throw new Invalid();
            HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("User-Agent", "VPSLink-Android");
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (address.startsWith(CONTENTS)) connection.setRequestProperty("Accept", "application/vnd.github.raw+json");
            boolean ok = false;
            try {
                int status = connection.getResponseCode();
                if (status == 200) {
                    InputStream stream = connection.getInputStream();
                    ok = true;
                    return new FilterInputStream(stream) {
                        @Override public void close() throws IOException {
                            try { super.close(); }
                            finally { connection.disconnect(); }
                        }
                    };
                }
                String location = connection.getHeaderField("Location");
                if (location == null || (status != 301 && status != 302 && status != 303
                        && status != 307 && status != 308)) throw new IOException();
                url = new URL(url, location);
            } finally {
                if (!ok) connection.disconnect();
            }
        }
        throw new IOException();
    }

    static String fetch() throws IOException {
        return fetch(UpdateFeed::direct);
    }

    static String fetch(Route route) throws IOException {
        try (InputStream in = route.open(LATEST)) {
            return readFeed(in);
        } catch (Invalid badFeed) {
            throw badFeed;
        } catch (IOException unreachable) {
            if (Thread.currentThread().isInterrupted()) throw unreachable;
        }
        // The official Contents API also works without the raw content domain.
        try (InputStream in = route.open(API)) {
            return readFeed(in);
        }
    }

    static String readFeed(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[MAX_FEED];
        int count;
        while ((count = in.read(buf)) != -1) {
            if (out.size() + count > MAX_FEED) throw new Invalid();
            out.write(buf, 0, count);
        }
        return out.toString(StandardCharsets.US_ASCII.name());
    }

    interface Progress { void changed(int percent) throws InterruptedIOException; }

    static void download(Release release, OutputStream out, Progress progress) throws IOException {
        download(release, out, progress, UpdateFeed::direct);
    }

    static void download(Release release, OutputStream out, Progress progress, Route route) throws IOException {
        try (InputStream in = openApk(release, route)) {
            copyVerified(release, in, out, progress);
        }
    }

    private static InputStream openApk(Release release, Route route) throws IOException {
        try {
            return route.open(release.url);
        } catch (IOException unavailable) {
            // Only before accepting any payload. Never retry an integrity failure.
            if (release.alternate == null || unavailable instanceof Invalid
                    || Thread.currentThread().isInterrupted()) throw unavailable;
            return route.open(release.alternate);
        }
    }

    static void copyVerified(Release release, InputStream in, OutputStream out, Progress progress)
            throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        byte[] buf = new byte[32 * 1024];
        int total = 0, count, percent = -1;
        while ((count = in.read(buf)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            if (count > release.size - total) throw new Invalid();
            digest.update(buf, 0, count);
            out.write(buf, 0, count);
            total += count;
            int current = (int) (100L * total / release.size);
            if (percent != current) progress.changed(percent = current);
        }
        if (total != release.size) throw new Invalid();
        StringBuilder actual = new StringBuilder();
        for (byte b : digest.digest()) {
            actual.append(Character.forDigit((b & 255) >> 4, 16));
            actual.append(Character.forDigit(b & 15, 16));
        }
        if (!release.hash.contentEquals(actual)) throw new Invalid();
    }
}
