package com.github.dimzon.rutorushka.tv.data;

import java.net.InetAddress;
import java.util.List;

/** Resolves a GitHub hostname; tests inject fixed answers. */
public interface HostResolver {
    List<InetAddress> resolve(String host);
}
