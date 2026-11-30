package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Stateless MCP tools over the authenticated LAN transport. */
final class PlayerMcp {
    private static final String VERSION = "2025-11-25";
    private static final String[] SOURCES = {"local", "tidal", "qobuz", "netease"};
    private static final String[] CONTROLS = {"toggle", "next", "previous"};
    private static final String[] MODES = {"play", "next", "add"};

    interface Command {
        JSONObject run(JSONObject input) throws Exception;
    }

    static JSONObject handle(JSONObject request, Command command) throws JSONException {
        Object id = request.opt("id");
        String method = request.optString("method");
        if (!"2.0".equals(request.optString("jsonrpc")) || method.isEmpty()) {
            return error(id, -32600, "Invalid request");
        }
        if (id == null) return null;

        JSONObject response = new JSONObject().put("jsonrpc", "2.0").put("id", id);
        JSONObject params = request.optJSONObject("params");
        switch (method) {
            case "initialize":
                if (params == null) return error(id, -32602, "Missing parameters");
                String requested = params.optString("protocolVersion");
                String version = "2025-03-26".equals(requested) || "2025-06-18".equals(requested)
                        ? requested : VERSION;
                return response.put("result", new JSONObject().put("protocolVersion", version)
                        .put("capabilities", new JSONObject().put("tools", new JSONObject()))
                        .put("serverInfo", new JSONObject().put("name", "tidal-gui-player").put("version", "1.0")));
            case "ping":
                return response.put("result", new JSONObject());
            case "tools/list":
                return response.put("result", new JSONObject().put("tools", tools()));
            case "tools/call":
                if (params == null) return error(id, -32602, "Missing tool name");
                try {
                    JSONObject result = command.run(commandFor(params));
                    result.remove("login");
                    result.remove("sourcePath");
                    return response.put("result", content(result, false));
                } catch (IllegalArgumentException invalid) {
                    return error(id, -32602, invalid.getMessage());
                } catch (Exception failure) {
                    String message = failure instanceof java.io.IOException ? failure.getMessage() : "播放器请求失败";
                    return response.put("result", content(new JSONObject().put("error", message), true));
                }
            default:
                return error(id, -32601, "Method not found");
        }
    }

    private static JSONArray tools() throws JSONException {
        return new JSONArray()
                .put(tool("player_status", "Read playback state and queue.", new JSONObject(), true))
                .put(tool("music_search", "Search tracks or albums on one source.",
                        new JSONObject().put("source", choice(SOURCES)).put("kind", choice("TRACK", "ALBUM"))
                                .put("query", new JSONObject().put("type", "string")
                                        .put("minLength", 1).put("maxLength", 160)),
                        true, "source", "kind", "query"))
                .put(tool("music_album_tracks", "Read the tracks of an album returned by music_search.",
                        new JSONObject().put("source", choice(SOURCES))
                                .put("album_id", new JSONObject().put("type", "string").put("maxLength", 100)),
                        true, "source", "album_id"))
                .put(tool("player_control", "Toggle playback or skip tracks.",
                        new JSONObject().put("action", choice(CONTROLS)), false, "action"))
                .put(tool("player_select_track", "Play or enqueue a track returned by music_search.",
                        new JSONObject().put("mode", choice(MODES))
                                .put("track", new JSONObject().put("type", "object")
                                        .put("required", new JSONArray().put("id"))),
                        false, "mode", "track"));
    }

    private static JSONObject commandFor(JSONObject params) throws JSONException {
        JSONObject args = params.optJSONObject("arguments");
        if (args == null) args = new JSONObject();
        switch (params.optString("name")) {
            case "player_status":
                return new JSONObject().put("op", "status");
            case "music_search": {
                String source = requireChoice(args, "source", SOURCES);
                String kind = requireChoice(args, "kind", "TRACK", "ALBUM");
                Object rawQuery = args.opt("query");
                if (!(rawQuery instanceof String)) throw new IllegalArgumentException("Invalid query");
                String query = ((String) rawQuery).trim();
                if (query.isEmpty() || query.length() > 160) throw new IllegalArgumentException("Invalid query");
                String action = "local".equals(source) ? source
                        : source + ("TRACK".equals(kind) ? "-search" : "-collections");
                JSONObject input = new JSONObject().put("op", "library").put("action", action)
                        .put("kind", kind).put("query", query);
                if ("local".equals(source) && "ALBUM".equals(kind)) input.put("category", 1);
                return input;
            }
            case "music_album_tracks": {
                String source = requireChoice(args, "source", SOURCES);
                Object rawId = args.opt("album_id");
                if (!(rawId instanceof String) || ((String) rawId).trim().isEmpty()
                        || ((String) rawId).length() > 100) {
                    throw new IllegalArgumentException("Invalid album ID");
                }
                JSONObject input = new JSONObject().put("op", "library").put("kind", "ALBUM");
                return "local".equals(source)
                        ? input.put("action", "local").put("category", 1).put("group", rawId)
                        : input.put("action", source + "-collection").put("collection", rawId);
            }
            case "player_control":
                return new JSONObject().put("op", requireChoice(args, "action", CONTROLS));
            case "player_select_track": {
                String mode = requireChoice(args, "mode", MODES);
                JSONObject track = args.optJSONObject("track");
                if (track == null || !track.has("id")) throw new IllegalArgumentException("Missing track ID");
                return new JSONObject().put("op", "library").put("action", "song")
                        .put("mode", mode).put("id", track.getLong("id")).put("track", track);
            }
            default:
                throw new IllegalArgumentException("Unknown tool");
        }
    }

    private static String requireChoice(JSONObject args, String key, String... values) {
        String value = args.optString(key);
        for (String allowed : values) if (allowed.equals(value)) return value;
        throw new IllegalArgumentException("Invalid " + key);
    }

    private static JSONObject choice(String... values) throws JSONException {
        return new JSONObject().put("type", "string").put("enum", new JSONArray(java.util.Arrays.asList(values)));
    }

    private static JSONObject tool(String name, String description, JSONObject properties, boolean readOnly,
            String... required) throws JSONException {
        return new JSONObject().put("name", name).put("description", description)
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", properties)
                        .put("required", new JSONArray(java.util.Arrays.asList(required)))
                        .put("additionalProperties", false))
                .put("annotations", new JSONObject().put("readOnlyHint", readOnly));
    }

    private static JSONObject content(JSONObject value, boolean failed) throws JSONException {
        return new JSONObject().put("structuredContent", value).put("isError", failed)
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", value.toString())));
    }

    private static JSONObject error(Object id, int code, String message) throws JSONException {
        return new JSONObject().put("jsonrpc", "2.0").put("id", id == null ? JSONObject.NULL : id)
                .put("error", new JSONObject().put("code", code).put("message", message));
    }
}
