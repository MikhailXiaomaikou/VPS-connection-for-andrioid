package dev.vpslink;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/** Round-trip clipboard examples through the same native converter and Java parser as the app. */
public final class ImportTextTest {
    private static int checks;
    private static String core;

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Import check " + (checks + 1) + " failed");
        checks++;
    }

    private static List<Profiles.Node> parse(String text) throws Exception {
        return ImportText.parse(text, core);
    }

    private static void reject(String text) throws Exception {
        try {
            parse(text);
            throw new AssertionError("Invalid import was accepted");
        } catch (Profiles.InputError expected) {
            check(!expected.getMessage().contains("SENSITIVE") && expected.getCause() == null);
        }
    }

    private static String encode(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws Exception {
        core = args[0];
        check(ImportText.subscription("  https://example.org/sub?token=test\r\n"));
        check(!ImportText.subscription("https://example.org/\nserver: other.example"));
        check(!ImportText.subscription("https://example.org/ SENSITIVE"));
        check(!ImportText.subscription("http://example.org"));
        String one = "  - name: 测试\r\n    type: socks5\r\n    server: example.org\r\n    port: 1080";
        check(parse(one).get(0).name.equals("测试"));
        check(parse(one.trim()).get(0).name.equals("测试"));
        check(parse(one.substring(one.indexOf("name:"))).get(0).port == 1080);
        check(parse("- {name: Test, type: socks5, server: example.org, port: 1080}\n"
                + "  - {name: Spare, type: socks5, server: example.org, port: 1081}").size() == 2);
        check(parse(one + "\r\n" + one.replace("测试", "备选")).size() == 2);
        check(parse("proxies:\r\n" + one).get(0).port == 1080);
        check(parse("    name: Paris\n    type: http\n    server: example.org\n    port: 8080").get(0).name.equals("Paris"));
        check(parse("{type: socks5, server: example.org, port: 1080}").get(0).name.equals("example.org"));
        check(parse("  - {name: Test, type: socks5, server: example.org, port: 1080}").size() == 1);

        String id = "16dc0011-0000-4000-8000-000000000000";
        String vless = "vless://" + id + "@v.example.org:443?type=ws&security=tls&path=%2Ftest#%E6%B5%8B%E8%AF%95";
        String trojan = "trojan://demo%3Apass@t.example.org:8443?sni=test.example.org#Backup";
        String vmess = "vmess://" + encode("{\"ps\":\"VM\",\"add\":\"v.example.org\",\"port\":443,"
                + "\"net\":\"tcp\",\"tls\":\"tls\",\"id\":\"" + id + "\"}");
        String ss = "ss://" + encode("aes-128-gcm:demo") + "@ss.example.org:443#SS";
        String hy2 = "hy2://test@hy.example.org:443/?sni=example.org";
        String multiple = "  " + vless + "\r\n\r\n  " + trojan + "\n" + vmess + "\n" + ss + "\n" + hy2;
        List<Profiles.Node> nodes = parse(multiple);
        check(nodes.size()==5);
        check(nodes.get(0).name.equals("测试"));
        check(nodes.get(0).json().contains("\"path\":\"/test\""));
        check(nodes.get(0).json().contains("\"tls\":true"));
        check(nodes.get(1).json().contains("\"password\":\"demo:pass\""));
        check(nodes.get(2).type.equals("vmess"));
        check(nodes.get(3).json().contains("\"cipher\":\"aes-128-gcm\""));
        check(nodes.get(4).type.equals("hysteria2") && nodes.get(4).name.equals("hy.example.org"));
        check(parse(encode(multiple)).size()==5);
        check(parse(trojan).get(0).name.equals("Backup"));
        for (Profiles.Node node : nodes)
            check(Profiles.parse(node.json()).get(0).json().equals(node.json()));
        reject(" ");
        reject("http://example.org/SENSITIVE");
        reject("https://example.org/\nSENSITIVE");
        reject("vless://SENSITIVE");
        reject("vless://example.org:443#SENSITIVE");
        reject("trojan://example.org:443#SENSITIVE");
        reject("- name: SENSITIVE\n    type: trojan\n    server: example.org\n    port: 443");
        reject("file:///SENSITIVE");
        reject("trojan://SENSITIVE@server.example.org:443?allowInsecure=1#bad");
        reject("  - {name: Test, type: trojan, server: example.org, port: 443, skip-cert-verify: true}");
        reject("type: direct\nname: SENSITIVE\nserver: example.org\nport: 8080");
        reject((trojan+"\n").repeat(1001));
        System.out.println("ImportTextTest passed " + checks + " checks");
    }
}
