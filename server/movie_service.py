#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
影视点播搜索服务

背景
----
微软音乐那边有 MeowMusicServer 负责「歌名 -> 可播地址」，电影没有对应服务。
这里补一个：把查询词发给若干影视采集接口（苹果CMS v10 标准格式），
聚合回 m3u8/mp4 直链，交给设备上的 TvActivity 全屏播放。

对外接口
--------
GET /search?wd=英雄        —— 聚合搜索，返回 JSON
GET /play?wd=英雄&i=0      —— 直接 302 到第 i 个结果的直链（方便浏览器里试）
GET /health                —— 各源可用性

配置
----
同目录 movie_sources.json:
{
  "sources": [
    {"name": "示例源", "base": "https://example.com", "type": "maccms"}
  ],
  "demo": true
}
sources 为空时返回 demo 测试片（开源动画电影 Big Buck Bunny 的公开测试流），
用来验证链路是否通，不代表任何片源。

用法
----
python movie_service.py
pythonw movie_service.py
"""
import json
import os
import threading
import time
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = 8897
HERE = os.path.dirname(os.path.abspath(__file__))
CONF_PATH = os.path.join(HERE, "movie_sources.json")
CACHE_PATH = os.path.join(HERE, "movie_sources_cache.json")
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0 Safari/537.36")
TIMEOUT = 6

# 链路自检用：Blender 开源动画电影 Big Buck Bunny 的公开 HLS 测试流
DEMO = {
    "name": "大雄兔（链路测试片）",
    "year": "2008",
    "pic": "",
    "source": "demo",
    "episodes": [{"name": "正片", "url": "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"}],
}

_lock = threading.Lock()
_stat = {}          # 源名 -> {"ok": n, "fail": n, "last": 错误信息}

# 出口地区缓存：很多影视源限制境外 IP（返回 403 "The region has been denied"），
# 走代理时只能用白名单里的源；直连国内时放开全部。
_overseas = None
_region_ts = 0.0


def overseas():
    global _overseas, _region_ts
    now = time.time()
    if _overseas is not None and now - _region_ts < 1800:
        return _overseas
    try:
        j = json.loads(http_get("http://ip-api.com/json/?fields=countryCode", 5)
                       .decode("utf-8", "ignore"))
        code = (j.get("countryCode") or "").upper()
        _overseas = bool(code) and code != "CN"
        _region_ts = now
        print("出口地区: %s -> %s" % (code or "?", "境外，启用白名单" if _overseas else "国内，放开全部源"))
    except Exception:
        # 探测失败时保守处理：按境外算，用白名单，至少能出结果
        if _overseas is None:
            _overseas = True
            _region_ts = now
    return _overseas


def load_conf():
    if not os.path.exists(CONF_PATH):
        return {"sources": [], "demo": True}
    try:
        with open(CONF_PATH, "r", encoding="utf-8") as f:
            c = json.load(f)
        c.setdefault("sources", [])
        c.setdefault("demo", True)
        return c
    except Exception:
        return {"sources": [], "demo": True}


def remote_sources(url):
    """
    从远程清单拉取源列表（格式：[{name, baseUrl, enabled, priority}]），
    拉到就更新本地缓存；拉不到就用上次缓存，避免断网时整个功能失效。
    """
    if not url:
        return []
    try:
        raw = http_get(url, 15)
        arr = json.loads(raw.decode("utf-8", "ignore"))
        out = []
        for x in arr:
            if not x.get("enabled", True):
                continue
            base = (x.get("baseUrl") or "").strip()
            if not base:
                continue
            out.append({
                "name": x.get("name") or x.get("id") or base,
                "base": base,
                "priority": x.get("priority", 999),
            })
        out.sort(key=lambda s: s.get("priority", 999))
        try:
            with open(CACHE_PATH, "w", encoding="utf-8") as f:
                json.dump(out, f, ensure_ascii=False)
        except Exception:
            pass
        return out
    except Exception:
        try:
            with open(CACHE_PATH, "r", encoding="utf-8") as f:
                return json.load(f)
        except Exception:
            return []


def all_sources(conf):
    """
    本地手填的源排在最前面，远程清单按 priority 追加。

    allow 是源名白名单：清单里 78 个源实测只有十几个在「境外出口」下能通
    （其余要么搜索超时，要么播放地址返回 403「The region has been denied」）。
    白名单为空表示不过滤。
    """
    src = list(conf.get("sources") or [])
    src.extend(remote_sources(conf.get("remote_list")))
    allow = conf.get("allow") or []
    if allow and overseas():
        keep = set(allow)
        src = [s for s in src if s.get("name") in keep]
    return src


def http_get(url, timeout=TIMEOUT):
    req = urllib.request.Request(url, headers={
        "User-Agent": UA,
        "Accept": "application/json,text/plain,*/*",
    })
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def parse_play(vod):
    """
    解析苹果CMS 的播放字段。

    vod_play_from 与 vod_play_url 都是用 $$$ 分隔的「线路」，
    每个线路内部再用 # 分隔分集：
        from: feifan$$$ffm3u8
        url : 第01集$https://x/share/abc#第02集$...$$$正片$https://x/2026/xx/index.m3u8
    第一条线路常常是 share/ 网页地址，不是直链，必须按线路分开判断，
    否则会把整串拼在一起，取到播不了的地址。
    """
    froms = str(vod.get("vod_play_from") or "").split("$$$")
    urls = str(vod.get("vod_play_url") or "").split("$$$")
    lines = []
    for i, seg in enumerate(urls):
        eps = []
        for part in seg.split("#"):
            part = part.strip()
            if not part:
                continue
            if "$" in part:
                nm, url = part.split("$", 1)
            else:
                nm, url = "", part
            url = url.strip()
            if not url.startswith("http"):
                continue
            if ".m3u8" not in url and ".mp4" not in url:
                continue
            eps.append({"name": nm.strip() or "正片", "url": url})
        if eps:
            nm = froms[i].strip() if i < len(froms) else ("line%d" % i)
            lines.append({"line": nm, "episodes": eps})
    # 优先 m3u8 线路：share/ 这类网页地址基本播不了
    lines.sort(key=lambda l: 0 if "m3u8" in l["line"].lower() else 1)
    return lines


def query_source(src, wd):
    """查询单个苹果CMS源，返回条目列表"""
    name = src.get("name") or src.get("base", "?")
    base = (src.get("base") or "").rstrip("/")
    if not base:
        raise ValueError("base 为空")
    # base 可能是 .../api.php/provide/vod，也可能只到域名，两种都兼容
    if "api.php" in base:
        url = "%s?ac=detail&wd=%s" % (base, urllib.parse.quote(wd))
    else:
        url = "%s/api.php/provide/vod/?ac=detail&wd=%s" % (base, urllib.parse.quote(wd))
    raw = http_get(url)
    data = json.loads(raw.decode("utf-8", "ignore"))
    items = []
    for vod in (data.get("list") or []):
        lines = parse_play(vod)
        if not lines:
            continue
        best = lines[0]
        items.append({
            "name": vod.get("vod_name") or "",
            "year": str(vod.get("vod_year") or ""),
            "pic": vod.get("vod_pic") or "",
            "source": name,
            "line": best["line"],
            "episodes": best["episodes"][:80],   # 剧集多时截断，避免响应过大
        })
    return items


def search(wd, limit=12):
    conf = load_conf()
    sources = all_sources(conf)
    # 78 个源全查会慢到没法用，按 priority 挑前若干个并发查就够
    try:
        cap = int(conf.get("max_sources", 12))
    except Exception:
        cap = 12
    sources = sources[:max(1, cap)]
    results = []

    if sources:
        # 不用 with：with 退出时会等所有线程跑完，最慢的源能把整体拖到 20 秒以上。
        # 这里最多等 BUDGET 秒，到点就用手上已有的结果，慢源让它自己跑完丢弃。
        BUDGET = 9
        ex = ThreadPoolExecutor(max_workers=min(8, len(sources)))
        futs = {ex.submit(query_source, s, wd): s for s in sources}
        try:
            for fu in as_completed(futs, timeout=BUDGET):
                src = futs[fu]
                nm = src.get("name") or src.get("base", "?")
                try:
                    got = fu.result()
                    with _lock:
                        st = _stat.setdefault(nm, {"ok": 0, "fail": 0, "last": ""})
                        st["ok"] += 1
                        st["last"] = ""
                    results.extend(got)
                except Exception as e:
                    with _lock:
                        st = _stat.setdefault(nm, {"ok": 0, "fail": 0, "last": ""})
                        st["fail"] += 1
                        st["last"] = str(e)[:120]
        except Exception:
            pass           # 超时：有多少算多少
        ex.shutdown(wait=False)

    # 按片名相关度粗排：完全相同的排前面，其次包含关键词的
    def score(it):
        n = it.get("name", "")
        if n == wd:
            return 0
        if wd in n:
            return 1
        if n in wd:
            return 2
        return 3
    results.sort(key=score)

    if not results and conf.get("demo"):
        results = [DEMO]

    return results[:limit]


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *a):
        pass

    def _json(self, obj, code=200):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        try:
            u = urllib.parse.urlparse(self.path)
            q = urllib.parse.parse_qs(u.query)
            wd = (q.get("wd") or [""])[0].strip()

            if u.path == "/health":
                conf = load_conf()
                srcs = all_sources(conf)
                self._json({
                    "ok": True,
                    "port": PORT,
                    "overseas": overseas(),
                    "total_sources": len(srcs),
                    "using": [s.get("name") for s in srcs[:int(conf.get("max_sources", 12))]],
                    "remote_list": conf.get("remote_list", ""),
                    "demo": conf.get("demo"),
                    "stat": _stat,
                })
                return

            if u.path == "/search":
                if not wd:
                    self._json({"ok": False, "msg": "缺少 wd"}, 400)
                    return
                items = search(wd)
                self._json({"ok": True, "wd": wd, "count": len(items), "items": items})
                return

            if u.path == "/play":
                items = search(wd) if wd else []
                try:
                    i = int((q.get("i") or ["0"])[0])
                except Exception:
                    i = 0
                if not items or i >= len(items) or not items[i]["episodes"]:
                    self._json({"ok": False, "msg": "没有可播地址"}, 404)
                    return
                target = items[i]["episodes"][0]["url"]
                self.send_response(302)
                self.send_header("Location", target)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return

            self._json({"ok": False, "msg": "unknown path"}, 404)
        except Exception as e:
            try:
                self._json({"ok": False, "msg": str(e)[:200]}, 500)
            except Exception:
                pass


def main():
    conf = load_conf()
    n = len(conf.get("sources") or [])
    print("movie service on :%d, sources=%d, demo=%s" % (PORT, n, conf.get("demo")))
    if n == 0:
        print("提示：%s 里 sources 为空，当前只返回测试片" % CONF_PATH)
    ThreadingHTTPServer(("0.0.0.0", PORT), H).serve_forever()


if __name__ == "__main__":
    main()
