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
VIDEO_EXT = (".mp4", ".mkv", ".ts", ".avi", ".mov", ".m2ts", ".rm", ".rmvb", ".wmv", ".flv")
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
            # 帖子里的提取码常是隔壁迅雷链接的（百度链接本身没码）。验证不过就当没码
            # 接着往下走，分享真要码的话下面列目录时会再报 -9。
            print("[baidu] 提取码 %s 验证失败 errno=%s，改按无码分享试" % (pwd, j.get("errno")))
            pwd = ""
        else:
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


def _share_transfer(shareid, uk, fsids, dest, ck, ret_task=False):
    """
    转存到 dest，返回落地路径列表（ret_task=True 时返回 (路径列表, 任务 id)）。

    必须带 async=1：同步模式下转存一个几十集的合集要几十秒，服务端直接回
    errno=4「请求超时」，看着像失败，其实未必转了 —— 异步版立刻返回 to 列表。
    fsids 里放目录的 fs_id 就是整个目录转存（落地为 dest/<目录名>）。
    """
    body = {"fsidlist": json.dumps(fsids), "path": dest}
    # errno=4「请求超时，请稍后再试」多半是百度临时限流（实测 2026-12-03：同一目录
    # 一分钟内连着转两次都报 4，隔一分钟再转 2 秒就成了），隔几秒重试，别把候选跳掉
    for attempt in range(3):
        url = ("https://pan.baidu.com/share/transfer?shareid=%s&from=%s&bdstoken=%s"
               "&channel=chunlei&web=1&app_id=250528&clienttype=0&async=1" % (shareid, uk, bdstoken()))
        j = json.loads(_text(url, body, ck, timeout=90))
        if j.get("errno") != 4 or "已转存" in (j.get("show_msg") or ""):
            break
        print("[baidu] 转存 errno=4 限流，%d 秒后重试" % (8 * (attempt + 1)))
        time.sleep(8 * (attempt + 1))
    code = j.get("errno")
    if code == 12:
        raise RuntimeError("转存要过验证码（风控）")
    task = 0
    try:
        task = int((j.get("info") or [{}])[0].get("taskid") or 0)
    except Exception:
        task = 0
    if code != 0:
        msg = j.get("show_msg") or ""
        # 之前已经转过（比如同一天重播同一部）：不用报错，按已存在处理
        if code == 4 and "已转存" in msg:
            return ([], task) if ret_task else []
        raise RuntimeError("转存失败 errno=%s %s" % (code, msg))
    to = [x.get("to") for x in (j.get("extra", {}).get("list") or []) if x.get("to")]
    return (to, task) if ret_task else to


def _task_wait(taskid, timeout=90, landed=None, expect=None):
    """
    等异步转存任务结束。整个目录转存后要改目录名，得等它搬完再改。

    两条路任一满足就算完：taskquery 说 success/failed；或者 landed 目录里
    该落地的（expect）都齐了、文件数连续三次没变。拿不到任务 id 也走得通。
    超时返回 False，调用方照常往下走。
    """
    if not taskid and not landed:
        time.sleep(3)
        return True
    url = ("https://pan.baidu.com/share/taskquery?taskid=%d&channel=chunlei&web=1"
           "&app_id=250528&clienttype=0&bdstoken=%s" % (int(taskid or 0), bdstoken()))
    deadline = time.time() + timeout
    last, stable = -1, 0
    while time.time() < deadline:
        if taskid:
            try:
                j = json.loads(_text(url, None, cookie(), timeout=15))
                sts = [str(t.get("status", "")).lower() for t in (j.get("list") or [])]
                if sts and all(s in ("success", "failed", "fail") for s in sts):
                    return True
            except Exception:
                pass
        if landed:
            try:
                ls = _list(landed)
                names = {x.get("server_filename") for x in ls}
                if expect and not expect <= names:
                    stable = 0
                else:
                    stable = stable + 1 if len(ls) == last else 0
                    if stable >= 3:
                        return True
                last = len(ls)
            except Exception:
                pass
        time.sleep(3)
    print("[baidu] 等转存任务 %s 超时，继续" % taskid)
    return False


_DIR_INDEX = {}        # shareid -> {目录路径: 目录条目}，_share_videos 遍历时顺手记的


def _share_videos(shareid, uk, ck, depth=2):
    """
    分享里的视频文件（递归两层，「沙丘1-2/沙丘2.mkv」这种包一层目录很常见）。

    顺手把经过的目录条目记进 _DIR_INDEX：整个目录转存要目录的 fs_id，而分享
    列表里的 path 是**分享主自己网盘里的路径**（/网站资源转存/38211_xxx/剧名），
    拿它去列上级目录会 errno=2 —— 上级目录不是这个分享的成员，分享根目录往往
    直接就是那个剧名目录。所以只能在遍历时记，不能事后按路径去找。
    """
    out = []
    idx = _DIR_INDEX.setdefault(shareid, {})

    def walk(d, lvl):
        for f in _share_list(shareid, uk, ck, d, root=(lvl == 0)):
            if f.get("isdir"):
                idx[(f.get("path") or d).rstrip("/")] = f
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


_AD_RES = [
    # 【公众号：小草新剧社】 [微信公众号xxx] (关注领取更多)
    re.compile(r"[\s._\-]*[【\[（(]\s*(公众号|公眾號|公众|关注|訂閱|订阅|微信|WeChat|资源|福利|更多)"
               r"[^】\]）)]*[】\]）)]", re.I),
    re.compile(r"[\s._\-]*(公众号|公眾號)\s*[:：]?\s*[A-Za-z0-9_\u4e00-\u9fff]+"),
    re.compile(r"[\s._\-]*(关注|订阅)[^。]{0,24}(获取|看|更多|领取)[^.]*"),
]


def _strip_ads(name):
    """
    去掉文件名/目录名里的公众号广告：「01 HD4K.265【微信公众号：小草新剧社】.mp4」
    -> 「01 HD4K.265.mp4」。用户 2026-12-03：「文件名或者文件夹有那些公众号都是
    广告的，都要重命名去掉」。
    """
    s = name or ""
    for r in _AD_RES:
        s = r.sub("", s)
    s = re.sub(r"[\s._\-]+(\.[a-zA-Z0-9]{2,5})$", r"\1", s)     # 「xx .mp4」的空点
    return s.strip(" .-_") or (name or "")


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
    if not ep_name:
        return "%s%s" % (title, ext or ".mp4")
    clean = _strip_ads(ep_name)
    if clean != ep_name:
        if re.search(r"[\u4e00-\u9fa5]", clean):
            return clean                     # 「沙丘2【公众号xx】.mp4」-> 「沙丘2.mp4」
        ep_name = clean                      # 去完广告没名字了，下面按片名改
    bad = not re.search(r"[\u4e00-\u9fa5]", ep_name or "")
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


_CN_DIGIT = {"零": "0", "一": "1", "二": "2", "两": "2", "三": "3", "四": "4",
             "五": "5", "六": "6", "七": "7", "八": "8", "九": "9",
             "Ⅰ": "1", "Ⅱ": "2", "Ⅲ": "3", "Ⅳ": "4", "Ⅴ": "5", "Ⅵ": "6"}
_DIGIT_CN = {"1": "一", "2": "二", "3": "三", "4": "四", "5": "五",
             "6": "六", "7": "七", "8": "八", "9": "九"}


