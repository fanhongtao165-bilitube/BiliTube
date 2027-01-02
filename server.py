#!/usr/bin/env python3
"""BiliTube - a Bilibili third-party client with a YouTube-style interface.

Zero dependencies (Python 3 stdlib only). Run:  python3 server.py [port]
Then open http://127.0.0.1:8765 in a browser.

The server proxies Bilibili's public web APIs (adding the headers/cookies
they require) and normalizes responses for the frontend in index.html.
Video playback uses Bilibili's official embedded player.
"""
import hmac
import html
import json
import secrets
import time
import uuid
import re
import zlib
import sys
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
_buvid3 = None
_buvid4 = None
# Random per-startup token injected into index.html; write routes
# require it so a random website cannot drive local write actions.
BT_TOKEN = secrets.token_hex(16)
WRITE_ROUTES = {"action", "postcomment", "postdanmaku", "dmsend",
                "logout", "uploadimg"}
COOKIE_FILE = HERE / ".bilitube_cookies.json"
_cookies = {}


def load_cookies():
    global _cookies
    try:
        _cookies = json.loads(COOKIE_FILE.read_text())
    except Exception:
        _cookies = {}
    return _cookies


def save_cookies(cookies):
    global _cookies
    _cookies = cookies
    _stream_cache.clear()
    if cookies:
        COOKIE_FILE.write_text(json.dumps(cookies))
        COOKIE_FILE.chmod(0o600)
    elif COOKIE_FILE.exists():
        COOKIE_FILE.unlink()


load_cookies()


def cookie_header():
    parts = []
    if _cookies.get("SESSDATA"):
        for k in ("SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5",
                  "sid"):
            if _cookies.get(k):
                parts.append(f"{k}={_cookies[k]}")
    return "; ".join(parts)


def buvid3(refresh=False):
    """Bilibili's search/view APIs reject requests without a buvid3 cookie."""
    global _buvid3, _buvid4
    if _buvid3 and _buvid4 and not refresh:
        return _buvid3
    req = urllib.request.Request(
        "https://api.bilibili.com/x/frontend/finger/spi",
        headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=10) as r:
        data = json.load(r)["data"]
        _buvid3 = data["b_3"]
        _buvid4 = data.get("b_4", "")
    return _buvid3


def bili(path, params, host="api.bilibili.com"):
    """Call a Bilibili web API.

    Search/view reject requests without a buvid3 cookie (HTTP 412), but a
    fresh guest buvid3 also caps comment lists at 3. So try without a
    cookie first and only add one when the API demands it.
    """
    url = f"https://{host}" + path + "?" + urllib.parse.urlencode(params)
    for attempt in (1, 2, 3):
        headers = {"User-Agent": UA, "Referer": "https://www.bilibili.com/"}
        login = cookie_header()
        if attempt > 1:
            b3 = f"buvid3={buvid3(refresh=attempt == 3)}"
            headers["Cookie"] = (login + "; " + b3) if login else b3
        elif login:
            headers["Cookie"] = login
        req = urllib.request.Request(url, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=15) as r:
                return json.load(r)
        except urllib.error.HTTPError as e:
            if e.code == 412 and attempt < 3:
                continue  # add / refresh buvid3 and retry
            raise


def https(u):
    if not u:
        return ""
    if u.startswith("//"):
        return "https:" + u
    return u.replace("http://", "https://", 1)


def norm_video(v):
    """Unify popular/ranking/region/related/search item shapes."""
    owner = v.get("owner") or {}
    stat = v.get("stat") or {}
    duration = v.get("duration", 0)
    if isinstance(duration, str):  # search returns "mm:ss"
        parts = [int(p) for p in duration.split(":") if p.isdigit()]
        duration = 0
        for p in parts:
            duration = duration * 60 + p
    title = re.sub(r"</?em[^>]*>", "", v.get("title", ""))
    return {
        "bvid": v.get("bvid", ""),
        "aid": v.get("aid") or v.get("id"),
        "title": title,
        "pic": https(v.get("pic", "")),
        "duration": duration,
        "pubdate": v.get("pubdate") or v.get("senddate") or 0,
        "desc": v.get("desc") or v.get("description") or "",
        "tname": v.get("tname") or v.get("typename") or "",
        "owner": {
            "mid": owner.get("mid") or v.get("mid"),
            "name": owner.get("name") or v.get("author", ""),
            "face": https(owner.get("face") or v.get("upic", "")),
        },
        "stat": {
            "view": stat.get("view", v.get("play", 0)),
            "danmaku": stat.get("danmaku", v.get("video_review", 0)),
            "like": stat.get("like", v.get("like", 0)),
            "coin": stat.get("coin", 0),
            "favorite": stat.get("favorite", v.get("favorites", 0)),
            "share": stat.get("share", 0),
            "reply": stat.get("reply", v.get("review", 0)),
        },
    }


QN_LABELS = {127: "8K 超高清", 126: "杜比视界", 125: "HDR 真彩",
             120: "4K 超清", 116: "1080P 60帧", 112: "1080P 高码率",
             80: "高清 1080P", 74: "720P 60帧", 64: "高清 720P",
             32: "清晰 480P", 16: "流畅 360P"}


def norm_media(r):
    import re
    score = (r.get("media_score") or {}).get("score", 0)
    return {
        "season_id": r.get("season_id"),
        "media_id": r.get("media_id"),
        "title": re.sub(r"<[^>]+>", "", r.get("title", "")),
        "cover": https(r.get("cover", "")),
        "desc": r.get("desc", ""),
        "type_name": r.get("season_type_name", ""),
        "ep_size": r.get("ep_size", 0),
        "index_show": r.get("index_show", ""),
        "areas": r.get("areas", ""),
        "styles": r.get("styles", ""),
        "score": score,
    }


