package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.Call;
import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * DNS-over-HTTPS resolver (RFC 8484 POST).
 *
 * The connection keeps the real resolver hostname in the URL and Host header,
 * but presents a neutral SNI. Both supported resolvers return a certificate
 * valid for the URL host even when SNI differs, so strict verification stays on.
 */
public final class DohResolver {

    private static final List<String> SERVERS = Collections.unmodifiableList(Arrays.asList(
            "https://cloudflare-dns.com/dns-query",
            "https://dns.google/dns-query"));
    private static final int TIMEOUT_MS = 5000;

    private final OkHttpClient client;

    private static final MediaType DNS_MESSAGE = MediaType.parse("application/dns-message");

    public DohResolver() {
        this(null);
    }

    public DohResolver(Context context) {
        client = buildClient(context);
    }

    private static OkHttpClient buildClient(Context context) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .dns(new BootstrapDns(context))
                .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        try {
            SSLContext sslContext = SSLContext.getInstance("TLS");
            X509TrustManager trustManager = MirrorTrustManager.platformManager();
            sslContext.init(null, new TrustManager[]{trustManager}, new SecureRandom());
            SSLSocketFactory factory = sslContext.getSocketFactory();
            builder.sslSocketFactory(new SniSocketFactory(factory, randomSni()), trustManager);
        } catch (Exception ignored) {
            // Fall back to the platform TLS setup with the real SNI.
        }
        return builder.build();
    }

    private static String randomSni() {
        String alphabet = "abcdefghijklmnopqrstuvwxyz0123456789";
        ThreadLocalRandom random = ThreadLocalRandom.current();
        StringBuilder label = new StringBuilder(14);
        for (int index = 0; index < 14; index++) {
            label.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return label.append(".by").toString();
    }

    public List<InetAddress> resolve(String host) {
        for (String server : SERVERS) {
            try (Response response = newQuery(server, host).execute()) {
                List<InetAddress> addresses = readAnswer(response);
                if (!addresses.isEmpty()) {
                    return addresses;
                }
            } catch (Exception e) {
                if (Boolean.getBoolean("doh.debug")) {
                    System.err.println("DoH " + server + " failed: " + e);
                }
            }
        }
        try {
            return system(host);
        } catch (UnknownHostException e) {
            return new ArrayList<InetAddress>();
        }
    }

    public static List<String> servers() {
        return SERVERS;
    }

    /** Builds one resolver request so discovery can schedule and cancel it independently. */
    public Call newQuery(String server, String host) throws IOException {
        Request request = new Request.Builder()
                .url(server)
                .post(RequestBody.create(DNS_MESSAGE, buildQuery(host)))
                .header("Accept", "application/dns-message")
                .build();
        return client.newCall(request);
    }

    public static List<InetAddress> readAnswer(Response response) throws IOException {
        if (response.code() != 200 || response.body() == null) {
            throw new IOException("Missing DoH answer (HTTP " + response.code() + ")");
        }
        return parseA(response.body().bytes());
    }

    static byte[] buildQuery(String host) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int id = new Random().nextInt(0x10000);
        out.write(id >> 8);
        out.write(id & 0xFF);
        out.write(0x01); // RD
        out.write(0x00);
        out.write(0x00);
        out.write(0x01); // QDCOUNT = 1
        out.write(0x00);
        out.write(0x00); // ANCOUNT
        out.write(0x00);
        out.write(0x00); // NSCOUNT
        out.write(0x00);
        out.write(0x00); // ARCOUNT

        String[] labels = host.toLowerCase().split("\\.");
        for (int i = 0; i < labels.length; i++) {
            if (labels[i].length() == 0) {
                continue;
            }
            byte[] label = labels[i].getBytes("US-ASCII");
            if (label.length > 63) {
                throw new IOException("DNS label too long");
            }
            out.write(label.length);
            out.write(label, 0, label.length);
        }
        out.write(0x00);
        out.write(0x00);
        out.write(0x01); // TYPE A
        out.write(0x00);
        out.write(0x01); // CLASS IN
        return out.toByteArray();
    }

    private static List<InetAddress> parseA(byte[] message) throws UnknownHostException {
        List<InetAddress> addresses = new ArrayList<InetAddress>();
        if (message.length < 12) {
            return addresses;
        }

        int questions = ((message[4] & 0xFF) << 8) | (message[5] & 0xFF);
        int answers = ((message[6] & 0xFF) << 8) | (message[7] & 0xFF);
        int pos = 12;
        for (int i = 0; i < questions; i++) {
            pos = skipName(message, pos) + 4;
        }

        for (int i = 0; i < answers && pos + 10 <= message.length; i++) {
            pos = skipName(message, pos);
            if (pos + 10 > message.length) {
                break;
            }
            int type = ((message[pos] & 0xFF) << 8) | (message[pos + 1] & 0xFF);
            int recordClass = ((message[pos + 2] & 0xFF) << 8) | (message[pos + 3] & 0xFF);
            int length = ((message[pos + 8] & 0xFF) << 8) | (message[pos + 9] & 0xFF);
            pos += 10;

            if (type == 1 && recordClass == 1 && length == 4 && pos + 4 <= message.length) {
                byte[] ip = new byte[4];
                System.arraycopy(message, pos, ip, 0, 4);
                addresses.add(InetAddress.getByAddress(ip));
            }
            pos += length;
        }
        return addresses;
    }

    private static int skipName(byte[] message, int pos) {
        while (pos < message.length) {
            int length = message[pos] & 0xFF;
            if (length == 0) {
                return pos + 1;
            }
            if ((length & 0xC0) == 0xC0) {
                return pos + 2;
            }
            pos += length + 1;
        }
        return pos;
    }

    private static List<InetAddress> system(String host) throws UnknownHostException {
        List<InetAddress> result = new ArrayList<InetAddress>();
        InetAddress[] found = InetAddress.getAllByName(host);
        for (int i = 0; i < found.length; i++) {
            result.add(found[i]);
        }
        return result;
    }

    /** Resolver IPs from the shared list, with built-in addresses as fallback. */
    private static final class BootstrapDns implements Dns {
        private final Context context;

        private BootstrapDns(Context context) {
            this.context = context;
        }

        @Override
        public List<InetAddress> lookup(String hostname) throws UnknownHostException {
            List<InetAddress> result = new ArrayList<InetAddress>();
            if (context != null) {
                result.addAll(KnownIps.addressesFor(context, hostname));
            }
            if (!result.isEmpty()) {
                return result;
            }
            if ("cloudflare-dns.com".equalsIgnoreCase(hostname)) {
                result.add(InetAddress.getByName("1.1.1.1"));
                result.add(InetAddress.getByName("1.0.0.1"));
                result.add(InetAddress.getByName("162.159.36.1"));
                result.add(InetAddress.getByName("162.159.46.1"));
                return result;
            }
            if ("dns.google".equalsIgnoreCase(hostname)) {
                result.add(InetAddress.getByName("8.8.8.8"));
                result.add(InetAddress.getByName("8.8.4.4"));
                return result;
            }
            InetAddress[] found = InetAddress.getAllByName(hostname);
            for (int i = 0; i < found.length; i++) {
                result.add(found[i]);
            }
            return result;
        }
    }
}
