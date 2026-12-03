#!/system/bin/sh
# CC10 助手 ROOT 永久静默（每次开机由 Magisk 以 root 执行，不经过 su 授权流程）
#
# 2026-12-03：断电重启后又弹授权。查下来是 magisk.db 在断电瞬间没写回闪存，
# 开机读到的是旧状态（uid=10019 policy=1 拒绝 + logging/notification=1），
# 助手自己的 su 请求全被拒绝，App 内部的 ensureRootQuiet() 也因此修不了自己。
# 所以校正必须放在 Magisk 的 service.d 里：它是 root 上下文，直接改数据库即可。
#
# 两个坑（都踩过）：
#   1. policies 表没有 package_name 列，按包名 UPDATE 会直接 SQL 报错，只能按 uid。
#   2. 绝对不要 `am force-stop com.topjohnwu.magisk`：它会把 magiskd 一起杀掉，
#      之后整机 su 全部失败（No daemon is currently running），只能 root 重启守护进程。

# 等包管理器就绪，拿到助手当前 uid（覆盖安装可能变）
i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 60 ]; do
  sleep 2
  i=$((i + 1))
done

UID=$(pm list packages -U com.cc10.assistant 2>/dev/null | head -1 | sed 's/.*uid://')
[ -z "$UID" ] && UID=10019

# 永久允许 + 不记录日志 + 不弹提示；没有记录就补一条，免去第一次人工点授权
magisk --sqlite "UPDATE policies SET policy=2, logging=0, notification=0, until=0 WHERE uid=$UID;"
magisk --sqlite "INSERT OR IGNORE INTO policies (uid, policy, until, logging, notification) VALUES ($UID, 2, 0, 0, 0);"
# 其它 App 也不许弹提示拉起管理器（授权与否保持原样）
magisk --sqlite "UPDATE policies SET logging=0, notification=0;"

# 关键：立刻落盘。否则下次断电又回到旧状态，问题重演
sync

exit 0
