package com.github.dimzon.rutorushka.tv.kvn;

import android.content.Context;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okio.ByteString;

/** Local CONNECT proxy that rewrites the first TLS record before relaying it. */
public final class KvnProxy {

    private static final String TAG = "RutorRequests";
    private static final int CONNECT_TIMEOUT_MS = 10000;

    private static volatile KvnProxy instance;

    private final DohResolver resolver;
    private final Proxy proxy;
    private final Context context;
    private final String pinPrefix = "Kvn " + UUID.randomUUID() + " ";

    private KvnProxy(Context context) {
        this.context = context;
        resolver = new DohResolver(context);
        try {
            ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            proxy = new Proxy(Proxy.Type.HTTP,
                    new InetSocketAddress("127.0.0.1", server.getLocalPort()));
            Thread acceptor = new Thread(new Acceptor(server), "kvn-proxy-accept");
            acceptor.setDaemon(true);
            acceptor.start();
            Log.i(TAG, "Local proxy listening on " + server.getLocalPort());
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to start local proxy", exception);
        }
    }

    public static Proxy get(Context context) {
        return instance(context).proxy;
    }

    private static synchronized KvnProxy instance(Context context) {
        if (instance == null) {
            instance = new KvnProxy(context == null ? null : context.getApplicationContext());
        }
        return instance;
    }

    /** Supplies the address to this CONNECT tunnel while retaining the URL's TLS identity. */
    public static void pinTunnel(OkHttpClient.Builder builder, Context context,
                                 HttpUrl origin, InetAddress address) {
        KvnProxy local = instance(context);
        int scope = address instanceof Inet6Address ? ((Inet6Address) address).getScopeId() : 0;
        String pin = local.pinPrefix + ByteString.of(address.getAddress()).hex() + ":" + scope;
        // OkHttp includes the authenticator in its connection identity.
        builder.proxy(local.proxy).proxyAuthenticator((route, response) -> {
            HttpUrl url = response.request().url();
            if (!"OkHttp-Preemptive".equals(response.header("Proxy-Authenticate"))
                    || !origin.host().equals(url.host()) || origin.port() != url.port()
                    || !origin.scheme().equals(url.scheme())) {
                return null;
            }
            return response.request().newBuilder().header("Proxy-Authorization", pin).build();
        });
    }

