package com.github.dimzon.rutorushka.tv.data;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Minimal response wrapper so transports can be faked without OkHttp types. */
public final class HttpResponse implements Closeable {
    private final int code;
    private final String location;
    private final InputStream body;
    private final long contentLength;
    private final Closeable source;

    public HttpResponse(int code, String location, InputStream body,
                        long contentLength, Closeable source) {
        this.code = code;
        this.location = location;
        this.body = body;
        this.contentLength = contentLength;
        this.source = source;
    }

    public int code() {
        return code;
    }

    public String location() {
        return location;
    }

    public InputStream body() {
        return body;
    }

    public long contentLength() {
        return contentLength;
    }

    public boolean isRedirect() {
        return code >= 300 && code < 400 && location != null;
    }

    public String readText() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = body.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    @Override
    public void close() throws IOException {
        try {
            body.close();
        } finally {
            if (source != null) {
                source.close();
            }
        }
    }
}
