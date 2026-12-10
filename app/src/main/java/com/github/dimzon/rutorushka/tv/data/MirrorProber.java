package com.github.dimzon.rutorushka.tv.data;

import android.util.Log;

import com.github.dimzon.rutorushka.tv.kvn.DohResolver;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Automatic mirror discovery: tries the direct TLS path, then the KVN fallback,
 * then plain HTTP as a last resort. All knobs live in ProbeConfig on the
 * classpath. The winning pair is cached; the optional diagnostic listener
 * receives the SNI/IP probe journal used by the settings diagnostics screen.
 *
 * <p>Two things here are intentional and must not be "simplified":</p>
 * <ul>
 *   <li>The address pool is shared by every SNI and every HTTP host. An
 *   http-only mirror such as 6tor.org is still probed over TLS against a
 *   sibling mirror's address. The network sees the http-only name in the SNI
 *   while the shared server answers with a rutor certificate, which
 *   MirrorTrustManager accepts. This is what gets through networks that filter
 *   TLS by SNI.</li>
 *   <li>The stages run in parallel and the winner is picked by stage order,
 *   so the HTTP fallback is always in flight even when every TLS handshake
 *   hangs until its timeout.</li>
 * </ul>
 */
public final class MirrorProber {

    private static final String TAG = "RutorMirrors";
    private static final String PROBE_PATH = "/browse/0/1/0/2";

    private final NetworkClient client;
    private final ProbeConfig config;
    private final ExecutorService executor;
    private final NetworkClient.DiagnosticListener listener;

    public MirrorProber(NetworkClient client) {
        this(client, null);
    }

