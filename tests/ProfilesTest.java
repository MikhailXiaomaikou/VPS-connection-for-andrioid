package dev.vpslink;

import java.util.List;

/** Run with a JVM and SnakeYAML. No Android runtime or real credentials required. */
public final class ProfilesTest {
    private static final String ENTRY = "name: '测试 ✈', type: trojan, server: example.org, port: '443', password: on";
    private static final String START = "proxies: [{" + ENTRY;
    private static int checks;

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Failed check " + (checks + 1));
        checks++;
    }

    private static void reject(String yaml) {
        try {
            Profiles.parse(yaml);
            throw new AssertionError("Expected rejection for check " + (checks + 1));
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage() != null && !expected.getMessage().contains("SENSITIVE")
                    && expected.getCause() == null);
        }
    }

    public static void main(String[] args) {
        List<Profiles.Node> nodes = Profiles.parse("external-controller: '0.0.0.0:9999'\n"
                + "rules: [DIRECT]\nproxies:\n"
                + "  - {" + ENTRY + "}\n"
                + "  - {type: direct, server: example.org, name: bypass, port: 1}\n"
                + "  - name: Tokyo\n    type: vless\n    port: 8443\n    server: '[2001:db8::1]'\n"
                + "    uuid: example\n    tls: true\n    udp: true\n"
                + "    reality-opts: {short-id: 0012, public-key: test}\n"
                + "    ws-opts: {path: '/secret', headers: {Host: example.org}}\n"
                + "    alpn: [h2, http/1.1]\n");
        check(nodes.size() == 2);
        Profiles.Node first = nodes.get(0);
        check(first.port == 443 && first.server.equals("example.org"));
        check(first.name.equals("测试 ✈") && first.type.equals("trojan"));
        check(first.json().equals("{\"name\":\"测试 ✈\",\"type\":\"trojan\",\"server\":\"example.org\","
                + "\"port\":443,\"password\":\"on\"}"));
        Profiles.Node second = nodes.get(1);
        List<Profiles.Node> restored = Profiles.parse("{\"proxies\":[" + first.json() + "," + second.json() + "]}");
        check(restored.size() == 2);
        check(restored.get(0).json().equals(first.json()));
        check(restored.get(1).json().equals(second.json()));
        check(second.server.equals("2001:db8::1") && second.port == 8443);
        check(second.json().contains("\"short-id\":\"0012\""));
        check(second.json().contains("\"alpn\":[\"h2\",\"http/1.1\"]"));
        check(second.json().contains("\"tls\":true"));
        check(second.json().contains("\"headers\":{\"Host\":\"example.org\"}"));
        check(Profiles.parse("payload: [{" + ENTRY + "}]").size() == 1);
        check(Profiles.parse("base: &defaults {" + ENTRY + "}\nproxies: [{<<: *defaults, port: 1234}]")
                .get(0).port == 1234);
        String escaped = Profiles.parse(START + ", sni: \"a\\\"b\\\\c\\n\"}]").get(0).json();
        check(escaped.contains("\"sni\":\"a\\\"b\\\\c\\u000a\""));
        check(Profiles.parse(START + ", skip-cert-verify: false}]").size() == 1);
        check(Profiles.parse(START.replace("password: on", "password: 123456") + "}]")
                .get(0).json().contains("\"password\":\"123456\""));
        reject(START + ", port: 8}]");
        reject(START.replace("'443'", "0") + "}]");
        reject(START.replace("'443'", "65536") + "}]");
        reject(START.replace("example.org", "file:///tmp/x") + "}]");
        reject(START + ", plugin: /tmp/evil}]");
        reject(START + ", plugin-opts: {private_key: /tmp/x}}]");
        reject(START + ", Dialer_Proxy: DIRECT}]");
        reject(START + ", Skip_Cert_Verify: true}]");
        reject(START + ", plugin-opts: {skip-cert-verify: 1}}]");
        reject(START + ", certificate: '/private/cert'}]");
        reject("proxy-providers: {subscription: {url: 'https://example.org/SENSITIVE'}}");
        reject("proxies: [!!java.io.File /tmp/SENSITIVE]");
        reject("proxies: [SENSITIVE");
        reject("proxies: &x [*x]");
        reject("proxies: []");
        reject(START + "}]\n---\n" + START + "}]");
        reject(new String(new char[Profiles.MAX_BYTES + 1]));
        String hy = "{name: alpha, type: hysteria2, server: '192.0.2.1', port: 443, "
                + "sni: example.com, password: 'SENSITIVE', fingerprint: 'pin', skip-cert-verify: false}";
        Profiles.Node orig = Profiles.parse(hy).get(0);
        check(orig.supportsIPv6Peer && orig.ipv6Peer.isEmpty());
        Profiles.Node peer = orig.withIPv6Peer("2001:db8::6");
        check(peer.json().contains("2001:db8::6") && orig.json().equals(peer.withIPv6Peer("").json()));
        check(peer.json().equals(Profiles.parse(peer.json()).get(0).json()));
        for (String invalid : new String[]{"localhost", "fe80::1%wlan0", "2001:::1", "ff02::1",
                "fd00::1", "::", "::ffff:192.0.2.1", "[2001:db8::a]:443", "2001:db8::1%zone"})
            reject(peer.json().replace("2001:db8::6",invalid));
        check(orig.withIPv6Peer("2001:db8::").supportsIPv6Peer);
        check(orig.withIPv6Peer("2001:0db8:ABCD:1234:5678:9abc:def0:0001").supportsIPv6Peer);
        reject(peer.json().replace("server-ipv6", "Server-IPv6"));
        reject(peer.json().replace("2001:db8::6","2001:db8:1:2:3:4:5:6::"));
        reject(peer.json().replace("2001:db8::6","2001::1:"));
        reject(peer.json().replace("2001:db8::6","2001::12345"));
        reject(peer.json().replace("hysteria2","trojan"));
        reject(peer.json().replace("192.0.2.1","example.org"));
        check(!Profiles.parse(hy.replace("port: 443","port: 443, ports: '440-450'")).get(0).supportsIPv6Peer);
        System.out.println("ProfilesTest passed " + checks + " checks");
    }
}
