package com.github.dimzon.rutorushka.tv.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

public class StartupNetworkCheckTest {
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
    public void savedPinnedRouteIsVerifiedBeforeAnySweep() throws Exception {
        MirrorProber.Choice saved = choice("https://a.test", "192.0.2.1");
        Store store = new Store(SavedRoute.pinned(saved));
        Pinned pinned = new Pinned();
        pinned.verifyResult = true;
        Installer installer = new Installer();

        StartupNetworkCheck.Result result = run(AUTOMATIC, store, pinned, new Mirror(),
                installer, CancelToken.NONE, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.READY, result);
        assertEquals(1, pinned.verifyCalls);
        assertEquals(0, pinned.sweepCalls);
        assertEquals(saved, installer.pinnedChoice);
        assertEquals(saved, store.savedChoice.choice);
    }

    @Test
    public void failedSavedPinnedRouteFallsBackToFullSweep() throws Exception {
        MirrorProber.Choice saved = choice("https://a.test", "192.0.2.1");
        MirrorProber.Choice found = choice("https://b.test", "192.0.2.2");
        Store store = new Store(SavedRoute.pinned(saved));
        Pinned pinned = new Pinned();
        pinned.verifyResult = false;
        pinned.sweepResult = found;
        Installer installer = new Installer();

        StartupNetworkCheck.Result result = run(AUTOMATIC, store, pinned, new Mirror(),
                installer, CancelToken.NONE, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.READY, result);
        assertEquals(1, pinned.verifyCalls);
        assertEquals(1, pinned.sweepCalls);
        assertEquals(found, installer.pinnedChoice);
        assertEquals(found, store.savedChoice.choice);
    }

    @Test
    public void pinnedSweepWithoutResultReportsNoMirror() {
        Pinned pinned = new Pinned();
        Installer installer = new Installer();

        StartupNetworkCheck.Result result = run(AUTOMATIC, new Store(null), pinned,
                new Mirror(), installer, CancelToken.NONE, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.NO_MIRROR, result);
        assertEquals(1, pinned.sweepCalls);
        assertNull(installer.pinnedChoice);
    }

    @Test
    public void cancelledCheckStopsBeforeSweep() {
        Pinned pinned = new Pinned();
        AtomicBoolean cancelled = new AtomicBoolean(true);

        StartupNetworkCheck.Result result = run(AUTOMATIC, new Store(null), pinned,
                new Mirror(), new Installer(), cancelled::get, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.CANCELLED, result);
        assertEquals(0, pinned.sweepCalls);
    }

    @Test
    public void savedMirrorIsVerifiedFirst() {
        Store store = new Store(SavedRoute.mirror("https://rutor.is"));
        Mirror mirror = new Mirror();
        mirror.verifyResult = true;
        Installer installer = new Installer();

        StartupNetworkCheck.Result result = run(MIRROR_AUTO_HTTP, store, new Pinned(),
                mirror, installer, CancelToken.NONE, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.READY, result);
        assertEquals(1, mirror.verifyCalls);
        assertEquals(0, mirror.sweepCalls);
        assertEquals("https://rutor.is", installer.mirror);
    }

    @Test
    public void mirrorAutoSweepsWhenSavedMirrorFails() {
        Store store = new Store(SavedRoute.mirror("https://rutor.info"));
        Mirror mirror = new Mirror();
        mirror.verifyResult = false;
        mirror.sweepResult = "https://rutor.is";
        Installer installer = new Installer();

        StartupNetworkCheck.Result result = run(MIRROR_AUTO_HTTP, store, new Pinned(),
                mirror, installer, CancelToken.NONE, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.READY, result);
        assertEquals(1, mirror.verifyCalls);
        assertEquals(1, mirror.sweepCalls);
        assertEquals("https://rutor.is", installer.mirror);
    }

    @Test
    public void proxyAutoWithoutResultReportsProxyFailure() {
        Mirror mirror = new Mirror();

        StartupNetworkCheck.Result result = run(MIRROR_AUTO_HTTP, new Store(null),
                new Pinned(), mirror, new Installer(), CancelToken.NONE, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.PROXY_UNREACHABLE, result);
        assertEquals(1, mirror.sweepCalls);
    }

