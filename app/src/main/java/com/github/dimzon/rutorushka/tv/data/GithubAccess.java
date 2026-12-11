package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Self-contained GitHub access layer: hosts, seed addresses, direct/pinned routes
 * with SNI fallback, manual redirects and an internal journal. Isolated on purpose
 * so the strategy list can be changed without touching the update/version logic.
 */
public final class GithubAccess implements UpdateAccess {
    private static final int MAX_REDIRECTS = 5;

    private final GithubHttp http;
    private final HostResolver resolver;
    private final SeedSource seeds;
    private final boolean proxy;
    private final boolean autoMode;
    private final List<String> sniCandidates;
    private final LogSink log;
    private final Map<String, List<InetAddress>> resolved = new HashMap<>();

    public GithubAccess(Context context, NetworkClient client, LogSink log) {
        this(new OkHttpGithubHttp(client.getCurrentClient(), context),
                new DohHostResolver(),
                new GithubIps(),
                isProxyMode(client.currentConfig().mode),
                isAutoMode(client.currentConfig().mode),
                sniCandidates(client.currentConfig()),
                log);
    }

    GithubAccess(GithubHttp http, HostResolver resolver, SeedSource seeds,
                 boolean proxy, boolean autoMode, List<String> sniCandidates, LogSink log) {
        this.http = http;
        this.resolver = resolver;
        this.seeds = seeds;
        this.proxy = proxy;
        this.autoMode = autoMode;
        this.sniCandidates = sniCandidates == null
                ? Collections.<String>emptyList() : sniCandidates;
        this.log = log == null ? LogSink.NONE : log;
    }

    GithubAccess(GithubHttp http, HostResolver resolver, SeedSource seeds,
                 boolean proxy, boolean autoMode, LogSink log) {
        this(http, resolver, seeds, proxy, autoMode, Collections.<String>emptyList(), log);
    }

    /** Keeps the old test seam: auto route set unless proxy mode is on. */
    GithubAccess(GithubHttp http, HostResolver resolver, SeedSource seeds,
                 boolean proxy, LogSink log) {
        this(http, resolver, seeds, proxy, !proxy, log);
    }

