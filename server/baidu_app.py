#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
用 adb 控制电视上的百度网盘 App 播放

为什么不用 /bd.mp4 代理
----------------------
非会员只给 0.14MB/s，片码率 0.23MB/s，边下边放十几分钟必卡。而电视上装了
`com.baidu.netdisk.tv` 并且这个号是 SVIP —— 转存过去的文件在 App 里点开就是
满速播放、能拖进度、带字幕。所以只需要把「哪个文件」翻译成「屏幕上点哪里」。

路径形状
--------
转存落到 我的应用数据/bdpan/2026/12/02/<剧名>/01.mkv（bdpan CLI 只被授权
写这个应用目录，写不了根目录）。App 里从「全部文件」一路点进去，所以这里按
目录层级逐个 tap。

踩过的坑
--------
- 列表一屏 10 个（5 列 2 行），找不到要下滑；滑到头还没找到才是真没有
- 文件名在界面上是**截断**的（尾部 …），只能拿前 12 个字比
- 目录名和日期是**两个** text 节点，别把日期当目录名
- 点开视频先到详情页，得再点一次「播放」才真的播（见 play 里的确认步骤）
"""

import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

PKG = "com.baidu.netdisk.tv"
LAUNCH = PKG + "/com.baidu.netdisk.welcome.agreement.AgreementActivity"
ADB = os.environ.get("ADB_BIN") or "adb"
# USB 直连时是设备号，搬到服务器后是 192.168.2.230:5555 这种。留空 = 自动挑
# 第一个在线设备（见 _serial()），免得同一套代码在两台机器上改来改去。
SERIAL = os.environ.get("ADB_SERIAL", "")
# 设了就开机先 adb connect（无线调试），没连上再重试一次
REMOTE = os.environ.get("ADB_REMOTE", "")
# 盒子 IP 是 DHCP 分的，重启后会变（2026-12-17 从 .229 变成 .230），连不上就按候选挨个试
REMOTE_ALTS = [x.strip() for x in os.environ.get(
    "ADB_REMOTE_ALTS", "192.168.2.230:5555,192.168.2.229:5555").split(",") if x.strip()]

# pythonw 拉起的服务没有控制台，子进程默认会闪一个黑窗口
_NO_WINDOW = 0x08000000 if sys.platform == "win32" else 0

_DATE = re.compile(r"^\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}$")

_serial_cache = [None, 0.0]


def _raw(*args, timeout=30):
    """不指定设备号的裸 adb 调用（devices / connect 用）。"""
    try:
        r = subprocess.run([ADB] + list(args), capture_output=True, text=True,
                           encoding="utf-8", errors="replace", timeout=timeout,
                           creationflags=_NO_WINDOW)
        return (r.stdout or "") + (r.stderr or "")
    except Exception as e:
        return "ADB_ERROR " + str(e)


def _serial():
    """当前该用哪个设备号：环境变量 > 第一个在线设备 > 空（让 adb 自己选）。"""
    if SERIAL:
        return SERIAL
    now = time.time()
    if now - _serial_cache[1] < 5.0:      # 5 秒内不重复问 adb devices
        return _serial_cache[0] or ""
    out = _raw("devices")
    found = ""
    for line in out.splitlines()[1:]:
        p = line.split()
        if len(p) >= 2 and p[1] == "device":
            found = p[0]
            break
    _serial_cache[0] = found
    _serial_cache[1] = now
    return found


def _connect_box():
    """按 REMOTE + 候选地址依次 adb connect（盒子换了 IP 也能连上），返回连上的地址。"""
    seen = set()
    for addr in ([REMOTE] if REMOTE else []) + REMOTE_ALTS:
        if not addr or addr in seen:
            continue
        seen.add(addr)
        out = _raw("connect", addr, timeout=10)
        if "connected" in out and "cannot" not in out and "unable" not in out:
            _serial_cache[1] = 0.0          # 让 _serial 立刻重新列设备
            return addr
    return ""


def _adb(*args, timeout=40):
    if (REMOTE or REMOTE_ALTS) and not _serial_cache[0]:
        _connect_box()
    s = _serial()
    cmd = [ADB]
    if s:
        cmd += ["-s", s]
    cmd += list(args)
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                           errors="replace", timeout=timeout, creationflags=_NO_WINDOW)
        out = (r.stdout or "") + (r.stderr or "")
    except subprocess.TimeoutExpired:
        return "ADB_TIMEOUT"
    # 无线调试掉线：重连一次再报错，省得每次都要人肉处理
    if (REMOTE or REMOTE_ALTS) and ("device offline" in out or "no devices" in out or "not found" in out):
        _serial_cache[1] = 0.0
        _connect_box()
        s = _serial()
        cmd = [ADB] + (["-s", s] if s else []) + list(args)
        try:
            r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                               errors="replace", timeout=timeout, creationflags=_NO_WINDOW)
            out = (r.stdout or "") + (r.stderr or "")
        except subprocess.TimeoutExpired:
            return "ADB_TIMEOUT"
    return out


def _bounds(el):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", el.get("bounds") or "")
    return tuple(map(int, m.groups())) if m else None


class Nodes(list):
    """
    界面节点列表，附带原始 XML。

    为什么要带着 XML：`ui()` 给出的坐标是**父容器**的（不这么做就点不动卡片），
    但顶部面包屑「我的文件 > 2026 > 12」三段在同一个容器里，父坐标会被压成
    完全一样的框，只有 XML 里各自的 bounds 才能排出先后。`_header` 靠它判别
    当前到底在哪一层。
    """
    xml = ""


def ui(timeout=40):
    """
    当前界面的文字节点：[(text, x1, y1, x2, y2)]，已去掉日期行。

    坐标取的是**父容器**（整张卡片）的 bounds，不是文字自己的：这个 App 的
    条目是 RelativeLayout + TextView，TextView 不可点，点文字那一行（卡片顶部）
    屏幕不会响应；得点卡片正中才进得去。这个坑找了好久。
    """
    out = _adb("shell", "uiautomator dump /sdcard/b.xml >/dev/null 2>&1; cat /sdcard/b.xml",
               timeout=timeout)
    a = out.find("<hierarchy")
    xml = out[a:] if a >= 0 else ""
    nodes = Nodes()
    nodes.xml = xml
    if not xml:
        return nodes
    try:
        root = ET.fromstring(xml)
    except Exception:
        return nodes

    def walk(el, pb):
        b = _bounds(el)
        t = (el.get("text") or "").strip()
        if t and not _DATE.match(t):
            box = pb or b
            if box:
                nodes.append((t,) + box)
        for ch in el:
            walk(ch, b or pb)

    walk(root, None)
    return nodes


def _tap(node):
    x, y = (node[1] + node[3]) // 2, (node[2] + node[4]) // 2
    _adb("shell", "input tap %d %d" % (x, y))
    return [x, y]


def _activate(node):
    """
    点开列表里的一个卡片。

    这台机器上 `input tap` 对列表条目只是**挪焦点**，不会打开 —— 必须再补一个
    DPAD_CENTER(23) 才算点进去（电视 App 走焦点模型）。只 tap 的话表现是
    「点了没反应」，连着 tap 两次倒是能进，但慢一点焦点就丢了，时灵时不灵。
    """
    x, y = (node[1] + node[3]) // 2, (node[2] + node[4]) // 2
    _adb("shell", "input tap %d %d" % (x, y))
    time.sleep(0.7)
    _adb("shell", "input keyevent 23")
    return [x, y]


def _find(nodes, name):
    """按名字找节点：先精确，再前缀（界面会截断成「三国演义 1994…」）。"""
    want = (name or "").strip()
    if not want:
        return None
    pool = [n for n in nodes if not (120 <= n[2] <= 240 and n[1] < 200 and n[3] > 600)]
    for n in pool:
        if n[0] == want:
            return n
    for n in pool:
        t = n[0].replace("…", "").replace("...", "").strip()
        if not t:
            continue
        # 反向前缀（显示名比目标短）只对够长的文本放开：
        # 「全部」能匹配目标「全部文件」，但它是最近页的筛选项，点到它等于没点
        if t.startswith(want) or (len(t) >= 3 and want.startswith(t)):
            return n
    return None


def open_app(settle=7.0):
    """重启 App 到「全部文件」根目录，把节点读回来。"""
    _adb("shell", "am force-stop " + PKG)
    _adb("shell", "am start -n " + LAUNCH)
    time.sleep(settle)
    nodes = ui()
    if not nodes:
        time.sleep(3.0)
        nodes = ui()
    # 冷启动十次里有几次会弹 SVIP 收银台，把后面的点击全挡死
    nodes = _dismiss_upsell(nodes)
    # App 会记住上次停留的目录，一路退回根（面包屑只剩「我的文件」）。
    # 只在确实停在某个目录里时才按返回：不在文件列表页（面包屑为空，
    # 比如落在「最近」「会员」页）时返回键可能直接退出 App，
    # 这时该做的是点「全部文件」标签，交给下面那个循环处理。
    for _ in range(6):
        h = _header(nodes)
        if h == "我的文件" or h == "":
            break
        _back(nodes)
        time.sleep(1.0)
        nodes = _dismiss_upsell(ui())
    # 冷启动多半落在「推荐」页（首页一排海报）。这个页面标题栏同样写着
    # 「我的文件」，光看标题会误判成已经到位，于是后面直接开始点目录，
    # 而推荐页里根本没有那些目录 —— 这是「根目录找不到文件」的一大来源。
    # 文件列表的标志是「按修改时间排序」那一行，没有它就说明还在推荐页。
    for _ in range(3):
        if any(n[0] == "按修改时间排序" for n in nodes):
            break
        tab = _find(nodes, "全部文件")
        if not tab:
            break
        _tap(tab)
        time.sleep(3.0)
        nodes = _dismiss_upsell(ui())
    return refresh_list(nodes)


_RETAIN = ("狠心放弃", "残忍离开", "放弃优惠", "暂不续费", "以后再说")


def _cashier():
    """当前是不是停在收银台/续费页。"""
    out = _adb("shell", "dumpsys window | grep mCurrentFocus")
    return "cashier" in out.lower()


def _dismiss_upsell(nodes, rounds=6):
    """
    关掉 SVIP 续费页。

    实测这台机器冷启动百度网盘时会直接跳到 CashierActivity（收银台），
    点「返回」还会再弹一个「狠心放弃 / 继续续费」的挽留框。不处理的话
    后面每一次 tap 都点在付费页上，表现就是「目录进不去」——这个坑很隐蔽，
    因为失败信息完全看不出是被广告拦住了。

    判据只认 CashierActivity 和挽留框按钮本身，**不能按「续费/SVIP」这种词
    判断**：首页横幅就写着「续费SVIP 继续尊享98项特权」，按词判会把正常
    首页当成广告页，一路把返回键按穿。
    """
    for _ in range(rounds):
        dialogs = [n for n in nodes if n[0] in _RETAIN]
        if not _cashier() and not dialogs:
            return nodes
        if dialogs:
            _tap(dialogs[0])              # 挽留框用普通 tap，别补 DPAD_CENTER
        else:
            _adb("shell", "input keyevent 4")   # 收银台是全屏 Activity，不吃滑动手势
        time.sleep(1.8)
        nodes = ui()
    return nodes


def enter(path, nodes=None, scrolls=4):
    """
    逐层进入目录。path 可以是 "/2026/12/02" 或 ["2026","12","02"]。
    返回最后一层的节点列表；中途失败返回 None。

    点击不可靠这是这个 App 的老毛病：点一下有时只是把焦点挪过去，有时界面
    还在加载，dump 出来还是上一层的列表。所以每次都「点 → 轮询确认面包屑
    最后一段变成目标名字」才算进去，没进去就再点一次（最多两次）。

    另一件必须做的事：**每层找目录之前先下拉刷新**。列表是缓存的，网盘接口
    新造出来的日期目录在 App 里根本看不见，不刷新就会一直「找不到 12」。
    """
    segs = [s for s in (path if isinstance(path, list) else path.split("/")) if s]
    if nodes is None:
        nodes = open_app()
    for seg in segs:
        ok = False
        for attempt in range(2):
            if not _find(nodes, seg):
                nodes = _dismiss_upsell(_refresh())
            hit = _find(nodes, seg)
            # 列表可能很长，上滑找
            for i in range(scrolls + 1):
                if hit:
                    break
                _adb("shell", "input swipe 640 620 640 220 260")
                time.sleep(1.4)
                nodes = _dismiss_upsell(ui())
                hit = _find(nodes, seg)
            if not hit:
                # 刚转存/刚改名的目录在 App 列表里要几十秒才出现（百度列表接口有缓存，
                # 实测 2026-12-03：建好改名后 20 秒内刷一次看不到，隔一分多钟就有了），
                # 多刷几轮再放弃
                for wait in (6, 10, 15):
                    time.sleep(wait)
                    nodes = _dismiss_upsell(_refresh())
                    hit = _find(nodes, seg)
                    for i in range(scrolls + 1):
                        if hit:
                            break
                        _adb("shell", "input swipe 640 620 640 220 260")
                        time.sleep(1.4)
                        nodes = _dismiss_upsell(ui())
                        hit = _find(nodes, seg)
                    if hit:
                        print("[bdapp] %s 隔了 %d 秒才在列表里出现" % (seg, wait))
                        break
            if not hit:
                print("[bdapp] 找不到 %s（当前目录 %s，列表 %s）"
                      % (seg, _header(nodes), _content(nodes)[:8]))
                return None
            _activate(hit)
            for w in range(5):
                time.sleep(1.5)
                nodes = _dismiss_upsell(ui())
                # 面包屑最后一段变成这个目录名 = 真的进去了
                h = _header(nodes)
                if h == seg or (h and len(seg) >= 3 and h.startswith(seg)):
                    ok = True
                    break
            if ok:
                # 进去后列表若还是空的（又是缓存），刷一次备好
                if not _content(nodes):
                    nodes = _dismiss_upsell(_refresh())
                break
        if not ok:
            print("[bdapp] %s 点了两次没进去（当前目录 %s）" % (seg, _header(nodes)))
            return None
    return nodes


def _kw(name):
    """文件名 -> 界面上能匹配到的片段（列表里长名字会被截断）。"""
    s = (name or "").strip().rsplit("/", 1)[-1]
    s = re.sub(r"\.[a-zA-Z0-9]{2,5}$", "", s)
    return re.sub(r"\s+", " ", s).strip()[:12]


_CHROME = {"会员", "最近", "全部文件", "动漫", "课程", "综艺", "电影", "搜索",
           "我的文件", "按修改时间排序", "收藏", "共享", "回收站"}


def _empty_list(nodes):
    """
    列表区一个条目都没有。

    重启后这个 App 会卡在这个状态：停在「我的文件」，但列表是空白 ——
    不报错、不转圈、连「找不到文件」的提示都没有，看着就是「卡住了」。
    切一下标签页（最近 → 全部文件）才会重新拉一次列表。
    """
    for t, x1, y1, x2, y2 in nodes:
        if y1 <= 260 or t in _CHROME or _DATE.match(t):
            continue
        if t.startswith("设备名称") or t.startswith("续费SVIP"):
            continue
        return False
    return True


def _refresh(wait=3.5):
    """
    下拉刷新当前列表。

    这个 App 的目录列表是**缓存**的：网盘接口刚建出来的目录、刚转存进来的
    文件，不刷新在 App 里就是不出现，而且它不会报错，只显示「该文件夹内
    没有TV支持格式文件」。2026-12-03 实测：API 明确列出了
    /2026/12/03/沙丘2.mp4（2234MB），App 进到 03 却是空的，下拉一次立刻
    出现。所以每一层找东西之前都先刷 —— 这比反复点重试有效得多。
    """
    _adb("shell", "input swipe 640 260 640 720 320")
    time.sleep(wait)
    return ui()


# 顶部标题栏/面包屑、底部标签栏这些不是列表内容
def _content(nodes):
    """列表里真正的内容项（排掉顶部 chrome、日期行、底部标签栏）。"""
    out = []
    for t, x1, y1, x2, y2 in nodes:
        if y1 < 250 or y1 > 700:
            continue
        if _DATE.match(t):
            continue
        out.append(t)
    return out


def refresh_list(nodes):
    """
    空列表就切标签页把列表催出来，顺手返回新的节点。

    只认「全部文件」这一页：面包屑是「我的文件」且列表区空白才算空。
    切走再切回来之后必须**回到文件列表**且非空才算恢复 ——
    以前切到「最近」那页，宫格本来就满，直接被当成恢复成功交了出去，
    后面在最近观看的宫格里找「2026」当然找不到，这就是「目录进不去」的真因
    （2026-12-03 排查一晚上，设备卡死只是把问题放大了）。
    """
    if _header(nodes) != "我的文件" or not _empty_list(nodes):
        return nodes
    for tab in ("最近", "全部文件"):
        t = _find(nodes, tab)
        if not t:
            continue
        _tap(t)
        time.sleep(2.2)
        nodes = ui()
        if _header(nodes) == "我的文件" and not _empty_list(nodes):
            print("[bdapp] 列表是空的，切到「%s」刷新后恢复" % tab)
            return nodes
    return nodes


def _header(nodes):
    """
    当前所在目录名 = 顶部面包屑的**最后一段**。

    顶部这一条是「我的文件 > 2026 > 12 > 03」，取最右边那个才是当前层。
    以前按父容器坐标取第一个，永远拿到「我的文件」，于是「有没有进到下一层」
    根本判不出来 —— 这就是反复出现「明明点进去了却说目录进不去」的根因。
    根目录时面包屑只有「我的文件」一段。

    判据：先找「我的文件」这个锚点（面包屑永远以它开头、且在最左边），
    它所在的那一行就是面包屑；整行按 x 排序取最后一个。
    以前只按 y 区间扫一行：「最近」页的筛选行「全部 / 最近观看 / 收藏 / 转存 / 上传」
    也落在这个区间，被当成了目录「上传」。不在文件列表页时返回空串。
    """
    xml = getattr(nodes, "xml", "")
    row = []
    if xml:
        try:
            root = ET.fromstring(xml)
        except Exception:
            root = None
        if root is not None:
            texts = []
            for el in root.iter("node"):
                t = (el.get("text") or "").strip()
                b = _bounds(el)
                if t and b:
                    texts.append((b, t))
            anchor = [b for b, t in texts if t == "我的文件" and b[0] < 150 and b[1] > 120]
            if anchor:
                _, ay1, _, _ = anchor[0]
                for (x1, y1, x2, _), t in texts:
                    # 同一行（y 容差 20px）；「按修改时间排序」也在这一行，靠 x1 排除掉
                    if abs(y1 - ay1) <= 20 and x1 < 800:
                        row.append((x1, t))
    if not row:
        return ""
    row.sort()
    return row[-1][1]


def _back(nodes=None):
    """
    后退一步，用 KEYCODE_BACK(4)。

    这台机器自带的「左边缘右滑 = 返回」由 systemui 的
    com.android.systemui.gesture.AccessibilityServiceGesture 实现，实测它会抛 NPE
    崩掉；崩了之后滑动毫无反应（只有返回键还好使）。用户 2026-12-03 决定放弃
    滑动手势，统一走返回键 —— 少一个变量，自动化也更好判断退到哪一层了。
    """
    _adb("shell", "input keyevent 4")
    return None


def _back_long():
    """
    长按返回键。

    实测 2026-12-03：网盘**播放页**（VideoPlayerActivity）短按返回只收起控制条，
    连按三次都还在播；**长按**返回才会真的退出播放器、回到文件列表（正好落在
    刚才点播的那个目录、焦点还在刚播的那一集上）。
    """
    _adb("shell", "input keyevent --longpress 4")
    return None


def _in_player(nodes):
    """播放页特征：几乎全是图标，文字节点很少。"""
    return len(nodes) < 6


def _give_up(msg):
    """
    播放流程半路失败：把网盘 App 关掉再返回。

    它卡在列表页转圈时会吃 88% CPU、160MB 内存，这台 1GB 内存的机器扛不住
    （2026-12-03 整机卡死就是它和 Magisk 泄漏进程叠加出来的）。
    失败后用户也没法在这个界面接着操作，留着没意义。
    """
    try:
        _stop_app()
    except Exception:
        pass
    return {"ok": False, "msg": msg}


SORT_BY_NAME = "按文件名排序"


def _sort_by_name(nodes):
    """
    把列表切成「按文件名排序」，返回新节点。

    标题行右边那个「按修改时间排序」是排序按钮，点开是四个选项（修改时间 /
    文件名 / 类型 / 大小）。整套转存落地顺序是乱的，按时间排第 N 集不知道在第
    几屏；剧集文件统一叫「第NN集」（放在剧名文件夹里），按名称排位置就可预测（play 按 pos 翻页）。
    已经是名称排序就什么都不做。
    """
    lab = [n for n in nodes if n[0].endswith("排序") and n[1] > 800]
    if not lab or lab[0][0] == SORT_BY_NAME:
        return nodes
    _tap(lab[0])
    time.sleep(1.5)
    m = ui()
    opt = _find(m, SORT_BY_NAME)
    if not opt:
        _adb("shell", "input keyevent 4")      # 菜单没出来，退回去别挡着
        return nodes
    _tap(opt)
    time.sleep(2.0)
    print("[bdapp] 列表切成按文件名排序")
    return ui()


def _top_text(nodes):
    """列表区最靠上的那个条目文字（按 y 再按 x 排），用来判断列表有没有翻到顶。"""
    items = [(n[2], n[1], n[0]) for n in nodes
             if 250 <= n[2] <= 700 and not _DATE.match(n[0]) and n[0] not in _CHROME]
    return min(items)[2] if items else ""


def _to_top(nodes, first):
    """
    把列表翻回最顶上。first 是目录里按名称排第一个的文件名；对得上就算到顶。
    为什么要翻到顶：后面的翻页（pos // 10 屏）是按「从顶上数」算的，播放页
    返回列表时 App 会停在刚才点的那个位置，不归零的话位置就全错位了。
    """
    key = (first or "").rsplit(".", 1)[0][:8]
    if not key:
        return nodes
    for _ in range(12):
        if _top_text(nodes).startswith(key):
            return nodes
        _adb("shell", "input swipe 640 220 640 620 260")
        time.sleep(0.9)
        nodes = _dismiss_upsell(ui())
    return nodes


def _quick_list(dir_path, first=""):
    """
    快速通道：网盘 App 已经开着、而且停在目标目录（或正在播这个目录里的文件），
    就不重启 App，直接回到它的列表页。条件不满足返回 None，由调用方走完整流程。

    完整流程（强停 → 冷启动 → 根目录一路点进 /2026/12/03）实测 40 秒以上；
    换一集时 App 明明就在那个目录里，按一次返回就回去了。
    注意调用方那边不能有别的前台窗口盖着网盘（助手的「正在找」等待页就是
    一个全屏 Activity，盖住后这里判不出来，会老老实实退回完整流程）。
    """
    f = _focus()
    if not f.startswith(PKG):
        return None
    segs = [s for s in dir_path.split("/") if s]
    if not segs:
        return None
    if "Player" in f or "Video" in f:
        _adb("shell", "input keyevent 4")      # 播放页按返回 = 回到刚才那个文件列表
        time.sleep(1.8)
    nodes = _dismiss_upsell(ui())
    if _header(nodes) != segs[-1]:
        return None
    print("[bdapp] 快速通道：网盘已停在 %s，不重启 App" % segs[-1])
    nodes = _to_top(nodes, first)
    nodes = _dismiss_upsell(_refresh())         # 整套转存还在后台落地，刷一下新集才看得见
    return _sort_by_name(nodes)


def play(dir_path, name, tries=4, pos=None, quick=True, first=""):
    """
    进去点开这个文件并开始播。

    pos：这个文件在目录里按名称排序的下标（0 起，由调用方从网盘接口算好）。
    给了就先直接翻到那一屏再找，84 集的目录不用从头一屏屏滑；没给就从头找。
    quick：先试快速通道（App 已停在目标目录就不重启），不行再走完整流程。
    first：目录里按名称排第一个的文件名，给快速通道判断「翻到顶了没」。

    @return {"ok": bool, "hit": 点到的文字, "msg": 失败原因}
    """
    kw = _kw(name)
    if not kw:
        return {"ok": False, "msg": "文件名为空"}
    ensure_audible()               # 功放重启后归零，先确认能出声
    nodes = _quick_list(dir_path, first) if quick else None
    if nodes is None:
        nodes = open_app()
        if not nodes:
            return _give_up("百度网盘 App 没起来")
        nodes = enter(dir_path, nodes)
        if nodes is None:
            return _give_up("目录进不去：%s" % dir_path)
        # 刚转存进来的文件同样受列表缓存影响，先刷一次再找
        nodes = _dismiss_upsell(_refresh())
        nodes = _sort_by_name(nodes)
    pages = min(12, pos // 10) if (pos is not None and pos >= 10) else 0
    for _ in range(pages):
        _adb("shell", "input swipe 640 620 640 220 260")
        time.sleep(1.0)
    if pages:
        nodes = _dismiss_upsell(ui())
    hit = _find(nodes, kw)
    for i in range(tries):
        if hit:
            break
        _adb("shell", "input swipe 640 620 640 220 260")
        time.sleep(1.4)
        nodes = _dismiss_upsell(ui())
        hit = _find(nodes, kw)
    # 往下没找到：可能是 App 的排序规则和我们算的位置差了一两屏，再往回翻几屏
    for i in range(3):
        if hit:
            break
        _adb("shell", "input swipe 640 220 640 620 260")
        time.sleep(1.4)
        nodes = _dismiss_upsell(ui())
        hit = _find(nodes, kw)
    if not hit:
        return _give_up("列表里没找到 %s" % kw)

    tap = _activate(hit)
    time.sleep(3.0)
    nodes = ui()
    # 详情页再点一次「播放」；有些文件直接进播放器，这时不该乱点
    if not _in_player(nodes):
        btn = _find(nodes, "播放")
        if btn:
            _activate(btn)
            time.sleep(2.5)
            nodes = ui()
    return {"ok": True, "hit": hit[0], "tap": tap, "playing": _in_player(nodes)}


def key(code):
    """遥控器键：4=返回 19=上 20=下 21=左 22=右 23=确定 85=播放暂停 24/25=音量"""
    _adb("shell", "input keyevent %s" % code)
    return {"ok": True}


def _focus():
    out = _adb("shell", "dumpsys window | grep mCurrentFocus")
    m = re.search(r"mCurrentFocus=.*?([A-Za-z0-9_.]+/[A-Za-z0-9_.]+)", out)
    return m.group(1) if m else ""


def _stop_app():
    """
    彻底关掉网盘 App：force-stop 两次，中间隔 1.5 秒。

    实测 2026-12-03：只 stop 一次的话，播放页在被收掉前会自己起一个 HomeActivity，
    AMS 已经 spawn 出新进程（logcat: Start proc ... for activity HomeActivity），
    结果旧进程死了、新进程留下（NetdiskService 自绑定，~90MB 常驻）。
    补第二次 stop 把这个新进程也收掉，实测之后不再复活。
    """
    for i in range(2):
        try:
            _adb("shell", "am force-stop " + PKG, timeout=15)
        except Exception:
            return
        if i == 0:
            time.sleep(1.5)


def exit_app(home=False):
    """
    退出百度网盘。

    home=True：只回桌面，App 留在后台（播放会停，但重进不用重新加载）
    home=False：force-stop，彻底关掉。用户在这台机器上滑不走（左侧那是电容
    触键，见 _back 的说明），所以留一个明确的出口。语音「退出网盘」也走这里。
    """
    if home:
        _adb("shell", "input keyevent 3")
    else:
        _stop_app()
    time.sleep(1.0)
    return {"ok": True, "home": bool(home), "focus": _focus()}


def back(max_steps=3):
    """
    返回上一步：只按返回键，**不关 App**。

    用户 2026-12-03：「我正在播余欢水，想返回百度网盘的文件夹，不是退出网盘」。
    以前语音里只有「退出」，一退就是 force-stop，播到一半想回列表看一眼再点
    下一集就没路走了。

    两层行为（都是 2026-12-03 实测出来的）：
    - 播放页（VideoPlayerActivity）：短按只收控制条，得**长按**才退出播放器、
      回到刚才点播的那个目录。播放器里还开着「选集」面板时，先短按一下把面板
      关掉再长按，免得长按被面板吃掉。
    - 文件列表页：短按一次就上一层目录（03 -> 12）。
    「我的文件」是根目录，在那按返回会直接 finish 掉 Activity，所以先看一眼，
    已经在根就不按。
    """
    max_steps = max(1, min(4, int(max_steps or 3)))
    focus = _focus()
    time.sleep(0.8)

    # ---- 播放页：短按收控制条 + 长按退播放器
    if "VideoPlayerActivity" in focus:
        _back()
        time.sleep(1.2)
        nodes = None
        for _ in range(2):
            _back_long()
            time.sleep(3.0)
            try:
                nodes = ui()
            except Exception:
                nodes = None
            if nodes is not None and _header(nodes):
                break
        at = _header(nodes) if nodes is not None else ""
        if at:
            return {"ok": True, "from": "player", "at": at, "focus": _focus()}
        # 长按也没退出来：退回首页，别把用户困在播放页
        try:
            _adb("shell", "am start -n %s/com.baidu.netdisk.home.HomeActivity" % PKG)
        except Exception:
            pass
        time.sleep(2.0)
        return {"ok": True, "from": "player", "at": _header(ui()), "focus": _focus()}

    # ---- 文件列表页：短按一层层往上
    try:
        nodes = ui()
    except Exception:
        nodes = None
    if nodes is None or not _header(nodes):
        return {"ok": False, "msg": "现在不在网盘的文件列表里"}
    if _header(nodes) == "我的文件":
        return {"ok": True, "from": "list", "steps": 0, "at": "我的文件",
                "msg": "已经在最上面一层了", "focus": _focus()}
    steps = 0
    prev = _header(nodes)
    at = prev
    for _ in range(max_steps):
        _back()
        steps += 1
        time.sleep(2.2)
        try:
            nodes = ui()
        except Exception:
            nodes = None
        at = _header(nodes) if nodes is not None else ""
        if at and at != prev:
            break       # 已经退到上一层了（「上一步」只退一层）
        if at == "我的文件":
            break
    return {"ok": True, "from": "list", "steps": steps, "at": at, "focus": _focus()}


# ---------------------------------------------------------------- 音量
#
# 这台机器的 Android 音量是**死的**：setStreamVolume 返回成功（EXIT=0）但索引
# 永远停在 0，音量键也推不动 —— AudioService 对固定音量输出直接忽略写入。
# 表现就是「播视频没声音，而且手动调不了」。
#
# 真正决定出声的是底层混音器上这一项：
#     Audio Amp Playback Volume    0 0      ← 功放增益，0..7 共 8 档
# 0 = 静音。所以不跟 AudioService 纠缠，直接写这个档位。

AMP = "Audio Amp Playback Volume"
AMP_MAX = 7
# 播放视频时的音量（百分比，按 8 档折算：30 -> 第 2 档）。
# 用户 2026-12-03：官方音箱默认就是 30，视频也统一到这个档位 —— 以前落在
# 第 5 档（70%），和精灵的语音一比明显太响。0 = 不动功放（退回老行为）。
PLAY_VOL = max(0, min(100, int(os.environ.get("BDAPP_PLAY_VOL", "30") or 0)))
_VOL_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "vol_state.json")


def _vol_state():
    try:
        with open(_VOL_FILE, "r") as f:
            return int(json.load(f).get("last") or 0)
    except Exception:
        return 0


def _vol_remember(level):
    if level <= 0:
        return
    try:
        with open(_VOL_FILE, "w") as f:
            json.dump({"last": int(level)}, f)
    except Exception:
        pass


def amp_get():
    """读当前功放档位（0..7），读不到返回 None。"""
    out = _adb("shell", "tinymix | grep '%s'" % AMP)
    m = re.search(re.escape(AMP) + r"\s+(\d+)", out)
    return int(m.group(1)) if m else None


def amp_set(level):
    level = max(0, min(AMP_MAX, int(level)))
    _adb("shell", "tinymix '%s' %d %d" % (AMP, level, level))
    if level > 0:
        _vol_remember(level)
    return amp_get()


def ensure_audible():
    """
    播放前把功放调到 PLAY_VOL（默认 30%）。

    以前只在功放为 0 时才恢复（功放档位是混音器状态，**关机/重启就归零**，
    表现是「昨天好好的，今天又没声音了」），其它时候保留用户调过的档位。
    现在按用户要求每次播放都固定到 30%，和官方音箱的默认音量对齐；
    播放中按音量键仍然可以临时调，下一部片子开始时再回到 30。
    PLAY_VOL=0 时退回老行为（只在 0 且从未调过时给 70%）。
    """
    if PLAY_VOL > 0:
        want = int(round(PLAY_VOL * AMP_MAX / 100.0))
        cur = amp_get()
        return cur if cur == want else amp_set(want)
    cur = amp_get()
    if cur == 0:
        return amp_set(_vol_state() or 5)
    return cur


def volume(pct=None):
    """
    读/写音量。pct 是 0..100 的百分比，按 8 档折算。

    只有 8 档，所以最小一步就是 1/7≈14%，听着会有点跳 —— 这是硬件上限，
    不是算法偷懒。
    """
    cur = amp_get()
    if pct is None:
        return {"amp": cur, "max": AMP_MAX,
                "pct": round(cur * 100.0 / AMP_MAX) if cur is not None else None}
    return {"amp": amp_set(int(round(float(pct) * AMP_MAX / 100.0))),
            "max": AMP_MAX, "pct": pct}


def vol_step(delta):
    """音量键用：在现有档位上加/减，夹在 0..7。"""
    return {"amp": amp_set((amp_get() or 0) + int(delta)), "max": AMP_MAX}


if __name__ == "__main__":
    import json

    args = sys.argv[1:]
    if not args:
        print(json.dumps([t for t, *_ in ui()][:20], ensure_ascii=False, indent=1))
    elif args[0] == "app":
        print(json.dumps([t for t, *_ in open_app()][:20], ensure_ascii=False, indent=1))
    elif args[0] == "enter":
        n = enter(args[1])
        print(json.dumps([t for t, *_ in (n or [])][:20], ensure_ascii=False, indent=1))
    elif args[0] == "play":
        print(json.dumps(play(args[1], args[2]), ensure_ascii=False, indent=1))
