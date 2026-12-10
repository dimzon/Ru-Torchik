package com.github.dimzon.rutorushka.tv.data;

/** Receives the number of completed attempts so the UI can show live progress. */
public interface ProbeProgress {
    void onProgress(int done);

    ProbeProgress NONE = done -> {
    };
}
