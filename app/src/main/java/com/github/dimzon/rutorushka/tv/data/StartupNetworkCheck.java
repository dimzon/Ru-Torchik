package com.github.dimzon.rutorushka.tv.data;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Pure startup policy: verify the saved route first, otherwise sweep until the first success.
 *
 * <p>Mode {@link NetworkSettings.NetworkMode#OFF} uses the automatic strategy sweep;
 * DIRECT/HTTP/SOCKS verify mirror base URLs through the client built for that mode.
 * All work is behind {@link PinnedProbe}, {@link MirrorProbe}, {@link RouteStore}
 * and {@link RouteInstaller}, so every branch is testable with fakes.
 */
public final class StartupNetworkCheck {

    public enum Phase { SAVED, SEARCH, DIRECT, PROXY }

    public enum Result {
        READY, NO_MIRROR, DIRECT_UNREACHABLE, PROXY_UNREACHABLE, MIRROR_UNREACHABLE, CANCELLED
    }

    public interface PinnedProbe {
        boolean verify(MirrorProber.Choice choice, int timeoutMs);

        MirrorProber.Choice sweep(Set<MirrorProber.Choice> excluded,
                                  CancelToken cancel, ProbeProgress progress);
    }

    public interface MirrorProbe {
        boolean verify(String baseUrl, int timeoutMs);

        String sweep(List<String> bases, CancelToken cancel, ProbeProgress progress);
    }

    public interface RouteInstaller {
        void installPinned(MirrorProber.Choice choice);

        void installMirror(String baseUrl);

        RouteInstaller NONE = new RouteInstaller() {
            @Override
            public void installPinned(MirrorProber.Choice choice) {
            }

            @Override
            public void installMirror(String baseUrl) {
            }
        };
    }

    public interface PhaseListener {
        void onPhase(Phase phase);
    }

    private final NetworkSettings.Config config;
    private final RouteStore store;
    private final PinnedProbe pinned;
    private final MirrorProbe mirror;
    private final RouteInstaller installer;
    private final List<String> mirrorBases;
    private final int verifyTimeoutMs;
    private final CancelToken cancel;
    private final ProbeProgress progress;
    private final PhaseListener phaseListener;

    public StartupNetworkCheck(NetworkSettings.Config config, RouteStore store,
                               PinnedProbe pinned, MirrorProbe mirror,
                               RouteInstaller installer, List<String> mirrorBases,
                               int verifyTimeoutMs, CancelToken cancel,
                               ProbeProgress progress, PhaseListener phaseListener) {
        this.config = config;
        this.store = store;
        this.pinned = pinned;
        this.mirror = mirror;
        this.installer = installer;
        this.mirrorBases = mirrorBases == null
                ? Collections.<String>emptyList() : mirrorBases;
        this.verifyTimeoutMs = verifyTimeoutMs;
        this.cancel = cancel == null ? CancelToken.NONE : cancel;
        this.progress = progress == null ? ProbeProgress.NONE : progress;
        this.phaseListener = phaseListener;
    }

    public Result run() {
        if (config.mode == NetworkSettings.NetworkMode.OFF) {
            return runPinned();
        }
        if (!isAuto(config.preferredMirror)) {
            return runFixedMirror(config.preferredMirror);
        }
        return runMirrorAuto();
    }

    private Result runPinned() {
        SavedRoute saved = store.load(config);
        if (saved != null && saved.kind == SavedRoute.Kind.PINNED && saved.choice != null) {
            phase(Phase.SAVED);
            if (cancelled()) {
                return Result.CANCELLED;
            }
            if (pinned.verify(saved.choice, verifyTimeoutMs)) {
                if (cancelled()) {
                    return Result.CANCELLED;
                }
                store.savePinned(saved.choice);
                installer.installPinned(saved.choice);
                return Result.READY;
            }
        }
        phase(Phase.SEARCH);
        if (cancelled()) {
            return Result.CANCELLED;
        }
        MirrorProber.Choice choice = pinned.sweep(
                Collections.<MirrorProber.Choice>emptySet(), cancel, progress);
        if (choice == null) {
            return cancelled() ? Result.CANCELLED : Result.NO_MIRROR;
        }
        if (cancelled()) {
            return Result.CANCELLED;
        }
        store.savePinned(choice);
        installer.installPinned(choice);
        return Result.READY;
    }

    private Result runFixedMirror(String baseUrl) {
        phase(mirrorPhase());
        if (cancelled()) {
            return Result.CANCELLED;
        }
        if (mirror.verify(baseUrl, verifyTimeoutMs)) {
            if (cancelled()) {
                return Result.CANCELLED;
            }
            store.saveMirror(baseUrl);
            installer.installMirror(baseUrl);
            return Result.READY;
        }
        return cancelled() ? Result.CANCELLED : Result.MIRROR_UNREACHABLE;
    }

    private Result runMirrorAuto() {
        SavedRoute saved = store.load(config);
        if (saved != null && saved.kind == SavedRoute.Kind.MIRROR && saved.mirror != null) {
            phase(Phase.SAVED);
            if (cancelled()) {
                return Result.CANCELLED;
            }
            if (mirror.verify(saved.mirror, verifyTimeoutMs)) {
                if (cancelled()) {
                    return Result.CANCELLED;
                }
                store.saveMirror(saved.mirror);
                installer.installMirror(saved.mirror);
                return Result.READY;
            }
        }
        phase(mirrorPhase());
        if (cancelled() || mirrorBases.isEmpty()) {
            return cancelled() ? Result.CANCELLED : mirrorFailure();
        }
        String selected = mirror.sweep(mirrorBases, cancel, progress);
        if (selected == null) {
            return cancelled() ? Result.CANCELLED : mirrorFailure();
        }
        if (cancelled()) {
            return Result.CANCELLED;
        }
        store.saveMirror(selected);
        installer.installMirror(selected);
        return Result.READY;
    }

    private Phase mirrorPhase() {
        return config.mode == NetworkSettings.NetworkMode.DIRECT
                ? Phase.DIRECT : Phase.PROXY;
    }

    private Result mirrorFailure() {
        return config.mode == NetworkSettings.NetworkMode.DIRECT
                ? Result.DIRECT_UNREACHABLE : Result.PROXY_UNREACHABLE;
    }

    private boolean cancelled() {
        return cancel.isCancelled();
    }

    private void phase(Phase phase) {
        if (phaseListener != null) {
            phaseListener.onPhase(phase);
        }
    }

    private static boolean isAuto(String mirror) {
        return mirror == null || "auto".equalsIgnoreCase(mirror.trim());
    }
}
