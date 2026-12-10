package com.github.dimzon.rutorushka.tv.data;

import static com.github.dimzon.rutorushka.tv.data.MirrorProber.DIRECT_TLS;
import static com.github.dimzon.rutorushka.tv.data.MirrorProber.KVN_TLS;
import static com.github.dimzon.rutorushka.tv.data.MirrorProber.PLAIN_HTTP;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.SocketException;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLHandshakeException;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Timeout;

public class MirrorProberTest {
    private static final ProbeConfig CONFIG = ProbeConfig.get();
    private static final String CATALOG =
            "<table><tr class='tum'><td><a href='/torrent/1'>Item</a></td></tr></table>";

    @Test(timeout = 10000)
    public void seedRunsWhileLookupWaitsAndEachDiscoveredAddressFansOutOnce() throws Exception {
        InetAddress seed = InetAddress.getByName("192.0.2.1");
        InetAddress discovered = InetAddress.getByName("198.18.20.7");
        CountDownLatch seedStarted = new CountDownLatch(1);
        CountDownLatch dnsStarted = new CountDownLatch(1);
        CountDownLatch discoveredStarted = new CountDownLatch(1);
        AtomicBoolean lookupWasEarly = new AtomicBoolean();
        List<MirrorProber.AddressSource> sources = Arrays.asList(
                new MirrorProber.AddressSource("dns", calls -> {
                    lookupWasEarly.set(seedStarted.getCount() != 0);
                    dnsStarted.countDown();
                    return Arrays.asList(seed, discovered, discovered);
                }),
                new MirrorProber.AddressSource("doh", calls -> {
                    await(discoveredStarted);
                    return Arrays.asList(discovered, seed);
                }));
        Map<MirrorProber.Choice, AtomicInteger> attempts = new ConcurrentHashMap<>();
        List<String> journal = new ArrayList<>();

        MirrorProber.Choice choice = run(3000, seed, sources, (route, timeout, onStart) -> {
            boolean fromSeed = route.address.equals(seed);
            return new StubCall(route, () -> {
                if (fromSeed) {
                    seedStarted.countDown();
                }
                onStart.run();
            }, call -> {
                attempts.computeIfAbsent(route, ignored -> new AtomicInteger()).incrementAndGet();
                if (fromSeed) {
                    await(dnsStarted);
                } else {
                    discoveredStarted.countDown();
                }
                return response(call, 200, "<p>no catalog</p>");
            });
        }, journal);

        assertNull(choice);
        assertFalse("lookup ran before the seed probe entered execute", lookupWasEarly.get());
        assertFalse(journal.stream().anyMatch(line -> line.contains("Lookup gate was not released")));
        Map<String, Integer> namesByStage = new HashMap<>();
        namesByStage.put(DIRECT_TLS, CONFIG.sni().size());
        namesByStage.put(PLAIN_HTTP, CONFIG.httpHosts().size());
        for (InetAddress address : Arrays.asList(seed, discovered)) {
            for (Map.Entry<String, Integer> stage : namesByStage.entrySet()) {
                assertEquals(stage.getValue().longValue(), attempts.entrySet().stream()
                        .filter(entry -> entry.getKey().address.equals(address)
                                && entry.getKey().stage.equals(stage.getKey())
                                && entry.getValue().get() == 1)
                        .count());
            }
        }
        assertEquals(2 * (CONFIG.sni().size() + CONFIG.httpHosts().size()), attempts.size());
        assertTrue(journal.contains("pool doh -> 198.18.20.7,192.0.2.1"));
    }

    @Test(timeout = 10000)
    public void onlyAnEligibleDirectTlsFailureFeedsTheSamePairToKvn() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.3");
        String retryHost = CONFIG.sni().get(0);
        List<MirrorProber.Choice> kvnAttempts = Collections.synchronizedList(new ArrayList<>());

        MirrorProber.Choice winner = run(3000, address, Collections.emptyList(),
                (route, timeout, onStart) -> new StubCall(route, onStart, call -> {
                    if (KVN_TLS.equals(route.stage)) {
                        kvnAttempts.add(route);
                        return response(call, 200, CATALOG);
                    }
                    if (!DIRECT_TLS.equals(route.stage)) {
                        throw new SocketException("Connection reset");
                    }
                    if (route.host.equals(retryHost)) {
                        // OkHttp marks its own call timeout as cancelled.
                        call.cancel();
                        throw new InterruptedIOException("timeout");
                    }
                    if (route.host.equals(CONFIG.sni().get(1))) {
                        SSLHandshakeException error = new SSLHandshakeException("Certificate rejected");
                        error.initCause(new CertificateException());
                        throw error;
                    }
                    if (route.host.equals(CONFIG.sni().get(2))) {
                        call.cancel();
                        throw new SocketException("Canceled");
                    }
                    return response(call, 503, "<p>unavailable</p>");
                }), new ArrayList<>());

