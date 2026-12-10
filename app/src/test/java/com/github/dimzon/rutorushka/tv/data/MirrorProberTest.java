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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLHandshakeException;

public class MirrorProberTest {
    private static final String CATALOG = "RUTOR_CATALOG";
    private static final ProbeConfig CONFIG = ProbeConfig.builder()
            .sni(Arrays.asList("a.test", "b.test", "c.test", "d.test"))
            .httpHosts(Arrays.asList("a.test", "b.test"))
            .order(Arrays.asList(DIRECT_TLS, KVN_TLS, PLAIN_HTTP))
            .useJsonIps(true)
            .useDnsIps(false)
            .useDohIps(false)
            .parallel(4)
            .probeTimeoutMs(1000)
            .totalDeadlineMs(3000)
            .build();
    private static final CatalogValidator VALIDATOR =
            (body, url) -> body != null && body.contains(CATALOG);

    @Test(timeout = 10000)
    public void seedRunsWhileLookupWaitsAndEachDiscoveredAddressFansOutOnce() throws Exception {
        InetAddress seed = InetAddress.getByName("192.0.2.1");
        InetAddress discovered = InetAddress.getByName("198.18.20.7");
        CountDownLatch seedStarted = new CountDownLatch(1);
        CountDownLatch dnsStarted = new CountDownLatch(1);
        CountDownLatch discoveredStarted = new CountDownLatch(1);
        AtomicBoolean lookupWasEarly = new AtomicBoolean();
        List<DnsSource> sources = Arrays.asList(
                dns("dns", () -> {
                    lookupWasEarly.set(seedStarted.getCount() != 0);
                    dnsStarted.countDown();
                    return Arrays.asList(seed, discovered, discovered);
                }),
                dns("doh", () -> {
                    await(discoveredStarted);
                    return Arrays.asList(discovered, seed);
                }));
        Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
        List<String> journal = new ArrayList<>();

        MirrorProber.Choice choice = probe(null, sources, Collections.singletonList(seed),
                true, journal, ProbeProgress.NONE, CancelToken.NONE, (request, onStart) -> {
                    boolean fromSeed = request.address.equals(seed);
                    if (fromSeed) {
                        seedStarted.countDown();
                    } else {
                        discoveredStarted.countDown();
                    }
                    onStart.run();
                    if (fromSeed) {
                        await(dnsStarted);
                    }
                    String key = request.stage + "|" + request.url + "|" + request.address;
                    attempts.computeIfAbsent(key, ignored -> new AtomicInteger())
                            .incrementAndGet();
                    return new ProbeResponse(200, "stub");
                });

        assertNull(choice);
        assertFalse("lookup ran before the seed probe entered execute", lookupWasEarly.get());
        assertFalse(journal.stream().anyMatch(line -> line.contains("Lookup gate was not released")));
        assertEquals(2 * (CONFIG.sni().size() + CONFIG.httpHosts().size()), attempts.size());
        for (AtomicInteger count : attempts.values()) {
            assertEquals(1, count.get());
        }
        assertTrue(journal.contains("pool doh -> 198.18.20.7,192.0.2.1"));
    }

    @Test(timeout = 10000)
    public void onlyAnEligibleDirectTlsFailureFeedsTheSamePairToKvn() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.3");
        List<String> kvnHosts = Collections.synchronizedList(new ArrayList<>());
        List<String> journal = new ArrayList<>();

        MirrorProber.Choice winner = probe(null,
                Collections.<DnsSource>emptyList(), Collections.singletonList(address),
                true, journal, ProbeProgress.NONE, CancelToken.NONE, (request, onStart) -> {
                    onStart.run();
                    if (KVN_TLS.equals(request.stage)) {
                        kvnHosts.add(hostOf(request.url));
                        return new ProbeResponse(200, CATALOG);
                    }
                    if (!DIRECT_TLS.equals(request.stage)) {
                        throw new SocketException("Connection reset");
                    }
                    String host = hostOf(request.url);
                    if ("a.test".equals(host)) {
                        throw new InterruptedIOException("timeout");
                    }
                    if ("b.test".equals(host)) {
                        SSLHandshakeException error =
                                new SSLHandshakeException("Certificate rejected");
                        error.initCause(new CertificateException());
                        throw error;
                    }
                    if ("c.test".equals(host)) {
                        throw new IOException("plain failure");
                    }
                    return new ProbeResponse(503, "unavailable");
                });