def _query_variants(title):
    """
    搜片时的**查询词**变体：中文数字续集号 ↔ 阿拉伯数字。

    用户说的是「长津湖二」，聚合接口只认「长津湖2」—— 实测 2026-12-03：
    「长津湖二」0 条候选，「长津湖2」能搜到《长津湖之水门桥》。
    匹配那一层 `_norm()` 早就把两种写法归一了，漏的是**拿去搜索的那个词**，
    所以这里单独补：搜不到就换一种数字写法再搜。
    反过来也补（「长津湖2」→「长津湖二 / 长津湖第二部」），有些分享就这么写。

    只动**结尾**的数字：「三国演义」的「三」是片名的一部分，不能变成「3国演义」。
    """
    t = (title or "").strip()
    out = []

    def add(s):
        s = (s or "").strip()
        if s and s != t and s not in out:
            out.append(s)

    if not t:
        return out
    # 「长津湖第二部 / 第二季」→「长津湖2 / 长津湖第2部」
    m = re.search(r"第\s*([一二三四五六七八九两ⅡⅢⅣⅤⅥ\d])\s*[部季]$", t)
    if m:
        d = _CN_DIGIT.get(m.group(1), m.group(1))
        base = t[:m.start()].strip()
        add(base + d)
        add(base + "第" + d + "部")
    # 「长津湖二 / 长津湖Ⅱ」→「长津湖2」
    # 不含「一」：「天下第一」的「一」不是续集编号；base 也不能以「第」或数字结尾
    # （「一九四二」的「二」是年份的一部分）。
    m = re.search(r"([二三四五六七八九两ⅡⅢⅣⅤⅥ])$", t)
    if m:
        base = t[:m.start()]
        if len(base) >= 2 and not re.search(r"[零一二三四五六七八九十百千万第]$", base):
            add(base + _CN_DIGIT[m.group(1)])
    # 「长津湖2」→「长津湖二 / 长津湖第二部」
    m = re.search(r"([1-9])$", t)
    if m:
        cn = _DIGIT_CN[m.group(1)]
        add(t[:-1] + cn)
        add(t[:-1] + "第" + cn + "部")
    return out


def _collection_part(title):
    """
    续集片名 -> (系列名, 第几部)；不是续集返回 ("", 0)。

    用于「终结者3」精确搜索没有结果时，最后改搜「终结者」找 1-6 部合集。
    只认结尾明确的 2~9（含「第三部 / Ⅲ」），不认 1，也不动「一九四二」
    「二十二」这种数字本来就是片名/年份的情况。
    """
    t = (title or "").strip()
    m = re.search(r"(?:第\s*)?([2-9二三四五六七八九ⅡⅢⅣⅤⅥ])\s*部?$", t)
    if not m:
        return "", 0
    base = t[:m.start()].strip()
    if len(base) < 2 or re.search(r"[零一二三四五六七八九十百千万第]$", base):
        return "", 0
    d = _CN_DIGIT.get(m.group(1), m.group(1))
    return base, int(d)


def _norm(s):
    """片名/文件名归一化：小写、去空白和标点、结尾的中文数字/罗马数字转阿拉伯数字。

    「战狼二」「战狼Ⅱ」「战狼2」「 Wolf Warrior 2 」要能对上同一个东西。
    只转**结尾**的数字：「三国演义」的「三」是片名的一部分，不能变成「3国演义」。
    """
    s = (s or "").lower()
    s = re.sub(r"第\s*([一二三四五六七八九])\s*[部季]$", lambda m: _CN_DIGIT[m.group(1)], s)
    s = re.sub(r"([一二三四五六七八九ⅡⅢⅣⅤⅥ])(?=\s*(?:[(\[【].*)?$)",
               lambda m: _CN_DIGIT[m.group(1)], s)
    return re.sub(r"[^0-9a-z\u4e00-\u9fff]+", "", s)


_BRACKETS = re.compile(r"[\[\]【】()（）《》「」]")


def _norm_t(s):
    """帖子标题的归一化：把括号变成「|」保留下来当分隔符。
    「[热辣滚烫] [喜剧] [2024]」去掉括号后片名后面紧跟「喜剧」，会被判成另一部。"""
    s = _BRACKETS.sub("|", s or "")
    s = (s or "").lower()
    s = re.sub(r"第\s*([一二三四五六七八九])\s*[部季]\s*(?=\||$)", lambda m: _CN_DIGIT[m.group(1)], s)
    s = re.sub(r"([一二三四五六七八九ⅡⅢⅣⅤⅥ])(?=\s*(?:[(\[【].*)?$)",
               lambda m: _CN_DIGIT[m.group(1)], s)
    return re.sub(r"[^0-9a-z\u4e00-\u9fff|]+", "", s)


def title_keys(title, aliases=None):
    """片名 + 别名 -> 归一化后的匹配键（去重、空的剔掉、长的在前）。"""
    keys = []
    for k in [title] + list(aliases or []):
        k = _norm(k)
        if len(k) >= 2 and k not in keys:
            keys.append(k)
    keys.sort(key=len, reverse=True)
    return keys


# 片名后面能跟的「不是片名」的成分：年份、全集、完整版这类版本词。
# 只认这些，别的后缀（后传、续集、前传）都是**另一部**，不能当同一部复用。
_VER_SUFFIX = re.compile(
    r"^(?:(?:19|20)\d{2}(?:版|年度|年|版年度|年度版)?|全集|全\d{1,3}集|完整版|未删减版|"
    r"国语版|粤语版|普通话版|高清版|超清版|蓝光版|修复版|电视剧|剧集|tv版)$")


def _same_show(a, b):
    """
    两个名字是不是同一部片的不同写法：`西游记` vs `西游记1986版`。

    2026-12-03 的重复转存就是这里漏了：先问「西游记」存了 17.2GB，后问
    「西游记1986版」，按目录名精确匹配对不上 → 又搜到同一个分享 → 又存一份。
    只放宽「片名 + 年份/版本词」这一种后缀；`西游记后传`、`西游记续集`
    的剩余部分是「后传」「续集」，不算同一部。
    """
    na, nb = _norm(a), _norm(b)
    if not na or not nb:
        return False
    if na == nb:
        return True
    for x, y in ((na, nb), (nb, na)):
        if x.startswith(y) and _VER_SUFFIX.match(x[len(y):]):
            return True
    return False


_TECH = re.compile(r"(1080p|2160p|720p|480p|1080|2160|720|480|4k|8k|h26[45]|x26[45]|hevc|av1|10bit|webdl|webrip|web"
                   r"|bluray|bdremux|remux|hdr10|hdr|dvdrip|hdtv|bd|ddp?5[_.]?1|dd5[_.]?1|dts|atmos|aac|ac3"
                   r"|flac|itunes|amaz0n|nf|dsnp|hulu|adj|中英字幕|双语字幕|简繁|中字|字幕|国语|粤语|英语"
                   r"|日语|双语|超清|高清|修复|内嵌|完结|全\d+集|第[一二三四五六七八九十\d]+部|码率|纯净版|正版|"
                   r"|s\d{1,2}e\d{1,3}(?!\d)|ep?\d{1,3}(?!\d))")


def _stem(name):
    """文件名去掉扩展名、规格词（1080p/x265/字幕…）再归一化，剩下的才是片名部分。"""
    s = (name or "").rsplit("/", 1)[-1]
    s = os.path.splitext(s)[0]
    return _TECH.sub("", _norm(s))


def _fuzzy(s, k):
    """
    分享主为了防屏蔽会把片名改掉一两个字：「我不是Y神」「我-B-是-Y-神」「沙Q」。
    片名的字按顺序都在、中间最多夹两个字、允许个别字被**换成字母/数字**，就算对得上。
    只换成字母数字：「哪吒之魔童降世」和「哪吒之魔童闹海」差的是汉字，不算同一个。

    返回匹配起点（-1 = 对不上）。
    """
    import itertools
    n = len(k)
    if n < 2 or len(s) > 80:
        return -1
    if n < 4:
        # 两三个字的片名：「沙Q」「战L1-2」。只允许换成字母/数字，「战警」撞不上「战狼」
        for r in range(n):
            m = re.search(r".{0,2}".join("[a-z0-9]" if j == r else re.escape(c)
                                           for j, c in enumerate(k)), s)
            if m:
                return m.start()
        return -1
    gap = r".{0,2}"
    m = re.search(gap.join(re.escape(c) for c in k), s)
    if m:
        return m.start()
    # 允许换掉 1 个字（4 个字以上允许换 2 个：「流浪DQ」「我B是Y神」）
    for r in (2, 1):
        if (r == 2 and n < 4) or (r == 1 and n < 4):
            continue
        for rep in itertools.combinations(range(n), r):
            pat = gap.join("[a-z0-9]" if j in rep else re.escape(c) for j, c in enumerate(k))
            m = re.search(pat, s)
            if m:
                return m.start()
    return -1


