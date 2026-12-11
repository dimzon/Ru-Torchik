package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;

import com.github.dimzon.rutorushka.tv.R;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import okhttp3.Dns;

/**
 * Mixes a static list of known mirror addresses into every DNS answer.
 *
 * The list is independent of the selected DNS provider and of the network mode.
 * Known addresses are placed before resolver answers (but after runtime pins),
 * so a poisoned or incomplete reply cannot hide a working mirror address.
 */
public final class KnownIps {

    private static volatile Map<String, List<InetAddress>> cache;

    private KnownIps() {
    }

    public static Dns wrap(final Dns delegate, final Context context) {
        return hostname -> {
            List<InetAddress> knownAddresses = load().get(normalize(hostname));
            List<InetAddress> result = new ArrayList<InetAddress>();
            if (knownAddresses != null) {
                result.addAll(knownAddresses);
            }
            try {
                for (InetAddress address : delegate.lookup(hostname)) {
                    if (!result.contains(address)) {
                        result.add(address);
                    }
                }
            } catch (UnknownHostException exception) {
                if (result.isEmpty()) {
                    throw exception;
                }
            }
            return result;
        };
    }

    /** Known addresses for one host, empty when the host is not listed. */
    public static List<InetAddress> addressesFor(Context context, String host) {
        List<InetAddress> addresses = load().get(normalize(host));
        return addresses == null ? Collections.<InetAddress>emptyList() : addresses;
    }

    /** Addresses for the mirror hosts only, for building the auto-probe IP pool. */
    public static List<InetAddress> mirrorAddresses() {
        List<InetAddress> result = new ArrayList<InetAddress>();
        Map<String, List<InetAddress>> loaded = load();
        Set<String> excluded = new HashSet<String>();
        for (String host : ProbeConfig.get().ipExcludeHosts()) {
            excluded.add(normalize(host));
        }
        for (Map.Entry<String, List<InetAddress>> entry : loaded.entrySet()) {
            if (!excluded.contains(entry.getKey())) {
                result.addAll(entry.getValue());
            }
        }
        return result;
    }

    private static String normalize(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.toLowerCase(Locale.US);
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static boolean contains(Set<String> hosts, String hostname) {
        String normalized = normalize(hostname);
        for (String host : hosts) {
            if (normalize(host).equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, List<InetAddress>> load() {
        Map<String, List<InetAddress>> loaded = cache;
        if (loaded != null) {
            return loaded;
        }
        synchronized (KnownIps.class) {
            if (cache == null) {
                cache = Collections.unmodifiableMap(read());
            }
            return cache;
        }
    }

    private static Map<String, List<InetAddress>> read() {
        Map<String, List<InetAddress>> result = new HashMap<String, List<InetAddress>>();
        try {
            InputStream input = KnownIps.class.getResourceAsStream("/known_ips.json");
            if (input == null) {
                return result;
            }
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(input, StandardCharsets.UTF_8));
            StringBuilder json = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                json.append(line);
            }
            reader.close();

            JSONObject root = new JSONObject(json.toString());
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String host = keys.next();
                JSONArray array = root.optJSONArray(host);
                if (array == null) {
                    continue;
                }
                List<InetAddress> addresses = new ArrayList<InetAddress>();
                for (int index = 0; index < array.length(); index++) {
                    String literal = array.optString(index, "").trim();
                    if (literal.isEmpty()) {
                        continue;
                    }
                    try {
                        addresses.add(InetAddress.getByName(literal));
                    } catch (UnknownHostException ignored) {
                        // Skip malformed literals instead of breaking the whole list.
                    }
                }
                if (!addresses.isEmpty()) {
                    result.put(normalize(host), Collections.unmodifiableList(addresses));
                }
            }
        } catch (Exception ignored) {
            // A missing or malformed config just yields an empty known-IP list.
        }
        return result;
    }
}
