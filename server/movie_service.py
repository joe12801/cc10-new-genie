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
import base64
import difflib
import hashlib
import json
import os
import re
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import baidu_app
import baidu_source
import drama_service
import hls_proxy
import quark_app
import quark_source

PORT = 8897
HERE = os.path.dirname(os.path.abspath(__file__))

# 同一时间只让一个请求操作电视。
#
# ThreadingHTTPServer 是「一个请求一个线程」，客户端超时断开之后线程**不会停**：
# 它照样 force-stop、照样点击。几个超时的 /bdapp/play 叠在一起，就是好几个线程
# 同时抢同一台设备的焦点，互相把对方正在导航的界面关掉，最后连一个窗口都没有
# （mCurrentFocus=null），表现成「百度网盘卡住、点不动」。
# 2026-12-03 就是被我自己连发的几个请求搞成这样的，从此加锁。
_PLAY_LOCK = threading.Lock()
_PLAY_SINCE = [0.0]
_PLAY_DEAD_AFTER = 300.0        # 持锁超过这个时长基本可以判定为僵死


def play_acquire():
    """拿播放锁。拿不到就说明有别的请求正在操作电视。"""
    if _PLAY_LOCK.acquire(blocking=False):
        _PLAY_SINCE[0] = time.time()
        return True
    # 僵死收回：adb 卡在半路时线程不会退出，锁就永远不还，只能强行收
    if _PLAY_SINCE[0] and time.time() - _PLAY_SINCE[0] > _PLAY_DEAD_AFTER:
        try:
            _PLAY_LOCK.release()
        except Exception:
            pass
        if _PLAY_LOCK.acquire(blocking=False):
            _PLAY_SINCE[0] = time.time()
            return True
    return False


def play_release():
    try:
        _PLAY_LOCK.release()
    except Exception:
        pass


