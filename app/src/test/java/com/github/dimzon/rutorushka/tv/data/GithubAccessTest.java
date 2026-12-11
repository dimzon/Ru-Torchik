package com.github.dimzon.rutorushka.tv.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public class GithubAccessTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void directRouteIsTriedFirst() throws Exception {
        FakeHttp http = new FakeHttp(request -> response(200, "ok"));
        GithubAccess access = access(http, host -> Collections.emptyList(),
                host -> Collections.emptyList(), false);

        UpdateAccess.FetchResult result = access.fetch(
                "https://api.github.com/repos/x/releases/latest",
                Collections.<String, String>emptyMap(), 1000);

        assertEquals(200, result.code);
        assertEquals("ok", result.body);
        assertEquals(1, http.requests.size());
        assertNull(http.requests.get(0).address);
    }

    @Test
    public void directFailureFallsBackToPinnedAddress() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.1");
        FakeHttp http = new FakeHttp(request -> {
            if (request.address == null) {
                throw new IOException("direct blocked");
            }
            return response(200, "pinned");
        });
        GithubAccess access = access(http, host -> Collections.singletonList(address),
                host -> Collections.emptyList(), false);

        UpdateAccess.FetchResult result = access.fetch("https://github.com/x",
                Collections.<String, String>emptyMap(), 1000);

        assertEquals("pinned", result.body);
        assertEquals(2, http.requests.size());
        assertNotNull(http.requests.get(1).address);
    }

    @Test
    public void pinnedFailureFallsBackToSni() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.2");
        FakeHttp http = new FakeHttp(request -> {
            if (request.sniHost != null) {
                return response(200, "sni");
            }
            throw new IOException("blocked");
        });
        GithubAccess access = access(http, host -> Collections.singletonList(address),
                host -> Collections.emptyList(), false, true,
                Collections.singletonList("a.test"));

        UpdateAccess.FetchResult result = access.fetch("https://api.github.com/x",
                Collections.<String, String>emptyMap(), 1000);

        assertEquals("sni", result.body);
        assertEquals("a.test", http.requests.get(2).sniHost);
    }

    @Test
    public void directModePinFailureNeverFallsBackToSni() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.20");
        FakeHttp http = new FakeHttp(request -> {
            if (request.sniHost != null) {
                return response(200, "sni");
            }
            throw new IOException("blocked");
        });
        GithubAccess access = access(http, host -> Collections.singletonList(address),
                host -> Collections.emptyList(), false, false);

        try {
            access.fetch("https://api.github.com/x",
                    Collections.<String, String>emptyMap(), 1000);
            fail("Expected direct failure");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().startsWith("blocked"));
        }

        assertEquals(2, http.requests.size());
    }

    @Test
    public void automaticModeStillUsesSniAfterPinFailure() throws Exception {
        InetAddress address = InetAddress.getByName("192.0.2.21");
        FakeHttp http = new FakeHttp(request -> {
            if (request.sniHost != null) {
                return response(200, "sni");
            }
            throw new IOException("blocked");
        });
        GithubAccess access = access(http, host -> Collections.singletonList(address),
                host -> Collections.emptyList(), false, true,
                Collections.singletonList("a.test"));

        UpdateAccess.FetchResult result = access.fetch("https://api.github.com/x",
                Collections.<String, String>emptyMap(), 1000);

        assertEquals("sni", result.body);
        assertEquals("a.test", http.requests.get(2).sniHost);
    }

    @Test
    public void proxyModeUsesOnlyTheConfiguredProxy() throws Exception {
        FakeHttp http = new FakeHttp(request -> response(200, "proxy"));
        GithubAccess access = access(http, host -> {
            throw new AssertionError("resolver must not run through a proxy");
        }, host -> {
            throw new AssertionError("seeds must not run through a proxy");
        }, true);

        UpdateAccess.FetchResult result = access.fetch("https://github.com/x",
                Collections.<String, String>emptyMap(), 1000);

        assertEquals("proxy", result.body);
        assertEquals(1, http.requests.size());
        assertNull(http.requests.get(0).address);
    }

    @Test
    public void redirectResolvesTheNextHostRoute() throws Exception {
        InetAddress github = InetAddress.getByName("192.0.2.3");
        InetAddress cdn = InetAddress.getByName("192.0.2.4");
        List<String> resolvedHosts = new ArrayList<>();
        FakeHttp http = new FakeHttp(request -> {
            if (request.url.contains("github.com")) {
                return redirect("https://release-assets.githubusercontent.com/file.apk");
            }
            return response(200, "apk");
        });
        GithubAccess access = access(http, host -> {
            resolvedHosts.add(host);
            return Collections.singletonList(
                    host.contains("release-assets") ? cdn : github);
        }, host -> Collections.emptyList(), false);

        UpdateAccess.FetchResult result = access.fetch(
                "https://github.com/dimzon/Ru-Torchik/releases/download/v1/file.apk",
                Collections.<String, String>emptyMap(), 1000);

        assertEquals("apk", result.body);
        assertTrue(resolvedHosts.contains("github.com"));
        assertTrue(resolvedHosts.contains("release-assets.githubusercontent.com"));
        assertEquals(2, http.requests.size());
    }

    @Test
    public void redirectLoopIsRejected() {
        FakeHttp http = new FakeHttp(request -> redirect(request.url));
        GithubAccess access = access(http, host -> Collections.emptyList(),
                host -> Collections.emptyList(), false);
        try {
            access.fetch("https://github.com/x",
                    Collections.<String, String>emptyMap(), 1000);
            fail("Expected redirect failure");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("too many redirects"));
        }
    }

    @Test
    public void httpErrorIsReturnedForTheCallerToDecide() throws Exception {
        FakeHttp http = new FakeHttp(request -> response(403, "rate limited"));
        GithubAccess access = access(http, host -> Collections.emptyList(),
                host -> Collections.emptyList(), false);

        UpdateAccess.FetchResult result = access.fetch("https://api.github.com/x",
                Collections.<String, String>emptyMap(), 1000);

        assertEquals(403, result.code);
        assertEquals("rate limited", result.body);
    }

    @Test
    public void downloadWritesBytesAndReportsProgress() throws Exception {
        byte[] payload = "apk-data".getBytes(StandardCharsets.UTF_8);
        FakeHttp http = new FakeHttp(request -> response(200, payload));
        GithubAccess access = access(http, host -> Collections.emptyList(),
                host -> Collections.emptyList(), false);
        File target = folder.newFile("update.apk.part");
        AtomicBoolean started = new AtomicBoolean();
        List<Integer> progress = new ArrayList<>();

        access.download("https://github.com/x.apk",
                Collections.<String, String>emptyMap(), 1000, target,
                () -> started.set(true), progress::add);

        assertTrue(started.get());
        assertArrayEquals(payload, Files.readAllBytes(target.toPath()));
        assertTrue(progress.contains(100));
    }

    @Test
    public void downloadRejectsHttpErrors() throws Exception {
        FakeHttp http = new FakeHttp(request -> response(500, ""));
        GithubAccess access = access(http, host -> Collections.emptyList(),
                host -> Collections.emptyList(), false);
        File target = folder.newFile("update.apk.part");
        try {
            access.download("https://github.com/x.apk",
                    Collections.<String, String>emptyMap(), 1000, target, null, null);
            fail("Expected HTTP failure");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("HTTP 500"));
        }
    }

    @Test
    public void allRoutesFailWithTheLastIoException() {
        FakeHttp http = new FakeHttp(request -> {
            throw new IOException("blocked " + (request.sniHost != null ? "sni" : "direct"));
        });
        GithubAccess access = access(http, host -> {
            try {
                return Collections.singletonList(InetAddress.getByName("192.0.2.5"));
            } catch (Exception exception) {
                return Collections.emptyList();
            }
        }, host -> Collections.emptyList(), false);
        try {
            access.fetch("https://github.com/x", Collections.<String, String>emptyMap(), 1000);
            fail("Expected failure");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().startsWith("blocked"));
        }
    }

    private static GithubAccess access(GithubHttp http, HostResolver resolver,
                                       SeedSource seeds, boolean proxy) {
        return access(http, resolver, seeds, proxy, !proxy);
    }

    private static GithubAccess access(GithubHttp http, HostResolver resolver,
                                       SeedSource seeds, boolean proxy, boolean autoMode) {
        return access(http, resolver, seeds, proxy, autoMode,
                Collections.<String>emptyList());
    }

    private static GithubAccess access(GithubHttp http, HostResolver resolver,
                                       SeedSource seeds, boolean proxy, boolean autoMode,
                                       List<String> sniCandidates) {
        return new GithubAccess(http, resolver, seeds, proxy, autoMode, sniCandidates, message -> {
        });
    }

    private static HttpResponse response(int code, String body) {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        return response(code, bytes);
    }

    private static HttpResponse response(int code, byte[] body) {
        return new HttpResponse(code, null, new ByteArrayInputStream(body),
                body.length, null);
    }

    private static HttpResponse redirect(String location) {
        return new HttpResponse(302, location,
                new ByteArrayInputStream(new byte[0]), 0, null);
    }

    private static void assertArrayEquals(byte[] expected, byte[] actual) {
        org.junit.Assert.assertArrayEquals(expected, actual);
    }

    private interface Handler {
        HttpResponse handle(HttpRequest request) throws IOException;
    }

    private static final class FakeHttp implements GithubHttp {
        private final Handler handler;
        private final List<HttpRequest> requests = new ArrayList<>();

        FakeHttp(Handler handler) {
            this.handler = handler;
        }

        @Override
        public HttpResponse execute(HttpRequest request) throws IOException {
            requests.add(request);
            return handler.handle(request);
        }
    }
}
