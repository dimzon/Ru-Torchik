package com.github.dimzon.rutorushka.tv.data;

/** Minimal log seam so network helpers can be tested without Android logging. */
public interface LogSink {
    void line(String message);

    LogSink NONE = message -> {
    };
}