    @Test
    public void directAutoWithoutResultReportsDirectFailure() {
        Mirror mirror = new Mirror();

        StartupNetworkCheck.Result result = run(MIRROR_AUTO_DIRECT, new Store(null),
                new Pinned(), mirror, new Installer(), CancelToken.NONE, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.DIRECT_UNREACHABLE, result);
        assertEquals(1, mirror.sweepCalls);
    }

    @Test
    public void fixedMirrorIsTheOnlyCandidate() {
        Store store = new Store(SavedRoute.mirror("https://rutor.info"));
        Mirror mirror = new Mirror();
        mirror.verifyResult = true;
        Installer installer = new Installer();

        StartupNetworkCheck.Result result = run(MIRROR_FIXED_HTTP, store, new Pinned(),
                mirror, installer, CancelToken.NONE, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.READY, result);
        assertEquals(1, mirror.verifyCalls);
        assertEquals(0, mirror.sweepCalls);
        assertEquals("https://rutor.is", installer.mirror);
    }

    @Test
    public void fixedMirrorFailureDoesNotSweep() {
        Mirror mirror = new Mirror();
        mirror.verifyResult = false;
        Installer installer = new Installer();

        StartupNetworkCheck.Result result = run(MIRROR_FIXED_HTTP, new Store(null),
                new Pinned(), mirror, installer, CancelToken.NONE, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.MIRROR_UNREACHABLE, result);
        assertEquals(0, mirror.sweepCalls);
        assertNull(installer.mirror);
    }

    @Test
    public void directFixedMirrorUsesTheSameSingleCandidatePath() {
        Mirror mirror = new Mirror();
        mirror.verifyResult = true;
        Installer installer = new Installer();

        StartupNetworkCheck.Result result = run(MIRROR_FIXED_DIRECT, new Store(null),
                new Pinned(), mirror, installer, CancelToken.NONE, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.READY, result);
        assertEquals(1, mirror.verifyCalls);
        assertEquals(0, mirror.sweepCalls);
        assertEquals("https://rutor.is", installer.mirror);
    }

    @Test
    public void directFixedMirrorFailureDoesNotSweep() {
        Mirror mirror = new Mirror();
        mirror.verifyResult = false;

        StartupNetworkCheck.Result result = run(MIRROR_FIXED_DIRECT, new Store(null),
                new Pinned(), mirror, new Installer(), CancelToken.NONE, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.MIRROR_UNREACHABLE, result);
        assertEquals(0, mirror.sweepCalls);
    }

    @Test
    public void successAfterCancellationIsIgnoredForTheSavedPinnedRoute() throws Exception {
        MirrorProber.Choice saved = choice("https://a.test", "192.0.2.20");
        Store store = new Store(SavedRoute.pinned(saved));
        Pinned pinned = new Pinned();
        pinned.verifyResult = true;
        AtomicBoolean cancelled = new AtomicBoolean();
        pinned.onVerify = () -> cancelled.set(true);
        Installer installer = new Installer();

        StartupNetworkCheck.Result result = run(AUTOMATIC, store, pinned, new Mirror(),
                installer, cancelled::get, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.CANCELLED, result);
        assertNull(installer.pinnedChoice);
        assertNull(store.savedChoice);
    }

    @Test
    public void successAfterCancellationIsIgnoredForThePinnedSweep() {
        Pinned pinned = new Pinned();
        pinned.sweepResult = choiceUnchecked("https://a.test", "192.0.2.21");
        AtomicBoolean cancelled = new AtomicBoolean();
        pinned.onSweep = () -> cancelled.set(true);
        Installer installer = new Installer();

        StartupNetworkCheck.Result result = run(AUTOMATIC, new Store(null), pinned,
                new Mirror(), installer, cancelled::get, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.CANCELLED, result);
        assertNull(installer.pinnedChoice);
    }

    @Test
    public void successAfterCancellationIsIgnoredForTheFixedMirror() {
        Mirror mirror = new Mirror();
        mirror.verifyResult = true;
        AtomicBoolean cancelled = new AtomicBoolean();
        mirror.onVerify = () -> cancelled.set(true);
        Installer installer = new Installer();

        StartupNetworkCheck.Result result = run(MIRROR_FIXED_DIRECT, new Store(null),
                new Pinned(), mirror, installer, cancelled::get, new ArrayList<>());

        assertEquals(StartupNetworkCheck.Result.CANCELLED, result);
        assertNull(installer.mirror);
    }

