package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class AiChatTest {
    private static TidalClient.Track track(long id, String title, String artist, String album) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", title)
                .put("artist", new JSONObject().put("name", artist))
                .put("album", new JSONObject().put("title", album)));
    }

    @Test public void parsesActionsAndCards() {
        AiChat.Reply r = AiChat.parse("好的```json\n{\"say\":\"去搜\",\"actions\":[{\"tool\":\"search_online\",\"args\":{\"query\":\"Radiohead\"}},"
                + "{\"tool\":\"rm_rf\",\"args\":{}}],\"show\":[\"r1\",{\"ref\":\"r2\",\"note\":\"1997\"}]}\n```");
        assertEquals("去搜", r.say);
        assertEquals(1, r.actions.size());
        assertEquals("Radiohead", r.actions.get(0).args.optString("query"));
        assertEquals(2, r.show.size());
        assertEquals("1997", r.show.get(1).note);
    }

    @Test public void plainTextIsTheReply() {
        AiChat.Reply r = AiChat.parse("抱歉，我没听懂。");
        assertEquals("抱歉，我没听懂。", r.say);
        assertTrue(r.actions.isEmpty());
    }

    @Test public void describesItemsForTheModel() {
        AiChat chat = new AiChat();
        AiChat.Item item = chat.register("album", "tidal");
        item.title = "OK Computer";
        item.artist = "Radiohead";
        item.year = "1997";
        item.count = 12;
        assertEquals("r1 专辑|TIDAL | OK Computer | Radiohead | 1997 | 12首", AiChat.describe(item));
        assertEquals("r2", chat.register("track", "local").ref);
    }

    @Test public void historyReencodesAssistantTurns() throws Exception {
        AiChat chat = new AiChat();
        AiChat.Item item = chat.register("album", "local");
        item.title = "Köln Concert";
        chat.messages.add(new AiChat.Message(true, "找 Keith Jarrett"));
        AiChat.Message reply = new AiChat.Message(false, "本地有一张");
        reply.cards.add(new AiChat.Card("r1", ""));
        chat.messages.add(reply);
        AiChat.Message running = new AiChat.Message(false, "");
        running.status = "思考中";
        chat.messages.add(running);
        JSONArray history = chat.history();
        assertEquals(2, history.length());
        JSONObject said = new JSONObject(history.getJSONObject(1).getString("content"));
        assertTrue(said.getString("say").contains("Köln Concert"));
    }

    @Test public void groupsTracksIntoAlbums() throws Exception {
        List<TidalClient.Track> tracks = Arrays.asList(track(1, "a", "X", "One"), track(2, "b", "Y", "Two"),
                track(3, "c", "X", "One"), track(4, "d", "Z", ""));
        List<List<TidalClient.Track>> albums = AiChat.albums(tracks, 8);
        assertEquals(2, albums.size());
        assertEquals(2, albums.get(0).size());
        assertEquals(1, AiChat.albums(tracks, 1).size());
    }
}
