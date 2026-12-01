#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
采集站分片代理

为什么需要
----------
采集站的 m3u8 分片是「一片一条连接」。同一条片实测：

    每片新建 TLS 连接    1.0 ~ 1.7 秒
    复用长连接           0.20 ~ 0.38 秒

而一条分片只播 2~3 秒。nPlayer 串行拉取，握手就吃掉一半时间，
码率 1.2Mbps、带宽其实有 2.6Mbps（2 倍余量），照样一卡一卡。

这里做三件事：
1. 长连接复用 —— 按 host 每线程保留一条连接，省掉每片的握手
2. 分片落盘缓存 —— 第二次看、拖进度条回看都不用重下
3. 顺序预取 —— 请求第 N 片时后台把 N+1..N+4 一起拉下来

顺带解决自签证书：不少采集站的分片域名是自签证书，播放器（Android 严格
校验）直接拒绝，表现就是「此文件不可播放」。服务端忽略校验就能拉，把这类
源救回来。

对外
----
register(urls) -> pid          注册一份分片列表
seg(pid, i, rng="") -> (status, headers, bytes)
"""

import hashlib
import http.client
import os
import ssl
import threading
import time
import urllib.parse
from concurrent.futures import ThreadPoolExecutor

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0 Safari/537.36")

_TLS = ssl.create_default_context()
_TLS.check_hostname = False
_TLS.verify_mode = ssl.CERT_NONE

HERE = os.path.dirname(os.path.abspath(__file__))
CACHE_DIR = os.path.join(HERE, "hls_cache")
CACHE_MAX = 3 * 1024 ** 3          # 3GB 上限
PREFETCH = 4                       # 往后预取几片

_TL = threading.local()            # 已不用，留着免得改漏的地方报错
_pools_lock = threading.Lock()
_pls = {}                          # pid -> (注册时刻, [urls])
_pls_lock = threading.Lock()
_inflight = set()                  # 正在拉的分片 key，防重复
_inflight_lock = threading.Lock()
_pool = ThreadPoolExecutor(max_workers=3, thread_name_prefix="hlspf")
_stats = {"hit": 0, "miss": 0, "bytes": 0}
_disk_mb = 0.0


# ---------------------------------------------------------------- 连接池
#
# 不能用 threading.local：movie_service 是 ThreadingHTTPServer，一个请求一个
# 线程，线程一换连接就白建，等于没复用（第一版就栽在这，实测还是 1.4s/片）。
# 改成「空闲连接池」：请求线程借一条，用完还回去，别的线程接着用。

_idle = {}
_idle_lock = threading.Lock()
MAX_IDLE = 8


def _acquire(u, timeout=25):
    key = (u.scheme, u.hostname, u.port)
    with _idle_lock:
        lst = _idle.get(key)
        if lst:
            return lst.pop(), key
    if u.scheme == "https":
        c = http.client.HTTPSConnection(u.hostname, u.port or 443,
                                        timeout=timeout, context=_TLS)
    else:
        c = http.client.HTTPConnection(u.hostname, u.port or 80, timeout=timeout)
    return c, key


def _release(key, c):
    with _idle_lock:
        lst = _idle.setdefault(key, [])
        if len(lst) < MAX_IDLE:
            lst.append(c)
            return
    try:
        c.close()
    except Exception:
        pass


def _drop(key, c):
    if c is not None:
        try:
            c.close()
        except Exception:
            pass


def _get(url, rng="", timeout=25, cap=16 * 1024 * 1024):
    """
    拉一个地址，走复用连接。连接已经被对端关掉就换一条重试。

    @return (status, headers, bytes)
    """
    u = urllib.parse.urlparse(url)
    path = (u.path or "/") + (("?" + u.query) if u.query else "")
    h = {"User-Agent": UA, "Accept": "*/*",
         "Referer": "%s://%s/" % (u.scheme, u.netloc)}
    if rng:
        h["Range"] = rng
    last = None
    for i in range(2):
        c, key = _acquire(u, timeout)
        try:
            c.request("GET", path, headers=h)
            r = c.getresponse()
            body = r.read(cap)
            hdrs = dict(r.getheaders())
            if r.will_close:
                _drop(key, c)
            else:
                _release(key, c)
            return r.status, hdrs, body
        except Exception as e:
            last = e
            _drop(key, c)
            if i:
                raise
    raise last


# ---------------------------------------------------------------- 缓存

def _kpath(url):
    k = hashlib.sha1(url.encode("utf-8", "replace")).hexdigest()
    return os.path.join(CACHE_DIR, k[:2], k)


def _cget(url):
    p = _kpath(url)
    try:
        st = os.stat(p)
        if st.st_size > 0:
            with open(p, "rb") as f:
                return f.read()
    except OSError:
        pass
    return None


def _cput(url, body):
    if not body:
        return
    p = _kpath(url)
    try:
        os.makedirs(os.path.dirname(p), exist_ok=True)
        tmp = p + ".%d.tmp" % threading.get_ident()
        with open(tmp, "wb") as f:
            f.write(body)
        os.replace(tmp, p)
        _stats["bytes"] += len(body)
    except OSError:
        pass


def _sweep():
    """超过上限就按最近访问时间删最旧的；顺便记一下磁盘占用。"""
    global _disk_mb
    try:
        files = []
        total = 0
        for root, _, names in os.walk(CACHE_DIR):
            for n in names:
                p = os.path.join(root, n)
                try:
                    st = os.stat(p)
                except OSError:
                    continue
                total += st.st_size
                files.append((st.st_mtime, st.st_size, p))
        _disk_mb = round(total / 1048576.0, 1)
        if total <= CACHE_MAX:
            return
        files.sort()
        for mt, sz, p in files:
            try:
                os.remove(p)
                total -= sz
            except OSError:
                pass
            if total <= CACHE_MAX * 0.8:
                break
        _disk_mb = round(total / 1048576.0, 1)
    except Exception:
        pass


def _sweeper():
    while True:
        time.sleep(600)
        _sweep()


threading.Thread(target=_sweeper, name="hlssweep", daemon=True).start()
_sweep()


# ---------------------------------------------------------------- 播放列表

def register(urls):
    """把一份分片列表登记到内存，返回短 id。播放器只带 id+序号来取。"""
    pid = hashlib.sha1(("|".join(urls[:2]) + str(time.time())).encode()).hexdigest()[:12]
    now = time.time()
    with _pls_lock:
        _pls[pid] = (now, urls)
        if len(_pls) > 40:                 # 只留最近的，旧的直接丢
            for k in sorted(_pls, key=lambda x: _pls[x][0])[:len(_pls) - 40]:
                _pls.pop(k, None)
    return pid


def seg_urls(pid):
    with _pls_lock:
        hit = _pls.get(pid)
    return hit[1] if hit else None


# ---------------------------------------------------------------- 预取

def _prefetch(pid, start, n=PREFETCH):
    urls = seg_urls(pid)
    if not urls:
        return
    for i in range(start, min(start + n, len(urls))):
        u = urls[i]
        k = hashlib.sha1(u.encode("utf-8", "replace")).hexdigest()
        if os.path.exists(_kpath(u)):
            continue
        with _inflight_lock:
            if k in _inflight:
                continue
            _inflight.add(k)
        try:
            _pool.submit(_fill, u, k)
        except Exception:
            with _inflight_lock:
                _inflight.discard(k)


def _fill(url, k):
    try:
        if os.path.exists(_kpath(url)):
            return
        st, _, body = _get(url, timeout=25)
        if st == 200 and body:
            _cput(url, body)
            with _inflight_lock:
                _inflight.discard(k)
    except Exception:
        with _inflight_lock:
            _inflight.discard(k)
    finally:
        with _inflight_lock:
            _inflight.discard(k)


# ---------------------------------------------------------------- 对外

def seg(pid, i, rng=""):
    """
    取第 i 片。

    Range 请求不进缓存（拖进度条时一次只取几 KB，缓存反而浪费磁盘）。
    """
    urls = seg_urls(pid)
    if not urls:
        raise ValueError("播放列表已过期，重新点一次")
    if i < 0 or i >= len(urls):
        raise ValueError("分片序号越界 %d/%d" % (i, len(urls)))
    u = urls[i]

    if rng:
        st, hdrs, body = _get(u, rng=rng, timeout=25)
        _prefetch(pid, i + 1, 1)
        return st, hdrs, body

    body = _cget(u)
    if body is not None:
        _stats["hit"] += 1
        _prefetch(pid, i + 1)               # 命中也要往后预取
        return 200, {"Content-Type": "video/mp2t"}, body

    _stats["miss"] += 1
    st, hdrs, body = _get(u, timeout=25)
    if st == 200 and body:
        _cput(u, body)
    _prefetch(pid, i + 1)
    hdrs.pop("Content-Encoding", None)
    hdrs.pop("Transfer-Encoding", None)
    return st, hdrs, body


def stats():
    return dict(_stats, playlists=len(_pls), cache_mb=_disk_mb)
