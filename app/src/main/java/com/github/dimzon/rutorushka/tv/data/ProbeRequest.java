package com.github.dimzon.rutorushka.tv.data;

import java.net.InetAddress;

/** One concrete attempt: exact URL, exact address, stage and per-request timeout. */
public final class ProbeRequest {
    public final String url;
    public final InetAddress address;
    public final String stage;
    public final int timeoutMs;
    public final String sniHost;

    public ProbeRequest(String url, InetAddress address, String stage, int timeoutMs) {
        this(url, address, stage, timeoutMs, null);
    }

    public ProbeRequest(String url, InetAddress address, String stage, int timeoutMs,
                        String sniHost) {
        this.url = url;
        this.address = address;
        this.stage = stage;
        this.timeoutMs = timeoutMs;
        this.sniHost = sniHost;
    }
}
