#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
影视源体检：给 78 个采集接口打分，挑出真正好用的。

为什么要有这个
--------------
源清单是网上公开汇总的，好坏差距极大：有的常年 403、有的搜什么都能返回一堆
不相干的新剧（标题对不上，播出去就是错片）。靠人工试几个词判断不了，所以
这里用一批固定关键词跑全量，按「能不能用 / 快不快 / 搜得准不准」打分。

用法
----
python pick_sources.py              # 打分并打印排名
python pick_sources.py --write 18   # 把前 18 名写进 movie_sources.json 的 allow
"""
import json
import os
import sys
import time
from concurrent.futures import ThreadPoolExecutor, as_completed

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import movie_service as ms   # noqa: E402

# 评测用的关键词：既有常年热门的，也有冷门老片。冷门词能筛掉
# 那些「不管搜什么都返回最新入库剧集」的源。
KEYWORDS = ["英雄", "战狼", "流浪地球", "让子弹飞", "大明王朝1566"]


def evaluate(s):
    name = s.get("name") or s.get("base", "?")
    ok = 0            # 有关键词返回了结果
    exact = 0         # 命中：标题与关键词完全一致
    items_total = 0
    lat_sum = 0.0
    lat_max = 0.0
    err = ""
    links = 0         # 带 m3u8/mp4 直链的条数
    for kw in KEYWORDS:
        t0 = time.time()
        try:
            items = ms.query_source(s, kw)
        except Exception as e:
            items = []
            err = str(e)[:60]
        dt = time.time() - t0
        lat_sum += dt
        lat_max = max(lat_max, dt)
        if items:
            ok += 1
            items_total += len(items)
            for it in items:
                if (it.get("name") or "").strip() == kw:
                    exact += 1
                for ep in it.get("episodes", []):
                    u = ep.get("url", "")
                    if "m3u8" in u or u.endswith(".mp4"):
                        links += 1
                        break
    n = len(KEYWORDS)
    latency = lat_sum / n
    # 评分：能搜到（50%）+ 搜得准（30%）+ 快（20%）
    s_ok = ok / n
    s_exact = min(exact / n, 1.0)
    s_speed = max(0.0, 1.0 - latency / 6.0)
    score = 0.5 * s_ok + 0.3 * s_exact + 0.2 * s_speed
    return {
        "name": name,
        "base": s.get("base", ""),
        "score": round(score, 3),
        "ok": ok,
        "exact": exact,
        "items": items_total,
        "links": links,
        "latency": round(latency, 2),
        "max_latency": round(lat_max, 2),
        "err": err,
    }


def main():
    conf = ms.load_conf()
    srcs = ms.all_sources(conf)
    print("评测 %d 个源，关键词 %d 个，请稍候……\n" % (len(srcs), len(KEYWORDS)))
    rows = []
    ex = ThreadPoolExecutor(max_workers=16)
    futs = {ex.submit(evaluate, s): s for s in srcs}
    done = 0
    for fu in as_completed(futs):
        done += 1
        try:
            rows.append(fu.result())
        except Exception as e:
            print("  ! %s" % e)
        sys.stdout.write("\r  进度 %d/%d" % (done, len(srcs)))
        sys.stdout.flush()
    ex.shutdown(wait=False)
    print("\n")

    rows.sort(key=lambda r: (-r["score"], -r["exact"], r["latency"]))
    print("%-4s %-14s %6s %4s %5s %6s %6s %7s" %
          ("#", "源", "分数", "命中", "精确", "条数", "延迟", "最长"))
    print("-" * 62)
    for i, r in enumerate(rows, 1):
        print("%-4d %-14s %6.3f %4d %5d %6d %6.1f %7.1f %s" %
              (i, r["name"][:14], r["score"], r["ok"], r["exact"],
               r["items"], r["latency"], r["max_latency"],
               ("✗ " + r["err"]) if r["ok"] == 0 else ""))

    if "--write" in sys.argv:
        idx = sys.argv.index("--write")
        try:
            top = int(sys.argv[idx + 1])
        except Exception:
            top = 18
        picked = [r["name"] for r in rows[:top] if r["score"] > 0]
        p = os.path.join(HERE, "movie_sources.json")
        with open(p, encoding="utf-8") as f:
            c = json.load(f)
        c["allow"] = picked
        c["max_sources"] = len(picked)
        with open(p, "w", encoding="utf-8") as f:
            json.dump(c, f, ensure_ascii=False, indent=2)
            f.write("\n")
        print("\n已写入 %s：allow=%d 个，max_sources=%d" % (p, len(picked), len(picked)))
        print("、".join(picked))


if __name__ == "__main__":
    main()
