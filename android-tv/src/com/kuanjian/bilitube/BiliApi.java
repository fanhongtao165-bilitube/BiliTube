package com.kuanjian.bilitube;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;

/**
 * Talks to Bilibili's public web APIs from the phone itself and
 * normalizes responses into the shape the frontend expects.
 * (Port of server.py from the desktop version.)
 */
public class BiliApi {
    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private final SharedPreferences prefs;
    private String buvid3;
    private final Map<String, Object[]> streamCache = new HashMap<>();

    public BiliApi(Context ctx) {
        prefs = ctx.getSharedPreferences("bilitube", Context.MODE_PRIVATE);
        buvid3 = prefs.getString("buvid3", null);
    }

    // ---------- login session ----------

    private String cookieHeader() {
        String sess = prefs.getString("SESSDATA", null);
        if (sess == null || sess.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (String k : new String[]{"SESSDATA", "bili_jct", "DedeUserID",
                "DedeUserID__ckMd5", "sid"}) {
            String v = prefs.getString(k, null);
            if (v != null && !v.isEmpty()) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(k).append('=').append(v);
            }
        }
        return sb.toString();
    }

    boolean isLoggedIn() {
        String sess = prefs.getString("SESSDATA", null);
        return sess != null && !sess.isEmpty();
    }

