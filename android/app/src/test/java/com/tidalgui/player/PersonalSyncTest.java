package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;

import okhttp3.Request;
import okio.Buffer;

import static com.tidalgui.player.PersonalSync.Action;
import static org.junit.Assert.*;

public class PersonalSyncTest {
    private static final String CODE = "AB8K29PQ7TX3";

    private JSONObject status(String role) throws Exception {
        return new JSONObject().put("role", role).put("linked", !"unlinked".equals(role))
                .put("username", "alice").put("cloudOrigin", "https://cloud.example")
                .put("pending", 5).put("lastSync", 1800011223L).put("error", "");
    }

    private JSONObject body(Request request) throws Exception {
        Buffer buffer = new Buffer();
        request.body().writeTo(buffer);
        return new JSONObject(buffer.readUtf8());
    }

    @Test public void pairingUsesOnlyTheSelectedServerAndNoQueryCredentials() throws Exception {
        Request request = PersonalSync.request(ServerProfiles.HOME, "alice", "fixture-token", Action.LINK,
                " ab8k-29pQ 7TX3 ");
        assertEquals(ServerProfiles.HOME + "/account/personal-sync", request.url().toString());
        assertEquals("Bearer fixture-token", request.header("Authorization"));
        assertEquals("no-store", request.header("Cache-Control"));
        assertEquals("POST", request.method());
        assertFalse(PersonalSync.HTTP.followRedirects());
        assertFalse(PersonalSync.HTTP.followSslRedirects());
        assertFalse(PersonalSync.HTTP.retryOnConnectionFailure());
        JSONObject message = body(request);
        assertEquals(3, message.length());
        assertEquals("link", message.getString("action"));
        assertEquals("alice", message.getString("expectedUsername"));
        assertEquals(CODE, message.getString("code"));
    }

    @Test public void otherActionsCannotForwardCodesOrPeerAddresses() throws Exception {
        for (Action action : new Action[]{Action.STATUS, Action.ISSUE, Action.SYNC, Action.UNLINK}) {
            Request req = PersonalSync.request("https://my-cloud.example:8443", "alice", "test", action, CODE);
            assertEquals("https://my-cloud.example:8443/account/personal-sync", req.url().toString());
            JSONObject message = body(req);
            assertEquals(2, message.length());
            assertEquals(action.name().toLowerCase(java.util.Locale.ROOT), message.getString("action"));
            assertFalse(message.has("code"));
        }
    }

    @Test public void invalidPairingCodesOrMissingCredentialsNeverSend() throws Exception {
        for (String code : new String[]{"", null, "123456", "a9b8c7d6e5f4g", "AB8K+29PQ7TX3", "AB8K29PQ7TXß"})
            assertThrows(IOException.class, () ->
                    PersonalSync.request(ServerProfiles.HOME, "alice", "test", Action.LINK, code));
        assertThrows(IOException.class, () -> PersonalSync.request(ServerProfiles.HOME, "", "t", Action.STATUS, ""));
        assertThrows(IOException.class, () -> PersonalSync.request(ServerProfiles.HOME, "alice", "", Action.STATUS, ""));
    }

    @Test public void codeIsShownOnlyToSameAccountAndOnlyOnIssuance() throws Exception {
        JSONObject data = status("unlinked").put("code", CODE).put("expiresAt", 1800011823L);
        PersonalSync issue = new PersonalSync(data, "alice", Action.ISSUE);
        assertEquals(CODE, issue.code);
        assertEquals(1800011823L, issue.expiresAt);
        assertFalse(issue.linked);
        PersonalSync check = new PersonalSync(data, "alice", Action.STATUS);
        assertEquals("", check.code);
        assertEquals(0, check.expiresAt);
        assertThrows(IOException.class, () -> new PersonalSync(data, "bob", Action.ISSUE));
        assertThrows(IOException.class, () -> new PersonalSync(data.put("expiresAt", 0), "alice", Action.ISSUE));
    }

    @Test public void linkedRoleAndServerCapabilitiesDriveUi() throws Exception {
        PersonalSync home = new PersonalSync(status("home"), "alice", Action.LINK);
        assertTrue(home.linked && home.home);
        assertFalse(home.canLink || home.canIssue);
        assertEquals(5, home.pending);
        assertEquals(1800011223L, home.lastSync);
        assertEquals("https://cloud.example", home.cloudOrigin);
        PersonalSync cloud = new PersonalSync(status("cloud").put("error", "等待重新连接"), "alice", Action.STATUS);
        assertTrue(cloud.linked);
        assertFalse(cloud.home);
        assertEquals("等待重新连接", cloud.error);
        PersonalSync off = new PersonalSync(status("unlinked").put("canIssue", false), "alice", Action.UNLINK);
        assertFalse(off.canIssue);
        assertTrue(off.canLink);
        assertThrows(IOException.class, () -> new PersonalSync(status("cloud"), "alice", Action.LINK));
        assertThrows(IOException.class, () -> new PersonalSync(status("home"), "alice", Action.UNLINK));
        assertThrows(IOException.class, () -> new PersonalSync(status("unlinked").put("linked", true), "alice", Action.STATUS));
    }

    @Test public void legacyHomeHidesShortcutAndUnsupportedEndpointExplainsUpgrade() throws Exception {
        JSONObject data = new JSONObject();
        for (String key : new String[]{"archiveIds", "favoriteIds", "mix", "frequent", "favorites", "rediscover",
                "recent", "familiar", "explore"}) data.put(key, new JSONArray());
        assertFalse(new CloudPersonal.Home(data, null).personalSyncSupported);
        assertTrue(new CloudPersonal.Home(data.put("personalSyncSupported", true), null).personalSyncSupported);
        assertTrue(PersonalSync.problem(Action.STATUS, 404).contains("0.8.6"));
        assertTrue(PersonalSync.problem(Action.LINK, 400).contains("配对码"));
        assertTrue(PersonalSync.problem(Action.SYNC, 429).contains("稍后"));
    }
}