def _score_stem(stem, k):
    """
    片名键在文件名（已去规格词）里的匹配分：0 对不上。

    6 文件名就是片名；5 片名在开头（后面跟年份/集数）；4 片名在中间；
    3 防屏蔽改名（我不是Y神）或片名后面紧跟数字/汉字的另一种情况；
    2 片名前后紧挨着汉字（战狼传说 / 名模大战狼人：多半另一部）。
    """
    if not stem:
        return 0
    if stem == k:
        return 6
    i = stem.find(k)
    if i >= 0:
        s = 5 if i == 0 else 4           # 片名在最前面（后面跟年份/集数）比夹在中间强
        rest = stem[i + len(k):]
        nxt = rest[:1]
        pre = stem[i - 1:i] if i else ""
        if not k[-1].isdigit():
            if re.match(r"(19|20)\d{2}", rest):
                pass                     # 战狼2017：片名后面是年份，不是续集编号
            elif nxt.isdigit() and nxt != "1":
                s -= 3                    # 战狼2：另一部（战狼1 算同一部）
            elif _cjk(nxt):
                s -= 2                    # 战狼传说：片名后面紧跟汉字，另一部
            if _cjk(pre):
                s -= 2                    # 名模大战狼人：片名前面紧挨汉字，另一部
        return s
    p = _fuzzy(stem, k)
    if p < 0:
        return 0
    s = 3
    if p > 0 and _cjk(stem[p - 1:p]):
        s -= 2                           # 冰血长J一湖：片名前面紧挨汉字，另一部
    elif stem[-1:] in "23456789" and not k[-1:].isdigit():
        s -= 1                           # 流浪D球2：改名后面还带续集编号
    return s


_ID_JUNK = re.compile(r"\s*id\s*[:：]\s*\d+\s*$", re.I)


def _folder_stem(path):
    """文件所在那一级目录名（去规格词、去「id：38191」这种上传者的编号）。"""
    if "/" not in (path or ""):
        return ""
    d = path.rsplit("/", 1)[0].rsplit("/", 1)[-1]
    return _TECH.sub("", _norm(_ID_JUNK.sub("", d)))


def _match_files(files, title, aliases=None):
    """
    分享里的视频，哪些真的是这部片。

    为什么要这一步：聚合接口搜「战狼」回来的帖子里，百度链接指向的往往是
    「2026合集」这种大杂烩 —— 帖子正文提到了战狼，分享里却一部都没有，
    以前 _pick 直接挑最小的 1080p 就播了（实测播出 Models vs Werewolves）。
    现在**文件名或所在目录名里必须有片名/别名**，对不上的分享整个跳过。

    续集区分：「战狼」不会匹配到「战狼2」（片名本身不带数字、文件名里
    片名后面紧跟数字的，算另一部），同一分享里两部都有时只留对得上的那部。

    返回 [(文件, 分数)]，分数见 _score_stem；目录名按同一套规则打分但只作
    兜底（整套剧的集数常叫 01.mp4，片名只在目录上）；再往上的祖先目录命中只给 1。
    """
    keys = title_keys(title, aliases)
    if not keys:
        return [(f, 6) for f in files]
    out = []
    for f in files:
        path = f.get("path") or ""
        name = f.get("server_filename") or path.rsplit("/", 1)[-1]
        stem = _stem(name)
        folder = _folder_stem(path)
        best = 0
        # 文件名自己有 ≥3 个汉字却对不上片名（「第一部-哪吒之魔童降世」），那是另一部，
        # 不能靠目录名混进来；1080P / 01 / 过年 这种没名字的才用目录名兜底
        named = len(re.findall(r"[\u4e00-\u9fff]", stem)) >= 3
        for k in keys:
            own = _score_stem(stem, k)
            # 「战狼1-2/2.1080p.mp4」：文件名就是个序号，目录名说是第几部
            if stem.isdigit() and k[-1:].isdigit() and stem == k[-1]:
                own = max(own, 4)
            best = max(best, own)
            if own == 0 and folder and not named:
                # 靠目录名对上的最多给 2：文件名自己对上的（哪怕只是「之过年」）排在前面
                best = max(best, min(2, _score_stem(folder, k)))
            if best == 0 and k in _norm(path.rsplit("/", 1)[0] if "/" in path else ""):
                best = 1
        if best:
            out.append((f, best))
    return out


def _accept(files, title, aliases, series, trust):
    """
    这个分享能不能用：能用就返回缩小后的视频列表，不能返回 []。

    - 文件/目录名对上片名：用对得上的那些。
    - 单文件分享：文件名常是英文名对不上，信帖子标题（trust）。
    - 对不上但看着是一整套（≥2 个带序号）：模型没说是电影、或帖子标题对得上，放行。
      「速度与激情 1-9」这种系列电影也走这里，_pick 会挑第 1 部。
    - 其余一律跳过 —— 宁可说没找到，也不能播一部不相干的。
    """
    scored = _match_files(files, title, aliases)
    top = max([s for _, s in scored] or [0])
    if len(files) == 1:
        return files if (top >= 2 or trust) else []
    # 文件名全是 4K / 1080P 这种版本名、片名只在帖子标题上：信标题
    if trust and not scored and all(
            len(re.findall(r"[\u4e00-\u9fff]", _stem(f.get("server_filename") or ""))) < 3
            for f in files):
        return files
    if top >= 2:
        return [f for f, s in scored if s == top]
    if _is_series(files) and (series is not False or trust):
        return files
    return []


def pick_title_files(files, title, aliases=None):
    """_match_files 之后只留最高分那一档；一个都对不上返回 []。"""
    scored = _match_files(files, title, aliases)
    if not scored:
        return []
    top = max(s for _, s in scored)
    return [f for f, s in scored if s == top]


def ensure(sid, pwd="", ep=0, title="", series=None, aliases=None, trust=False):
    """
    把分享里**某一集**转存到 /年/月/日/，返回那个文件的信息。

    几个关键决定：

    1. 剧集一部剧一个文件夹（用户 2026-12-03：「没有保存到狂飙这个文件夹，
       存到 03 很乱；可以整个文件夹转存吗」）：分享里装这部剧的目录整个转存到
       日期目录，落地成 /2026/12/03/狂飙/，里面是 第NN集.ext。细节见 _ensure_series。
    2. 电影直接落 /2026/12/03/沙丘2.mp4，不建文件夹：一个文件没什么好装的，
       少进一层 App 也快几秒。
       以前这里写过「视频必须直接躺在日期目录里，不能套子目录，App 只显示
       直接含视频的目录」—— 实测（2026-12-03）那是列表缓存没下拉刷新造成的
       误判：03 里全是文件夹时，12 照样显示 03，一路能点进去。
    3. 名字没意义就改名：电影改成片名，剧集改成「第NN集」—— 分享里的文件名
       常常是 89.[].mp4，既不知道是哪部剧，也不像集号。
    4. 走网页版 /share/transfer，不用 bdpan CLI：CLI 被授权死在 /apps/bdpan
       里，写不了根目录的 /2026/12/02。
    """
    shareid, uk, ck = _share_ctx(sid, pwd)
    # 同一个分享之前已经整套落过盘（换了个问法、带上了年份/别名又搜回它）：
    # 直接用网盘里那份，别再转一遍。见 _tf_reuse。
    got = _tf_reuse(shareid, uk, ep, title)
    if got is not None:
        return got
    files = _share_videos(shareid, uk, ck)
    if not files:
        raise RuntimeError("分享里没有视频")
    if title:
        # 文件名/目录名里得有片名：大杂烩分享直接跳过，别挑一个不相干的 1080p 就播。见 _accept
        keep = _accept(files, title, aliases, series, trust)
        if keep:
            files = keep
        else:
            raise RuntimeError("分享里没有《%s》" % title)
    by_llm = series is not None
    if series is None:
        series = _is_series(files)
    # 大模型明确说是电影、片名又带续集号，而分享里是 1~6 部编号文件：
    # 这是系列合集，不能按普通电影随便挑一个最小的（会把第 1 部当第 3 部播）。
    coll_base, coll_no = _collection_part(title)
    if series is False and coll_no and len({n for n, _f in _pool(files)[1]}) >= 2:
        dest = save_dir()
        _mkdir(dest)
        _sweep_junk(_dir_of(dest), _safe(title or coll_base))
        return _ensure_collection(shareid, uk, ck, files, title, dest)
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
        return _ensure_series(shareid, uk, ck, files, ep, base, dest)   # base = _safe(片名)，当文件夹名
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
    _tf_put(shareid, uk, {"kind": "movie", "dir": _dir_of(out.get("path")),
                          "name": out.get("server_filename") or want,
                          "title": title or ""})
    return out