def api(route, q):
    if route == "popular":
        d = bili("/x/web-interface/popular", {"ps": 24, "pn": q.get("pn", 1)})
        return {"list": [norm_video(v) for v in d["data"]["list"]]}
    if route == "recommend":
        idx = int(q.get("pn", 1) or 1)
        d = bili("/x/web-interface/index/top/feed/rcmd", {
            "fresh_type": 4, "ps": 24, "fresh_idx": idx,
            "fresh_idx_1h": idx, "fetch_row": 1})
        items = ((d.get("data") or {}).get("item")) or []
        return {"code": d.get("code", 0), "list": [
            norm_video(v) for v in items
            if v.get("goto") == "av" and v.get("bvid")]}
    if route == "ranking":
        d = bili("/x/web-interface/ranking/v2",
                 {"rid": q.get("rid", 0), "type": "all"})
        return {"list": [norm_video(v) for v in d["data"]["list"]]}
    if route == "region":
        d = bili("/x/web-interface/newlist",
                 {"rid": q.get("rid", 1), "type": 0, "pn": q.get("pn", 1), "ps": 24})
        return {"list": [norm_video(v) for v in d["data"]["archives"]]}
    if route == "search":
        stype = q.get("type", "video")
        if stype not in ("video", "media_bangumi", "media_ft", "bili_user"):
            stype = "video"
        d = bili("/x/web-interface/search/type", {
            "search_type": stype, "keyword": q.get("keyword", ""),
            "page": q.get("page", 1)})
        results = (d.get("data") or {}).get("result") or []
        if stype == "bili_user":
            return {"list": [{
                "mid": u.get("mid", 0),
                "uname": re.sub(r"</?em[^>]*>", "", u.get("uname", "")),
                "face": https(u.get("upic", "")),
                "fans": u.get("fans", 0), "videos": u.get("videos", 0),
                "sign": u.get("usign", ""), "level": u.get("level", 0)}
                for u in results],
                "numResults": (d.get("data") or {}).get("numResults", 0)}
        if stype == "video":
            return {"list": [norm_video(v) for v in results],
                    "numResults": (d.get("data") or {}).get("numResults", 0)}
        return {"list": [norm_media(r) for r in results],
                "numResults": (d.get("data") or {}).get("numResults", 0)}
    if route == "season":
        params = {}
        if q.get("season_id"):
            params["season_id"] = q["season_id"]
        elif q.get("ep_id"):
            params["ep_id"] = q["ep_id"]
        d = bili("/pgc/view/web/season", params)
        res = d.get("result") or {}
        eps = res.get("episodes") or (
            (res.get("main_section") or {}).get("episodes")) or []
        return {
            "code": d.get("code", 0),
            "season_id": res.get("season_id"),
            "title": res.get("title", ""),
            "cover": https(res.get("cover", "")),
            "desc": res.get("evaluate", ""),
            "type": res.get("type", 0),
            "episodes": [{
                "ep_id": e.get("id") or e.get("ep_id"),
                "cid": e.get("cid"), "aid": e.get("aid"),
                "bvid": e.get("bvid", ""),
                "title": e.get("title", ""),
                "long_title": e.get("long_title", ""),
                "cover": https(e.get("cover", "")),
                "duration": e.get("duration", 0),
                "badge": e.get("badge", ""),
            } for e in eps]}
    if route == "view":
        d = bili("/x/web-interface/view", {"bvid": q.get("bvid", "")})
        v = norm_video(d["data"])
        v["pages"] = [{"page": p["page"], "part": p["part"], "cid": p["cid"],
                       "duration": p["duration"]}
                      for p in d["data"].get("pages", [])]
        return v
    if route == "related":
        d = bili("/x/web-interface/archive/related", {"bvid": q.get("bvid", "")})
        return {"list": [norm_video(v) for v in (d.get("data") or [])]}
    if route == "comments":
        d = bili("/x/v2/reply/main", {
            "type": 1, "oid": q.get("oid", ""), "mode": 3, "ps": 20})
        data = d.get("data") or {}
        replies = []
        for r in data.get("replies") or []:
            m = r.get("member") or {}
            replies.append({
                "rpid": r.get("rpid", 0),
                "mid": m.get("mid", 0),
                "uname": m.get("uname", ""),
                "avatar": https(m.get("avatar", "")),
                "message": (r.get("content") or {}).get("message", ""),
            "pictures": [https(p.get("img_src", ""))
                         for p in ((r.get("content") or {})
                                   .get("pictures") or [])],
                "level": ((m.get("level_info") or {})
                          .get("current_level", 0)),
                "like": r.get("like", 0),
                "ctime": r.get("ctime", 0),
                "rcount": r.get("rcount", 0),
            })
        return {"list": replies,
                "all_count": (data.get("cursor") or {}).get("all_count", 0)}
    if route == "card":
        d = bili("/x/web-interface/card", {"mid": q.get("mid", ""), "photo": "false"})
        card = (d.get("data") or {}).get("card") or {}
        return {"name": card.get("name", ""), "face": https(card.get("face", "")),
                "follower": (d.get("data") or {}).get("follower", 0),
                "sign": card.get("sign", ""),
                "following": bool((d.get("data") or {}).get("following")),
                "level": ((card.get("level_info") or {})
                          .get("current_level", 0))}
    if route == "nav":
        d = bili("/x/web-interface/nav", {})
        data = d.get("data") or {}
        return {"isLogin": bool(data.get("isLogin")),
                "uname": data.get("uname", ""),
                "face": https(data.get("face", "")),
                "mid": data.get("mid", 0),
                "vip": (data.get("vipType") or 0) > 0,
                "level": ((data.get("level_info") or {})
                          .get("current_level", 0)),
                "next_exp": ((data.get("level_info") or {})
                             .get("next_exp", 0)),
                "cur_exp": ((data.get("level_info") or {})
                            .get("current_exp", 0))}
    if route == "qualities":
        if q.get("ep_id"):
            d = bili("/pgc/player/web/playurl", {
                "ep_id": q["ep_id"], "qn": 127,
                "fnval": 4048, "fnver": 0, "fourk": 1})
            result = d.get("result") or {}
            accept = result.get("accept_quality") or [64, 32, 16]
            return {"list": [{"qn": qn, "label": QN_LABELS.get(qn, str(qn))}
                             for qn in accept],
                    "quality": result.get("quality", 32)}
        d = bili("/x/player/playurl", {
            "bvid": q.get("bvid", ""), "cid": q.get("cid", ""),
            "qn": 127, "fnval": 4048, "fnver": 0, "fourk": 1})
        data = d.get("data") or {}
        accept = set(data.get("accept_quality") or [64, 16])
        for v in ((data.get("dash") or {}).get("video") or []):
            if v.get("id"):
                accept.add(v["id"])
        return {"list": [{"qn": qn,
                           "label": QN_LABELS.get(qn, str(qn))}
                          for qn in sorted(accept, reverse=True)],
                "quality": data.get("quality", 64)}
    if route == "dash":
        d = bili("/x/player/playurl", {
            "bvid": q.get("bvid", ""), "cid": q.get("cid", ""),
            "qn": q.get("qn", 80), "fnval": 4048, "fnver": 0,
            "fourk": 1})
        data = d.get("data") or {}
        dash = data.get("dash") or {}
        want = int(q.get("qn", 80))
        vids = [v for v in dash.get("video") or []
                if v.get("id", 0) <= want]
        auds = dash.get("audio") or []
        if not vids or not auds:
            return {"code": -1, "message": "no dash stream"}
        v = max(vids, key=lambda x: (x.get("id", 0),
                                     x.get("bandwidth", 0)))
        a = max(auds, key=lambda x: x.get("bandwidth", 0))
        tracks = [{"id": t.get("id"),
                   "url": t.get("baseUrl") or t.get("base_url"),
                   "codecs": t.get("codecs"),
                   "mime": t.get("mimeType") or "video/mp4",
                   "width": t.get("width"), "height": t.get("height")}
                  for t in (dash.get("video") or [])
                  if t.get("id", 0) <= want]
        return {"code": 0, "quality": v.get("id"), "tracks": tracks,
                "video": {"url": v.get("baseUrl") or v.get("base_url"),
                          "codecs": v.get("codecs"),
                          "mime": v.get("mimeType") or "video/mp4"},
                "audio": {"url": a.get("baseUrl") or a.get("base_url"),
                          "codecs": a.get("codecs"),
                          "mime": a.get("mimeType") or "audio/mp4"}}
    if route == "danmaku":
        return {"list": danmaku(q.get("cid", ""))}
    if route == "qrgen":
        d = passport("/x/passport-login/web/qrcode/generate", {})
        return {"url": d["data"]["url"], "key": d["data"]["qrcode_key"]}
    if route == "qrpoll":
        return qr_poll(q.get("key", ""))
    if route == "logout":
        save_cookies({})
        return {"ok": True}
    if route == "action":
        return action(q)
    if route == "subcomments":
        d = bili("/x/v2/reply/reply", {
            "type": 1, "oid": q.get("oid", ""), "root": q.get("root", ""),
            "ps": 10, "pn": q.get("pn", 1)})
        return {"list": norm_comments((d.get("data") or {}).get("replies")),
                "count": ((d.get("data") or {}).get("page") or {}).get("count", 0)}
    if route == "postcomment":
        return post_comment(q)
    if route == "uploadimg":
        return upload_image(q)
    if route == "upseasons":
        d = bili("/x/polymer/web-space/seasons_series_list",
                 {"mid": q.get("mid", ""), "page_num": 1,
                  "page_size": 50})
        il = ((d.get("data") or {}).get("items_lists") or {})
        out = []
        for kind in ("seasons_list", "series_list"):
            for it in il.get(kind) or []:
                meta = it.get("meta") or {}
                out.append({
                    "id": meta.get("season_id") or meta.get("series_id", 0),
                    "kind": "season" if kind == "seasons_list" else "series",
                    "title": meta.get("title") or meta.get("name", ""),
                    "cover": https(meta.get("cover", "")),
                    "total": meta.get("total", 0)})
        return {"code": d.get("code", 0), "list": out}
    if route == "upseasonvideos":
        if q.get("kind") == "series":
            d = bili("/x/series/archives",
                     {"mid": q.get("mid", ""),
                      "series_id": q.get("id", ""),
                      "only_normal": "true", "sort": "desc",
                      "pn": 1, "ps": 50})
            arcs = ((d.get("data") or {}).get("archives")) or []
        else:
            d = bili("/x/polymer/web-space/seasons_archives_list",
                     {"mid": q.get("mid", ""),
                      "season_id": q.get("id", ""),
                      "sort_reverse": "false", "page_num": 1,
                      "page_size": 50})
            arcs = ((d.get("data") or {}).get("archives")) or []
        return {"code": d.get("code", 0),
                "list": [norm_video(a) for a in arcs]}
    if route == "updynamic":
        d = bili("/x/polymer/web-dynamic/v1/feed/space",
                 {"host_mid": q.get("mid", ""),
                  "offset": q.get("offset", "")})
        data = d.get("data") or {}
        out = []
        for it in data.get("items") or []:
            mods = it.get("modules") or {}
            dyn = mods.get("module_dynamic") or {}
            desc = (dyn.get("desc") or {}).get("text", "")
            major = dyn.get("major") or {}
            pics = []
            draw = major.get("draw") or {}
            for p in draw.get("items") or []:
                pics.append(https(p.get("src", "")))
            arc = major.get("archive") or {}
            out.append({"text": desc, "pics": pics,
                        "bvid": arc.get("bvid", ""),
                        "title": arc.get("title", ""),
                        "cover": https(arc.get("cover", "")),
                        "time": ((mods.get("module_author") or {})
                                 .get("pub_time", ""))})
        return {"code": d.get("code", 0), "list": out,
                "offset": data.get("offset", ""),
                "has_more": bool(data.get("has_more"))}
    if route == "livelist":
        d = live_api("/room/v1/room/get_user_recommend",
                     {"page": q.get("pn", 1), "page_size": 30})
        out = []
        for r in d.get("data") or []:
            out.append({"roomid": r.get("roomid", 0),
                        "title": r.get("title", ""),
                        "uname": r.get("uname", ""),
                        "face": https(r.get("face", "")),
                        "cover": https(r.get("user_cover")
                                       or r.get("cover", "")),
                        "online": r.get("online", 0),
                        "area": r.get("area_v2_name", "")})
        return {"code": d.get("code", 0), "list": out}
    if route == "liveroom":
        rid = q.get("roomid", "")
        info = live_api("/room/v1/Room/get_info", {"room_id": rid})
        ri = info.get("data") or {}
        play = live_api("/xlive/web-room/v2/index/getRoomPlayInfo", {
            "room_id": rid, "protocol": "0,1", "format": "0,1,2",
            "codec": "0,1", "qn": 10000, "platform": "web",
            "ptype": 8})
        url = ""
        pi = (((play.get("data") or {}).get("playurl_info") or {})
              .get("playurl") or {})
        for stream in pi.get("stream") or []:
            for fmt_ in stream.get("format") or []:
                for codec in fmt_.get("codec") or []:
                    if (stream.get("protocol_name") == "http_hls"
                            and fmt_.get("format_name") == "ts"
                            and codec.get("codec_name") == "avc"):
                        ui = (codec.get("url_info") or [{}])[0]
                        url = (ui.get("host", "") + codec.get("base_url", "")
                               + ui.get("extra", ""))
        conf = live_api("/room/v1/Danmu/getConf",
                        {"room_id": rid, "platform": "pc",
                         "player": "web"})
        cdata = conf.get("data") or {}
        hosts = cdata.get("host_server_list") or []
        return {"code": play.get("code", 0),
                "dm_token": cdata.get("token", ""),
                "dm_host": (hosts[0].get("host", "")
                            if hosts else
                            "broadcastlv.chat.bilibili.com"),
                "title": ri.get("title", ""),
                "online": ri.get("online", 0),
                "live_status": ri.get("live_status", 0),
                "uid": ri.get("uid", 0), "url": url}
    if route == "actionstate":
        aid = q.get("aid", "")
        like = bili("/x/web-interface/archive/has/like", {"aid": aid})
        coin = bili("/x/web-interface/archive/coins", {"aid": aid})
        fav = bili("/x/v2/fav/video/favoured", {"aid": aid})
        return {"liked": bool((like.get("data") or 0)),
                "coined": ((coin.get("data") or {}).get("multiply", 0)),
                "faved": bool(((fav.get("data") or {})
                               .get("favoured")))}
    if route == "postdanmaku":
        return post_danmaku(q)
    if route == "myhistory":
        return my_history(q)
    if route == "favfolders":
        mid = q.get("mid") or _cookies.get("DedeUserID", "")
        params = {"up_mid": mid}
        if q.get("rid"):
            params.update({"rid": q["rid"], "type": 2})
        d = bili("/x/v3/fav/folder/created/list-all", params)
        lst = ((d.get("data") or {}).get("list")) or []
        return {"code": d.get("code", 0),
                "list": [{"id": f["id"], "title": f.get("title", ""),
                          "count": f.get("media_count", 0),
                          "faved": bool(f.get("fav_state"))}
                         for f in lst]}
    if route == "favlist":
        d = bili("/x/v3/fav/resource/list", {
            "media_id": q.get("media_id", ""), "pn": q.get("pn", 1),
            "ps": 20, "platform": "web"})
        data = d.get("data") or {}
        out = []
        for m in data.get("medias") or []:
            upper = m.get("upper") or {}
            cnt = m.get("cnt_info") or {}
            out.append({
                "bvid": m.get("bvid", ""), "aid": m.get("id"),
                "title": m.get("title", ""), "pic": https(m.get("cover", "")),
                "duration": m.get("duration", 0),
                "pubdate": m.get("pubtime", 0), "desc": m.get("intro", ""),
                "tname": "",
                "owner": {"mid": upper.get("mid"), "name": upper.get("name", ""),
                          "face": https(upper.get("face", ""))},
                "stat": {"view": cnt.get("play", 0),
                         "danmaku": cnt.get("danmaku", 0),
                         "like": 0, "coin": 0,
                         "favorite": cnt.get("collect", 0),
                         "share": 0, "reply": 0}})
        return {"list": out, "has_more": bool(data.get("has_more"))}
    if route == "followings":
        mid = q.get("mid") or _cookies.get("DedeUserID", "")
        d = bili("/x/relation/followings", {
            "vmid": mid, "pn": q.get("pn", 1), "ps": 50, "order_type": "attention"})
        lst = ((d.get("data") or {}).get("list")) or []
        return {"code": d.get("code", 0),
                "list": [{"mid": u["mid"], "uname": u.get("uname", ""),
                          "face": https(u.get("face", "")),
                          "sign": u.get("sign", "")} for u in lst],
                "total": ((d.get("data") or {}).get("total", 0))}
    if route == "upvideos":
        d = bili("/x/space/arc/search", {
            "mid": q.get("mid", ""), "pn": q.get("pn", 1), "ps": 24,
            "order": "pubdate"})
        vlist = (((d.get("data") or {}).get("list") or {}).get("vlist")) or []
        out = []
        for v in vlist:
            vv = norm_video(v)
            vv["pic"] = https(v.get("pic", ""))
            out.append(vv)
        return {"list": out}
    if route == "unread":
        return unread()
    if route == "msgfeed":
        return msg_feed(q.get("type", "reply"))
    if route == "dmsessions":
        return dm_sessions()
    if route == "dmmessages":
        return dm_messages(q.get("talker_id", ""))
    if route == "dmsend":
        return dm_send(q.get("talker_id", ""), q.get("message", ""))
    if route == "emotes":
        return emotes()
    if route == "suggest":
        return suggest(q.get("keyword", ""))
    raise ValueError(f"unknown route {route}")


