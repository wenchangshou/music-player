package com.tidalgui.player;
import org.junit.Test;
import static org.junit.Assert.*;

public class HomeArtworkTest {
    @Test public void onlyActiveHomeCoverPathsAreAllowed() {
        String home = ServerProfiles.HOME;
        String url = home + "/artwork/m/fixture.jpg?v=2";
        assertTrue(TidalClient.homeArtwork(url, home));
        assertTrue(TidalClient.homeArtwork(home + "/api/artwork/-42", home));
        assertFalse(TidalClient.homeArtwork(url, ServerProfiles.STREAM));
        assertFalse(TidalClient.homeArtwork(home + "/api/stream/-42", home));
        assertFalse(TidalClient.homeArtwork(home + "@other.invalid/artwork/m/x.jpg", home));
        assertFalse(TidalClient.homeArtwork("http://home.wcs.icu:8881/artwork/m/x.jpg", home));
    }
}