def _ensure_collection(shareid, uk, ck, files, title, dest):
    """
    系列电影合集：全部转存到 dest/<系列名>/，再按续集号选要看的部。

    「终结者3」精确搜索常常没有结果，搜「终结者」却有 1-6 部合集，文件只叫
    1.1984.mp4 ... 6.2019.mp4。这里六部一次转存，文件名统一成 终结者1.mp4
    ... 终结者6.mp4；本次返回第 3 部。下次点第 4 部由 _local_hit 直接命中。
    """
    base, no = _collection_part(title)
    numbered = [(n, f) for n, f in _pool(files)[1]]
    exact = [f for n, f in numbered if n == no]
    if not exact:
        raise RuntimeError("系列合集里没有第%d部" % no)
    f = _pick(exact)
    name = f.get("server_filename") or ""
    ext = os.path.splitext(name)[1].lower() or ".mp4"
    tdir = dest + "/" + _safe(base)
    want = _safe(title) + ext

    try:
        existing = [x for x in _list(tdir) if not x.get("isdir")]
    except Exception:
        existing = None
    out = None
    if existing is not None:
        for x in existing:
            if (x.get("server_filename") or "") == want:
                out = x
                break
        if out is None:
            print("[baidu] 合集文件夹已在，但缺第%d部，补齐" % no)

    if out is None:
        _mkdir(tdir)
        have = {x.get("server_filename") for x in (existing or [])}
        rest = []
        for g in files:
            nm = g.get("server_filename") or ""
            n = _ep_no(nm)
            renamed = "%s%d%s" % (base, n, os.path.splitext(nm)[1].lower() or ".mp4") if n else ""
            # 已经按「终结者3.mp4」改名的，也算已保存；否则会因为它原来的
            # 「3.2003.mp4」不在列表里，点第 4 部时又把第 3 部转一遍。
            if nm not in have and (not renamed or renamed not in have):
                rest.append(g)
        gb = sum(g.get("size") or 0 for g in rest) / 1e9
        print("[baidu] 系列合集整套转存：%d 个文件 %.1fGB -> %s（本次看第%d部）"
              % (len(rest), gb, tdir, no))
        if rest:
            _share_transfer(shareid, uk, [g["fs_id"] for g in rest], tdir, ck)
        deadline = time.time() + 120
        while time.time() < deadline:
            for x in _list(tdir):
                if not x.get("isdir") and (x.get("server_filename") or "") in (name, want):
                    out = x
                    break
            if out is not None:
                break
            time.sleep(4)
    if out is None:
        raise RuntimeError("合集转存没落下第%d部 %s" % (no, name))

    if (out.get("server_filename") or "") != want and out.get("fs_id"):
        if _rename(out["fs_id"], out["path"], want):
            out["path"] = tdir + "/" + want
            out["server_filename"] = want
            print("[baidu] 合集选片改名 %s -> %s" % (name, want))
    _rename_collection_rest(tdir, base,
                            {(g.get("server_filename") or "") for g in files} - {name},
                            out.get("fs_id"))
    _tf_put(shareid, uk, {"kind": "collection", "dir": tdir,
                          "name": out.get("server_filename") or want,
                          "title": title or ""})
    return out


def _ep_name(no, ext):
    """剧集文件统一命名：第NN集.ext。放在「剧名」文件夹里，文件名不用再带剧名。"""
    return "第%02d集%s" % (no, ext or ".mp4")


def _eps_in(path):
    """目录里的集数 -> [(集号, 文件)]，按集号排好；目录不存在返回 None。"""
    try:
        ls = _list(path)
    except Exception:
        return None
    out = []
    for x in ls:
        if x.get("isdir"):
            continue
        n = _ep_no(x.get("server_filename") or "")
        if n > 0:
            out.append((n, x))
    out.sort(key=lambda t: (t[0], t[1].get("size") or 0))
    return out


def _share_entry(shareid, uk, ck, d):
    """
    分享里某个目录的条目（整个目录转存要它的 fs_id）。
    先查 _share_videos 遍历时记下的；没记到再按上级目录列一次（分享根目录直接
    就是剧名目录时上级目录列不出来，见 _share_videos）。
    """
    d = ("/" + (d or "").strip("/")).rstrip("/")
    if d == "/":
        return None
    f = _DIR_INDEX.get(shareid, {}).get(d)
    if f:
        return f
    parent, base = d.rsplit("/", 1)
    for x in _share_list(shareid, uk, ck, parent or "/", root=(not parent)):
        if (x.get("server_filename") or "") == base:
            return x
    return None


# ---------------------------------------------------------------- 转存去重索引
#
# 2026-12-03 的教训：本地是否「已经存过」只看片名对目录名，片名写法一变就漏。
# 先问「西游记」整套转存 17.2GB，后问「西游记1986版」对不上 → 又搜到同一个
# 分享 → 又整套转一遍，34.4GB 白占。分享 id（shareid + 分享者 uk）才是这部片
# 唯一不变的身份，所以按它记「这个分享落到哪个目录」，下次命中直接复用。
TRANSFER_FILE = os.path.join(DIR, "bd_transfer.json")
MAX_TRANSFER = 300                     # 索引最多记多少个分享
_tf = {"d": None}
_tf_lock = threading.Lock()


def _tf_load():
    if _tf["d"] is None:
        try:
            _tf["d"] = json.load(open(TRANSFER_FILE, encoding="utf-8"))
        except Exception:
            _tf["d"] = {}
    return _tf["d"]


def _tf_save():
    try:
        tmp = TRANSFER_FILE + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(_tf["d"], f, ensure_ascii=False, indent=1)
        os.replace(tmp, TRANSFER_FILE)          # 先写临时文件再换，断电不会留半个 json
    except Exception as e:
        print("[baidu] 转存索引写入失败（忽略）: %s" % e)


def _tf_key(shareid, uk):
    return "%s|%s" % (shareid, uk or "")


def _tf_get(shareid, uk):
    return _tf_load().get(_tf_key(shareid, uk))


def _tf_put(shareid, uk, ent):
    """记下「这个分享落到哪」。ent: kind / dir / name / title / at"""
    with _tf_lock:
        st = _tf_load()
        ent["at"] = time.time()
        st[_tf_key(shareid, uk)] = ent
        if len(st) > MAX_TRANSFER:               # 只留最近的，别让 json 无限长
            old = sorted(st, key=lambda k: st[k].get("at") or 0)
            for k in old[:len(st) - MAX_TRANSFER]:
                st.pop(k, None)
        _tf_save()


def _tf_drop(shareid, uk):
    with _tf_lock:
        st = _tf_load()
        if st.pop(_tf_key(shareid, uk), None) is not None:
            _tf_save()


def _tf_prune(dirs):
    """日期目录被清理掉之后，把指向它们的索引项也删掉。"""
    if not dirs:
        return
    gone = tuple((d or "").rstrip("/") + "/" for d in dirs)
    with _tf_lock:
        st = _tf_load()
        bad = [k for k, v in st.items()
               if ((v.get("dir") or "").rstrip("/") + "/").startswith(gone)]
        for k in bad:
            st.pop(k, None)
        if bad:
            _tf_save()
            print("[baidu] 转存索引清掉 %d 条（对应目录已删）" % len(bad))


