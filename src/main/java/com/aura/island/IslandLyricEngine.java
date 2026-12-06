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
            Pattern.compile("\\s*[\\(\\[（【][^\\)\\]）】]*[\\)\\]）】]");

    private final File mCacheDir;
    private final Handler mMain;
    private final Listener mListener;
    private final ExecutorService mExec = Executors.newSingleThreadExecutor();

    private volatile String mCurrentKey = "";
    private volatile List<Line> mLines = Collections.emptyList();
    private volatile long mLastLineDurationMs = 3000L;

    public IslandLyricEngine(Context context, Handler main, Listener listener) {
        mCacheDir = new File(context.getCacheDir(), "lyrics_v4");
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
        mLastLineDurationMs = 3000L;
    }

    public long getLastLineDurationMs() {
        return mLastLineDurationMs;
    }

    public String getLine(String title, String artist, long durationMs, long positionMs) {
        return getLine(title, artist, durationMs, positionMs, 150);
    }

    public boolean hasLyrics() {
        return mLines != null && !mLines.isEmpty();
    }

    public String getLine(String title, String artist, long durationMs, long positionMs, long offsetMs) {
        if (TextUtils.isEmpty(title)) return "";
        final String cleanTitle = title.trim();
        final String cleanArtist = artist == null ? "" : artist.trim();
        final String key = cleanTitle + "|" + cleanArtist;

        if (!key.equals(mCurrentKey)) {
            mCurrentKey = key;
            mLines = Collections.emptyList();
            mLastLineDurationMs = 3000L;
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
        if (ans < 0) return "";
        if (ans + 1 < list.size()) {
            long diff = list.get(ans + 1).timeMs - list.get(ans).timeMs;
            mLastLineDurationMs = Math.max(800L, Math.min(8000L, diff));
        } else {
            mLastLineDurationMs = 3500L;
        }
        return list.get(ans).text;
    }

    private static String sanitizeTitle(String title) {
        String s = NOISE_BRACKETS.matcher(title).replaceAll("").trim();
        int featIdx = s.toLowerCase().indexOf(" feat.");
        if (featIdx > 0) s = s.substring(0, featIdx).trim();
        return s.isEmpty() ? title.trim() : s;
    }

    private static String sanitizeArtist(String artist) {
        if (TextUtils.isEmpty(artist)) return "";
        return artist.split("\\s*[-–—/|、,]\\s*")[0].trim();
    }

    private void fetchAsync(String key, String rawTitle, String rawArtist, long durationMs) {
        mExec.execute(() -> {
            if (!key.equals(mCurrentKey)) return;
            try {
                String cached = readCache(key);
                if (cached == null) {
                    final String title = sanitizeTitle(rawTitle);
                    final String artist = sanitizeArtist(rawArtist);

                    // 1. 网易云（含原词+翻译）
                    cached = fetchFromNetEase(title, artist, durationMs);
                    if (TextUtils.isEmpty(cached) && !artist.isEmpty()) {
                        cached = fetchFromNetEase(title, "", durationMs);
                    }
                    // 2. QQ 音乐（含原词+翻译，日韩/ACG/华语极全）
                    if (TextUtils.isEmpty(cached)) {
                        cached = fetchFromQQMusic(title, artist);
                    }
                    if (TextUtils.isEmpty(cached) && !artist.isEmpty()) {
                        cached = fetchFromQQMusic(title, "");
                    }
                    // 3. 酷狗兜底
                    if (TextUtils.isEmpty(cached)) {
                        cached = fetchFromKuGou(title, artist, durationMs);
                    }
                    // 4. LRCLIB 国际源兜底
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

    private String fetchFromQQMusic(String title, String artist) {
        try {
            String q = artist.isEmpty() ? title : (title + " " + artist);
            String searchUrl = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?p=1&n=5&w="
                    + URLEncoder.encode(q, "UTF-8") + "&format=json";
            String body = httpGet(searchUrl, "https://y.qq.com/");
            if (body == null) return "";
            JSONObject data = new JSONObject(body).optJSONObject("data");
            if (data == null) return "";
            JSONObject song = data.optJSONObject("song");
            if (song == null) return "";
            JSONArray list = song.optJSONArray("list");
            if (list == null || list.length() == 0) return "";

            for (int i = 0; i < Math.min(3, list.length()); i++) {
                String mid = list.getJSONObject(i).optString("songmid", "");
                if (mid.isEmpty()) continue;
                String lrcUrl = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid="
                        + URLEncoder.encode(mid, "UTF-8") + "&format=json&nobase64=0";
                String lrcBody = httpGet(lrcUrl, "https://y.qq.com/");
                if (lrcBody == null) continue;
                JSONObject lrcRoot = new JSONObject(lrcBody);
                String origB64 = lrcRoot.optString("lyric", "");
                if (origB64.isEmpty()) continue;
                String orig = new String(Base64.decode(origB64, Base64.DEFAULT), StandardCharsets.UTF_8);
                if (!LRC_TAG.matcher(orig).find()) continue;

                String transB64 = lrcRoot.optString("trans", "");
                if (!transB64.isEmpty()) {
                    String trans = new String(Base64.decode(transB64, Base64.DEFAULT), StandardCharsets.UTF_8);
                    if (LRC_TAG.matcher(trans).find()) {
                        return orig + TRANS_SEP + trans;
                    }
                }
                return orig;
            }
        } catch (Throwable t) {
            Log.w(TAG, "qqmusic fetch failed", t);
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
        java.util.HashMap<String, String> textToTrans = new java.util.HashMap<>();
        for (int idx = 0; idx < orig.size(); idx++) {
            Line o = orig.get(idx);
            if (o.text.contains("\n")) continue;
            long nextMs = (idx + 1 < orig.size()) ? orig.get(idx + 1).timeMs : Long.MAX_VALUE;
            String best = findNearest(trans, o.timeMs, nextMs);
            if (!best.isEmpty() && !best.equals(o.text) && !best.equals("//")) {
                textToTrans.put(o.text, best);
                o.text = o.text + "\n" + best;
            }
        }
        // 二次兜底：重复副歌/长句若某次漏标翻译时间戳，复用同原词已匹配到的翻译
        for (Line o : orig) {
            if (o.text.contains("\n")) continue;
            String reused = textToTrans.get(o.text);
            if (reused != null && !reused.isEmpty()) {
                o.text = o.text + "\n" + reused;
            }
        }
        return orig;
    }

    private static String findNearest(List<Line> trans, long targetMs, long nextOrigMs) {
        int lo = 0, hi = trans.size() - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (trans.get(mid).timeMs < targetMs) lo = mid + 1;
            else hi = mid;
        }
        String best = "";
        long bestDiff = 2600;
        for (int i = Math.max(0, lo - 3); i <= Math.min(trans.size() - 1, lo + 3); i++) {
            long tMs = trans.get(i).timeMs;
            long diff = Math.abs(tMs - targetMs);
            if (nextOrigMs != Long.MAX_VALUE && tMs >= nextOrigMs && (tMs - nextOrigMs) < diff) {
                continue;
            }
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
            if (text.isEmpty() || text.equals("//")) continue;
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
