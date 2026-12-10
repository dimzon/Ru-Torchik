package com.github.dimzon.rutorushka.tv.data;

import java.net.InetAddress;
import java.util.List;

/** Supplies fallback seed addresses for a GitHub host. */
public interface SeedSource {
    List<InetAddress> seeds(String host);
}