def _tf_reuse(shareid, uk, ep, title):
    """
    这个分享之前已经转过、如今在网盘哪里 —— 直接拿那个文件，不再转存。

    片名还要核对一遍：同一个大杂烩分享里可能有别的片，不能因为 shareid 一样
    就把另一部剧的第 1 集当成这部播出去。核对用 _same_show（西游记 /
    西游记1986版 算同一部），或者索引里记下的原片名。
    """
    if not title:
        return None
    ent = _tf_get(shareid, uk)
    if not ent:
        return None
    d = (ent.get("dir") or "").rstrip("/")
    if not d:
        return None
    if not (_same_show(d.rsplit("/", 1)[-1], title) or _same_show(ent.get("title") or "", title)):
        return None
    try:
        if ent.get("kind") == "series":
            eps = _eps_in(d)
            if eps is None:                      # 目录被删了，索引作废
                _tf_drop(shareid, uk)
                return None
            want = ep if ep > 0 else eps[0][0]
            for no, x in eps:
                if no == want:
                    print("[baidu] 同一分享已落盘 %s，直接复用第%d集（不再转存）" % (d, no))
                    return x
            return None
        # 电影 / 系列合集：按落地文件名对
        want = _stem(ent.get("name") or title)
        for x in _list(d):
            if x.get("isdir"):
                continue
            nm = x.get("server_filename") or ""
            if _stem(nm) == want or _same_show(_stem(nm), title):
                print("[baidu] 同一分享已落盘 %s，直接复用 %s（不再转存）" % (d, nm[:40]))
                return x
    except Exception as e:
        print("[baidu] 复用检查失败（忽略）: %s" % e)
    return None


def _ensure_series(shareid, uk, ck, files, ep, title, dest):
    """
    剧集：一部剧一个文件夹 dest/<剧名>/，里面是 第NN集.ext，换集不再转存。

    用户 2026-12-03：「没有保存到狂飙这个文件夹，存到 03，很乱；转存的时候可以
    整个文件夹转存吗」。做法：
    1. 分享里这部剧的集数都在同一个子目录里，而且那个目录里没有别的片
       → 那个目录**整个转存**到 dest（一次 API 调用），落地成 dest/<分享里的
       目录名>，搬完再把目录改成剧名。目录里还有别的东西（大合集）或集数
       直接躺在分享根目录 → 建 dest/<剧名>/，只把这部剧的集数一次转进去。
    2. 只等当前要看的这一集落地，改成「第NN集」交给 App 去点；
    3. 其余集数后台落地后一次批量改成「第NN集」。

    能套文件夹是实测过的（2026-12-03）：App 里 2026 -> 12 -> 03 -> 狂飙 -> 第01集
    一路能进，03 里全是文件夹、没有一个平铺视频时也照样显示。
    """
    pool, _n = _pool(files)
    f = _pick(files, ep)
    name = f.get("server_filename") or ""
    no = _ep_no(name) or (ep if ep > 0 else 1)
    ext = os.path.splitext(name)[1].lower()
    want = _ep_name(no, ext)
    tdir = dest + "/" + title

    # 这部剧的文件夹已经在了（同一天再点 / 换集没走预检）：看这一集在不在
    eps = _eps_in(tdir)
    if eps is not None:
        for n_, x in eps:
            if n_ == no:
                return x

    # 整个目录转存：集数都在同一个子目录里，且目录里的视频全都是这部剧的
    whole = None
    parents = {_dir_of(g.get("path") or "") for g in pool}
    if eps is None and len(parents) == 1 and list(parents)[0] not in ("", "/"):
        folder = list(parents)[0]
        try:
            entry = _share_entry(shareid, uk, ck, folder)
            inside = [v for v in _share_list(shareid, uk, ck, folder)
                      if not v.get("isdir")
                      and (v.get("server_filename") or "").lower().endswith(VIDEO_EXT)]
            if entry and all(v.get("fs_id") in {g.get("fs_id") for g in files} for v in inside):
                whole = entry
        except Exception as e:
            print("[baidu] 看分享目录失败，按集数转: %s" % e)

    landed = tdir
    task = 0
    if whole is not None:
        gb = sum((v.get("size") or 0) for v in inside) / 1e9
        to, task = _share_transfer(shareid, uk, [whole["fs_id"]], dest, ck, ret_task=True)
        landed = (to[0] if to else dest + "/" + whole["server_filename"]).rstrip("/")
        print("[baidu] 整个目录转存：%s（%d 个文件 %.1fGB）-> %s"
              % (whole["server_filename"][:40], len(inside), gb, landed))
    else:
        have = {x.get("server_filename") for x in (eps and _list(tdir) or [])}
        rest = [g for g in pool if (g.get("server_filename") or "") not in have]
        if not rest:
            raise RuntimeError("转存没落下文件 %s" % name)
        _mkdir(tdir)
        gb = sum(g.get("size") or 0 for g in rest) / 1e9
        print("[baidu] 剧集整套转存：%d 个文件 %.1fGB -> %s" % (len(rest), gb, tdir))
        _share_transfer(shareid, uk, [g["fs_id"] for g in rest], tdir, ck)

    # 异步转存：等当前这集落地（按原名找）
    deadline = time.time() + (120 if whole is not None else 90)
    out = None
    while time.time() < deadline:
        for n_, x in (_eps_in(landed) or []):
            if (x.get("server_filename") or "") == name:
                out = x
                break
        if out is not None:
            break
        time.sleep(4)
    if out is None:
        raise RuntimeError("转存没落下文件 %s" % name)

    # 分享里的目录名不是剧名（「狂飙43集全」「[国产剧]狂飙」）：等它搬完改成剧名
    # 后台改名等「其余集数都落地」：当前这集已经单独改过名了，不能算在里面
    expect = {(g.get("server_filename") or "") for g in pool} - {name}
    if whole is not None and _norm(whole["server_filename"]) != _norm(title):
        # 目录转存是同步的（响应里没有任务 id，回来时文件就全在）；只有拿到任务 id 才需要等
        if task:
            _task_wait(task, landed=landed, expect=expect)
        else:
            time.sleep(1.5)
        for x in _list(dest):
            if x.get("isdir") and (x.get("path") or "").rstrip("/") == landed:
                if _rename(x["fs_id"], x["path"], title):
                    print("[baidu] 目录改名 %s -> %s" % (x["server_filename"], title))
                    landed = tdir
                    out["path"] = landed + "/" + name
                break

    if (out.get("server_filename") or "") != want and out.get("fs_id"):
        if _rename(out["fs_id"], out["path"], want):
            out["path"] = landed + "/" + want
            out["server_filename"] = want
            print("[baidu] 改名 %s -> %s" % (name, want))
    if (out.get("path") or "").rsplit("/", 1)[0] != landed:
        out["path"] = landed + "/" + (out.get("server_filename") or name)

    _rename_rest(landed, expect, out.get("fs_id"))
    _tf_put(shareid, uk, {"kind": "series", "dir": landed, "title": title or ""})
    return out


def _ep_rows(ls, skip_id):
    """
    目录里哪些文件该改成「第NN集.ext」-> [(fs_id, 路径, 新名字)]。

    已经叫 第NN集 的不动；集号抠不出来的不动；同一集有两个文件（1080 和 4K
    都在）改名会撞名，也不动 —— 真正要看的那一集上面已经单独改过了。
    """
    rows, seen = [], {}
    for x in ls:
        if x.get("isdir") or x.get("fs_id") == skip_id:
            continue
        nm = x.get("server_filename") or ""
        if re.match(r"^第\d{1,3}集\.[a-zA-Z0-9]{2,5}$", nm):
            continue
        n = _ep_no(nm)
        if n <= 0:
            # 集号认不出来（片头/花絮）：带公众号广告的也要去掉
            clean = _strip_ads(nm)
            if clean != nm and clean.lower().endswith(VIDEO_EXT):
                rows.append((x["fs_id"], x["path"], clean))
            continue
        seen.setdefault(n, []).append(x)
    for n, xs in seen.items():
        if len(xs) == 1:
            x = xs[0]
            rows.append((x["fs_id"], x["path"], _ep_name(n, os.path.splitext(x["server_filename"])[1].lower())))
    return rows


