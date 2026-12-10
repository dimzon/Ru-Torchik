package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;
import android.util.Log;

import com.github.dimzon.rutorushka.tv.R;
import com.github.dimzon.rutorushka.tv.kvn.DohDns;
import com.github.dimzon.rutorushka.tv.kvn.KvnProxy;
import com.github.dimzon.rutorushka.tv.kvn.TargetIps;
import com.github.dimzon.rutorushka.tv.utils.Constants;

import org.xbill.DNS.AAAARecord;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.Lookup;
import org.xbill.DNS.Record;
import org.xbill.DNS.SimpleResolver;
import org.xbill.DNS.Type;

import java.io.IOException;
import java.net.Authenticator;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Credentials;
import okhttp3.Dns;
import okhttp3.EventListener;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Process-wide, atomically reloadable OkHttp client and stable Glide call factory. */
public final class NetworkClient implements Call.Factory {
    private static final long DNS_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long RETIRE_DELAY_SECONDS = 30;
    private static final Object SOCKS_AUTH_LOCK = new Object();
    private static final ScheduledExecutorService RETIRE_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "rutor-network-retire");
                thread.setDaemon(true);
                return thread;
            });

    private static volatile NetworkClient instance;
    private static SocksAuthenticator installedSocksAuthenticator;
    private static boolean ownsSocksProperties;

    private final Context appContext;
    private volatile OkHttpClient currentClient;
    private volatile OkHttpClient kvnClient;
    private volatile TargetIps kvnTargets;
    private volatile NetworkSettings.Config currentConfig;
    private final Call.Factory callFactory = request -> currentClient.newCall(request);
    private final ConcurrentHashMap<String, List<InetAddress>> pinnedAddresses =
            new ConcurrentHashMap<String, List<InetAddress>>();

    private NetworkClient(Context context) {
        appContext = context.getApplicationContext();
        NetworkSettings.Config config = validConfig(NetworkSettings.load(appContext));
        OkHttpClient client = buildClient(config);
        currentConfig = config;
        currentClient = client;
        updateSocksAuthentication(config);
    }

    public static synchronized NetworkClient initialize(Context context) {
        if (instance == null) {
            instance = new NetworkClient(context);
        }
        return instance;
    }

    public static NetworkClient getInstance(Context context) {
        NetworkClient existing = instance;
        return existing == null ? initialize(context) : existing;
    }

    /** Returns the application-initialized singleton. */
    public static NetworkClient getInstance() {
        NetworkClient existing = instance;
        if (existing == null) {
            throw new IllegalStateException("NetworkClient has not been initialized");
        }
        return existing;
    }

    /** Reads persisted settings and swaps the client without restarting the process. */
    public synchronized void reload() {
        NetworkSettings.Config config = validConfig(NetworkSettings.load(appContext));
        OkHttpClient replacement = buildClient(config);
        OkHttpClient previous = currentClient;
        pinnedAddresses.clear();
        synchronized (SOCKS_AUTH_LOCK) {
            updateSocksAuthentication(config);
        currentConfig = config;
        currentClient = replacement;
        kvnClient = null;
    }
        if (previous != replacement) {
            retireClient(previous);
        }
        RutorParser.resetSourceSelection();
        new LastRoute(appContext).clear();
        RutorRequestFactory.reset();
    }

    public OkHttpClient getCurrentClient() {
        return currentClient;
    }

    /**
     * Client with KVN forced on, used as a fallback when a direct request fails.
     * When a proxy is configured, the current client is returned since that path
     * already avoids the direct-route failure.
     */
    public synchronized OkHttpClient kvnClient() {
        OkHttpClient cached = kvnClient;
        if (cached != null) {
            return cached;
        }
        NetworkSettings.Config config = currentConfig;
        if (config.mode != NetworkSettings.NetworkMode.OFF) {
            cached = currentClient;
        } else {
            cached = buildClient(config, true, true);
        }
        kvnClient = cached;
        TargetIps targets = kvnTargets;
        if (targets != null && targets.isEmpty()) {
            for (String host : kvnHosts(appContext)) {
                try {
                    cached.dns().lookup(host);
                } catch (Exception ignored) {
                    // The per-request path still resolves the host when it is used.
                }
            }
        }
        return cached;
    }

    public NetworkSettings.Config currentConfig() {
        return currentConfig;
    }

    /** Application context shared with data-layer helpers in this package. */
    Context appContext() {
        return appContext;
    }

    /** This factory identity never changes; every call resolves the current client. */
    public Call.Factory getCallFactory() {
        return callFactory;
    }

    @Override
    public Call newCall(Request request) {
        return currentClient.newCall(request);
    }

    /** Applies legacy per-request timeouts while retaining the current DNS/proxy/TLS setup. */
    public Call newCall(Request request, int timeoutMs) {
        return newCall(request, timeoutMs, null, null);
    }

    /** Same as above, but forces one host to a specific address for this request only. */
    public Call newCall(Request request, int timeoutMs, String pinnedHost,
                        InetAddress address) {
        return newCall(currentClient, request, timeoutMs, pinnedHost, address);
    }

    /** Builds a timeout/pin-aware call for any client, including fallback clients. */
    public static Call newCall(OkHttpClient client, Request request, int timeoutMs,
                               String pinnedHost, InetAddress address) {
        OkHttpClient.Builder builder = withTimeout(client, timeoutMs);
        if (pinnedHost != null && address != null) {
            pinDns(builder, client.dns(), pinnedHost, address);
        }
        return builder.build().newCall(request);
    }

    /** Binds a mirror request to its selected origin and address. */
    static Call newMirrorCall(OkHttpClient client, Context context, Request request,
                              int timeoutMs, InetAddress address, boolean kvn) {
        return newMirrorCall(client, context, request, timeoutMs, address, kvn, null);
    }

    static Call newMirrorCall(OkHttpClient client, Context context, Request request,
                              int timeoutMs, InetAddress address, boolean kvn, Runnable onStart) {
        HttpUrl origin = request.url();
        OkHttpClient.Builder builder = withTimeout(client, timeoutMs).proxy(Proxy.NO_PROXY);
        if (kvn) {
            KvnProxy.pinTunnel(builder, context, origin, address);
        } else {
            pinDns(builder, client.dns(), origin.host(), address);
        }
        if (onStart != null) {
            builder.eventListener(new EventListener() {
                @Override
                public void callStart(Call call) {
                    onStart.run();
                }
            });
        }
        builder.followSslRedirects(false).addNetworkInterceptor(chain -> {
            if (!sameOrigin(origin, chain.request().url())) {
                throw new IOException("Mirror response redirected to a different origin");
            }
            Response response = chain.proceed(chain.request());
            String location = response.header("Location");
            if (response.isRedirect() && location != null) {
                HttpUrl target = response.request().url().resolve(location);
                if (target != null && !sameOrigin(origin, target)) {
                    response.close();
                    throw new IOException("Mirror response redirected to a different origin");
                }
            }
            return response;
        });
        return builder.build().newCall(request);
    }

    /**
     * Route-aware call for non-mirror hosts (GitHub): optional address pin, optional KVN,
     * redirects are followed manually by the caller so every hop can pick its own route.
     */
    static Call newRouteCall(OkHttpClient client, Context context, Request request,
                             int timeoutMs, InetAddress address, boolean kvn) {
        OkHttpClient.Builder builder = withTimeout(client, timeoutMs)
                .followRedirects(false)
                .followSslRedirects(false);
        if (address != null) {
            if (kvn) {
                KvnProxy.pinTunnel(builder, context, request.url(), address);
            } else {
                pinDns(builder, client.dns(), request.url().host(), address);
            }
        }
        return builder.build().newCall(request);
    }

    private static boolean sameOrigin(HttpUrl origin, HttpUrl target) {
        return origin.scheme().equals(target.scheme()) && origin.host().equals(target.host())
                && origin.port() == target.port();
    }

    private static OkHttpClient.Builder withTimeout(OkHttpClient client, int timeoutMs) {
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("timeoutMs must be positive");
        }
        return client.newBuilder()
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS);
    }

    private static void pinDns(OkHttpClient.Builder builder, Dns delegate,
                               String host, InetAddress address) {
        builder.dns(hostname -> host.equalsIgnoreCase(hostname)
                ? Collections.singletonList(address) : delegate.lookup(hostname));
    }

    synchronized MirrorNetwork mirrorNetwork() {
        return new MirrorNetwork(currentConfig, currentClient);
    }

    static final class MirrorNetwork {
        final NetworkSettings.Config config;
        final OkHttpClient client;

        MirrorNetwork(NetworkSettings.Config config, OkHttpClient client) {
            this.config = config;
            this.client = client;
        }

        Dns discoveryDns() {
            return dnsFor(config);
        }
    }

    /** Pins a mirror host to a known-good address for subsequent requests. */
    void pinAddress(String host, InetAddress address) {
        if (host == null || address == null) {
            return;
        }
        String key = host.toLowerCase(Locale.US);
        List<InetAddress> pinned = Collections.singletonList(address);
        if (pinned.equals(pinnedAddresses.get(key))) {
            return;
        }
        pinnedAddresses.put(key, pinned);
        OkHttpClient client = currentClient;
        if (client != null) {
            client.connectionPool().evictAll();
        }
        Log.i("RutorushkaNetwork", "Pinned " + host + " to " + address.getHostAddress());
    }

    /** Resolves all addresses of a host using the active DNS configuration. */
    List<InetAddress> resolveHost(String host) throws UnknownHostException {
        return currentClient.dns().lookup(host);
    }

    /** Tests a candidate snapshot without saving it or changing the active client. */
    public List<DiagnosticResult> diagnose(NetworkSettings.Config candidate) {
        return diagnose(candidate, null);
    }

    /** Receives one line per diagnostic step for the user-visible diagnostics journal. */
    public interface DiagnosticListener {
        void onDiagnosticLog(String line);
    }

    /** Tests a candidate snapshot and journals every probed mirror. */
    public List<DiagnosticResult> diagnose(NetworkSettings.Config candidate,
                                           DiagnosticListener listener) {
        return diagnose(candidate, listener, CancelToken.NONE, ProbeProgress.NONE);
    }

    /** Tests a candidate snapshot with cooperative cancellation and live progress. */
    public List<DiagnosticResult> diagnose(NetworkSettings.Config candidate,
                                           DiagnosticListener listener,
                                           CancelToken cancel,
                                           ProbeProgress progress) {
        log(listener, "candidate config: " + describeConfig(candidate));
        NetworkSettings.ValidationError validationError = NetworkSettings.validate(candidate);
        if (validationError != null) {
            String detail = appContext.getString(validationError.messageRes);
            log(listener, "validation failed: " + detail);
            return Collections.singletonList(new DiagnosticResult(
                    appContext.getString(R.string.network_diagnostics_result), false, detail));
        }

        OkHttpClient diagnosticClient = buildClient(candidate, false);
        try {
            MirrorNetwork network = new MirrorNetwork(candidate, diagnosticClient);
            StartupNetworkCheck.PinnedProbe pinned = NetworkBootstrap.pinnedProbe(
                    network, appContext, cancel, progress, listener);
            StartupNetworkCheck.MirrorProbe mirror =
                    NetworkBootstrap.mirrorProbe(diagnosticClient);
            List<String> bases = RutorParser.orderedDirectBases(candidate,
                    NetworkSettings.directBases(appContext));
            boolean active = candidate.equals(currentConfig);
            StartupNetworkCheck.RouteInstaller installer = active
                    ? NetworkBootstrap.installer(currentClient)
                    : StartupNetworkCheck.RouteInstaller.NONE;
            RouteStore store = new LastRoute(appContext);
            NetworkDiagnostics.Result result;
            if (candidate.mode == NetworkSettings.NetworkMode.SOCKS) {
                synchronized (SOCKS_AUTH_LOCK) {
                    NetworkSettings.Config previous = currentConfig;
                    try {
                        updateSocksAuthentication(candidate);
                        result = NetworkDiagnostics.run(candidate, active, pinned, mirror, bases,
                                store, installer, ProbeConfig.get().probeTimeoutMs(),
                                cancel, progress);
                    } finally {
                        updateSocksAuthentication(previous);
                    }
                }
            } else {
                result = NetworkDiagnostics.run(candidate, active, pinned, mirror, bases,
                        store, installer, ProbeConfig.get().probeTimeoutMs(), cancel, progress);
            }
            log(listener, "diagnostics result: " + result.status);
            boolean success = result.status == NetworkDiagnostics.Status.SUCCESS;
            String label = appContext.getString(R.string.network_diagnostics_result);
            String detail;
            if (success) {
                detail = result.attempts.isEmpty() ? "" : result.attempts.get(0).detail;
                detail = detail + " · " + appContext.getString(active
                        ? R.string.network_diagnostics_saved
                        : R.string.network_diagnostics_apply_to_save);
            } else if (result.status == NetworkDiagnostics.Status.CANCELLED) {
                detail = appContext.getString(R.string.network_diagnostics_cancelled);
            } else {
                detail = appContext.getString(R.string.network_no_mirror);
            }
            return Collections.singletonList(new DiagnosticResult(label, success, detail));
        } finally {
            diagnosticClient.dispatcher().executorService().shutdown();
            diagnosticClient.connectionPool().evictAll();
        }
    }

    /** Hosts explicitly listed with an http:// scheme in mirrors.json on the classpath. */
    static Set<String> cleartextHosts(List<String> bases) {
        Set<String> hosts = new HashSet<String>();
        for (String baseUrl : bases) {
            if (!baseUrl.regionMatches(true, 0, "http://", 0, 7)) {
                continue;
            }
            String host = parseHost(baseUrl);
            if (host != null && !host.isEmpty()) {
                hosts.add(host.toLowerCase(Locale.US));
            }
        }
        return hosts;
    }

    static boolean isCleartextHostAllowed(String host, Set<String> allowedHosts) {
        if (host == null) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.US);
        for (String allowed : allowedHosts) {
            if (normalized.equals(allowed) || normalized.endsWith("." + allowed)) {
                return true;
            }
        }
        return false;
    }

    private static String parseHost(String url) {
        try {
            return new URI(url).getHost();
        } catch (URISyntaxException exception) {
            return null;
        }
    }

    private static String hostOf(String baseUrl) {
        String host = parseHost(baseUrl);
        return host == null || host.isEmpty() ? baseUrl : host;
    }

    public static final class DiagnosticResult {
        public final String label;
        public final boolean success;
        public final String detail;

        public DiagnosticResult(String label, boolean success, String detail) {
            this.label = label;
            this.success = success;
            this.detail = detail;
        }
    }

    private static void log(DiagnosticListener listener, String message) {
        if (listener != null) {
            listener.onDiagnosticLog(message);
        }
    }

    private static String describeConfig(NetworkSettings.Config config) {
        StringBuilder result = new StringBuilder();
        result.append("mirror=").append(config.preferredMirror)
                .append(" dns=").append(config.dnsProvider);
        if (config.dnsProvider == NetworkSettings.DnsProvider.CUSTOM) {
            result.append(" custom=").append(config.customDnsPrimary);
            if (!config.customDnsSecondary.isEmpty()) {
                result.append(',').append(config.customDnsSecondary);
            }
        }
        result.append(" mode=").append(config.mode);
        if (config.mode == NetworkSettings.NetworkMode.HTTP
                || config.mode == NetworkSettings.NetworkMode.SOCKS) {
            result.append(" host=").append(config.proxyHost)
                    .append(':').append(config.proxyPort)
                    .append(" auth=").append(!config.proxyUsername.isEmpty()
                            || !config.proxyPassword.isEmpty() ? "set" : "none");
        }
        result.append(" trustAllTls=").append(config.trustAllTls);
        return result.toString();
    }

    private OkHttpClient buildClient(NetworkSettings.Config config) {
        return buildClient(config, true, false);
    }

    private OkHttpClient buildClient(NetworkSettings.Config config, boolean usePins) {
        return buildClient(config, usePins, false);
    }

    private OkHttpClient buildClient(NetworkSettings.Config config, boolean usePins,
                                     boolean forceKvn) {
        Set<String> allowedCleartextHosts =
                cleartextHosts(NetworkSettings.directBases(appContext));
        boolean kvnEnabled = forceKvn && config.mode == NetworkSettings.NetworkMode.OFF;
        TargetIps kvnTargets = new TargetIps();
        if (kvnEnabled) {
            this.kvnTargets = kvnTargets;
        }
        Dns configuredDns = dnsWithKvn(config, usePins, kvnEnabled, kvnTargets);
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .callTimeout(20, TimeUnit.SECONDS)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .dns(configuredDns)
                .proxy(proxyFor(config))
                // NSC permits cleartext app-wide; the mirror list stays the single source.
                .addNetworkInterceptor(chain -> {
                    Request request = chain.request();
                    String host = request.url().host();
                    if (!request.isHttps()
                            && !isCleartextHostAllowed(host, allowedCleartextHosts)) {
                        throw new IOException("Cleartext HTTP is not allowed for " + host);
                    }
                    return chain.proceed(request);
                });

        // KVN fragmentation happens in KvnProxy, which owns raw stream bytes.
        // A socket factory cannot do this on Android (Conscrypt writes straight
        // to the file descriptor), and it breaks the TLS handshake there.

        if (config.mode == NetworkSettings.NetworkMode.HTTP
                && hasProxyCredentials(config)) {
            builder.proxyAuthenticator((route, response) -> {
                if (response.code() != 407 || route.proxy() == null
                        || route.proxy().type() != Proxy.Type.HTTP) {
                    return null;
                }
                return response.request().newBuilder()
                        .header("Proxy-Authorization", Credentials.basic(
                                config.proxyUsername, config.proxyPassword,
                                StandardCharsets.UTF_8))
                        .build();
            });
        }
        if (config.trustAllTls) {
            installTrustAllTls(builder);
        } else {
            installMirrorTrust(builder);
        }
        return builder.build();
    }

    /**
     * Accepts certificates issued to any configured mirror host. The CA chain is
     * still verified; only the binding to the requested hostname is widened.
     */
    private static void installMirrorTrust(OkHttpClient.Builder builder) {
        ProbeConfig config = ProbeConfig.get();
        MirrorTrustManager trustManager = new MirrorTrustManager(
                config.certSanWhitelist(), config.trustNonRutor());
        try {
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[]{trustManager}, new SecureRandom());
            SSLSocketFactory socketFactory = sslContext.getSocketFactory();
            builder.sslSocketFactory(socketFactory, trustManager);
            // Widened on purpose: the shared-pool probe requests an http-only
            // mirror name over TLS and receives a sibling mirror certificate.
            // Strict hostname matching here would break that route.
            builder.hostnameVerifier((hostname, session) -> {
                if (!trustManager.isMirrorHost(hostname)) {
                    return true;
                }
                try {
                    java.security.cert.Certificate[] certificates =
                            session.getPeerCertificates();
                    if (certificates.length == 0
                            || !(certificates[0] instanceof X509Certificate)) {
                        return false;
                    }
                    Collection<List<?>> names = ((X509Certificate) certificates[0])
                            .getSubjectAlternativeNames();
                    if (names == null) {
                        return false;
                    }
                    for (List<?> entry : names) {
                        if (entry != null && entry.size() > 1
                                && entry.get(0) instanceof Integer
                                && (Integer) entry.get(0) == 2) {
                            String name = String.valueOf(entry.get(1)).toLowerCase(Locale.US);
                            for (String allowed : ProbeConfig.get().certSanWhitelist()) {
                                if (name.contains(allowed.toLowerCase(Locale.US))) {
                                    return true;
                                }
                            }
                        }
                    }
                    return false;
                } catch (Exception ignored) {
                    return false;
                }
            });
        } catch (NoSuchAlgorithmException | KeyManagementException exception) {
            // Keep the platform defaults if the whitelist manager cannot be installed.
            Log.w("RutorushkaNetwork", "Mirror TLS trust unavailable", exception);
        }
    }

    private static Proxy proxyFor(NetworkSettings.Config config) {
        if (config.mode == NetworkSettings.NetworkMode.OFF
                || config.mode == NetworkSettings.NetworkMode.DIRECT) {
            return Proxy.NO_PROXY;
        }
        return new Proxy(config.mode == NetworkSettings.NetworkMode.HTTP
                        ? Proxy.Type.HTTP : Proxy.Type.SOCKS,
                InetSocketAddress.createUnresolved(config.proxyHost.trim(), config.proxyPort));
    }

    /** Pinned addresses go first; the normal resolver still supplies fallbacks. */
    static Dns withPins(Dns delegate, Map<String, List<InetAddress>> pins) {
        return hostname -> {
            List<InetAddress> pinned = pins.get(hostname.toLowerCase(Locale.US));
            if (pinned == null) {
                return delegate.lookup(hostname);
            }
            List<InetAddress> result = new ArrayList<InetAddress>(pinned);
            try {
                for (InetAddress address : delegate.lookup(hostname)) {
                    if (!result.contains(address)) {
                        result.add(address);
                    }
                }
            } catch (UnknownHostException ignored) {
                // The pinned address is still usable when the resolver is unavailable.
            }
            return result;
        };
    }

    /** Keeps pins and the configured DNS provider for every non-KVN host. */
    private Dns dnsWithKvn(NetworkSettings.Config config, boolean usePins,
                           boolean kvnEnabled, TargetIps targets) {
        Dns delegate = dnsFor(config);
        Set<String> hosts = kvnEnabled ? kvnHosts(appContext) : null;
        if (kvnEnabled) {
            delegate = new DohDns(targets, hosts, delegate, appContext);
        }
        delegate = KnownIps.wrap(delegate, appContext,
                kvnEnabled ? targets : null, hosts);
        return withPins(delegate, usePins
                ? pinnedAddresses : Collections.<String, List<InetAddress>>emptyMap());
    }

    /** Only HTTPS mirrors need the KVN path; cleartext mirrors are left alone. */
    private static Set<String> kvnHosts(Context context) {
        Set<String> hosts = new HashSet<String>();
        String defaultHost = hostOf(Constants.DEFAULT_BASE_URL);
        if (defaultHost != null && !defaultHost.isEmpty()) {
            hosts.add(defaultHost.toLowerCase(Locale.US));
        }
        for (String base : NetworkSettings.directBases(context)) {
            if (!base.regionMatches(true, 0, "https://", 0, 8)) {
                continue;
            }
            String host = hostOf(base);
            if (host != null && !host.isEmpty()) {
                hosts.add(host.toLowerCase(Locale.US));
            }
        }
        return hosts;
    }

    private static Dns dnsFor(NetworkSettings.Config config) {
        switch (config.dnsProvider) {
            case IPV4_FIRST:
                return hostname -> ipv4First(Dns.SYSTEM.lookup(hostname));
            case YANDEX:
                return new CustomDns("77.88.8.8", "77.88.8.1");
            case CLOUDFLARE:
                return new CustomDns("1.1.1.1", "1.0.0.1");
            case GOOGLE:
                return new CustomDns("8.8.8.8", "8.8.4.4");
            case QUAD9:
                return new CustomDns("9.9.9.9", "149.112.112.112");
            case CUSTOM:
                if (NetworkSettings.validate(config) == null) {
                    return new CustomDns(config.customDnsPrimary,
                            config.customDnsSecondary.trim());
                }
                return Dns.SYSTEM;
            case SYSTEM:
            default:
                return Dns.SYSTEM;
        }
    }

    private static void installTrustAllTls(OkHttpClient.Builder builder) {
        X509TrustManager trustManager = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        try {
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[]{trustManager}, new SecureRandom());
            SSLSocketFactory socketFactory = sslContext.getSocketFactory();
            builder.sslSocketFactory(socketFactory, trustManager)
                    .hostnameVerifier((hostname, session) -> true);
        } catch (NoSuchAlgorithmException | KeyManagementException exception) {
            throw new IllegalStateException("Unable to configure requested TLS mode", exception);
        }
    }

    private static NetworkSettings.Config validConfig(NetworkSettings.Config config) {
        return NetworkSettings.validate(config) == null ? config : NetworkSettings.defaults();
    }

    private static boolean hasProxyCredentials(NetworkSettings.Config config) {
        return !config.proxyUsername.isEmpty() || !config.proxyPassword.isEmpty();
    }

    private static void updateSocksAuthentication(NetworkSettings.Config config) {
        synchronized (SOCKS_AUTH_LOCK) {
            boolean credentialsPresent = config.mode == NetworkSettings.NetworkMode.SOCKS
                    && hasProxyCredentials(config);
            if (credentialsPresent) {
                installedSocksAuthenticator = new SocksAuthenticator(config);
                try {
                    Authenticator.setDefault(installedSocksAuthenticator);
                    System.setProperty("socksProxyUser", config.proxyUsername);
                    System.setProperty("socksProxyPassword", config.proxyPassword);
                    ownsSocksProperties = true;
                } catch (SecurityException ignored) {
                    // SOCKS authentication is best effort on restricted runtimes.
                }
            } else {
                if (installedSocksAuthenticator != null) {
                    try {
                        // Android does not expose Authenticator.getDefault(); clear our
                        // process-local authenticator when SOCKS credentials are disabled.
                        Authenticator.setDefault(null);
                    } catch (SecurityException ignored) {
                        // Keep the process stable if a security manager blocks restoration.
                    }
                    installedSocksAuthenticator = null;
                }
                if (ownsSocksProperties) {
                    System.clearProperty("socksProxyUser");
                    System.clearProperty("socksProxyPassword");
                    ownsSocksProperties = false;
                }
            }
        }
    }

    private static final class SocksAuthenticator extends Authenticator {
        private final String proxyHost;
        private final int proxyPort;
        private final String username;
        private final char[] password;

        private SocksAuthenticator(NetworkSettings.Config config) {
            proxyHost = config.proxyHost.trim().toLowerCase(Locale.US);
            proxyPort = config.proxyPort;
            username = config.proxyUsername;
            password = config.proxyPassword.toCharArray();
        }

        @Override
        protected PasswordAuthentication getPasswordAuthentication() {
            String requestingHost = getRequestingHost();
            if (!"socks".equalsIgnoreCase(getRequestingProtocol())
                    || getRequestingPort() != proxyPort
                    || requestingHost == null
                    || !proxyHost.equals(requestingHost.toLowerCase(Locale.US))) {
                return null;
            }
            return new PasswordAuthentication(username, password.clone());
        }
    }

    private static final class CustomDns implements Dns {
        private final String primary;
        private final String secondary;

        private CustomDns(String primary, String secondary) {
            this.primary = primary;
            this.secondary = secondary;
        }

        @Override
        public List<InetAddress> lookup(String hostname) throws UnknownHostException {
            List<InetAddress> addresses = lookupDirect(hostname, primary, secondary);
            if (addresses.isEmpty()) {
                addresses = ipv4First(Dns.SYSTEM.lookup(hostname));
            }
            if (addresses.isEmpty()) {
                throw new UnknownHostException("No addresses for " + hostname);
            }
            return addresses;
        }

        private static List<InetAddress> lookupDirect(String hostname, String primary,
                                                      String secondary) {
            String absoluteName = hostname.endsWith(".") ? hostname : hostname + ".";
            long deadline = System.nanoTime() + DNS_TIMEOUT_NANOS;
            ExecutorService executor = Executors.newFixedThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "rutor-direct-dns");
                thread.setDaemon(true);
                return thread;
            });
            try {
                List<InetAddress> addresses = queryServer(executor, absoluteName,
                        primary, deadline);
                if (addresses.isEmpty() && !secondary.isEmpty()
                        && remainingNanos(deadline) > 0) {
                    addresses = queryServer(executor, absoluteName, secondary, deadline);
                }
                return mergeIpv4Ipv6(addresses);
            } finally {
                executor.shutdownNow();
            }
        }

        private static List<InetAddress> queryServer(ExecutorService executor,
                                                     String hostname, String server,
                                                     long deadline) {
            Future<List<InetAddress>> ipv4 = executor.submit(
                    query(hostname, server, Type.A));
            Future<List<InetAddress>> ipv6 = executor.submit(
                    query(hostname, server, Type.AAAA));
            List<InetAddress> result = new ArrayList<InetAddress>();
            result.addAll(await(ipv4, deadline));
            result.addAll(await(ipv6, deadline));
            return result;
        }

        private static Callable<List<InetAddress>> query(String hostname, String server,
                                                         int type) {
            return () -> {
                SimpleResolver resolver = new SimpleResolver(server);
                resolver.setTimeout(5);
                Lookup lookup = new Lookup(hostname, type);
                lookup.setResolver(resolver);
                Record[] records = lookup.run();
                if (records == null) {
                    return Collections.emptyList();
                }
                List<InetAddress> result = new ArrayList<InetAddress>();
                for (Record record : records) {
                    if (record instanceof ARecord) {
                        result.add(((ARecord) record).getAddress());
                    } else if (record instanceof AAAARecord) {
                        result.add(((AAAARecord) record).getAddress());
                    }
                }
                return result;
            };
        }

        private static List<InetAddress> await(Future<List<InetAddress>> future,
                                               long deadline) {
            long remaining = remainingNanos(deadline);
            if (remaining <= 0) {
                future.cancel(true);
                return Collections.emptyList();
            }
            try {
                return future.get(remaining, TimeUnit.NANOSECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                return Collections.emptyList();
            } catch (Exception exception) {
                future.cancel(true);
                return Collections.emptyList();
            }
        }
    }

    private static long remainingNanos(long deadline) {
        return deadline - System.nanoTime();
    }

    static List<InetAddress> ipv4First(List<InetAddress> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyList();
        }
        List<InetAddress> ipv4 = new ArrayList<InetAddress>();
        List<InetAddress> ipv6 = new ArrayList<InetAddress>();
        for (InetAddress address : source) {
            if (address instanceof Inet4Address) {
                ipv4.add(address);
            } else {
                ipv6.add(address);
            }
        }
        ipv4.addAll(ipv6);
        return ipv4;
    }

    static List<InetAddress> mergeIpv4Ipv6(List<InetAddress> source) {
        Map<String, InetAddress> unique = new LinkedHashMap<String, InetAddress>();
        for (InetAddress address : source) {
            unique.put(address.getHostAddress(), address);
        }
        return ipv4First(new ArrayList<InetAddress>(unique.values()));
    }

    private static void retireClient(OkHttpClient client) {
        RETIRE_EXECUTOR.schedule(() -> {
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        }, RETIRE_DELAY_SECONDS, TimeUnit.SECONDS);
    }

}