def _app_name_key(s):
    """
    网盘 TV App「按文件名排序」的排序键（实测 2026-12-03）：
    数字/符号开头 < 中文 < 英文字母。中文之间按拼音，这里用码点近似 ——
    同一部剧的文件前缀相同，比较的只是「第NN集」的数字，和排序方式无关。
    """
    c = ord(s[0]) if s else 0
    if c >= 0x2E80:
        return (1, s)
    if (0x41 <= c <= 0x5A) or (0x61 <= c <= 0x7A):
        return (2, s)
    return (0, s)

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
        return {"sources": [], "demo": False}
    try:
        with open(CONF_PATH, "r", encoding="utf-8") as f:
            c = json.load(f)
        c.setdefault("sources", [])
        c.setdefault("demo", False)   # 默认关：搜不到就报没找到，别拿测试片顶包
        return c
    except Exception:
        return {"sources": [], "demo": False}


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

    allow 是实测白名单（见 pick_sources.py 的打分）：名单里的源按名单顺序
    排到最前，名单外的留在后面当补充。
    - 境外出口：名单外的源基本全挂（403 region denied），直接砍掉；
    - 国内出口：名单外的源偶有可用，但顺序靠后，会被 max_sources 截断，
      等于「优先用好的，剩下的当备胎」。
    """
    src = list(conf.get("sources") or [])
    src.extend(remote_sources(conf.get("remote_list")))
    allow = conf.get("allow") or []
    if allow:
        rank = {n: i for i, n in enumerate(allow)}
        src.sort(key=lambda s: rank.get(s.get("name"), len(allow) + 1000))
        if overseas():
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
        if len(items) >= 30:      # 单个源 30 条足够，多的都是噪音
            break
    return items


def _norm_title(wd):
    """清理搜索词里的话尾巴。

    「我想看战狼这部电影」这类问法，客户端切词后常残留「战狼这部」，
    采集接口对脏词并不严格，会把最新入库的剧集一股脑返回（实测搜「战狼这部」
    第一条是《第五名发家》）。这里统一去掉指代后缀，且在查源之前就去。
    """
    wd = (wd or "").strip()
    for j in ("这部电影", "那部电影", "这个电影", "那个电影",
              "这部影片", "那部影片", "这部片子", "那部片子",
              "这部片", "那部片", "这个片", "那个片"):
        wd = wd.replace(j, "")
    for t in ("这部", "那部", "一部"):
        if wd.endswith(t) and len(wd) > len(t) + 1:
            wd = wd[:-len(t)]
    wd = wd.replace(" ", "").strip()
    # 去掉「电影/影片/片子」只在结尾，避免「电影女孩」这种片名被改坏
    for t in ("电影", "影片", "片子", "电视剧"):
        if wd.endswith(t) and len(wd) > len(t):
            wd = wd[:-len(t)]
    return wd.strip()


def search(wd, limit=12):
    conf = load_conf()
    wd = _norm_title(wd) or (wd or "").strip()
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
        ex = ThreadPoolExecutor(max_workers=min(12, len(sources)))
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

    # 相关度排序：完全相同 > 前缀吻合 > 包含关键词 > 关键词包含它 > 字面相似。
    # 采集接口普遍不做严格匹配，标题对不上的一律丢掉 —— 宁可报没找到，
    # 也不能让「战狼」播成《第五名发家》。
    # 同档之内按 allow 里的源质量排（魔都/非凡在前），否则每次搜索的顺序
    # 取决于哪个源先返回，同一部片会在不同源之间乱跳。
    rank = {n: i for i, n in enumerate(conf.get("allow") or [])}

    def score(it):
        n = (it.get("name") or "").strip()
        sr = rank.get(it.get("source") or "", 99)
        if not n:
            return (9, sr, 1.0)
        if n == wd:
            return (0, sr, 0.0)
        if n.startswith(wd):
            return (1, sr, float(len(n)))
        if wd in n:
            return (2, sr, float(len(n)))
        if n in wd:
            return (3, sr, float(len(n)))
        r = difflib.SequenceMatcher(None, wd, n).ratio()
        if r >= 0.5:
            return (4, sr, -r)
        return (9, sr, -r)

    results.sort(key=score)
    matched = [it for it in results if score(it)[0] < 9]
    dropped = len(results) - len(matched)
    if dropped:
        print("[search] %s: 丢弃 %d 条不相关结果" % (wd, dropped))
    results = matched

    if not results and conf.get("demo"):
        results = [DEMO]

    return results[:limit]


def _origin(url):
    p = urllib.parse.urlparse(url)
    port = ":%d" % p.port if p.port else ""
    return "%s://%s%s" % (p.scheme, p.hostname, port)


def _absolutize(path, ref):
    """把 m3u8 里的一行路径补成完整 URL。"""
    if path.startswith("http://") or path.startswith("https://"):
        return path
    if path.startswith("//"):
        return urllib.parse.urlparse(ref).scheme + ":" + path
    if path.startswith("/"):
        return _origin(ref) + path
    return ref[:ref.rfind("/") + 1] + path


def rewrite_playlist(url, host=""):
    """
    抓 m3u8，把分片改写成走本机代理的地址。

    采集站有两套写法，实测同一批 CMS 模板出来的站都用第二种：
      ① 相对路径              3000k/hls/mixed.m3u8
      ② 省略域名的绝对路径     /2024.../hls/index.m3u8
    第二种播放器会拼成 .../hls/2024.../index.m3u8 然后 404 —— MT8167 上表现为
    「画面不出来」或 nPlayer 的「此文件不可播放：110」。

    分片为什么要代理（而不是像以前那样让播放器直连源站）：
    源站每片都新开 TLS 连接，实测 1.0~1.7 秒；复用长连接只要 0.2~0.4 秒。
    而一片只播 2~3 秒，握手吃掉一半时间，1.2Mbps 的片子在 2.6Mbps 的带宽上
    照样一卡一卡。加上落盘缓存和顺序预取（见 hls_proxy），才真的顺。
    顺带把自签证书的源救回来 —— Android 严格校验会直接拒绝这类分片域名。

    @param host  本机服务地址，给了才改写成代理；空则只补全路径
    """
    body = _fetch_text(url, 2 * 1024 * 1024)
    if body is None or "#EXTM3U" not in body:
        return None
    # master playlist：跟到具体码率的子列表，省得播放器自己拼错
    if "#EXT-X-STREAM-INF" in body:
        sub = None
        for line in body.splitlines():
            t = line.strip()
            if t and not t.startswith("#"):
                sub = t
                break
        if not sub:
            return None
        sub_url = _absolutize(sub, url)
        body = _fetch_text(sub_url, 4 * 1024 * 1024)
        if body is None or "#EXTINF" not in body:
            return None
        url = sub_url

    out = []
    segs = []
    for line in body.splitlines():
        t = line.strip()
        if not t:
            out.append("")
            continue
        if t.startswith("#"):
            if 'URI="' in t:
                def _rep(m):
                    return 'URI="%s"' % _absolutize(m.group(1), url)
                t = re.sub(r'URI="([^"]+)"', _rep, t)
            out.append(t)
            continue
        segs.append(_absolutize(t, url))
        out.append("\x00S%d\x00" % (len(segs) - 1))

    if not segs:
        return None
    pid = hls_proxy.register(segs) if host else ""
    final = []
    for line in out:
        if line.startswith("\x00S"):
            i = int(line[2:-1])
            final.append("%s/hs/%s/%d.ts" % (host, pid, i) if pid else segs[i])
        else:
            final.append(line)
    return "\n".join(final) + "\n"


def _fetch_text(url, limit):
    """拉播放列表原文。走 hls_proxy 的长连接，顺便容忍自签证书。"""
    st, _, raw = hls_proxy._get(url, timeout=12, cap=limit)
    if st != 200:
        return None
    return raw.decode("utf-8", "ignore")


# ---------------------------------------------------------------- 夸克代理
#
# 夸克的 m3u8 和分片都认 cookie（不带就是 412），播放器自己拉不了。
# 所以这里做一层透明代理：
#   /qc.m3u8?fid=X  -> 带 cookie 取播放列表，把每行换成 /qc.seg?u=<base64>
#   /qc.seg?u=<...> -> 带 cookie 取回来原样吐给播放器（支持 Range，便于拖动）
# cookie 只在服务端，电视上什么都不用配。

def _b64(s):
    return base64.urlsafe_b64encode(s.encode("utf-8")).decode("ascii").rstrip("=")


def _unb64(s):
    pad = "=" * (-len(s) % 4)
    return base64.urlsafe_b64decode(s + pad).decode("utf-8", "ignore")


def _q_seg(host, url):
    return host + "/qc.seg?u=" + _b64(url)


# ---------------------------------------------------------------- 分片缓存
#
# 夸克非会员的分片是 ~600KB 一片、下要 5~6 秒，而一片能播 10 秒 —— 只有 1.5
# 倍余量，网络稍抖就断。所以把分片落盘，并顺着播放位置往后预取几片，播放器
# 来取时基本是磁盘直出。等价于让 nPlayer 有缓存，但它自己不做 HLS 的缓存。

QC_DIR = os.path.join(HERE, "qc_cache")
QC_MAX = 1500 * 1024 * 1024          # 一部 480p 约 600MB，留两部余量

_qc_order = {}       # fid -> [分片 url]
_qc_pos = {}         # fid -> {url: 序号}
_qc_busy = set()     # 正在预取的 fid，避免同一部片起一堆线程
_qc_lock = threading.Lock()
_qc_wrote = 0


def _qc_path(url):
    # 只取路径做 key，auth_key 换了也能命中
    h = hashlib.sha1(url.split("?")[0].encode("utf-8")).hexdigest()[:20]
    return os.path.join(QC_DIR, h + ".ts")


def _qc_register(fid, segs):
    with _qc_lock:
        _qc_order[fid] = list(segs)
        _qc_pos[fid] = {u: i for i, u in enumerate(segs)}
    _qc_warm(fid, 0, 3)


def _qc_read(url):
    try:
        p = _qc_path(url)
        if os.path.getsize(p) > 2048:
            with open(p, "rb") as f:
                return f.read()
    except OSError:
        pass
    return None


def _qc_write(url, body):
    global _qc_wrote
    try:
        os.makedirs(QC_DIR, exist_ok=True)
        p = _qc_path(url)
        tmp = p + ".part"
        with open(tmp, "wb") as f:
            f.write(body)
        os.replace(tmp, p)
        with _qc_lock:
            _qc_wrote += 1
            need = (_qc_wrote % 25) == 0
        if need:
            _qc_trim()
    except OSError:
        pass


def _qc_trim():
    """超上限就按 mtime 删最旧的，删到 80% 为止。"""
    try:
        items, total = [], 0
        for fn in os.listdir(QC_DIR):
            p = os.path.join(QC_DIR, fn)
            try:
                st = os.stat(p)
            except OSError:
                continue
            items.append((st.st_mtime, st.st_size, p))
            total += st.st_size
        if total <= QC_MAX:
            return
        items.sort()
        for _, sz, p in items:
            if total <= QC_MAX * 0.8:
                break
            try:
                os.remove(p)
                total -= sz
            except OSError:
                pass
    except OSError:
        pass


def _qc_get(url, timeout=30):
    """先磁盘，没有再找夸克。返回 (bytes, content-type, 是否命中缓存)。"""
    data = _qc_read(url)
    if data is not None:
        return data, "video/mp2t", True
    st, hdrs, body = quark_source.fetch(url, timeout=timeout, cap=64 * 1024 * 1024)
    if st not in (200, 206) or not body:
        raise quark_source.QuarkError("分片 HTTP %s" % st)
    _qc_write(url, body)
    ct = hdrs.get("Content-Type") or hdrs.get("content-type") or "video/mp2t"
    return body, ct, False


def _qc_warm(fid, start, n=4):
    """顺着播放位置往后预取 n 片；同一部片同时只跑一条线程。"""
    urls = _qc_order.get(fid) or []
    if not urls:
        return
    with _qc_lock:
        if fid in _qc_busy:
            return
        _qc_busy.add(fid)
    chunk = urls[start:start + n]

    def run():
        try:
            for u in chunk:
                if _qc_read(u) is None:
                    try:
                        _qc_get(u)
                    except Exception:
                        break
        finally:
            with _qc_lock:
                _qc_busy.discard(fid)

    threading.Thread(target=run, daemon=True, name="qc-warm").start()


def _qc_touch(url):
    """播放器取到某一篇，就接着往后预取。"""
    with _qc_lock:
        fid, idx = None, None
        for f, pos in _qc_pos.items():
            i = pos.get(url)
            if i is not None:
                fid, idx = f, i
                break
    if fid is not None:
        _qc_warm(fid, idx + 1, 4)


def quark_playlist(host, fid):
    """取夸克播放列表并改写成走本机代理的版本。

    顺手修一个坑：夸克转码流的 #EXTINF 全部写成 2.000，实际每片约 10 秒
    （998 片 × 600KB ≈ 2h45m）。播放器按 2 秒去排片，就会一直「来不及」，
    表现就是一卡一卡。这里按真实总时长重算每片时长。
    """
    v, txt = quark_source.playlist(fid)
    if "#EXTM3U" not in txt:
        return None
    base = v["url"][:v["url"].rfind("/") + 1]
    lines = txt.splitlines()

    # 每片真实时长 = 总时长 / 片数；原 EXTINF 之和差太多才改
    n = sum(1 for l in lines if l.strip() and not l.strip().startswith("#"))
    total = 0.0
    for l in lines:
        if l.strip().startswith("#EXTINF:"):
            try:
                total += float(l.strip()[8:].split(",")[0])
            except Exception:
                pass
    real = (float(v.get("dur") or 0) / n) if n else 0
    if real > 0 and abs(total - (v.get("dur") or 0)) > max(30, (v.get("dur") or 0) * 0.15):
        fixed = []
        for l in lines:
            t = l.strip()
            if t.startswith("#EXTINF:"):
                tail = t.split(",", 1)[1] if "," in t else ""
                fixed.append("#EXTINF:%.3f,%s" % (real, tail))
            elif t.startswith("#EXT-X-TARGETDURATION:"):
                fixed.append("#EXT-X-TARGETDURATION:%d" % (int(real + 0.999),))
            else:
                fixed.append(l)
        lines = fixed
        print("[quark] %s EXTINF 2.000 -> %.2f（%d 片 / %ds）" % (fid[:8], real, n, v.get("dur") or 0))

    segs, out = [], []
    for line in lines:
        t = line.strip()
        if not t:
            out.append("")
            continue
        if t.startswith("#"):
            if 'URI="' in t:
                t = re.sub(r'URI="([^"]+)"',
                           lambda m: 'URI="%s"' % _q_seg(host, _absolutize(m.group(1), base)), t)
            out.append(t)
            continue
        u = _absolutize(t, base)
        segs.append(u)
        out.append(_q_seg(host, u))

    _qc_register(fid, segs)
    return "\n".join(out) + "\n"


# ---------------------------------------------------------------- YouTube 片源
#
# 走 mp3.994938.xyz（yt-dlp + ffmpeg 包的一层 API）。为什么不直接用它的
# 前台 /api/video：那一条会 502「Sign in to confirm you're not a bot」，
# 而后台任务 /api/video/jobs 是通的（走 WARP 出口）。所以顺序必须是：
#   1. POST /api/video/jobs 建任务，轮询到 done
#   2. 再 GET /api/video 拿文件 —— 此时是本地缓存，直链 8MB/s 且支持 Range
# 第一条实测 3.5MB/s，161MB 的 720p 短片 46 秒下完。

YT_API = "https://mp3.994938.xyz"
YT_KEY_PATH = os.path.join(HERE, "yt_key.txt")
YT_READY_PATH = os.path.join(HERE, "yt_ready.json")

_YT = urllib.request.build_opener(urllib.request.ProxyHandler({}))
_yt_ready = None
_yt_lock = threading.Lock()
_yt_watch = {}          # vid@h -> 正在后台盯着的 job_id


def _yt_key():
    try:
        with open(YT_KEY_PATH, encoding="utf-8") as f:
            return f.read().strip()
    except OSError:
        return os.environ.get("YT_API_KEY", "")


def _yt_get(path, params, timeout=30):
    key = _yt_key()
    if not key:
        raise RuntimeError("缺少 YouTube 接口 key：server/yt_key.txt")
    p = dict(params or {})
    p["api_key"] = key
    url = YT_API + path + ("?" + urllib.parse.urlencode(p) if p else "")
    with _YT.open(url, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8", "replace"))


def _yt_post(path, body, timeout=30):
    key = _yt_key()
    if not key:
        raise RuntimeError("缺少 YouTube 接口 key：server/yt_key.txt")
    url = YT_API + path + "?api_key=" + urllib.parse.quote(key)
    req = urllib.request.Request(url, data=json.dumps(body).encode("utf-8"),
                                 headers={"Content-Type": "application/json"},
                                 method="POST")
    with _YT.open(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8", "replace"))


def _yt_table():
    global _yt_ready
    with _yt_lock:
        if _yt_ready is None:
            try:
                with open(YT_READY_PATH, encoding="utf-8") as f:
                    _yt_ready = json.load(f)
            except Exception:
                _yt_ready = {}
        return _yt_ready


def _yt_remember(vid, h, info):
    t = _yt_table()
    t["%s@%d" % (vid, h)] = info
    try:
        with open(YT_READY_PATH, "w", encoding="utf-8") as f:
            json.dump(t, f, ensure_ascii=False, indent=1)
    except OSError:
        pass


def yt_search(wd, limit=8):
    j = _yt_get("/api/search", {"q": wd, "limit": limit})
    out = []
    for x in j.get("results") or []:
        out.append({"id": x.get("id"), "title": x.get("title"),
                    "channel": x.get("channel"), "dur": x.get("duration") or 0,
                    "thumb": x.get("thumbnail") or ""})
    return out


def _yt_watch_job(job_id, vid, h, title, dur):
    """后台盯任务，下载完就记进 yt_ready.json，下次点播直接播。"""
    try:
        for _ in range(360):          # 最多 30 分钟
            time.sleep(5)
            try:
                q = _yt_get("/api/video/jobs/" + job_id, {})
            except Exception:
                continue
            st = q.get("status")
            if st == "done":
                res = q.get("result") or {}
                _yt_remember(vid, h, {
                    "title": res.get("title") or title, "dur": res.get("duration") or dur,
                    "size": res.get("size") or 0, "at": time.time(),
                })
                print("[yt] 缓存完成 %s %dp %s" % (vid, h, title))
                return
            if st in ("failed", "error"):
                print("[yt] 缓存失败 %s: %s" % (vid, q.get("error") or q.get("message")))
                return
    finally:
        _yt_watch.pop("%s@%d" % (vid, h), None)


def yt_prepare(wd="", vid="", h=720, wait=20):
    """
    点播前先把片准备好。返回 dict：
      ready=True  -> 已经有缓存，可以直接播 /yt.mp4?id=
      ready=False -> 正在下载，带 pct / msg，过一会儿再问
    """
    h = 720 if h not in (360, 480, 720, 1080) else h
    title, dur = "", 0
    if not vid:
        hits = yt_search(wd, limit=1)
        if not hits:
            return {"ok": False, "msg": "YouTube 上没搜到「%s」" % wd}
        vid, title, dur = hits[0]["id"], hits[0]["title"], hits[0]["dur"]

    tbl = _yt_table()
    hit = tbl.get("%s@%d" % (vid, h))
    if hit:
        return {"ok": True, "ready": True, "id": vid, "h": h,
                "title": hit.get("title") or title, "dur": hit.get("dur") or dur,
                "url": "/yt.mp4?id=%s&h=%d" % (vid, h)}

    tag = "%s@%d" % (vid, h)
    if tag not in _yt_watch:
        j = _yt_post("/api/video/jobs", {"video_id": vid, "height": h, "background": True})
        jid = j.get("job_id") or ""
        if not jid:
            return {"ok": False, "msg": "建缓存任务失败"}
        _yt_watch[tag] = jid
        t = threading.Thread(target=_yt_watch_job, args=(jid, vid, h, title, dur),
                             daemon=True, name="yt-watch")
        t.start()

    # 同步等一会儿：短片（几十 MB）能一次等到 ready 直接播；长片等不到就把
    # 进度返回去，让上层报一句「正在缓存」，用户再问一次时通常已经好了。
    jid = _yt_watch.get(tag, "")
    deadline = time.time() + wait
    last_pct, last_msg = 0.0, "正在缓存"
    while time.time() < deadline:
        time.sleep(2)
        try:
            q = _yt_get("/api/video/jobs/" + jid, {})
        except Exception:
            continue
        st = q.get("status")
        if st == "done":
            res = q.get("result") or {}
            _yt_remember(vid, h, {"title": res.get("title") or title,
                                  "dur": res.get("duration") or dur,
                                  "size": res.get("size") or 0, "at": time.time()})
            return {"ok": True, "ready": True, "id": vid, "h": h,
                    "title": res.get("title") or title, "dur": res.get("duration") or dur,
                    "url": "/yt.mp4?id=%s&h=%d" % (vid, h)}
        if st in ("failed", "error"):
            return {"ok": False, "msg": q.get("error") or "YouTube 缓存失败"}
        last_pct = q.get("progress") or 0
        last_msg = q.get("message") or last_msg

    return {"ok": True, "ready": False, "id": vid, "h": h,
            "pct": round(last_pct, 1), "msg": last_msg, "title": title, "url": ""}


# ---------------------------------------------------------------- YouTube 听书
#
# mp3.994938.xyz 对超过 900 秒的音频直接 413（它自己的 MUSIC_MAX_DURATION_SEC），
# 所以几小时一本的合集下不了，只能一集一集来：搜「书名 有声书 第NN集」→
# 挑 15 分钟以内的 → 下到本地缓存 → 从本地文件播（能 seek，「继续听」才准）。
AUDIO_DIR = os.path.join(HERE, "audio_cache")
AUDIO_MAX_SEC = int(os.environ.get("YT_AUDIO_MAX_SEC", "900"))
AUDIO_BITRATE = int(os.environ.get("YT_AUDIO_BITRATE", "64"))


def _yt_ep_of(title):
    """从标题里抠集号：第01集 / 第1回 / EP01。"""
    t = title or ""
    m = re.search(r"第\s*0*(\d{1,3})\s*[集回期話话]", t)
    if m:
        return int(m.group(1))
    m = re.search(r"[Ee][Pp]\.?\s*0*(\d{1,3})(?!\d)", t)
    if m:
        return int(m.group(1))
    return 0


def yt_audio_search(book, ep=1, want=6):
    """
    在 YouTube 上找这本书的分集，只收 ≤AUDIO_MAX_SEC 的。

    先精确搜「书名 有声书 第NN集」，搜不到再放宽到「书名 有声书」「书名 评书」，
    这样「下一集」时即使精确集号没有，也能从宽结果里捡。
    """
    queries = ["%s 有声书 第%02d集" % (book, ep), "%s 有声书" % book, "%s 评书" % book]
    seen, out = set(), []
    for q in queries:
        try:
            hits = yt_search(q, limit=12)
        except Exception as e:
            print("[yt] 搜 %s 失败: %s" % (q, e))
            continue
        for h in hits:
            vid = h.get("id") or ""
            dur = h.get("dur") or 0
            if not vid or vid in seen or dur < 60 or dur > AUDIO_MAX_SEC:
                continue
            seen.add(vid)
            out.append({"vid": vid, "title": h.get("title") or "", "dur": dur,
                        "ep": _yt_ep_of(h.get("title") or ""),
                        "channel": h.get("channel") or ""})
        if len(out) >= want:
            break
    out.sort(key=lambda x: (0 if x["ep"] == ep else 1, x["ep"] or 9999))
    return out


def yt_audio_file(vid, bitrate=None):
    """把一集音频落到本地缓存（首次 30~90 秒），返回 (路径, 是否命中缓存)。"""
    bitrate = int(bitrate or AUDIO_BITRATE)
    os.makedirs(AUDIO_DIR, exist_ok=True)
    p = os.path.join(AUDIO_DIR, "%s_%d.mp3" % (vid, bitrate))
    if os.path.exists(p) and os.path.getsize(p) > 20000:
        return p, True
    url = (YT_API + "/api/music?video_id=" + urllib.parse.quote(vid)
           + "&bitrate=%d&api_key=" % bitrate + urllib.parse.quote(_yt_key()))
    tmp = p + ".part"
    try:
        with _YT.open(url, timeout=600) as r, open(tmp, "wb") as f:
            while True:
                b = r.read(1 << 16)
                if not b:
                    break
                f.write(b)
    except Exception:
        try:
            os.remove(tmp)
        except OSError:
            pass
        raise
    if os.path.getsize(tmp) < 20000:
        os.remove(tmp)
        raise RuntimeError("音频下载不完整")
    os.replace(tmp, p)
    return p, False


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

    def do_HEAD(self):
        self.send_response(200)
        self.send_header("Content-Length", "0")
        self.send_header("Accept-Ranges", "bytes")
        self.end_headers()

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
                    "drama": drama_service.health(conf),
                    "quark": {"login": quark_source.logged_in(),
                              "saved": len(quark_source._state())},
                    "baidu": baidu_source.health(),
                    "hls": hls_proxy.stats(),
                    "stat": _stat,
                })
                return

            # ---------- 短剧 ----------
            if u.path == "/drama/health":
                self._json(drama_service.health(load_conf()))
                return

            if u.path == "/drama/search":
                if not wd:
                    self._json({"ok": False, "msg": "缺少 wd"}, 400)
                    return
                items = drama_service.search(wd, load_conf())
                self._json({"ok": True, "wd": wd, "count": len(items), "items": items})
                return

            if u.path == "/drama/detail":
                did = (q.get("id") or [""])[0].strip()
                src = (q.get("source") or ["hongguo"])[0].strip()
                if not did:
                    self._json({"ok": False, "msg": "缺少 id"}, 400)
                    return
                host = self.headers.get("Host") or ("127.0.0.1:%d" % PORT)
                quality = (q.get("q") or ["compat"])[0].strip()
                try:
                    d = drama_service.detail(load_conf(), did, src, host, quality)
                except Exception as e:
                    self._json({"ok": False, "msg": "%s: %s" % (type(e).__name__, e)}, 502)
                    return
                self._json(d)
                return

            if u.path.startswith("/drama/stream/"):
                ep = urllib.parse.unquote(u.path[len("/drama/stream/"):]).strip()
                if not ep:
                    self._json({"ok": False, "msg": "缺少集ID"}, 400)
                    return
                quality = (q.get("q") or ["compat"])[0].strip()
                drama_service.relay_stream(self, ep, quality)
                return

            if u.path == "/search":
                if not wd:
                    self._json({"ok": False, "msg": "缺少 wd"}, 400)
                    return
                items = search(wd)
                self._json({"ok": True, "wd": wd, "count": len(items), "items": items})
                return

            # ---------- 夸克片源 ----------
            # 采集站搜不到时才走这里：搜分享 -> 转存 -> 转码流，慢（约 3~10 秒）
            # 但覆盖的是采集站没有的片。返回的 url 是本机代理的播放列表。
            if u.path == "/quark/search":
                if not wd:
                    self._json({"ok": False, "msg": "缺少 wd"}, 400)
                    return
                host = "http://" + (self.headers.get("Host") or ("127.0.0.1:%d" % PORT))
                try:
                    items = quark_source.search(wd, host=host, limit=1, max_probe=3)
                except Exception as e:
                    self._json({"ok": False, "msg": "%s: %s" % (type(e).__name__, e)}, 502)
                    return
                self._json({"ok": True, "wd": wd, "count": len(items), "items": items})
                return

            # ---------- 夸克 App 内播放 ----------
            # 电视上装了夸克网盘 TV 版，就没必要再代理 HLS：转存过去的文件直接
            # 出现在 App 列表里，点开是 App 自己的播放器（1080p、带字幕、能拖）。
            # 这条要先转存（3~10 秒）再用 adb 点屏幕，整段 15 秒左右。
            if u.path == "/qapp/play":
                if not wd:
                    self._json({"ok": False, "msg": "缺少 wd"}, 400)
                    return
                try:
                    info = quark_source.prepare(wd)
                except Exception as e:
                    self._json({"ok": False, "stage": "prepare",
                                "msg": "%s: %s" % (type(e).__name__, e)}, 502)
                    return
                r = quark_app.play(info["file"])
                r.update({"name": info["name"], "file": info["file"]})
                self._json(r)
                return

            if u.path == "/qapp/key":
                code = (q.get("k") or ["23"])[0].strip()
                self._json(quark_app.key(code))
                return

            # 退出：这台机器滑不走（左侧是电容触键），只能靠指令
            if u.path == "/bdapp/exit":
                self._json(baidu_app.exit_app(home=("home" in q)))
                return

            # 返回上一步：只按返回键（播放页 -> 文件列表，列表页 -> 上一层目录），
            # 不关 App。和 /bdapp/exit 的区别就是「退一层」和「整个退出」
            if u.path == "/bdapp/back":
                try:
                    n = int((q.get("n") or ["3"])[0] or 3)
                except Exception:
                    n = 3
                self._json(baidu_app.back(n))
                return

            # 音量：Android 的 setStreamVolume 在这台机器上是死的（返回成功但
            # 索引永远是 0），真正管事的是混音器上的功放增益 0..7。见 baidu_app.volume
            if u.path == "/bdapp/vol":
                try:
                    if "set" in q:
                        r = baidu_app.volume(int((q.get("set") or ["0"])[0]))
                    elif "up" in q:
                        r = baidu_app.vol_step(1)
                    elif "down" in q:
                        r = baidu_app.vol_step(-1)
                    else:
                        r = baidu_app.volume()
                except Exception as e:
                    self._json({"ok": False, "msg": str(e)}, 500)
                    return
                self._json(r)
                return

            # 清理过期日期目录。默认只预览（dry=1），带 go=1 才真删；days= 可临时改保留天数
            if u.path == "/bdapp/clean":
                try:
                    days = (q.get("days") or [None])[0]
                    self._json(baidu_source.cleanup_old(
                        days, dry=("go" not in q)))
                except Exception as e:
                    self._json({"ok": False, "msg": str(e)}, 500)
                return

            # 只搜不转：排查「搜不到 / 搜错了」用。wd=片名&alias=a,b
            if u.path == "/bdapp/probe":
                if not wd:
                    self._json({"ok": False, "msg": "缺少 wd"}, 400)
                    return
                try:
                    aliases = [a for a in re.split(r"[|,，、;；]", (q.get("alias") or [""])[0]) if a.strip()]
                    rows = baidu_source.probe(wd, aliases)
                    self._json({"ok": True, "wd": wd, "alias": aliases, "cands": rows})
                except Exception as e:
                    self._json({"ok": False, "msg": str(e)}, 500)
                return

            # ---------------- 有声书 / 播客 ----------------
            # 音源在用户自己的网盘里（聚合站没有音频资源，见 baidu_source 那段的说明）。
            # 这里只负责：列这本书的音频、把播放地址给助手、记/取听到哪儿。
            if u.path == "/audio/find":
                if not wd:
                    self._json({"ok": False, "msg": "缺少 wd"}, 400)
                    return
                try:
                    book, files = baidu_source.audio_find(wd)
                except Exception as e:
                    self._json({"ok": False, "msg": "%s: %s" % (type(e).__name__, e)}, 502)
                    return
                if not files:
                    self._json({"ok": False, "wd": wd,
                                "msg": "网盘里没有找到「%s」的音频" % wd})
                    return
                prog = baidu_source.audio_progress(book)
                items = []
                for f in files:
                    fid = f.get("fs_id")
                    items.append({"name": f.get("server_filename") or "",
                                  "fid": fid, "size": f.get("size") or 0,
                                  "url": "/bd.mp4?fid=%s&ct=audio/mpeg" % fid})
                # 上次听到哪一集、听到第几秒 —— 名字对得上就接着那儿放
                idx, pos = 0, 0
                if prog.get("pos"):
                    for i, it in enumerate(items):
                        if it["name"] == prog.get("name"):
                            idx, pos = i, int(prog["pos"])
                            break
                self._json({"ok": True, "book": book, "count": len(items),
                            "index": idx, "pos": pos, "items": items})
                return

            if u.path == "/audio/lib":
                try:
                    self._json({"ok": True, "books": baidu_source.audio_lib()})
                except Exception as e:
                    self._json({"ok": False, "msg": "%s: %s" % (type(e).__name__, e)}, 500)
                return

            if u.path == "/audio/progress":
                try:
                    book = (q.get("book") or [""])[0].strip()
                    raw = (q.get("pos") or [""])[0].strip()
                    name = (q.get("name") or [""])[0]
                    r = baidu_source.audio_progress(book, int(raw) if raw else None, name)
                    self._json(dict(r, ok=True))
                except Exception as e:
                    self._json({"ok": False, "msg": str(e)}, 400)
                return

            # YouTube 听书：先搜分集（不下载），再按 vid 下载到本地缓存
            if u.path == "/audio/yt":
                if not wd:
                    self._json({"ok": False, "msg": "缺少 wd"}, 400)
                    return
                try:
                    ep = int((q.get("ep") or ["1"])[0] or 1)
                except ValueError:
                    ep = 1
                try:
                    items = yt_audio_search(wd, ep)
                except Exception as e:
                    self._json({"ok": False, "msg": "%s: %s" % (type(e).__name__, e)}, 502)
                    return
                if not items:
                    self._json({"ok": False, "wd": wd, "ep": ep,
                                "msg": "YouTube 上没搜到「%s」15 分钟以内的分集" % wd})
                    return
                prog = baidu_source.audio_progress(wd)
                self._json({"ok": True, "book": wd, "ep": ep,
                            "max_sec": AUDIO_MAX_SEC, "pos": prog.get("pos") or 0,
                            "items": items})
                return

            if u.path == "/audio/yt/get":
                vid = (q.get("vid") or [""])[0].strip()
                if not vid:
                    self._json({"ok": False, "msg": "缺少 vid"}, 400)
                    return
                # 已经整集落盘了：给带 Range 的本地文件地址，「继续听」能精确 seek。
                # 还没落盘：给实时转发地址 —— 先下后播要等十几分钟（实测 27KB/s），
                # 边下边播 30 秒就能出声，播完这一集本地也就有完整文件了。
                p = os.path.join(AUDIO_DIR, "%s_%d.mp3" % (vid, AUDIO_BITRATE))
                if os.path.exists(p) and os.path.getsize(p) > 20000:
                    self._json({"ok": True, "vid": vid, "cached": True,
                                "size": os.path.getsize(p),
                                "url": "/audio/file?vid=" + urllib.parse.quote(vid)})
                else:
                    self._json({"ok": True, "vid": vid, "cached": False, "size": 0,
                                "url": "/audio/live?vid=" + urllib.parse.quote(vid)})
                return

            # 边下边播：把 API 的 mp3 流原样转给播放器，同时写一份到本地缓存
            if u.path == "/audio/live":
                vid = (q.get("vid") or [""])[0].strip()
                if not vid:
                    self._json({"ok": False, "msg": "缺少 vid"}, 400)
                    return
                url = (YT_API + "/api/music?video_id=" + urllib.parse.quote(vid)
                       + "&bitrate=%d&api_key=" % AUDIO_BITRATE + urllib.parse.quote(_yt_key()))
                try:
                    resp = _YT.open(url, timeout=120)
                except urllib.error.HTTPError as e:
                    detail = ""
                    try:
                        detail = e.read(300).decode("utf-8", "replace")
                    except Exception:
                        pass
                    print("[yt] live %s -> %s %s" % (vid, e.code, detail[:120]))
                    self._json({"ok": False,
                                "msg": "这一集下不了（%d）" % e.code,
                                "detail": detail[:200]}, 502)
                    return
                except Exception as e:
                    self._json({"ok": False, "msg": "%s: %s" % (type(e).__name__, e)}, 502)
                    return
                os.makedirs(AUDIO_DIR, exist_ok=True)
                final = os.path.join(AUDIO_DIR, "%s_%d.mp3" % (vid, AUDIO_BITRATE))
                tmp = final + ".%d.part" % id(self)
                self.send_response(200)
                self.send_header("Content-Type", "audio/mpeg")
                self.send_header("Accept-Ranges", "none")
                self.send_header("Connection", "close")
                self.end_headers()
                self.close_connection = True
                try:
                    with open(tmp, "wb") as f:
                        while True:
                            b = resp.read(65536)
                            if not b:
                                break
                            f.write(b)
                            self.wfile.write(b)
                    if os.path.getsize(tmp) > 20000:
                        os.replace(tmp, final)      # 整集下完，下次直接读本地文件
                        print("[yt] 音频缓存完成 %s %dKB" % (vid, os.path.getsize(final) // 1024))
                except Exception as e:
                    print("[yt] live 转发中断 %s: %s" % (vid, e))
                finally:
                    try:
                        resp.close()
                    except Exception:
                        pass
                    try:
                        if os.path.exists(tmp):
                            os.remove(tmp)
                    except OSError:
                        pass
                return

            # 本地缓存文件 + Range（能 seek，「继续听」从记录的位置接着放）
            if u.path == "/audio/file":
                vid = (q.get("vid") or [""])[0].strip()
                p = os.path.join(AUDIO_DIR, "%s_%d.mp3" % (vid, AUDIO_BITRATE))
                if not vid or not os.path.exists(p):
                    self._json({"ok": False, "msg": "音频还没准备好"}, 404)
                    return
                size = os.path.getsize(p)
                rng = (self.headers.get("Range") or "").strip()
                m = re.match(r"bytes=(\d+)-(\d*)", rng)
                if m:
                    start = int(m.group(1))
                    stop = int(m.group(2)) if m.group(2) else size - 1
                else:
                    start, stop = 0, size - 1
                start = max(0, min(start, size - 1))
                stop = max(start, min(stop, size - 1))
                ln = stop - start + 1
                self.send_response(206 if rng else 200)
                self.send_header("Content-Type", "audio/mpeg")
                self.send_header("Content-Length", str(ln))
                if rng:
                    self.send_header("Content-Range", "bytes %d-%d/%d" % (start, stop, size))
                self.send_header("Accept-Ranges", "bytes")
                self.end_headers()
                with open(p, "rb") as f:
                    f.seek(start)
                    left = ln
                    while left > 0:
                        b = f.read(min(65536, left))
                        if not b:
                            break
                        self.wfile.write(b)
                        left -= len(b)
                return

            # 百度网盘 App 自己播：服务端只做「搜片 → 转存到 /年/月/日 → adb 点开」。
            # 这个号是 SVIP，App 里是满速原画；/bd.mp4 那条代理受非会员限速，
            # 0.14MB/s 对 1.5GB 一集根本放不动，只剩兜底价值。
            if u.path == "/bdapp/play":
                if not wd:
                    self._json({"ok": False, "msg": "缺少 wd"}, 400)
                    return
                if not play_acquire():
                    self._json({"ok": False, "busy": True,
                                "msg": "上一次播放还在操作电视，等它结束再试"}, 409)
                    return
                try:
                    try:
                        ep = int((q.get("ep") or ["0"])[0] or 0)
                    except Exception:
                        ep = 0
                    # 电影还是电视剧：助手端大模型判断（1/0）；没传就按分享里的文件猜
                    sq = (q.get("series") or [""])[0]
                    series = True if sq == "1" else (False if sq == "0" else None)
                    # 别名（助手端大模型给的另一种写法/英文名），文件名对不上片名时用它兜
                    aliases = [a for a in re.split(r"[|,，、;；]", (q.get("alias") or [""])[0]) if a.strip()]
                    host = "http://" + (self.headers.get("Host") or ("127.0.0.1:%d" % PORT))
                    try:
                        items = baidu_source.search(wd, ep=ep, host=host, limit=1, max_probe=5,
                                                    series=series, lean=True, aliases=aliases)
                    except Exception as e:
                        self._json({"ok": False, "stage": "search",
                                    "msg": "%s: %s" % (type(e).__name__, e)}, 502)
                        return
                    if not items:
                        self._json({"ok": False, "stage": "search", "msg": "网盘里没有"}, 404)
                        return
                    it = items[0]
                    e0 = it["episodes"][0]
                    # 目标文件在目录里按名称排序的位置：App 列表切成按名称排序后，
                    # 直接翻到那一屏再找（84 集的目录不用一屏屏滑）。算不出来就从头找。
                    # 排序规则得跟 App 一致：实测（2026-12-03 截图）是「数字开头 < 中文 < 英文字母」，
                    # Python 默认把英文排在中文前面，按它算会直接翻到列表底（E85…E95）。
                    dirp = e0.get("dir") or ""
                    fn = (e0.get("path") or "").rsplit("/", 1)[-1]
                    pos, first = None, ""
                    try:
                        names = sorted(((x.get("server_filename") or "")
                                        for x in baidu_source._list(dirp) if not x.get("isdir")),
                                       key=_app_name_key)
                        if fn in names:
                            pos = names.index(fn)
                        if names:
                            first = names[0]
                    except Exception:
                        pos, first = None, ""
                    # quick：换集时网盘 App 本来就停在目标目录，让 play 先试
                    # 「按返回回列表直接点」的快速通道，不行再重启 App 走完整流程。
                    # 助手端换集时也不弹等待画面（那个全屏 Activity 会把网盘盖住）。
                    quick = (q.get("quick") or ["1"])[0] != "0"
                    r = baidu_app.play(dirp, e0.get("path") or "", pos=pos,
                                       quick=quick, first=first)
                    r.update({"name": it.get("name") or wd, "ep": e0.get("name") or "",
                              "no": e0.get("no") or 0,       # 真实集号，助手端换集用
                              "file": e0.get("path") or ""})
                    self._json(r)
                    return
                finally:
                    play_release()

            # ---------- 百度片源 ----------
            # 百度给的是整片 mp4（不是 HLS），nPlayer 按 Range 边下边播，能拖。
            # 代价是这个号被限速到 0.17MB/s，快进要等 —— 所以只在用户明确说
            # 「百度网盘」时才走，绝不自动兜底。
            if u.path == "/bd/search":
                if not wd:
                    self._json({"ok": False, "msg": "缺少 wd"}, 400)
                    return
                host = "http://" + (self.headers.get("Host") or ("127.0.0.1:%d" % PORT))
                # ep：剧集要第几集。不传就是 0（从第 1 集开始），否则「三国演义」
                # 会按体积随机落到中间某一集。
                try:
                    ep = int((q.get("ep") or ["0"])[0] or 0)
                except Exception:
                    ep = 0
                try:
                    items = baidu_source.search(wd, host=host, limit=1, max_probe=4, ep=ep)
                except Exception as e:
                    self._json({"ok": False, "msg": "%s: %s" % (type(e).__name__, e)}, 502)
                    return
                self._json({"ok": True, "wd": wd, "ep": ep, "count": len(items), "items": items})
                return

            if u.path == "/bd.mp4":
                fid = (q.get("fid") or [""])[0].strip()
                if not fid:
                    self._json({"ok": False, "msg": "缺少 fid"}, 400)
                    return
                # 百度只认**闭区间**：bytes=0-1023 正常，bytes=0- 直接 403，整片请求
                # 也是 403。播放器起播偏偏常发「bytes=0-」这种开区间，照原样转给百度
                # 就是黑屏（实测 nPlayer/内置播放器都这样）。
                # 所以这里把请求收成一段一段：每段 4MB（8MB 以上百度也 403），
                # 播放器拿到 206 + Content-Range 会自己接着要下一段。
                CHUNK = 4 * 1024 * 1024
                rng = (self.headers.get("Range") or "").strip()
                m = re.match(r"bytes=(\d+)-(\d*)", rng)
                if m:
                    start = int(m.group(1))
                    stop = min(int(m.group(2)), start + CHUNK - 1) if m.group(2) \
                        else start + CHUNK - 1
                else:
                    start, stop = 0, CHUNK - 1
                try:
                    resp = baidu_source.open_stream(fid, rng="bytes=%d-%d" % (start, stop))
                except Exception as e:
                    print("[baidu] 取流失败 %s: %s" % (fid, e))
                    self.send_response(502)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                # 流式转发：6GB 的 4K 一次性读进内存会直接把服务打死
                try:
                    self.send_response(206 if resp.status == 206 else resp.status)
                    # ct=audio/mpeg：同一个代理也用来放有声书（mp3）。只认严格的 mime 形状，
                    # 不让外部字符串直接进响应头。
                    ct = (q.get("ct") or [""])[0].strip()
                    if not re.match(r"^[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+$", ct):
                        ct = ""
                    self.send_header("Content-Type",
                                     ct or resp.headers.get("Content-Type") or "video/mp4")
                    for k in ("Content-Length", "Content-Range"):
                        v = resp.headers.get(k)
                        if v:
                            self.send_header(k, v)
                    self.send_header("Accept-Ranges", "bytes")
                    self.end_headers()
                    while True:
                        chunk = resp.read(65536)
                        if not chunk:
                            break
                        self.wfile.write(chunk)
                except Exception:
                    pass
                finally:
                    try:
                        resp.close()
                    except Exception:
                        pass
                return

            if u.path == "/qc.m3u8":
                fid = (q.get("fid") or [""])[0].strip()
                if not fid:
                    self._json({"ok": False, "msg": "缺少 fid"}, 400)
                    return
                host = "http://" + (self.headers.get("Host") or ("127.0.0.1:%d" % PORT))
                try:
                    body = quark_playlist(host, fid)
                except Exception as e:
                    self._json({"ok": False, "msg": "%s: %s" % (type(e).__name__, e)}, 502)
                    return
                if body is None:
                    self._json({"ok": False, "msg": "拉不到播放列表"}, 502)
                    return
                raw = body.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.apple.mpegurl")
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("Access-Control-Allow-Origin", "*")
                self.end_headers()
                self.wfile.write(raw)
                return

            if u.path == "/qc.seg":
                target = _unb64((q.get("u") or [""])[0])
                if not target.startswith("http"):
                    self._json({"ok": False, "msg": "缺少 u"}, 400)
                    return
                rng = self.headers.get("Range") or ""
                try:
                    if rng:
                        # 拖动进度条会带 Range：整片缓存没意义，直接透传
                        st, hdrs, body = quark_source.fetch(
                            target, rng=rng, timeout=30, cap=64 * 1024 * 1024)
                        ct = (hdrs.get("Content-Type") or hdrs.get("content-type")
                              or "video/mp2t")
                        cr = hdrs.get("Content-Range") or hdrs.get("content-range")
                        self.send_response(206 if cr else (st if st in (200, 206) else 200))
                        self.send_header("Content-Type", ct)
                        self.send_header("Content-Length", str(len(body)))
                        self.send_header("Accept-Ranges", "bytes")
                        if cr:
                            self.send_header("Content-Range", cr)
                        self.end_headers()
                        self.wfile.write(body)
                        return
                    body, ct, hit = _qc_get(target)
                except Exception as e:
                    self.send_response(502)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                _qc_touch(target)
                self.send_response(200)
                self.send_header("Content-Type", ct)
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("X-QC-Cache", "hit" if hit else "miss")
                self.end_headers()
                self.wfile.write(body)
                return

            # ---------- YouTube 片源 ----------
            if u.path == "/yt/search":
                if not wd:
                    self._json({"ok": False, "msg": "缺少 wd"}, 400)
                    return
                try:
                    self._json({"ok": True, "wd": wd, "items": yt_search(wd, limit=8)})
                except Exception as e:
                    self._json({"ok": False, "msg": "%s: %s" % (type(e).__name__, e)}, 502)
                return

            if u.path == "/yt/prepare":
                vid = (q.get("id") or [""])[0].strip()
                try:
                    h = int((q.get("h") or ["720"])[0])
                except ValueError:
                    h = 720
                if not wd and not vid:
                    self._json({"ok": False, "msg": "缺少 wd 或 id"}, 400)
                    return
                try:
                    self._json(yt_prepare(wd=wd, vid=vid, h=h))
                except Exception as e:
                    self._json({"ok": False, "msg": "%s: %s" % (type(e).__name__, e)}, 502)
                return

            if u.path == "/yt.mp4":
                vid = (q.get("id") or [""])[0].strip()
                try:
                    h = int((q.get("h") or ["720"])[0])
                except ValueError:
                    h = 720
                hit = _yt_table().get("%s@%d" % (vid, h))
                if not vid or not hit:
                    self._json({"ok": False, "msg": "还没缓存好"}, 404)
                    return
                up = YT_API + "/api/video?" + urllib.parse.urlencode({
                    "video_id": vid, "height": h, "api_key": _yt_key()})
                hdrs = {"User-Agent": UA}
                rng = self.headers.get("Range") or ""
                if rng:
                    hdrs["Range"] = rng
                try:
                    r = _YT.open(urllib.request.Request(up, headers=hdrs), timeout=60)
                except Exception:
                    self.send_response(502)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                if r.status >= 400:
                    # 服务端缓存被清了，把记录作废，让上层重新 prepare
                    _yt_table().pop("%s@%d" % (vid, h), None)
                    self.send_response(404)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                self.send_response(r.status)
                for k in ("Content-Type", "Content-Length", "Content-Range",
                          "Accept-Ranges", "Last-Modified"):
                    v = r.headers.get(k)
                    if v:
                        self.send_header(k, v)
                self.end_headers()
                try:
                    while True:
                        c = r.read(262144)
                        if not c:
                            break
                        self.wfile.write(c)
                except (BrokenPipeError, ConnectionResetError):
                    pass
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

            if u.path == "/hls":
                src = (q.get("u") or [""])[0]
                if not src.startswith("http"):
                    self._json({"ok": False, "msg": "缺少 u"}, 400)
                    return
                host = "http://" + (self.headers.get("Host") or ("127.0.0.1:%d" % PORT))
                body = rewrite_playlist(src, host)
                if body is None:
                    self._json({"ok": False, "msg": "拉不到播放列表"}, 502)
                    return
                raw = body.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.apple.mpegurl")
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("Access-Control-Allow-Origin", "*")
                self.end_headers()
                self.wfile.write(raw)
                return

            if u.path.startswith("/hs/"):
                # /hs/<pid>/<序号>.ts —— 末尾留个 .ts，播放器认扩展名更省心
                parts = u.path[4:].split("/")
                pid = parts[0] if parts else ""
                try:
                    idx = int(parts[1].split(".")[0]) if len(parts) > 1 else 0
                except ValueError:
                    idx = 0
                rng = self.headers.get("Range") or ""
                try:
                    st, hdrs, body = hls_proxy.seg(pid, idx, rng=rng)
                except ValueError as e:
                    self._json({"ok": False, "msg": str(e)}, 404)
                    return
                except Exception:
                    self.send_response(502)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                self.send_response(st if st in (200, 206) else 200)
                self.send_header("Content-Type", hdrs.get("Content-Type") or "video/mp2t")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Accept-Ranges", "bytes")
                if hdrs.get("Content-Range"):
                    self.send_header("Content-Range", hdrs["Content-Range"])
                self.end_headers()
                self.wfile.write(body)
                return

            self._json({"ok": False, "msg": "unknown path"}, 404)
        except Exception as e:
            try:
                self._json({"ok": False, "msg": str(e)[:200]}, 500)
            except Exception:
                pass


def _clean_job():
    """
    定期清掉过期的 /年/月/日 目录（保留天数见 baidu_source.KEEP_DAYS，默认 7 天）。

    只碰网盘接口，不碰设备。启动后先等 60 秒再跑第一次（别和刚开机的第一次
    点播抢网络），之后每 6 小时看一眼 —— 没有过期目录时只花三四次列目录请求。
    BDAPP_KEEP_DAYS=0 时整个关掉。
    """
    if baidu_source.KEEP_DAYS <= 0:
        return
    time.sleep(60)
    while True:
        try:
            baidu_source.cleanup_old()
        except Exception as e:
            print("[baidu] 清理失败（下轮再试）: %s" % e)
        time.sleep(6 * 3600)


def main():
    # pythonw 下 sys.stdout 是 None：下面第一句 print 直接抛 AttributeError，
    # 进程秒退、端口也没人听，报错还看不见（只能看到「服务没响应」）。
    # 日志落到 server/movie_service.log，用 pythonw 常驻才靠得住。
    if sys.stdout is None or sys.stderr is None:
        try:
            _log = open(os.path.join(HERE, "movie_service.log"), "a",
                        encoding="utf-8", buffering=1)
            if sys.stdout is None:
                sys.stdout = _log
            if sys.stderr is None:
                sys.stderr = _log
        except Exception:
            pass
    # 服务跑在 systemd 下时 stdout 是文件，Python 按块缓冲：[baidu] 那些排查用的
    # 日志要凑满一块才刷出去，看 svc.log 永远滞后。改成按行刷新。
    for s in (sys.stdout, sys.stderr):
        try:
            s.reconfigure(line_buffering=True)
        except Exception:
            pass
    conf = load_conf()
    n = len(conf.get("sources") or [])
    print("movie service on :%d, sources=%d, demo=%s" % (PORT, n, conf.get("demo")))
    if n == 0:
        print("提示：%s 里 sources 为空，当前只返回测试片" % CONF_PATH)
    threading.Thread(target=_clean_job, daemon=True, name="bd-clean").start()
    ThreadingHTTPServer(("0.0.0.0", PORT), H).serve_forever()


if __name__ == "__main__":
    main()
