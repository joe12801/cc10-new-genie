#!/usr/bin/env python3
"""
广东台（荔枝网 gdtv.cn）官方直播地址服务。

背景
----
gdtv-api.gdtv.cn 返回的 playUrl 里那个 t_token 是无效的（直接拉会 403）。
浏览器真正播放用的是另一套 token：
  1. POST tcdn-api.itouchtv.cn/getParam 拿到 node
  2. 用 WebAssembly 里的算法对 (频道, node, 时间戳, 设备号) 签名，算出 t_token
  3. 拼成 https://tcdn.itouchtv.cn/live/<频道>.m3u8?t_token=<32位hex>-<签名>

签名逻辑在混淆的 wasm 里，逆推成本高且会随前端更新失效。
因此本服务用无头浏览器打开官方播放页，直接拦截它自己发出的 m3u8 请求地址 —— 拿到的一定是有效地址。

用法
----
  python3 gdtv_live.py 5099            # 启动 HTTP 服务
  GET /live                             -> 全部频道的 JSON
  GET /live/广东卫视                    -> 单个频道
  GET /m3u                              -> 可直接给播放器用的 m3u 播放列表
  GET /refresh                          -> 强制刷新 token

依赖：playwright（chromium），或本机已装 Chrome。
"""
import json
import os
import re
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PAGE = "https://www.gdtv.cn/tvChannelDetail/43"
CACHE_TTL = 180          # token 有效期短，3 分钟刷新一次
_cache = {"at": 0, "channels": [], "lock": threading.Lock()}
_last_error = ""


def _launch(pw):
    """优先用系统 Chrome，其次用 playwright 自带 chromium。"""
    for kw in ({"channel": "chrome"}, {"channel": "msedge"}, {}):
        try:
            return pw.chromium.launch(headless=True, args=[
                "--autoplay-policy=no-user-gesture-required",
                "--no-sandbox",
                "--disable-dev-shm-usage",
            ], **kw)
        except Exception:
            continue
    raise RuntimeError("no browser available")


def fetch_channels():
    """打开官方页面，收集每个频道实际使用的 m3u8 地址。"""
    global _last_error
    from playwright.sync_api import sync_playwright

    found = {}          # 频道代码 -> url
    names = {}          # 频道代码 -> 中文名
    with sync_playwright() as pw:
        browser = _launch(pw)
        try:
            page = browser.new_page()
            api_data = {}

            def on_resp(r):
                if "tvChannel?category=0" in r.url:
                    try:
                        api_data["list"] = r.json()
                    except Exception:
                        pass

            def on_req(r):
                m = re.search(r"tcdn\.itouchtv\.cn/live/([a-z0-9]+)\.m3u8\?t_token=", r.url)
                if m:
                    found[m.group(1)] = r.url

            page.on("response", on_resp)
            page.on("request", on_req)
            page.goto(PAGE, wait_until="networkidle", timeout=45000)
            time.sleep(6)

            # 页面只自动播第一个台，逐个点频道列表把其余台也触发一遍
            codes = []
            for item in api_data.get("list", []):
                codes.append(item.get("pk"))
            try:
                # 频道列表在左侧，用点击逐个切换
                items = page.query_selector_all("li, div[class*=channel], a[class*=channel]")
                for it in items[:30]:
                    try:
                        txt = (it.inner_text() or "").strip()
                        if txt and len(txt) <= 8:
                            it.click(timeout=800)
                            time.sleep(1.2)
                    except Exception:
                        continue
            except Exception:
                pass

            if api_data.get("list"):
                for item in api_data["list"]:
                    try:
                        pu = json.loads(item.get("playUrl") or "{}")
                    except Exception:
                        pu = {}
                    raw = pu.get("hd") or pu.get("sd") or ""
                    m = re.search(r"/live/([a-z0-9]+)\.m3u8", raw)
                    if m:
                        names[m.group(1)] = item.get("name", "")

            out = []
            for code, url in found.items():
                out.append({"code": code, "name": names.get(code, code), "url": url})
            # 名称补全：页面没抓到的按代码映射
            if not out:
                _last_error = "no stream url captured"
            return out
        finally:
            try:
                browser.close()
            except Exception:
                pass


def refresh(force=False):
    with _cache["lock"]:
        now = time.time()
        if not force and _cache["channels"] and now - _cache["at"] < CACHE_TTL:
            return _cache["channels"]
        try:
            ch = fetch_channels()
            if ch:
                _cache["channels"] = ch
                _cache["at"] = now
        except Exception as e:
            _last_error = str(e)
        return _cache["channels"]


def background_loop():
    while True:
        try:
            refresh(force=True)
        except Exception:
            pass
        time.sleep(CACHE_TTL)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, code, body, ctype="application/json; charset=utf-8"):
        if isinstance(body, str):
            body = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        try:
            self.wfile.write(body)
        except Exception:
            pass

    def do_GET(self):
        path = urllib.parse.unquote(self.path.split("?")[0])
        if path == "/refresh":
            ch = refresh(force=True)
            return self._send(200, json.dumps({"count": len(ch), "error": _last_error}, ensure_ascii=False))
        if path in ("/live", "/"):
            ch = refresh()
            return self._send(200, json.dumps({
                "updated": int(_cache["at"]),
                "ttl": CACHE_TTL,
                "error": _last_error,
                "channels": ch,
            }, ensure_ascii=False, indent=1))
        if path.startswith("/live/"):
            want = path[len("/live/"):]
            ch = refresh()
            for c in ch:
                if c["name"] == want or c["code"] == want:
                    return self._send(200, json.dumps(c, ensure_ascii=False))
            return self._send(404, json.dumps({"error": "channel not found", "want": want}, ensure_ascii=False))
        if path == "/m3u":
            ch = refresh()
            lines = ["#EXTM3U"]
            for c in ch:
                lines.append('#EXTINF:-1 tvg-name="%s" group-title="广东台",%s' % (c["name"], c["name"]))
                lines.append(c["url"])
            return self._send(200, "\n".join(lines) + "\n", "audio/x-mpegurl; charset=utf-8")
        self._send(404, json.dumps({"error": "not found"}))


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 5099
    t = threading.Thread(target=background_loop, daemon=True)
    t.start()
    print("gdtv live service on :%d" % port, flush=True)
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()


if __name__ == "__main__":
    main()