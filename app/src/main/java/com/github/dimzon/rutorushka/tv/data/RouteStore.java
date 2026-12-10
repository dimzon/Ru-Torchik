package com.github.dimzon.rutorushka.tv.data;

import androidx.annotation.Nullable;

/** Persistence seam for the last working route; tests inject an in-memory implementation. */
public interface RouteStore {
    @Nullable
    SavedRoute load(NetworkSettings.Config config);

    void savePinned(MirrorProber.Choice choice);

    void saveMirror(String mirror);

    void clear();
}
