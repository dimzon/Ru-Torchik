package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;
import android.content.SharedPreferences;

import com.github.dimzon.rutorushka.tv.R;
import com.github.dimzon.rutorushka.tv.utils.Constants;

import org.json.JSONArray;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Process-independent network preferences. Credentials are never logged. */
public final class NetworkSettings {
    private static final String FILE_NAME = "network_settings";
    private static final String KEY_DNS_PROVIDER = "dns_provider";
    private static final String KEY_CUSTOM_DNS_PRIMARY = "custom_dns_primary";
    private static final String KEY_CUSTOM_DNS_SECONDARY = "custom_dns_secondary";
    private static final String KEY_PROXY_TYPE = "proxy_type";
    private static final String KEY_PROXY_HOST = "proxy_host";
    private static final String KEY_PROXY_PORT = "proxy_port";
    private static final String KEY_PROXY_USERNAME = "proxy_username";
    private static final String KEY_PROXY_PASSWORD = "proxy_password";
    private static final String KEY_PREFERRED_MIRROR = "preferred_mirror";
    private static final String KEY_TRUST_ALL_TLS = "trust_all_tls";
    private static final String KEY_AUTO_SNI = "auto_sni";
    private static final String AUTO_MIRROR = "auto";
    private static volatile List<String> mirrorCache;

    public enum DnsProvider {
        SYSTEM, IPV4_FIRST, YANDEX, CLOUDFLARE, GOOGLE, QUAD9, CUSTOM
    }

    /**
     * Network access mode. {@link #OFF} is the automatic bypass and keeps its
     * historical persisted name so older builds can still read it.
     */
    public enum NetworkMode {
        OFF, HTTP, SOCKS, DIRECT, ANTIZAPRET
    }

    /** Immutable snapshot of all settings used to construct a network client. */
    public static final class Config {
        public final DnsProvider dnsProvider;
        public final String customDnsPrimary;
        public final String customDnsSecondary;
        public final NetworkMode mode;
        public final String proxyHost;
        public final int proxyPort;
        public final String proxyUsername;
        public final String proxyPassword;
        public final String preferredMirror;
        public final boolean trustAllTls;
        public final String autoSni;

        public Config() {
            this(DnsProvider.SYSTEM, "", "", NetworkMode.OFF, "", 8080, "", "",
                    AUTO_MIRROR, false, defaultAutoSni());
        }

        public Config(DnsProvider dnsProvider, String customDnsPrimary,
                      String customDnsSecondary, NetworkMode mode, String proxyHost,
                      int proxyPort, String proxyUsername, String proxyPassword,
                      String preferredMirror, boolean trustAllTls, String autoSni) {
            this.dnsProvider = dnsProvider == null ? DnsProvider.SYSTEM : dnsProvider;
            this.customDnsPrimary = emptyIfNull(customDnsPrimary);
            this.customDnsSecondary = emptyIfNull(customDnsSecondary);
            this.mode = mode == null ? NetworkMode.OFF : mode;
            this.proxyHost = emptyIfNull(proxyHost);
            this.proxyPort = proxyPort;
            this.proxyUsername = emptyIfNull(proxyUsername);
            this.proxyPassword = emptyIfNull(proxyPassword);
        this.preferredMirror = preferredMirror == null || preferredMirror.trim().isEmpty()
                ? AUTO_MIRROR : preferredMirror.trim();
            this.trustAllTls = trustAllTls;
            this.autoSni = emptyIfNull(autoSni);
        }

