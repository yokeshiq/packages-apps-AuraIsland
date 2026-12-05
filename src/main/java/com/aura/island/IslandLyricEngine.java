package com.aura.island;

import android.content.Context;
import android.os.Handler;
import android.text.TextUtils;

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
    private volatile boolean mLoading = false;

    public IslandLyricEngine(Context context, Handler main, Listener listener) {
        mCacheDir = new File(context.getCacheDir(), "lyrics");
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

    /** 根据当前歌曲信息与播放进度返回匹配歌词；首次切歌时自动后台抓词。 */
    public String getLine(String title, String artist, long durationMs, long positionMs) {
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
        final long pos = Math.max(0, positionMs + 150);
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
        if (mLoading) return;
        mLoading = true;
        mExec.execute(() -> {
            try {
                String rawLrc = readCache(key);
                if (rawLrc == null) {
                    rawLrc = fetchFromLrcLib(title, artist, durationMs);
                    if (!TextUtils.isEmpty(rawLrc)) {
                        writeCache(key, rawLrc);
                    }
                }
                if (!key.equals(mCurrentKey)) return;
                mLines = TextUtils.isEmpty(rawLrc) ? Collections.emptyList() : parseLrc(rawLrc);
                if (!mLines.isEmpty() && mListener != null) {
                    mMain.post(() -> mListener.onLyricReady(key));
                }
            } catch (Throwable ignored) {
            } finally {
                mLoading = false;
            }
        });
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
            String body = httpGet(sb.toString());
            if (body != null) {
                JSONObject obj = new JSONObject(body);
                String synced = obj.optString("syncedLyrics", "");
                if (!synced.isEmpty()) return synced;
            }
            // 精确匹配未命中时回退到搜索接口
            String q = artist.isEmpty() ? title : (title + " " + artist);
            String searchBody = httpGet("https://lrclib.net/api/search?q="
                    + URLEncoder.encode(q, "UTF-8"));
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

    private String httpGet(String urlStr) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            conn.setRequestProperty("User-Agent", "AuraIsland/1.0");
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

    private static List<Line> parseLrc(String raw) {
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
        // 合并相同时间戳的原词与翻译行
        List<Line> merged = new ArrayList<>();
        for (Line cur : temp) {
            if (!merged.isEmpty() && Math.abs(merged.get(merged.size() - 1).timeMs - cur.timeMs) <= 50) {
                Line prev = merged.get(merged.size() - 1);
                if (!prev.text.contains("\n")) {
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
