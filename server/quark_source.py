#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
夸克网盘片源

为什么单独做一条
----------------
苹果CMS 采集站给的是「网页里的直链」，经常 404、返回一段 HTML，或者干脆是
share/ 网页（nPlayer 一打开就弹「此文件不可播放」）。夸克这条不一样：分享里的
视频只要**转存到自己网盘**，就能拿到官方转码的 m3u8，时长是整个片子，不像
video_preview 那种「试看几分钟」。

代价有两个，都得代码里兜住：
1. m3u8 和分片都**认 cookie**（不带就 412），播放器自己拉不了 —— 所以服务端
   多了一层代理：/qc.m3u8 出播放列表，/qc.seg 传分片，cookie 只在服务端。
2. 非会员只能看 480p 的转码（/file/play 的 video_list 里只有 low 一档）。
   有会员的话这里会自动选到最高一档，不用改代码。

三步
----
1. 搜候选：lovebits.uk 的三个聚合接口（纯 JSON、免登录、只要一个公开 token）
2. 转存：/share/sharepage/save + 轮询 /task，拿到自己网盘里的 fid
3. 取流：/file/play 拿转码 m3u8，交给 movie_service 代理出去

转存会占网盘空间，所以按 sid 缓存 fid（同一部片不重复转存），并只保留最近
MAX_SAVED 部，超了就删最旧的。

对外
----
search(title, host=...) -> 与 movie_service 的 /search 同构的条目列表，
其中 url 是本机代理的播放列表地址。