    public MirrorProber(NetworkClient client, NetworkClient.DiagnosticListener listener) {
        this.client = client;
        this.config = ProbeConfig.get();
        this.listener = listener;
        this.executor = Executors.newFixedThreadPool(Math.max(2, config.parallel()),
                runnable -> {
                    Thread thread = new Thread(runnable, "rutor-mirror-probe");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    private void log(String message) {
        if (listener != null) {
            listener.onDiagnosticLog(message);
        }
    }

    /** Result of one successful probe. */
    public static final class Choice {
        public final String baseUrl;
        public final InetAddress address;
        public final String stage;
        public final String host;

        Choice(String baseUrl, InetAddress address, String stage, String host) {
            this.baseUrl = baseUrl;
            this.address = address;
            this.stage = stage;
            this.host = host;
        }

        @Override
        public String toString() {
            return stage + " " + baseUrl
                    + (address == null ? "" : " [" + addressText(address) + "]");
        }
    }

    /**
     * Returns the first working mirror, or null when all stages failed. The
     * caller must run this off the UI thread.
     *
     * All stages are probed in parallel over the same address pool. The winner
     * is chosen by stage order: a direct TLS success wins over KVN, and KVN
     * wins over plain HTTP. A higher-priority stage is only considered
     * exhausted once every one of its probes has completed without success,
     * so the HTTP fallback is always in flight from the start.
     */
    public Choice probe() {
        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(config.totalDeadlineMs());
        List<InetAddress> ips = buildIpPool();
        log("mirror address pool: " + ips.size() + " " + addressList(ips));
        log("strategy priority: " + config.order() + ", deadline "
                + config.totalDeadlineMs() + " ms, probe timeout "
                + config.probeTimeoutMs() + " ms");
        if (ips.isEmpty()) {
            log("mirror address pool is empty");
            return null;
        }
        List<Stage> stages = new ArrayList<Stage>();
        for (String name : config.order()) {
            Stage stage = new Stage(name);
            List<Callable<Choice>> stageProbes = probesFor(name, ips, stage);
            if (!stageProbes.isEmpty()) {
                stage.probes = stageProbes;
                stage.pending = stageProbes.size();
                stages.add(stage);
                log("stage " + name + ": " + stageProbes.size() + " probes");
            }
        }
        if (stages.isEmpty()) {
            log("no mirror probes configured");
            return null;
        }
        try {
            ExecutorCompletionService<StageChoice> completion =
                    new ExecutorCompletionService<StageChoice>(executor);
            int submitted = 0;
            int longest = 0;
            for (Stage stage : stages) {
                submitted += stage.probes.size();
                longest = Math.max(longest, stage.probes.size());
            }
            // Interleave the stages so every stage is in flight from the start.
            for (int index = 0; index < longest; index++) {
                for (Stage stage : stages) {
                    if (index < stage.probes.size()) {
                        completion.submit(new StageProbe(stage, stage.probes.get(index)));
                    }
                }
            }
            int completed = 0;
            while (completed < submitted) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    log("mirror probe deadline reached");
                    break;
                }
                try {
                    Future<StageChoice> future =
                            completion.poll(remaining, TimeUnit.NANOSECONDS);
                    if (future == null) {
                        log("mirror probe deadline reached");
                        break;
                    }
                    completed++;
                    StageChoice result = future.get();
                    if (result != null) {
                        result.stage.pending--;
                        if (result.choice != null && result.stage.choice == null) {
                            result.stage.choice = result.choice;
                        }
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception exception) {
                    Log.w(TAG, "Probe task failed: " + exception);
                    log("probe task failed: " + exception.getClass().getSimpleName()
                            + (exception.getMessage() == null ? "" : ": " + exception.getMessage()));
                }
                Choice selected = selectByPriority(stages);
                if (selected != null) {
                    Log.i(TAG, "Selected " + selected);
                    log("selected " + selected.stage + ": " + selected.baseUrl
                            + (selected.address == null ? ""
                            : " [" + addressText(selected.address) + "]"));
                    logStageSummary(stages);
                    return selected;
                }
            }
        } finally {
            executor.shutdownNow();
            if (listener != null) {
                try {
                    // Interrupted probes usually finish within a few hundred milliseconds;
                    // waiting briefly lets the diagnostics journal record their final outcomes.
                    executor.awaitTermination(1, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        Choice fallback = firstCompletedChoice(stages);
        if (fallback != null) {
            Log.i(TAG, "Selected " + fallback);
            log("selected after deadline " + fallback.stage + ": " + fallback.baseUrl
                    + (fallback.address == null ? ""
                    : " [" + addressText(fallback.address) + "]"));
        } else {
            log("no working strategy found");
        }
        logStageSummary(stages);
        return fallback;
    }

    /** Explains every strategy: winner, exhausted failure reasons, or abandoned probes. */
    private void logStageSummary(List<Stage> stages) {
        log("strategy summary:");
        for (Stage stage : stages) {
            if (stage.choice != null) {
                log("  " + stage.name + ": OK " + stage.choice.baseUrl
                        + (stage.choice.address == null ? ""
                        : " [" + addressText(stage.choice.address) + "]")
                        + "; " + stage.completed() + "/" + stage.probes.size()
                        + " probes completed; failures: " + stage.failureSummary());
                continue;
            }
            if (stage.pending > 0) {
                log("  " + stage.name + ": INCOMPLETE (" + stage.completed() + "/"
                        + stage.probes.size() + " completed, " + stage.pending
                        + " abandoned); failures: " + stage.failureSummary());
            } else {
                log("  " + stage.name + ": FAIL (" + stage.completed() + "/"
                        + stage.probes.size() + " completed); failures: "
                        + stage.failureSummary());
            }
        }
    }

    /** Builds the probes of one stage over the whole shared address pool. */
    private List<Callable<Choice>> probesFor(String stageName, List<InetAddress> ips,
                                             Stage stage) {
        List<Callable<Choice>> result = new ArrayList<Callable<Choice>>();
        if ("plain_http".equals(stageName)) {
            for (String host : config.httpHosts()) {
                for (InetAddress ip : ips) {
                    result.add(new HttpProbe(host, ip, stage));
                }
            }
        } else if ("direct_tls".equals(stageName) || "kvn_tls".equals(stageName)) {
            boolean kvn = "kvn_tls".equals(stageName);
            // Keep http-only mirrors in this list and keep using the shared
            // pool: https://6tor.org sent to a rutor.info address changes the
            // SNI while the response still carries a rutor certificate. That
            // mismatch is the whole point; do not probe each SNI only against
            // its own resolved addresses.
            for (String sni : config.sni()) {
                for (InetAddress ip : ips) {
                    result.add(new TlsProbe(sni, ip, kvn, stage));
                }
            }
        }
        return result;
    }

    /** Highest-priority success, or null while a higher-priority stage may still win. */
    private static Choice selectByPriority(List<Stage> stages) {
        for (Stage stage : stages) {
            if (stage.choice != null) {
                return stage.choice;
            }
            if (stage.pending > 0) {
                return null;
            }
        }
        return null;
    }

    /** Deadline fallback: the best already-known success, pending probes are cut off. */
    private static Choice firstCompletedChoice(List<Stage> stages) {
        for (Stage stage : stages) {
            if (stage.choice != null) {
                return stage.choice;
            }
        }
        return null;
    }

    /** One stage and its outstanding probes. */
    private static final class Stage {
        private final String name;
        private List<Callable<Choice>> probes;
        private int pending;
        private Choice choice;
        private int successes;
        private final Map<String, Integer> failures = new LinkedHashMap<String, Integer>();

        Stage(String name) {
            this.name = name;
        }

        synchronized void recordSuccess() {
            successes++;
        }

        synchronized void recordFailure(String reason) {
            Integer count = failures.get(reason);
            failures.put(reason, count == null ? 1 : count + 1);
        }

        synchronized int completed() {
            int failed = 0;
            for (int count : failures.values()) {
                failed += count;
            }
            return successes + failed;
        }

        synchronized String failureSummary() {
            if (failures.isEmpty()) {
                return "none";
            }
            StringBuilder result = new StringBuilder();
            for (Map.Entry<String, Integer> entry : failures.entrySet()) {
                if (result.length() > 0) {
                    result.append(", ");
                }
                result.append(entry.getKey()).append('=').append(entry.getValue());
            }
            return result.toString();
        }
    }

    private static final class StageChoice {
        private final Stage stage;
        private final Choice choice;

        StageChoice(Stage stage, Choice choice) {
            this.stage = stage;
            this.choice = choice;
        }
    }

    private static final class StageProbe implements Callable<StageChoice> {
        private final Stage stage;
        private final Callable<Choice> delegate;

        StageProbe(Stage stage, Callable<Choice> delegate) {
            this.stage = stage;
            this.delegate = delegate;
        }

        @Override
        public StageChoice call() {
            try {
                return new StageChoice(stage, delegate.call());
            } catch (Exception exception) {
                Log.w(TAG, "Probe task failed: " + exception);
                stage.recordFailure("probe crash: "
                        + exception.getClass().getSimpleName());
                return new StageChoice(stage, null);
            }
        }
    }

    /**
     * One shared pool on purpose: every SNI and every HTTP host is tried
     * against every address, including addresses resolved for sibling mirrors.
     * A per-host split looks cleaner but silently disables the cross-name TLS
     * probe described in the class comment.
     */
    private List<InetAddress> buildIpPool() {
        Set<InetAddress> unique = new LinkedHashSet<InetAddress>();
        if (config.useJsonIps()) {
            List<InetAddress> known = new ArrayList<InetAddress>(KnownIps.mirrorAddresses());
            unique.addAll(known);
            log("pool json: " + known.size() + " " + addressList(known));
        }
        if (config.useDnsIps()) {
            for (String sni : config.sni()) {
                addResolved(unique, sni);
            }
        }
        if (config.useDohIps()) {
            DohResolver resolver = new DohResolver(client.appContext());
            for (String sni : config.sni()) {
                try {
                    List<InetAddress> resolved = resolver.resolve(sni);
                    unique.addAll(resolved);
                    log("pool doh " + sni + " -> " + addressList(resolved));
                } catch (Exception exception) {
                    log("pool doh " + sni + " -> failed: "
                            + exception.getClass().getSimpleName());
                }
            }
        }
        List<InetAddress> ipv4 = new ArrayList<InetAddress>();
        List<InetAddress> other = new ArrayList<InetAddress>();
        for (InetAddress address : unique) {
            (address instanceof Inet4Address ? ipv4 : other).add(address);
        }
        ipv4.addAll(other);
        return Collections.unmodifiableList(ipv4);
    }

    private void addResolved(Set<InetAddress> pool, String host) {
        try {
            List<InetAddress> resolved = client.resolveHost(host);
            pool.addAll(resolved);
            log("pool dns " + host + " -> " + addressList(resolved));
        } catch (UnknownHostException exception) {
            // The static and DoH lists may still know this host.
            log("pool dns " + host + " -> failed: "
                    + exception.getClass().getSimpleName());
        }
    }

    private boolean isCatalog(Response response) throws IOException {
        if (!response.isSuccessful()) {
            return false;
        }
        ResponseBody body = response.body();
        if (body == null) {
            return false;
        }
        Document document = Jsoup.parse(body.byteStream(), null,
                response.request().url().toString());
        if (RutorParser.isRutorCatalogDocument(document)) {
            return true;
        }
        // Markers are configured as markup (for example "<title>"), which never
        // appears in document.text(); check the serialized document instead.
        String content = document.outerHtml().toLowerCase();
        for (String marker : config.markers()) {
            if (!content.contains(marker.toLowerCase())) {
                return false;
            }
        }
        return true;
    }

    private final class TlsProbe implements Callable<Choice> {
        private final String sni;
        private final InetAddress address;
        private final boolean kvn;
        private final Stage stage;

        TlsProbe(String sni, InetAddress address, boolean kvn, Stage stage) {
            this.sni = sni;
            this.address = address;
            this.kvn = kvn;
            this.stage = stage;
        }

        @Override
        public Choice call() {
            String url = "https://" + sni + PROBE_PATH;
            try {
                Request request = new Request.Builder().url(url).get().build();
                Call call = kvn
                        ? RutorRequestFactory.kvnOnly().newCall(
                                request, config.probeTimeoutMs(), sni, address)
                        : RutorRequestFactory.get().newCall(
                                request, config.probeTimeoutMs(), sni, address);
                try (Response response = call.execute()) {
                    if (isCatalog(response)) {
                        stage.recordSuccess();
                        log("OK " + url + " [" + addressText(address) + "] "
                                + (kvn ? "kvn_tls" : "direct_tls"));
                        return new Choice("https://" + sni, address,
                                kvn ? "kvn_tls" : "direct_tls", sni);
                    }
                    String reason = "HTTP " + response.code() + " without catalog";
                    stage.recordFailure(reason);
                    log("rejected " + url + " [" + addressText(address) + "] " + reason);
                }
            } catch (Exception exception) {
                Log.d(TAG, "TLS probe failed " + sni + " [" + address + "]: " + exception);
                String reason = failureReason(exception);
                stage.recordFailure(reason);
                log("FAIL " + url + " [" + addressText(address) + "] " + reason + ": "
                        + (exception.getMessage() == null
                                ? exception.getClass().getSimpleName() : exception.getMessage()));
            }
            return null;
        }
    }

    private final class HttpProbe implements Callable<Choice> {
        private final String host;
        private final InetAddress address;
        private final Stage stage;

        HttpProbe(String host, InetAddress address, Stage stage) {
            this.host = host;
            this.address = address;
            this.stage = stage;
        }

        @Override
        public Choice call() {
            String url = "http://" + host + PROBE_PATH;
            try {
                Request request = new Request.Builder().url(url).get().build();
                Call call = RutorRequestFactory.get().newCall(
                        request, config.probeTimeoutMs(), host, address);
                try (Response response = call.execute()) {
                    if (isCatalog(response)) {
                        stage.recordSuccess();
                        log("OK " + url + " [" + addressText(address) + "] plain_http");
                        return new Choice("http://" + host, address, "plain_http", host);
                    }
                    String reason = "HTTP " + response.code() + " without catalog";
                    stage.recordFailure(reason);
                    log("rejected " + url + " [" + addressText(address) + "] " + reason);
                }
            } catch (Exception exception) {
                Log.d(TAG, "HTTP probe failed " + host + " [" + address + "]: " + exception);
                String reason = failureReason(exception);
                stage.recordFailure(reason);
                log("FAIL " + url + " [" + addressText(address) + "] " + reason + ": "
                        + (exception.getMessage() == null
                                ? exception.getClass().getSimpleName() : exception.getMessage()));
            }
            return null;
        }
    }

    private static String addressText(InetAddress address) {
        return address == null ? "" : address.getHostAddress();
    }

    private static String addressList(List<InetAddress> addresses) {
        StringBuilder result = new StringBuilder();
        for (InetAddress address : addresses) {
            if (result.length() > 0) {
                result.append(',');
            }
            result.append(addressText(address));
        }
        return result.toString();
    }

    /** Short strategy-independent reason used in the per-stage summary. */
    private static String failureReason(Exception exception) {        if (exception instanceof java.net.SocketTimeoutException) {
            return "timeout";
        }
        if (exception instanceof javax.net.ssl.SSLException) {
            return "TLS " + exception.getClass().getSimpleName();
        }
        if (exception instanceof java.net.UnknownHostException) {
            return "DNS " + exception.getClass().getSimpleName();
        }
        if (exception instanceof java.net.ConnectException) {
            return "connect " + exception.getClass().getSimpleName();
        }
        return exception.getClass().getSimpleName();
    }
}
