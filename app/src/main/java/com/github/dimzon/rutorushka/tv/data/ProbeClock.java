package com.github.dimzon.rutorushka.tv.data;

/** Monotonic clock seam; tests inject a fake clock to drive deadlines deterministically. */
public interface ProbeClock {
    long nanoTime();
}