    private InetAddress pinnedAddress(String headers) throws IOException {
        for (String line : headers.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon < 0 || !"Proxy-Authorization".equalsIgnoreCase(line.substring(0, colon))) {
                continue;
            }
            String pin = line.substring(colon + 1).trim();
            if (!pin.startsWith(pinPrefix)) {
                throw new IOException("Invalid tunnel authorization");
            }
            int separator = pin.lastIndexOf(':');
            try {
                byte[] bytes = ByteString.decodeHex(pin.substring(pinPrefix.length(), separator))
                        .toByteArray();
                int scope = Integer.parseInt(pin.substring(separator + 1));
                return scope == 0 ? InetAddress.getByAddress(bytes)
                        : Inet6Address.getByAddress(null, bytes, scope);
            } catch (IllegalArgumentException | IndexOutOfBoundsException exception) {
                throw new IOException("Invalid tunnel address", exception);
            }
        }
        return null;
    }

    private final class Acceptor implements Runnable {
        private final ServerSocket server;

        Acceptor(ServerSocket server) {
            this.server = server;
        }

        @Override
        public void run() {
            while (!server.isClosed()) {
                try {
                    Socket client = server.accept();
                    Thread worker = new Thread(new Session(client), "kvn-proxy-session");
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException exception) {
                    if (!server.isClosed()) {
                        Log.w(TAG, "Proxy accept failed: " + exception);
                    }
                }
            }
        }
    }

    private final class Session implements Runnable {
        private final Socket client;

        Session(Socket client) {
            this.client = client;
        }

        @Override
        public void run() {
            Socket target = null;
            try {
                client.setSoTimeout(CONNECT_TIMEOUT_MS);
                String requestLine = readLine(client.getInputStream());
                if (requestLine == null) {
                    return;
                }
                String[] words = requestLine.split(" ");
                if (words.length < 2) {
                    return;
                }
                String authority = words[1];
                int scheme = authority.indexOf("://");
                if (scheme >= 0) {
                    authority = authority.substring(scheme + 3);
                }
                int slash = authority.indexOf('/');
                if (slash >= 0) {
                    authority = authority.substring(0, slash);
                }
                int colon = authority.lastIndexOf(':');
                String host = colon > 0 ? authority.substring(0, colon) : authority;
                int port = 80;
                if (colon > 0) {
                    try {
                        port = Integer.parseInt(authority.substring(colon + 1));
                    } catch (NumberFormatException ignored) {
                        // Keep the default port for a malformed authority.
                    }
                }
                String headers = readHeaders(client.getInputStream());

                if ("CONNECT".equalsIgnoreCase(words[0])) {
                    InetAddress pinned = pinnedAddress(headers);
                    // An unpinned tunnel can start reading ClientHello while DNS resolves.
                    client.getOutputStream().write((
                            "HTTP/1.1 200 Connection Established\r\n"
                                    + "Content-Length: 0\r\n"
                                    + "Proxy-Agent: kvn\r\n"
                                    + "\r\n").getBytes("US-ASCII"));
                    client.getOutputStream().flush();
                    target = new Socket();
                    InetAddress address = pinned == null ? pickAddress(host) : pinned;
                    target.connect(new InetSocketAddress(address, port), CONNECT_TIMEOUT_MS);
                    relayWithRewrite(client, target);
                } else {
                    InetAddress address = pickAddress(host);
                    target = new Socket();
                    target.connect(new InetSocketAddress(address, port), CONNECT_TIMEOUT_MS);
                    String forwarded = requestLine + "\r\n" + headers + "\r\n";
                    target.getOutputStream().write(forwarded.getBytes("US-ASCII"));
                    target.getOutputStream().flush();
                    relay(client, target);
                }
            } catch (Exception exception) {
                Log.w(TAG, "Proxy session failed: " + exception);
            } finally {
                close(target);
                close(client);
            }
        }

        private InetAddress pickAddress(String host) throws IOException {
            // The system resolver is fastest and returns the address this network
            // actually routes to. DoH and the static list are only fallbacks.
            List<InetAddress> addresses;
            try {
                addresses = new ArrayList<InetAddress>();
                for (InetAddress address : InetAddress.getAllByName(host)) {
                    addresses.add(address);
                }
            } catch (Exception ignored) {
                addresses = new ArrayList<InetAddress>();
            }
            if (addresses.isEmpty()) {
                addresses = com.github.dimzon.rutorushka.tv.data.KnownIps
                        .addressesFor(context, host);
            }
            if (addresses.isEmpty()) {
                addresses = resolver.resolve(host);
            }
            if (addresses.isEmpty()) {
                throw new IOException("No address for " + host);
            }
            for (InetAddress address : addresses) {
                if (address instanceof java.net.Inet4Address) {
                    return address;
                }
            }
            return addresses.get(0);
        }
    }

    private static void relayWithRewrite(Socket client, Socket target) throws IOException {
        InputStream fromClient = client.getInputStream();
        OutputStream toTarget = target.getOutputStream();
        byte[] head = new byte[5];
        readFully(fromClient, head);
        if ((head[0] & 0xFF) == 0x16 && (head[1] & 0xFF) == 0x03) {
            int length = ((head[3] & 0xFF) << 8) | (head[4] & 0xFF);
            byte[] body = new byte[length];
            readFully(fromClient, body);
            List<byte[]> parts = TlsFragmenter.fragment(head, body);
            int middle = parts.size() / 2;
            for (int i = 0; i < middle; i++) {
                toTarget.write(parts.get(i));
            }
            toTarget.flush();
            for (int i = middle; i < parts.size(); i++) {
                toTarget.write(parts.get(i));
            }
            toTarget.flush();
        } else {
            toTarget.write(head);
        }
        relay(client, target);
    }

    private static void relay(Socket client, Socket target) throws IOException {
        Pipe up = new Pipe(client.getInputStream(), target.getOutputStream(),
                "up", target);
        Pipe down = new Pipe(target.getInputStream(), client.getOutputStream(),
                "down", client);
        Thread upThread = new Thread(up, "kvn-proxy-up");
        Thread downThread = new Thread(down, "kvn-proxy-down");
        upThread.setDaemon(true);
        downThread.setDaemon(true);
        upThread.start();
        downThread.start();
        try {
            upThread.join();
            downThread.join();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class Pipe implements Runnable {
        private final InputStream input;
        private final OutputStream output;
        private final String direction;
        private final Socket outputSocket;

        Pipe(InputStream input, OutputStream output, String direction,
             Socket outputSocket) {
            this.input = input;
            this.output = output;
            this.direction = direction;
            this.outputSocket = outputSocket;
        }

        @Override
        public void run() {
            byte[] buffer = new byte[8192];
            try {
                int read;
                while ((read = input.read(buffer)) != -1) {
                    output.write(buffer, 0, read);
                    output.flush();
                }
                // Only half-close the destination: the peer may still be sending its
                // response. Closing both sockets here used to truncate every reply.
                shutdownOutput(outputSocket);
            } catch (IOException exception) {
                Log.w(TAG, "Pipe " + direction + " failed: " + exception);
            } finally {
                close(outputSocket);
            }
        }
    }

    private static String readLine(InputStream input) throws IOException {
        StringBuilder line = new StringBuilder();
        int value;
        while ((value = input.read()) != -1) {
            if (value == '\n') {
                break;
            }
            if (value != '\r') {
                line.append((char) value);
            }
        }
        return line.length() == 0 ? null : line.toString();
    }

    private static String readHeaders(InputStream input) throws IOException {
        StringBuilder headers = new StringBuilder();
        while (true) {
            String line = readLine(input);
            if (line == null || line.isEmpty()) {
                return headers.toString();
            }
            headers.append(line).append("\r\n");
        }
    }

    private static void readFully(InputStream input, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = input.read(buffer, offset, buffer.length - offset);
            if (read < 0) {
                throw new IOException("Unexpected end of stream");
            }
            offset += read;
        }
    }

    private static void shutdownOutput(Socket socket) {
        try {
            socket.shutdownOutput();
        } catch (IOException ignored) {
            // The peer may already have closed the connection.
        }
    }

    private static void close(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Nothing else to do.
            }
        }
    }
}
