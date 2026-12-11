package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import okhttp3.Call;
import okhttp3.Dns;
import okhttp3.Response;

/** Builds the production probe environment; tests build Env with their own fakes. */
final class ProbeEnvironment {
    private static final ExecutorService DNS_EXECUTOR =
            Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "rutor-probe-dns");
                thread.setDaemon(true);
                return thread;
            });

    private ProbeEnvironment() {
    }

    static MirrorProber.Env production(NetworkClient.MirrorNetwork network, Context context,
                                       CancelToken cancel, ProbeProgress progress,
                                       NetworkClient.DiagnosticListener listener) {
        return production(network, context, cancel, progress, listener, true);
    }

    static MirrorProber.Env production(NetworkClient.MirrorNetwork network, Context context,
                                       CancelToken cancel, ProbeProgress progress,
                                       NetworkClient.DiagnosticListener listener,
                                       boolean includeRandomSni) {
        ProbeConfig config = ProbeConfig.get();
        List<DnsSource> sources = dnsSources(network, config);
        return new MirrorProber.Env(
                config,
                new OkHttpProbeTransport(network.client, context),
                new RutorCatalogValidator(config.markers()),
                sources,
                () -> config.useJsonIps()
                        ? KnownIps.mirrorAddresses() : Collections.<InetAddress>emptyList(),
                System::nanoTime,
                cancel,
                progress,
                listener,
                sniCandidates(network, config, includeRandomSni));
    }

    private static List<String> sniCandidates(NetworkClient.MirrorNetwork network,
                                              ProbeConfig config, boolean includeRandom) {
        List<String> candidates = new ArrayList<>(config.sni());
        if (includeRandom) {
            candidates.add(randomSni());
        }
        if (network.config != null) {
            candidates.addAll(splitAutoSni(network.config.autoSni));
        }
        return candidates;
    }

    private static List<String> splitAutoSni(String value) {
        List<String> result = new ArrayList<>();
        if (value == null) {
            return result;
        }
        for (String part : value.split("[\\s,]+")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private static String randomSni() {
        String alphabet = "abcdefghijklmnopqrstuvwxyz0123456789";
        ThreadLocalRandom random = ThreadLocalRandom.current();
        StringBuilder label = new StringBuilder(14);
        for (int index = 0; index < 14; index++) {
            label.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return label.append(".by").toString();
    }

    private static List<DnsSource> dnsSources(NetworkClient.MirrorNetwork network,
                                              ProbeConfig config) {
        Set<String> hosts = new LinkedHashSet<>(config.sni());
        hosts.addAll(config.httpHosts());
        Dns dns = config.useDnsIps() ? network.discoveryDns() : null;
        DohResolver doh = config.useDohIps() ? new DohResolver() : null;
        List<DnsSource> sources = new ArrayList<>();
        for (String host : hosts) {
            if (dns != null) {
                sources.add(new TimedDnsSource("dns " + host, host,
                        dns::lookup, config.dnsTimeoutMs()));
            }
            if (doh != null) {
                for (String server : DohResolver.servers()) {
                    sources.add(new TimedDnsSource("doh " + host + " via " + server, host,
                            value -> queryDoh(doh, server, value, config.probeTimeoutMs()),
                            config.probeTimeoutMs()));
                }
            }
        }
        return sources;
    }

    private static List<InetAddress> queryDoh(DohResolver resolver, String server,
                                              String host, int timeoutMs) throws IOException {
        Call call = resolver.newQuery(server, host);
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS);
        try (Response response = call.execute()) {
            return DohResolver.readAnswer(response);
        }
    }

    /** Bounds a resolver implementation (system DNS included) with a hard per-query timeout. */
    static final class TimedDnsSource implements DnsSource {
        private final String label;
        private final String host;
        private final DnsResolver resolver;
        private final int timeoutMs;

        TimedDnsSource(String label, String host, DnsResolver resolver, int timeoutMs) {
            this.label = label;
            this.host = host;
            this.resolver = resolver;
            this.timeoutMs = timeoutMs;
        }

        @Override
        public String label() {
            return label;
        }

        @Override
        public List<InetAddress> resolve() throws IOException {
            Future<List<InetAddress>> future = DNS_EXECUTOR.submit(
                    () -> resolver.resolve(host));
            try {
                return future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException exception) {
                future.cancel(true);
                throw new InterruptedIOException("dns timeout");
            } catch (InterruptedException exception) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("dns interrupted");
            } catch (ExecutionException exception) {
                Throwable cause = exception.getCause();
                if (cause instanceof IOException) {
                    throw (IOException) cause;
                }
                throw new IOException(cause == null ? exception : cause);
            }
        }
    }
}