def passport(path, params):
    url = "https://passport.bilibili.com" + path
    if params:
        url += "?" + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={
        "User-Agent": UA, "Referer": "https://www.bilibili.com/"})
    with urllib.request.urlopen(req, timeout=15) as r:
        return json.load(r)


def qr_poll(key):
    """Poll QR login; on success capture session cookies from Set-Cookie."""
    url = ("https://passport.bilibili.com/x/passport-login/web/qrcode/poll?"
           + urllib.parse.urlencode({"qrcode_key": key}))
    req = urllib.request.Request(url, headers={
        "User-Agent": UA, "Referer": "https://www.bilibili.com/"})
    with urllib.request.urlopen(req, timeout=15) as r:
        d = json.load(r)
        set_cookies = r.headers.get_all("Set-Cookie") or []
    code = (d.get("data") or {}).get("code", -1)
    if code == 0:
        cookies = {}
        for sc in set_cookies:
            pair = sc.split(";", 1)[0]
            if "=" in pair:
                k, v = pair.split("=", 1)
                cookies[k.strip()] = v.strip()
        if cookies.get("SESSDATA"):
            save_cookies(cookies)
            return {"code": 0}
        return {"code": -2, "message": "登录成功但未拿到会话，请重试"}
    return {"code": code}


def danmaku(cid):
    """Fetch and parse the danmaku XML (raw-deflate compressed)."""
    url = f"https://api.bilibili.com/x/v1/dm/list.so?oid={cid}"
    req = urllib.request.Request(url, headers={
        "User-Agent": UA, "Referer": "https://www.bilibili.com/"})
    with urllib.request.urlopen(req, timeout=15) as r:
        raw = r.read()
    try:
        xml = raw.decode("utf-8")
        if "<d " not in xml:
            raise ValueError
    except Exception:
        xml = zlib.decompress(raw, -15).decode("utf-8", "ignore")
    out = []
    for p, text in re.findall(r'<d p="([^"]+)">([^<]*)</d>', xml):
        f = p.split(",")
        if len(f) < 4:
            continue
        mode = int(f[1])
        if mode not in (1, 2, 3, 4, 5, 6):
            continue  # skip special/advanced danmaku
        out.append({"t": float(f[0]), "m": 1 if mode in (1, 2, 3, 6) else mode,
                    "s": int(f[2]), "c": int(f[3]),
                    "x": html.unescape(text)})
    out.sort(key=lambda d: d["t"])
    if len(out) > 4000:  # thin out evenly, keep the whole timeline covered
        step = len(out) / 4000
        out = [out[int(i * step)] for i in range(4000)]
    return out