    /** Save session cookies captured from a Cookie header string. */
    public synchronized void setCookiesFromString(String cookieString) {
        SharedPreferences.Editor e = prefs.edit();
        java.util.Set<String> allowed = new java.util.HashSet<>(
                java.util.Arrays.asList("SESSDATA", "bili_jct",
                        "DedeUserID", "DedeUserID__ckMd5", "sid"));
        for (String pair : cookieString.split(";")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String key = pair.substring(0, eq).trim();
                if (allowed.contains(key)) {
                    e.putString(key, pair.substring(eq + 1).trim());
                }
            }
        }
        e.apply();
        streamCache.clear();
    }

    public synchronized void clearCookies() {
        SharedPreferences.Editor e = prefs.edit();
        for (String k : new String[]{"SESSDATA", "bili_jct", "DedeUserID",
                "DedeUserID__ckMd5", "sid"}) {
            e.remove(k);
        }
        e.apply();
        streamCache.clear();
    }

    // ---------- low level ----------

    private String buvid3(boolean refresh) throws Exception {
        String buvid4 = prefs.getString("buvid4", "");
        if (buvid3 != null && buvid4 != null && !buvid4.isEmpty()
                && !refresh) return buvid3;
        JSONObject d = rawGet("https://api.bilibili.com/x/frontend/finger/spi", null);
        buvid3 = d.getJSONObject("data").getString("b_3");
        prefs.edit().putString("buvid3", buvid3)
                .putString("buvid4",
                        d.getJSONObject("data").optString("b_4"))
                .apply();
        return buvid3;
    }

    private JSONObject rawGet(String url, String cookie) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Referer", "https://www.bilibili.com/");
        c.setRequestProperty("Origin", "https://www.bilibili.com");
        if (cookie != null) c.setRequestProperty("Cookie", cookie);
        int code = c.getResponseCode();
        if (code == 412) {
            c.disconnect();
            throw new PreconditionFailed();
        }
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        } finally {
            c.disconnect();
        }
        return new JSONObject(sb.toString());
    }

    static class PreconditionFailed extends Exception {}

    /**
     * Search/view reject requests without a buvid3 cookie (HTTP 412),
     * but a fresh guest buvid3 caps comment lists at 3. Try without a
     * cookie first, add one only when the API demands it.
     */
    JSONObject bili(String path, Map<String, String> params) throws Exception {
        return bili(path, params, "api.bilibili.com");
    }

    JSONObject bili(String path, Map<String, String> params, String host)
            throws Exception {
        Uri.Builder b = Uri.parse("https://" + host + path).buildUpon();
        for (Map.Entry<String, String> e : params.entrySet()) {
            b.appendQueryParameter(e.getKey(), e.getValue());
        }
        String url = b.build().toString();
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                String login = cookieHeader();
                String cookie;
                if (attempt == 1) {
                    cookie = login;
                } else {
                    String b3 = "buvid3=" + buvid3(attempt == 3);
                    cookie = login == null ? b3 : login + "; " + b3;
                }
                return rawGet(url, cookie);
            } catch (PreconditionFailed e) {
                if (attempt == 3) throw e;
            }
        }
        throw new IllegalStateException("unreachable");
    }

    /** Empty-string query params count as not passed. */
    private static String param(Map<String, String> q, String key) {
        String v = q.get(key);
        return v == null || v.isEmpty() ? null : v;
    }

    /** Upstream "message" may be JSON null; never surface "null". */
    private static String messageOf(JSONObject d, String fallback) {
        if (d == null || d.isNull("message")) return fallback;
        String m = d.optString("message", "");
        return m.isEmpty() || m.equals("null") ? fallback : m;
    }

    private static Map<String, String> params(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    // ---------- normalization ----------

    private static String https(String u) {
        if (u == null || u.isEmpty()) return "";
        if (u.startsWith("//")) return "https:" + u;
        return u.startsWith("http://") ? "https://" + u.substring(7) : u;
    }

    private static JSONObject normVideo(JSONObject v) throws Exception {
        JSONObject owner = v.optJSONObject("owner");
        if (owner == null) owner = new JSONObject();
        JSONObject stat = v.optJSONObject("stat");
        if (stat == null) stat = new JSONObject();

        long duration = 0;
        Object d = v.opt("duration");
        if (d instanceof Number) {
            duration = ((Number) d).longValue();
        } else if (d instanceof String) { // search returns "mm:ss"
            for (String p : ((String) d).split(":")) {
                try { duration = duration * 60 + Long.parseLong(p.trim()); }
                catch (NumberFormatException ignored) {}
            }
        }
        String title = v.optString("title", "").replaceAll("</?em[^>]*>", "");

        JSONObject out = new JSONObject();
        out.put("bvid", v.optString("bvid", ""));
        out.put("aid", v.has("aid") ? v.optLong("aid") : v.optLong("id"));
        out.put("title", title);
        out.put("pic", https(v.optString("pic", "")));
        out.put("duration", duration);
        out.put("pubdate", v.has("pubdate") ? v.optLong("pubdate")
                : v.optLong("senddate"));
        out.put("desc", v.has("desc") ? v.optString("desc")
                : v.optString("description", ""));
        out.put("tname", v.has("tname") ? v.optString("tname")
                : v.optString("typename", ""));

        JSONObject o = new JSONObject();
        o.put("mid", owner.has("mid") ? owner.optLong("mid") : v.optLong("mid"));
        o.put("name", owner.has("name") ? owner.optString("name")
                : v.optString("author", ""));
        o.put("face", https(owner.has("face") ? owner.optString("face")
                : v.optString("upic", "")));
        out.put("owner", o);

        JSONObject s = new JSONObject();
        s.put("view", stat.has("view") ? stat.optLong("view") : v.optLong("play"));
        s.put("danmaku", stat.has("danmaku") ? stat.optLong("danmaku")
                : v.optLong("video_review"));
        s.put("like", stat.has("like") ? stat.optLong("like") : v.optLong("like"));
        s.put("coin", stat.optLong("coin"));
        s.put("favorite", stat.has("favorite") ? stat.optLong("favorite")
                : v.optLong("favorites"));
        s.put("share", stat.optLong("share"));
        s.put("reply", stat.has("reply") ? stat.optLong("reply")
                : v.optLong("review"));
        out.put("stat", s);
        return out;
    }

    private static JSONArray normList(JSONArray arr) throws Exception {
        JSONArray out = new JSONArray();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                out.put(normVideo(arr.getJSONObject(i)));
            }
        }
        return out;
    }

    // ---------- routes (same as server.py /api/*) ----------

    public JSONObject api(String route, Map<String, String> q) throws Exception {
        JSONObject out = new JSONObject();
        switch (route) {
            case "popular": {
                JSONObject d = bili("/x/web-interface/popular",
                        params("ps", "24", "pn", q.getOrDefault("pn", "1")));
                out.put("list", normList(d.getJSONObject("data").optJSONArray("list")));
                return out;
            }
            case "recommend": {
                String idx = q.getOrDefault("pn", "1");
                JSONObject d = bili(
                        "/x/web-interface/index/top/feed/rcmd",
                        params("fresh_type", "4", "ps", "24",
                                "fresh_idx", idx, "fresh_idx_1h", idx,
                                "fetch_row", "1"));
                JSONObject data = d.optJSONObject("data");
                JSONArray items = data == null ? null
                        : data.optJSONArray("item");
                JSONArray list = new JSONArray();
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject v = items.getJSONObject(i);
                        if ("av".equals(v.optString("goto"))
                                && !v.optString("bvid").isEmpty()) {
                            list.put(normVideo(v));
                        }
                    }
                }
                out.put("code", d.optInt("code", 0));
                out.put("list", list);
                return out;
            }
            case "ranking": {
                JSONObject d = bili("/x/web-interface/ranking/v2",
                        params("rid", q.getOrDefault("rid", "0"), "type", "all"));
                out.put("list", normList(d.getJSONObject("data").optJSONArray("list")));
                return out;
            }
            case "region": {
                JSONObject d = bili("/x/web-interface/newlist",
                        params("rid", q.getOrDefault("rid", "1"), "type", "0",
                                "pn", q.getOrDefault("pn", "1"), "ps", "24"));
                out.put("list", normList(d.getJSONObject("data").optJSONArray("archives")));
                return out;
            }
            case "search": {
                String stype = q.getOrDefault("type", "video");
                if (!stype.equals("video")
                        && !stype.equals("media_bangumi")
                        && !stype.equals("media_ft")
                        && !stype.equals("bili_user")) stype = "video";
                JSONObject d = bili("/x/web-interface/search/type",
                        params("search_type", stype,
                                "keyword", q.getOrDefault("keyword", ""),
                                "page", q.getOrDefault("page", "1")));
                JSONObject data = d.optJSONObject("data");
                JSONArray results = data == null ? null
                        : data.optJSONArray("result");
                if (stype.equals("bili_user")) {
                    JSONArray list = new JSONArray();
                    if (results != null) {
                        for (int i = 0; i < results.length(); i++) {
                            JSONObject u = results.getJSONObject(i);
                            JSONObject item = new JSONObject();
                            item.put("mid", u.optLong("mid"));
                            item.put("uname", u.optString("uname")
                                    .replaceAll("</?em[^>]*>", ""));
                            item.put("face", https(u.optString("upic")));
                            item.put("fans", u.optLong("fans"));
                            item.put("videos", u.optLong("videos"));
                            item.put("sign", u.optString("usign"));
                            item.put("level", u.optInt("level"));
                            list.put(item);
                        }
                    }
                    out.put("list", list);
                } else if (stype.equals("video")) {
                    out.put("list", normList(results));
                } else {
                    JSONArray list = new JSONArray();
                    if (results != null) {
                        for (int i = 0; i < results.length(); i++) {
                            list.put(normMedia(results.getJSONObject(i)));
                        }
                    }
                    out.put("list", list);
                }
                out.put("numResults",
                        data == null ? 0 : data.optLong("numResults"));
                return out;
            }
            case "season": {
                Map<String, String> p = new HashMap<>();
                if (param(q, "season_id") != null) {
                    p.put("season_id", q.get("season_id"));
                } else if (param(q, "ep_id") != null) {
                    p.put("ep_id", q.get("ep_id"));
                }
                JSONObject d = bili("/pgc/view/web/season", p);
                JSONObject res = d.optJSONObject("result");
                JSONArray eps = res == null ? null
                        : res.optJSONArray("episodes");
                if (eps == null && res != null) {
                    JSONObject main = res.optJSONObject("main_section");
                    eps = main == null ? null
                            : main.optJSONArray("episodes");
                }
                JSONArray episodes = new JSONArray();
                if (eps != null) {
                    for (int i = 0; i < eps.length(); i++) {
                        JSONObject e = eps.getJSONObject(i);
                        JSONObject ep = new JSONObject();
                        ep.put("ep_id", e.optLong("id") != 0
                                ? e.optLong("id") : e.optLong("ep_id"));
                        ep.put("cid", e.optLong("cid"));
                        ep.put("aid", e.optLong("aid"));
                        ep.put("bvid", e.optString("bvid"));
                        ep.put("title", e.optString("title"));
                        ep.put("long_title", e.optString("long_title"));
                        ep.put("cover", https(e.optString("cover")));
                        ep.put("duration", e.optLong("duration"));
                        ep.put("badge", e.optString("badge"));
                        episodes.put(ep);
                    }
                }
                out.put("code", d.optInt("code"));
                out.put("season_id",
                        res == null ? 0 : res.optLong("season_id"));
                out.put("title", res == null ? "" : res.optString("title"));
                out.put("cover", https(res == null ? ""
                        : res.optString("cover")));
                out.put("desc", res == null ? ""
                        : res.optString("evaluate"));
                out.put("type", res == null ? 0 : res.optInt("type"));
                out.put("episodes", episodes);
                return out;
            }
            case "view": {
                JSONObject d = bili("/x/web-interface/view",
                        params("bvid", q.getOrDefault("bvid", "")));
                JSONObject data = d.getJSONObject("data");
                JSONObject v = normVideo(data);
                JSONArray pages = new JSONArray();
                JSONArray rawPages = data.optJSONArray("pages");
                if (rawPages != null) {
                    for (int i = 0; i < rawPages.length(); i++) {
                        JSONObject p = rawPages.getJSONObject(i);
                        JSONObject page = new JSONObject();
                        page.put("page", p.optInt("page"));
                        page.put("part", p.optString("part"));
                        page.put("cid", p.optLong("cid"));
                        page.put("duration", p.optLong("duration"));
                        pages.put(page);
                    }
                }
                v.put("pages", pages);
                return v;
            }
            case "related": {
                JSONObject d = bili("/x/web-interface/archive/related",
                        params("bvid", q.getOrDefault("bvid", "")));
                out.put("list", normList(d.optJSONArray("data")));
                return out;
            }
            case "comments": {
                JSONObject d = bili("/x/v2/reply/main",
                        params("type", "1", "oid", q.getOrDefault("oid", ""),
                                "mode", "3", "ps", "20"));
                JSONObject data = d.optJSONObject("data");
                JSONArray list = new JSONArray();
                long allCount = 0;
                if (data != null) {
                    JSONObject cursor = data.optJSONObject("cursor");
                    if (cursor != null) allCount = cursor.optLong("all_count");
                    JSONArray replies = data.optJSONArray("replies");
                    if (replies != null) {
                        for (int i = 0; i < replies.length(); i++) {
                            JSONObject r = replies.getJSONObject(i);
                            JSONObject m = r.optJSONObject("member");
                            JSONObject content = r.optJSONObject("content");
                            JSONObject c = new JSONObject();
                            c.put("rpid", r.optLong("rpid"));
                            c.put("mid", m == null ? 0 : m.optLong("mid"));
                            c.put("uname", m == null ? "" : m.optString("uname"));
                            c.put("avatar", https(m == null ? ""
                                    : m.optString("avatar")));
                            c.put("message", content == null ? ""
                                    : content.optString("message"));
                            JSONArray pics = new JSONArray();
                            JSONArray rawPics = content == null ? null
                                    : content.optJSONArray("pictures");
                            if (rawPics != null) {
                                for (int k = 0; k < rawPics.length(); k++) {
                                    pics.put(https(rawPics.getJSONObject(k)
                                            .optString("img_src")));
                                }
                            }
                            c.put("pictures", pics);
                            c.put("like", r.optLong("like"));
            JSONObject mlv = m == null ? null
                    : m.optJSONObject("level_info");
            c.put("level", mlv == null ? 0
                    : mlv.optInt("current_level"));
                            c.put("ctime", r.optLong("ctime"));
                            c.put("rcount", r.optLong("rcount"));
                            list.put(c);
                        }
                    }
                }
                out.put("list", list);
                out.put("all_count", allCount);
                return out;
            }
            case "card": {
                JSONObject d = bili("/x/web-interface/card",
                        params("mid", q.getOrDefault("mid", ""), "photo", "false"));
                JSONObject data = d.optJSONObject("data");
                JSONObject card = data == null ? null : data.optJSONObject("card");
                out.put("name", card == null ? "" : card.optString("name"));
                out.put("face", https(card == null ? "" : card.optString("face")));
                out.put("follower", data == null ? 0 : data.optLong("follower"));
                out.put("sign", card == null ? "" : card.optString("sign"));
                out.put("following", data != null
                        && data.optBoolean("following"));
                JSONObject cardLv = card == null ? null
                        : card.optJSONObject("level_info");
                out.put("level", cardLv == null ? 0
                        : cardLv.optInt("current_level"));
                return out;
            }
            case "nav": {
                JSONObject d = bili("/x/web-interface/nav", params());
                JSONObject data = d.optJSONObject("data");
                out.put("isLogin", data != null && data.optBoolean("isLogin"));
                out.put("uname", data == null ? "" : data.optString("uname"));
                out.put("face", https(data == null ? ""
                        : data.optString("face")));
                out.put("mid", data == null ? 0 : data.optLong("mid"));
                out.put("vip", data != null && data.optInt("vipType") > 0);
                JSONObject lv = data == null ? null
                        : data.optJSONObject("level_info");
                out.put("level", lv == null ? 0
                        : lv.optInt("current_level"));
                out.put("cur_exp", lv == null ? 0
                        : lv.optLong("current_exp"));
                out.put("next_exp", lv == null ? 0
                        : lv.optLong("next_exp"));
                return out;
            }
            case "qualities": {
                if (param(q, "ep_id") != null) {
                    JSONObject d = bili("/pgc/player/web/playurl", params(
                            "ep_id", q.get("ep_id"), "qn", "127",
                            "fnval", "4048", "fnver", "0", "fourk", "1"));
                    JSONObject result = d.optJSONObject("result");
                    JSONArray accept = result == null ? null
                            : result.optJSONArray("accept_quality");
                    JSONArray list = new JSONArray();
                    if (accept != null) {
                        for (int i = 0; i < accept.length(); i++) {
                            int qn = accept.optInt(i);
                            if (qn <= 0) continue;
                            JSONObject item = new JSONObject();
                            item.put("qn", qn);
                            item.put("label", qnLabel(qn));
                            list.put(item);
                        }
                    }
                    if (list.length() == 0) {
                        for (int qn : new int[]{64, 32, 16}) {
                            JSONObject item = new JSONObject();
                            item.put("qn", qn);
                            item.put("label", qnLabel(qn));
                            list.put(item);
                        }
                    }
                    out.put("list", list);
                    out.put("quality", result == null ? 32
                            : result.optInt("quality", 32));
                    return out;
                }
                JSONObject d = bili("/x/player/playurl", params(
                        "bvid", q.getOrDefault("bvid", ""),
                        "cid", q.getOrDefault("cid", ""),
                        "qn", "127", "fnval", "4048", "fnver", "0",
                        "fourk", "1"));
                JSONObject data = d.optJSONObject("data");
                JSONArray accept = data == null ? null
                        : data.optJSONArray("accept_quality");
                JSONArray labels = data == null ? null
                        : data.optJSONArray("accept_description");
                java.util.TreeSet<Integer> qns =
                        new java.util.TreeSet<>(
                                java.util.Collections.reverseOrder());
                if (accept != null) {
                    for (int i = 0; i < accept.length(); i++) {
                        int qn = accept.optInt(i);
                        if (qn > 0) qns.add(qn);
                    }
                }
                JSONObject dash = data == null ? null
                        : data.optJSONObject("dash");
                JSONArray dv = dash == null ? null
                        : dash.optJSONArray("video");
                if (dv != null) {
                    for (int i = 0; i < dv.length(); i++) {
                        int qn = dv.getJSONObject(i).optInt("id");
                        if (qn > 0) qns.add(qn);
                    }
                }
                if (qns.isEmpty()) {
                    qns.add(64);
                    qns.add(16);
                }
                JSONArray list = new JSONArray();
                for (int qn : qns) {
                    JSONObject item = new JSONObject();
                    item.put("qn", qn);
                    item.put("label", qnLabel(qn));
                    list.put(item);
                }
                out.put("list", list);
                out.put("quality", data == null ? 64 : data.optInt("quality", 64));
                return out;
            }
            case "dash": {
                JSONObject d = bili("/x/player/playurl", params(
                        "bvid", q.getOrDefault("bvid", ""),
                        "cid", q.getOrDefault("cid", ""),
                        "qn", q.getOrDefault("qn", "80"),
                        "fnval", "4048", "fnver", "0", "fourk", "1"));
                JSONObject data = d.optJSONObject("data");
                JSONObject dash = data == null ? null
                        : data.optJSONObject("dash");
                int want = Integer.parseInt(q.getOrDefault("qn", "80"));
                JSONArray vids = dash == null ? null
                        : dash.optJSONArray("video");
                JSONArray auds = dash == null ? null
                        : dash.optJSONArray("audio");
                JSONObject bestV = null, bestA = null;
                if (vids != null) {
                    for (int i = 0; i < vids.length(); i++) {
                        JSONObject v = vids.getJSONObject(i);
                        if (v.optInt("id") <= 0
                                || v.optInt("id") > want) continue;
                        if (bestV == null
                                || v.optInt("id") > bestV.optInt("id")
                                || (v.optInt("id") == bestV.optInt("id")
                                && v.optLong("bandwidth")
                                > bestV.optLong("bandwidth")))
                            bestV = v;
                    }
                }
                if (auds != null) {
                    for (int i = 0; i < auds.length(); i++) {
                        JSONObject a = auds.getJSONObject(i);
                        if (bestA == null || a.optLong("bandwidth")
                                > bestA.optLong("bandwidth")) bestA = a;
                    }
                }
                if (bestV == null || bestA == null) {
                    out.put("code", -1);
                    out.put("message", "no dash stream");
                    return out;
                }
                JSONObject vo = new JSONObject(), ao = new JSONObject();
                vo.put("url", dashUrl(bestV));
                vo.put("codecs", bestV.optString("codecs"));
                vo.put("mime", bestV.optString("mimeType", "video/mp4"));
                ao.put("url", dashUrl(bestA));
                ao.put("codecs", bestA.optString("codecs"));
                ao.put("mime", bestA.optString("mimeType", "audio/mp4"));
                JSONArray tracks = new JSONArray();
                if (vids != null) {
                    for (int i = 0; i < vids.length(); i++) {
                        JSONObject t = vids.getJSONObject(i);
                        if (t.optInt("id") <= 0
                                || t.optInt("id") > want) continue;
                        JSONObject to = new JSONObject();
                        to.put("id", t.optInt("id"));
                        to.put("url", dashUrl(t));
                        to.put("codecs", t.optString("codecs"));
                        to.put("mime", t.optString("mimeType", "video/mp4"));
                        to.put("width", t.optInt("width"));
                        to.put("height", t.optInt("height"));
                        tracks.put(to);
                    }
                }
                out.put("code", 0);
                out.put("tracks", tracks);
                out.put("quality", bestV.optInt("id"));
                out.put("video", vo);
                out.put("audio", ao);
                return out;
            }
            case "danmaku": {
                out.put("list", danmaku(q.getOrDefault("cid", "")));
                return out;
            }
            case "qrgen": {
                JSONObject d = rawGet("https://passport.bilibili.com"
                        + "/x/passport-login/web/qrcode/generate", null);
                JSONObject data = d.getJSONObject("data");
                out.put("url", data.getString("url"));
                out.put("key", data.getString("qrcode_key"));
                return out;
            }
            case "qrpoll": {
                out.put("code", qrPoll(q.getOrDefault("key", "")));
                return out;
            }
            case "logout": {
                clearCookies();
                out.put("ok", true);
                return out;
            }
            case "action": {
                return action(q);
            }
            case "subcomments": {
                JSONObject d = bili("/x/v2/reply/reply", params(
                        "type", "1", "oid", q.getOrDefault("oid", ""),
                        "root", q.getOrDefault("root", ""), "ps", "10",
                        "pn", q.getOrDefault("pn", "1")));
                JSONObject data = d.optJSONObject("data");
                out.put("list", normComments(data == null ? null
                        : data.optJSONArray("replies")));
                JSONObject page = data == null ? null
                        : data.optJSONObject("page");
                out.put("count", page == null ? 0 : page.optLong("count"));
                return out;
            }
            case "postcomment":
                return postComment(q);
            case "uploadimg":
                return uploadImage(q);
            case "upseasons": {
                JSONObject d = bili(
                        "/x/polymer/web-space/seasons_series_list",
                        params("mid", q.getOrDefault("mid", ""),
                                "page_num", "1", "page_size", "50"));
                JSONObject data = d.optJSONObject("data");
                JSONObject il = data == null ? null
                        : data.optJSONObject("items_lists");
                JSONArray list = new JSONArray();
                String[] kinds = {"seasons_list", "series_list"};
                for (String kind : kinds) {
                    JSONArray arr = il == null ? null
                            : il.optJSONArray(kind);
                    if (arr == null) continue;
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject meta = arr.getJSONObject(i)
                                .optJSONObject("meta");
                        if (meta == null) continue;
                        JSONObject item = new JSONObject();
                        long id = meta.optLong("season_id");
                        if (id == 0) id = meta.optLong("series_id");
                        item.put("id", id);
                        item.put("kind", "seasons_list".equals(kind)
                                ? "season" : "series");
                        String title = meta.optString("title");
                        if (title.isEmpty()) title = meta.optString("name");
                        item.put("title", title);
                        item.put("cover", https(meta.optString("cover")));
                        item.put("total", meta.optLong("total"));
                        list.put(item);
                    }
                }
                out.put("code", d.optInt("code"));
                out.put("list", list);
                return out;
            }
            case "upseasonvideos": {
                JSONObject d;
                if ("series".equals(q.getOrDefault("kind", ""))) {
                    d = bili("/x/series/archives", params(
                            "mid", q.getOrDefault("mid", ""),
                            "series_id", q.getOrDefault("id", ""),
                            "only_normal", "true", "sort", "desc",
                            "pn", "1", "ps", "50"));
                } else {
                    d = bili("/x/polymer/web-space/seasons_archives_list",
                            params("mid", q.getOrDefault("mid", ""),
                                    "season_id", q.getOrDefault("id", ""),
                                    "sort_reverse", "false",
                                    "page_num", "1", "page_size", "50"));
                }
                JSONObject data = d.optJSONObject("data");
                JSONArray arcs = data == null ? null
                        : data.optJSONArray("archives");
                JSONArray list = new JSONArray();
                if (arcs != null) {
                    for (int i = 0; i < arcs.length(); i++)
                        list.put(normVideo(arcs.getJSONObject(i)));
                }
                out.put("code", d.optInt("code"));
                out.put("list", list);
                return out;
            }
            case "updynamic": {
                JSONObject d = bili(
                        "/x/polymer/web-dynamic/v1/feed/space",
                        params("host_mid", q.getOrDefault("mid", ""),
                                "offset", q.getOrDefault("offset", "")));
                JSONObject data = d.optJSONObject("data");
                JSONArray items = data == null ? null
                        : data.optJSONArray("items");
                JSONArray list = new JSONArray();
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject mods = items.getJSONObject(i)
                                .optJSONObject("modules");
                        JSONObject dyn = mods == null ? null
                                : mods.optJSONObject("module_dynamic");
                        JSONObject desc = dyn == null ? null
                                : dyn.optJSONObject("desc");
                        JSONObject major = dyn == null ? null
                                : dyn.optJSONObject("major");
                        JSONObject draw = major == null ? null
                                : major.optJSONObject("draw");
                        JSONArray drawItems = draw == null ? null
                                : draw.optJSONArray("items");
                        JSONArray pics = new JSONArray();
                        if (drawItems != null) {
                            for (int j = 0; j < drawItems.length(); j++)
                                pics.put(https(drawItems.getJSONObject(j)
                                        .optString("src")));
                        }
                        JSONObject arc = major == null ? null
                                : major.optJSONObject("archive");
                        JSONObject author = mods == null ? null
                                : mods.optJSONObject("module_author");
                        JSONObject item = new JSONObject();
                        item.put("text", desc == null ? ""
                                : desc.optString("text"));
                        item.put("pics", pics);
                        item.put("bvid", arc == null ? ""
                                : arc.optString("bvid"));
                        item.put("title", arc == null ? ""
                                : arc.optString("title"));
                        item.put("cover", https(arc == null ? ""
                                : arc.optString("cover")));
                        item.put("time", author == null ? ""
                                : author.optString("pub_time"));
                        list.put(item);
                    }
                }
                out.put("code", d.optInt("code"));
                out.put("list", list);
                out.put("offset", data == null ? ""
                        : data.optString("offset"));
                out.put("has_more", data != null
                        && data.optBoolean("has_more"));
                return out;
            }
            case "livelist": {
                JSONObject d = bili("/room/v1/room/get_user_recommend",
                        params("page", q.getOrDefault("pn", "1"),
                                "page_size", "30"),
                        "api.live.bilibili.com");
                JSONArray raw = d.optJSONArray("data");
                JSONArray list = new JSONArray();
                if (raw != null) {
                    for (int i = 0; i < raw.length(); i++) {
                        JSONObject r = raw.getJSONObject(i);
                        JSONObject item = new JSONObject();
                        item.put("roomid", r.optLong("roomid"));
                        item.put("title", r.optString("title"));
                        item.put("uname", r.optString("uname"));
                        item.put("face", https(r.optString("face")));
                        String cover = r.optString("user_cover");
                        if (cover.isEmpty()) cover = r.optString("cover");
                        item.put("cover", https(cover));
                        item.put("online", r.optLong("online"));
                        item.put("area", r.optString("area_v2_name"));
                        list.put(item);
                    }
                }
                out.put("code", d.optInt("code"));
                out.put("list", list);
                return out;
            }
            case "liveroom": {
                String rid = q.getOrDefault("roomid", "");
                JSONObject info = bili("/room/v1/Room/get_info",
                        params("room_id", rid), "api.live.bilibili.com");
                JSONObject ri = info.optJSONObject("data");
                JSONObject play = bili(
                        "/xlive/web-room/v2/index/getRoomPlayInfo",
                        params("room_id", rid, "protocol", "0,1",
                                "format", "0,1,2", "codec", "0,1",
                                "qn", "10000", "platform", "web",
                                "ptype", "8"),
                        "api.live.bilibili.com");
                String url = "";
                JSONObject pdata = play.optJSONObject("data");
                JSONObject pinfo = pdata == null ? null
                        : pdata.optJSONObject("playurl_info");
                JSONObject playurl = pinfo == null ? null
                        : pinfo.optJSONObject("playurl");
                JSONArray streams = playurl == null ? null
                        : playurl.optJSONArray("stream");
                if (streams != null) {
                    for (int i = 0; i < streams.length(); i++) {
                        JSONObject stream = streams.getJSONObject(i);
                        JSONArray formats = stream.optJSONArray("format");
                        if (formats == null) continue;
                        for (int j = 0; j < formats.length(); j++) {
                            JSONObject format = formats.getJSONObject(j);
                            JSONArray codecs = format.optJSONArray("codec");
                            if (codecs == null) continue;
                            for (int k = 0; k < codecs.length(); k++) {
                                JSONObject codec = codecs.getJSONObject(k);
                                if ("http_hls".equals(stream.optString(
                                            "protocol_name"))
                                        && "ts".equals(format.optString(
                                            "format_name"))
                                        && "avc".equals(codec.optString(
                                            "codec_name"))) {
                                    JSONArray ui = codec.optJSONArray(
                                            "url_info");
                                    JSONObject first = ui == null
                                            || ui.length() == 0
                                            ? new JSONObject()
                                            : ui.getJSONObject(0);
                                    url = first.optString("host")
                                            + codec.optString("base_url")
                                            + first.optString("extra");
                                }
                            }
                        }
                    }
                }
                JSONObject conf = bili("/room/v1/Danmu/getConf",
                        params("room_id", rid, "platform", "pc",
                                "player", "web"),
                        "api.live.bilibili.com");
                JSONObject cdata = conf.optJSONObject("data");
                JSONArray hosts = cdata == null ? null
                        : cdata.optJSONArray("host_server_list");
                out.put("dm_token", cdata == null ? ""
                        : cdata.optString("token"));
                out.put("dm_host", hosts == null || hosts.length() == 0
                        ? "broadcastlv.chat.bilibili.com"
                        : hosts.getJSONObject(0).optString("host"));
                out.put("code", play.optInt("code"));
                out.put("title", ri == null ? "" : ri.optString("title"));
                out.put("online", ri == null ? 0 : ri.optLong("online"));
                out.put("live_status",
                        ri == null ? 0 : ri.optInt("live_status"));
                out.put("uid", ri == null ? 0 : ri.optLong("uid"));
                out.put("url", url);
                return out;
            }
            case "actionstate": {
                String aid = q.getOrDefault("aid", "");
                JSONObject like = bili(
                        "/x/web-interface/archive/has/like",
                        params("aid", aid));
                JSONObject coin = bili(
                        "/x/web-interface/archive/coins",
                        params("aid", aid));
                JSONObject fav = bili("/x/v2/fav/video/favoured",
                        params("aid", aid));
                JSONObject coinData = coin.optJSONObject("data");
                JSONObject favData = fav.optJSONObject("data");
                out.put("liked", like.optInt("data") != 0);
                out.put("coined", coinData == null ? 0
                        : coinData.optInt("multiply"));
                out.put("faved", favData != null
                        && favData.optBoolean("favoured"));
                return out;
            }
            case "postdanmaku":
                return postDanmaku(q);
            case "myhistory":
                return myHistory(q);
            case "favfolders": {
                String mid = param(q, "mid");
                if (mid == null) mid = prefs.getString("DedeUserID", "");
                Map<String, String> fp = params("up_mid", mid);
                if (param(q, "rid") != null) {
                    fp.put("rid", q.get("rid"));
                    fp.put("type", "2");
                }
                JSONObject d = bili("/x/v3/fav/folder/created/list-all", fp);
                JSONObject data = d.optJSONObject("data");
                JSONArray raw = data == null ? null : data.optJSONArray("list");
                JSONArray list = new JSONArray();
                if (raw != null) {
                    for (int i = 0; i < raw.length(); i++) {
                        JSONObject f = raw.getJSONObject(i);
                        JSONObject item = new JSONObject();
                        item.put("id", f.optLong("id"));
                        item.put("title", f.optString("title"));
                        item.put("count", f.optLong("media_count"));
                        item.put("faved", f.optInt("fav_state") != 0);
                        list.put(item);
                    }
                }
                out.put("code", d.optInt("code"));
                out.put("list", list);
                return out;
            }
            case "favlist": {
                JSONObject d = bili("/x/v3/fav/resource/list", params(
                        "media_id", q.getOrDefault("media_id", ""),
                        "pn", q.getOrDefault("pn", "1"), "ps", "20",
                        "platform", "web"));
                JSONObject data = d.optJSONObject("data");
                JSONArray medias = data == null ? null
                        : data.optJSONArray("medias");
                JSONArray list = new JSONArray();
                if (medias != null) {
                    for (int i = 0; i < medias.length(); i++) {
                        list.put(normFavMedia(medias.getJSONObject(i)));
                    }
                }
                out.put("list", list);
                out.put("has_more", data != null && data.optBoolean("has_more"));
                return out;
            }
            case "followings": {
                String mid = param(q, "mid");
                if (mid == null) mid = prefs.getString("DedeUserID", "");
                JSONObject d = bili("/x/relation/followings", params(
                        "vmid", mid, "pn", q.getOrDefault("pn", "1"),
                        "ps", "50", "order_type", "attention"));
                JSONObject data = d.optJSONObject("data");
                JSONArray raw = data == null ? null : data.optJSONArray("list");
                JSONArray list = new JSONArray();
                if (raw != null) {
                    for (int i = 0; i < raw.length(); i++) {
                        JSONObject u = raw.getJSONObject(i);
                        JSONObject item = new JSONObject();
                        item.put("mid", u.optLong("mid"));
                        item.put("uname", u.optString("uname"));
                        item.put("face", https(u.optString("face")));
                        item.put("sign", u.optString("sign"));
                        list.put(item);
                    }
                }
                out.put("code", d.optInt("code"));
                out.put("list", list);
                out.put("total", data == null ? 0 : data.optLong("total"));
                return out;
            }
            case "upvideos": {
                JSONObject d = bili("/x/space/arc/search", params(
                        "mid", q.getOrDefault("mid", ""),
                        "pn", q.getOrDefault("pn", "1"), "ps", "24",
                        "order", "pubdate"));
                JSONObject data = d.optJSONObject("data");
                JSONObject lst = data == null ? null
                        : data.optJSONObject("list");
                JSONArray vlist = lst == null ? null
                        : lst.optJSONArray("vlist");
                JSONArray list = new JSONArray();
                if (vlist != null) {
                    for (int i = 0; i < vlist.length(); i++) {
                        JSONObject v = vlist.getJSONObject(i);
                        JSONObject nv = normVideo(v);
                        nv.put("pic", https(v.optString("pic")));
                        list.put(nv);
                    }
                }
                out.put("list", list);
                return out;
            }
            case "unread":
                return unread();
            case "msgfeed":
                return msgFeed(q.getOrDefault("type", "reply"));
            case "dmsessions":
                return dmSessions();
            case "dmmessages":
                return dmMessages(q.getOrDefault("talker_id", ""));
            case "dmsend":
                return dmSend(q.getOrDefault("talker_id", ""),
                        q.getOrDefault("message", ""));
            case "emotes":
                return emotes();
            case "suggest":
                return suggest(q.getOrDefault("keyword", ""));
            default:
                throw new IllegalArgumentException("unknown route " + route);
        }
    }

    /** Poll QR login; on success capture session cookies. */
    private int qrPoll(String key) throws Exception {
        String url = "https://passport.bilibili.com"
                + "/x/passport-login/web/qrcode/poll?qrcode_key="
                + URLEncoder.encode(key, "UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Referer", "https://www.bilibili.com/");
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                c.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        }
        List<String> setCookies = c.getHeaderFields().get("Set-Cookie");
        c.disconnect();
        JSONObject d = new JSONObject(sb.toString());
        JSONObject data = d.optJSONObject("data");
        int code = data == null ? -1 : data.optInt("code", -1);
        if (code == 0 && setCookies != null) {
            StringBuilder cookies = new StringBuilder();
            for (String sc : setCookies) {
                String pair = sc.split(";", 2)[0];
                if (cookies.length() > 0) cookies.append("; ");
                cookies.append(pair);
            }
            if (cookies.toString().contains("SESSDATA=")) {
                setCookiesFromString(cookies.toString());
                return 0;
            }
            return -2;
        }
        return code;
    }

    /** Fetch and parse the danmaku XML (raw-deflate compressed). */
    private JSONArray danmaku(String cid) throws Exception {
        String url = "https://api.bilibili.com/x/v1/dm/list.so?oid=" + cid;
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Referer", "https://www.bilibili.com/");
        byte[] raw;
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
            raw = buf.toByteArray();
        } finally {
            c.disconnect();
        }
        String xml = new String(raw, StandardCharsets.UTF_8);
        if (!xml.contains("<d ")) {
            Inflater inflater = new Inflater(true);
            inflater.setInput(raw);
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            while (!inflater.finished()) {
                int n = inflater.inflate(chunk);
                if (n == 0) break;
                buf.write(chunk, 0, n);
            }
            inflater.end();
            xml = buf.toString("UTF-8");
        }
        List<JSONObject> items = new ArrayList<>();
        Matcher m = Pattern.compile("<d p=\"([^\"]+)\">([^<]*)</d>")
                .matcher(xml);
        while (m.find()) {
            String[] f = m.group(1).split(",");
            if (f.length < 4) continue;
            int mode;
            try {
                mode = Integer.parseInt(f[1]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (mode < 1 || mode > 6) continue; // skip special danmaku
            JSONObject item = new JSONObject();
            item.put("t", Double.parseDouble(f[0]));
            item.put("m", (mode == 4 || mode == 5) ? mode : 1);
            item.put("s", Integer.parseInt(f[2]));
            item.put("c", Long.parseLong(f[3]));
            item.put("x", unescapeXml(m.group(2)));
            items.add(item);
        }
        Collections.sort(items, Comparator.comparingDouble(
                o -> o.optDouble("t")));
        if (items.size() > 4000) {
            List<JSONObject> thinned = new ArrayList<>();
            double step = items.size() / 4000.0;
            for (int i = 0; i < 4000; i++) {
                thinned.add(items.get((int) (i * step)));
            }
            items = thinned;
        }
        JSONArray out = new JSONArray();
        for (JSONObject item : items) out.put(item);
        return out;
    }

    private static String unescapeXml(String s) {
        Matcher num = Pattern.compile("&#(x[0-9a-fA-F]+|\\d+);")
                .matcher(s);
        StringBuffer sb = new StringBuffer();
        while (num.find()) {
            String body = num.group(1);
            int cp;
            try {
                cp = body.startsWith("x")
                        ? Integer.parseInt(body.substring(1), 16)
                        : Integer.parseInt(body);
            } catch (NumberFormatException e) {
                cp = -1;
            }
            String rep = cp > 0 && cp <= 0x10FFFF
                    ? new String(Character.toChars(cp))
                    : num.group(0);
            num.appendReplacement(sb,
                    Matcher.quoteReplacement(rep));
        }
        num.appendTail(sb);
        return sb.toString().replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    private JSONObject biliPost(String path, Map<String, String> form)
            throws Exception {
        return biliPost(path, form, "api.bilibili.com");
    }

    private JSONObject biliPost(String path, Map<String, String> form,
                                String host) throws Exception {
        StringBuilder body = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (body.length() > 0) body.append('&');
            body.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=')
                    .append(URLEncoder.encode(e.getValue(), "UTF-8"));
        }
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://" + host + path).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Referer", "https://www.bilibili.com/");
        c.setRequestProperty("Origin", "https://www.bilibili.com");
        c.setRequestProperty("Content-Type",
                "application/x-www-form-urlencoded");
        String login = cookieHeader();
        try {
            String fp = "buvid3=" + buvid3(false) + "; buvid4="
                    + prefs.getString("buvid4", "");
            login = login == null ? fp : login + "; " + fp;
        } catch (Exception ignored) {}
        if (login != null) c.setRequestProperty("Cookie", login);
        try (OutputStream os = c.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        StringBuilder sb = new StringBuilder();
        InputStream in = c.getResponseCode() >= 400
                ? c.getErrorStream() : c.getInputStream();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        } finally {
            c.disconnect();
        }
        return new JSONObject(sb.toString());
    }

    /** Like / coin / favorite / follow. Requires login. */
    private JSONObject action(Map<String, String> q) throws Exception {
        JSONObject out = new JSONObject();
        if (!isLoggedIn()) {
            out.put("code", -101);
            out.put("message", "未登录");
            return out;
        }
        String csrf = prefs.getString("bili_jct", "");
        String kind = q.getOrDefault("type", "");
        JSONObject d;
        switch (kind) {
            case "like":
                d = biliPost("/x/web-interface/archive/like", params(
                        "aid", q.getOrDefault("aid", ""),
                        "bvid", q.getOrDefault("bvid", ""),
                        "like", q.getOrDefault("like", "1"),
                        "csrf", csrf));
                break;
            case "coin":
                d = biliPost("/x/web-interface/coin/add", params(
                        "aid", q.getOrDefault("aid", ""),
                        "multiply", q.getOrDefault("multiply", "1"),
                        "select_like", q.getOrDefault("select_like", "0"),
                        "cross_domain", "true", "csrf", csrf));
                break;
            case "livedm":
                d = biliPost("/msg/send", params(
                        "bubble", "0", "msg", q.getOrDefault("msg", ""),
                        "color", "16777215", "mode", "1",
                        "fontsize", "25",
                        "rnd", String.valueOf(
                                System.currentTimeMillis() / 1000),
                        "roomid", q.getOrDefault("roomid", ""),
                        "csrf", csrf, "csrf_token", csrf),
                        "api.live.bilibili.com");
                break;
            case "dynamic":
                d = biliPost("/dynamic_svr/v1/dynamic_svr/create", params(
                        "dynamic_id", "0", "type", "4", "rid", "0",
                        "content", q.getOrDefault("content", ""),
                        "extension", "{\"emoji_type\":1}",
                        "at_uids", "", "ctrl", "[]", "csrf", csrf),
                        "api.vc.bilibili.com");
                break;
            case "commentlike":
                d = biliPost("/x/v2/reply/action", params(
                        "type", "1", "oid", q.getOrDefault("oid", ""),
                        "rpid", q.getOrDefault("rpid", ""),
                        "action", "1", "csrf", csrf));
                break;
            case "follow":
            case "unfollow":
                d = biliPost("/x/relation/modify", params(
                        "fid", q.getOrDefault("mid", ""),
                        "act", "follow".equals(kind) ? "1" : "2",
                        "re_src", "11", "csrf", csrf));
                break;
            case "fav": {
                String add = q.getOrDefault("add", "");
                String del = q.getOrDefault("del", "");
                if (add.isEmpty() && del.isEmpty()) {
                    JSONObject folders = bili(
                            "/x/v3/fav/folder/created/list-all",
                            params("up_mid",
                                    prefs.getString("DedeUserID", "")));
                    JSONObject data = folders.optJSONObject("data");
                    JSONArray list = data == null ? null
                            : data.optJSONArray("list");
                    if (list == null || list.length() == 0) {
                        out.put("code", -1);
                        out.put("message", "没有收藏夹");
                        return out;
                    }
                    add = String.valueOf(
                            list.getJSONObject(0).optLong("id"));
                }
                Map<String, String> form = params(
                        "rid", q.getOrDefault("aid", ""), "type", "2",
                        "csrf", csrf);
                if (!add.isEmpty()) form.put("add_media_ids", add);
                if (!del.isEmpty()) form.put("del_media_ids", del);
                d = biliPost("/x/v3/fav/resource/deal", form);
                break;
            }
            default:
                out.put("code", -1);
                out.put("message", "unknown action");
                return out;
        }
        out.put("code", d.optInt("code", -1));
        out.put("message", messageOf(d, "操作失败"));
        return out;
    }

    private static JSONArray normComments(JSONArray replies)
            throws Exception {
        JSONArray out = new JSONArray();
        if (replies == null) return out;
        for (int i = 0; i < replies.length(); i++) {
            JSONObject r = replies.getJSONObject(i);
            JSONObject m = r.optJSONObject("member");
            JSONObject content = r.optJSONObject("content");
            JSONObject c = new JSONObject();
            c.put("rpid", r.optLong("rpid"));
            c.put("mid", m == null ? 0 : m.optLong("mid"));
            c.put("uname", m == null ? "" : m.optString("uname"));
            c.put("avatar", https(m == null ? "" : m.optString("avatar")));
            c.put("message", content == null ? ""
                    : content.optString("message"));
            JSONArray pics = new JSONArray();
            JSONArray rawPics = content == null ? null
                    : content.optJSONArray("pictures");
            if (rawPics != null) {
                for (int k = 0; k < rawPics.length(); k++) {
                    pics.put(https(rawPics.getJSONObject(k)
                            .optString("img_src")));
                }
            }
            c.put("pictures", pics);
            JSONObject mlv = m == null ? null
                    : m.optJSONObject("level_info");
            c.put("level", mlv == null ? 0
                    : mlv.optInt("current_level"));
            c.put("like", r.optLong("like"));
            c.put("ctime", r.optLong("ctime"));
            c.put("rcount", r.optLong("rcount"));
            out.put(c);
        }
        return out;
    }

    private JSONObject uploadImage(Map<String, String> q) throws Exception {
        JSONObject out = new JSONObject();
        if (!isLoggedIn()) {
            out.put("code", -101);
            out.put("message", "未登录");
            return out;
        }
        byte[] raw = android.util.Base64.decode(
                q.getOrDefault("__body", ""), android.util.Base64.DEFAULT);
        if (raw.length == 0) {
            out.put("code", -400);
            out.put("message", "没有图片数据");
            return out;
        }
        String boundary = "----BiliTube" + System.currentTimeMillis();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (String[] f : new String[][]{
                {"category", "daily"}, {"biz", "new_dyn"}}) {
            body.write(("--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\""
                    + f[0] + "\"\r\n\r\n" + f[1] + "\r\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
        body.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file_up\"; "
                + "filename=\"comment.jpg\"\r\n"
                + "Content-Type: image/jpeg\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        body.write(raw);
        body.write(("\r\n--" + boundary + "--\r\n")
                .getBytes(StandardCharsets.UTF_8));
        String csrf = prefs.getString("bili_jct", "");
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://api.bilibili.com/x/dynamic/feed/draw/upload_bfs"
                        + "?csrf=" + csrf).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Referer", "https://www.bilibili.com/");
        c.setRequestProperty("Origin", "https://www.bilibili.com");
        c.setRequestProperty("Content-Type",
                "multipart/form-data; boundary=" + boundary);
        String login = cookieHeader();
        try {
            String fp = "buvid3=" + buvid3(false) + "; buvid4="
                    + prefs.getString("buvid4", "");
            login = login == null ? fp : login + "; " + fp;
        } catch (Exception ignored) {}
        if (login != null) c.setRequestProperty("Cookie", login);
        try (OutputStream os = c.getOutputStream()) {
            os.write(body.toByteArray());
        }
        StringBuilder sb = new StringBuilder();
        InputStream in = c.getResponseCode() >= 400
                ? c.getErrorStream() : c.getInputStream();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        } finally {
            c.disconnect();
        }
        JSONObject d = new JSONObject(sb.toString());
        JSONObject data = d.optJSONObject("data");
        out.put("code", d.optInt("code", -1));
        out.put("message", messageOf(d, "上传失败"));
        out.put("image_url", data == null ? ""
                : https(data.optString("image_url")));
        out.put("image_width", data == null ? 0
                : data.optInt("image_width"));
        out.put("image_height", data == null ? 0
                : data.optInt("image_height"));
        return out;
    }

    private JSONObject postComment(Map<String, String> q) throws Exception {
        JSONObject out = new JSONObject();
        if (!isLoggedIn()) {
            out.put("code", -101);
            out.put("message", "未登录");
            return out;
        }
        Map<String, String> form = params(
                "type", "1", "oid", q.getOrDefault("oid", ""),
                "message", q.getOrDefault("message", ""), "plat", "2",
                "csrf", prefs.getString("bili_jct", ""));
        if (param(q, "root") != null) {
            form.put("root", q.get("root"));
            String parent = param(q, "parent");
            form.put("parent", parent == null ? q.get("root") : parent);
        }
        if (param(q, "pictures") != null) {
            form.put("pictures", q.get("pictures"));
        }
        JSONObject d = biliPost("/x/v2/reply/add", form);
        JSONObject data = d.optJSONObject("data");
        JSONObject reply = data == null ? null : data.optJSONObject("reply");
        out.put("code", d.optInt("code", -1));
        out.put("message", messageOf(d, "评论失败"));
        if (reply != null) {
            JSONArray one = new JSONArray();
            one.put(reply);
            out.put("reply", normComments(one).getJSONObject(0));
        }
        return out;
    }

    private JSONObject postDanmaku(Map<String, String> q) throws Exception {
        JSONObject out = new JSONObject();
        if (!isLoggedIn()) {
            out.put("code", -101);
            out.put("message", "未登录");
            return out;
        }
        JSONObject d = biliPost("/x/v2/dm/post", params(
                "type", "1", "oid", q.getOrDefault("cid", ""),
                "msg", q.getOrDefault("msg", ""),
                "aid", q.getOrDefault("aid", ""),
                "progress", q.getOrDefault("progress", "0"),
                "color", "16777215", "fontsize", "25", "pool", "0",
                "mode", "1", "plat", "1",
                "csrf", prefs.getString("bili_jct", "")));
        out.put("code", d.optInt("code", -1));
        out.put("message", messageOf(d, "弹幕发送失败"));
        return out;
    }

    private JSONObject myHistory(Map<String, String> q) throws Exception {
        Map<String, String> p = params("ps", "20", "business", "archive");
        if (q.containsKey("max") && !q.get("max").equals("0")) {
            p.put("max", q.get("max"));
            p.put("view_at", q.getOrDefault("view_at", "0"));
        }
        JSONObject d = bili("/x/web-interface/history/cursor", p);
        JSONObject data = d.optJSONObject("data");
        JSONArray raw = data == null ? null : data.optJSONArray("list");
        JSONArray list = new JSONArray();
        if (raw != null) {
            for (int i = 0; i < raw.length(); i++) {
                JSONObject h = raw.getJSONObject(i);
                JSONObject hist = h.optJSONObject("history");
                if (hist == null || !"archive".equals(
                        hist.optString("business"))
                        || hist.optString("bvid").isEmpty()) continue;
                JSONObject item = new JSONObject();
                item.put("bvid", hist.optString("bvid"));
                item.put("aid", hist.optLong("oid"));
                item.put("title", h.optString("title"));
                item.put("pic", https(h.optString("cover")));
                item.put("duration", h.optLong("duration"));
                item.put("pubdate", h.optLong("view_at"));
                item.put("desc", "");
                item.put("tname", h.optString("tag_name"));
                item.put("progress", h.optLong("progress"));
                JSONObject owner = new JSONObject();
                owner.put("mid", h.optLong("author_mid"));
                owner.put("name", h.optString("author_name"));
                owner.put("face", https(h.optString("author_face")));
                item.put("owner", owner);
                item.put("stat", emptyStat());
                list.put(item);
            }
        }
        JSONObject cursor = data == null ? null : data.optJSONObject("cursor");
        JSONObject cur = new JSONObject();
        cur.put("max", cursor == null ? 0 : cursor.optLong("max"));
        cur.put("view_at", cursor == null ? 0 : cursor.optLong("view_at"));
        JSONObject out = new JSONObject();
        out.put("code", d.optInt("code"));
        out.put("list", list);
        out.put("cursor", cur);
        return out;
    }

    private static JSONObject emptyStat() throws Exception {
        JSONObject s = new JSONObject();
        for (String k : new String[]{"view", "danmaku", "like", "coin",
                "favorite", "share", "reply"}) s.put(k, 0);
        return s;
    }

    private static JSONObject normFavMedia(JSONObject m) throws Exception {
        JSONObject upper = m.optJSONObject("upper");
        JSONObject cnt = m.optJSONObject("cnt_info");
        JSONObject item = new JSONObject();
        item.put("bvid", m.optString("bvid"));
        item.put("aid", m.optLong("id"));
        item.put("title", m.optString("title"));
        item.put("pic", https(m.optString("cover")));
        item.put("duration", m.optLong("duration"));
        item.put("pubdate", m.optLong("pubtime"));
        item.put("desc", m.optString("intro"));
        item.put("tname", "");
        JSONObject owner = new JSONObject();
        owner.put("mid", upper == null ? 0 : upper.optLong("mid"));
        owner.put("name", upper == null ? "" : upper.optString("name"));
        owner.put("face", https(upper == null ? ""
                : upper.optString("face")));
        item.put("owner", owner);
        JSONObject stat = emptyStat();
        stat.put("view", cnt == null ? 0 : cnt.optLong("play"));
        stat.put("danmaku", cnt == null ? 0 : cnt.optLong("danmaku"));
        stat.put("favorite", cnt == null ? 0 : cnt.optLong("collect"));
        item.put("stat", stat);
        return item;
    }

    private JSONObject unread() throws Exception {
        JSONObject out = new JSONObject();
        if (!isLoggedIn()) {
            out.put("code", -101);
            out.put("reply", 0); out.put("at", 0);
            out.put("like", 0); out.put("dm", 0);
            return out;
        }
        JSONObject d = bili("/x/msgfeed/unread",
                params("build", "0", "mobi_app", "web"));
        JSONObject data = d.optJSONObject("data");
        long dm = 0;
        try {
            JSONObject dd = bili(
                    "/session_svr/v1/session_svr/single_unread",
                    params("build", "0", "mobi_app", "web"),
                    "api.vc.bilibili.com");
            JSONObject ddata = dd.optJSONObject("data");
            if (ddata != null) {
                dm = ddata.optLong("unfollow_unread")
                        + ddata.optLong("follow_unread");
            }
        } catch (Exception ignored) {}
        out.put("code", d.optInt("code"));
        out.put("reply", data == null ? 0 : data.optLong("reply"));
        out.put("at", data == null ? 0 : data.optLong("at"));
        out.put("like", data == null ? 0 : data.optLong("like"));
        out.put("dm", dm);
        return out;
    }

    private JSONObject msgFeed(String kind) throws Exception {
        if (!kind.equals("reply") && !kind.equals("at")
                && !kind.equals("like")) kind = "reply";
        JSONObject d = bili("/x/msgfeed/" + kind, params(
                "platform", "web", "build", "0", "mobi_app", "web"));
        JSONObject data = d.optJSONObject("data");
        JSONArray items = data == null ? null : data.optJSONArray("items");
        if (items == null && data != null) {
            JSONObject total = data.optJSONObject("total");
            JSONObject latest = data.optJSONObject("latest");
            items = total != null ? total.optJSONArray("items")
                    : latest == null ? null : latest.optJSONArray("items");
        }
        JSONArray list = new JSONArray();
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                JSONObject user = it.optJSONObject("user");
                JSONArray users = it.optJSONArray("users");
                if (users != null && users.length() > 0) {
                    user = users.getJSONObject(0);
                }
                JSONObject item = it.optJSONObject("item");
                JSONObject o = new JSONObject();
                o.put("mid", user == null ? 0 : user.optLong("mid"));
                o.put("uname", user == null ? ""
                        : user.optString("nickname"));
                o.put("avatar", https(user == null ? ""
                        : user.optString("avatar")));
                o.put("title", item == null ? "" : item.optString("title"));
                o.put("content", item == null ? ""
                        : item.optString("source_content"));
                o.put("target", item == null ? ""
                        : item.optString("target_reply_content"));
                o.put("uri", item == null ? "" : item.optString("uri"));
                String bvSrc = item == null ? ""
                        : item.optString("uri") + " "
                        + item.optString("business_id");
                java.util.regex.Matcher bvM = java.util.regex.Pattern
                        .compile("BV[0-9A-Za-z]+").matcher(bvSrc);
                o.put("bvid", bvM.find() ? bvM.group() : "");
                long time = it.optLong("reply_time");
                if (time == 0) time = it.optLong("like_time");
                if (time == 0) time = it.optLong("at_time");
                o.put("time", time);
                o.put("count", it.optLong("counts"));
                list.put(o);
            }
        }
        JSONObject out = new JSONObject();
        out.put("code", d.optInt("code"));
        out.put("list", list);
        return out;
    }

    private static JSONObject parseDm(JSONObject msg) throws Exception {
        JSONObject raw = new JSONObject();
        try {
            raw = new JSONObject(msg.optString("content", "{}"));
        } catch (Exception ignored) {}
        int type = msg.optInt("msg_type", 1);
        String content = raw.optString("content");
        if (content.isEmpty()) {
            java.util.List<String> texts = new java.util.ArrayList<>();
            collectTexts(raw, "", texts);
            for (String t : texts) {
                if (t.length() > content.length()) content = t;
            }
        }
        String image = raw.optString("url");
        if (image.isEmpty()) image = raw.optString("pic");
        if (image.isEmpty()) image = raw.optString("image");
        if (image.isEmpty()) image = raw.optString("img_url");
        String cover = raw.optString("cover");
        if (cover.isEmpty()) cover = raw.optString("thumb");
        String title = raw.optString("title");
        if (content.isEmpty() && image.isEmpty() && title.isEmpty()) {
            content = type == 2 ? "[图片]" : type == 3 ? "[语音]"
                    : type == 6 ? "[表情]" : "[分享]";
        }
        JSONObject o = new JSONObject();
        o.put("type", type);
        o.put("content", content);
        o.put("image", https(image));
        o.put("cover", https(cover));
        o.put("title", title);
        o.put("bvid", raw.optString("bvid"));
        o.put("width", raw.optInt("width"));
        o.put("height", raw.optInt("height"));
        return o;
    }

    private static void collectTexts(Object obj, String key,
            java.util.List<String> out) {
        java.util.Set<String> skip = new java.util.HashSet<>(
                java.util.Arrays.asList("title", "cover", "thumb", "url",
                        "pic", "image", "img_url", "bvid", "jump_url",
                        "link", "icon", "face", "avatar"));
        if (obj instanceof JSONObject) {
            JSONObject o = (JSONObject) obj;
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                collectTexts(o.opt(k), k, out);
            }
        } else if (obj instanceof JSONArray) {
            JSONArray a = (JSONArray) obj;
            for (int i = 0; i < a.length(); i++) {
                collectTexts(a.opt(i), key, out);
            }
        } else if (obj instanceof String) {
            String t = ((String) obj).trim();
            if (t.length() > 1 && !t.startsWith("http")
                    && !skip.contains(key)) {
                out.add(t);
            }
        }
    }

    private static String dmContent(JSONObject msg) {
        try {
            JSONObject parsed = parseDm(msg);
            String title = parsed.optString("title");
            return title.isEmpty() ? parsed.optString("content") : title;
        } catch (Exception e) {
            return "[消息]";
        }
    }

    private JSONObject emotes() throws Exception {
        JSONObject d = bili("/x/emote/user/panel/web",
                params("business", "reply"));
        JSONObject data = d.optJSONObject("data");
        JSONArray pkgs = data == null ? null
                : data.optJSONArray("packages");
        JSONObject map = new JSONObject();
        if (pkgs != null) {
            for (int i = 0; i < pkgs.length(); i++) {
                JSONArray emotes = pkgs.getJSONObject(i)
                        .optJSONArray("emote");
                if (emotes == null) continue;
                for (int j = 0; j < emotes.length(); j++) {
                    JSONObject e = emotes.getJSONObject(j);
                    if (!e.optString("text").isEmpty()
                            && !e.optString("url").isEmpty()) {
                        map.put(e.optString("text"),
                                https(e.optString("url")));
                    }
                }
            }
        }
        JSONObject out = new JSONObject();
        out.put("code", d.optInt("code"));
        out.put("map", map);
        return out;
    }

    private JSONObject dmSessions() throws Exception {
        JSONObject d = bili("/session_svr/v1/session_svr/get_sessions",
                params("session_type", "1", "group_fold", "1",
                        "unfollow_fold", "0", "sort_rule", "2",
                        "build", "0", "mobi_app", "web"),
                "api.vc.bilibili.com");
        JSONObject data = d.optJSONObject("data");
        JSONArray sessions = data == null ? null
                : data.optJSONArray("session_list");
        JSONArray list = new JSONArray();
        if (sessions != null) {
            for (int i = 0; i < sessions.length(); i++) {
                JSONObject s = sessions.getJSONObject(i);
                JSONObject last = s.optJSONObject("last_msg");
                JSONObject info = s.optJSONObject("account_info");
                JSONObject o = new JSONObject();
                o.put("talker_id", s.optLong("talker_id"));
                o.put("uname", info == null ? "" : info.optString("name"));
                o.put("avatar", https(info == null ? ""
                        : info.optString("pic")));
                o.put("unread", s.optLong("unread_count"));
                o.put("last", last == null ? "" : dmContent(last));
                o.put("time", last == null ? 0
                        : last.optLong("timestamp"));
                list.put(o);
            }
        }
        JSONObject out = new JSONObject();
        out.put("code", d.optInt("code"));
        out.put("list", list);
        return out;
    }

    private JSONObject dmMessages(String talkerId) throws Exception {
        JSONObject d = bili("/svr_sync/v1/svr_sync/fetch_session_msgs",
                params("talker_id", talkerId, "session_type", "1",
                        "size", "30", "build", "0", "mobi_app", "web"),
                "api.vc.bilibili.com");
        JSONObject data = d.optJSONObject("data");
        JSONArray msgs = data == null ? null
                : data.optJSONArray("messages");
        long myMid = 0;
        try {
            myMid = Long.parseLong(prefs.getString("DedeUserID", "0"));
        } catch (Exception ignored) {}
        JSONArray list = new JSONArray();
        if (msgs != null) {
            for (int i = msgs.length() - 1; i >= 0; i--) {
                JSONObject m = msgs.getJSONObject(i);
                JSONObject o = parseDm(m);
                o.put("mine", m.optLong("sender_uid") == myMid);
                o.put("time", m.optLong("timestamp"));
                list.put(o);
            }
        }
        JSONObject out = new JSONObject();
        out.put("code", d.optInt("code"));
        out.put("list", list);
        return out;
    }

    private JSONObject dmSend(String talkerId, String message)
            throws Exception {
        JSONObject out = new JSONObject();
        if (!isLoggedIn()) {
            out.put("code", -101);
            out.put("message", "未登录");
            return out;
        }
        JSONObject content = new JSONObject();
        content.put("content", message);
        String csrf = prefs.getString("bili_jct", "");
        JSONObject d = biliPost("/web_im/v1/web_im/send_msg", params(
                "msg[sender_uid]", prefs.getString("DedeUserID", ""),
                "msg[receiver_id]", talkerId,
                "msg[receiver_type]", "1",
                "msg[msg_type]", "1",
                "msg[msg_status]", "0",
                "msg[content]", content.toString(),
                "msg[timestamp]",
                String.valueOf(System.currentTimeMillis() / 1000),
                "msg[dev_id]",
                java.util.UUID.randomUUID().toString().toUpperCase(),
                "csrf", csrf, "csrf_token", csrf,
                "build", "0", "mobi_app", "web"),
                "api.vc.bilibili.com");
        out.put("code", d.optInt("code", -1));
        out.put("message", messageOf(d, "发送失败"));
        return out;
    }

    private JSONObject suggest(String keyword) throws Exception {
        String url = "https://s.search.bilibili.com/main/suggest?term="
                + URLEncoder.encode(keyword, "UTF-8") + "&main_ver=v1";
        JSONObject d = rawGet(url, null);
        JSONObject result = d.optJSONObject("result");
        JSONArray tags = result == null ? null : result.optJSONArray("tag");
        JSONArray list = new JSONArray();
        if (tags != null) {
            for (int i = 0; i < tags.length(); i++) {
                String v = tags.getJSONObject(i).optString("value");
                if (!v.isEmpty()) list.put(v);
            }
        }
        JSONObject out = new JSONObject();
        out.put("list", list);
        return out;
    }

    private static String dashUrl(JSONObject track) {
        String url = track.optString("baseUrl");
        return url.isEmpty() ? track.optString("base_url") : url;
    }

    private static String qnLabel(int qn) {
        switch (qn) {
            case 127: return "8K 超高清";
            case 126: return "杜比视界";
            case 125: return "HDR 真彩";
            case 120: return "4K 超清";
            case 116: return "1080P 60帧";
            case 112: return "1080P 高码率";
            case 80: return "高清 1080P";
            case 74: return "720P 60帧";
            case 64: return "高清 720P";
            case 32: return "清晰 480P";
            case 16: return "流畅 360P";
            default: return String.valueOf(qn);
        }
    }

    private static JSONObject normMedia(JSONObject r) throws Exception {
        JSONObject scoreObj = r.optJSONObject("media_score");
        JSONObject item = new JSONObject();
        item.put("season_id", r.optLong("season_id"));
        item.put("media_id", r.optLong("media_id"));
        item.put("title", r.optString("title").replaceAll("<[^>]+>", ""));
        item.put("cover", https(r.optString("cover")));
        item.put("desc", r.optString("desc"));
        item.put("type_name", r.optString("season_type_name"));
        item.put("ep_size", r.optLong("ep_size"));
        item.put("index_show", r.optString("index_show"));
        item.put("areas", r.optString("areas"));
        item.put("styles", r.optString("styles"));
        item.put("score", scoreObj == null ? 0
                : scoreObj.optDouble("score"));
        return item;
    }

    /** Resolve a playable mp4 URL. Guests get up to 720P. */
    public synchronized String streamUrl(String bvid, String cid, String qn,
                                         String epId) throws Exception {
        String key = bvid + "|" + cid + "|" + qn + "|" + epId;
        Object[] hit = streamCache.get(key);
        if (hit != null && (Long) hit[1] > System.currentTimeMillis()) {
            return (String) hit[0];
        }
        JSONObject d;
        JSONArray durl;
        if (epId != null && !epId.isEmpty()) {
            d = bili("/pgc/player/web/playurl", params(
                    "ep_id", epId, "qn", qn,
                    "fnval", "1", "fnver", "0", "fourk", "1"));
            JSONObject result = d.optJSONObject("result");
            durl = result == null ? null : result.optJSONArray("durl");
        } else {
            d = bili("/x/player/playurl", params(
                    "bvid", bvid, "cid", cid, "qn", qn,
                    "fnval", "1", "fnver", "0", "fourk", "1"));
            JSONObject data = d.optJSONObject("data");
            durl = data == null ? null : data.optJSONArray("durl");
        }
        if (durl == null || durl.length() == 0) {
            throw new IllegalStateException(
                    messageOf(d, "no playable stream"));
        }
        String url = durl.getJSONObject(0).getString("url");
        streamCache.put(key, new Object[]{url,
                System.currentTimeMillis() + 30 * 60 * 1000L});
        return url;
    }
}