cookie 放 server/quark_cookie.txt（或环境变量 QUARK_COOKIE），不要提交进仓库。
"""

import http.client
import json
import os
import random
import re
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

SITE = "https://lovebits.uk"
ENDPOINTS = ("getDyfx", "getJuzi", "getTTZJB")
TOKEN = "xiaoqian"          # 站点前端 JS 里的公开 token，不是账号
TOKEN_ENV = "LOVEBITS_TOKEN"

API = "https://drive-pc.quark.cn/1/clouddrive"
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0 Safari/537.36")

# 网盘放行必须直连：服务常常是被带 HTTP(S)_PROXY 的终端拉起来的，那个代理
# 一旦换端口/退出，所有分片请求就 10061 连接被拒，播放一卡一卡（实测踩过）。
_DIRECT = urllib.request.build_opener(urllib.request.ProxyHandler({}))

# 夸克一个分片 600KB 左右、要下 5~6 秒，每片重新 TLS 握手太亏，按线程复用一个连接。
_TLS = ssl.create_default_context()
_TL = threading.local()


def _conn_for(u, timeout):
    pool = getattr(_TL, "pool", None)
    if pool is None:
        pool = _TL.pool = {}
    key = (u.scheme, u.hostname, u.port)
    c = pool.get(key)
    if c is None:
        if u.scheme == "https":
            c = http.client.HTTPSConnection(u.hostname, u.port or 443,
                                            timeout=timeout, context=_TLS)
        else:
            c = http.client.HTTPConnection(u.hostname, u.port or 80, timeout=timeout)
        pool[key] = c
    return c, key


def _drop(key):
    pool = getattr(_TL, "pool", None) or {}
    c = pool.pop(key, None)
    try:
        if c:
            c.close()
    except Exception:
        pass


QUARK_RE = re.compile(r"pan\.quark\.cn/s/([0-9a-zA-Z]{6,})")
PWD_RES = (
    re.compile(r"(?:提取码|密码|pwd)[^\w]{0,3}([0-9a-zA-Z]{4})", re.I),
    re.compile(r"\?pwd=([0-9a-zA-Z]{4})", re.I),
)
VIDEO_EXT = (".mp4", ".mkv", ".avi", ".ts", ".mov", ".flv", ".wmv", ".m4v", ".rmvb")

# 明显不是正片的词：预告、花絮、字幕、压缩包
NOISE = ("预告", "花絮", "特辑", "解说", "reaction", "sample", "字幕", "ass", "srt")


class QuarkError(RuntimeError):
    pass


# ---------------------------------------------------------------- cookie

HERE = os.path.dirname(os.path.abspath(__file__))
COOKIE_FILES = (os.path.join(HERE, "quark_cookie.txt"),
                os.path.join(HERE, "ck.txt"))
SAVE_CACHE = os.path.join(HERE, "quark_saved.json")
MAX_SAVED = 10          # 保留最近几部转存，1 部约 1~3GB

_cookie = None


def cookie():
    """夸克登录态。没有就当游客用（只有试看，时长不全）。"""
    global _cookie
    if _cookie is not None:
        return _cookie
    c = (os.environ.get("QUARK_COOKIE") or "").strip()
    if not c:
        for p in COOKIE_FILES:
            try:
                with open(p, encoding="utf-8") as f:
                    c = f.read().strip().replace("\n", "").replace("\r", "")
            except Exception:
                continue
            if c and "=" in c:
                break
            c = ""
    _cookie = c
    return c


def logged_in():
    return len(cookie()) > 0


# ---------------------------------------------------------------- 站点搜索

def _post(url, form, timeout=12):
    data = urllib.parse.urlencode(form).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers={
        "User-Agent": UA,
        "Content-Type": "application/x-www-form-urlencoded",
        "Accept": "application/json, text/plain, */*",
        "Referer": SITE + "/",
    })
    with _DIRECT.open(req, timeout=timeout) as r:
        return r.read().decode("utf-8", "replace")


def _clean(s):
    import html
    s = re.sub(r"<[^>]+>", " ", str(s or ""))
    s = html.unescape(s)
    return re.sub(r"\s+", " ", s).strip()


def _records(payload):
    out = []
    for it in (payload.get("list") or []):
        body = it.get("answer") or it.get("copyText") or ""
        body = _clean(str(body).replace("↵", "\n").replace("<br>", "\n"))
        out.append({"title": _clean(it.get("question") or ""), "body": body})
    return out


def _extract(records):
    """把记录拆成一条条夸克分享。提取码只在本链接与下一个网盘链接之间找。"""
    found = {}
    other = re.compile(r"(?:pan\.baidu\.com|lanzou|pan\.xunlei\.com|aliyundrive|"
                       r"alipan\.com|115\.com|123pan)")
    for rec in records:
        blob = rec["title"] + "\n" + rec["body"]
        marks = sorted([m.start() for m in QUARK_RE.finditer(blob)]
                       + [m.start() for m in other.finditer(blob)])
        for m in QUARK_RE.finditer(blob):
            sid = m.group(1)
            nxt = min([p for p in marks if p > m.end()] or [len(blob)])
            slot = blob[m.end():min(nxt, m.end() + 120)]
            pwd = ""
            for pat in PWD_RES:
                mm = pat.search(slot)
                if mm:
                    pwd = mm.group(1)
                    break
            it = found.get(sid)
            if it is None:
                found[sid] = {
                    "sid": sid,
                    "url": "https://pan.quark.cn/s/" + sid,
                    "pwd": pwd,
                    "label": _label(blob, m.start()),
                    "body": (rec["title"] + " " + rec["body"])[:600],
                }
            elif pwd and not it["pwd"]:
                it["pwd"] = pwd
    return list(found.values())


def _label(blob, pos):
    """链接在同一行前面常写着片名，例如「沙丘2 (2024)HD4K&1080P BD：<链接>」。"""
    start = blob.rfind("\n", 0, pos) + 1
    seg = _clean(blob[start:pos])
    seg = re.sub(r"https?://\S*", "", seg)
    seg = re.sub(r"(?:夸克|KK|链接|地址|网盘)\s*[:：]?", "", seg, flags=re.I)
    seg = seg.strip(" :：-|｜、")
    return seg if 1 < len(seg) <= 60 else ""


def _score(item, title, year=None):
    blob = (item["label"] + " " + item["body"]).lower()
    core = re.sub(r"[《》\s]", "", title or "").lower()
    flat = re.sub(r"[《》\s]", "", blob)
    s = 0
    if core:
        if core in flat:
            s += 50
            # 片名后紧跟汉字往往是被蹭词头（《英雄》→《英雄连》）
            tails = [flat[m.end():m.end() + 1] for m in re.finditer(re.escape(core), flat)]
            if tails and all(re.match(r"[\u4e00-\u9fa5]", t or " ") for t in tails):
                s -= 20
        else:
            pairs = sum(1 for i in range(len(core) - 1) if core[i:i + 2] in blob)
            s += min(pairs * 8, 32)
    if year and str(year) in blob:
        s += 25
    if "1080" in blob:
        s += 8
    if re.search(r"2160|4k|uhd", blob):
        s -= 4
    for k in NOISE:
        if k in blob:
            s -= 20
    if item["pwd"]:
        s += 4
    item["score"] = s
    return s


def candidates(title, year=None, limit=8):
    """并发查三个聚合接口，返回按相关度排好的夸克分享。"""
    import os
    token = os.environ.get(TOKEN_ENV) or TOKEN
    got = []
    lock = []

    def one(ep):
        try:
            raw = _post("%s/v/api/%s" % (SITE, ep), {"name": title, "token": token})
            return ep, json.loads(raw)
        except Exception as e:      # 单个接口挂了不影响其它
            return ep, {"_err": "%s: %s" % (type(e).__name__, e)}

    with ThreadPoolExecutor(max_workers=3) as ex:
        for ep, payload in ex.map(one, ENDPOINTS):
            lock.append(ep)
            if isinstance(payload, dict) and payload.get("_err"):
                print("[quark] %s 失败: %s" % (ep, payload["_err"]))
                continue
            got.extend(_extract(_records(payload)))

    seen, out = set(), []
    for it in got:
        if it["sid"] in seen:
            continue
        seen.add(it["sid"])
        _score(it, title, year)
        out.append(it)
    out.sort(key=lambda x: -x["score"])
    return [x for x in out if x["score"] >= 20][:limit]


# ---------------------------------------------------------------- 夸克接口

def _api(path, params, body=None, tries=2):
    p = {"pr": "ucpro", "fr": "pc", "uc_param_str": "",
         "__dt": random.randint(200, 9999), "__t": int(time.time() * 1000)}
    p.update(params)
    url = API + path + "?" + urllib.parse.urlencode(p)
    data = json.dumps(body).encode("utf-8") if body is not None else None
    headers = {"User-Agent": UA, "Referer": "https://pan.quark.cn/",
               "Accept": "application/json, text/plain, */*"}
    ck = cookie()
    if ck:
        headers["Cookie"] = ck
    if body is not None:
        headers["Content-Type"] = "application/json"
    last = None
    for i in range(tries):
        req = urllib.request.Request(url, data=data, headers=headers,
                                     method="POST" if body is not None else "GET")
        try:
            with _DIRECT.open(req, timeout=15) as r:
                j = json.loads(r.read().decode("utf-8", "replace"))
            if j.get("status") in (200, "200", None):
                return j
            msg = j.get("message") or j.get("msg") or ""
            raise QuarkError("code=%s %s" % (j.get("code"), msg))
        except urllib.error.HTTPError as e:
            last = "HTTP %s" % e.code
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            last = str(e)
        if i < tries - 1:
            time.sleep(0.6)
    raise QuarkError(str(last))


def stoken(sid, pwd=""):
    j = _api("/share/sharepage/token", {},
             {"pwd_id": sid, "passcode": pwd or ""})
    tok = (j.get("data") or {}).get("stoken")
    if not tok:
        raise QuarkError("没拿到 stoken")
    return str(tok)


def _list(sid, tok, pdir_fid="0"):
    out, page = [], 1
    while page <= 8:
        j = _api("/share/sharepage/detail", {
            "pwd_id": sid, "stoken": tok, "pdir_fid": pdir_fid,
            "force": "0", "_page": page, "_size": 100,
            "_sort": "file_type:asc,updated_at:desc",
        })
        items = (j.get("data") or {}).get("list") or []
        out.extend(items)
        total = (j.get("metadata") or {}).get("_total")
        if not items or (isinstance(total, int) and len(out) >= total):
            break
        page += 1
    return out


def _videos(sid, tok, pdir_fid="0", depth=0):
    """只收视频文件。分享常是「电影/片名.mp4」这样套一层目录。"""
    files = []
    for it in _list(sid, tok, pdir_fid):
        name = it.get("file_name") or ""
        if it.get("dir") or it.get("file_type") == 0:
            if depth < 3:
                for sub in _videos(sid, tok, str(it.get("fid")), depth + 1):
                    sub["name"] = name + "/" + sub["name"]
                    files.append(sub)
            continue
        if name.lower().endswith(VIDEO_EXT):
            it["name"] = name
            files.append(it)
    return files


def _preview(sid, tok, f):
    j = _api("/share/sharepage/video_preview", {
        "pwd_id": sid, "stoken": tok,
        "fid": f["fid"], "fid_token": f.get("share_fid_token") or "",
    })
    d = j.get("data") or {}
    pi = d.get("play_info") or {}
    return {
        "url": pi.get("url") or "",
        "w": pi.get("width") or 0,
        "h": pi.get("height") or 0,
        "size": pi.get("size") or 0,
        "status": d.get("trans_status"),
    }


# ---------------------------------------------------------------- 转存 + 取流

_saved = None


def _state():
    global _saved
    if _saved is None:
        try:
            with open(SAVE_CACHE, encoding="utf-8") as f:
                _saved = json.load(f)
        except Exception:
            _saved = {}
    return _saved


def _persist():
    try:
        tmp = SAVE_CACHE + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(_state(), f, ensure_ascii=False, indent=1)
        os.replace(tmp, SAVE_CACHE)
    except Exception as e:
        print("[quark] 写转存记录失败: %s" % e)


def _evict():
    """网盘不是仓库。只留最近几部，超了删最旧的那条转存。"""
    st = _state()
    while len(st) > MAX_SAVED:
        sid = min(st, key=lambda k: st[k].get("at") or 0)
        fid = (st.get(sid) or {}).get("fid")
        del st[sid]
        if fid:
            try:
                _api("/file/delete", {}, {"fids": [fid], "dir": False})
                print("[quark] 清理旧转存 %s" % fid)
            except Exception as e:
                print("[quark] 清理 %s 失败: %s" % (fid, e))
    _persist()


def _save(sid, tok, f, to_pdir="0"):
    """
    把分享里的文件转存到自己网盘。

    非会员只能看转存后的转码流：分享态那个 video_preview 是「试看」，几分钟就断。
    转存要等一个异步任务（实测 1~6 秒，看文件大小），所以必须轮询 /task。
    """
    j = _api("/share/sharepage/save", {}, {
        "fid_list": [f["fid"]],
        "fid_token_list": [f.get("share_fid_token") or ""],
        "to_pdir_fid": to_pdir,
        "pwd_id": sid, "stoken": tok, "pdir_fid": "0", "scene": "link",
    })
    task = (j.get("data") or {}).get("task_id")
    if not task:
        raise QuarkError("转存没拿到 task_id")
    for _ in range(40):
        time.sleep(0.8)
        q = _api("/task", {"task_id": task, "retry_index": 1})
        d = q.get("data") or {}
        if d.get("status") == 2:
            fids = ((d.get("save_as") or {}).get("save_as_top_fids") or [])
            if fids:
                return str(fids[0])
            raise QuarkError("转存成功但没给 fid")
        if d.get("status") == 3:
            raise QuarkError("转存失败")
    raise QuarkError("转存超时")


def _save_cached(sid, tok, f):
    st = _state()
    hit = st.get(sid)
    if hit and hit.get("fid"):
        return str(hit["fid"])
    fid = _save(sid, tok, f)
    st[sid] = {"fid": fid, "at": time.time(), "name": f.get("name") or ""}
    _evict()
    return fid


_stream = {}       # fid -> (取的时刻, 转码流信息)


def stream(fid):
    """转存后的文件 -> 转码流。非会员只有 480p，有会员会自动选到最高一档。"""
    hit = _stream.get(fid)
    if hit and time.time() - hit[0] < 600:
        return hit[1]
    j = _api("/file/play", {"fid": fid, "resolution": "low"})
    vs = (j.get("data") or {}).get("video_list") or []
    vs = [v for v in vs if v.get("url")]
    if not vs:
        raise QuarkError("没有可播的转码流")
    v = max(vs, key=lambda x: ((x.get("height") or 0), (x.get("bitrate") or 0)))
    out = {
        "url": v["url"],
        "w": v.get("width") or 0,
        "h": v.get("height") or 0,
        "dur": v.get("duration") or 0,
        "kbps": round((v.get("bitrate") or 0) / 1000.0, 1),
    }
    _stream[fid] = (time.time(), out)
    return out


def fetch(url, rng="", timeout=20, cap=16 * 1024 * 1024):
    """
    带 cookie 拉一个地址。m3u8 和分片都认这个 cookie，缺了就是 412。

    走直连 + 长连接复用（见 _DIRECT / _conn_for）：夸克分片一个 600KB、
    要下 5 秒左右，握手那 0.3 秒能省则省；失败了丢掉连接重连一次。

    @return (status, headers, bytes)
    """
    h = {"User-Agent": UA, "Referer": "https://pan.quark.cn/", "Accept": "*/*"}
    ck = cookie()
    if ck:
        h["Cookie"] = ck
    if rng:
        h["Range"] = rng
    u = urllib.parse.urlparse(url)
    path = (u.path or "/") + (("?" + u.query) if u.query else "")
    last = None
    for i in range(2):
        c, key = _conn_for(u, timeout)
        try:
            c.request("GET", path, headers=h)
            r = c.getresponse()
            body = r.read(cap)
            hdrs = dict(r.getheaders())
            if r.will_close:
                _drop(key)
            return r.status, hdrs, body
        except Exception as e:      # 连接被对端关了、超时 -> 重连再试一次
            last = e
            _drop(key)
            if i:
                raise
    raise QuarkError(str(last))


def playlist(fid):
    """取某部已转存影片的 m3u8 原文。"""
    v = stream(fid)
    st, hdrs, body = fetch(v["url"], cap=4 * 1024 * 1024)
    return v, body.decode("utf-8", "ignore")


def _pretty(n):
    try:
        n = float(n)
    except Exception:
        return "?"
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return ("%.0f%s" % (n, unit)) if unit == "B" else ("%.1f%s" % (n, unit))
        n /= 1024.0
    return "?"


def _pick(files):
    """挑一个最省事的：名字带 1080p 优先，避开 4K/原盘，其余按体积从小到大。"""
    def key(f):
        n = (f.get("name") or "").lower()
        noisy = any(k in n for k in NOISE)
        is4k = bool(re.search(r"2160|4k|uhd", n))
        is1080 = "1080" in n
        return (noisy, is4k, 0 if is1080 else 1, f.get("size") or 0)
    return sorted(files, key=key)[0] if files else None


def prepare(title, max_probe=3):
    """
    只做「搜 + 转存」，不取转码流。

    给电视上的夸克 App 播放用：转存过去的文件会直接出现在 App 的列表里，
    由客户端点开就行 —— App 自带播放器给的是 1080p，比我们代理 m3u8（非会员
    只有 480p）稳得多，也不用服务端转发分片。

    @return {"name", "file", "fid", "size"}
    """
    if not logged_in():
        raise QuarkError("没有夸克登录态")
    cands = candidates(title)
    if not cands:
        raise QuarkError("没搜到分享")
    last = None
    for c in cands[:max_probe]:
        try:
            tok = stoken(c["sid"], c.get("pwd") or "")
            files = _videos(c["sid"], tok)
            if not files:
                raise QuarkError("分享里没有视频文件")
            f = _pick(files)
            fid = _save_cached(c["sid"], tok, f)
            return {"name": _title_of(c, title), "file": f.get("name") or "",
                    "fid": fid, "size": f.get("size") or 0}
        except Exception as e:
            last = e
            print("[quark] prepare 跳过 %s: %s" % (c["sid"], e))
            continue
    raise QuarkError("分享都拿不到文件：%s" % last)


def resolve(item, want_title="", host=""):
    """
    一条分享 -> 能播的条目。取不到就抛 QuarkError。

    host 给定时，episodes[].url 换成服务端代理地址（/qc.m3u8?fid=）；
    没给就返回夸克原始地址 —— 那个地址不带 cookie 拉不动，只适合命令行排查。
    """
    sid = item["sid"]
    tok = stoken(sid, item.get("pwd") or "")
    files = _videos(sid, tok)
    if not files:
        raise QuarkError("分享里没有视频文件")
    f = _pick(files)
    name = _title_of(item, want_title)

    if logged_in():
        fid = _save_cached(sid, tok, f)
        v = stream(fid)
        url = (host.rstrip("/") + "/qc.m3u8?fid=" + fid) if host else v["url"]
        w, h, size, dur = v["w"], v["h"], (f.get("size") or 0), v["dur"]
    else:
        pv = _preview(sid, tok, f)
        if not pv["url"]:
            st = pv.get("status")
            raise QuarkError("拿不到播放地址%s" % ("" if not st else "（转码状态 %s）" % st))
        url, w, h, size, dur = pv["url"], 0, pv["h"], pv["size"], 0
        print("[quark] 没有登录态，只能试看：%s" % name)

    ep_name = re.sub(r"^.*/", "", f.get("name") or "正片")
    bits = []
    if h:
        bits.append("%dx%d" % (w, h) if w else "%dp" % int(h))
    bits.append(ep_name)
    if size:
        bits.append(_pretty(size))
    if dur:
        bits.append("%d分钟" % round(dur / 60.0))
    label = " ".join(bits)

    eps = [{"name": label, "url": url}]
    return {
        "name": name,
        "year": _year_of(item),
        "pic": "",
        "source": "夸克",
        "line": "quark",
        "episodes": eps,
        "score": item.get("score", 0),
        "h": h or 0,
        "size": size or 0,
    }


def _title_of(item, want):
    """展示名。带《》的直接取；否则用搜索词——保证客户端比对片名时不会跑偏。"""
    for blob in (item.get("label") or "", item.get("body") or ""):
        m = re.search(r"《([^》]{1,30})》", blob)
        if m:
            return m.group(1).strip()
    if want:
        return want
    lab = item.get("label") or ""
    lab = re.split(r"[\[(（【]", lab)[0]
    return _clean(lab)[:30] or "未知影片"


def _year_of(item):
    blob = item.get("label", "") + " " + item.get("body", "")
    m = re.search(r"(?:19|20)\d{2}", blob)
    return m.group(0) if m else ""


# ---------------------------------------------------------------- 对外

def search(title, year=None, max_probe=2, limit=1, host=""):
    """
    片名 -> 条目列表（与 movie_service 的 items 同构）。

    逐个验，不并发：每次命中都要往网盘转存一份（1~3GB），并排试两个纯属浪费。
    命中 limit 条就停；前 max_probe 条都不行就当没有。
    """
    cands = candidates(title, year)
    if not cands:
        return []

    out = []
    for c in cands[:max_probe]:
        if len(out) >= limit:
            break
        try:
            it = resolve(c, title, host)
        except Exception as e:
            print("[quark] 跳过 %s: %s" % (c["sid"], e))
            continue
        print("[quark] %s -> %s | %s | %s" % (title, it["name"],
                                             it["episodes"][0]["name"][:40],
                                             it["episodes"][0]["url"][:70]))
        it.pop("score", None)
        out.append(it)
    return out


def health():
    info = {"login": logged_in(), "saved": len(_state())}
    try:
        info["probe_candidates"] = len(candidates("沙丘2", limit=3))
        info["ok"] = info["probe_candidates"] > 0
    except Exception as e:
        info["ok"] = False
        info["msg"] = str(e)[:120]
    return info


if __name__ == "__main__":
    import sys
    if len(sys.argv) < 2:
        print(json.dumps(health(), ensure_ascii=False))
        raise SystemExit(0)
    cmd = sys.argv[1]
    if cmd == "fid":            # 拿某部已转存影片的播放列表，给命令行排查用
        v, pl = playlist(sys.argv[2])
        print(json.dumps(v, ensure_ascii=False))
        print(pl[:400])
    else:
        print(json.dumps(search(cmd), ensure_ascii=False, indent=2))
