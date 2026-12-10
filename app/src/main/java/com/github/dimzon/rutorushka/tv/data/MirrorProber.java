package com.github.dimzon.rutorushka.tv.data;

import android.util.Log;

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

/**
 * Streams addresses from discovery into the mirror probes for one network configuration.
 *
 * <p>The engine is deliberately transport-agnostic: DNS sources, the HTTP transport, the
 * catalog validator, the clock, cancellation and progress are injected through {@link Env}.
 * Production code builds the environment in {@link ProbeEnvironment}; tests use fakes.
 */
public final class MirrorProber {
    private static final String TAG = "RutorMirrors";
    private static final String PROBE_PATH = "/browse/0/1/0/2";
    private static final int RESOLVER_THREADS = 4;

    public static final String DIRECT_TLS = "direct_tls";
    public static final String KVN_TLS = "kvn_tls";
    public static final String PLAIN_HTTP = "plain_http";

    /** Executes one probe request; the callback is invoked when the call actually starts. */
    public interface Transport {
        ProbeResponse execute(ProbeRequest request, Runnable onStart) throws IOException;
    }

    /** Supplies the static seed addresses (known_ips.json in production). */
    public interface SeedSource {
        List<InetAddress> seed();
    }

    /** Immutable set of collaborators for one probe run. */
    public static final class Env {
        public final ProbeConfig config;
        public final Transport transport;
        public final CatalogValidator validator;
        public final List<DnsSource> dnsSources;
        public final SeedSource seed;
        public final ProbeClock clock;
        public final CancelToken cancel;
        public final ProbeProgress progress;
        public final NetworkClient.DiagnosticListener listener;

        public Env(ProbeConfig config, Transport transport, CatalogValidator validator,
                   List<DnsSource> dnsSources, SeedSource seed, ProbeClock clock,
                   CancelToken cancel, ProbeProgress progress,
                   NetworkClient.DiagnosticListener listener) {
            this.config = config;
            this.transport = transport;
            this.validator = validator;
            this.dnsSources = dnsSources == null
                    ? Collections.<DnsSource>emptyList() : dnsSources;
            this.seed = seed == null
                    ? Collections::emptyList : seed;
            this.clock = clock == null ? System::nanoTime : clock;
            this.cancel = cancel == null ? CancelToken.NONE : cancel;
            this.progress = progress == null ? ProbeProgress.NONE : progress;
            this.listener = listener;
        }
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

    private final Env env;

    public MirrorProber(Env env) {
        this.env = env;
    }

    public Choice probe() {
        return probe(Collections.emptySet(), false);
    }

    public Choice probe(Set<Choice> excluded) {
        return probe(excluded, false);
    }

    /** Full sweep without a global deadline; only the per-request timeouts apply. */
    public Choice probeUnlimited(Set<Choice> excluded) {
        return probe(excluded, true);
    }

    Choice probe(Set<Choice> excluded, boolean unlimited) {
        int deadlineMs = unlimited ? 0 : env.config.totalDeadlineMs();
        return new Run(env, deadlineMs, excluded).probe();
    }

    /** Verifies one previously discovered route with a real catalog request. */
    public boolean verify(Choice choice, int timeoutMs) {
        if (choice == null || choice.address == null || choice.baseUrl == null) {
            return false;
        }
        ProbeRequest request = new ProbeRequest(choice.baseUrl + PROBE_PATH,
                choice.address, choice.stage, timeoutMs);
        try {
            ProbeResponse response = env.transport.execute(request, () -> {
            });
            return response != null && response.isSuccessful()
                    && env.validator.isCatalog(response.body, request.url);
        } catch (IOException exception) {
            Log.w(TAG, "Saved route verification failed: " + choice, exception);
            return false;
        } catch (RuntimeException exception) {
            Log.w(TAG, "Saved route validation failed: " + choice, exception);
            return false;
        }
    }

    /** The caller owns the queues, counters and journal. Workers post one event per outcome. */
    static final class Run {
        private final Env env;
        private final int deadlineMs;
        private final Set<Choice> excluded;
        private final ExecutorService probes;
        private final ExecutorService resolvers;
        private final BlockingQueue<Runnable> events = new LinkedBlockingQueue<>();
        private final Set<InetAddress> addresses = new LinkedHashSet<>();
        private final List<Stage> stages = new ArrayList<>();
        private final CountDownLatch firstProbe = new CountDownLatch(1);
        private final Stage direct;
        private final Stage kvn;
        private final long deadlineNanos;
        private boolean closed;
        private int discovering;
        private int running;
        private int nextStage;
        private int completedProbes;

