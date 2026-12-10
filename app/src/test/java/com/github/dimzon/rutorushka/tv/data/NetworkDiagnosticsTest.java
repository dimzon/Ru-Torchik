package com.github.dimzon.rutorushka.tv.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

public class NetworkDiagnosticsTest {
    private static final NetworkSettings.Config AUTOMATIC = new NetworkSettings.Builder()
            .mode(NetworkSettings.NetworkMode.OFF)
            .build();
    private static final NetworkSettings.Config MIRROR_AUTO_HTTP = new NetworkSettings.Builder()
            .mode(NetworkSettings.NetworkMode.HTTP)
            .proxyHost("proxy.test")
            .proxyPort(8080)
            .preferredMirror("auto")
            .build();
    private static final NetworkSettings.Config MIRROR_FIXED_HTTP = new NetworkSettings.Builder()
            .mode(NetworkSettings.NetworkMode.HTTP)
            .proxyHost("proxy.test")
            .proxyPort(8080)
            .preferredMirror("https://rutor.is")
            .build();
    private static final NetworkSettings.Config MIRROR_AUTO_DIRECT = new NetworkSettings.Builder()
            .mode(NetworkSettings.NetworkMode.DIRECT)
            .preferredMirror("auto")
            .build();
    private static final NetworkSettings.Config MIRROR_FIXED_DIRECT = new NetworkSettings.Builder()
            .mode(NetworkSettings.NetworkMode.DIRECT)
            .preferredMirror("https://rutor.is")
            .build();
    private static final List<String> BASES = Arrays.asList(
            "https://rutor.info", "https://rutor.is");

    @Test
    public void activePinnedRunSavesAndInstallsTheRoute() throws Exception {
        MirrorProber.Choice choice = choice("https://a.test", "192.0.2.1");
        Pinned pinned = new Pinned();
        pinned.sweepResult = choice;
        Store store = new Store();
        Installer installer = new Installer();

        NetworkDiagnostics.Result result = run(AUTOMATIC, true, pinned, new Mirror(),
                store, installer, CancelToken.NONE);

        assertEquals(NetworkDiagnostics.Status.SUCCESS, result.status);
        assertEquals(choice, store.pinned);
        assertEquals(choice, installer.pinned);
        assertEquals(choice, result.route.choice);
    }

    @Test
    public void inactiveCandidateDoesNotTouchActiveState() throws Exception {
        Pinned pinned = new Pinned();
        pinned.sweepResult = choice("https://a.test", "192.0.2.2");
        Store store = new Store();
        Installer installer = new Installer();

        NetworkDiagnostics.Result result = run(AUTOMATIC, false, pinned, new Mirror(),
                store, installer, CancelToken.NONE);

        assertEquals(NetworkDiagnostics.Status.SUCCESS, result.status);
        assertNull(store.pinned);
        assertNull(installer.pinned);
    }

    @Test
    public void pinnedFailureIsReported() {
        NetworkDiagnostics.Result result = run(AUTOMATIC, true, new Pinned(), new Mirror(),
                new Store(), new Installer(), CancelToken.NONE);

        assertEquals(NetworkDiagnostics.Status.FAILURE, result.status);
        assertNull(result.route);
    }

    @Test
    public void cancelledPinnedRunIsReported() {
        AtomicBoolean cancelled = new AtomicBoolean(true);

        NetworkDiagnostics.Result result = run(AUTOMATIC, true, new Pinned(), new Mirror(),
                new Store(), new Installer(), cancelled::get);

        assertEquals(NetworkDiagnostics.Status.CANCELLED, result.status);
    }

    @Test
    public void fixedProxyMirrorIsVerifiedAndInstalledWhenActive() {
        Mirror mirror = new Mirror();
        mirror.verifyResult = true;
        Store store = new Store();
        Installer installer = new Installer();

        NetworkDiagnostics.Result result = run(MIRROR_FIXED_HTTP, true, new Pinned(), mirror,
                store, installer, CancelToken.NONE);

        assertEquals(NetworkDiagnostics.Status.SUCCESS, result.status);
        assertEquals("https://rutor.is", store.mirror);
        assertEquals("https://rutor.is", installer.mirror);
        assertEquals(0, mirror.sweepCalls);
    }

    @Test
    public void fixedMirrorFailureDoesNotSweep() {
        Mirror mirror = new Mirror();
        mirror.verifyResult = false;
        Store store = new Store();
        Installer installer = new Installer();

        NetworkDiagnostics.Result result = run(MIRROR_FIXED_DIRECT, true, new Pinned(), mirror,
                store, installer, CancelToken.NONE);

        assertEquals(NetworkDiagnostics.Status.FAILURE, result.status);
        assertEquals(0, mirror.sweepCalls);
        assertNull(store.mirror);
    }

    @Test
    public void proxyAutoSweepSavesTheFirstWorkingMirror() {
        Mirror mirror = new Mirror();
        mirror.sweepResult = "https://rutor.is";
        Store store = new Store();
        Installer installer = new Installer();

        NetworkDiagnostics.Result result = run(MIRROR_AUTO_HTTP, true, new Pinned(), mirror,
                store, installer, CancelToken.NONE);

        assertEquals(NetworkDiagnostics.Status.SUCCESS, result.status);
        assertEquals("https://rutor.is", store.mirror);
        assertEquals("https://rutor.is", installer.mirror);
        assertEquals(1, mirror.sweepCalls);
    }

    @Test
    public void directAutoSweepUsesTheSameMirrorPath() {
        Mirror mirror = new Mirror();
        mirror.sweepResult = "https://rutor.info";
        Store store = new Store();
        Installer installer = new Installer();

        NetworkDiagnostics.Result result = run(MIRROR_AUTO_DIRECT, true, new Pinned(), mirror,
                store, installer, CancelToken.NONE);

        assertEquals(NetworkDiagnostics.Status.SUCCESS, result.status);
        assertEquals("https://rutor.info", store.mirror);
        assertEquals("https://rutor.info", installer.mirror);
    }

