package com.github.dimzon.rutorushka.tv.data;

import java.io.IOException;
import java.net.InetAddress;
import java.util.List;

/** Pluggable host resolver so probe logic can be tested without the system DNS. */
public interface DnsResolver {
    List<InetAddress> resolve(String host) throws IOException;
}