def bili_post(path, form, host="api.bilibili.com"):
    data = urllib.parse.urlencode(form).encode()
    headers = {"User-Agent": UA, "Referer": "https://www.bilibili.com/",
               "Content-Type": "application/x-www-form-urlencoded"}
    login = cookie_header()
    try:
        fp = f"buvid3={buvid3()}; buvid4={_buvid4 or ''}"
        login = (login + "; " + fp) if login else fp
    except Exception:
        pass
    if login:
        headers["Cookie"] = login
    headers["Origin"] = "https://www.bilibili.com"
    req = urllib.request.Request(f"https://{host}" + path,
                                 data=data, headers=headers)
    with urllib.request.urlopen(req, timeout=15) as r:
        return json.load(r)


def action(q):
    """Like / coin / favorite / follow. Requires login."""
    if not _cookies.get("SESSDATA"):
        return {"code": -101, "message": "未登录"}
    csrf = _cookies.get("bili_jct", "")
    kind = q.get("type", "")
    if kind == "like":
        d = bili_post("/x/web-interface/archive/like",
                      {"aid": q.get("aid", ""), "bvid": q.get("bvid", ""),
                       "like": q.get("like", 1), "csrf": csrf})
    elif kind == "coin":
        d = bili_post("/x/web-interface/coin/add",
                      {"aid": q.get("aid", ""),
                       "multiply": q.get("multiply", 1),
                       "select_like": q.get("select_like", 0),
                       "cross_domain": "true", "csrf": csrf})
    elif kind == "livedm":
        d = bili_post("/msg/send",
                      {"bubble": 0, "msg": q.get("msg", ""),
                       "color": 16777215, "mode": 1, "fontsize": 25,
                       "rnd": int(time.time()),
                       "roomid": q.get("roomid", ""), "csrf": csrf,
                       "csrf_token": csrf},
                      host="api.live.bilibili.com")
    elif kind == "dynamic":
        d = bili_post("/dynamic_svr/v1/dynamic_svr/create",
                      {"dynamic_id": 0, "type": 4, "rid": 0,
                       "content": q.get("content", ""),
                       "extension": '{"emoji_type":1}',
                       "at_uids": "", "ctrl": "[]", "csrf": csrf},
                      host="api.vc.bilibili.com")
    elif kind == "commentlike":
        d = bili_post("/x/v2/reply/action",
                      {"type": 1, "oid": q.get("oid", ""),
                       "rpid": q.get("rpid", ""), "action": 1,
                       "csrf": csrf})
    elif kind in ("follow", "unfollow"):
        d = bili_post("/x/relation/modify",
                      {"fid": q.get("mid", ""),
                       "act": 1 if kind == "follow" else 2,
                       "re_src": 11, "csrf": csrf})
    elif kind == "fav":
        add_ids = q.get("add", "")
        del_ids = q.get("del", "")
        if not add_ids and not del_ids:
            folders = bili("/x/v3/fav/folder/created/list-all",
                           {"up_mid": _cookies.get("DedeUserID", "")})
            lst = ((folders.get("data") or {}).get("list")) or []
            if not lst:
                return {"code": -1, "message": "没有收藏夹"}
            add_ids = str(lst[0]["id"])
        form = {"rid": q.get("aid", ""), "type": 2, "csrf": csrf}
        if add_ids:
            form["add_media_ids"] = add_ids
        if del_ids:
            form["del_media_ids"] = del_ids
        d = bili_post("/x/v3/fav/resource/deal", form)
    else:
        return {"code": -1, "message": "unknown action"}
    return {"code": d.get("code", -1), "message": d.get("message", "")}