    @Test
    public void phasesDescribeTheChosenPath() {
        List<StartupNetworkCheck.Phase> phases = new ArrayList<>();
        Pinned pinned = new Pinned();
        pinned.sweepResult = choiceUnchecked("https://a.test", "192.0.2.3");

        run(AUTOMATIC, new Store(null), pinned, new Mirror(), new Installer(),
                CancelToken.NONE, phases);
        assertEquals(Arrays.asList(StartupNetworkCheck.Phase.SEARCH), phases);

        List<StartupNetworkCheck.Phase> saved = new ArrayList<>();
        Store savedStore = new Store(
                SavedRoute.pinned(choiceUnchecked("https://a.test", "192.0.2.4")));
        Pinned savedPinned = new Pinned();
        savedPinned.verifyResult = true;
        run(AUTOMATIC, savedStore, savedPinned, new Mirror(), new Installer(),
                CancelToken.NONE, saved);
        assertEquals(Arrays.asList(StartupNetworkCheck.Phase.SAVED), saved);

        List<StartupNetworkCheck.Phase> proxy = new ArrayList<>();
        run(MIRROR_AUTO_HTTP, new Store(null), new Pinned(), new Mirror(),
                new Installer(), CancelToken.NONE, proxy);
        assertEquals(Arrays.asList(StartupNetworkCheck.Phase.PROXY), proxy);

        List<StartupNetworkCheck.Phase> direct = new ArrayList<>();
        run(MIRROR_AUTO_DIRECT, new Store(null), new Pinned(), new Mirror(),
                new Installer(), CancelToken.NONE, direct);
        assertEquals(Arrays.asList(StartupNetworkCheck.Phase.DIRECT), direct);
    }

    private static StartupNetworkCheck.Result run(
            NetworkSettings.Config config, Store store, Pinned pinned, Mirror mirror,
            Installer installer, CancelToken cancel,
            List<StartupNetworkCheck.Phase> phases) {
        return new StartupNetworkCheck(config, store, pinned, mirror, installer,
                BASES, 1000, cancel, ProbeProgress.NONE, phases::add).run();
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
        private final SavedRoute loaded;
        private SavedRoute savedChoice;
        private String savedMirror;

        Store(SavedRoute loaded) {
            this.loaded = loaded;
        }

        @Override
        public SavedRoute load(NetworkSettings.Config config) {
            return loaded;
        }

        @Override
        public void savePinned(MirrorProber.Choice choice) {
            savedChoice = SavedRoute.pinned(choice);
        }

        @Override
        public void saveMirror(String mirror) {
            savedMirror = mirror;
        }

        @Override
        public void clear() {
        }
    }

    private static final class Pinned implements StartupNetworkCheck.PinnedProbe {
        boolean verifyResult;
        int verifyCalls;
        int sweepCalls;
        MirrorProber.Choice sweepResult;
        Runnable onVerify = () -> {
        };
        Runnable onSweep = () -> {
        };

        @Override
        public boolean verify(MirrorProber.Choice choice, int timeoutMs) {
            verifyCalls++;
            onVerify.run();
            return verifyResult;
        }

        @Override
        public MirrorProber.Choice sweep(Set<MirrorProber.Choice> excluded,
                                         CancelToken cancel, ProbeProgress progress) {
            sweepCalls++;
            onSweep.run();
            return sweepResult;
        }
    }

    private static final class Mirror implements StartupNetworkCheck.MirrorProbe {
        boolean verifyResult;
        int verifyCalls;
        int sweepCalls;
        String sweepResult;
        Runnable onVerify = () -> {
        };
        Runnable onSweep = () -> {
        };

        @Override
        public boolean verify(String baseUrl, int timeoutMs) {
            verifyCalls++;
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
        MirrorProber.Choice pinnedChoice;
        String mirror;

        @Override
        public void installPinned(MirrorProber.Choice choice) {
            pinnedChoice = choice;
        }

        @Override
        public void installMirror(String baseUrl) {
            mirror = baseUrl;
        }
    }
}
