package com.aura.island;

import android.content.Context;
import android.os.Handler;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class IslandLyricEngine {

    private static final String TAG = "AuraLyric";
    private static final String TRANS_SEP = "\n===AURA_TLYRIC===\n";

    public interface Listener {
        void onLyricReady(String key);
    }

    private static final class Line implements Comparable<Line> {
        final long timeMs;
        String text;

        Line(long timeMs, String text) {
            this.timeMs = timeMs;
            this.text = text;
        }

        @Override
        public int compareTo(Line o) {
            return Long.compare(this.timeMs, o.timeMs);
        }
    }

    private static final Pattern LRC_TAG =
            Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:\\.(\\d{1,3}))?\\]");

    private final File mCacheDir;
    private final Handler mMain;
    private final Listener mListener;
    private final ExecutorService mExec = Executors.newSingleThreadExecutor();

    private volatile String mCurrentKey = "";
    private volatile List<Line> mLines = Collections.emptyList();

    public IslandLyricEngine(Context context, Handler main, Listener listener) {
        mCacheDir = new File(context.getCacheDir(), "lyrics_v2");
        if (!mCacheDir.exists()) mCacheDir.mkdirs();
        mMain = main;
        mListener = listener;
    }

    public void shutdown() {
        mExec.shutdownNow();
    }

    public void clear() {
        mCurrentKey = "";
        mLines = Collections.emptyList();
    }

    public String getLine(String title, String artist, long durationMs, long positionMs) {
        return getLine(title, artist, durationMs, positionMs, 150);
    }

    public String getLine(String title, String artist, long durationMs, long positionMs, long offsetMs) {
        if (TextUtils.isEmpty(title)) return "";
        final String cleanTitle = title.trim();
        final String cleanArtist = artist == null ? "" : artist.trim();
        final String key = cleanTitle + "|" + cleanArtist;

        if (!key.equals(mCurrentKey)) {
            mCurrentKey = key;
            mLines = Collections.emptyList();
            fetchAsync(key, cleanTitle, cleanArtist, durationMs);
            return "";
        }
        final List<Line> list = mLines;
        if (list.isEmpty()) return "";
        int lo = 0, hi = list.size() - 1, ans = -1;
        final long pos = Math.max(0, positionMs + offsetMs);
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (list.get(mid).timeMs <= pos) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans >= 0 ? list.get(ans).text : "";
    }

    private void fetchAsync(String key, String title, String artist, long durationMs) {
        mExec.execute(() -> {
            if (!key.equals(mCurrentKey)) return;
            try {
                String cached = readCache(key);
                if (cached == null) {
                    cached = fetchFromNetEase(title, artist, durationMs);
                    if (TextUtils.isEmpty(cached)) {
                        String fallback = fetchFromLrcLib(title, artist, durationMs);
                        if (!TextUtils.isEmpty(fallback)) {
                            cached = fallback;
                        }
                    }
                    if (!TextUtils.isEmpty(cached)) {
                        writeCache(key, cached);
                    }
                }
                if (!key.equals(mCurrentKey)) return;
                List<Line> parsed = TextUtils.isEmpty(cached)
                        ? Collections.emptyList() : parseCombined(cached);
                mLines = parsed;
                Log.d(TAG, "loaded key=" + key + " lines=" + parsed.size());
                if (!parsed.isEmpty() && mListener != null) {
                    mMain.post(() -> mListener.onLyricReady(key));
                }
            } catch (Throwable t) {
                Log.w(TAG, "fetch failed for " + key, t);
            }
        });
    }

    private String fetchFromNetEase(String title, String artist, long durationMs) {
        try {
            String q = artist.isEmpty() ? title : (title + " " + artist);
            String searchUrl = "https://music.163.com/api/search/get/web?s="
                    + URLEncoder.encode(q, "UTF-8") + "&type=1&offset=0&total=true&limit=5";
            String body = httpGet(searchUrl, "https://music.163.com/");
            if (body == null) return "";
            JSONObject root = new JSONObject(body);
            JSONObject result = root.optJSONObject("result");
            if (result == null) return "";
            JSONArray songs = result.optJSONArray("songs");
            if (songs == null || songs.length() == 0) return "";

            long bestId = songs.getJSONObject(0).optLong("id", 0);
            if (durationMs > 1000) {
                long bestDiff = Long.MAX_VALUE;
                for (int i = 0; i < songs.length(); i++) {
                    JSONObject s = songs.getJSONObject(i);
                    long d = s.optLong("duration", 0);
                    long diff = Math.abs(d - durationMs);
                    if (d > 0 && diff < bestDiff) {
                        bestDiff = diff;
                        bestId = s.optLong("id", bestId);
                    }
                }
            }
            if (bestId <= 0) return "";

            String lrcUrl = "https://music.163.com/api/song/lyric?id="
                    + bestId + "&lv=1&kv=1&tv=-1";
            String lrcBody = httpGet(lrcUrl, "https://music.163.com/");
            if (lrcBody == null) return "";
            JSONObject lrcRoot = new JSONObject(lrcBody);
            JSONObject lrcObj = lrcRoot.optJSONObject("lrc");
            String orig = lrcObj != null ? lrcObj.optString("lyric", "") : "";
            if (orig.isEmpty() || !LRC_TAG.matcher(orig).find()) return "";

            JSONObject tObj = lrcRoot.optJSONObject("tlyric");
            String trans = tObj != null ? tObj.optString("lyric", "") : "";
            if (!trans.isEmpty() && LRC_TAG.matcher(trans).find()) {
                return orig + TRANS_SEP + trans;
            }
            return orig;
        } catch (Throwable t) {
            Log.w(TAG, "netease fetch failed", t);
            return "";
        }
    }

    private String fetchFromLrcLib(String title, String artist, long durationMs) {
        try {
            StringBuilder sb = new StringBuilder("https://lrclib.net/api/get?track_name=");
            sb.append(URLEncoder.encode(title, "UTF-8"));
            if (!artist.isEmpty()) {
                sb.append("&artist_name=").append(URLEncoder.encode(artist, "UTF-8"));
            }
            if (durationMs > 1000) {
                sb.append("&duration=").append(durationMs / 1000);
            }
            String body = httpGet(sb.toString(), null);
            if (body != null) {
                String synced = new JSONObject(body).optString("syncedLyrics", "");
                if (!synced.isEmpty()) return synced;
            }
            String q = artist.isEmpty() ? title : (title + " " + artist);
            String searchBody = httpGet("https://lrclib.net/api/search?q="
                    + URLEncoder.encode(q, "UTF-8"), null);
            if (searchBody != null) {
                JSONArray arr = new JSONArray(searchBody);
                for (int i = 0; i < arr.length(); i++) {
                    String synced = arr.getJSONObject(i).optString("syncedLyrics", "");
                    if (!synced.isEmpty()) return synced;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private String httpGet(String urlStr, String referer) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(4500);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/126.0.0.0 Mobile Safari/537.36");
            if (referer != null) {
                conn.setRequestProperty("Referer", referer);
            }
            if (conn.getResponseCode() != 200) return null;
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder res = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) res.append(line).append('\n');
                return res.toString();
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static List<Line> parseCombined(String raw) {
        int sepIdx = raw.indexOf(TRANS_SEP);
        if (sepIdx < 0) {
            return mergeSameTimestamp(parseRawLrc(raw));
        }
        List<Line> orig = mergeSameTimestamp(parseRawLrc(raw.substring(0, sepIdx)));
        List<Line> trans = parseRawLrc(raw.substring(sepIdx + TRANS_SEP.length()));
        if (trans.isEmpty()) return orig;
        for (Line o : orig) {
            if (o.text.contains("\n")) continue;
            String best = findNearest(trans, o.timeMs);
            if (!best.isEmpty() && !best.equals(o.text)) {
                o.text = o.text + "\n" + best;
            }
        }
        return orig;
    }

    private static String findNearest(List<Line> trans, long targetMs) {
        int lo = 0, hi = trans.size() - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (trans.get(mid).timeMs < targetMs) lo = mid + 1;
            else hi = mid;
        }
        String best = "";
        long bestDiff = 350;
        for (int i = Math.max(0, lo - 1); i <= Math.min(trans.size() - 1, lo + 1); i++) {
            long diff = Math.abs(trans.get(i).timeMs - targetMs);
            if (diff <= bestDiff) {
                bestDiff = diff;
                best = trans.get(i).text;
            }
        }
        return best;
    }

    private static List<Line> parseRawLrc(String raw) {
        List<Line> temp = new ArrayList<>();
        for (String row : raw.split("\\r?\\n")) {
            Matcher m = LRC_TAG.matcher(row);
            List<Long> times = new ArrayList<>();
            int lastEnd = 0;
            while (m.find()) {
                long min = Long.parseLong(m.group(1));
                long sec = Long.parseLong(m.group(2));
                String msStr = m.group(3);
                long ms = 0;
                if (msStr != null) {
                    if (msStr.length() == 1) ms = Long.parseLong(msStr) * 100;
                    else if (msStr.length() == 2) ms = Long.parseLong(msStr) * 10;
                    else ms = Long.parseLong(msStr);
                }
                times.add(min * 60000L + sec * 1000L + ms);
                lastEnd = m.end();
            }
            if (times.isEmpty()) continue;
            String text = row.substring(lastEnd).trim();
            if (text.isEmpty()) continue;
            for (long t : times) temp.add(new Line(t, text));
        }
        Collections.sort(temp);
        return temp;
    }

    private static List<Line> mergeSameTimestamp(List<Line> sorted) {
        List<Line> merged = new ArrayList<>();
        for (Line cur : sorted) {
            if (!merged.isEmpty() && Math.abs(merged.get(merged.size() - 1).timeMs - cur.timeMs) <= 80) {
                Line prev = merged.get(merged.size() - 1);
                if (!prev.text.contains("\n") && !prev.text.equals(cur.text)) {
                    prev.text = prev.text + "\n" + cur.text;
                }
            } else {
                merged.add(cur);
            }
        }
        return merged;
    }

    private File cacheFile(String key) {
        return new File(mCacheDir, Integer.toHexString(key.hashCode()) + ".lrc");
    }

    private String readCache(String key) {
        File f = cacheFile(key);
        if (!f.exists()) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            return new String(fis.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void writeCache(String key, String content) {
        try (FileOutputStream fos = new FileOutputStream(cacheFile(key))) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }
}