def live_api(path, params):
    url = "https://api.live.bilibili.com" + path + "?" + \
        urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={
        "User-Agent": UA, "Referer": "https://live.bilibili.com/"})
    if _cookies.get("SESSDATA"):
        req.add_header("Cookie", cookie_header())
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read().decode("utf-8", "ignore"))


def norm_comments(replies):
    out = []
    for r in replies or []:
        m = r.get("member") or {}
        out.append({
            "rpid": r.get("rpid", 0), "mid": m.get("mid", 0),
            "uname": m.get("uname", ""),
            "avatar": https(m.get("avatar", "")),
            "message": (r.get("content") or {}).get("message", ""),
            "pictures": [https(p.get("img_src", ""))
                         for p in ((r.get("content") or {})
                                   .get("pictures") or [])],
            "like": r.get("like", 0), "ctime": r.get("ctime", 0),
            "level": ((m.get("level_info") or {})
                      .get("current_level", 0)),
            "rcount": r.get("rcount", 0)})
    return out


def upload_image(q):
    """Upload a comment picture (base64 in __body) to Bilibili BFS."""
    import base64
    if not _cookies.get("SESSDATA"):
        return {"code": -101, "message": "未登录"}
    raw = base64.b64decode(q.get("__body", ""))
    if not raw:
        return {"code": -400, "message": "没有图片数据"}
    boundary = "----BiliTube" + uuid.uuid4().hex
    parts = []
    for name, value in (("category", "daily"), ("biz", "new_dyn")):
        parts.append(
            f"--{boundary}\r\nContent-Disposition: form-data; "
            f'name="{name}"\r\n\r\n{value}\r\n'.encode())
    parts.append(
        f"--{boundary}\r\nContent-Disposition: form-data; "
        f'name="file_up"; filename="comment.jpg"\r\n'
        "Content-Type: image/jpeg\r\n\r\n".encode() + raw + b"\r\n")
    parts.append(f"--{boundary}--\r\n".encode())
    body = b"".join(parts)
    csrf = _cookies.get("bili_jct", "")
    headers = {"User-Agent": UA, "Referer": "https://www.bilibili.com/",
               "Origin": "https://www.bilibili.com",
               "Content-Type": f"multipart/form-data; boundary={boundary}"}
    login = cookie_header()
    try:
        fp = f"buvid3={buvid3()}; buvid4={_buvid4 or ''}"
        login = (login + "; " + fp) if login else fp
    except Exception:
        pass
    if login:
        headers["Cookie"] = login
    req = urllib.request.Request(
        "https://api.bilibili.com/x/dynamic/feed/draw/upload_bfs"
        f"?csrf={csrf}", data=body, headers=headers)
    with urllib.request.urlopen(req, timeout=30) as r:
        d = json.load(r)
    data = d.get("data") or {}
    return {"code": d.get("code", -1), "message": d.get("message", ""),
            "image_url": https(data.get("image_url", "")),
            "image_width": data.get("image_width", 0),
            "image_height": data.get("image_height", 0)}