        assertNotNull(winner);
        assertEquals(KVN_TLS, winner.stage);
        assertEquals("a.test", winner.host);
        assertEquals(address, winner.address);
        assertEquals(Collections.singletonList("a.test"), kvnHosts);
    }

    @Test(timeout = 10000)
    public void directSuccessFromLateLookupBeatsAnEarlierHttpSuccess() throws Exception {
        InetAddress seed = InetAddress.getByName("192.0.2.4");
        InetAddress late = InetAddress.getByName("192.0.2.5");
        CountDownLatch httpAccepted = new CountDownLatch(1);
        List<DnsSource> sources = Collections.singletonList(dns("late DNS", () -> {
            await(httpAccepted);
            return Collections.singletonList(late);
        }));

        MirrorProber.Choice winner = probe(
                line -> {
                    if (line.startsWith("OK " + PLAIN_HTTP)) {
                        httpAccepted.countDown();
                    }
                },
                sources, Collections.singletonList(seed), true,
                new ArrayList<>(), ProbeProgress.NONE, CancelToken.NONE,
                (request, onStart) -> {
                    onStart.run();
                    boolean success = PLAIN_HTTP.equals(request.stage)
                            || request.address.equals(late);
                    return new ProbeResponse(success ? 200 : 404,
                            success ? CATALOG : "");
                });

        assertNotNull(winner);
        assertEquals(DIRECT_TLS, winner.stage);
        assertEquals(late, winner.address);
    }

    @Test(timeout = 10000)
    public void boundedRunKeepsBestSuccessAndStopsAtDeadline() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.6");
        CountDownLatch unblock = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<String> journal = new ArrayList<>();
        try {
            MirrorProber.Choice winner = probe(null,
                    Collections.<DnsSource>emptyList(), Collections.singletonList(address),
                    false, journal, ProbeProgress.NONE, CancelToken.NONE,
                    (request, onStart) -> {
                        if (DIRECT_TLS.equals(request.stage)) {
                            active.incrementAndGet();
                            peak.accumulateAndGet(active.get(), Math::max);
                            try {
                                unblock.await();
                            } catch (InterruptedException ignored) {
                                // Simulate an operation that returns despite cancellation.
                            } finally {
                                active.decrementAndGet();
                                finished.countDown();
                            }
                        }
                        onStart.run();
                        return new ProbeResponse(200, CATALOG);
                    });

            assertNotNull(winner);
            assertEquals(PLAIN_HTTP, winner.stage);
            assertTrue(peak.get() > 1 && peak.get() <= CONFIG.parallel());
            assertTrue(journal.contains("mirror probe deadline reached"));
            assertTrue(journal.stream().anyMatch(line -> line.contains("direct_tls: INCOMPLETE")));
            assertFalse(journal.stream().anyMatch(line -> line.startsWith("OK " + DIRECT_TLS)));
        } finally {
            unblock.countDown();
        }
        assertTrue(finished.await(1, TimeUnit.SECONDS));
    }

    @Test(timeout = 10000)
    public void unlimitedRunStopsAtFirstSuccessWithoutDeadline() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.7");
        List<String> journal = new ArrayList<>();
        MirrorProber.Choice winner = probe(null,
                Collections.<DnsSource>emptyList(), Collections.singletonList(address),
                true, journal, ProbeProgress.NONE, CancelToken.NONE, (request, onStart) -> {
                    onStart.run();
                    if (PLAIN_HTTP.equals(request.stage)) {
                        return new ProbeResponse(200, CATALOG);
                    }
                    return new ProbeResponse(503, "unavailable");
                });

        assertNotNull(winner);
        assertEquals(PLAIN_HTTP, winner.stage);
        assertFalse(journal.contains("mirror probe deadline reached"));
    }

    @Test(timeout = 10000)
    public void unlimitedRunExhaustsAllInputsWhenNothingWorks() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.8");
        List<String> journal = new ArrayList<>();
        AtomicInteger attempts = new AtomicInteger();
        MirrorProber.Choice winner = probe(null,
                Collections.<DnsSource>emptyList(), Collections.singletonList(address),
                true, journal, ProbeProgress.NONE, CancelToken.NONE, (request, onStart) -> {
                    onStart.run();
                    attempts.incrementAndGet();
                    return new ProbeResponse(503, "unavailable");
                });

        assertNull(winner);
        assertEquals(CONFIG.sni().size() + CONFIG.httpHosts().size(), attempts.get());
        assertFalse(journal.contains("mirror probe deadline reached"));
    }

    @Test(timeout = 10000)
    public void cancelTokenStopsAnUnlimitedRun() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.9");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicReference<MirrorProber.Choice> result = new AtomicReference<>();
        Thread worker = new Thread(() -> result.set(probe(null,
                Collections.<DnsSource>emptyList(), Collections.singletonList(address),
                true, new ArrayList<>(), ProbeProgress.NONE, cancelled::get,
                (request, onStart) -> {
                    onStart.run();
                    started.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    }
                    return new ProbeResponse(200, "stub");
                })), "mirror-prober-test");
        worker.start();
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS));
            cancelled.set(true);
            worker.join(3000);
            assertFalse(worker.isAlive());
            assertNull(result.get());
        } finally {
            release.countDown();
        }
    }

    @Test(timeout = 10000)
    public void progressReceivesCompletedAttempts() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.10");
        AtomicInteger lastProgress = new AtomicInteger();
        probe(null, Collections.<DnsSource>emptyList(), Collections.singletonList(address),
                true, new ArrayList<>(), lastProgress::set, CancelToken.NONE,
                (request, onStart) -> {
                    onStart.run();
                    return new ProbeResponse(503, "unavailable");
                });
        assertEquals(CONFIG.sni().size() + CONFIG.httpHosts().size(), lastProgress.get());
    }

    @Test(timeout = 10000)
    public void verifyUsesTheCatalogValidator() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.11");
        MirrorProber.Choice choice = new MirrorProber.Choice(
                "https://a.test", address, DIRECT_TLS, "a.test");
        MirrorProber good = new MirrorProber(env((request, onStart) -> {
            onStart.run();
            return new ProbeResponse(200, CATALOG);
        }, Collections.<DnsSource>emptyList(), Collections.singletonList(address),
                ProbeProgress.NONE, CancelToken.NONE, null));
        MirrorProber bad = new MirrorProber(env((request, onStart) -> {
            onStart.run();
            return new ProbeResponse(200, "stub");
        }, Collections.<DnsSource>emptyList(), Collections.singletonList(address),
                ProbeProgress.NONE, CancelToken.NONE, null));
        MirrorProber broken = new MirrorProber(env((request, onStart) -> {
            throw new InterruptedIOException("timeout");
        }, Collections.<DnsSource>emptyList(), Collections.singletonList(address),
                ProbeProgress.NONE, CancelToken.NONE, null));

        assertTrue(good.verify(choice, 1000));
        assertFalse(bad.verify(choice, 1000));
        assertFalse(broken.verify(choice, 1000));
    }

    private static MirrorProber.Choice probe(
            NetworkClient.DiagnosticListener listener, List<DnsSource> sources,
            List<InetAddress> seed, boolean unlimited, List<String> journal,
            ProbeProgress progress, CancelToken cancel, MirrorProber.Transport transport) {
        MirrorProber.Env env = new MirrorProber.Env(CONFIG, transport, VALIDATOR, sources,
                () -> seed, System::nanoTime, cancel, progress,
                listener != null ? listener : journal::add);
        MirrorProber prober = new MirrorProber(env);
        return unlimited
                ? prober.probeUnlimited(Collections.<MirrorProber.Choice>emptySet())
                : prober.probe(Collections.<MirrorProber.Choice>emptySet());
    }

    private static MirrorProber.Env env(MirrorProber.Transport transport,
                                        List<DnsSource> sources, List<InetAddress> seed,
                                        ProbeProgress progress, CancelToken cancel,
                                        NetworkClient.DiagnosticListener listener) {
        return new MirrorProber.Env(CONFIG, transport, VALIDATOR, sources,
                () -> seed, System::nanoTime, cancel, progress, listener);
    }

    private interface Lookup {
        List<InetAddress> resolve() throws IOException;
    }

    private static DnsSource dns(String label, Lookup lookup) {
        return new DnsSource() {
            @Override
            public String label() {
                return label;
            }

            @Override
            public List<InetAddress> resolve() throws IOException {
                return lookup.resolve();
            }
        };
    }

    private static String hostOf(String url) {
        try {
            return java.net.URI.create(url).getHost();
        } catch (RuntimeException exception) {
            return url;
        }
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
}
