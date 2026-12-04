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

    @Test public void classifiesAndRoutesPerScope() {
        assertEquals(PlayerNetwork.SCOPE_TIDAL, PlayerNetwork.classifyHost("api.tidal.com"));
        assertEquals(PlayerNetwork.SCOPE_TIDAL, PlayerNetwork.classifyHost("sp-ad-cf.audio.tidal.com"));
        assertEquals(PlayerNetwork.SCOPE_TIDAL, PlayerNetwork.classifyHost("resources.tidal.com"));
        assertEquals(PlayerNetwork.SCOPE_QOBUZ, PlayerNetwork.classifyHost("www.qobuz.com"));
        assertEquals(PlayerNetwork.SCOPE_QOBUZ, PlayerNetwork.classifyHost("streaming-qobuz-std.akamaized.net"));
        assertEquals(PlayerNetwork.SCOPE_NETEASE, PlayerNetwork.classifyHost("interface.music.163.com"));
        assertEquals(PlayerNetwork.SCOPE_NETEASE, PlayerNetwork.classifyHost("m801.music.126.net"));
        assertEquals(PlayerNetwork.SCOPE_LYRICS, PlayerNetwork.classifyHost("lrclib.net"));
        assertEquals(PlayerNetwork.SCOPE_OTHER, PlayerNetwork.classifyHost("api.openai.com"));

        // Example: TIDAL direct (false), Qobuz via proxy (true), NetEase/Lyrics/Other direct
        assertFalse(PlayerNetwork.shouldUseProxyForHost("api.tidal.com", null, false, true, false, false, false));
        assertFalse(PlayerNetwork.shouldUseProxyForHost("resources.tidal.com", null, false, true, false, false, false));
        assertTrue(PlayerNetwork.shouldUseProxyForHost("www.qobuz.com", null, false, true, false, false, false));
        assertTrue(PlayerNetwork.shouldUseProxyForHost("streaming-qobuz-std.akamaized.net", null, false, true, false, false, false));
        assertFalse(PlayerNetwork.shouldUseProxyForHost("music.163.com", null, false, true, false, false, false));
        assertFalse(PlayerNetwork.shouldUseProxyForHost("192.168.1.10", null, true, true, true, true, true));
    }
}
