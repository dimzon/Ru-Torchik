package com.github.dimzon.rutorushka.tv.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class MirrorBaseProberTest {
    private static final CatalogValidator VALIDATOR =
            (body, url) -> body != null && body.contains("CATALOG");

    @Test
    public void verifyAcceptsTheCatalogAndRejectsStubs() {
        FakeTransport transport = new FakeTransport();
        transport.bodies.put("https://a.test", "CATALOG");
        MirrorBaseProber prober = new MirrorBaseProber(transport, VALIDATOR, 1000);

        assertTrue(prober.verify("https://a.test", 1000));
        assertEquals("https://a.test/browse/0/1/0/2", transport.calls.get(0));

        transport.bodies.put("https://b.test", "stub");
        assertFalse(prober.verify("https://b.test", 1000));
    }

    @Test
    public void verifyRejectsHttpErrorsAndIoFailures() {
        FakeTransport transport = new FakeTransport();
        transport.codes.put("https://a.test", 503);
        transport.bodies.put("https://a.test", "CATALOG");
        transport.failures.add("https://b.test");
        MirrorBaseProber prober = new MirrorBaseProber(transport, VALIDATOR, 1000);

        assertFalse(prober.verify("https://a.test", 1000));
        assertFalse(prober.verify("https://b.test", 1000));
    }

    @Test
    public void sweepStopsAtFirstWorkingBase() {
        FakeTransport transport = new FakeTransport();
        transport.bodies.put("https://b.test", "CATALOG");
        MirrorBaseProber prober = new MirrorBaseProber(transport, VALIDATOR, 1000);
        AtomicInteger progress = new AtomicInteger();

        String selected = prober.sweep(Arrays.asList(
                "https://a.test", "https://b.test", "https://c.test"),
                CancelToken.NONE, progress::set);

        assertEquals("https://b.test", selected);
        assertEquals(Arrays.asList(
                "https://a.test/browse/0/1/0/2", "https://b.test/browse/0/1/0/2"),
                transport.calls);
        assertEquals(2, progress.get());
    }

    @Test
    public void sweepReportsEveryFailedCandidate() {
        FakeTransport transport = new FakeTransport();
        MirrorBaseProber prober = new MirrorBaseProber(transport, VALIDATOR, 1000);
        List<Integer> progress = new ArrayList<>();

        String selected = prober.sweep(Arrays.asList(
                "https://a.test", "https://b.test"), CancelToken.NONE, progress::add);

        assertNull(selected);
        assertEquals(2, transport.calls.size());
        assertEquals(Arrays.asList(1, 2), progress);
    }

    @Test
    public void sweepStopsWhenCancelled() {
        FakeTransport transport = new FakeTransport();
        MirrorBaseProber prober = new MirrorBaseProber(transport, VALIDATOR, 1000);
        AtomicBoolean cancelled = new AtomicBoolean(true);

        String selected = prober.sweep(Arrays.asList("https://a.test"),
                cancelled::get, ProbeProgress.NONE);

        assertNull(selected);
        assertTrue(transport.calls.isEmpty());
    }

    @Test
    public void emptyBaseListFailsWithoutCalls() {
        FakeTransport transport = new FakeTransport();
        MirrorBaseProber prober = new MirrorBaseProber(transport, VALIDATOR, 1000);

        assertNull(prober.sweep(Collections.<String>emptyList(),
                CancelToken.NONE, ProbeProgress.NONE));
        assertTrue(transport.calls.isEmpty());
    }

    private static final class FakeTransport implements MirrorBaseProber.Transport {
        final Map<String, String> bodies = new HashMap<>();
        final Map<String, Integer> codes = new HashMap<>();
        final List<String> failures = new ArrayList<>();
        final List<String> calls = new ArrayList<>();

        @Override
        public ProbeResponse execute(String url, int timeoutMs) throws IOException {
            calls.add(url);
            String base = url.substring(0, url.length() - "/browse/0/1/0/2".length());
            if (failures.contains(base)) {
                throw new IOException("blocked");
            }
            int code = codes.containsKey(base) ? codes.get(base) : 200;
            return new ProbeResponse(code,
                    bodies.containsKey(base) ? bodies.get(base) : "");
        }
    }
}