        public Builder toBuilder() {
            return new Builder()
                    .dnsProvider(dnsProvider)
                    .customDnsPrimary(customDnsPrimary)
                    .customDnsSecondary(customDnsSecondary)
                    .mode(mode)
                    .proxyHost(proxyHost)
                    .proxyPort(proxyPort)
                    .proxyUsername(proxyUsername)
                    .proxyPassword(proxyPassword)
                    .preferredMirror(preferredMirror)
                    .trustAllTls(trustAllTls)
                    .autoSni(autoSni);
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Config)) {
                return false;
            }
            Config config = (Config) other;
            return dnsProvider == config.dnsProvider
                    && customDnsPrimary.equals(config.customDnsPrimary)
                    && customDnsSecondary.equals(config.customDnsSecondary)
                    && mode == config.mode
                    && proxyHost.equals(config.proxyHost)
                    && proxyPort == config.proxyPort
                    && proxyUsername.equals(config.proxyUsername)
                    && proxyPassword.equals(config.proxyPassword)
                    && preferredMirror.equals(config.preferredMirror)
                    && trustAllTls == config.trustAllTls
                    && autoSni.equals(config.autoSni);
        }

        @Override
        public int hashCode() {
            return Objects.hash(dnsProvider, customDnsPrimary, customDnsSecondary,
                    mode, proxyHost, proxyPort, proxyUsername, proxyPassword,
                    preferredMirror, trustAllTls, autoSni);
        }
    }

    /** Convenience constructor for settings editors without exposing mutable Config fields. */
    public static final class Builder {
        private DnsProvider dnsProvider = DnsProvider.SYSTEM;
        private String customDnsPrimary = "";
        private String customDnsSecondary = "";
        private NetworkMode mode = NetworkMode.OFF;
        private String proxyHost = "";
        private int proxyPort = 8080;
        private String proxyUsername = "";
        private String proxyPassword = "";
        private String preferredMirror = AUTO_MIRROR;
        private boolean trustAllTls;
        private String autoSni = defaultAutoSni();

        public Builder dnsProvider(DnsProvider value) {
            dnsProvider = value;
            return this;
        }

        public Builder customDnsPrimary(String value) {
            customDnsPrimary = value;
            return this;
        }

        public Builder customDnsSecondary(String value) {
            customDnsSecondary = value;
            return this;
        }

        public Builder mode(NetworkMode value) {
            mode = value;
            return this;
        }

        public Builder proxyHost(String value) {
            proxyHost = value;
            return this;
        }

        public Builder proxyPort(int value) {
            proxyPort = value;
            return this;
        }

        public Builder proxyUsername(String value) {
            proxyUsername = value;
            return this;
        }

        public Builder proxyPassword(String value) {
            proxyPassword = value;
            return this;
        }

        public Builder preferredMirror(String value) {
            preferredMirror = value;
            return this;
        }

        public Builder trustAllTls(boolean value) {
            trustAllTls = value;
            return this;
        }

        public Builder autoSni(String value) {
            autoSni = value;
            return this;
        }

        public Config build() {
            return new Config(dnsProvider, customDnsPrimary, customDnsSecondary,
                    mode, proxyHost, proxyPort, proxyUsername, proxyPassword,
                    preferredMirror, trustAllTls, autoSni);
        }
    }

    private NetworkSettings() {
    }

    public static Config defaults() {
        return new Config();
    }

    public static Config load(Context context) {
        Context appContext = context.getApplicationContext();
        SharedPreferences preferences = appContext.getSharedPreferences(
                FILE_NAME, Context.MODE_PRIVATE);
        return new Config(
                enumValue(DnsProvider.class, preferences.getString(KEY_DNS_PROVIDER, null),
                        DnsProvider.SYSTEM),
                preferences.getString(KEY_CUSTOM_DNS_PRIMARY, ""),
                preferences.getString(KEY_CUSTOM_DNS_SECONDARY, ""),
                enumValue(NetworkMode.class, preferences.getString(KEY_PROXY_TYPE, null),
                        NetworkMode.OFF),
                preferences.getString(KEY_PROXY_HOST, ""),
                preferences.getInt(KEY_PROXY_PORT, 8080),
                preferences.getString(KEY_PROXY_USERNAME, ""),
                preferences.getString(KEY_PROXY_PASSWORD, ""),
                preferredMirrorValue(preferences.getString(KEY_PREFERRED_MIRROR, null)),
                preferences.getBoolean(KEY_TRUST_ALL_TLS, false),
                preferences.contains(KEY_AUTO_SNI)
                        ? preferences.getString(KEY_AUTO_SNI, "")
                        : defaultAutoSni());
    }

    public static void save(Context context, Config config) {
        ValidationError error = validate(config);
        if (error != null) {
            throw new IllegalArgumentException(error.name());
        }
        Context appContext = context.getApplicationContext();
        appContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_DNS_PROVIDER, config.dnsProvider.name())
                .putString(KEY_CUSTOM_DNS_PRIMARY, config.customDnsPrimary)
                .putString(KEY_CUSTOM_DNS_SECONDARY, config.customDnsSecondary)
                .putString(KEY_PROXY_TYPE, config.mode.name())
                .putString(KEY_PROXY_HOST, config.proxyHost)
                .putInt(KEY_PROXY_PORT, config.proxyPort)
                .putString(KEY_PROXY_USERNAME, config.proxyUsername)
                .putString(KEY_PROXY_PASSWORD, config.proxyPassword)
                .putString(KEY_PREFERRED_MIRROR, config.preferredMirror)
                .putBoolean(KEY_TRUST_ALL_TLS, config.trustAllTls)
                .putString(KEY_AUTO_SNI, config.autoSni)
                .apply();
    }

    /** Typed validation outcome; the user-visible text is resolved via string resources. */
    public enum ValidationError {
        CONFIG_MISSING(R.string.validation_error_config_missing),
        DNS_PROVIDER_MISSING(R.string.validation_error_dns_provider_missing),
        PROXY_TYPE_MISSING(R.string.validation_error_proxy_type_missing),
        MIRROR_MISSING(R.string.validation_error_mirror_missing),
        DNS_PRIMARY_INVALID(R.string.validation_error_dns_primary_invalid),
        DNS_SECONDARY_INVALID(R.string.validation_error_dns_secondary_invalid),
        PROXY_CREDENTIALS(R.string.validation_error_proxy_credentials),
        PROXY_HOST_EMPTY(R.string.validation_error_proxy_host_empty),
        PROXY_HOST_FORMAT(R.string.validation_error_proxy_host_format),
        PROXY_PORT_INVALID(R.string.validation_error_proxy_port_invalid);

        public final int messageRes;

        ValidationError(int messageRes) {
            this.messageRes = messageRes;
        }
    }

    /** Returns a validation error kind, or null when the configuration is usable. */
    public static ValidationError validate(Config config) {
        if (config == null) {
            return ValidationError.CONFIG_MISSING;
        }
        if (config.dnsProvider == null) {
            return ValidationError.DNS_PROVIDER_MISSING;
        }
        if (config.mode == null) {
            return ValidationError.PROXY_TYPE_MISSING;
        }
        if (config.preferredMirror == null) {
            return ValidationError.MIRROR_MISSING;
        }
        if (config.dnsProvider == DnsProvider.CUSTOM) {
            if (!isIpLiteral(config.customDnsPrimary)) {
                return ValidationError.DNS_PRIMARY_INVALID;
            }
            if (!config.customDnsSecondary.trim().isEmpty()
                    && !isIpLiteral(config.customDnsSecondary)) {
                return ValidationError.DNS_SECONDARY_INVALID;
            }
        }
        if (config.mode == NetworkMode.HTTP || config.mode == NetworkMode.SOCKS) {
            boolean hasUsername = !config.proxyUsername.trim().isEmpty();
            boolean hasPassword = !config.proxyPassword.isEmpty();
            if (hasUsername != hasPassword) {
                return ValidationError.PROXY_CREDENTIALS;
            }
            String host = config.proxyHost.trim();
            if (host.isEmpty()) {
                return ValidationError.PROXY_HOST_EMPTY;
            }
            if (host.contains("://") || host.contains("/")
                    || host.matches(".*\\s.*")) {
                return ValidationError.PROXY_HOST_FORMAT;
            }
            if (config.proxyPort < 1 || config.proxyPort > 65535) {
                return ValidationError.PROXY_PORT_INVALID;
            }
        }
        return null;
    }

    private static boolean isIpLiteral(String value) {
        if (value == null) {
            return false;
        }
        String address = value.trim();
        if (address.isEmpty() || !address.equals(value) || address.indexOf('%') >= 0) {
            return false;
        }
        if (address.indexOf(':') < 0) {
            String[] parts = address.split("\\.", -1);
            if (parts.length != 4) {
                return false;
            }
            for (String part : parts) {
                if (!isDecimal(part)) {
                    return false;
                }
                int number = Integer.parseInt(part);
                if (number < 0 || number > 255) {
                    return false;
                }
            }
            return true;
        }
        try {
            InetAddress parsed = InetAddress.getByName(address);
            return parsed instanceof Inet6Address;
        } catch (Exception exception) {
            return false;
        }
    }

    private static boolean isDecimal(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < '0' || character > '9') {
                return false;
            }
        }
        return true;
    }

    private static String defaultAutoSni() {
        List<String> values = ProbeConfig.get().extraSni();
        StringBuilder result = new StringBuilder();
        for (String value : values) {
            if (value == null || value.trim().isEmpty()) {
                continue;
            }
            if (result.length() > 0) {
                result.append(", ");
            }
            result.append(value.trim());
        }
        return result.toString();
    }

    public static List<String> mirrors(Context context) {
        List<String> cached = mirrorCache;
        if (cached != null) {
            return cached;
        }
        synchronized (NetworkSettings.class) {
            if (mirrorCache == null) {
                List<String> loaded = new ArrayList<>();
                try (InputStream input = NetworkSettings.class.getResourceAsStream(
                                "/mirrors.json");
                     BufferedReader reader = new BufferedReader(
                             new InputStreamReader(input, StandardCharsets.UTF_8))) {
                    StringBuilder json = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        json.append(line);
                    }
                    JSONArray array = new JSONArray(json.toString());
                    for (int index = 0; index < array.length(); index++) {
                        String value = array.optString(index, "").trim();
                        if (!value.isEmpty() && !loaded.contains(value)) {
                            loaded.add(value);
                        }
                    }
                } catch (Exception exception) {
                    // A missing or malformed JSON must not disable the app.
                    loaded.clear();
                    loaded.add(AUTO_MIRROR);
                    loaded.add(Constants.DEFAULT_BASE_URL);
                }
                mirrorCache = Collections.unmodifiableList(loaded);
            }
            return mirrorCache;
        }
    }

    /** Ordered base URLs from mirrors.json, without the "auto" pseudo-entry. */
    public static List<String> directBases(Context context) {
        List<String> bases = new ArrayList<>();
        for (String mirror : mirrors(context)) {
            if (!AUTO_MIRROR.equalsIgnoreCase(mirror)) {
                bases.add(mirror);
            }
        }
        return Collections.unmodifiableList(bases);
    }

    private static String preferredMirrorValue(String value) {
        if (value == null || value.trim().isEmpty()) {
            return AUTO_MIRROR;
        }
        String normalized = value.trim();
        String upper = normalized.toUpperCase(Locale.US);
        if ("RUTOR_INFO".equals(upper)) {
            return "https://rutor.info";
        }
        if ("RUTOR_IS".equals(upper)) {
            return "https://rutor.is";
        }
        if ("RUTOR_LIB".equals(upper)) {
            return "http://rutor.lib";
        }
        return normalized;
    }

    private static <T extends Enum<T>> T enumValue(Class<T> type, String value,
                                                   T fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, value.trim().toUpperCase(Locale.US));
        } catch (IllegalArgumentException exception) {
            return fallback;
        }
    }

    private static String emptyIfNull(String value) {
        return value == null ? "" : value;
    }
}
