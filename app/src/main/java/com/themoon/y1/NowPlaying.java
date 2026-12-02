package com.themoon.y1;

import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

/** Latest track snapshot, written by the launcher's 1 s progress task and read by the status endpoints. */
final class NowPlaying {
    private NowPlaying() {}

    private static volatile String path, title, artist, album;
    private static volatile int positionMs, durationMs;
    private static volatile long updatedAt; // elapsedRealtime; 0 = nothing played since boot

    static void update(String p, String t, String a, String al, int pos, int dur) {
        path = p; title = t; artist = a; album = al; positionMs = pos; durationMs = dur;
        updatedAt = SystemClock.elapsedRealtime();
    }

    /** True while the progress task is ticking (music is playing). */
    static boolean isPlaying() {
        long at = updatedAt;
        return at != 0 && SystemClock.elapsedRealtime() - at < 5000;
    }

    /** null if nothing has played since boot. "playing" = the progress task ticked in the last 5 s. */
    static JSONObject toJson() throws JSONException {
        long at = updatedAt;
        if (at == 0) return null;
        JSONObject j = new JSONObject();
        j.put("playing", SystemClock.elapsedRealtime() - at < 5000);
        j.put("path", path == null ? JSONObject.NULL : path);
        j.put("title", title == null ? JSONObject.NULL : title);
        j.put("artist", artist == null ? JSONObject.NULL : artist);
        j.put("album", album == null ? JSONObject.NULL : album);
        j.put("positionMs", positionMs);
        j.put("durationMs", durationMs);
        return j;
    }
}