def post_comment(q):
    if not _cookies.get("SESSDATA"):
        return {"code": -101, "message": "未登录"}
    form = {"type": 1, "oid": q.get("oid", ""),
            "message": q.get("message", ""), "plat": 2,
            "csrf": _cookies.get("bili_jct", "")}
    if q.get("root"):
        form["root"] = q["root"]
        form["parent"] = q.get("parent") or q["root"]
    if q.get("pictures"):
        form["pictures"] = q["pictures"]
    d = bili_post("/x/v2/reply/add", form)
    reply = ((d.get("data") or {}).get("reply")) or {}
    return {"code": d.get("code", -1), "message": d.get("message", ""),
            "reply": norm_comments([reply])[0] if reply else None}


def post_danmaku(q):
    if not _cookies.get("SESSDATA"):
        return {"code": -101, "message": "未登录"}
    form = {"type": 1, "oid": q.get("cid", ""),
            "msg": q.get("msg", ""), "aid": q.get("aid", ""),
            "progress": q.get("progress", 0), "color": 16777215,
            "fontsize": 25, "pool": 0, "mode": 1, "plat": 1,
            "csrf": _cookies.get("bili_jct", "")}
    d = bili_post("/x/v2/dm/post", form)
    return {"code": d.get("code", -1), "message": d.get("message", "")}


def my_history(q):
    params = {"ps": 20, "business": "archive"}
    if q.get("max"):
        params["max"] = q["max"]
        params["view_at"] = q.get("view_at", 0)
    d = bili("/x/web-interface/history/cursor", params)
    data = d.get("data") or {}
    out = []
    for h in data.get("list") or []:
        hist = h.get("history") or {}
        if hist.get("business") != "archive" or not hist.get("bvid"):
            continue
        out.append({
            "bvid": hist["bvid"], "aid": hist.get("oid"),
            "title": h.get("title", ""), "pic": https(h.get("cover", "")),
            "duration": h.get("duration", 0),
            "pubdate": h.get("view_at", 0), "desc": "",
            "tname": h.get("tag_name", ""),
            "progress": h.get("progress", 0),
            "owner": {"mid": h.get("author_mid"),
                      "name": h.get("author_name", ""),
                      "face": https(h.get("author_face", ""))},
            "stat": {"view": 0, "danmaku": 0, "like": 0, "coin": 0,
                     "favorite": 0, "share": 0, "reply": 0}})
    cursor = data.get("cursor") or {}
    return {"code": d.get("code", 0), "list": out,
            "cursor": {"max": cursor.get("max", 0),
                       "view_at": cursor.get("view_at", 0)}}


def unread():
    if not _cookies.get("SESSDATA"):
        return {"code": -101, "reply": 0, "at": 0, "like": 0, "dm": 0}
    d = bili("/x/msgfeed/unread", {"build": 0, "mobi_app": "web"})
    data = d.get("data") or {}
    dm = 0
    try:
        dd = bili("/session_svr/v1/session_svr/single_unread",
                  {"build": 0, "mobi_app": "web"}, host="api.vc.bilibili.com")
        dm = ((dd.get("data") or {}).get("unfollow_unread", 0)
              + (dd.get("data") or {}).get("follow_unread", 0))
    except Exception:
        pass
    return {"code": d.get("code", 0), "reply": data.get("reply", 0),
            "at": data.get("at", 0), "like": data.get("like", 0), "dm": dm}


def _bv_of(item):
    m = re.search(r"BV[0-9A-Za-z]+",
                  str(item.get("uri", "")) + " "
                  + str(item.get("business_id", "")))
    return m.group(0) if m else ""


