package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Remembers the last working route in the existing network_settings file.
 *
 * <p>Four plain keys, no JSON, no fingerprints: the route is a hint and is always
 * re-verified with a real catalog request before it is used.
 */
public final class LastRoute implements RouteStore {
    private static final String PREFS = "network_settings";
    private static final String KEY_STAGE = "last_route_stage";
    private static final String KEY_HOST = "last_route_host";
    private static final String KEY_IP = "last_route_ip";
    private static final String KEY_MIRROR = "last_route_mirror";

    private static final Pattern IPV4 = Pattern.compile(
            "^\\d{1,3}(?:\\.\\d{1,3}){3}$");
    private static final Pattern IPV6 = Pattern.compile(
            "^[0-9a-fA-F:.%]+$");

    private final SharedPreferences preferences;
    private final Context context;

    public LastRoute(Context context) {
        this.context = context.getApplicationContext();
        this.preferences = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    @Override
    @Nullable
    public SavedRoute load(NetworkSettings.Config config) {
        if (config == null) {
            return null;
        }
        if (config.mode == NetworkSettings.NetworkMode.OFF) {
            MirrorProber.Choice choice = loadPinned(config);
            return choice == null ? null : SavedRoute.pinned(choice);
        }
        String mirror = preferences.getString(KEY_MIRROR, null);
        if (mirror == null || mirror.trim().isEmpty()) {
            return null;
        }
        String normalized = trimTrailingSlash(mirror.trim());
        if (!isAuto(config.preferredMirror)
                && !normalized.equals(trimTrailingSlash(config.preferredMirror))) {
            return null;
        }
        if (!NetworkSettings.directBases(context).contains(normalized)) {
            return null;
        }
        return SavedRoute.mirror(normalized);
    }

    @Nullable
    private MirrorProber.Choice loadPinned(NetworkSettings.Config config) {
        String stage = preferences.getString(KEY_STAGE, null);
        String host = preferences.getString(KEY_HOST, null);
        String address = preferences.getString(KEY_IP, null);
        if (stage == null || host == null || address == null) {
            return null;
        }
        if (!MirrorProber.DIRECT_TLS.equals(stage) && !MirrorProber.KVN_TLS.equals(stage)
                && !MirrorProber.PLAIN_HTTP.equals(stage)) {
            return null;
        }
        String normalizedHost = host.trim().toLowerCase(Locale.US);
        if (normalizedHost.isEmpty() || !currentHosts().contains(normalizedHost)) {
            return null;
        }
        if (!isIpLiteral(address.trim())) {
            return null;
        }
        try {
            InetAddress parsed = InetAddress.getByName(address.trim());
            String scheme = MirrorProber.PLAIN_HTTP.equals(stage) ? "http://" : "https://";
            return new MirrorProber.Choice(scheme + normalizedHost, parsed, stage, normalizedHost);
        } catch (UnknownHostException exception) {
            return null;
        }
    }

    @Override
    public void savePinned(MirrorProber.Choice choice) {
        if (choice == null || choice.address == null) {
            return;
        }
        preferences.edit()
                .putString(KEY_STAGE, choice.stage)
                .putString(KEY_HOST, choice.host)
                .putString(KEY_IP, choice.address.getHostAddress())
                .remove(KEY_MIRROR)
                .apply();
    }

    @Override
    public void saveMirror(String mirror) {
        if (mirror == null || mirror.trim().isEmpty()) {
            return;
        }
        preferences.edit()
                .putString(KEY_MIRROR, trimTrailingSlash(mirror.trim()))
                .remove(KEY_STAGE)
                .remove(KEY_HOST)
                .remove(KEY_IP)
                .apply();
    }

    @Override
    public void clear() {
        preferences.edit()
                .remove(KEY_STAGE)
                .remove(KEY_HOST)
                .remove(KEY_IP)
                .remove(KEY_MIRROR)
                .apply();
    }

    private Set<String> currentHosts() {
        ProbeConfig config = ProbeConfig.get();
        Set<String> hosts = new HashSet<>();
        for (String host : config.sni()) {
            hosts.add(host.toLowerCase(Locale.US));
        }
        for (String host : config.httpHosts()) {
            hosts.add(host.toLowerCase(Locale.US));
        }
        return hosts;
    }

    static boolean isIpLiteral(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        if (IPV4.matcher(value).matches()) {
            String[] parts = value.split("\\.");
            for (String part : parts) {
                if (Integer.parseInt(part) > 255) {
                    return false;
                }
            }
            return true;
        }
        return value.indexOf(':') >= 0 && IPV6.matcher(value).matches();
    }

    private static boolean isAuto(String mirror) {
        return mirror == null || "auto".equalsIgnoreCase(mirror.trim());
    }

    private static String trimTrailingSlash(String value) {
        String result = value == null ? "" : value.trim();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
