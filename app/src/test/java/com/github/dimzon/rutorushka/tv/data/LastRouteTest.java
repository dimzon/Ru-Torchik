package com.github.dimzon.rutorushka.tv.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.net.InetAddress;

public class LastRouteTest {
    @Test
    public void acceptsOnlyAddressLiterals() {
        assertTrue(LastRoute.isIpLiteral("192.0.2.1"));
        assertTrue(LastRoute.isIpLiteral("2a07:e01:3:12::1"));
        assertFalse(LastRoute.isIpLiteral("rutor.info"));
        assertFalse(LastRoute.isIpLiteral(""));
        assertFalse(LastRoute.isIpLiteral("999.1.1.1"));
    }

    @Test
    public void savedRouteKeepsItsKind() throws Exception {
        MirrorProber.Choice choice = new MirrorProber.Choice(
                "https://rutor.is", InetAddress.getByName("192.0.2.10"),
                MirrorProber.DIRECT_TLS, "rutor.is");

        SavedRoute pinned = SavedRoute.pinned(choice);
        SavedRoute mirror = SavedRoute.mirror("https://rutor.info");

        assertEquals(SavedRoute.Kind.PINNED, pinned.kind);
        assertEquals(choice, pinned.choice);
        assertEquals(SavedRoute.Kind.MIRROR, mirror.kind);
        assertEquals("https://rutor.info", mirror.mirror);
    }

    @Test
    public void networkConfigEqualityCoversEveryField() {
        NetworkSettings.Config base = new NetworkSettings.Builder()
                .dnsProvider(NetworkSettings.DnsProvider.SYSTEM)
                .mode(NetworkSettings.NetworkMode.OFF)
                .preferredMirror("auto")
                .build();
        NetworkSettings.Config same = base.toBuilder().build();
        NetworkSettings.Config different = base.toBuilder()
                .mode(NetworkSettings.NetworkMode.HTTP)
                .proxyHost("proxy.test")
                .build();

        assertEquals(base, same);
        assertEquals(base.hashCode(), same.hashCode());
        assertNotEquals(base, different);
    }
}