def _rename_rest(tdir, expect, skip_id):
    """后台：文件夹里其余集数落地后一次批量改成「第NN集」。失败只记日志。"""
    def run():
        try:
            deadline = time.time() + 900
            last, stable = -1, 0
            ls = []
            while time.time() < deadline:
                ls = [x for x in _list(tdir) if not x.get("isdir")]
                names = {x.get("server_filename") for x in ls}
                if expect and not expect <= names:
                    stable = 0                     # 该落地的还没齐，接着等
                else:
                    stable = stable + 1 if len(ls) == last else 0
                    if stable >= 2:
                        break                     # 列表两次没变，搬完了
                last = len(ls)
                time.sleep(6)
            rows = _ep_rows(ls, skip_id)
            if rows and _rename_many(rows):
                print("[baidu] 整套改名完成 %d 个" % len(rows))
            else:
                print("[baidu] 没有要改名的（已落地 %d 个）" % len(ls))
        except Exception as e:
            print("[baidu] 整套改名中断（不影响已改的）: %s" % e)

    threading.Thread(target=run, daemon=True).start()


def _collection_rows(ls, base, skip_id):
    """合集文件改名：3.2003.mp4 -> 终结者3.mp4；同一部的多个版本不强行撞名。"""
    rows, seen = [], {}
    existing = {x.get("server_filename") for x in ls if not x.get("isdir")}
    for x in ls:
        if x.get("isdir") or x.get("fs_id") == skip_id:
            continue
        nm = x.get("server_filename") or ""
        n = _ep_no(nm)
        if n > 0:
            seen.setdefault(n, []).append(x)
    for n, xs in seen.items():
        if len(xs) != 1:
            continue
        x = xs[0]
        nm = x.get("server_filename") or ""
        want = "%s%d%s" % (base, n, os.path.splitext(nm)[1].lower() or ".mp4")
        # 目标名已经存在说明这一部改过了；剩下的同名原件是重复转存，不能再
        # 把它 rename 到同一个名字（百度会 errno=12，整批都可能失败）。
        if nm != want and want not in existing:
            rows.append((x["fs_id"], x["path"], want))
    return rows


def _rename_collection_rest(tdir, base, expect, skip_id):
    """合集其余各部改名；已落地就同步改，异步任务才放后台等。"""
    try:
        ls = [x for x in _list(tdir) if not x.get("isdir")]
        names = {x.get("server_filename") for x in ls}
        if not expect or expect <= names:
            rows = _collection_rows(ls, base, skip_id)
            if rows and _rename_many(rows):
                print("[baidu] 合集整套改名完成 %d 个" % len(rows))
            return
    except Exception as e:
        print("[baidu] 合集立即改名失败，转后台等: %s" % e)

    def run():
        try:
            deadline = time.time() + 900
            last, stable = -1, 0
            ls = []
            while time.time() < deadline:
                ls = [x for x in _list(tdir) if not x.get("isdir")]
                names = {x.get("server_filename") for x in ls}
                if expect and not expect <= names:
                    stable = 0
                else:
                    stable = stable + 1 if len(ls) == last else 0
                    if stable >= 2:
                        break
                last = len(ls)
                time.sleep(6)
            rows = _collection_rows(ls, base, skip_id)
            if rows and _rename_many(rows):
                print("[baidu] 合集整套改名完成 %d 个" % len(rows))
        except Exception as e:
            print("[baidu] 合集整套改名中断（不影响当前部）: %s" % e)

    threading.Thread(target=run, daemon=True).start()


def _move(items, dest, timeout=90):
    """
    批量移动/改名：items=[(源路径, 新名字)]，全部挪进 dest 目录。
    一次 API 调用搬一批，然后轮询 dest 等它们都出现。

    用途：以前平铺在日期目录里的「剧名 第NN集.mp4」整理进「剧名」文件夹；
    整套转存落地后把集数归置（极少用到，主要给手动整理）。
    """
    tok = bdstoken()
    fl = [{"path": p, "dest": dest, "newname": n or ""} for p, n in items]
    j = _jpost("https://pan.baidu.com/api/filemanager?opera=move&async=1&onnest=fail"
               "&channel=chunlei&web=1&app_id=250528&clienttype=0&bdstoken=" + tok,
               {"filelist": json.dumps(fl), "bdstoken": tok}, timeout=60)
    if j.get("errno") != 0:
        print("[baidu] 移动失败 errno=%s %s" % (j.get("errno"), j.get("show_msg") or ""))
        return False
    want = {(n or p.rsplit("/", 1)[-1]) for p, n in items}
    deadline = time.time() + timeout
    while time.time() < deadline:
        have = {(x.get("server_filename") or "") for x in _list(dest)}
        if want <= have:
            return True
        time.sleep(3)
    print("[baidu] 移动超时：还差 %d 个" % len(want - have))
    return False


def _rename(fsid, path, newname):
    tok = bdstoken()
    j = _jpost("https://pan.baidu.com/api/filemanager?opera=rename&async=1&channel=chunlei"
               "&web=1&app_id=250528&clienttype=0&bdstoken=" + tok,
               {"filelist": json.dumps([{"id": fsid, "path": path, "newname": newname}]),
                "bdstoken": tok})
    return j.get("errno") == 0