def msg_feed(kind):
    if kind not in ("reply", "at", "like"):
        kind = "reply"
    d = bili(f"/x/msgfeed/{kind}",
             {"platform": "web", "build": 0, "mobi_app": "web"})
    data = d.get("data") or {}
    items = data.get("items")
    if items is None:  # like feed nests under total/latest
        items = ((data.get("total") or {}).get("items")
                 or (data.get("latest") or {}).get("items") or [])
    out = []
    for it in items:
        user = it.get("user") or {}
        users = it.get("users") or []
        if users:
            user = users[0]
        item = it.get("item") or {}
        out.append({
            "mid": user.get("mid", 0),
            "uname": user.get("nickname", ""),
            "avatar": https(user.get("avatar", "")),
            "title": item.get("title", ""),
            "content": item.get("source_content", ""),
            "target": item.get("target_reply_content", ""),
            "uri": item.get("uri", ""),
            "bvid": _bv_of(item),
            "time": it.get("reply_time") or it.get("like_time")
                    or it.get("at_time") or 0,
            "count": it.get("counts", 0)})
    return {"code": d.get("code", 0), "list": out}


def dm_sessions():
    d = bili("/session_svr/v1/session_svr/get_sessions", {
        "session_type": 1, "group_fold": 1, "unfollow_fold": 0,
        "sort_rule": 2, "build": 0, "mobi_app": "web"},
        host="api.vc.bilibili.com")
    sessions = ((d.get("data") or {}).get("session_list")) or []
    out = []
    for s in sessions:
        last = s.get("last_msg") or {}
        content = ""
        try:
            content = json.loads(last.get("content") or "{}").get("content", "")
        except Exception:
            content = "[消息]"
        if last.get("msg_type") not in (1, None):
            parsed = parse_dm(last)
            content = parsed["title"] or parsed["content"] or "[图片]"
        info = s.get("account_info") or {}
        out.append({
            "talker_id": s.get("talker_id"),
            "uname": info.get("name", ""),
            "avatar": https(info.get("pic", "")),
            "unread": s.get("unread_count", 0),
            "last": content,
            "time": last.get("timestamp", 0)})
    return {"code": d.get("code", 0), "list": out}


def parse_dm(m):
    raw = {}
    try:
        raw = json.loads(m.get("content") or "{}")
    except Exception:
        raw = {}
    mtype = m.get("msg_type", 1)
    content = raw.get("content", "") or ""
    if isinstance(content, dict):
        content = content.get("content") or content.get("text") or ""
    if not content:
        texts = []
        def collect(obj, key=""):
            if isinstance(obj, dict):
                for k, v in obj.items():
                    collect(v, k)
            elif isinstance(obj, list):
                for v in obj:
                    collect(v, key)
            elif isinstance(obj, str) and obj.strip():
                if key not in ("title", "cover", "thumb", "url", "pic",
                               "image", "img_url", "bvid", "jump_url",
                               "link", "icon", "face", "avatar"):
                    texts.append(obj.strip())
        collect(raw)
        texts = [t for t in texts
                 if not t.startswith("http") and len(t) > 1]
        if texts:
            content = max(texts, key=len)
    image = https(raw.get("url") or raw.get("pic") or
                  raw.get("image") or "")
    cover = https(raw.get("cover") or raw.get("thumb") or "")
    title = raw.get("title", "") or ""
    bvid = raw.get("bvid", "") or ""
    if not bvid and raw.get("aid"):
        bvid = ""
    if mtype == 2 and not image:
        image = https(raw.get("img_url") or "")
    if not content and not image and not title:
        content = {2: "[图片]", 3: "[语音]", 4: "[分享]",
                   5: "[分享]", 6: "[表情]", 7: "[分享]",
                   8: "[分享]"}.get(mtype, "[消息]")
    return {"type": mtype, "content": content, "image": image,
            "cover": cover, "title": title, "bvid": bvid,
            "width": raw.get("width", 0), "height": raw.get("height", 0)}


def emotes():
    d = bili("/x/emote/user/panel/web", {"business": "reply"})
    pkgs = ((d.get("data") or {}).get("packages")) or []
    out = {}
    for p in pkgs:
        for e in p.get("emote") or []:
            if e.get("text") and e.get("url"):
                out[e["text"]] = https(e["url"])
    return {"code": d.get("code", 0), "map": out}


def dm_messages(talker_id):
    d = bili("/svr_sync/v1/svr_sync/fetch_session_msgs", {
        "talker_id": talker_id, "session_type": 1, "size": 30,
        "build": 0, "mobi_app": "web"}, host="api.vc.bilibili.com")
    msgs = ((d.get("data") or {}).get("messages")) or []
    my_mid = int(_cookies.get("DedeUserID") or 0)
    out = []
    for m in reversed(msgs):
        item = parse_dm(m)
        item["mine"] = m.get("sender_uid") == my_mid
        item["time"] = m.get("timestamp", 0)
        out.append(item)
    return {"code": d.get("code", 0), "list": out}


def dm_send(talker_id, message):
    if not _cookies.get("SESSDATA"):
        return {"code": -101, "message": "未登录"}
    form = {
        "msg[sender_uid]": _cookies.get("DedeUserID", ""),
        "msg[receiver_id]": talker_id,
        "msg[receiver_type]": 1,
        "msg[msg_type]": 1,
        "msg[msg_status]": 0,
        "msg[content]": json.dumps({"content": message}, ensure_ascii=False),
        "msg[timestamp]": int(time.time()),
        "msg[dev_id]": str(uuid.uuid4()).upper(),
        "csrf": _cookies.get("bili_jct", ""),
        "csrf_token": _cookies.get("bili_jct", ""),
        "build": 0, "mobi_app": "web"}
    d = bili_post("/web_im/v1/web_im/send_msg", form,
                  host="api.vc.bilibili.com")
    return {"code": d.get("code", -1), "message": d.get("message", "")}


def suggest(keyword):
    url = ("https://s.search.bilibili.com/main/suggest?term="
           + urllib.parse.quote(keyword) + "&main_ver=v1")
    req = urllib.request.Request(url, headers={
        "User-Agent": UA, "Referer": "https://www.bilibili.com/"})
    with urllib.request.urlopen(req, timeout=10) as r:
        d = json.load(r)
    tags = ((d.get("result") or {}).get("tag")) or []
    return {"list": [t.get("value", "") for t in tags if t.get("value")]}


_stream_cache = {}


