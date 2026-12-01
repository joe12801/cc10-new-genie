#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
短剧点播模块（movie_service 的 /drama/* 路由）

由来
----
短剧和电影是两套生态：
  · 电影走苹果CMS采集站，一集一个 m3u8/mp4 直链；
  · 短剧（红果/七猫/西饭/星芽/牛牛）走各家 App 接口，红果的片子还是
    CENC 加密的，必须服务端解密才能播。

红果那套签名 + CENC 解密已经由 hongguo-web 实现了（third-party，默认跑在
127.0.0.1:8787）。这里不重复造轮子，只做三件事：
  1. 把「搜片 / 取集数」代理成我们自己的一套 JSON（字段和电影那套对齐）；
  2. 把剧集地址统一换成 /drama/stream/<集ID>，由本服务中继；
  3. 串起「季」：一季放完给下一季的 id，设备端可以自动接着播。

对外接口
--------
GET /drama/search?wd=万妖图录传   —— 聚合搜索（红果优先）
GET /drama/detail?id=<剧ID>&source=hongguo
GET /drama/stream/<集ID>?q=compat —— 中继 mp4（透传 Range，边收边发）
GET /drama/health                 —— 后端是否活着
"""
import json
import os
import urllib.error
import urllib.parse
import urllib.request

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0 Safari/537.36")

# 后端默认跑在本机 8787（hongguo-web）。可用环境变量或 movie_sources.json 的
# drama_backend 覆盖。
DEFAULT_BACKEND = "http://127.0.0.1:8787"


def backend(conf=None):
    b = os.environ.get("DRAMA_BACKEND")
    if not b and conf:
        b = conf.get("drama_backend")
    return (b or DEFAULT_BACKEND).rstrip("/")


def _get_json(url, timeout=45):
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8", "replace"))


def _score(name, wd, source):
    """
    结果排序：片名完全对上的排最前，其次「以关键词开头」（《万妖图录传第一季》），
    再其次包含。同分时红果优先 —— 短剧这块红果的内容最全，也最好播。
    """
    n = (name or "").strip()
    src_rank = 0 if source == "hongguo" else 1
    if not n:
        return (9, 99, src_rank)
    if n == wd:
        return (0, 0, src_rank)
    if n.startswith(wd):
        # 「万妖图录传第一季」比「万妖图录传之云州异客」更该排前面
        return (1, len(n), src_rank)
    if wd in n:
        return (2, len(n), src_rank)
    if n in wd:
        return (3, len(n), src_rank)
    return (9, len(n), src_rank)


def search(wd, conf, limit=20):
    """聚合搜索。红果优先，其余源只作补充（同名片才有意义）。"""
    wd = (wd or "").strip()
    if not wd:
        return []
    base = backend(conf)
    d = _get_json(base + "/api/search?source=__all&q=" + urllib.parse.quote(wd))
    rows = d.get("items") or []
    out = []
    seen = set()
    for it in rows:
        name = (it.get("title") or "").strip()
        sid = str(it.get("id") or "")
        src = it.get("source") or ""
        if not name or not sid:
            continue
        key = (src, sid)
        if key in seen:
            continue
        seen.add(key)
        out.append({
            "id": sid,
            "source": src,
            "name": name,
            "remarks": it.get("remarks") or "",
            "tags": it.get("tags") or [],
            "cover": it.get("cover") or "",
            "desc": (it.get("desc") or "")[:200],
        })
    out.sort(key=lambda x: _score(x["name"], wd, x["source"]))
    # 完全对不上关键词的，别浪费带宽去详情页（红果搜索会按字面模糊匹配一堆）
    kept = [x for x in out if _score(x["name"], wd, x["source"])[0] < 9]
    return (kept or out)[:limit]


def _stream_url(host, ep_id, quality):
    return "http://%s/drama/stream/%s?q=%s" % (host, urllib.parse.quote(ep_id), quality)


def detail(conf, drama_id, source, host, quality="compat"):
    """
    取某一季的分集。返回里带 next（下一季的剧 ID），设备端放完本季可以接着播。
    红果的剧集 id 是纯数字，需要经我们中继解密；其它源给的就是直链，原样返回。
    """
    base = backend(conf)
    d = _get_json(base + "/api/detail?source=%s&id=%s"
                  % (urllib.parse.quote(source), urllib.parse.quote(drama_id)))

    eps = []
    for i, e in enumerate(d.get("episodes") or []):
        eid = str(e.get("id") or "")
        if not eid:
            continue
        if eid.startswith("http"):
            url = eid                      # 七猫/西饭/星芽这类直接给 m3u8/mp4
        else:
            url = _stream_url(host, eid, quality)
        eps.append({
            "index": i + 1,
            "name": e.get("name") or ("第 %d 集" % (i + 1)),
            "url": url,
            "raw": "" if eid.startswith("http") else eid,
        })

    # 季表：找到当前这一季，把下一季的 id 带上
    seasons = d.get("seasons") or []
    next_id = ""
    cur_season = 0
    for s in seasons:
        if str(s.get("id")) == str(drama_id):
            cur_season = int(s.get("season") or 0)
            break
    if cur_season:
        for s in seasons:
            if int(s.get("season") or 0) == cur_season + 1:
                next_id = str(s.get("id") or "")
                break

    return {
        "ok": True,
        "id": drama_id,
        "source": source,
        "name": d.get("title") or "",
        "desc": (d.get("desc") or "")[:300],
        "cover": d.get("cover") or "",
        "remarks": d.get("remarks") or "",
        "season": cur_season,
        "seasons": [{"id": str(s.get("id")), "title": s.get("title"),
                     "season": s.get("season"), "episodes": s.get("episodes")}
                    for s in seasons],
        "next": next_id,
        "count": len(eps),
        "episodes": eps,
    }


def relay_stream(handler, ep_id, quality):
    """
    把红果的解密流中继给设备。

    上游是 /api/stream/<epId>?q=，支持 Range；这里必须原样转发 Range 并回 206，
    否则 MediaPlayer 拖动/续传会整段重下。视频是边解密边吐的，所以不缓冲整段，
    收到一块发一块。
    """
    conf = handler.server.conf if hasattr(handler.server, "conf") else None
    url = "%s/api/stream/%s?q=%s" % (backend(conf), urllib.parse.quote(ep_id),
                                     urllib.parse.quote(quality or "compat"))
    headers = {"User-Agent": UA}
    rng = handler.headers.get("Range")
    if rng:
        headers["Range"] = rng

    req = urllib.request.Request(url, headers=headers)
    try:
        up = urllib.request.urlopen(req, timeout=30)
    except urllib.error.HTTPError as e:
        handler.send_response(e.code)
        handler.send_header("Content-Length", "0")
        handler.end_headers()
        return
    except Exception:
        handler.send_response(502)
        handler.send_header("Content-Length", "0")
        handler.end_headers()
        return

    try:
        handler.send_response(up.getcode())
        for k in ("Content-Type", "Content-Length", "Content-Range",
                  "Accept-Ranges", "Cache-Control"):
            v = up.headers.get(k)
            if v:
                handler.send_header(k, v)
        handler.send_header("Accept-Ranges", "bytes")
        handler.end_headers()
        while True:
            chunk = up.read(64 * 1024)
            if not chunk:
                break
            handler.wfile.write(chunk)
    except Exception:
        # 设备暂停/退出会直接断连接，属于正常现象
        pass
    finally:
        try:
            up.close()
        except Exception:
            pass


def health(conf):
    base = backend(conf)
    try:
        d = _get_json(base + "/health", timeout=5)
        return {"ok": True, "backend": base, "version": d.get("version"),
                "sources": d.get("sources")}
    except Exception as e:
        return {"ok": False, "backend": base, "msg": "%s: %s" % (type(e).__name__, e)}
