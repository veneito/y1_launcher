package com.themoon.y1;

import android.media.MediaMetadataRetriever;
import android.os.Process;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Song lengths for the companion's /api/v1/library. The launcher's own library cache has none, and reading
 * ~1000 files takes minutes on this CPU, so a background thread fills files/duration_cache.txt slowly
 * (lowest priority, paused while music plays) and the endpoint serves whatever is known so far.
 * Cache line: relative path TAB size TAB seconds. An entry only counts while the file size still matches.
 */
final class DurationIndex {
    private DurationIndex() {}

    private static final Map<String, long[]> known = new ConcurrentHashMap<String, long[]>(); // rel -> {size, seconds}
    private static boolean started;

    /** Seconds for a file, or 0 if not known yet (or the file changed since). */
    static int seconds(String rel, long size) {
        long[] e = known.get(rel);
        return e != null && e[0] == size ? (int) e[1] : 0;
    }

    /** Starts the background scan once per process. libraryCache = files/library_cache.txt ("M|/abs/path|..."). */
    static synchronized void start(final File filesDir, final File root) {
        if (started) return;
        started = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND + Process.THREAD_PRIORITY_LESS_FAVORABLE);
                try {
                    scan(filesDir, root);
                } catch (Exception ignored) {
                }
            }
        }, "duration-index");
        t.setDaemon(true);
        t.start();
    }

    private static void scan(File filesDir, File root) throws Exception {
        File cache = new File(filesDir, "duration_cache.txt");
        if (cache.isFile()) {
            BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(cache), "UTF-8"));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    String[] p = line.split("\t");
                    if (p.length == 3) known.put(p[0], new long[]{Long.parseLong(p[1]), Long.parseLong(p[2])});
                }
            } catch (NumberFormatException ignored) {
            } finally {
                br.close();
            }
        }
        String prefix = root.getCanonicalPath() + "/";
        File lib = new File(filesDir, "library_cache.txt");
        if (!lib.isFile()) return;
        java.util.List<String> todo = new java.util.ArrayList<String>();
        BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(lib), "UTF-8"));
        try {
            String line;
            while ((line = br.readLine()) != null) {
                String[] p = line.split("\\|");
                if (p.length >= 8 && p[0].equals("M") && p[1].startsWith(prefix)) todo.add(p[1].substring(prefix.length()));
            }
        } finally {
            br.close();
        }
        int sinceSave = 0;
        for (String rel : todo) {
            File f = new File(root, rel);
            long size = f.length();
            if (size == 0 || seconds(rel, size) > 0) continue;
            while (NowPlaying.isPlaying()) Thread.sleep(10000); // never compete with playback
            int sec = readSeconds(f);
            known.put(rel, new long[]{size, sec}); // 0 = unreadable; not retried this run
            if (++sinceSave >= 25) { save(cache); sinceSave = 0; }
            Thread.sleep(150);
        }
        save(cache);
    }

    private static int readSeconds(File f) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d == null ? 0 : (int) (Long.parseLong(d) / 1000);
        } catch (Exception e) {
            return 0;
        } finally {
            try { mmr.release(); } catch (Exception ignored) { }
        }
    }

    private static void save(File cache) throws Exception {
        File tmp = new File(cache.getPath() + ".tmp");
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8"));
        try {
            for (Map.Entry<String, long[]> e : known.entrySet())
                if (e.getValue()[1] > 0) bw.write(e.getKey() + "\t" + e.getValue()[0] + "\t" + e.getValue()[1] + "\n");
        } finally {
            bw.close();
        }
        if (!tmp.renameTo(cache)) { cache.delete(); tmp.renameTo(cache); }
    }
}