    @Test
    public void proxyAutoFailureIsReported() {
        NetworkDiagnostics.Result result = run(MIRROR_AUTO_HTTP, true, new Pinned(),
                new Mirror(), new Store(), new Installer(), CancelToken.NONE);

        assertEquals(NetworkDiagnostics.Status.FAILURE, result.status);
    }

    @Test
    public void directFixedMirrorSuccessIsInstalledWhenActive() {
        Mirror mirror = new Mirror();
        mirror.verifyResult = true;
        Store store = new Store();
        Installer installer = new Installer();

        NetworkDiagnostics.Result result = run(MIRROR_FIXED_DIRECT, true, new Pinned(), mirror,
                store, installer, CancelToken.NONE);

        assertEquals(NetworkDiagnostics.Status.SUCCESS, result.status);
        assertEquals("https://rutor.is", store.mirror);
        assertEquals("https://rutor.is", installer.mirror);
    }

    @Test
    public void pinnedSuccessAtCancellationIsIgnored() {
        Pinned pinned = new Pinned();
        pinned.sweepResult = choiceUnchecked("https://a.test", "192.0.2.30");
        AtomicBoolean cancelled = new AtomicBoolean();
        pinned.onSweep = () -> cancelled.set(true);
        Store store = new Store();
        Installer installer = new Installer();

        NetworkDiagnostics.Result result = run(AUTOMATIC, true, pinned, new Mirror(),
                store, installer, cancelled::get);

        assertEquals(NetworkDiagnostics.Status.CANCELLED, result.status);
        assertNull(store.pinned);
        assertNull(installer.pinned);
    }

    @Test
    public void fixedMirrorSuccessAtCancellationIsIgnored() {
        Mirror mirror = new Mirror();
        mirror.verifyResult = true;
        AtomicBoolean cancelled = new AtomicBoolean();
        mirror.onVerify = () -> cancelled.set(true);
        Store store = new Store();
        Installer installer = new Installer();

        NetworkDiagnostics.Result result = run(MIRROR_FIXED_HTTP, true, new Pinned(), mirror,
                store, installer, cancelled::get);

        assertEquals(NetworkDiagnostics.Status.CANCELLED, result.status);
        assertNull(store.mirror);
        assertNull(installer.mirror);
    }

    @Test
    public void proxyAutoSuccessAtCancellationIsIgnored() {
        Mirror mirror = new Mirror();
        mirror.sweepResult = "https://rutor.is";
        AtomicBoolean cancelled = new AtomicBoolean();
        mirror.onSweep = () -> cancelled.set(true);
        Store store = new Store();
        Installer installer = new Installer();

        NetworkDiagnostics.Result result = run(MIRROR_AUTO_HTTP, true, new Pinned(), mirror,
                store, installer, cancelled::get);

        assertEquals(NetworkDiagnostics.Status.CANCELLED, result.status);
        assertNull(store.mirror);
        assertNull(installer.mirror);
    }

    private static NetworkDiagnostics.Result run(
            NetworkSettings.Config candidate, boolean active, Pinned pinned, Mirror mirror,
            Store store, Installer installer, CancelToken cancel) {
        return NetworkDiagnostics.run(candidate, active, pinned, mirror, BASES, store,
                installer, 1000, cancel, ProbeProgress.NONE);
    }

    private static MirrorProber.Choice choice(String baseUrl, String ip) throws Exception {
        return new MirrorProber.Choice(baseUrl, InetAddress.getByName(ip),
                MirrorProber.DIRECT_TLS, java.net.URI.create(baseUrl).getHost());
    }

    private static MirrorProber.Choice choiceUnchecked(String baseUrl, String ip) {
        try {
            return choice(baseUrl, ip);
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
    }

    private static final class Store implements RouteStore {
        MirrorProber.Choice pinned;
        String mirror;

        @Override
        public SavedRoute load(NetworkSettings.Config config) {
            return null;
        }

        @Override
        public void savePinned(MirrorProber.Choice choice) {
            pinned = choice;
        }

        @Override
        public void saveMirror(String value) {
            mirror = value;
        }

        @Override
        public void clear() {
        }
    }

    private static final class Pinned implements StartupNetworkCheck.PinnedProbe {
        MirrorProber.Choice sweepResult;
        Runnable onSweep = () -> {
        };

        @Override
        public boolean verify(MirrorProber.Choice choice, int timeoutMs) {
            return false;
        }

        @Override
        public MirrorProber.Choice sweep(Set<MirrorProber.Choice> excluded,
                                         CancelToken cancel, ProbeProgress progress) {
            onSweep.run();
            return sweepResult;
        }
    }

    private static final class Mirror implements StartupNetworkCheck.MirrorProbe {
        boolean verifyResult;
        String sweepResult;
        int sweepCalls;
        Runnable onVerify = () -> {
        };
        Runnable onSweep = () -> {
        };

        @Override
        public boolean verify(String baseUrl, int timeoutMs) {
            onVerify.run();
            return verifyResult;
        }

        @Override
        public String sweep(List<String> bases, CancelToken cancel, ProbeProgress progress) {
            sweepCalls++;
            onSweep.run();
            return sweepResult;
        }
    }

    private static final class Installer implements StartupNetworkCheck.RouteInstaller {
        MirrorProber.Choice pinned;
        String mirror;

        @Override
        public void installPinned(MirrorProber.Choice choice) {
            pinned = choice;
        }

        @Override
        public void installMirror(String baseUrl) {
            mirror = baseUrl;
        }
    }
}
