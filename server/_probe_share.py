#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""临时实验：web API 直接转存到指定目录（绕开 bdpan 只认 /apps/bdpan 的限制）。"""
import json
import re
import sys
import urllib.parse
import urllib.request

import baidu_source as b

CK = {"v": b.cookie()}


def H():
    return {"User-Agent": b.UA_WEB, "Cookie": CK["v"],
            "Referer": "https://pan.baidu.com/disk/main"}


def get(url):
    req = urllib.request.Request(url, headers=H())
    with b._DIRECT.open(req, timeout=25) as r:
        return r.read().decode("utf-8", "replace")


def post(url, data):
    body = urllib.parse.urlencode(data).encode()
    h = H()
    h["Content-Type"] = "application/x-www-form-urlencoded"
    req = urllib.request.Request(url, data=body, headers=h)
    with b._DIRECT.open(req, timeout=25) as r:
        return r.read().decode("utf-8", "replace")


def verify(sid, pwd):
    """需要提取码的分享：先验码，换到 BDCLND 塞进 cookie。"""
    surl = sid[1:] if sid.startswith("1") else sid
    raw = post("https://pan.baidu.com/share/verify?surl=%s&t=%d&channel=chunlei"
               "&web=1&app_id=250528&clienttype=0" % (surl, 1700000000000), {"pwd": pwd})
    j = json.loads(raw)
    print("  verify errno=%s" % j.get("errno"))
    if j.get("errno") != 0:
        return False
    rk = j.get("randsk") or ""
    if rk:
        CK["v"] += "; BDCLND=" + urllib.parse.quote(rk)
    return True


def main():
    title = sys.argv[1] if len(sys.argv) > 1 else "三国演义"
    dest = sys.argv[2] if len(sys.argv) > 2 else b.save_dir()
    for c in b.candidates(title)[:3]:
        sid, pwd = c["sid"], c["pwd"]
        print("sid", sid, "pwd", pwd or "-")
        if pwd:
            CK["v"] = b.cookie()
            verify(sid, pwd)
        html = get("https://pan.baidu.com/s/" + sid)
        m = re.search(r'"share_uk":"(\d+)"', html)
        s = re.search(r'"shareid":(\d+)', html)
        if not (m and s):
            print("  解析失败 len=%d" % len(html))
            continue
        uk, shareid = m.group(1), s.group(1)
        raw = get("https://pan.baidu.com/share/list?uk=%s&shareid=%s&order=other&desc=1"
                  "&showempty=0&web=1&page=1&num=100&dir=%%2F" % (uk, shareid))
        j = json.loads(raw)
        print("  list errno=%s count=%s" % (j.get("errno"), len(j.get("list") or [])))
        if j.get("errno") != 0:
            print("  ", raw[:160])
            continue
        fs = [f for f in j["list"] if not f.get("isdir")]
        if not fs:
            print("  没有文件")
            continue
        f = fs[0]
        print("  target:", (f.get("server_filename") or "")[:40], (f.get("size") or 0) / 1048576.0, "MB")
        raw = post("https://pan.baidu.com/share/transfer?shareid=%s&from=%s&bdstoken=%s"
                   "&channel=chunlei&web=1&app_id=250528&clienttype=0"
                   % (shareid, uk, b.bdstoken()),
                   {"fsidlist": json.dumps([f["fs_id"]]), "path": dest})
        print("  transfer:", raw[:300])
        return


if __name__ == "__main__":
    main()
