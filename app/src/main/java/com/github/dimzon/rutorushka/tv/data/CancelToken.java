package com.github.dimzon.rutorushka.tv.data;

/** Cooperative cancellation shared by the probe engine and its callers. */
public interface CancelToken {
    boolean isCancelled();

    CancelToken NONE = () -> false;
}
