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
# 转存落地目录：按日期分层，根目录下 /2026/12/02。
#
# 以前固定放在 /apps/bdpan/hgc —— 那个目录在电视端 App 的「全部文件」里
# 根本看不见（App 只列根目录），所以只能走 /bd.mp4 代理，被非会员限速卡着。
# 换成根目录下的日期目录之后，App 里点开「2026 → 12 → 02」就是今天转的片。
def save_dir():
    t = time.localtime()
    return "/%04d/%02d/%02d" % (t.tm_year, t.tm_mon, t.tm_mday)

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


def probe(fsid, size=2 * 1024 * 1024):
    """
    实测这个号能跑多快（MB/s）。慢的话上层直接劝退，别让用户看幻灯片。

    必须**一次请求连续读 2MB**。百度对每个 Range 请求的开头都先给一阵快的，
    分段测会严重虚高：同一集实测「单请求读 1MB」0.17MB/s，紧接着第二段
    0.04MB/s；换成两个独立 Range 请求，两段又都能测回 0.38。只有同一个请求
    一路读下去，才是播放器真实遇到的曲线。
    """
    try:
        url = dlink(fsid)
        t = time.time()
        st, hdrs, body = fetch(url, rng="bytes=0-%d" % (size - 1), timeout=45)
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


def _jpost(url, data, timeout=25):
    body = urllib.parse.urlencode(data).encode()
    h = {"User-Agent": UA_WEB, "Cookie": cookie(),
         "Referer": "https://pan.baidu.com/disk/main",
         "Content-Type": "application/x-www-form-urlencoded"}
    with _DIRECT.open(urllib.request.Request(url, data=body, headers=h), timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8", "replace"))


def _mkdir(path):
    """
    逐层建目录。/2026/12/02 这种三级路径，百度要求一级一级建。

    每层**先看有没有**再建：对已存在的名字再调一次 create，百度不报错，而是
    自动改名建出一个 `12_20261202_233834` 这种空壳目录 —— 一圈下来网盘里全是
    垃圾，电视 App 里按前缀匹配还会先点到空壳上去。
    """
    tok = bdstoken()
    cur = ""
    for seg in [p for p in (path or "").split("/") if p]:
        parent, cur = cur or "/", cur + "/" + seg
        try:
            names = {f.get("server_filename") for f in _list(parent)}
        except Exception:
            names = set()
        if seg in names:
            continue
        j = _jpost("https://pan.baidu.com/api/create?a=commit&channel=chunlei&web=1"
                   "&app_id=250528&clienttype=0&bdstoken=" + tok,
                   {"path": cur, "isdir": "1", "block_list": "[]", "bdstoken": tok})
        code = j.get("errno")
        if code not in (0, -8):
            raise RuntimeError("建目录 %s 失败 errno=%s" % (cur, code))
    return cur


def _dir_of(path):
    """文件路径 -> 所在目录。电视端 App 要一层层点进去，得知道终点在哪。"""
    return (path or "").rsplit("/", 1)[0] or "/"


def _text(url, data=None, ck="", timeout=40):
    """发一个请求，返回原文。data 不为空就是 POST。"""
    h = {"User-Agent": UA_WEB, "Cookie": ck or cookie(),
         "Referer": "https://pan.baidu.com/disk/main"}
    body = None
    if data is not None:
        body = urllib.parse.urlencode(data).encode()
        h["Content-Type"] = "application/x-www-form-urlencoded"
    with _DIRECT.open(urllib.request.Request(url, data=body, headers=h), timeout=timeout) as r:
        return r.read().decode("utf-8", "replace")


def _share_ctx(sid, pwd=""):
    """
    解析分享 -> (shareid, 分享者 uk, 带提取码的 cookie)。

    有提取码时得先 /share/verify 换 randsk 塞进 cookie，否则 /share/list 一律回
    -9（看着像「分享已失效」，其实只是没带码）。randsk 本身已经 URL 编码过，
    再 quote 一次变成 %253D，百度就不认了 —— 这个坑踩过。
    """
    ck = cookie()
    if pwd:
        surl = sid[1:] if sid.startswith("1") else sid
        j = json.loads(_text(
            "https://pan.baidu.com/share/verify?surl=%s&t=%d&channel=chunlei"
            "&web=1&app_id=250528&clienttype=0" % (surl, int(time.time() * 1000)),
            {"pwd": pwd}, ck))
        if j.get("errno") != 0:
            raise RuntimeError("提取码不对 errno=%s" % j.get("errno"))
        rk = j.get("randsk") or ""
        if rk:
            ck += "; BDCLND=" + rk
    html = _text("https://pan.baidu.com/s/" + sid, None, ck)
    mu = re.search(r'"share_uk":"(\d+)"', html)
    ms = re.search(r'"shareid":(\d+)', html)
    if not (mu and ms):
        raise RuntimeError("分享页解析失败（多半已失效）")
    return ms.group(1), mu.group(1), ck


def _share_list(shareid, uk, ck, d="/", root=False):
    url = ("https://pan.baidu.com/share/list?uk=%s&shareid=%s&order=name&desc=0"
           "&showempty=0&web=1&page=1&num=100&dir=%s"
           % (uk, shareid, urllib.parse.quote(d)))
    if root:
        # 分享根目录必须带 root=1，否则永远 errno=2（参数错误）
        url += "&root=1"
    j = json.loads(_text(url, None, ck))
    if j.get("errno") != 0:
        raise RuntimeError("列分享失败 errno=%s" % j.get("errno"))
    return j.get("list") or []


def _share_transfer(shareid, uk, fsids, dest, ck):
    """
    转存到 dest，返回落地路径列表。

    必须带 async=1：同步模式下转存一个几十集的合集要几十秒，服务端直接回
    errno=4「请求超时」，看着像失败，其实未必转了 —— 异步版立刻返回 to 列表。
    """
    j = json.loads(_text(
        "https://pan.baidu.com/share/transfer?shareid=%s&from=%s&bdstoken=%s"
        "&channel=chunlei&web=1&app_id=250528&clienttype=0&async=1"
        % (shareid, uk, bdstoken()),
        {"fsidlist": json.dumps(fsids), "path": dest}, ck, timeout=90))
    code = j.get("errno")
    if code == 12:
        raise RuntimeError("转存要过验证码（风控）")
    if code != 0:
        msg = j.get("show_msg") or ""
        # 之前已经转过（比如同一天重播同一部）：不用报错，按已存在处理
        if code == 4 and "已转存" in msg:
            return []
        raise RuntimeError("转存失败 errno=%s %s" % (code, msg))
    return [x.get("to") for x in (j.get("extra", {}).get("list") or []) if x.get("to")]


def _share_videos(shareid, uk, ck, depth=2):
    """分享里的视频文件（递归两层，「沙丘1-2/沙丘2.mkv」这种包一层目录很常见）。"""
    out = []

    def walk(d, lvl):
        for f in _share_list(shareid, uk, ck, d, root=(lvl == 0)):
            if f.get("isdir"):
                if lvl < depth:
                    walk(f.get("path") or d, lvl + 1)
                continue
            if (f.get("server_filename") or "").lower().endswith(VIDEO_EXT):
                out.append(f)

    walk("/", 0)
    return out


def _remove(paths):
    """删网盘里的文件/目录（进回收站）。清理误转存用。"""
    tok = bdstoken()
    j = _jpost("https://pan.baidu.com/api/filemanager?opera=delete&async=1&onnest=fail"
               "&channel=chunlei&web=1&app_id=250528&clienttype=0&bdstoken=" + tok,
               {"filelist": json.dumps(list(paths)), "bdstoken": tok})
    return j.get("errno") == 0


_BAD_NAME = re.compile(r'[\\/:*?"<>|]')


def _safe(name, limit=28):
    """片名当目录名：去掉路径非法字符，太长截断（电视上也是截断显示的）。"""
    s = _BAD_NAME.sub(" ", (name or "").strip())
    s = re.sub(r"\s+", " ", s).strip() or "未命名"
    return s[:limit]


def _nice_name(title, ep_name, ep, series=False):
    """
    把 `89.[].mp4` 这种没头没脑的名字换成看得懂的名字。

    电影只写片名（沙丘2.mp4），剧集才带集号（三国演义 第03集.mp4）——
    判断依据是分享里有没有多个带集号的文件，不是文件名里恰好有个数字
    （「沙丘2」的 2 是续集编号，不是第 2 集）。
    """
    ext = ""
    m = re.search(r"(\.[a-zA-Z0-9]{2,5})$", ep_name or "")
    if m:
        ext = m.group(1).lower()
    bad = not re.search(r"[\u4e00-\u9fa5]", ep_name or "") or not ep_name
    if not bad:
        return ep_name
    if not series:
        return "%s%s" % (title, ext or ".mp4")
    n = _ep_no(ep_name or "") or ep
    return "%s 第%s集%s" % (title, ("%02d" % n) if n else "", ext or ".mp4")


def _sweep_junk(dest, base):
    """
    百度偶尔会在同名目录旁边再建一个 `剧名_20261202_234056` 的空目录。
    留着会害死人：App 里按前缀匹配会先点到那个空目录，进去一片空白
    （「该文件夹内没有TV支持格式文件」）。每次转完顺手删掉。
    """
    if not base:
        return
    try:
        pat = re.compile(re.escape(base) + r"_\d{8}_\d{6}$")
        junk = [f["path"] for f in _list(dest)
                if f.get("isdir") and pat.match(f.get("server_filename") or "")]
        if junk:
            _remove(junk)
            print("[baidu] 清掉空壳目录 %d 个" % len(junk))
    except Exception:
        pass


def ensure(sid, pwd="", ep=0, title="", series=None):
    """
    把分享里**某一集**转存到 /年/月/日/，返回那个文件的信息。

    几个关键决定：

    1. 剧集整套转存（用户 2026-12-03：「电视剧要保存整个文件夹，而不是一集」）：
       先转当前要看的这一集让它马上能播，剩下的集数在后台一起转进同一个目录，
       「下一集」就不用再等转存。只转 `_pick` 同一个候选池（有 1080 就只转 1080，
       不把 4K 也搬一份）。
    2. 落 /2026/12/02/沙丘2.mp4：**视频必须直接躺在日期目录里，不能套片名
       子目录**。这个 App 只显示「直接含视频文件」的目录：04 层是
       2026/12/02/片名/xxx.mp4 时，2026/12 被判成空目录，连 02 都不显示，
       表现就是「根目录空了、找不到文件」。平铺一层后 2026 -> 12 -> 02
       每一层都直接有视频，才引得下去。
       名字靠 `_nice_name` 带上片名/集号，所以平铺也不会认不出来。
    3. 名字没意义就改名成「剧名 第NN集」——分享里的文件名常常是 89.[].mp4，
       既不知道是哪部剧，也不像集号（那是第 89 个文件，不是第 89 集）。
    4. 走网页版 /share/transfer，不用 bdpan CLI：CLI 被授权死在 /apps/bdpan
       里，写不了根目录的 /2026/12/02。
    """
    shareid, uk, ck = _share_ctx(sid, pwd)
    files = _share_videos(shareid, uk, ck)
    if not files:
        raise RuntimeError("分享里没有视频")
    by_llm = series is not None
    if series is None:
        series = _is_series(files)
    f = _pick(files, ep)
    name = f.get("server_filename") or ""
    base = _safe(title or _dir_of(name))
    dest = save_dir()                          # 平铺：App 只认直接含视频的目录
    print("[baidu] %s：%d 个视频，按%s处理（%s），选 %s"
          % (title or base, len(files), "剧集" if series else "电影",
             "大模型" if by_llm else "按文件猜", name[:48]))
    _mkdir(dest)
    _sweep_junk(_dir_of(dest), base)
    if series:
        return _ensure_series(shareid, uk, ck, files, ep, title or base, dest)
    return _ensure_movie(shareid, uk, ck, f, name, ep, title, dest)


def _ensure_movie(shareid, uk, ck, f, name, ep, title, dest):
    """电影：只转这一个文件，名字认不出来就改成片名。"""
    want = _nice_name(title, name, ep, series=False)
    out = None
    for x in _list(dest):                      # 之前转过就直接用，省一次转存
        if not x.get("isdir") and (x.get("server_filename") or "") in (name, want):
            out = x
            break

    if out is None:
        to = _share_transfer(shareid, uk, [f["fs_id"]], dest, ck)
        if to:
            out = dict(f)
            out["path"] = to[0]
            print("[baidu] 转存 %s -> %s" % (name[:38], out["path"]))
        else:
            # 接口说「文件已转存」但没给路径：目录里按名字前缀找最新的那个
            cand = [x for x in _list(dest) if not x.get("isdir")
                    and (x.get("server_filename") or "").startswith(name[:10])]
            if not cand:
                raise RuntimeError("转存没落下文件")
            out = sorted(cand, key=lambda x: -(x.get("mtime") or 0))[0]
            print("[baidu] 已在网盘：%s" % out.get("path"))

    # 名字认不出来就改掉，App 列表里才好找
    if want and want != (out.get("server_filename") or "") and out.get("fs_id"):
        _rename(out["fs_id"], out["path"], want)
        out["path"] = _dir_of(out["path"]) + "/" + want
        out["server_filename"] = want
        print("[baidu] 改名 -> %s" % want)
    return out


def _ep_name(title, no, ext):
    """剧集统一命名：剧名 第NN集.ext。列表按文件名排序后，第 N 集就排在第 N 个。"""
    return "%s 第%02d集%s" % (title, no, ext or ".mp4")


def _ensure_series(shareid, uk, ck, files, ep, title, dest):
    """
    剧集：整套转存进同一个日期目录，全部改名成「剧名 第NN集」，换集不再转存。

    用户 2026-12-03：「电视剧要保存整个文件夹，而不是一集」。做法：
    1. 一次把候选池里所有集转进来（async，服务端复制，几十秒内陆续落地）；
    2. 只等当前要看的这一集落地（最多 90 秒），马上改名交给 App 去点；
    3. 其余的集数在后台陆续落地，落地一个改一个名（_rename_rest）。
    为什么要统一改名：App 列表默认按时间排序，整套落地顺序是乱的（实测
    09、81、03、84…），第 N 集根本不知道在第几屏；全部改成「剧名 第NN集」
    再按文件名排序，位置就是可预测的（baidu_app.play 按位置翻页）。
    """
    pool, _n = _pool(files)
    f = _pick(files, ep)
    name = f.get("server_filename") or ""
    no = _ep_no(name) or (ep if ep > 0 else 1)
    ext = os.path.splitext(name)[1].lower()
    want = _ep_name(title, no, ext)
    listing = _list(dest)
    out = None
    for x in listing:
        if not x.get("isdir") and (x.get("server_filename") or "") == want:
            out = x
            break

    if out is None:
        have = {(x.get("server_filename") or "") for x in listing}
        rest = [g for g in pool if (g.get("server_filename") or "") not in have]
        if rest:
            gb = sum(g.get("size") or 0 for g in rest) / 1e9
            print("[baidu] 剧集整套转存：%d 个文件 %.1fGB" % (len(rest), gb))
            _share_transfer(shareid, uk, [g["fs_id"] for g in rest], dest, ck)
        # 异步转存：等当前这集落地（按原名找）
        deadline = time.time() + 90
        while time.time() < deadline:
            cand = [x for x in _list(dest) if not x.get("isdir")
                    and (x.get("server_filename") or "") == name]
            if cand:
                out = cand[0]
                break
            time.sleep(4)
        if out is None:
            raise RuntimeError("转存没落下文件 %s" % name)
        if _rename(out["fs_id"], out["path"], want):
            out["path"] = dest + "/" + want
            out["server_filename"] = want
            print("[baidu] 改名 %s -> %s" % (name, want))

    _rename_rest(pool, dest, title, out.get("fs_id"))
    return out


def _rename_rest(pool, dest, title, skip_id):
    """后台：整套里其余集数每落地一个就改成「剧名 第NN集」。失败只记日志。"""
    def run():
        try:
            pending = {(g.get("server_filename") or ""): g for g in pool
                       if g.get("fs_id") != skip_id}
            deadline = time.time() + 600
            done = 0
            while pending and time.time() < deadline:
                for x in _list(dest):
                    nm = x.get("server_filename") or ""
                    if x.get("isdir") or nm not in pending:
                        continue
                    pending.pop(nm)
                    n = _ep_no(nm)
                    if n <= 0:
                        continue
                    new = _ep_name(title, n, os.path.splitext(nm)[1].lower())
                    if _rename(x["fs_id"], x["path"], new):
                        done += 1
                if pending:
                    time.sleep(8)
            print("[baidu] 整套改名完成 %d 个，未落地 %d 个" % (done, len(pending)))
        except Exception as e:
            print("[baidu] 整套改名中断（不影响已改的）: %s" % e)

    threading.Thread(target=run, daemon=True).start()


def _rename(fsid, path, newname):
    tok = bdstoken()
    j = _jpost("https://pan.baidu.com/api/filemanager?opera=rename&async=1&channel=chunlei"
               "&web=1&app_id=250528&clienttype=0&bdstoken=" + tok,
               {"filelist": json.dumps([{"id": fsid, "path": path, "newname": newname}]),
                "bdstoken": tok})
    return j.get("errno") == 0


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


_BAD_NUM = {"1080", "720", "2160", "480", "360", "540", "264", "265", "hdr", "4k"}


def _ep_no(name):
    """从文件名里抠集号，抠不出来返回 0。

    网盘里剧集命名花样太多：
      三国演义.E20.[1080p].mp4 / 三国演义 第20集.mp4 / 03.mp4 / S01E03.mkv
    只认这几种形态，别把 1080/264 这类规格数字当成集号。
    """
    s = name or ""
    m = re.search(r"第\s*0*(\d{1,3})\s*[集话話期回]", s)
    if m:
        return int(m.group(1))
    m = re.search(r"[Ss]\d{1,2}\s*[Ee]\s*0*(\d{1,3})(?![0-9])", s)
    if m:
        return int(m.group(1))
    m = re.search(r"\b[Ee][Pp]?\.?\s*0*(\d{1,3})(?![0-9])", s)
    if m:
        return int(m.group(1))
    # 纯数字：01.mp4 / 三国演义.01.mp4 / [12].mp4
    for m in re.finditer(r"(?:^|[\s._\-\[\(（])(\d{1,4})(?=[\s._\-\)\]）】]|$)", s):
        n = m.group(1)
        if n in _BAD_NUM:
            continue
        v = int(n)
        if 1 <= v <= 300:
            return v
    return 0


def _pool(files):
    """
    先按体积/清晰度筛一遍，返回 (候选池, [(集号, 文件)])。

    挑文件（`_pick`）和判断「电影还是剧集」（`ensure`）必须用同一个池子，
    否则会出现「按剧集改了名、却按电影挑了片」这种自相矛盾的结果。
    """
    real = [f for f in files if (f.get("size") or 0) > 200 * 1024 * 1024] or files
    hd = [f for f in real if "1080" in (f.get("server_filename") or "")]
    pool = hd or real
    numbered = [(_ep_no(f.get("server_filename") or ""), f) for f in pool]
    numbered = [(n, f) for n, f in numbered if n > 0]
    return pool, numbered


def _is_series(files):
    """
    电影还是剧集？看分享里有多少个**带集号**的文件。

    不能看标题：片名叫「沙丘2」，那个 2 是续集编号，不是第 2 集；
    也不能看单个文件名里有没有数字。一套剧至少两集带集号，一部电影顶多一个。
    """
    return len(_pool(files)[1]) >= 2


def _pick(files, ep=0):
    """
    一部片常有 4K/1080p/国语/英语几个版本。

    这里**不能挑体积最大**的：非会员实际只有 0.17MB/s，6.6GB 的 4K 要下十一个
    小时，等于放不动。先挑 1080p（再取其中最小的），没有 1080p 才退到最小文件。

    但剧集要另说：一套剧几十集，「最小的 1080p」会随机落到中间某一集 ——
    实测说「百度网盘的三国演义」播的是 E20。所以文件名带集号时按集号挑，
    ep=0 表示从第 1 集开始。
    """
    def size(f):
        return f.get("size") or 0

    pool, numbered = _pool(files)
    # 只有一个带数字的文件多半是电影（「沙丘2」），不是剧集，走原来的逻辑
    if len(numbered) >= 2:
        numbered.sort(key=lambda x: (x[0], size(x[1])))
        if ep <= 0:
            return numbered[0][1]
        exact = [f for n, f in numbered if n == ep]
        if exact:
            return sorted(exact, key=size)[0]
        # 缺集（命名不全/分享只传了一半）：取最近的一集，别回「没找到」
        return sorted(numbered, key=lambda x: (abs(x[0] - ep), x[0]))[0][1]
    return sorted(pool, key=size)[0]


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

# ---------------------------------------------------------------- 对外

# 片名 -> 转存成功过的分享（sid, pwd）。「下一集」再进来时先试它，省掉
# candidates() 那一串分享站的搜索（实测 5~15 秒，还会因为测速站点 403 拖时间）。
_SID_CACHE = {}
_EP_FILE = re.compile(r"^\s*第\s*0*(\d{1,3})\s*[集话]")   # 「剧名 第NN集」剧名后有空格


def _recent_dirs(days=7):
    """
    最近几天的日期目录（新 -> 旧），当天排第一。

    只查当天的话，隔天再点同一部剧会整套重转一遍（三国演义 95 集 = 156GB）。
    目录形状是 /2026/12/03，同一个月里的兄弟目录按日号倒序取前几个；跨月的
    那几天查不到就当没有，退回正常流程（最多多转一部）。
    """
    out = [save_dir()]
    try:
        mom = _dir_of(save_dir())
        me = save_dir().rstrip("/").rsplit("/", 1)[-1]
        sib = sorted((f["path"].rstrip("/") for f in _list(mom) if f.get("isdir")),
                     key=lambda p: p.rsplit("/", 1)[-1], reverse=True)
        for p in sib:
            if p.rsplit("/", 1)[-1] <= me and p != save_dir().rstrip("/"):
                out.append(p)
            if len(out) >= days:
                break
    except Exception:
        pass
    return out


# 日期目录保留天数：整套转存一部剧就是 100GB+，只增不减盘迟早塞满。
# 环境变量 BDAPP_KEEP_DAYS 改；0 = 不清理。
KEEP_DAYS = int(os.environ.get("BDAPP_KEEP_DAYS", "7") or 7)
_DATE_DIR = re.compile(r"^/(\d{4})/(\d{2})/(\d{2})$")


def old_date_dirs(keep_days=None):
    """
    超过 keep_days 天的 /年/月/日 目录（新 -> 旧）。

    只认严格形状的日期目录（四位年 / 两位月 / 两位日，且日期能解析），
    根目录下别的东西一律不碰。当天目录、未来的目录（时钟漂移）都不算。
    """
    keep = KEEP_DAYS if keep_days is None else int(keep_days)
    today = time.mktime(time.strptime(time.strftime("%Y-%m-%d"), "%Y-%m-%d"))
    out = []
    try:
        for y in _list("/"):
            if not y.get("isdir") or not re.match(r"^\d{4}$", y.get("server_filename") or ""):
                continue
            for m in _list(y["path"]):
                if not m.get("isdir") or not re.match(r"^\d{2}$", m.get("server_filename") or ""):
                    continue
                for d in _list(m["path"]):
                    p = d.get("path") or ""
                    if not d.get("isdir") or not _DATE_DIR.match(p):
                        continue
                    try:
                        t = time.strptime(p[1:], "%Y/%m/%d")
                    except ValueError:
                        continue
                    age = int((today - time.mktime(t)) // 86400)
                    if age > keep:
                        out.append({"path": p, "age": age})
    except Exception as e:
        print("[baidu] 清理：列日期目录失败: %s" % e)
    out.sort(key=lambda x: -x["age"])
    return out


_EMPTY_SHELL = re.compile(r"^\d{4}_\d{8}_\d{6}$")


def _empty_shells():
    """
    根目录下转存时顺手建出来的空壳目录（名字 = 年份_时间戳，如 2026_20261203_043127）。
    必须同时满足「名字对得上」和「里面是空的」才删，宁可漏不可错。
    """
    out = []
    try:
        for x in _list("/"):
            if not x.get("isdir") or not _EMPTY_SHELL.match(x.get("server_filename") or ""):
                continue
            if not _list(x["path"]):
                out.append(x["path"])
    except Exception as e:
        print("[baidu] 清理：查空壳目录失败: %s" % e)
    return out


def cleanup_old(keep_days=None, dry=False):
    """
    把过期日期目录删掉（进百度回收站，10 天后自动清空）。

    dry=True 只算不删，给 /bdapp/clean 看一眼会删什么。
    """
    dirs = old_date_dirs(keep_days)
    shells = _empty_shells()
    r = {"keep_days": KEEP_DAYS if keep_days is None else int(keep_days),
         "dirs": [d["path"] for d in dirs], "ages": [d["age"] for d in dirs],
         "shells": shells,
         "dry": bool(dry), "ok": True, "deleted": 0}
    targets = r["dirs"] + shells
    if targets and not dry:
        try:
            r["ok"] = bool(_remove(targets))
            r["deleted"] = len(targets) if r["ok"] else 0
        except Exception as e:
            r["ok"] = False
            r["msg"] = str(e)
    print("[baidu] 清理：保留 %d 天，过期目录 %d 个，空壳 %d 个%s%s"
          % (r["keep_days"], len(dirs), len(shells), "（预览）" if dry else "",
             ("，已删 %d 个" % r["deleted"]) if r["deleted"] else ""))
    return r


def _local_hit(title, ep, series):
    """
    最近几天的目录里已经有这部片/这一集，就直接返回它，不再碰分享链接。

    剧集：整套转存之后每一集都在网盘里了，换集根本不需要再搜分享、再列分享、
    再转存。文件名统一是「剧名 第NN集」，ep=0 取集号最小的那个。
    电影：只认文件名（去扩展名）正好等于片名的，避免「沙丘」误匹配「沙丘2」。
    找不到返回 None，交给正常流程。
    """
    if not title:
        return None
    base = _safe(title)
    try:
        for d in _recent_dirs():
            have = []
            for x in _list(d):
                n = x.get("server_filename") or ""
                if x.get("isdir"):
                    continue
                if series:
                    if not n.startswith(base):
                        continue
                    m = _EP_FILE.search(n[len(base):])
                    if m:
                        have.append((int(m.group(1)), x))
                elif n.rsplit(".", 1)[0] == title:
                    return x
            if series and have:
                have.sort(key=lambda t: t[0])
                want = ep if ep > 0 else have[0][0]
                for no, x in have:
                    if no == want:
                        return x
    except Exception as e:
        print("[baidu] 本地预检失败（忽略）: %s" % e)
    return None


def search(title, year=None, limit=1, max_probe=4, host="", ep=0, series=None, lean=False):
    """片名 -> 可播条目（与 /search 同构）。url 是本机 /bd.mp4 代理。

    ep：剧集要第几集（0 = 从第 1 集开始，见 _pick）。
    series：True/False 由助手端大模型判断；None = 按分享里的文件猜（见 ensure）。
    lean：给百度网盘 App 播放用（/bdapp/play）。App 自己走 SVIP 满速，用不上
    直链和测速 —— 这两步以前每次都跑（取直链 + 连续读 2MB 测速），纯浪费，
    测速站点现在还 403。lean 下跳过，url 留空、mbps 记 0。
    """
    if not logged_in():
        raise RuntimeError("没有百度 cookie")
    key = (title or "").strip().lower()
    if key:
        hit = _local_hit(title, ep, series)
        if hit is not None:
            ep_name = re.sub(r"^.*/", "", hit.get("server_filename") or "正片")
            print("[baidu] 网盘里已有，直接播：%s" % hit.get("path"))
            return [{
                "name": title, "year": "", "pic": "", "source": "百度", "line": "baidu",
                "episodes": [{"name": ep_name, "no": _ep_no(ep_name),
                              "path": hit.get("path") or "", "dir": _dir_of(hit.get("path")),
                              "url": ""}],
                "score": 100, "h": 1080 if "1080" in ep_name else 0,
                "size": hit.get("size") or 0, "mbps": 0}]

    if key and key in _SID_CACHE:
        # 上次转存成功过的分享先试；它挂了再去搜新的
        c0 = dict(_SID_CACHE[key])
        c0["score"] = 999
        cands = [c0]
    else:
        cands = []
    fetched = False
    probed = 0
    out = []
    while len(out) < limit and probed < max_probe:
        if not cands and not fetched:
            fetched = True
            got = candidates(title)
            for c in got:
                c["score"] = _rank(c, title)
            got.sort(key=lambda x: -x["score"])
            cands.extend([c for c in got if c["score"] >= 20])
        if not cands:
            break
        c = cands.pop(0)
        probed += 1
        try:
            f = ensure(c["sid"], c["pwd"], ep, title, series=series)
            fsid = f["fs_id"]
            if lean:
                url, mbps = "", 0.0
            else:
                try:
                    url = dlink(fsid)               # 直链只是给 /bd.mp4 兜底用
                except Exception as e:
                    print("[baidu] 取直链失败（不影响 App 播放）: %s" % e)
                    url = ""
                mbps = probe(fsid)                  # 让上层能判断「放得动吗」
            if key:
                _SID_CACHE[key] = {"sid": c["sid"], "pwd": c.get("pwd") or ""}
            size = f.get("size") or 0
            ep_name = re.sub(r"^.*/", "", f.get("server_filename") or "正片")
            label = " ".join([_pretty(size), ep_name]) if size else ep_name
            item = {
                "name": title,
                "year": "",
                "pic": "",
                "source": "百度",
                "line": "baidu",
                # no：这一集真正的集号（电影/认不出来 = 0）。助手端的「下一集 / 上一集」
                # 靠它加减，不能拿请求时的 ep 来算 —— ep=0 表示「第一集」，加 1 还是第一集
                "episodes": [{"name": label,
                              "no": _ep_no(ep_name),
                              "path": f.get("path") or "",
                              "dir": _dir_of(f.get("path")),
                              "url": (host.rstrip("/") + "/bd.mp4?fid=" + str(fsid)) if host else url}],
                "score": c["score"],
                "h": 1080 if "1080" in ep_name else 0,
                "size": size,
                "mbps": mbps,
            }
            print("[baidu] %s -> %s | %s | %.2fMB/s" % (title, f.get("path"), ep_name[:40], item["mbps"]))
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
