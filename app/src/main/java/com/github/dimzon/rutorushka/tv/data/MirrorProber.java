package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;
import android.util.Log;

import com.github.dimzon.rutorushka.tv.kvn.DohResolver;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.SocketException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.Call;
import okhttp3.Dns;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Streams addresses from discovery into the mirror probes for one network configuration. */
public final class MirrorProber {
    private static final String TAG = "RutorMirrors";
    private static final String PROBE_PATH = "/browse/0/1/0/2";
    private static final int RESOLVER_THREADS = 4;

    static final String DIRECT_TLS = "direct_tls";
    static final String KVN_TLS = "kvn_tls";
    static final String PLAIN_HTTP = "plain_http";

    private final NetworkClient.MirrorNetwork network;
    private final Context context;
    private final ProbeConfig config = ProbeConfig.get();
    private final NetworkClient.DiagnosticListener listener;

    public MirrorProber(NetworkClient client) {
        this(client, null);
    }

    public MirrorProber(NetworkClient client, NetworkClient.DiagnosticListener listener) {
        this(client.mirrorNetwork(), client.appContext(), listener);
    }

    MirrorProber(NetworkClient.MirrorNetwork network, Context context,
                 NetworkClient.DiagnosticListener listener) {
        this.network = network;
        this.context = context;
        this.listener = listener;
    }

    /** The protocol, hostname and address that returned a catalog. */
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
        public boolean equals(Object other) {
            if (!(other instanceof Choice)) {
                return false;
            }
            Choice choice = (Choice) other;
            return baseUrl.equals(choice.baseUrl) && stage.equals(choice.stage)
                    && host.equals(choice.host) && Objects.equals(address, choice.address);
        }

        @Override
        public int hashCode() {
            return Objects.hash(baseUrl, stage, host, address);
        }

