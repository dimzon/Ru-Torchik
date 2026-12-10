package com.github.dimzon.rutorushka.tv.data;

/** A previously successful route: exact pinned choice or a mirror base URL. */
public final class SavedRoute {
    public enum Kind { PINNED, MIRROR }

    public final Kind kind;
    public final MirrorProber.Choice choice;
    public final String mirror;

    private SavedRoute(Kind kind, MirrorProber.Choice choice, String mirror) {
        this.kind = kind;
        this.choice = choice;
        this.mirror = mirror;
    }

    public static SavedRoute pinned(MirrorProber.Choice choice) {
        return new SavedRoute(Kind.PINNED, choice, null);
    }

    public static SavedRoute mirror(String mirror) {
        return new SavedRoute(Kind.MIRROR, null, mirror);
    }
}
