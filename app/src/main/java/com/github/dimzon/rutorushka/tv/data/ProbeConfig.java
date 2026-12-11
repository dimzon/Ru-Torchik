package com.github.dimzon.rutorushka.tv.data;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Parameters of the automatic mirror probe, loaded from probe_config.json on the
 * classpath. Missing or malformed config falls back to the current behaviour.
 */
public final class ProbeConfig {

    private static final String RESOURCE = "/probe_config.json";

    /**
     * Includes http-only mirrors on purpose. Their names are used as the SNI
     * against sibling mirror addresses, so the TLS request does not carry the
     * hostname the network filters on, while the response still has a rutor
     * certificate. Do not shorten this list to the https:// entries of
     * mirrors.json.
     */
    private static final List<String> DEFAULT_SNI =
            list("6tor.org", "rutor.lib", "rutor.is", "rutor.info");
    private static final List<String> DEFAULT_EXTRA_SNI =
            list("ads.x5.ru", "4pda.to");
    private static final List<String> DEFAULT_HTTP_HOSTS =
            list("6tor.org", "rutor.lib");
    private static final List<String> DEFAULT_ORDER =
            list("direct_tls", "plain_http");
    private static final List<String> DEFAULT_MARKERS =
            list("rutor", "<title>");
    private static final List<String> DEFAULT_CERT_HOSTS =
            list("rutor.is", "rutor.info", "rutor.lib", "6tor.org");
    private static final List<String> DEFAULT_EXCLUDED_HOSTS =
            list("cloudflare-dns.com", "dns.google");

    private static volatile ProbeConfig instance;

    private final List<String> sni;
    private final List<String> extraSni;
    private final List<String> httpHosts;
    private final boolean useJsonIps;
    private final boolean useDnsIps;
    private final boolean useDohIps;
    private final List<String> order;
    private final int connectTimeoutMs;
    private final int probeTimeoutMs;
    private final int dnsTimeoutMs;
    private final int parallel;
    private final int totalDeadlineMs;
    private final List<String> markers;
    private final List<String> certSanWhitelist;
    private final boolean trustNonRutor;
    private final List<String> ipExcludeHosts;

    private ProbeConfig(Builder builder) {
        sni = immutable(builder.sni);
        extraSni = immutable(builder.extraSni);
        httpHosts = immutable(builder.httpHosts);
        useJsonIps = builder.useJsonIps;
        useDnsIps = builder.useDnsIps;
        useDohIps = builder.useDohIps;
        order = immutable(builder.order);
        connectTimeoutMs = builder.connectTimeoutMs;
        probeTimeoutMs = builder.probeTimeoutMs;
        dnsTimeoutMs = builder.dnsTimeoutMs;
        parallel = builder.parallel;
        totalDeadlineMs = builder.totalDeadlineMs;
        markers = immutable(builder.markers);
        certSanWhitelist = immutable(builder.certSanWhitelist);
        trustNonRutor = builder.trustNonRutor;
        ipExcludeHosts = immutable(builder.ipExcludeHosts);
    }

    public static ProbeConfig get() {
        ProbeConfig created = instance;
        if (created != null) {
            return created;
        }
        synchronized (ProbeConfig.class) {
            if (instance == null) {
                instance = read();
            }
            return instance;
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    private static ProbeConfig read() {
        try (InputStream stream = ProbeConfig.class.getResourceAsStream(RESOURCE)) {
            if (stream == null) {
                return new Builder().build();
            }
            StringBuilder text = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    text.append(line);
                }
            }
            return fromJson(new JSONObject(text.toString()));
        } catch (Exception ignored) {
            return new Builder().build();
        }
    }

    static ProbeConfig fromJson(JSONObject root) {
        Builder builder = new Builder();
        builder.sni = strings(root, "sni", DEFAULT_SNI);
        builder.extraSni = strings(root, "extra_sni", DEFAULT_EXTRA_SNI);
        builder.httpHosts = strings(root, "http_hosts", DEFAULT_HTTP_HOSTS);
        builder.order = normalizedOrder(strings(root, "order", DEFAULT_ORDER));
        builder.markers = strings(root, "markers", DEFAULT_MARKERS);

        JSONObject sources = root.optJSONObject("ip_sources");
        builder.useJsonIps = sources == null || sources.optBoolean("json", true);
        builder.useDnsIps = sources == null || sources.optBoolean("dns", true);
        builder.useDohIps = sources == null || sources.optBoolean("doh", true);

        JSONObject limits = root.optJSONObject("limits");
        builder.connectTimeoutMs = limits == null ? 8000
                : positive(limits, "connect_timeout_ms", 8000);
        builder.probeTimeoutMs = limits == null ? 8000
                : positive(limits, "probe_timeout_ms", 8000);
        builder.dnsTimeoutMs = limits == null ? 8000
                : positive(limits, "dns_timeout_ms", 8000);
        builder.parallel = limits == null ? 8 : positive(limits, "parallel", 8);
        builder.totalDeadlineMs = limits == null ? 30000
                : positive(limits, "total_deadline_ms", 30000);

        JSONObject trust = root.optJSONObject("trust");
        builder.certSanWhitelist = trust == null ? DEFAULT_CERT_HOSTS
                : strings(trust, "cert_san_whitelist", DEFAULT_CERT_HOSTS);
        builder.trustNonRutor = trust == null
                || "trust_all".equalsIgnoreCase(trust.optString("non_rutor", "trust_all"));
        builder.ipExcludeHosts = strings(root, "ip_exclude_hosts", DEFAULT_EXCLUDED_HOSTS);
        return builder.build();
    }

