#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
荔枝台（广东广播电视台）官方直播源刷新服务

背景
----
gdtv-api 返回的 playUrl 里的 t_token 不能直接用；浏览器里的播放器会通过
tcdn-api.itouchtv.cn/getParam 换来一个「<deviceHash>-<密文>-1」格式的 node，
拼成 https://tcdn.itouchtv.cn/live/<频道>.m3u8?t_token=<node> 才能播。
这个 node 是按频道绑定的，而且只有几分钟有效期（实测 4~8 分钟后 403）。

签名（x-itouchtv-ca-signature）由前端 wasm 生成，无法用纯 Python 复现，
所以这里常驻一个 Chrome，直接页面内取播放地址，再对外提供 m3u。

对外接口
--------
GET /live.m3u   —— 合并播放列表：官方源在前，公开源（NAS iptv-api）在后作为兜底
GET /health     —— 各频道地址的新鲜度

用法
----
python gdtv_service.py            # 前台运行
pythonw gdtv_service.py           # 无窗口运行
"""
import json
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# ---------------------------------------------------------------- 配置
PORT = 8898
# 需要刷新官方源的频道： (显示名, gdtv 频道 pk, 流路径)
CHANNELS = [
    ("广东卫视", 43, "gdws"),
    ("广东珠江", 44, "gdzj"),
    ("广东新闻", 45, "xwpd"),
    ("广东民生", 48, "gdgg"),
    ("广东体育", 47, "gdty"),
    ("大湾区卫视", 51, "nfws"),
    ("大湾区卫视（海外版）", 46, "gdgj"),
    ("广东影视", 53, "gdys"),
    ("4K超高清", 16, "gdzy"),
    ("广东少儿", 54, "gdse"),
    ("嘉佳卡通", 66, "jjkt"),
    ("南方购物", 42, "nfgw"),
    ("岭南戏曲", 15, "lnxq"),
    ("广东移动", 74, "ydpd"),
    ("广东台经典剧", 100, "lizhi"),
    ("纪录片", 94, "jilupian"),
    ("健康", 99, "health"),
    ("GRTN生活", 102, "life"),
]
REFRESH_SEC = 5        # 一轮刷完马上接着下一轮（有人看电视时）
IDLE_SEC = 300         # 5 分钟没人请求列表就停止刷新，完全不占 CPU
STALE_SEC = 100        # 超过 100 秒的地址不再写进列表（token 实测约 2 分钟失效）
PUBLIC_PLAYLIST = "http://192.168.2.221:8899/m3u"   # NAS 上的 iptv-api，作为兜底

# ---------------------------------------------------------------- 状态
cache = {}             # name -> {"url": str, "ts": float}
cache_lock = threading.Lock()
fail_count = {}        # name -> 连续失败次数
last_access = [0.0]    # 最近一次被请求列表的时间


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


# ---------------------------------------------------------------- 取流
def refresh_all(page, sink):
    """逐个频道打开播放页，拦截真正发出请求的 m3u8 地址"""
    for name, pk, path in CHANNELS:
        # 连续失败 3 次的台（不是直播流）跳过，别每轮都浪费时间
        if fail_count.get(name, 0) >= 3:
            continue
        sink.clear()
        url = None
        try:
            page.goto("https://www.gdtv.cn/tvChannelDetail/%d" % pk,
                      wait_until="domcontentloaded", timeout=30000)
        except Exception as e:
            log("[goto fail]", name, e)
        for _ in range(14):
            if sink:
                url = sink[0]
                break
            try:
                page.click("video", timeout=1200)
            except Exception:
                pass
            page.wait_for_timeout(1200)
        if url and "t_token=" in url:
            with cache_lock:
                cache[name] = {"url": url, "ts": time.time()}
            fail_count[name] = 0
            log("[ok]", name, url.split("t_token=")[0])
        else:
            fail_count[name] = fail_count.get(name, 0) + 1
            log("[fail]", name, "x%d" % fail_count[name])
        page.wait_for_timeout(300)


def refresher():
    from playwright.sync_api import sync_playwright
    sink = []

    def on_req(r):
        u = r.url
        if "tcdn.itouchtv.cn/live/" in u and ".m3u8" in u:
            if not sink:
                sink.append(u)

    while True:
        try:
            with sync_playwright() as p:
                browser = p.chromium.launch(
                    channel="chrome", headless=True,
                    args=["--autoplay-policy=no-user-gesture-required",
                          "--mute-audio"])
                page = browser.new_page()
                page.on("request", on_req)
                log("browser ready")
                while True:
                    # 没人看电视就不刷新，省 CPU
                    if time.time() - last_access[0] > IDLE_SEC:
                        if int(time.time()) % 30 == 0:
                            log("idle, waiting for a playlist request")
                        time.sleep(10)
                        continue
                    refresh_all(page, sink)
                    time.sleep(REFRESH_SEC)
        except Exception as e:
            log("[refresher restart]", e)
            time.sleep(10)


# ---------------------------------------------------------------- 播放列表
def official_entries():
    now = time.time()
    with cache_lock:
        snap = dict(cache)
    out = []
    for name, pk, path in CHANNELS:
        e = snap.get(name)
        if e and now - e["ts"] < STALE_SEC:
            out.append((name, e["url"]))
    return out


def public_entries():
    """从 NAS 的 iptv-api 取公开源，作为官方源的兜底"""
    try:
        req = urllib.request.Request(PUBLIC_PLAYLIST,
                                     headers={"User-Agent": "CC10Assistant/1.0"})
        body = urllib.request.urlopen(req, timeout=6).read().decode("utf-8", "ignore")
    except Exception as e:
        log("[public] fetch fail", e)
        return []
    out, pending = [], None
    for raw in body.splitlines():
        line = raw.strip()
        if not line:
            continue
        if line.startswith("#EXTINF"):
            name = None
            if 'tvg-name="' in line:
                i = line.index('tvg-name="') + 10
                e = line.index('"', i)
                name = line[i:e]
            if not name and "," in line:
                name = line.rsplit(",", 1)[1].strip()
            pending = name
        elif line.startswith("#"):
            continue
        elif pending and line.startswith("http"):
            out.append((pending, line))
            pending = None
    return out


def build_m3u():
    lines = ["#EXTM3U"]
    seen_channels = []
    for name, url in official_entries():
        lines.append('#EXTINF:-1 tvg-name="%s" group-title="卫视频道",%s' % (name, name))
        lines.append(url)
        seen_channels.append(name)
    for name, url in public_entries():
        lines.append('#EXTINF:-1 tvg-name="%s" group-title="公开源",%s' % (name, name))
        lines.append(url)
    return "\n".join(lines) + "\n"


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.startswith("/health"):
            now = time.time()
            with cache_lock:
                snap = {k: {"age": round(now - v["ts"], 1)} for k, v in cache.items()}
            body = json.dumps(snap, ensure_ascii=False).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path.startswith("/live.m3u") or self.path == "/":
            last_access[0] = time.time()   # 有人在看电视，唤醒刷新循环
            body = build_m3u().encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "audio/x-mpegurl; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        self.send_response(404)
        self.end_headers()

    def log_message(self, fmt, *args):
        pass


def main():
    t = threading.Thread(target=refresher, daemon=True)
    t.start()
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    log("serving on http://0.0.0.0:%d/live.m3u" % PORT)
    srv.serve_forever()


if __name__ == "__main__":
    main()
