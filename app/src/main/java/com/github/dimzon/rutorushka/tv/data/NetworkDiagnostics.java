package com.github.dimzon.rutorushka.tv.data;

import java.net.URI;
import java.util.Collections;
import java.util.List;

/**
 * Pure manual-diagnostic policy. Stops at the first working route, saves/installs it
 * only when the tested configuration is already active, and reports one aggregate row.
 */
public final class NetworkDiagnostics {

    public enum Status { SUCCESS, FAILURE, CANCELLED }

    public static final class Attempt {
        public final String label;
        public final boolean success;
        public final String detail;

        Attempt(String label, boolean success, String detail) {
            this.label = label;
            this.success = success;
            this.detail = detail == null ? "" : detail;
        }
    }

    public static final class Result {
        public final Status status;
        public final List<Attempt> attempts;
        public final SavedRoute route;

        Result(Status status, List<Attempt> attempts, SavedRoute route) {
            this.status = status;
            this.attempts = attempts;
            this.route = route;
        }
    }

    private NetworkDiagnostics() {
    }

    public static Result run(NetworkSettings.Config candidate, boolean candidateIsActive,
                             StartupNetworkCheck.PinnedProbe pinned,
                             StartupNetworkCheck.MirrorProbe mirror,
                             List<String> mirrorBases, RouteStore store,
                             StartupNetworkCheck.RouteInstaller installer,
                             int verifyTimeoutMs, CancelToken cancel,
                             ProbeProgress progress) {
        if (candidate.mode == NetworkSettings.NetworkMode.OFF) {
            MirrorProber.Choice choice = pinned.sweep(
                    Collections.<MirrorProber.Choice>emptySet(), cancel, progress);
            if (choice == null) {
                return cancelled(cancel)
                        ? cancelledResult() : failure("automatic", "");
            }
            if (cancelled(cancel)) {
                return cancelledResult();
            }
            if (candidateIsActive) {
                store.savePinned(choice);
                installer.installPinned(choice);
            }
            return success("automatic", choice.toString(), SavedRoute.pinned(choice));
        }

        List<String> bases = mirrorBases == null
                ? Collections.<String>emptyList() : mirrorBases;
        if (!isAuto(candidate.preferredMirror)) {
            String baseUrl = candidate.preferredMirror;
            boolean available = mirror.verify(baseUrl, verifyTimeoutMs);
            if (!available) {
                return cancelled(cancel)
                        ? cancelledResult() : failure(hostOf(baseUrl), baseUrl);
            }
            if (cancelled(cancel)) {
                return cancelledResult();
            }
            if (candidateIsActive) {
                store.saveMirror(baseUrl);
                installer.installMirror(baseUrl);
            }
            return success(hostOf(baseUrl), baseUrl, SavedRoute.mirror(baseUrl));
        }

        String selected = mirror.sweep(bases, cancel, progress);
        if (selected == null) {
            return cancelled(cancel)
                    ? cancelledResult() : failure("automatic", "");
        }
        if (cancelled(cancel)) {
            return cancelledResult();
        }
        if (candidateIsActive) {
            store.saveMirror(selected);
            installer.installMirror(selected);
        }
        return success(hostOf(selected), selected, SavedRoute.mirror(selected));
    }

    private static Result success(String label, String detail, SavedRoute route) {
        return new Result(Status.SUCCESS,
                Collections.singletonList(new Attempt(label, true, detail)), route);
    }

    private static Result failure(String label, String detail) {
        return new Result(Status.FAILURE,
                Collections.singletonList(new Attempt(label, false, detail)), null);
    }

    private static Result cancelledResult() {
        return new Result(Status.CANCELLED,
                Collections.singletonList(new Attempt("automatic", false, "cancelled")), null);
    }

    private static boolean cancelled(CancelToken cancel) {
        return cancel != null && cancel.isCancelled();
    }

    private static boolean isAuto(String mirror) {
        return mirror == null || "auto".equalsIgnoreCase(mirror.trim());
    }

    static String hostOf(String url) {
        if (url == null || url.trim().isEmpty()) {
            return "";
        }
        try {
            String host = URI.create(url.trim()).getHost();
            return host == null ? url.trim() : host;
        } catch (RuntimeException exception) {
            return url.trim();
        }
    }
}
