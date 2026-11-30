package com.tidalgui.player;

import android.content.Context;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The phone's AI settings and chats for cloud web remotes. The relay hands the player one command
 * at a time and marks it offline after a few seconds of silence, so a chat runs in the background:
 * the first command starts it and returns a job id, later ones ask for its result.
 */
final class RemoteAi {
    private static final long KEEP_MS = 3 * 60_000;
    private static final int MAX_JOBS = 8;
    private static final Map<String, Job> JOBS = new LinkedHashMap<>();

    private static final class Job {
        final long started = System.currentTimeMillis();
        volatile JSONObject result;
    }

    private RemoteAi() {
    }

    /** Status, or saves {@code save} first. Keys are accepted but never returned. */
    static JSONObject config(Context context, JSONObject command) throws Exception {
        JSONObject save = command.optJSONObject("save");
        return save == null ? AiProxy.status(context) : AiProxy.save(context, save);
    }

    static JSONObject chat(Context context, JSONObject command) throws Exception {
        String id = command.optString("job");
        if (!id.isEmpty()) return result(id);
        if (!AiProxy.configured(context)) throw new IOException("请先在「AI 音乐助理设置」中配置服务");
        JSONObject input = new JSONObject(command.toString());
        input.remove("op");
        Context app = context.getApplicationContext();
        return start(() -> AiProxy.chat(app, input));
    }

    static JSONObject result(String id) throws Exception {
        synchronized (JOBS) {
            Job job = JOBS.get(id);
            if (job == null) throw new IOException("AI 请求已过期，请重试");
            JSONObject result = job.result;
            if (result == null) return new JSONObject().put("pending", true);
            JOBS.remove(id);
            if (result.has("error")) throw new IOException(result.optString("error"));
            return result;
        }
    }

    static JSONObject start(java.util.concurrent.Callable<JSONObject> action) throws Exception {
        Job job = new Job();
        String key = UUID.randomUUID().toString();
        synchronized (JOBS) {
            long now = System.currentTimeMillis();
            for (Iterator<Job> it = JOBS.values().iterator(); it.hasNext(); ) {
                if (now - it.next().started > KEEP_MS) it.remove();
            }
            if (JOBS.size() >= MAX_JOBS) throw new IOException("AI 调用过于频繁，请稍后再试");
            JOBS.put(key, job);
        }
        new Thread(() -> {
            JSONObject result;
            try {
                result = action.call();
            } catch (Exception error) {
                String message = error.getMessage();
                result = new JSONObject();
                try {
                    result.put("error", message == null || message.isEmpty() ? "AI 请求失败" : message);
                } catch (Exception ignored) {
                }
            }
            job.result = result;
        }, "remote-ai-chat").start();
        return new JSONObject().put("job", key);
    }
}
