package com.github.dimzon.rutorushka.tv.data;

import java.io.IOException;
import java.net.InetAddress;
import java.util.List;

/** One labelled address source (system DNS, DoH server, or a test fake). */
public interface DnsSource {
    String label();

    List<InetAddress> resolve() throws IOException;
}
