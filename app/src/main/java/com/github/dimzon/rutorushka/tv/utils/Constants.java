package com.github.dimzon.rutorushka.tv.utils;

/** Shared application and direct-source constants. */
public final class Constants {
    /** Target host for every TLS catalog request; the Host header stays encrypted inside TLS. */
    public static final String RUTOR_HOST = "rutor.info";
    /** Used when the mirror list cannot be read; the real list lives in mirrors.json on the classpath. */
    public static final String DEFAULT_BASE_URL = "https://" + RUTOR_HOST;

    public static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; Android TV) AppleWebKit/537.36 Chrome/120 Safari/537.36";
    public static final String ANTIZAPRET_PROXY_HOST = "n.thenewone.lol";
    public static final int ANTIZAPRET_PROXY_PORT = 29976;
    public static final String POSTER_USER_AGENT = USER_AGENT;
    public static final int DIRECT_TIMEOUT_MS = 15000;
    public static final int PROBE_TIMEOUT_MS = 8000;

    public static final String TORRSERVE_PACKAGE = "ru.yourok.torrserve";

    private Constants() {
    }
}