def stream_url(bvid, cid, qn, ep_id=""):
    """Resolve a playable mp4 URL. Guests get up to 720P."""
    import time
    key = (bvid, cid, qn, ep_id)
    hit = _stream_cache.get(key)
    if hit and hit[1] > time.time():
        return hit[0]
    if ep_id:
        d = bili("/pgc/player/web/playurl", {
            "ep_id": ep_id, "qn": qn, "fnval": 1, "fnver": 0, "fourk": 1})
        durl = (d.get("result") or {}).get("durl") or []
    else:
        d = bili("/x/player/playurl", {
            "bvid": bvid, "cid": cid, "qn": qn,
            "fnval": 1, "fnver": 0, "fourk": 1})
        durl = (d.get("data") or {}).get("durl") or []
    if not durl:
        raise ValueError(d.get("message") or "no playable stream")
    _stream_cache[key] = (durl[0]["url"], time.time() + 1800)
    return durl[0]["url"]


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def proxy_stream(self, url, range_header):
        """Forward a video stream, honouring Range for seeking.

        Uses curl when available: some networks/CDNs truncate plain
        urllib downloads of these streams mid-transfer.
        """
        import shutil
        import subprocess
        if shutil.which("curl"):
            cmd = ["curl", "-s", "--connect-timeout", "10", "-A", UA,
                   "-H", "Referer: https://www.bilibili.com/", "-D", "-"]
            if range_header:
                cmd += ["-H", f"Range: {range_header}"]
            cmd.append(url)
            proc = subprocess.Popen(cmd, stdout=subprocess.PIPE)
            try:
                status, headers = 200, {}
                while True:  # header block(s), then body follows on stdout
                    raw = proc.stdout.readline()
                    if not raw:  # curl died before/without headers
                        raise IOError("upstream closed without headers")
                    line = raw.decode("latin-1").strip()
                    if not line:
                        if status == 200 and not headers:
                            continue  # proxy CONNECT response, real one next
                        break
                    if line.startswith("HTTP/"):
                        status = int(line.split()[1])
                        headers = {}
                    elif ":" in line:
                        k, v = line.split(":", 1)
                        headers[k.strip().lower()] = v.strip()
                self.send_response(status)
                for h in ("Content-Type", "Content-Length",
                          "Content-Range", "Accept-Ranges", "Location"):
                    if headers.get(h.lower()):
                        self.send_header(h, headers[h.lower()])
                self.end_headers()
                shutil.copyfileobj(proc.stdout, self.wfile, 262144)
            finally:
                proc.kill()
                proc.wait()
            return
        headers = {"User-Agent": UA, "Referer": "https://www.bilibili.com/"}
        if range_header:
            headers["Range"] = range_header
        req = urllib.request.Request(url, headers=headers)

        class NoRedirect(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, *a, **kw):
                return None

        opener = urllib.request.build_opener(NoRedirect)
        try:
            r = opener.open(req, timeout=20)
        except urllib.error.HTTPError as e:
            r = e  # 3xx/4xx/5xx: pass status and body through
        with r:
            self.send_response(r.status)
            for h in ("Content-Type", "Content-Length",
                      "Content-Range", "Accept-Ranges", "Location"):
                if r.headers.get(h):
                    self.send_header(h, r.headers[h])
            self.end_headers()
            shutil.copyfileobj(r, self.wfile, 262144)

    def send_json(self, obj, status=200):
        body = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def token_ok(self):
        given = self.headers.get("X-BT-Token") or ""
        return hmac.compare_digest(given, BT_TOKEN)

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path.startswith("/api/"):
            if (parsed.path[5:] in WRITE_ROUTES
                    and not self.token_ok()):
                self.send_json({"error": "forbidden"}, status=403)
                return
            q = {k: v[0] for k, v in
                 urllib.parse.parse_qs(parsed.query).items()}
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                q["__body"] = self.rfile.read(length).decode(
                    "utf-8", "ignore")
            try:
                self.send_json(api(parsed.path[5:], q))
            except Exception as e:
                self.send_json({"error": str(e)}, status=502)
            return
        self.send_json({"error": "not found"}, status=404)

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path in ("/", "/index.html"):
            body = (HERE / "index.html").read_bytes().replace(
                b"__BT_TOKEN_PLACEHOLDER__", BT_TOKEN.encode())
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if parsed.path == "/api/stream":
            # Proxy the video stream: the CDN rejects non-Bilibili referers,
            # so the browser cannot play the direct URL itself.
            q = {k: v[0] for k, v in urllib.parse.parse_qs(parsed.query).items()}
            try:
                url = stream_url(q.get("bvid", ""), q.get("cid", ""),
                                 q.get("qn", 64), q.get("ep_id", ""))
                self.proxy_stream(url, self.headers.get("Range"))
            except (BrokenPipeError, ConnectionResetError):
                pass  # viewer seeked away / closed the page
            except Exception as e:
                try:
                    self.send_json({"error": str(e)}, status=502)
                except Exception:
                    pass
            return
        if parsed.path == "/api/proxy":
            import base64
            q = {k: v[0] for k, v in
                 urllib.parse.parse_qs(parsed.query).items()}
            try:
                url = base64.urlsafe_b64decode(
                    q.get("u", "") + "==").decode()
                parts = urllib.parse.urlparse(url)
                host = (parts.hostname or "").lower()
                allowed = ("bilivideo.com", "bilivideo.cn",
                           "akamaized.net")
                if parts.scheme not in ("http", "https") or not any(
                        host == d or host.endswith("." + d)
                        for d in allowed):
                    raise ValueError("bad host")
                self.proxy_stream(url, self.headers.get("Range"))
            except (BrokenPipeError, ConnectionResetError):
                pass
            except Exception as e:
                try:
                    self.send_json({"error": str(e)}, status=502)
                except Exception:
                    pass
            return
        if parsed.path.startswith("/api/"):
            if (parsed.path[5:] in WRITE_ROUTES
                    and not self.token_ok()):
                self.send_json({"error": "forbidden"}, status=403)
                return
            q = {k: v[0] for k, v in urllib.parse.parse_qs(parsed.query).items()}
            try:
                self.send_json(api(parsed.path[5:], q))
            except Exception as e:  # surface upstream failure to the UI
                self.send_json({"error": str(e)}, status=502)
            return
        self.send_json({"error": "not found"}, status=404)


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8765
    print(f"BiliTube running at http://127.0.0.1:{port}")
    ThreadingHTTPServer(("127.0.0.1", port), Handler).serve_forever()
