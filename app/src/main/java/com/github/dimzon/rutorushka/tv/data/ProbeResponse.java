package com.github.dimzon.rutorushka.tv.data;

/** Transport-level probe result; catalog validation is a separate concern. */
public final class ProbeResponse {
    public final int code;
    public final String body;

    public ProbeResponse(int code, String body) {
        this.code = code;
        this.body = body == null ? "" : body;
    }

    public boolean isSuccessful() {
        return code >= 200 && code < 300;
    }
}
