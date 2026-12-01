#!/usr/bin/env python3
# 天气 HTTP 服务（给 CC10 助手用）
# GET /weather?city=北京       -> JSON
# GET /weather                 -> 用 DEFAULT_CITY
# 数据源：open-meteo（免费、无需 key）
import json, sys, time, urllib.parse, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DEFAULT_CITY = "北京"
CACHE_TTL = 600  # 天气缓存 10 分钟
GEO_TTL = 86400  # 城市坐标缓存 1 天

WMO = {
    0: "晴", 1: "晴间多云", 2: "多云", 3: "阴",
    45: "有雾", 48: "雾凇",
    51: "小毛毛雨", 53: "毛毛雨", 55: "大毛毛雨",
    56: "冻毛毛雨", 57: "强冻毛毛雨",
    61: "小雨", 63: "中雨", 65: "大雨",
    66: "冻雨", 67: "强冻雨",
    71: "小雪", 73: "中雪", 75: "大雪", 77: "雪粒",
    80: "阵雨", 81: "强阵雨", 82: "暴雨",
    85: "小阵雪", 86: "大阵雪",
    95: "雷阵雨", 96: "雷阵雨伴小冰雹", 99: "雷阵雨伴大冰雹",
}

_geo_cache = {}   # city -> (lat, lon, 标准名, 上级)
_wx_cache = {}    # city -> (ts, data)


def http_get(url, timeout=8):
    req = urllib.request.Request(url, headers={"User-Agent": "cc10-assistant/1.0"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def geocode(city):
    """中文城市名 -> 经纬度。命中缓存直接返回。"""
    if city in _geo_cache:
        return _geo_cache[city]
    u = ("https://geocoding-api.open-meteo.com/v1/search?name="
         + urllib.parse.quote(city) + "&count=1&language=zh&format=json")
    j = http_get(u)
    results = j.get("results") or []
    if not results:
        return None
    r = results[0]
    admin = r.get("admin1") or ""
    name = r.get("name") or city
    # 直辖市/同名词不重复拼接（如"北京市"+"北京"）
    if admin and admin != name and not admin.startswith(name):
        display = admin + name
    else:
        display = name
    info = (r["latitude"], r["longitude"], display, admin)
    _geo_cache[city] = info
    return info


def get_weather(city):
    now = time.time()
    hit = _wx_cache.get(city)
    if hit and now - hit[0] < CACHE_TTL:
        return hit[1]

    geo = geocode(city)
    if not geo:
        return {"ok": False, "error": "not_found", "city": city}
    lat, lon, display, _admin = geo

    u = (f"https://api.open-meteo.com/v1/forecast?latitude={lat}&longitude={lon}"
         "&current=temperature_2m,relative_humidity_2m,apparent_temperature,"
         "precipitation,weather_code,wind_speed_10m"
         "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max"
         "&timezone=Asia%2FShanghai&forecast_days=3&language=zh")
    j = http_get(u)

    cur = j.get("current", {})
    daily = j.get("daily", {})
    code = cur.get("weather_code", -1)
    desc = WMO.get(code, "未知")

    days = []
    dates = daily.get("time", [])
    for i in range(min(3, len(dates))):
        dc = (daily.get("weather_code") or [None])[i]
        days.append({
            "date": dates[i],
            "desc": WMO.get(dc, "未知"),
            "high": (daily.get("temperature_2m_max") or [None])[i],
            "low": (daily.get("temperature_2m_min") or [None])[i],
            "rain_prob": (daily.get("precipitation_probability_max") or [None])[i],
        })

    data = {
        "ok": True,
        "city": display,
        "now": {
            "temp": cur.get("temperature_2m"),
            "feels": cur.get("apparent_temperature"),
            "humidity": cur.get("relative_humidity_2m"),
            "desc": desc,
            "wind": cur.get("wind_speed_10m"),
            "precip": cur.get("precipitation"),
        },
        "days": days,
    }
    _wx_cache[city] = (now, data)
    return data


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        sys.stderr.write("[weather] " + (a[0] % a[1:]) + "\n")

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        if u.path not in ("/weather", "/"):
            self.send_response(404); self.end_headers(); return
        q = urllib.parse.parse_qs(u.query)
        city = (q.get("city", [DEFAULT_CITY])[0] or "").strip() or DEFAULT_CITY
        try:
            data = get_weather(city)
            body = json.dumps(data, ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except Exception as e:
            body = json.dumps({"ok": False, "error": str(e)}, ensure_ascii=False).encode("utf-8")
            self.send_response(500)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 5051
    print(f"weather on 0.0.0.0:{port}", flush=True)
    ThreadingHTTPServer(("0.0.0.0", port), H).serve_forever()