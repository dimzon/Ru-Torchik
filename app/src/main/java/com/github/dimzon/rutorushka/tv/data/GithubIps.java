package com.github.dimzon.rutorushka.tv.data;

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
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Fallback seed addresses for GitHub hosts, kept in a separate resource so the
 * rutor mirror pool in known_ips.json is not polluted.
 */
public final class GithubIps implements SeedSource {
    private static volatile Map<String, List<InetAddress>> cache;

    @Override
    public List<InetAddress> seeds(String host) {
        List<InetAddress> addresses = load().get(normalize(host));
        return addresses == null ? Collections.<InetAddress>emptyList() : addresses;
    }

    private static Map<String, List<InetAddress>> load() {
        Map<String, List<InetAddress>> loaded = cache;
        if (loaded != null) {
            return loaded;
        }
        synchronized (GithubIps.class) {
            if (cache == null) {
                cache = Collections.unmodifiableMap(read());
            }
            return cache;
        }
    }

    private static Map<String, List<InetAddress>> read() {
        Map<String, List<InetAddress>> result = new HashMap<>();
        try (InputStream input = GithubIps.class.getResourceAsStream("/github_ips.json")) {
            if (input == null) {
                return result;
            }
            StringBuilder json = new StringBuilder();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(input, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                json.append(line);
            }
            JSONObject root = new JSONObject(json.toString());
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String host = keys.next();
                JSONArray array = root.optJSONArray(host);
                if (array == null) {
                    continue;
                }
                List<InetAddress> addresses = new ArrayList<>();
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
            // A missing or malformed resource simply yields no seeds.
        }
        return result;
    }

    private static String normalize(String host) {
        String value = host == null ? "" : host.toLowerCase(Locale.US);
        while (value.endsWith(".")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }
}