def _rename_many(rows):
    """批量改名（一次 API 调用）：rows=[(fs_id, 当前路径, 新名字)]。返回 errno==0。"""
    if not rows:
        return True
    tok = bdstoken()
    fl = [{"id": i, "path": p, "newname": n} for i, p, n in rows]
    r = None
    # 百度对批量改名有风控：30 个一次提交实测 errno=12；分成 10 个一批最稳
    for i in range(0, len(fl), 10):
        r = _jpost("https://pan.baidu.com/api/filemanager?opera=rename&async=1&channel=chunlei"
                   "&web=1&app_id=250528&clienttype=0&bdstoken=" + tok,
                   {"filelist": json.dumps(fl[i:i + 10]), "bdstoken": tok}, timeout=40)
        if r.get("errno") != 0:
            print("[baidu] 批量改名失败 errno=%s" % r.get("errno"))
            return False
    return True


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
        body = str(it.get("answer") or it.get("copyText") or "")
        body = body.replace("↵", "\n").replace("<br>", "\n")
        # 有的接口 question 是空的，帖子标题在正文第一行
        title = str(it.get("question") or "").strip() or body.strip().split("\n")[0]
        out.append({"title": re.sub(r"\s+", " ", title).strip()[:80],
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
            # 夸克/迅雷的链接常带自己的 ?pwd=，和百度的提取码挨在一起，
            # 以前会抓错（实测拿到迅雷的码，百度报「提取码不对」）。先把别家链接抹掉。
            clean = re.sub(r"https?://(?!pan\.baidu\.com)\S+", " ", blob)
            for m in BD_RE.finditer(blob):
                sid = m.group(1)
                if sid in seen:
                    continue
                seen.add(sid)
                # 提取码只在本链接附近找，别抓到下一个网盘的
                a, b2 = m.start(), m.end()
                slot = clean[max(0, a - 40):a] + " " + clean[b2:b2 + 80]
                pwd = ""
                for p in PWD_RES:
                    mm = p.search(slot)
                    if mm:
                        pwd = mm.group(1)
                        break
                got.append({"sid": sid, "pwd": pwd, "blob": blob, "t": rec["title"]})
    return got[:limit]


def _cjk(ch):
    return bool(ch) and "\u4e00" <= ch <= "\u9fff"


def _sequel(rest, core):
    """片名后面跟的是不是续集编号（战狼2 / 流浪地球2）。年份、「1-2 合集」的 12、战狼1 都不算。"""
    if core[-1].isdigit():
        return False
    # 「流浪地球2（2023）」归一化后是「流浪地球22023」：编号后面紧挨着年份
    if re.match(r"[2-9](19|20)\d{2}", rest):
        return True
    if re.match(r"(19|20)\d{2}", rest):
        return False
    m = re.match(r"(\d{1,2})", rest)
    if not m:
        return False
    return 2 <= int(m.group(1)) <= 9


def _rank(item, title):
    """
    帖子和片名有多像。

    以**帖子标题**为主：「名模大战狼人」正文里有「战狼」两个字，但它不是《战狼》；
    「战狼1-2」「[2015] 战狼」标题以片名开头/片名后面紧跟年份或数字，才是对得上的。
    正文里只对上前两个字的（合集「沙丘1-2」搜「沙丘2」）给个保底分。
    """
    blob = (item["blob"] or "").lower()
    flat = re.sub(r"[\s《》]", "", blob)
    core = _norm(title or "")
    t = _norm_t(item.get("t") or "")
    s = 0
    if core:
        i = t.find(core)
        if i >= 0:
            nxt = t[i + len(core):i + len(core) + 1]
            pre = t[i - 1:i] if i else ""
            sequel = _sequel(t[i + len(core):], core)
            if not _cjk(nxt) and not _cjk(pre) and not sequel:
                s += 60 if i == 0 else 55     # 战狼2 / 2015战狼：片名后面是数字/字母/结尾
            else:
                s += 30                       # 大战狼人 / 捍战狼 / 流浪地球2：另一部
        elif core in flat:
            s += 30
        elif len(core) >= 2 and core[:2] in flat:
            s += 20
    if "1080" in blob:
        s += 8
    if "4k" in blob or "2160" in blob:
        s += 2
    for k in ("预告", "花絮", "解说", "纪录片", "幕后"):
        if k in blob:
            s -= 30                      # 《热辣滚烫》幕后纪录片 不是《热辣滚烫》
    return s


def _tight(item, title):
    """帖子标题里片名是不是独立出现（前后不挨汉字、后面不是续集编号）。单文件分享靠它决定信不信。"""
    core = _norm(title or "")
    t = _norm_t(item.get("t") or "")
    i = t.find(core) if core else -1
    if i < 0:
        return False
    nxt = t[i + len(core):i + len(core) + 1]
    return not _cjk(nxt) and not _cjk(t[i - 1:i] if i else "") \
        and not _sequel(t[i + len(core):], core)


def _pretty(n):
    return "%.1fGB" % (n / 1073741824.0) if n >= 1073741824 else "%.0fMB" % (n / 1048576.0)


# ---------------------------------------------------------------- 对外

# ---------------------------------------------------------------- 对外

# 片名 -> 转存成功过的分享（sid, pwd）。「下一集」再进来时先试它，省掉
# candidates() 那一串分享站的搜索（实测 5~15 秒，还会因为测速站点 403 拖时间）。
_SID_CACHE = {}
_EP_FILE = re.compile(r"^\s*第\s*0*(\d{1,3})\s*[集话]")   # 「剧名 第NN集」剧名后有空格


def _recent_dirs(days=0):
    """
    当前年份下本服务创建的日期目录（新 -> 旧），当天排第一。

    用户 2026-12-03 要求在整个 /2026 下找：只要当年转存过，不论隔了多久、
    跨了几个月都直接播，不再受「最近 7 天」限制。days > 0 时仍可只取前 N 个。
    只认 /年/月/日 严格形状且日期可解析的目录，网盘其他目录一律不进。
    默认清理保留 7 天，所以正常情况下这里也只有几天，不会逐个扫几百个目录。
    """
    today = save_dir().rstrip("/")
    year = today[1:5]
    found = []
    try:
        for y in _list("/"):
            if not y.get("isdir") or (y.get("server_filename") or "") != year:
                continue
            for m in _list(y["path"]):
                if not m.get("isdir") or not re.match(r"^\d{2}$", m.get("server_filename") or ""):
                    continue
                for d in _list(m["path"]):
                    p = (d.get("path") or "").rstrip("/")
                    if not d.get("isdir") or p > today or not _DATE_DIR.match(p):
                        continue
                    try:
                        time.strptime(p[1:], "%Y/%m/%d")
                    except ValueError:
                        continue
                    found.append(p)
    except Exception:
        pass
    found.sort(reverse=True)
    rest = [p for p in found if p != today]
    days = int(days or 0)
    return [today] + (rest[:days - 1] if days > 0 else rest)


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
            if r["ok"]:
                _tf_prune(targets)          # 目录没了，索引里指向它的记录也没用了
        except Exception as e:
            r["ok"] = False
            r["msg"] = str(e)
    print("[baidu] 清理：保留 %d 天，过期目录 %d 个，空壳 %d 个%s%s"
          % (r["keep_days"], len(dirs), len(shells), "（预览）" if dry else "",
             ("，已删 %d 个" % r["deleted"]) if r["deleted"] else ""))
    return r


def _local_hit(title, ep, series):
    """
    当前年份的目录里已经有这部片/这一集，就直接返回它，不再碰分享链接。

    剧集：一部剧一个文件夹 /2026/12/03/狂飙/，里面是 第NN集.ext（老版本平铺在
    日期目录里的「剧名 第NN集.ext」也认）。整套转存之后每一集都在网盘里了，
    换集根本不需要再搜分享、再列分享、再转存。
    电影：只认文件名（去扩展名）正好等于片名的，避免「沙丘」误匹配「沙丘2」。
    找不到返回 None，交给正常流程。
    """
    if not title:
        return None
    base = _safe(title)
    coll_base, coll_no = _collection_part(title)

    def pick_eps(have):
        have.sort(key=lambda t: (t[0], t[1].get("size") or 0))
        w = ep if ep > 0 else have[0][0]
        for no, x in have:
            if no == w:
                return x
        return None

    try:
        for d in _recent_dirs():
            ls = _list(d)
            if series is not False:
                # 新布局：<日期>/剧名/第NN集.ext
                for x in ls:
                    if x.get("isdir") and _same_show(x.get("server_filename"), title):
                        eps = _eps_in(x["path"])
                        hit = pick_eps(eps) if eps else None
                        if hit is not None:
                            return hit
                # 老布局：平铺的「剧名 第NN集.ext」
                have = []
                for x in ls:
                    n = x.get("server_filename") or ""
                    if x.get("isdir") or not n.startswith(base):
                        continue
                    m = _EP_FILE.search(n[len(base):])
                    if m:
                        have.append((int(m.group(1)), x))
                if have:
                    hit = pick_eps(have)
                    if hit is not None:
                        return hit
            if series is not True:
                for x in ls:
                    nm = (x.get("server_filename") or "").rsplit(".", 1)[0]
                    if not x.get("isdir") and (nm == title or _same_show(nm, title)):
                        return x
                # 系列电影合集：<日期>/终结者/终结者3.mp4。只认完整片名，
                # 不把同名剧集文件夹里的「第03集」误当成某系列第 3 部电影。
                if coll_no:
                    for x in ls:
                        if not x.get("isdir") or _norm(x.get("server_filename")) != _norm(coll_base):
                            continue
                        try:
                            inside = _list(x["path"])
                        except Exception:
                            continue
                        for g in inside:
                            if not g.get("isdir") and \
                                    (g.get("server_filename") or "").rsplit(".", 1)[0] == title:
                                return g
    except Exception as e:
        print("[baidu] 本地预检失败（忽略）: %s" % e)
    return None


def search(title, year=None, limit=1, max_probe=4, host="", ep=0, series=None, lean=False,
           aliases=None):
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
            # 先按片名搜聚合接口；一条候选都没有再换数字写法（长津湖二 -> 长津湖2），
            # 再拿别名（英文名/正式续集名）搜一次
            qterms = []
            for term in [title] + _query_variants(title) + list(aliases or []) + [_collection_part(title)[0]]:
                if term and term not in qterms:
                    qterms.append(term)
            got = []
            for term in qterms:
                try:
                    got = candidates(term)
                except Exception as e:
                    print("[baidu] 搜 %s 失败: %s" % (term, e))
                    got = []
                if got:
                    break
            for c in got:
                c["_query"] = term
                terms = [title] + [a for a in (aliases or []) if a] + [term]
                c["score"] = max([_rank(c, t) for t in terms] or [0])
                c["trust"] = any(_tight(c, t) for t in terms)
            got.sort(key=lambda x: -x["score"])
            cands.extend([c for c in got if c["score"] >= 20])
        if not cands:
            break
        c = cands.pop(0)
        probed += 1
        try:
            f = ensure(c["sid"], c["pwd"], ep, title, series=series, aliases=aliases,
                       trust=c.get("trust"))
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


def probe(title, aliases=None, limit=6):
    """
    只搜不转：看某个片名在聚合接口里能搜到哪些分享、每个分享里的视频哪些对得上片名。

    给排查「搜不到 / 搜错了」用（/bdapp/probe?wd=片名&alias=别名），不碰网盘。
    """
    res = []
    seen = set()
    qterms = []
    for term in [title] + _query_variants(title) + list(aliases or []) + [_collection_part(title)[0]]:
        if term and term not in qterms:
            qterms.append(term)
    for term in qterms:
        for c in candidates(term):
            if c["sid"] in seen:
                continue
            seen.add(c["sid"])
            c["_query"] = term
            terms = [title] + [a for a in (aliases or []) if a] + [term]
            c["score"] = max([_rank(c, t) for t in terms] or [0])
            c["trust"] = any(_tight(c, t) for t in terms)
            res.append(c)
        if res:
            break
    res.sort(key=lambda x: -x["score"])
    out = []
    for c in res[:limit]:
        row = {"sid": c["sid"], "score": c["score"], "pwd": c.get("pwd") or "",
               "trust": bool(c.get("trust")), "title": c["blob"][:60].replace("\n", " ")}
        try:
            shareid, uk, ck = _share_ctx(c["sid"], c["pwd"])
            files = _share_videos(shareid, uk, ck)
            keep = _accept(files, title, aliases, None, row["trust"])
            row["videos"] = len(files)
            row["hit"] = [((f.get("path") or "").rsplit("/", 1)[-1])[:60] for f in keep[:6]]
            row["ok"] = bool(keep)
        except Exception as e:
            row["error"] = str(e)[:80]
        out.append(row)
    return out


# ---------------------------------------------------------------- 有声书 / 播客
#
# 音源只在**用户自己的网盘**里。2026-12-03 实测：聚合站搜「单田芳」「郭德纲 相声」
# 「有声小说」全是 0 候选（那几个站只收影视）。YouTube 抽音频那条路已按用户要求移除
# （单集 900 秒上限、27KB/s，一本长书放不动），听书改走随身听书 App（com.wang.ssts）。
# 所以这里只做三件事：找到书、按顺序列集、记住听到哪儿。
AUDIO_EXT = (".mp3", ".m4a", ".aac", ".flac", ".wav", ".ogg", ".opus", ".m4b", ".ape", ".wma")
PROGRESS_FILE = os.path.join(DIR, "audio_progress.json")
_NAT = re.compile(r"(\d+)")
_LIB = {"at": 0.0, "v": None}
_LIB_LOCK = threading.Lock()


def _is_audio(name):
    return (name or "").lower().endswith(AUDIO_EXT)


def _nat_key(name):
    """
    自然排序：第2集 要排在 第10集 前面。

    纯字符串排序会排成 10、2、20、3，有声书一集一集听的时候顺序全乱。
    元组第一位区分「数字/非数字」，避免 int 和 str 直接比大小。
    """
    return [(0, int(t), "") if t.isdigit() else (1, 0, t) for t in _NAT.split(name or "")]


def _audio_files(path, depth=2, cap=500):
    """目录里的音频文件（默认往下两层：「书/第一部/001.mp3」这种结构很常见）。"""
    out = []

    def walk(p, lvl):
        if len(out) >= cap:
            return
        try:
            ls = _list(p)
        except Exception as e:
            print("[audio] 列目录失败 %s: %s" % (p, e))
            return
        for x in ls:
            if len(out) >= cap:
                return
            if x.get("isdir"):
                if lvl < depth:
                    walk(x.get("path") or p, lvl + 1)
                continue
            if _is_audio(x.get("server_filename")):
                out.append(x)

    walk(path, 0)
    out.sort(key=lambda x: _nat_key(x.get("server_filename") or ""))
    return out


def _audio_roots():
    """可能放书的目录：根目录下的文件夹（跳过本服务自己的日期目录和 apps）。"""
    out = []
    try:
        for x in _list("/"):
            if not x.get("isdir"):
                continue
            nm = x.get("server_filename") or ""
            if re.match(r"^\d{4}$", nm) or nm in ("apps", "OpenClaw_Backups"):
                continue
            out.append(x)
    except Exception as e:
        print("[audio] 列根目录失败: %s" % e)
    return out


def audio_find(keyword, cap=500):
    """
    按书名找音频 -> (书名, [音频文件])，找不到返回 (None, [])。

    顺序：根目录里名字对得上的文件夹 → 根目录平铺的音频 → 书库型目录
    （有声书/听书/评书/相声/播客/音频）。只扫一层，不做全盘递归。
    """
    kw = _norm(keyword)
    books = _audio_roots()
    for x in books:
        nm = x.get("server_filename") or ""
        if kw and (_same_show(nm, keyword) or kw in _norm(nm)):
            files = _audio_files(x.get("path"), cap=cap)
            if files:
                return nm, files
    try:
        flat = [x for x in _list("/")
                if not x.get("isdir") and _is_audio(x.get("server_filename"))]
    except Exception:
        flat = []
    if kw:
        flat = [x for x in flat if kw in _norm(x.get("server_filename"))]
    if flat:
        flat.sort(key=lambda x: _nat_key(x.get("server_filename") or ""))
        return "根目录音频", flat
    if not kw:
        for x in books:
            nm = x.get("server_filename") or ""
            if any(k in nm for k in ("有声", "听书", "评书", "相声", "播客", "音频", "书")):
                files = _audio_files(x.get("path"), cap=cap)
                if files:
                    return nm, files
    return None, []


def audio_lib(limit=30, ttl=600):
    """
    网盘里能听的书（书名 / 集数 / 大小）。根目录有几十个文件夹，逐个列一遍要十几秒，
    所以结果缓存 10 分钟 —— 问「有什么书」不会每次都把网盘翻一遍。
    """
    with _LIB_LOCK:
        if _LIB["v"] is not None and time.time() - _LIB["at"] < ttl:
            return _LIB["v"]
    out = []
    for x in _audio_roots():
        files = _audio_files(x.get("path"), depth=2, cap=200)
        if files:
            out.append({"book": x.get("server_filename"), "path": x.get("path"),
                        "count": len(files),
                        "size": sum((f.get("size") or 0) for f in files)})
        if len(out) >= limit:
            break
    out.sort(key=lambda b: -b["count"])
    with _LIB_LOCK:
        _LIB["v"] = out
        _LIB["at"] = time.time()
    return out


_pg = {"d": None}
_pg_lock = threading.Lock()


def _pg_load():
    if _pg["d"] is None:
        try:
            _pg["d"] = json.load(open(PROGRESS_FILE, encoding="utf-8"))
        except Exception:
            _pg["d"] = {"last": "", "books": {}}
    return _pg["d"]


def audio_progress(book="", pos=None, name=""):
    """
    读写听书进度。book 为空时返回「上次在听的那本」。

    pos 传了就是写：说话的人正在听，每 15 秒报一次当前位置；下次说「继续听」
    从这儿接着放。只留 pos/name/at，不存整条队列。
    """
    with _pg_lock:
        st = _pg_load()
        if book and pos is not None:
            st.setdefault("books", {})[book] = {
                "pos": max(0, int(pos)), "name": name or "", "at": time.time()}
            st["last"] = book
            try:
                tmp = PROGRESS_FILE + ".tmp"
                with open(tmp, "w", encoding="utf-8") as f:
                    json.dump(st, f, ensure_ascii=False, indent=1)
                os.replace(tmp, PROGRESS_FILE)
            except Exception as e:
                print("[audio] 进度写入失败: %s" % e)
        b = book or st.get("last") or ""
        ent = (st.get("books") or {}).get(b) or {}
        return {"book": b, "pos": ent.get("pos") or 0, "name": ent.get("name") or "",
                "at": ent.get("at") or 0}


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
