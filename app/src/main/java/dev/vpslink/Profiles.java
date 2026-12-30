package dev.vpslink;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.composer.Composer;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.events.Event;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.parser.ParserImpl;
import org.yaml.snakeyaml.reader.StreamReader;
import org.yaml.snakeyaml.resolver.Resolver;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Reads individual network exits only. Never pass an imported document to the core. */
public final class Profiles {
    private Profiles() {}

    /** Only these fixed messages can safely be displayed to users. */
    static final class InputError extends IllegalArgumentException {
        InputError(String message) { super(message); }
    }

    public static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final Set<String> TYPES = words(
            "ss ssr trojan vmess vless hysteria hysteria2 tuic anytls snell wireguard socks5 http");
    private static final Set<String> TEXT_FIELDS = words(
            "password username uuid short-id psk token auth auth-str obfs-password");
    private static final Set<String> PLUGINS = words(
            "obfs v2ray-plugin gost-plugin shadow-tls restls");
    private static final Set<String> DISALLOWED = words(
            "dialer-proxy interface-name routing-mark certificate ca ca-str client-cert client-key "
            + "cert key ca-cert ca-path command exec script plugin-command plugin-path external-controller "
            + "proxy-providers rule-providers listeners tun rules proxies proxy-groups file");
    private static final Pattern HOST = Pattern.compile("[a-zA-Z0-9._:-]{1,253}");
    private static final Pattern KEY = Pattern.compile("[ -~]{1,128}");
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}\\u202a-\\u202e\\u2066-\\u2069]");

    private static Set<String> words(String values) {
        return new HashSet<>(Arrays.asList(values.split(" ")));
    }

    public static final class Node {
        public final String name, type, server;
        public final int port;
        private final String config;
        final boolean supportsIPv6Peer;
        final String ipv6Peer;
        private static final String PEER = "server-ipv6";

        private static boolean ipv4(String input) {
            String[] parts = input.split("\\.", -1);
            if (parts.length != 4) return false;
            for (String part : parts) {
                if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255) return false;
            }
            return true;
        }

        // Accept only an unscoped public IPv6 literal. Never look up a hostname.
        private static boolean publicIPv6(String input) {
            if (!input.matches("[23][a-fA-F0-9]{3}:[a-fA-F0-9:]{1,34}")) return false;
            int gap = input.indexOf("::");
            if (gap != input.lastIndexOf("::") || (input.endsWith(":") && !input.endsWith("::"))) return false;
            int groups = 0;
            for (String part : input.split(":", -1)) {
                if (part.length() > 4) return false;
                if (!part.isEmpty()) groups++;
            }
            return gap < 0 ? groups == 8 : groups < 8;
        }

        Node withIPv6Peer(String address) {
            if (!supportsIPv6Peer || (!address.isEmpty() && !publicIPv6(address)))
                throw new InputError("请填写同一服务器的公网 IPv6 地址，不含端口。");
            Map<Object,Object> copy = new LinkedHashMap<>((Map<?,?>)load(config));
            if (address.isEmpty()) copy.remove(PEER);
            else copy.put(PEER, address);
            return new Node(copy);
        }

        private Node(Map<?, ?> proxy) {
            type = string(proxy.get("type")).toLowerCase(Locale.ROOT);
            String host = string(proxy.get("server")).trim();
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            server = host;
            name = proxy.containsKey("name") ? string(proxy.get("name")).trim() : server;
            String rawPort = string(proxy.get("port"));
            if (!TYPES.contains(type) || name.isEmpty() || name.length() > 160
                    || CONTROL.matcher(name).find() || !HOST.matcher(server).matches()
                    || !rawPort.matches("[0-9]{1,5}")) throw new IllegalArgumentException();
            if ((type.equals("trojan") || type.equals("ss") || type.equals("ssr") || type.equals("anytls"))
                    && string(proxy.get("password")).isEmpty()) throw new IllegalArgumentException();
            if ((type.equals("vless") || type.equals("vmess"))
                    && string(proxy.get("uuid")).trim().isEmpty()) throw new IllegalArgumentException();
            port = Integer.parseInt(rawPort);
            if (port < 1 || port > 65535) throw new IllegalArgumentException();

            supportsIPv6Peer = type.equals("hysteria2") && ipv4(server)
                    && !proxy.containsKey("ports") && !proxy.containsKey("realm-opts")
                    && !proxy.containsKey("ip-version") && !proxy.containsKey("handshake-timeout");
            ipv6Peer = proxy.containsKey(PEER) ? string(proxy.get(PEER)) : "";
            if (proxy.containsKey(PEER) && (!supportsIPv6Peer || !publicIPv6(ipv6Peer)))
                throw new IllegalArgumentException();
            Map<Object, Object> normalized = new LinkedHashMap<>(proxy);
            normalized.put("type", type);
            normalized.put("name", name);
            normalized.put("server", server);
            normalized.put("port", port);
            StringBuilder out = new StringBuilder();
            write(out, normalized, type.equals("wireguard"));
            config = out.toString();
        }

        /** Contains credentials. Do not display or log. */
        public String json() { return config; }
    }

    public static List<Node> parse(String yaml) {
        if (yaml == null || yaml.length() > MAX_BYTES
                || yaml.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new InputError("请使用 2 MB 以内的 Clash 配置。");
        }
        Object root;
        try {
            root = load(yaml);
        } catch (RuntimeException malformed) {
            // SnakeYAML exceptions may include lines with passwords and subscription tokens.
            throw new InputError("无法读取配置，请检查 Clash YAML 格式及大小。");
        }
        // Clash Verge users may copy just a node or the indented list below "proxies:".
        Object items = root;
        if (root instanceof Map) {
            Map<?, ?> doc = (Map<?, ?>) root;
            if (doc.containsKey("proxies")) items = doc.get("proxies");
            else if (doc.containsKey("payload")) items = doc.get("payload");
            else if (doc.containsKey("type") && doc.containsKey("server"))
                items = Collections.singletonList(doc);
        }
        if (!(items instanceof List) || ((List<?>) items).isEmpty()) {
            throw new InputError("没有找到节点，请粘贴完整的 Clash 节点、节点链接或订阅。");
        }
        List<?> rows = (List<?>) items;
        if (rows.size() > 1000) throw new InputError("每次最多导入 1000 个节点。");
        List<Node> nodes = new ArrayList<>();
        for (Object row : rows) {
            if (!(row instanceof Map)) continue;
            try {
                nodes.add(new Node((Map<?, ?>) row));
            } catch (IllegalArgumentException invalid) {
                // Mixed subscriptions may include unsupported entries. Never fall back to DIRECT.
            }
        }
        if (nodes.isEmpty()) {
            throw new InputError("没有可用节点，请检查协议、地址和端口。仅支持独立节点，不能跳过证书验证。");
        }
        return Collections.unmodifiableList(nodes);
    }

    private static Object load(String yaml) {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(MAX_BYTES);
        options.setNestingDepthLimit(24);
        options.setMaxAliasesForCollections(64);
        ParserImpl parser = new ParserImpl(new StreamReader(yaml), options) {
            private int remaining = 80000;

            @Override public Event getEvent() {
                if (--remaining < 0) throw new IllegalArgumentException();
                return super.getEvent();
            }
        };
        // YAML 1.1 would turn short-id: 0012 into octal 10 and passwords like "on" into true.
        Resolver resolver = new Resolver() {
            @Override protected void addImplicitResolvers() {
                addImplicitResolver(Tag.BOOL, Pattern.compile("(?i:true|false)"), "TtFf", 5);
                addImplicitResolver(Tag.INT, Pattern.compile("-?(0|[1-9][0-9]{0,8})"), "-0123456789", 10);
                addImplicitResolver(Tag.NULL, NULL, "~nN", 4);
                addImplicitResolver(Tag.NULL, EMPTY, null, 1);
                addImplicitResolver(Tag.MERGE, MERGE, "<", 2);
            }
        };
        SafeConstructor loader = new SafeConstructor(options);
        loader.setAllowDuplicateKeys(false);
        loader.setComposer(new Composer(parser, resolver, options) {
            // Also count expanded references. A small number of aliases can grow exponentially.
            private int count = 100000, chars = MAX_BYTES * 2;

            @Override public org.yaml.snakeyaml.nodes.Node getSingleNode() {
                org.yaml.snakeyaml.nodes.Node document = super.getSingleNode();
                if (document != null) check(document, 0);
                return document;
            }

            private void check(org.yaml.snakeyaml.nodes.Node node, int depth) {
                if (depth > 24 || --count < 0 || node.isTwoStepsConstruction()) {
                    throw new IllegalArgumentException();
                }
                if (node instanceof MappingNode && node.getTag().equals(Tag.MAP)) {
                    for (NodeTuple entry : ((MappingNode) node).getValue()) {
                        if (!(entry.getKeyNode() instanceof ScalarNode)) throw new IllegalArgumentException();
                        check(entry.getKeyNode(), depth + 1);
                        check(entry.getValueNode(), depth + 1);
                    }
                } else if (node instanceof SequenceNode && node.getTag().equals(Tag.SEQ)) {
                    for (org.yaml.snakeyaml.nodes.Node entry : ((SequenceNode) node).getValue()) {
                        check(entry, depth + 1);
                    }
                } else if (node instanceof ScalarNode) {
                    int size = ((ScalarNode) node).getValue().length();
                    Tag tag = node.getTag();
                    if (size > 16384 || (chars -= size) < 0 ||
                            !(Tag.STR.equals(tag) || Tag.MERGE.equals(tag) || Tag.NULL.equals(tag)
                              || Tag.BOOL.equals(tag) || (Tag.INT.equals(tag) && size <= 10))) {
                        throw new IllegalArgumentException();
                    }
                } else {
                    throw new IllegalArgumentException();
                }
            }
        });
        return loader.getSingleData(Object.class);
    }

    private static String string(Object value) {
        if (!(value instanceof String) && !(value instanceof Integer)) throw new IllegalArgumentException();
        return value.toString();
    }

    // Serialize only JSON values, checking option names recursively (including plugin-opts).
    private static void write(StringBuilder out, Object value, boolean wireGuard) {
        if (value instanceof Map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                if (!(entry.getKey() instanceof String)) throw new IllegalArgumentException();
                String key = (String) entry.getKey();
                if (!KEY.matcher(key).matches()) throw new IllegalArgumentException();
                String option = key.toLowerCase(Locale.ROOT).replace('_', '-');
                Object item = entry.getValue();
                if (DISALLOWED.contains(option)
                        || (option.equals(Node.PEER) && !key.equals(Node.PEER))
                        || (option.equals("plugin") && !PLUGINS.contains(item))
                        || (option.equals("private-key") && !(wireGuard && string(item).matches("[A-Za-z0-9+/]{43}=")))
                        || (option.equals("skip-cert-verify") && !Boolean.FALSE.equals(item))) {
                    throw new IllegalArgumentException();
                }
                if (!first) out.append(',');
                first = false;
                quote(out, key);
                out.append(':');
                // Preserve numeric secrets through JSON decoders that otherwise convert to floats.
                if (TEXT_FIELDS.contains(option) && item instanceof Integer) {
                    item = item.toString();
                }
                write(out, item, false);
            }
            out.append('}');
        } else if (value instanceof List) {
            out.append('[');
            boolean first = true;
            for (Object entry : (List<?>) value) {
                if (!first) out.append(',');
                first = false;
                write(out, entry, false);
            }
            out.append(']');
        } else if (value == null || value instanceof Integer || value instanceof Boolean) {
            out.append(value);
        } else {
            quote(out, string(value));
        }
        if (out.length() > 65536) throw new IllegalArgumentException();
    }

    private static void quote(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') out.append('\\');
            if (c < 32) {
                out.append("\\u00").append(Character.forDigit(c >> 4, 16)).append(Character.forDigit(c & 15, 16));
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }
}
