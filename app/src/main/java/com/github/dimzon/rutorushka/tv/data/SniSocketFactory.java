package com.github.dimzon.rutorushka.tv.data;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;

import javax.net.ssl.SSLSocketFactory;

/** SSL socket factory that presents a different SNI name while keeping the URL host intact. */
final class SniSocketFactory extends SSLSocketFactory {
    private final SSLSocketFactory delegate;
    private final String sniHost;

    SniSocketFactory(SSLSocketFactory delegate, String sniHost) {
        this.delegate = delegate;
        this.sniHost = sniHost;
    }

    private String host(String requested) {
        return sniHost == null || sniHost.trim().isEmpty() ? requested : sniHost.trim();
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket() throws IOException {
        return delegate.createSocket();
    }

    @Override
    public Socket createSocket(Socket socket, String host, int port, boolean autoClose)
            throws IOException {
        return delegate.createSocket(socket, host(host), port, autoClose);
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return delegate.createSocket(host(host), port);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
            throws IOException {
        return delegate.createSocket(host(host), port, localHost, localPort);
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return delegate.createSocket(host, port);
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress,
                               int localPort) throws IOException {
        return delegate.createSocket(address, port, localAddress, localPort);
    }
}
