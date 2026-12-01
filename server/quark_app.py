#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
用 adb 控制电视上的夸克网盘 App 播放

为什么不走 API 代理
------------------
夸克 API 给非会员的只有 480p 转码流，还要服务端代理分片（2 秒一片，容易卡）。
电视上装了 `com.quark.yun.tv` 之后完全没必要绕这一圈：**转存过去的文件会直接
出现在 App 的列表里**，点开就是 App 自己的播放器 —— 1080p、带字幕、能拖。

所以这条链路只做一件事：把「哪个文件」翻译成「屏幕上点哪里」。

流程
----
1. 强制重启 App（转存的新文件要重新加载才看得见）
2. uiautomator dump 读出列表里的文字和坐标
3. 按文件名前缀匹配到那一条，算出中心点，`input tap`
4. 找不到就下滑一屏再找（最多 4 屏）

注意
----
- 快应用的文本节点都带 `[C@1a784f` 这种前缀，匹配前必须剥掉
- 文件名在界面上是**截断显示**的，所以只用前 10 个字符去比
- clickable 全是 false，只能按坐标点，不能 performAction
"""

import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

PKG = "com.quark.yun.tv"
LAUNCH = PKG + "/com.extscreen.runtime.LauncherAlias"
ADB = "adb"

# 服务是 pythonw 拉起来的（没有控制台），子进程默认会自己新建一个黑窗口 ——
# 每 dump 一次闪一次，用户看着很烦。CREATE_NO_WINDOW 让它彻底不出现。
_NO_WINDOW = 0x08000000 if sys.platform == "win32" else 0

_noise = re.compile(r"^\[C@[0-9a-f]+\s*", re.I)


def _adb(*args, timeout=30):
    r = subprocess.run([ADB] + list(args), capture_output=True, text=True,
                       encoding="utf-8", errors="replace", timeout=timeout,
                       creationflags=_NO_WINDOW)
    return (r.stdout or "") + (r.stderr or "")


def _clean(t):
    """快应用把对象地址也拼进 text 了，剥掉才认得出文字。"""
    return _noise.sub("", t or "").strip()


def ui(timeout=30):
    """当前界面的文字节点：[(text, x1, y1, x2, y2)]"""
    out = _adb("shell", "uiautomator dump /sdcard/q.xml >/dev/null 2>&1; cat /sdcard/q.xml",
               timeout=timeout)
    a = out.find("<hierarchy")
    if a < 0:
        return []
    try:
        root = ET.fromstring(out[a:])
    except Exception:
        return []
    nodes = []
    for n in root.iter("node"):
        t = _clean(n.get("text") or "")
        if not t:
            continue
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds") or "")
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            if x2 > x1 and y2 > y1:
                nodes.append((t, x1, y1, x2, y2))
        else:
            nodes.append((t, 0, 0, 0, 0))
    return nodes


def foreground():
    return PKG in _adb("shell", "dumpsys window | grep mCurrentFocus")


def open_app(settle=4.0):
    """
    重启 App 到「全部文件」列表，把节点读回来（省一次 dump）。

    ui() 一次要 3~4 秒（每次都得拉起 uiautomator），所以这里不轮询 dump：
    先按经验等启动时间，读一次；再确认 tab。

    踩过的坑：冷启动有时停在「最近观看」（只有一两项），那里找不到刚转存的文件，
    必须先点回「全部文件」。「全部文件」页的特征是右上角有「仅视频 / 排序视图」。
    """
    _adb("shell", "am force-stop " + PKG)
    _adb("shell", "am start -n " + LAUNCH)
    time.sleep(settle)

    def on_all(nodes):
        return any(t in ("仅视频", "排序/视图") for t, *_ in nodes)

    nodes = ui()
    if not nodes:
        time.sleep(2.0)
        nodes = ui()
    if on_all(nodes):
        return nodes

    tab = next((n for n in nodes if n[0].strip() == "全部文件"), None)
    if tab:
        _adb("shell", "input tap %d %d" % ((tab[1] + tab[3]) // 2, (tab[2] + tab[4]) // 2))
        time.sleep(1.6)
        nodes = ui()
        if on_all(nodes):
            return nodes

    return nodes or None


def _kw(name):
    """
    文件名 -> 界面上的匹配词。

    转存是「单个文件」落到网盘根目录，所以名字里带 `目录/` 前缀的（_videos 拼的
    来源路径）必须先切掉，否则拿目录名去列表里找，永远找不到。
    界面上长文件名是截断显示的，所以只取前 14 个字符，并且去掉扩展名。
    """
    s = (name or "").strip().rsplit("/", 1)[-1]
    s = re.sub(r"\.[a-zA-Z0-9]{2,5}$", "", s)
    s = re.sub(r"\s+", " ", s).strip()
    return s[:14].lower()


def _match(nodes, kw):
    for n in nodes:
        t = n[0]
        if kw and kw in re.sub(r"\s+", " ", t).lower():
            return n
    return None


def _playing():
    """播放页几乎没有文字节点，用这个判断「点进去了」。"""
    return len(ui()) < 6


def play(name, tries=3):
    """
    在夸克 App 里点开这个名字的文件。

    @return {"ok": bool, "hit": 点到的文字, "playing": bool, "msg": 失败原因}
    """
    kw = _kw(name)
    if not kw:
        return {"ok": False, "msg": "文件名为空"}

    nodes = open_app()
    if nodes is None:
        return {"ok": False, "msg": "夸克 App 没有起来（或没登录）"}

    for i in range(tries):
        hit = _match(nodes, kw)
        if hit:
            t, x1, y1, x2, y2 = hit
            x, y = (x1 + x2) // 2, (y1 + y2) // 2
            if y < 60 or y > 780:      # 露在屏幕外一半的卡片点了也是错位
                _adb("shell", "input swipe 640 400 640 560 250")
                time.sleep(1.2)
                nodes = ui()
                continue
            _adb("shell", "input tap %d %d" % (x, y))
            time.sleep(2.5)
            # 不在这里再 dump 一次验证：那要 3~4 秒，而播放页本来就没有文字节点，
            # 点开的成功率远高于验证的价值。真没播，用户会再喊一次。
            return {"ok": True, "hit": t, "tap": [x, y]}
        # 一屏没有就往下翻。列表是网格，滑动比 DPAD 稳（DPAD 焦点会乱跳）
        _adb("shell", "input swipe 640 620 640 240 260")
        time.sleep(1.3)
        nodes = ui()

    return {"ok": False, "msg": "列表里没找到 %s（翻了 %d 屏）" % (kw, tries)}


def key(code):
    """给播放页发遥控器键：4=返回 20=下 21=左 22=右 23=确定 85=播放暂停"""
    _adb("shell", "input keyevent %s" % code)
    return {"ok": True}


if __name__ == "__main__":
    import json
    import sys

    if len(sys.argv) < 2:
        print(json.dumps({"foreground": foreground(),
                          "list": [t for t, *_ in ui()][:12]},
                         ensure_ascii=False, indent=1))
    elif sys.argv[1] == "list":
        for t, x1, y1, x2, y2 in ui():
            print("%-50s [%d,%d][%d,%d]" % (t[:50], x1, y1, x2, y2))
    else:
        print(json.dumps(play(sys.argv[1]), ensure_ascii=False, indent=1))