        Run(Env env, int deadlineMs, Set<Choice> excluded) {
            this.env = env;
            this.deadlineMs = deadlineMs;
            this.excluded = new HashSet<>(excluded);
            this.probes = pool(env.config.parallel(), "rutor-mirror-probe");
            this.resolvers = pool(Math.max(1,
                    Math.min(RESOLVER_THREADS, env.dnsSources.size())), "rutor-mirror-dns");
            this.discovering = env.dnsSources.size();
            Stage directStage = null;
            Stage kvnStage = null;
            for (String name : env.config.order()) {
                switch (name) {
                    case DIRECT_TLS:
                        directStage = new Stage(name, env.config.sni());
                        stages.add(directStage);
                        break;
                    case KVN_TLS:
                        kvnStage = new Stage(name, env.config.sni());
                        stages.add(kvnStage);
                        break;
                    case PLAIN_HTTP:
                        stages.add(new Stage(name, env.config.httpHosts()));
                        break;
                    default:
                        break;
                }
            }
            this.direct = directStage;
            this.kvn = kvnStage;
            this.deadlineNanos = deadlineMs <= 0 ? 0
                    : env.clock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs);
        }

        Choice probe() {
            Choice winner = null;
            try {
                log("strategy priority: " + env.config.order()
                        + ", deadline " + (deadlineMs <= 0 ? "none" : deadlineMs + " ms")
                        + ", probe timeout " + env.config.probeTimeoutMs() + " ms");
                List<InetAddress> seed = env.seed.seed();
                log("pool json: " + seed.size() + " " + addressList(seed));
                publish(seed);
                fillProbeSlots();
                if (running == 0) {
                    firstProbe.countDown();
                }
                for (DnsSource source : env.dnsSources) {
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
                if (cancelled()) {
                    log("mirror probe interrupted");
                    return null;
                }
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
                // Bound the wait so a cancel token without a thread interrupt is noticed.
                long waitNanos = Math.min(remaining, TimeUnit.SECONDS.toNanos(1));
                Runnable event = events.poll(waitNanos, TimeUnit.NANOSECONDS);
                if (event != null) {
                    event.run();
                }
            }
            if (cancelled()) {
                return null;
            }
            if (deadlineMs > 0) {
                log("mirror probe deadline reached");
            }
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
            while (running < env.config.parallel() && timeLeft() > 0 && !cancelled()) {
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

        private void resolve(DnsSource source) {
            List<InetAddress> found;
            String description;
            try {
                firstProbe.await();
                if (timeLeft() <= 0 || cancelled()) {
                    return;
                }
                found = source.resolve();
                description = found.isEmpty() ? "no addresses" : addressList(found);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception exception) {
                found = Collections.emptyList();
                description = "failed: " + exception.getClass().getSimpleName();
            }
            List<InetAddress> result = found;
            String line = "pool " + source.label() + " -> " + description;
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
                if (remaining <= 0 || cancelled()) {
                    return;
                }
                int timeoutMs = (int) Math.min(env.config.probeTimeoutMs(),
                        Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                ProbeRequest request = new ProbeRequest(choice.baseUrl + PROBE_PATH,
                        choice.address, choice.stage, timeoutMs);
                ProbeResponse response = env.transport.execute(request, firstProbe::countDown);
                if (response == null) {
                    outcome = new Outcome("empty response", "", false);
                } else if (!response.isSuccessful()
                        || !env.validator.isCatalog(response.body, request.url)) {
                    outcome = new Outcome("HTTP " + response.code + " without catalog", "", false);
                } else {
                    outcome = Outcome.SUCCESS;
                }
            } catch (IOException exception) {
                outcome = Outcome.failure(exception, retryTls(exception));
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
            completedProbes++;
            if (outcome.reason == null) {
                if (stage.winner == null) {
                    stage.winner = choice;
                }
                log("OK " + choice);
            } else {
                Integer count = stage.failures.get(outcome.reason);
                stage.failures.put(outcome.reason, count == null ? 1 : count + 1);
                log("FAIL " + choice + " " + outcome.reason + outcome.detail);
                if (stage == direct && kvn != null && outcome.retryTls) {
                    enqueue(kvn, kvn.queues.get(choice.host), choice.address, true);
                }
            }
            env.progress.onProgress(completedProbes);
        }

        private synchronized void post(Runnable event) {
            if (!closed && !cancelled() && timeLeft() > 0) {
                events.add(event);
            }
        }

        private boolean cancelled() {
            return env.cancel.isCancelled();
        }

        private long timeLeft() {
            if (deadlineMs <= 0) {
                return Long.MAX_VALUE;
            }
            return deadlineNanos - env.clock.nanoTime();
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
            if (env.listener != null) {
                env.listener.onDiagnosticLog(message);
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

    static boolean retryTls(IOException error) {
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
