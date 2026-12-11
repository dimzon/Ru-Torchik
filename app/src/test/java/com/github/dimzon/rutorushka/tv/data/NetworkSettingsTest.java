package com.github.dimzon.rutorushka.tv.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertNotNull;

import org.junit.Test;

public class NetworkSettingsTest {
    @Test
    public void defaultsUseSystemDnsAutomaticBypassAndAutomaticMirror() {
        NetworkSettings.Config config = NetworkSettings.defaults();
        assertEquals(NetworkSettings.DnsProvider.SYSTEM, config.dnsProvider);
        assertEquals(NetworkSettings.NetworkMode.OFF, config.mode);
        assertEquals("auto", config.preferredMirror);
        assertFalse(config.trustAllTls);
        assertEquals("ads.x5.ru, 4pda.to", config.autoSni);
    }

    @Test
    public void legacyOffValueRemainsTheAutomaticBypass() {
        assertEquals(NetworkSettings.NetworkMode.OFF,
                NetworkSettings.NetworkMode.valueOf("OFF"));
        assertEquals(NetworkSettings.NetworkMode.DIRECT,
                NetworkSettings.NetworkMode.valueOf("DIRECT"));
    }

    @Test
    public void customDnsRequiresValidPrimaryAndOptionalSecondary() {
        NetworkSettings.Config valid = new NetworkSettings.Builder()
                .dnsProvider(NetworkSettings.DnsProvider.CUSTOM)
                .customDnsPrimary("1.1.1.1")
                .customDnsSecondary("2001:4860:4860::8888")
                .build();
        assertNull(NetworkSettings.validate(valid));

        NetworkSettings.Config invalid = valid.toBuilder()
                .customDnsPrimary("not-an-ip")
                .build();
        assertNotNull(NetworkSettings.validate(invalid));
    }

    @Test
    public void proxyCredentialsMustBeSuppliedTogether() {
        NetworkSettings.Config usernameOnly = new NetworkSettings.Builder()
                .mode(NetworkSettings.NetworkMode.HTTP)
                .proxyHost("proxy.example")
                .proxyPort(8080)
                .proxyUsername("user")
                .build();
        assertNotNull(NetworkSettings.validate(usernameOnly));

        NetworkSettings.Config passwordOnly = usernameOnly.toBuilder()
                .proxyUsername("")
                .proxyPassword("secret")
                .build();
        assertNotNull(NetworkSettings.validate(passwordOnly));

        NetworkSettings.Config both = passwordOnly.toBuilder()
                .proxyUsername("user")
                .build();
        assertNull(NetworkSettings.validate(both));
    }

    @Test
    public void automaticAndDirectModesIgnoreHiddenProxyFields() {
        NetworkSettings.Config automatic = new NetworkSettings.Builder()
                .mode(NetworkSettings.NetworkMode.OFF)
                .proxyUsername("user")
                .build();
        assertNull(NetworkSettings.validate(automatic));

        NetworkSettings.Config direct = new NetworkSettings.Builder()
                .mode(NetworkSettings.NetworkMode.DIRECT)
                .proxyUsername("user")
                .proxyPort(70000)
                .build();
        assertNull(NetworkSettings.validate(direct));
    }

    @Test
    public void proxyPortMustBeInRange() {
        NetworkSettings.Config config = new NetworkSettings.Builder()
                .mode(NetworkSettings.NetworkMode.SOCKS)
                .proxyHost("127.0.0.1")
                .proxyPort(70000)
                .build();
        assertNotNull(NetworkSettings.validate(config));
    }
}
