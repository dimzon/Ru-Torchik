package com.github.dimzon.rutorushka.tv.data;

import java.io.IOException;
import java.util.List;

/** Verifies mirror base URLs through the configured client, stopping at the first success. */
public final class MirrorBaseProber {
    private static final String PROBE_PATH = "/browse/0/1/0/2";

    public interface Transport {
        ProbeResponse execute(String url, int timeoutMs) throws IOException;
    }

    private final Transport transport;
    private final CatalogValidator validator;
    private final int probeTimeoutMs;

    public MirrorBaseProber(Transport transport, CatalogValidator validator,
                            int probeTimeoutMs) {
        this.transport = transport;
        this.validator = validator;
        this.probeTimeoutMs = probeTimeoutMs;
    }

    public boolean verify(String baseUrl, int timeoutMs) {
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            return false;
        }
        String url = trimTrailingSlash(baseUrl.trim()) + PROBE_PATH;
        try {
            ProbeResponse response = transport.execute(url, timeoutMs);
            return response != null && response.isSuccessful()
                    && validator.isCatalog(response.body, url);
        } catch (IOException | RuntimeException exception) {
            return false;
        }
    }

    public String sweep(List<String> bases, CancelToken cancel, ProbeProgress progress) {
        if (bases == null || bases.isEmpty()) {
            return null;
        }
        int done = 0;
        for (String baseUrl : bases) {
            if (cancel != null && cancel.isCancelled()) {
                return null;
            }
            done++;
            if (verify(baseUrl, probeTimeoutMs)) {
                if (progress != null) {
                    progress.onProgress(done);
                }
                return baseUrl;
            }
            if (progress != null) {
                progress.onProgress(done);
            }
        }
        return null;
    }

    private static String trimTrailingSlash(String value) {
        String result = value;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