    public List<String> sni() {
        return sni;
    }

    public List<String> extraSni() {
        return extraSni;
    }

    public List<String> httpHosts() {
        return httpHosts;
    }

    public boolean useJsonIps() {
        return useJsonIps;
    }

    public boolean useDnsIps() {
        return useDnsIps;
    }

    public boolean useDohIps() {
        return useDohIps;
    }

    public List<String> order() {
        return order;
    }

    public int connectTimeoutMs() {
        return connectTimeoutMs;
    }

    public int probeTimeoutMs() {
        return probeTimeoutMs;
    }

    public int dnsTimeoutMs() {
        return dnsTimeoutMs;
    }

    public int parallel() {
        return parallel;
    }

    public int totalDeadlineMs() {
        return totalDeadlineMs;
    }

    public List<String> markers() {
        return markers;
    }

    public List<String> certSanWhitelist() {
        return certSanWhitelist;
    }

    public boolean trustNonRutor() {
        return trustNonRutor;
    }

    public List<String> ipExcludeHosts() {
        return ipExcludeHosts;
    }

    public static final class Builder {
        private List<String> sni = DEFAULT_SNI;
        private List<String> extraSni = DEFAULT_EXTRA_SNI;
        private List<String> httpHosts = DEFAULT_HTTP_HOSTS;
        private boolean useJsonIps = true;
        private boolean useDnsIps = true;
        private boolean useDohIps = true;
        private List<String> order = DEFAULT_ORDER;
        private int connectTimeoutMs = 8000;
        private int probeTimeoutMs = 8000;
        private int dnsTimeoutMs = 8000;
        private int parallel = 8;
        private int totalDeadlineMs = 30000;
        private List<String> markers = DEFAULT_MARKERS;
        private List<String> certSanWhitelist = DEFAULT_CERT_HOSTS;
        private boolean trustNonRutor = true;
        private List<String> ipExcludeHosts = DEFAULT_EXCLUDED_HOSTS;

        public Builder sni(List<String> value) {
            sni = value;
            return this;
        }

        public Builder extraSni(List<String> value) {
            extraSni = value;
            return this;
        }

        public Builder httpHosts(List<String> value) {
            httpHosts = value;
            return this;
        }

        public Builder useJsonIps(boolean value) {
            useJsonIps = value;
            return this;
        }

        public Builder useDnsIps(boolean value) {
            useDnsIps = value;
            return this;
        }

        public Builder useDohIps(boolean value) {
            useDohIps = value;
            return this;
        }

        public Builder order(List<String> value) {
            order = value;
            return this;
        }

        public Builder connectTimeoutMs(int value) {
            connectTimeoutMs = positive(value, 8000);
            return this;
        }

        public Builder probeTimeoutMs(int value) {
            probeTimeoutMs = positive(value, 8000);
            return this;
        }

        public Builder dnsTimeoutMs(int value) {
            dnsTimeoutMs = positive(value, 8000);
            return this;
        }

        public Builder parallel(int value) {
            parallel = positive(value, 8);
            return this;
        }

        public Builder totalDeadlineMs(int value) {
            totalDeadlineMs = positive(value, 30000);
            return this;
        }

        public Builder markers(List<String> value) {
            markers = value;
            return this;
        }

        public Builder certSanWhitelist(List<String> value) {
            certSanWhitelist = value;
            return this;
        }

        public Builder trustNonRutor(boolean value) {
            trustNonRutor = value;
            return this;
        }

        public Builder ipExcludeHosts(List<String> value) {
            ipExcludeHosts = value;
            return this;
        }

        public ProbeConfig build() {
            return new ProbeConfig(this);
        }
    }

    private static List<String> strings(JSONObject object, String key,
                                        List<String> fallback) {
        JSONArray array = object.optJSONArray(key);
        if (array == null) {
            return fallback;
        }
        Set<String> unique = new LinkedHashSet<String>();
        for (int index = 0; index < array.length(); index++) {
            String value = array.optString(index, "").trim();
            if (!value.isEmpty()) {
                unique.add(value);
            }
        }
        return unique.isEmpty() ? fallback
                : Collections.unmodifiableList(new ArrayList<String>(unique));
    }

    private static List<String> normalizedOrder(List<String> order) {
        List<String> result = new ArrayList<String>();
        for (String value : order) {
            if (!result.contains(value)) {
                result.add(value);
            }
        }
        return result.isEmpty() ? DEFAULT_ORDER : Collections.unmodifiableList(result);
    }

    private static int positive(JSONObject object, String key, int fallback) {
        int value = object.optInt(key, fallback);
        return value > 0 ? value : fallback;
    }

    private static int positive(int value, int fallback) {
        return value > 0 ? value : fallback;
    }

    private static List<String> immutable(List<String> values) {
        if (values == null || values.isEmpty()) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<String>(values));
    }

    private static List<String> list(String... values) {
        List<String> result = new ArrayList<String>();
        Collections.addAll(result, values);
        return Collections.unmodifiableList(result);
    }
}
