package com.github.dimzon.rutorushka.tv.data;

import java.net.InetAddress;
import java.util.Map;

/** One GitHub request with an optional pinned address and KVN transport. */
public final class HttpRequest {
    public final String url;
    public final Map<String, String> headers;
    public final int timeoutMs;
    public final InetAddress address;
    public final boolean kvn;

    public HttpRequest(String url, Map<String, String> headers, int timeoutMs,
                       InetAddress address, boolean kvn) {
        this.url = url;
        this.headers = headers;
        this.timeoutMs = timeoutMs;
        this.address = address;
        this.kvn = kvn;
    }
}
