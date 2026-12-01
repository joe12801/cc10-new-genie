#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
百度网盘片源

为什么单独一条
--------------
夸克那条给的是转码 m3u8（2 秒一片），百度给的是**整片 mp4**。整片对播放器更友好：
nPlayer 按 Range 边下边播，能拖、能缓存，不像 HLS 那样一片一断。所以百度这条
不做转码，直接透传 dlink。

但百度有两个坑，都在代码里兜着：
1. 分享失效极快。同一个搜索里三条链接两条是 `share link status is abnormal`，
   只能当死链跳过，继续试下一条。
2. 非会员 dlink 被限速。实测（netdisk UA + Range 1MB）0.19MB/s，拉 4MB 就掉到
   0.07MB/s，8MB 以上直接 403。也就是说**能放，但只够 480p，拖进度条会等**。
   所以 search() 会顺手测一下真实速度，把结果写进条目，让上层决定播还是劝退。

三步
----
1. 转存：交给 bdpan CLI（`bdpan transfer`），它自己处理 shareid/风控，比手写稳
2. 找片：用 cookie 调 /api/list 递归找最大的视频文件
3. 取链：/api/filemetas?dlink=1 拿 d.pcs.baidu.com 的直链，服务端 /bd.mp4 代理

cookie 放 server/baidu_cookie.txt，不要提交进仓库。
"""

import json
import os
import re
import shutil
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

DIR = os.path.dirname(os.path.abspath(__file__))
COOKIE_FILE = os.path.join(DIR, "baidu_cookie.txt")
STATE_FILE = os.path.join(DIR, "bd_saved.json")

UA_WEB = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
          "(KHTML, like Gecko) Chrome/120.0 Safari/537.36")
# 这个 UA 是实测最快的一档（0.13~0.19MB/s）；netdisk 裸串只有 0.04，
# 浏览器 UA 反而 403 —— 百度是按 UA 分下载通道的。
UA_DL = "netdisk;P2SP;2.2.60.26"

BD_RE = re.compile(r"pan\.baidu\.com/s/([0-9A-Za-z_\-]{4,})")
PWD_RES = (re.compile(r"[?&]pwd=([0-9a-zA-Z]{4})"),
           re.compile(r"提取码\s*[:：=]?\s*([0-9a-zA-Z]{4})"),
           re.compile(r"密码\s*[:：=]?\s*([0-9a-zA-Z]{4})"))
VIDEO_EXT = (".mp4", ".mkv", ".ts", ".avi", ".mov", ".m2ts", ".rmvb", ".wmv", ".flv")
SAVE_DIR = "hgc"                      # 相对 /apps/bdpan，转存到这里

_DIRECT = urllib.request.build_opener(urllib.request.ProxyHandler({}))
_lock = threading.Lock()
_tok = {"v": "", "at": 0.0}
_dlink = {}                            # fsid -> (url, 拿到的时刻)
MAX_SAVED = 8


def cookie():
    try:
        return open(COOKIE_FILE, encoding="utf-8").read().strip()
    except Exception:
        return ""


def logged_in():
    c = cookie()
    return "BDUSS=" in c


# ---------------------------------------------------------------- 基础请求

def _jget(url, timeout=20):
    h = {"User-Agent": UA_WEB, "Cookie": cookie(),
         "Referer": "https://pan.baidu.com/disk/main"}
    with _DIRECT.open(urllib.request.Request(url, headers=h), timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8", "replace"))


def bdstoken():
    """30 分钟换一次，够用一整轮点播。"""
    with _lock:
        if _tok["v"] and time.time() - _tok["at"] < 1800:
            return _tok["v"]
    j = _jget("https://pan.baidu.com/api/gettemplatevariable?clienttype=0&app_id=250528"
              "&web=1&fields=" + urllib.parse.quote('["bdstoken"]'))
    if j.get("errno") != 0:
        raise RuntimeError("拿不到 bdstoken（cookie 可能失效）")
    tok = j["result"]["bdstoken"]
    with _lock:
        _tok.update(v=tok, at=time.time())
    return tok


def _list(path):
    j = _jget("https://pan.baidu.com/api/list?order=name&desc=0&showempty=0&web=1"
              "&page=1&num=200&dir=" + urllib.parse.quote(path) + "&bdstoken=" + bdstoken())
    if j.get("errno") == -6:
        with _lock:
            _tok["v"] = ""
        j = _jget("https://pan.baidu.com/api/list?order=name&desc=0&showempty=0&web=1"
                  "&page=1&num=200&dir=" + urllib.parse.quote(path) + "&bdstoken=" + bdstoken())
    if j.get("errno") != 0:
        raise RuntimeError("列目录失败 errno=%s" % j.get("errno"))
    return j.get("list") or []


def dlink(fsid, fresh=False):
    """取直链。有时效（约几分钟到几小时），所以缓存只放 10 分钟。"""
    now = time.time()
    with _lock:
        hit = _dlink.get(str(fsid))
        if hit and not fresh and now - hit[1] < 600:
            return hit[0]
    j = _jget("https://pan.baidu.com/api/filemetas?dlink=1&fsids="
              + urllib.parse.quote("[%s]" % fsid) + "&bdstoken=" + bdstoken())
    if j.get("errno") != 0:
        raise RuntimeError("取直链失败 errno=%s" % j.get("errno"))
    info = (j.get("info") or [{}])[0]
    url = info.get("dlink") or ""
    if not url:
        raise RuntimeError("百度没给直链（可能被和谐）")
    with _lock:
        _dlink[str(fsid)] = (url, now)
    return url


def fetch(url, rng="", timeout=30, cap=32 * 1024 * 1024):
    """
    带 cookie 拉一个地址。百度认双 UA：拿链接用浏览器 UA，下文件必须 netdisk。
    缺了就是 403（实测浏览器 UA 全 403，不是偶发）。
    """
    h = {"User-Agent": UA_DL, "Cookie": cookie(), "Referer": "https://pan.baidu.com/"}
    if rng:
        h["Range"] = rng
    req = urllib.request.Request(url, headers=h)
    with _DIRECT.open(req, timeout=timeout) as r:
        return r.status, dict(r.headers), r.read(cap)


def open_stream(fsid, rng="", timeout=40):
    """
    打开 dlink 的响应流，交给上层一边读一边写（整片可能有 6GB，不能整段读进内存）。

    dlink 过期时会直接 403 —— 这时换一条新的再试一次，不要把 403 抛给播放器，
    否则 nPlayer 只会弹「无法播放」，看不出是链接过期。
    """
    def _open(fresh):
        h = {"User-Agent": UA_DL, "Cookie": cookie(), "Referer": "https://pan.baidu.com/"}
        if rng:
            h["Range"] = rng
        req = urllib.request.Request(dlink(fsid, fresh=fresh), headers=h)
        return _DIRECT.open(req, timeout=timeout)

    try:
        return _open(False)
    except urllib.error.HTTPError as e:
        if e.code not in (403, 400):
            raise
        return _open(True)


def probe(fsid, size=1048576):
    """实测这个号能跑多快（MB/s）。慢的话上层直接劝退，别让用户看幻灯片。"""
    try:
        url = dlink(fsid)
        t = time.time()
        st, hdrs, body = fetch(url, rng="bytes=0-%d" % (size - 1), timeout=25)
        dt = time.time() - t
        if not body:
            return 0.0
        return round(len(body) / 1048576.0 / max(dt, 1e-6), 3)
    except Exception as e:
        print("[baidu] 测速失败: %s" % e)
        return 0.0


# ---------------------------------------------------------------- 转存

def _bdpan():
    p = shutil.which("bdpan")
    if p:
        return p
    for c in (r"C:\Users\Administrator\AppData\Local\bdpan\bdpan.exe",
              os.path.expanduser(r"~\AppData\Local\bdpan\bdpan.exe")):
        if os.path.exists(c):
            return c
    raise RuntimeError("找不到 bdpan CLI（百度网盘 Skill 没装或没登录）")


def _state():
    try:
        return json.load(open(STATE_FILE, encoding="utf-8"))
    except Exception:
        return {}


def _save_state(st):
    try:
        json.dump(st, open(STATE_FILE, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    except Exception:
        pass


def transfer(sid, pwd=""):
    """转存分享，返回落地路径。同一个 sid 只转一次（网盘空间有限）。"""
    st = _state()
    hit = st.get(sid)
    if hit and hit.get("path"):
        try:
            _list(hit["path"])          # 还活着才复用
            return hit["path"]
        except Exception:
            st.pop(sid, None)

    cmd = [_bdpan(), "transfer", "https://pan.baidu.com/s/" + sid,
           "-d", SAVE_DIR, "--json", "--no-check-update"]
    if pwd:
        cmd += ["-p", pwd]
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                           errors="replace", timeout=240,
                           creationflags=(0x08000000 if os.name == "nt" else 0))
    except subprocess.TimeoutExpired:
        raise RuntimeError("转存超时")
    out = (r.stdout or "") + (r.stderr or "")
    a, b = out.find("{"), out.rfind("}")
    if a < 0 or b <= a:
        raise RuntimeError("转存无输出")
    j = json.loads(out[a:b + 1])
    files = j.get("files") or []
    if not files:
        err = str(j.get("error") or "")
        if "13001" in err or "abnormal" in err:
            raise RuntimeError("分享已失效")
        raise RuntimeError(err[:80] or "转存失败")

    path = files[0].get("path") or ""
    if not path:
        raise RuntimeError("转存没返回路径")
    st[sid] = {"path": path, "at": time.time()}
    # 只留最近几部，免得把用户网盘塞满
    if len(st) > MAX_SAVED:
        for k in sorted(st, key=lambda x: st[x].get("at", 0))[:len(st) - MAX_SAVED]:
            st.pop(k, None)
    _save_state(st)
    return path


def _videos(path, depth=0):
    """递归找视频。分享里的片子常包一层「沙丘1-2」这种合集目录。"""
    out = []
    for f in _list(path):
        name = f.get("server_filename") or ""
        if f.get("isdir"):
            if depth < 2:
                out.extend(_videos(f["path"], depth + 1))
            continue
        if name.lower().endswith(VIDEO_EXT):
            out.append(f)
    return out


def _pick(files):
    """
    一部片常有 4K/1080p/国语/英语几个版本。

    这里**不能挑体积最大**的：非会员实际只有 0.17MB/s，6.6GB 的 4K 要下十一个
    小时，等于放不动。先挑 1080p（再取其中最小的），没有 1080p 才退到最小文件。
    """
    def size(f):
        return f.get("size") or 0

    real = [f for f in files if size(f) > 200 * 1024 * 1024] or files
    hd = [f for f in real if "1080" in (f.get("server_filename") or "")]
    return sorted(hd or real, key=size)[0]


# ---------------------------------------------------------------- 候选

def _records(payload):
    out = []
    for it in (payload.get("list") or []):
        body = it.get("answer") or it.get("copyText") or ""
        body = str(body).replace("↵", "\n").replace("<br>", "\n")
        out.append({"title": re.sub(r"\s+", " ", str(it.get("question") or "")).strip(),
                    "body": re.sub(r"\s+", " ", body).strip()})
    return out


def candidates(title, limit=6):
    """复用 lovebits 那三个聚合接口，只挑里面的百度链接。"""
    import quark_source as q
    got, seen = [], set()
    for ep in q.ENDPOINTS:
        try:
            raw = q._post("%s/v/api/%s" % (q.SITE, ep), {"name": title, "token": q.TOKEN})
            recs = _records(json.loads(raw))
        except Exception as e:
            print("[baidu] %s 失败: %s" % (ep, e))
            continue
        for rec in recs:
            blob = rec["title"] + "\n" + rec["body"]
            for m in BD_RE.finditer(blob):
                sid = m.group(1)
                if sid in seen:
                    continue
                seen.add(sid)
                # 提取码只在本链接附近找，别抓到下一个网盘的
                slot = blob[max(0, m.start() - 30):m.end() + 100]
                pwd = ""
                for p in PWD_RES:
                    mm = p.search(slot)
                    if mm:
                        pwd = mm.group(1)
                        break
                got.append({"sid": sid, "pwd": pwd, "blob": blob})
    return got[:limit]


def _rank(item, title):
    blob = item["blob"].lower()
    flat = re.sub(r"[\s《》]", "", blob)
    core = re.sub(r"[《》\s]", "", title or "").lower()
    s = 0
    if core and core in flat:
        s += 50
    elif len(core) >= 2 and core[:2] in flat:
        # 合集常写成「沙丘1-2」，完整片名对不上，取前两个字兜一层
        s += 30
    if "1080" in blob:
        s += 8
    if "4k" in blob or "2160" in blob:
        s += 2
    for k in ("预告", "花絮", "解说"):
        if k in blob:
            s -= 30
    return s


def _pretty(n):
    return "%.1fGB" % (n / 1073741824.0) if n >= 1073741824 else "%.0fMB" % (n / 1048576.0)


# ---------------------------------------------------------------- 对外

def search(title, year=None, limit=1, max_probe=4, host=""):
    """片名 -> 可播条目（与 /search 同构）。url 是本机 /bd.mp4 代理。"""
    if not logged_in():
        raise RuntimeError("没有百度 cookie")
    cands = candidates(title)
    for c in cands:
        c["score"] = _rank(c, title)
    cands.sort(key=lambda x: -x["score"])
    cands = [c for c in cands if c["score"] >= 20]

    out = []
    for c in cands[:max_probe]:
        if len(out) >= limit:
            break
        try:
            path = transfer(c["sid"], c["pwd"])
            files = _videos(path)
            if not files:
                raise RuntimeError("转存目录里没有视频")
            f = _pick(files)
            fsid = f["fs_id"]
            url = dlink(fsid)                       # 先验一次，死了趁早换
            size = f.get("size") or 0
            ep_name = re.sub(r"^.*/", "", f.get("server_filename") or "正片")
            label = " ".join([_pretty(size), ep_name]) if size else ep_name
            item = {
                "name": title,
                "year": "",
                "pic": "",
                "source": "百度",
                "line": "baidu",
                "episodes": [{"name": label,
                              "url": (host.rstrip("/") + "/bd.mp4?fid=" + str(fsid)) if host else url}],
                "score": c["score"],
                "h": 1080 if "1080" in ep_name else 0,
                "size": size,
                "mbps": probe(fsid),                # 让上层能判断「放得动吗」
            }
            print("[baidu] %s -> %s | %s | %.2fMB/s" % (title, path, ep_name[:40], item["mbps"]))
            out.append(item)
        except Exception as e:
            print("[baidu] 跳过 %s: %s" % (c["sid"][:12], e))
            continue
    return out


def health():
    info = {"login": logged_in(), "saved": len(_state()), "ok": False}
    try:
        info["bdstoken"] = bool(bdstoken())
        info["candidates"] = len(candidates("沙丘2"))
        info["ok"] = info["bdstoken"] and info["candidates"] > 0
    except Exception as e:
        info["msg"] = str(e)[:120]
    return info


if __name__ == "__main__":
    import sys
    if len(sys.argv) < 2:
        print(json.dumps(health(), ensure_ascii=False, indent=1))
    else:
        print(json.dumps(search(sys.argv[1], host="http://127.0.0.1:8897"),
                         ensure_ascii=False, indent=1))
