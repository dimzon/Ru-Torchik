package com.github.dimzon.rutorushka.tv.data;

import java.io.File;
import java.io.IOException;
import java.util.Map;

/** High-level GitHub access used by UpdateChecker; tests inject a fake implementation. */
public interface UpdateAccess {
    FetchResult fetch(String url, Map<String, String> headers, int timeoutMs) throws IOException;

    void download(String url, Map<String, String> headers, int timeoutMs, File target,
                  Runnable onDownloading,
                  UpdateChecker.ProgressListener listener) throws IOException;

    final class FetchResult {
        public final int code;
        public final String body;

        public FetchResult(int code, String body) {
            this.code = code;
            this.body = body == null ? "" : body;
        }
    }
}