        @Override
        public String toString() {
            return stage + " " + baseUrl + " [" + address.getHostAddress() + "]";
        }
    }

    public Choice probe() {
        return probe(Collections.emptySet());
    }

    Choice probe(Set<Choice> excluded) {
        List<InetAddress> seed = config.useJsonIps()
                ? KnownIps.mirrorAddresses() : Collections.emptyList();
        return new Run(config, config.totalDeadlineMs(), seed, addressSources(),
                this::newProbeCall, excluded, listener).probe();
    }

    private Call newProbeCall(Choice choice, int timeoutMs, Runnable onStart) {
        Request request = new Request.Builder().url(choice.baseUrl + PROBE_PATH).get().build();
        return NetworkClient.newMirrorCall(network.client, context, request, timeoutMs,
                choice.address, KVN_TLS.equals(choice.stage), onStart);
    }

    private List<AddressSource> addressSources() {
        Set<String> hosts = new LinkedHashSet<>(config.sni());
        hosts.addAll(config.httpHosts());
        Dns dns = config.useDnsIps() ? network.discoveryDns() : null;
        DohResolver doh = config.useDohIps() ? new DohResolver(context) : null;
        List<AddressSource> sources = new ArrayList<>();
        // Interleave the sources so DNS and DoH each get a slot in the first wave.
        for (String host : hosts) {
            if (dns != null) {
                sources.add(new AddressSource("dns " + host, calls -> dns.lookup(host)));
            }
            if (doh != null) {
                for (String server : DohResolver.servers()) {
                    sources.add(new AddressSource("doh " + host + " via " + server, calls -> {
                        Call call = doh.newQuery(server, host);
                        call.timeout().timeout(config.probeTimeoutMs(), TimeUnit.MILLISECONDS);
                        return calls.resolveDoh(call);
                    }));
                }
            }
        }
        return sources;
    }

    interface ProbeCalls {
        Call newCall(Choice choice, int timeoutMs, Runnable onStart);
    }

    interface Lookup {
        List<InetAddress> resolve(ActiveCalls calls) throws IOException;
    }

    static final class AddressSource {
        final String label;
        final Lookup lookup;

        AddressSource(String label, Lookup lookup) {
            this.label = label;
            this.lookup = lookup;
        }
    }

    /** Tracks calls until the response body has been consumed. */
    static final class ActiveCalls {
        private final Set<Call> calls = new HashSet<>();
        private boolean closed;

        synchronized boolean register(Call call) {
            if (closed) {
                call.cancel();
                return false;
            }
            calls.add(call);
            return true;
        }

        synchronized void remove(Call call) {
            calls.remove(call);
        }

        List<InetAddress> resolveDoh(Call call) throws IOException {
            if (!register(call)) {
                return Collections.emptyList();
            }
            try (Response response = call.execute()) {
                return DohResolver.readAnswer(response);
            } finally {
                remove(call);
            }
        }

        void cancel() {
            List<Call> active;
            synchronized (this) {
                closed = true;
                active = new ArrayList<>(calls);
                calls.clear();
            }
            for (Call call : active) {
                call.cancel();
            }
        }
    }

    /** The caller owns the queues, counters and journal. Workers post one event per outcome. */
    static final class Run {
        private final ProbeConfig config;
        private final int deadlineMs;
        private final List<InetAddress> seed;
        private final List<AddressSource> sources;
        private final ProbeCalls probeCalls;
        private final Set<Choice> excluded;
        private final NetworkClient.DiagnosticListener listener;
        private final ExecutorService probes;
        private final ExecutorService resolvers;
        private final ActiveCalls calls = new ActiveCalls();
        private final BlockingQueue<Runnable> events = new LinkedBlockingQueue<>();
        private final Set<InetAddress> addresses = new LinkedHashSet<>();
        private final List<Stage> stages = new ArrayList<>();
        private final CountDownLatch firstProbe = new CountDownLatch(1);
        private final Stage direct;
        private final Stage kvn;
        private final long deadline;
        private boolean closed;
        private int discovering;
        private int running;
        private int nextStage;

        Run(ProbeConfig config, int deadlineMs, List<InetAddress> seed,
            List<AddressSource> sources, ProbeCalls probeCalls, Set<Choice> excluded,
            NetworkClient.DiagnosticListener listener) {
            this.config = config;
            this.deadlineMs = deadlineMs;
            this.seed = seed;
            this.sources = sources;
            this.probeCalls = probeCalls;
            this.excluded = new HashSet<>(excluded);
            this.listener = listener;
            this.probes = pool(config.parallel(), "rutor-mirror-probe");
            this.resolvers = pool(Math.max(1, Math.min(RESOLVER_THREADS, sources.size())),
                    "rutor-mirror-dns");
            this.discovering = sources.size();
            Stage directStage = null;
            Stage kvnStage = null;
            for (String name : config.order()) {
                switch (name) {
                    case DIRECT_TLS:
                        directStage = new Stage(name, config.sni());
                        stages.add(directStage);
                        break;
                    case KVN_TLS:
                        kvnStage = new Stage(name, config.sni());
                        stages.add(kvnStage);
                        break;
                    case PLAIN_HTTP:
                        stages.add(new Stage(name, config.httpHosts()));
                        break;
                    default:
                        break;
                }
            }
            this.direct = directStage;
            this.kvn = kvnStage;
            this.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs);
        }

        Choice probe() {
            Choice winner = null;
            try {
                log("strategy priority: " + config.order() + ", deadline " + deadlineMs
                        + " ms, probe timeout " + config.probeTimeoutMs() + " ms");
                log("pool json: " + seed.size() + " " + addressList(seed));
                publish(seed);
                fillProbeSlots();
                if (running == 0) {
                    firstProbe.countDown();
                }
                for (AddressSource source : sources) {
                    resolvers.execute(() -> resolve(source));
                }
                winner = awaitWinner();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                log("mirror probe interrupted");
            } finally {
                synchronized (this) {
                    closed = true;
                }
                calls.cancel();
                probes.shutdownNow();
                resolvers.shutdownNow();
            }
            if (winner == null) {
                // Include outcomes already posted within the deadline even if dispatch fell behind.
                Runnable event;
                while ((event = events.poll()) != null) {
                    event.run();
                }
                winner = bestSuccess();
            }
            if (winner == null) {
                log("no working strategy found");
            } else {
                Log.i(TAG, "Selected " + winner);
                log("selected: " + winner);
            }
            log("mirror address pool: " + addresses.size() + " " + addressList(addresses));
            logStageSummary();
            return winner;
        }

        private Choice awaitWinner() throws InterruptedException {
            while (timeLeft() > 0) {
                boolean exhausted = true;
                for (Stage stage : stages) {
                    if (stage.winner != null) {
                        return stage.winner;
                    }
                    if (!inputClosed(stage) || stage.completed < stage.total) {
                        exhausted = false;
                        break;
                    }
                }
                if (exhausted) {
                    return null;
                }
                fillProbeSlots();
                long remaining = timeLeft();
                if (remaining <= 0) {
                    break;
                }
                Runnable event = events.poll(remaining, TimeUnit.NANOSECONDS);
                if (event == null) {
                    break;
                }
                event.run();
            }
            log("mirror probe deadline reached");
            return null;
        }

        private boolean inputClosed(Stage stage) {
            if (stage == kvn) {
                return direct == null || discovering == 0 && direct.completed == direct.total;
            }
            return discovering == 0;
        }

        private Choice bestSuccess() {
            for (Stage stage : stages) {
                if (stage.winner != null) {
                    return stage.winner;
                }
            }
            return null;
        }

        private void publish(List<InetAddress> found) {
            for (InetAddress address : found) {
                boolean first = addresses.add(address);
                for (Stage stage : stages) {
                    if (stage == kvn) {
                        continue;
                    }
                    for (ProbeQueue queue : stage.queues.values()) {
                        enqueue(stage, queue, address, first);
                    }
                }
            }
        }

        private void enqueue(Stage stage, ProbeQueue queue, InetAddress address, boolean first) {
            Choice choice = queue.choice(address);
            if (!excluded.contains(choice)) {
                queue.pending.add(choice);
                if (first) {
                    stage.total++;
                }
            }
        }

        private void fillProbeSlots() {
            while (running < config.parallel() && timeLeft() > 0) {
                boolean submitted = false;
                for (int index = 0; index < stages.size(); index++) {
                    Stage stage = stages.get(nextStage);
                    nextStage = (nextStage + 1) % stages.size();
                    if (stage.winner != null) {
                        continue;
                    }
                    Choice choice = stage.take();
                    if (choice != null) {
                        running++;
                        probes.execute(() -> check(stage, choice));
                        submitted = true;
                        break;
                    }
                }
                if (!submitted) {
                    return;
                }
            }
        }

        private void resolve(AddressSource source) {
            List<InetAddress> found;
            String description;
            try {
                firstProbe.await();
                if (timeLeft() <= 0) {
                    return;
                }
                found = source.lookup.resolve(calls);
                description = found.isEmpty() ? "no addresses" : addressList(found);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception exception) {
                found = Collections.emptyList();
                description = "failed: " + exception.getClass().getSimpleName();
            }
            List<InetAddress> result = found;
            String line = "pool " + source.label + " -> " + description;
            post(() -> {
                discovering--;
                log(line);
                publish(result);
            });
        }

        private void check(Stage stage, Choice choice) {
            Outcome outcome;
            try {
                long remaining = timeLeft();
                if (remaining <= 0) {
                    return;
                }
                int timeoutMs = (int) Math.min(config.probeTimeoutMs(),
                        Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                Call call = probeCalls.newCall(choice, timeoutMs, firstProbe::countDown);
                if (!calls.register(call)) {
                    return;
                }
                try {
                    outcome = execute(call, config.markers());
                } finally {
                    calls.remove(call);
                }
            } catch (RuntimeException exception) {
                outcome = Outcome.failure(exception, false);
            } finally {
                firstProbe.countDown();
            }
            Outcome result = outcome;
            post(() -> complete(stage, choice, result));
        }

        private void complete(Stage stage, Choice choice, Outcome outcome) {
            running--;
            stage.completed++;
            if (outcome.reason == null) {
                if (stage.winner == null) {
                    stage.winner = choice;
                }
                log("OK " + choice);
                return;
            }
            Integer count = stage.failures.get(outcome.reason);
            stage.failures.put(outcome.reason, count == null ? 1 : count + 1);
            log("FAIL " + choice + " " + outcome.reason + outcome.detail);
            if (stage == direct && kvn != null && outcome.retryTls) {
                enqueue(kvn, kvn.queues.get(choice.host), choice.address, true);
            }
        }

        private synchronized void post(Runnable event) {
            if (!closed && timeLeft() > 0) {
                events.add(event);
            }
        }

        private long timeLeft() {
            return deadline - System.nanoTime();
        }

        private void logStageSummary() {
            log("strategy summary:");
            for (Stage stage : stages) {
                int abandoned = stage.total - stage.completed;
                String state;
                if (stage.winner != null) {
                    state = "OK " + stage.winner.baseUrl + " ["
                            + stage.winner.address.getHostAddress() + "]";
                } else {
                    state = inputClosed(stage) && abandoned == 0 ? "FAIL" : "INCOMPLETE";
                }
                log("  " + stage.name + ": " + state + " (" + stage.completed + "/"
                        + stage.total + " completed, " + abandoned + " abandoned); failures: "
                        + (stage.failures.isEmpty() ? "none" : stage.failures));
            }
        }

        private void log(String message) {
            if (listener != null) {
                listener.onDiagnosticLog(message);
            }
        }
    }

    private static final class Stage {
        final String name;
        final Map<String, ProbeQueue> queues = new LinkedHashMap<>();
        final List<ProbeQueue> order = new ArrayList<>();
        final Map<String, Integer> failures = new LinkedHashMap<>();
        int total;
        int completed;
        int nextQueue;
        Choice winner;

        Stage(String name, List<String> hosts) {
            this.name = name;
            for (String host : hosts) {
                ProbeQueue queue = new ProbeQueue(name, host);
                queues.put(host, queue);
                order.add(queue);
            }
        }

        Choice take() {
            for (int index = 0; index < order.size(); index++) {
                ProbeQueue queue = order.get(nextQueue);
                nextQueue = (nextQueue + 1) % order.size();
                Choice choice = queue.take();
                if (choice != null) {
                    return choice;
                }
            }
            return null;
        }
    }

    private static final class ProbeQueue {
        final String stage;
        final String host;
        final String baseUrl;
        final ArrayDeque<Choice> pending = new ArrayDeque<>();
        final Set<InetAddress> taken = new HashSet<>();

        ProbeQueue(String stage, String host) {
            this.stage = stage;
            this.host = host;
            this.baseUrl = (PLAIN_HTTP.equals(stage) ? "http://" : "https://") + host;
        }

        Choice choice(InetAddress address) {
            return new Choice(baseUrl, address, stage, host);
        }

        Choice take() {
            Choice choice;
            while ((choice = pending.poll()) != null) {
                if (taken.add(choice.address)) {
                    return choice;
                }
            }
            return null;
        }
    }

    private static Outcome execute(Call call, List<String> markers) {
        Response response;
        try {
            response = call.execute();
        } catch (IOException exception) {
            return Outcome.failure(exception, retryTls(exception, call.isCanceled()));
        }
        try (Response result = response) {
            return isCatalog(result, markers) ? Outcome.SUCCESS
                    : new Outcome("HTTP " + result.code() + " without catalog", "", false);
        } catch (IOException exception) {
            return Outcome.failure(exception, false);
        }
    }

    private static boolean retryTls(IOException error, boolean canceled) {
        if (canceled && (!(error instanceof InterruptedIOException)
                || !"timeout".equalsIgnoreCase(error.getMessage()))) {
            return false;
        }
        boolean transportFailure = false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLPeerUnverifiedException || cause instanceof CertificateException
                    || cause instanceof CertPathValidatorException) {
                return false;
            }
            if (cause instanceof SocketException || cause instanceof InterruptedIOException
                    || cause instanceof EOFException || cause instanceof SSLException) {
                transportFailure = true;
            }
        }
        return transportFailure;
    }

    private static final class Outcome {
        static final Outcome SUCCESS = new Outcome(null, "", false);
        final String reason;
        final String detail;
        final boolean retryTls;

        Outcome(String reason, String detail, boolean retryTls) {
            this.reason = reason;
            this.detail = detail;
            this.retryTls = retryTls;
        }

        static Outcome failure(Exception error, boolean retryTls) {
            String reason = error.getClass().getSimpleName();
            return new Outcome(reason, error.getMessage() == null ? "" : ": " + error.getMessage(),
                    retryTls);
        }
    }

    private static boolean isCatalog(Response response, List<String> markers) throws IOException {
        ResponseBody body = response.body();
        if (!response.isSuccessful() || body == null) {
            return false;
        }
        Document document = Jsoup.parse(body.byteStream(), null, response.request().url().toString());
        if (RutorParser.isRutorCatalogDocument(document)) {
            return true;
        }
        String content = document.outerHtml().toLowerCase(Locale.ROOT);
        for (String marker : markers) {
            if (!content.contains(marker.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private static String addressList(Iterable<InetAddress> addresses) {
        StringBuilder result = new StringBuilder();
        for (InetAddress address : addresses) {
            if (result.length() > 0) {
                result.append(',');
            }
            result.append(address.getHostAddress());
        }
        return result.toString();
    }

    private static ExecutorService pool(int size, String name) {
        return Executors.newFixedThreadPool(size, runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        });
    }
}