    private static List<String> sniCandidates(NetworkSettings.Config config) {
        if (config == null || config.mode != NetworkSettings.NetworkMode.OFF) {
            return Collections.emptyList();
        }
        List<String> result = new ArrayList<>();
        for (String part : config.autoSni.split("[\\s,]+")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        String alphabet = "abcdefghijklmnopqrstuvwxyz0123456789";
        ThreadLocalRandom random = ThreadLocalRandom.current();
        StringBuilder label = new StringBuilder(14);
        for (int index = 0; index < 14; index++) {
            label.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        result.add(label.append(".by").toString());
        return result;
    }

    private static boolean isProxyMode(NetworkSettings.NetworkMode mode) {
        return mode == NetworkSettings.NetworkMode.HTTP
                || mode == NetworkSettings.NetworkMode.SOCKS;
    }

    private static boolean isAutoMode(NetworkSettings.NetworkMode mode) {
        return mode == NetworkSettings.NetworkMode.OFF;
    }

    @Override
    public FetchResult fetch(String url, Map<String, String> headers, int timeoutMs)
            throws IOException {
        try (HttpResponse response = open(url, headers, timeoutMs)) {
            return new FetchResult(response.code(), response.readText());
        }
    }

    @Override
    public void download(String url, Map<String, String> headers, int timeoutMs, File target,
                         Runnable onDownloading, UpdateChecker.ProgressListener listener)
            throws IOException {
        try (HttpResponse response = open(url, headers, timeoutMs)) {
            if (response.code() < 200 || response.code() >= 300) {
                throw new IOException("HTTP " + response.code());
            }
            if (onDownloading != null) {
                onDownloading.run();
            }
            long total = response.contentLength();
            try (FileOutputStream output = new FileOutputStream(target)) {
                InputStream input = response.body();
                byte[] buffer = new byte[16 * 1024];
                long copied = 0;
                int lastPercent = -1;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    output.write(buffer, 0, read);
                    copied += read;
                    if (listener != null && total > 0) {
                        int percent = (int) Math.min(100, copied * 100 / total);
                        if (percent != lastPercent) {
                            lastPercent = percent;
                            listener.onProgress(percent);
                        }
                    }
                }
                output.flush();
            }
        }
    }

    private HttpResponse open(String url, Map<String, String> headers, int timeoutMs)
            throws IOException {
        return open(url, headers, timeoutMs, 0);
    }

    private HttpResponse open(String url, Map<String, String> headers, int timeoutMs, int hop)
            throws IOException {
        if (hop > MAX_REDIRECTS) {
            throw new IOException("too many redirects");
        }
        Map<String, String> requestHeaders = headers == null
                ? Collections.<String, String>emptyMap() : headers;
        IOException last = null;
        for (Route route : routes(url)) {
            try {
                HttpResponse response = http.execute(new HttpRequest(
                        url, requestHeaders, timeoutMs, route.address, route.sniHost));
                if (response.isRedirect()) {
                    String next = resolveRedirect(url, response.location());
                    if (next != null) {
                        int code = response.code();
                        response.close();
                        log.line("github: " + route.label + " " + url + " -> " + code
                                + " " + next);
                        return open(next, headers, timeoutMs, hop + 1);
                    }
                }
                log.line("github: " + route.label + " " + url + " -> HTTP " + response.code());
                return response;
            } catch (IOException exception) {
                last = exception;
                log.line("github: " + route.label + " " + url + " failed: "
                        + describe(exception));
            }
        }
        throw last != null ? last : new IOException("no GitHub route for " + url);
    }

    private List<Route> routes(String url) {
        if (proxy) {
            return Collections.singletonList(new Route(null, "proxy"));
        }
        List<Route> routes = new ArrayList<>();
        routes.add(new Route(null, "direct"));
        String host = hostOf(url);
        List<InetAddress> found = addresses(host);
        for (InetAddress address : found) {
            routes.add(new Route(address, "pin " + address.getHostAddress()));
        }
        if (autoMode && !sniCandidates.isEmpty()) {
            InetAddress pinned = found.isEmpty() ? null : found.get(0);
            for (String sni : sniCandidates) {
                routes.add(new Route(pinned, "sni " + sni, sni));
            }
        }
        return routes;
    }

    private List<InetAddress> addresses(String host) {
        if (host.isEmpty()) {
            return Collections.emptyList();
        }
        List<InetAddress> cached = resolved.get(host);
        if (cached != null) {
            return cached;
        }
        LinkedHashMap<String, InetAddress> unique = new LinkedHashMap<>();
        try {
            for (InetAddress address : resolver.resolve(host)) {
                unique.put(address.getHostAddress(), address);
            }
        } catch (RuntimeException ignored) {
            // Fall through to seeds.
        }
        try {
            for (InetAddress address : seeds.seeds(host)) {
                unique.put(address.getHostAddress(), address);
            }
        } catch (RuntimeException ignored) {
            // A malformed seed list must not break direct access.
        }
        List<InetAddress> result = new ArrayList<>(unique.values());
        resolved.put(host, result);
        log.line("github: " + host + " resolved to " + result.size() + " address(es)");
        return result;
    }

    private static String resolveRedirect(String base, String location) {
        try {
            return URI.create(base).resolve(location).toString();
        } catch (RuntimeException exception) {
            return null;
        }
    }

    static String hostOf(String url) {
        try {
            String host = URI.create(url).getHost();
            return host == null ? "" : host.toLowerCase(Locale.US);
        } catch (RuntimeException exception) {
            return "";
        }
    }

    private static String describe(IOException exception) {
        String message = exception.getMessage();
        return exception.getClass().getSimpleName()
                + (message == null || message.isEmpty() ? "" : ": " + message);
    }

    private static final class Route {
        final InetAddress address;
        final String label;
        final String sniHost;

        Route(InetAddress address, String label) {
            this(address, label, null);
        }

        Route(InetAddress address, String label, String sniHost) {
            this.address = address;
            this.label = label;
            this.sniHost = sniHost;
        }
    }

    private static final class OkHttpGithubHttp implements GithubHttp {
        private final OkHttpClient client;
        private final Context context;

        OkHttpGithubHttp(OkHttpClient client, Context context) {
            this.client = client;
            this.context = context;
        }

        @Override
        public HttpResponse execute(HttpRequest request) throws IOException {
            Request.Builder builder = new Request.Builder().url(request.url).get();
            if (request.headers != null) {
                for (Map.Entry<String, String> header : request.headers.entrySet()) {
                    builder.header(header.getKey(), header.getValue());
                }
            }
            Call call = NetworkClient.newRouteCall(client, builder.build(),
                    request.timeoutMs, request.address, request.sniHost);
            Response response = call.execute();
            ResponseBody body = response.body();
            return new HttpResponse(response.code(), response.header("Location"),
                    body == null ? new ByteArrayInputStream(new byte[0]) : body.byteStream(),
                    body == null ? 0 : body.contentLength(), response);
        }
    }

    private static final class DohHostResolver implements HostResolver {
        private final DohResolver resolver = new DohResolver();

        @Override
        public List<InetAddress> resolve(String host) {
            return resolver.resolve(host);
        }
    }
}
