package com.tidalgui.player;

import static org.junit.Assert.*;

import java.net.InetSocketAddress;
import java.net.Proxy;

import org.junit.Test;

public final class PlayerNetworkTest {
    @Test public void parsesHttpAndSocks5Endpoints() {
        Proxy http = PlayerNetwork.parse("http://192.168.16.10:8080");
        assertEquals(Proxy.Type.HTTP, http.type());
        assertEquals(8080, ((InetSocketAddress) http.address()).getPort());
        assertEquals(Proxy.Type.SOCKS, PlayerNetwork.parse("socks5://proxy.lan:1080").type());
        assertNull(PlayerNetwork.parse(""));
    }

    @Test public void distinguishesLocalTargetsFromPublicDestinations() {
        for (String local : new String[]{"192.168.16.98", "127.0.0.1", "nas.local", "nas",
                "[::1]", "[fd00::12]", "169.254.1.2"}) {
            assertTrue(local, PlayerNetwork.isLanHost(local));
        }
        for (String publicHost : new String[]{"api.tidal.com", "8.8.8.8", "172.32.1.2"}) {
            assertFalse(publicHost, PlayerNetwork.isLanHost(publicHost));
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsCredentialsInEndpoint() {
        PlayerNetwork.parse("http://user:secret@proxy.lan:8080");
    }
}
