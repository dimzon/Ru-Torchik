package com.github.dimzon.rutorushka.tv.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public class MirrorTransportTest {
    private static final String HOST = "mirror.invalid";
    private static final int IO_TIMEOUT_MS = 5000;
    private static final int TEST_TIMEOUT_MS = 20000;

    @Test(timeout = TEST_TIMEOUT_MS)
    public void parallelDirectCallsAndWorkingCallUseTheirOwnPins() throws Exception {
        ConnectionEvents connects = new ConnectionEvents();
        OkHttpClient client = client(connects, null);
        ExecutorService workers = workers();
        try (ServerSocket first = new ServerSocket(0, 1, loopback(1));
             ServerSocket second = new ServerSocket(first.getLocalPort(), 1, loopback(2))) {
            Call firstProbe = directCall(client, first, "/probe/first");
            Call secondProbe = directCall(client, second, "/probe/second");
            Future<String> firstResult = workers.submit(() -> body(firstProbe));
            Future<String> secondResult = workers.submit(() -> body(secondProbe));
            try (Socket firstPeer = accept(first); Socket secondPeer = accept(second)) {
                // Both requests must reach their own stub before either stub answers.
                assertRequest(firstPeer, "/probe/first");
                assertRequest(secondPeer, "/probe/second");
                respond(firstPeer, "200 OK", "", "first probe");
                respond(secondPeer, "200 OK", "Connection: close\r\n", "second probe");
                assertEquals("first probe", await(firstResult));
                assertEquals("second probe", await(secondResult));

                // Only the first probe's keep-alive socket is available for reuse.
                String baseUrl = httpUrl(second, "");
                MirrorProber.Choice selected = new MirrorProber.Choice(baseUrl,
                        second.getInetAddress(), MirrorProber.PLAIN_HTTP, HOST);
                RutorParser.SelectedSource source = new RutorParser.SelectedSource(
                        client, baseUrl, selected);
                Request request = new Request.Builder().url(baseUrl + "/work").build();
                Call work = source.newCall(null, request, IO_TIMEOUT_MS);
                Future<String> workResult = workers.submit(() -> body(work));
                try (Socket workPeer = accept(second)) {
                    assertRequest(workPeer, "/work");
                    respond(workPeer, "200 OK", "Connection: close\r\n", "second work");
                    assertEquals("second work", await(workResult));
                }
            }
        } finally {
            workers.shutdownNow();
            client.connectionPool().evictAll();
        }
        assertEquals(Arrays.asList(Proxy.Type.DIRECT, Proxy.Type.DIRECT, Proxy.Type.DIRECT),
                connects.proxyTypes);
    }

    @Test(timeout = TEST_TIMEOUT_MS)
    public void kvnTunnelSendsClientHelloToThePinnedAddress() throws Exception {
        InetAddress literal = loopback(1);
        ConnectionEvents connects = new ConnectionEvents();
        OkHttpClient client = client(connects, literal);
        ExecutorService workers = workers();
        try (ServerSocket unpinned = new ServerSocket(0, 1, literal);
             ServerSocket pinned = new ServerSocket(unpinned.getLocalPort(), 1, loopback(2))) {
            // A missing tunnel pin would still stay on loopback, but hit the other listener.
            Request request = new Request.Builder()
                    .url("https://" + literal.getHostAddress() + ":" + pinned.getLocalPort() + "/")
                    .build();
            MirrorProber.Choice route = new MirrorProber.Choice(request.url().toString(),
                    pinned.getInetAddress(), MirrorProber.KVN_TLS, request.url().host());
            RutorParser.SelectedSource source = new RutorParser.SelectedSource(
                    client, route.baseUrl, route);
            Call call = source.newCall(null, request, IO_TIMEOUT_MS);
            Future<IOException> stopped = workers.submit(() ->
                    assertThrows(IOException.class, () -> body(call)));
            try (Socket peer = accept(pinned)) {
                peer.setSoTimeout(IO_TIMEOUT_MS);
                DataInputStream tls = new DataInputStream(peer.getInputStream());
                assertEquals("TLS handshake record", 0x16, tls.readUnsignedByte());
                assertEquals("TLS major version", 3, tls.readUnsignedByte());
                tls.readUnsignedByte(); // Legacy record version minor byte.
                assertTrue("Non-empty TLS record", tls.readUnsignedShort() > 0);
                assertEquals("ClientHello handshake type", 0x01, tls.readUnsignedByte());
            }
            // The TCP stub deliberately closes without completing TLS.
            await(stopped);
        } finally {
            workers.shutdownNow();
            client.connectionPool().evictAll();
        }
        assertEquals(Collections.singletonList(Proxy.Type.HTTP), connects.proxyTypes);
    }

    @Test(timeout = TEST_TIMEOUT_MS)
    public void redirectToAnotherPortIsRejectedBeforeConnecting() throws Exception {
        ConnectionEvents connects = new ConnectionEvents();
        OkHttpClient client = client(connects, null);
        ExecutorService workers = workers();
        try (ServerSocket source = new ServerSocket(0, 1, loopback(1));
             ServerSocket other = new ServerSocket(0, 1, loopback(1))) {
            Call call = directCall(client, source, "/start");
            Future<IOException> rejected = workers.submit(() ->
                    assertThrows(IOException.class, () -> body(call)));
            try (Socket peer = accept(source)) {
                assertRequest(peer, "/start");
                respond(peer, "302 Found", "Location: " + httpUrl(other, "/elsewhere")
                        + "\r\nConnection: close\r\n", "");
                await(rejected);
            }
        } finally {
            workers.shutdownNow();
            client.connectionPool().evictAll();
        }
        assertEquals(Collections.singletonList(Proxy.Type.DIRECT), connects.proxyTypes);
    }

    private static OkHttpClient client(ConnectionEvents connects, InetAddress localProxy) {
        return new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(hostname -> {
                    if (localProxy != null && localProxy.getHostAddress().equals(hostname)) {
                        return Collections.singletonList(localProxy);
                    }
                    throw new AssertionError("Unexpected DNS lookup: " + hostname);
                })
                .retryOnConnectionFailure(false)
                .eventListener(connects)
                .build();
    }

    private static InetAddress loopback(int lastOctet) throws UnknownHostException {
        return InetAddress.getByAddress(new byte[]{127, 0, 0, (byte) lastOctet});
    }

    private static String httpUrl(ServerSocket listener, String path) {
        return "http://" + HOST + ":" + listener.getLocalPort() + path;
    }

    private static Call directCall(OkHttpClient client, ServerSocket listener, String path) {
        Request request = new Request.Builder().url(httpUrl(listener, path)).build();
        return NetworkClient.newMirrorCall(client, null, request, IO_TIMEOUT_MS,
                listener.getInetAddress(), false);
    }

    private static ExecutorService workers() {
        return Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "mirror-transport-test");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static <T> T await(Future<T> result) throws Exception {
        return result.get(IO_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private static String body(Call call) throws IOException {
        try (Response response = call.execute()) {
            assertEquals(200, response.code());
            return response.body().string();
        }
    }

    private static Socket accept(ServerSocket listener) throws IOException {
        listener.setSoTimeout(IO_TIMEOUT_MS);
        return listener.accept();
    }

    private static void assertRequest(Socket peer, String path) throws IOException {
        peer.setSoTimeout(IO_TIMEOUT_MS);
        BufferedReader reader = new BufferedReader(new InputStreamReader(peer.getInputStream(),
                StandardCharsets.US_ASCII));
        assertEquals("GET " + path + " HTTP/1.1", reader.readLine());
        String host = null;
        while (true) {
            String header = reader.readLine();
            assertNotNull("End of stream before HTTP headers", header);
            if (header.isEmpty()) {
                break;
            }
            if (header.regionMatches(true, 0, "Host:", 0, 5)) {
                host = header.substring(5).trim();
            }
        }
        assertEquals(HOST + ":" + peer.getLocalPort(), host);
    }

    private static void respond(Socket peer, String status, String headers, String content)
            throws IOException {
        byte[] body = content.getBytes(StandardCharsets.US_ASCII);
        OutputStream output = peer.getOutputStream();
        output.write(("HTTP/1.1 " + status + "\r\nContent-Length: " + body.length + "\r\n"
                + headers + "\r\n").getBytes(StandardCharsets.US_ASCII));
        output.write(body);
        output.flush();
    }

    private static final class ConnectionEvents extends EventListener {
        final List<Proxy.Type> proxyTypes = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void connectStart(Call call, InetSocketAddress address, Proxy proxy) {
            assertTrue("Non-loopback route: " + address,
                    address.getAddress() != null && address.getAddress().isLoopbackAddress());
            proxyTypes.add(proxy.type());
        }
    }
}
