package dev.vpslink;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Keep untrusted pasted text out of process arguments, URLs, logs and temporary files. */
final class ImportText {
    private ImportText() {}

    private static final Pattern LINKS = Pattern.compile("(?i)^[a-z][a-z0-9+.-]*://");
    private static final Pattern BASE64 = Pattern.compile("[a-zA-Z0-9+/=_\\r\\n-]{16,}");

    private static final Pattern NODE_START = Pattern.compile("^(?:- +)?(?:name:|type:|server:|port:|\\{)");
    private static final Pattern SIBLING = Pattern.compile("(?m)^( +)(- +|name:|type:|server:|port:)");

    // Only one explicitly pasted HTTPS link can trigger a download. Never follow
    // further subscription links found in a downloaded file or a list of nodes.
    static boolean subscription(String text) {
        String value = text.trim();
        if (!value.regionMatches(true, 0, "https://", 0, 8)) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) return false;
        }
        return true;
    }

    static List<Profiles.Node> parse(String input, String executable) throws IOException, InterruptedException {
        if (input.length() > Profiles.MAX_BYTES || input.getBytes(StandardCharsets.UTF_8).length > Profiles.MAX_BYTES)
            throw new Profiles.InputError("配置超过 2 MB，请选择较小的文件。");
        String text = input.trim();
        if (text.isEmpty()) throw new Profiles.InputError("请先粘贴配置。");
        if (text.regionMatches(true, 0, "http://", 0, 7))
            throw new Profiles.InputError("订阅地址必须使用 HTTPS。");
        if (LINKS.matcher(text).find() || BASE64.matcher(text).matches())
            return convert(text, executable);
        // Keep indentation intact. Selecting from the first visible character
        // in a text editor can drop only the first line's leading spaces.
        try {
            return Profiles.parse(input);
        } catch (Profiles.InputError error) {
            Matcher sibling = SIBLING.matcher(text);
            if (!NODE_START.matcher(text).find() || !sibling.find()) throw error;
            int offset = text.startsWith("- ") && !sibling.group(2).startsWith("-") ? 2 : 0;
            if (sibling.group(1).length() <= offset) throw error;
            return Profiles.parse(sibling.group(1).substring(offset) + text);
        }
    }

    private static List<Profiles.Node> convert(String text, String executable) throws IOException, InterruptedException {
        Process child = new ProcessBuilder(executable, "--import-links")
                .redirectError(new File("/dev/null")).start();
        try {
            try (OutputStream out = child.getOutputStream()) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            String data = read(child.getInputStream());
            if (child.waitFor() != 0 || data.isEmpty())
                throw new Profiles.InputError("未识别出可用的节点链接。请复制完整链接，多条链接每行一条。");
            return Profiles.parse(data);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    static String read(InputStream input) throws IOException {
        if (input == null) throw new IOException();
        try (InputStream in = input) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] bytes = new byte[8192];
            int n;
            while ((n = in.read(bytes)) != -1) {
                if (buffer.size() + n > Profiles.MAX_BYTES)
                    throw new Profiles.InputError("配置超过 2 MB，请选择只包含节点的 YAML 文件。");
                buffer.write(bytes, 0, n);
            }
            return buffer.toString("UTF-8");
        }
    }
}
