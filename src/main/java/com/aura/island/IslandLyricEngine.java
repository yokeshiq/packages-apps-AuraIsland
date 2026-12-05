package com.aura.island;

import android.content.Context;
import android.os.Handler;
import android.text.TextUtils;
import android.util.Base64;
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
    private static final Pattern NOISE_BRACKETS =
            Pattern.compile("\\s*[\\(\\[（【](?:[^\\)\\]）】]*(?:live|feat|ft\\.|remix|ver|version|edit|ost|主题曲|插曲|片尾曲|片头曲|伴奏|纯音乐|explicit|remaster)[^\\)\\]）】]*)[\\)\\]）】]", Pattern.CASE_INSENSITIVE);

    private final File mCacheDir;
    private final Handler mMain;
    private final Listener mListener;
    private final ExecutorService mExec = Executors.newSingleThreadExecutor();

    private volatile String mCurrentKey = "";
    private volatile List<Line> mLines = Collections.emptyList();

    public IslandLyricEngine(Context context, Handler main, Listener listener) {
        mCacheDir = new File(context.getCacheDir(), "lyrics_v3");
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

    private static String sanitizeTitle(String title) {
        String s = NOISE_BRACKETS.matcher(title).replaceAll("").trim();
        int featIdx = s.toLowerCase().indexOf(" feat.");
        if (featIdx > 0) s = s.substring(0, featIdx).trim();
        return s.isEmpty() ? title.trim() : s;
    }

    private static String sanitizeArtist(String artist) {
        if (TextUtils.isEmpty(artist)) return "";
        // 音乐 App 常把 "歌手 - 专辑" 拼在 subtitle 里，只取第一段主歌手
        String s = artist.split("\\s*[-–—/|、,]\\s*")[0].trim();
        return s;
    }

    private void fetchAsync(String key, String rawTitle, String rawArtist, long durationMs) {
        mExec.execute(() -> {
            if (!key.equals(mCurrentKey)) return;
            try {
                String cached = readCache(key);
                if (cached == null) {
                    final String title = sanitizeTitle(rawTitle);
                    final String artist = sanitizeArtist(rawArtist);

                    // 1. 网易云主源（含原词 + 中文翻译）：先搜 歌名+歌手，未命中再纯歌名搜
                    cached = fetchFromNetEase(title, artist, durationMs);
                    if (TextUtils.isEmpty(cached) && !artist.isEmpty()) {
                        cached = fetchFromNetEase(title, "", durationMs);
                    }
                    // 2. 酷狗公开歌词源兜底（国内曲库极全、毫秒级响应）
                    if (TextUtils.isEmpty(cached)) {
                        cached = fetchFromKuGou(title, artist, durationMs);
                    }
                    if (TextUtils.isEmpty(cached) && !artist.isEmpty()) {
                        cached = fetchFromKuGou(title, "", durationMs);
                    }
                    // 3. LRCLIB 国际源兜底
                    if (TextUtils.isEmpty(cached)) {
                        cached = fetchFromLrcLib(title, artist, durationMs);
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
                    + URLEncoder.encode(q, "UTF-8") + "&type=1&offset=0&total=true&limit=6";
            String body = httpGet(searchUrl, "https://music.163.com/");
            if (body == null) return "";
            JSONObject root = new JSONObject(body);
            JSONObject result = root.optJSONObject("result");
            if (result == null) return "";
            JSONArray songs = result.optJSONArray("songs");
            if (songs == null || songs.length() == 0) return "";

            // 优先按时长最接近的候选依次尝试，防止第一首是纯音乐/无歌词版
            List<Long> ids = new ArrayList<>();
            long bestId = songs.getJSONObject(0).optLong("id", 0);
            if (durationMs > 1000) {
                long bestDiff = Long.MAX_VALUE;
                for (int i = 0; i < songs.length(); i++) {
                    JSONObject s = songs.getJSONObject(i);
                    long id = s.optLong("id", 0);
                    long d = s.optLong("duration", 0);
                    long diff = Math.abs(d - durationMs);
                    if (id > 0 && d > 0 && diff < bestDiff) {
                        bestDiff = diff;
                        bestId = id;
                    }
                }
            }
            if (bestId > 0) ids.add(bestId);
            for (int i = 0; i < Math.min(3, songs.length()); i++) {
                long id = songs.getJSONObject(i).optLong("id", 0);
                if (id > 0 && !ids.contains(id)) ids.add(id);
            }

            for (long id : ids) {
                String lrcUrl = "https://music.163.com/api/song/lyric?id="
                        + id + "&lv=1&kv=1&tv=-1";
                String lrcBody = httpGet(lrcUrl, "https://music.163.com/");
                if (lrcBody == null) continue;
                JSONObject lrcRoot = new JSONObject(lrcBody);
                JSONObject lrcObj = lrcRoot.optJSONObject("lrc");
                String orig = lrcObj != null ? lrcObj.optString("lyric", "") : "";
                if (orig.isEmpty() || !LRC_TAG.matcher(orig).find()) continue;

                JSONObject tObj = lrcRoot.optJSONObject("tlyric");
                String trans = tObj != null ? tObj.optString("lyric", "") : "";
                if (!trans.isEmpty() && LRC_TAG.matcher(trans).find()) {
                    return orig + TRANS_SEP + trans;
                }
                return orig;
            }
        } catch (Throwable t) {
            Log.w(TAG, "netease fetch failed", t);
        }
        return "";
    }

    private String fetchFromKuGou(String title, String artist, long durationMs) {
        try {
            String q = artist.isEmpty() ? title : (title + " " + artist);
            StringBuilder sb = new StringBuilder(
                    "https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword=");
            sb.append(URLEncoder.encode(q, "UTF-8"));
            if (durationMs > 1000) {
                sb.append("&duration=").append(durationMs);
            }
            String body = httpGet(sb.toString(), null);
            if (body == null) return "";
            JSONObject root = new JSONObject(body);
            JSONArray cands = root.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) return "";
            JSONObject first = cands.getJSONObject(0);
            String id = first.optString("id", "");
            String accessKey = first.optString("accesskey", "");
            if (id.isEmpty() || accessKey.isEmpty()) return "";

            String dlUrl = "https://lyrics.kugou.com/download?ver=1&client=pc&id="
                    + URLEncoder.encode(id, "UTF-8")
                    + "&accesskey=" + URLEncoder.encode(accessKey, "UTF-8")
                    + "&fmt=lrc&charset=utf8";
            String dlBody = httpGet(dlUrl, null);
            if (dlBody == null) return "";
            String b64 = new JSONObject(dlBody).optString("content", "");
            if (b64.isEmpty()) return "";
            String decoded = new String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8);
            if (LRC_TAG.matcher(decoded).find()) return decoded;
        } catch (Throwable t) {
            Log.w(TAG, "kugou fetch failed", t);
        }
        return "";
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
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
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