        assertNotNull(winner);
        assertEquals(KVN_TLS, winner.stage);
        assertEquals(retryHost, winner.host);
        assertEquals(address, winner.address);
        assertEquals(Collections.singletonList(winner), kvnAttempts);
    }

    @Test(timeout = 10000)
    public void directSuccessFromLateLookupBeatsAnEarlierHttpSuccess() throws Exception {
        InetAddress seed = InetAddress.getByName("192.0.2.4");
        InetAddress late = InetAddress.getByName("192.0.2.5");
        CountDownLatch httpAccepted = new CountDownLatch(1);
        List<MirrorProber.AddressSource> sources = Collections.singletonList(
                new MirrorProber.AddressSource("late DNS", calls -> {
                    await(httpAccepted);
                    return Collections.singletonList(late);
                }));
        MirrorProber.Run run = new MirrorProber.Run(CONFIG, 3000, Collections.singletonList(seed),
                sources, (route, timeout, onStart) -> new StubCall(route, onStart, call -> {
                    boolean success = PLAIN_HTTP.equals(route.stage) || route.address.equals(late);
                    return response(call, success ? 200 : 404, success ? CATALOG : "");
                }), Collections.emptySet(), line -> {
                    if (line.startsWith("OK " + PLAIN_HTTP)) {
                        httpAccepted.countDown();
                    }
                });

        MirrorProber.Choice winner = run.probe();

        assertNotNull(winner);
        assertEquals(DIRECT_TLS, winner.stage);
        assertEquals(late, winner.address);
    }

    @Test(timeout = 10000)
    public void deadlineKeepsBestSuccessAndCancelsOnlyPendingCalls() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.6");
        CountDownLatch unblock = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<StubCall> blocked = new AtomicReference<>();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<String> journal = new ArrayList<>();
        try {
            MirrorProber.Choice winner = run(1000, address, Collections.emptyList(),
                    (route, timeout, onStart) -> new StubCall(route, onStart, call -> {
                        int now = active.incrementAndGet();
                        peak.accumulateAndGet(now, Math::max);
                        try {
                            if (DIRECT_TLS.equals(route.stage)) {
                                blocked.compareAndSet(null, call);
                                try {
                                    unblock.await();
                                } catch (InterruptedException ignored) {
                                    // Simulate an operation that returns despite cancellation.
                                } finally {
                                    finished.countDown();
                                }
                            }
                            return response(call, 200, CATALOG);
                        } finally {
                            active.decrementAndGet();
                        }
                    }), journal);

            assertNotNull(winner);
            assertEquals(PLAIN_HTTP, winner.stage);
            assertTrue(peak.get() > 1 && peak.get() <= CONFIG.parallel());
            assertNotNull(blocked.get());
            assertTrue(blocked.get().isCanceled());
            assertTrue(journal.contains("mirror probe deadline reached"));
            assertTrue(journal.stream().anyMatch(line -> line.contains("direct_tls: INCOMPLETE")));
            assertFalse(journal.stream().anyMatch(line -> line.startsWith("OK " + DIRECT_TLS)));
        } finally {
            unblock.countDown();
        }
        assertTrue(finished.await(1, TimeUnit.SECONDS));
    }

    private static MirrorProber.Choice run(int deadlineMs, InetAddress seed,
                                            List<MirrorProber.AddressSource> sources,
                                            MirrorProber.ProbeCalls probeCalls,
                                            List<String> journal) {
        return new MirrorProber.Run(CONFIG, deadlineMs, Collections.singletonList(seed), sources,
                probeCalls, Collections.emptySet(), journal::add).probe();
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(2, TimeUnit.SECONDS)) {
                throw new IOException("Lookup gate was not released");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException(exception);
        }
    }

    private static Response response(Call call, int code, String html) {
        return new Response.Builder().request(call.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("test").body(ResponseBody.create(null, html)).build();
    }

    private interface Reply {
        Response execute(StubCall call) throws IOException;
    }

    private static final class StubCall implements Call {
        private final MirrorProber.Choice route;
        private final Runnable onStart;
        private final Reply reply;
        private final AtomicBoolean canceled = new AtomicBoolean();
        private volatile boolean executed;

        StubCall(MirrorProber.Choice route, Runnable onStart, Reply reply) {
            this.route = route;
            this.onStart = onStart;
            this.reply = reply;
        }

        @Override public Request request() { return new Request.Builder().url(route.baseUrl).build(); }
        @Override public void enqueue(Callback callback) { throw new UnsupportedOperationException(); }
        @Override public void cancel() { canceled.set(true); }
        @Override public boolean isExecuted() { return executed; }
        @Override public boolean isCanceled() { return canceled.get(); }
        @Override public Timeout timeout() { return Timeout.NONE; }
        @Override public Call clone() { return new StubCall(route, onStart, reply); }

        @Override
        public Response execute() throws IOException {
            executed = true;
            onStart.run();
            return reply.execute(this);
        }
    }
}
