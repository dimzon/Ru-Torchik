package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;

import java.io.IOException;
import java.util.List;
import java.util.Set;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Production wiring for the pure startup/diagnostics probes. */
public final class NetworkBootstrap {

    private NetworkBootstrap() {
    }

    public static StartupNetworkCheck.Result run(Context context, NetworkClient client,
                                                 CancelToken cancel, ProbeProgress progress,
                                                 StartupNetworkCheck.PhaseListener listener) {
        NetworkClient.MirrorNetwork network = client.mirrorNetwork();
        NetworkSettings.Config config = network.config;
        LastRoute store = new LastRoute(context);
        StartupNetworkCheck.PinnedProbe pinned =
                pinnedProbe(network, context, cancel, progress, null);
        StartupNetworkCheck.MirrorProbe mirror = mirrorProbe(network.client);
        StartupNetworkCheck.RouteInstaller installer = installer(network.client);
        List<String> mirrorBases = RutorParser.orderedDirectBases(config,
                NetworkSettings.directBases(context));
        StartupNetworkCheck.Result result = new StartupNetworkCheck(
                config, store, pinned, mirror, installer, mirrorBases,
                ProbeConfig.get().probeTimeoutMs(), cancel, progress, listener).run();
        if (result == StartupNetworkCheck.Result.READY && !RutorParser.hasSelectedRoute()) {
            return installFailure(config.mode);
        }
        return result;
    }

    private static StartupNetworkCheck.Result installFailure(
            NetworkSettings.NetworkMode mode) {
        if (mode == NetworkSettings.NetworkMode.OFF) {
            return StartupNetworkCheck.Result.NO_MIRROR;
        }
        if (mode == NetworkSettings.NetworkMode.DIRECT) {
            return StartupNetworkCheck.Result.DIRECT_UNREACHABLE;
        }
        return StartupNetworkCheck.Result.PROXY_UNREACHABLE;
    }

    static StartupNetworkCheck.PinnedProbe pinnedProbe(
            final NetworkClient.MirrorNetwork network, final Context context,
            final CancelToken cancel, final ProbeProgress progress,
            final NetworkClient.DiagnosticListener listener) {
        return new StartupNetworkCheck.PinnedProbe() {
            @Override
            public boolean verify(MirrorProber.Choice choice, int timeoutMs) {
                return new MirrorProber(ProbeEnvironment.production(
                        network, context, cancel, progress, listener, false))
                        .verify(choice, timeoutMs);
            }

            @Override
            public MirrorProber.Choice sweep(Set<MirrorProber.Choice> excluded,
                                             CancelToken sweepCancel,
                                             ProbeProgress sweepProgress) {
                return new MirrorProber(ProbeEnvironment.production(
                        network, context, sweepCancel, sweepProgress, listener))
                        .probeUnlimited(excluded);
            }
        };
    }

    static StartupNetworkCheck.MirrorProbe mirrorProbe(final OkHttpClient client) {
        final MirrorBaseProber prober = new MirrorBaseProber(
                new OkHttpMirrorTransport(client),
                new RutorCatalogValidator(ProbeConfig.get().markers()),
                ProbeConfig.get().probeTimeoutMs());
        return new StartupNetworkCheck.MirrorProbe() {
            @Override
            public boolean verify(String baseUrl, int timeoutMs) {
                return prober.verify(baseUrl, timeoutMs);
            }

            @Override
            public String sweep(List<String> bases, CancelToken cancel,
                                ProbeProgress progress) {
                return prober.sweep(bases, cancel, progress);
            }
        };
    }

    static StartupNetworkCheck.RouteInstaller installer(final OkHttpClient client) {
        return new StartupNetworkCheck.RouteInstaller() {
            @Override
            public void installPinned(MirrorProber.Choice choice) {
                RutorParser.installPinned(client, choice);
            }

            @Override
            public void installMirror(String baseUrl) {
                RutorParser.installMirror(client, baseUrl);
            }
        };
    }

    private static final class OkHttpMirrorTransport implements MirrorBaseProber.Transport {
        private final OkHttpClient client;

        OkHttpMirrorTransport(OkHttpClient client) {
            this.client = client;
        }

        @Override
        public ProbeResponse execute(String url, int timeoutMs) throws IOException {
            Request request = new Request.Builder().url(url).get().build();
            Call call = NetworkClient.newCall(client, request, timeoutMs, null, null);
            try (Response response = call.execute()) {
                ResponseBody body = response.body();
                return new ProbeResponse(response.code(), body == null ? "" : body.string());
            }
        }
    }
}
