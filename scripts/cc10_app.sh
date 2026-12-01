#!/system/bin/sh
# CC10 assistant 开机自启 + 常驻守护（Magisk service.d）
#
# 两个职责：
# 1. App 挂掉时重新拉起（LMK 在内存紧张时经常杀它）
# 2. 维护音频流状态：保证 Muted 标记为 false、音量为 1
#
# 第 2 点至关重要：天猫精灵的 Key_AGUI_MMI_WAKEUP 会用「设备是否静音」
# 来判断能不能唤醒。而 setStreamVolume(stream, 0) 会留下 Muted=true 标记，
# 之后即使把音量改回去也不会自动清除 —— 一旦为 true 就永久拒绝唤醒。
# 所以必须保证：音量恒为 1（不是 0），且 Muted 恒为 false。

sleep 40

# 音量锁在 1：能压住精灵播报，又不触发「设备静音」判定。
# media volume 走 AudioService 实时生效，比 settings put 可靠
# （settings put 只落持久化存储，未必立刻改到当前音量）。
# 1=SYSTEM 2=RING 3=MUSIC 4=ALARM 5=NOTIFICATION 9=TTS
# 注意跳过 4(ALARM)：那是我们播回复用的通道，不能压。
lock_volume() {
  media volume --stream 1 --set 1 > /dev/null 2>&1
  media volume --stream 2 --set 1 > /dev/null 2>&1
  media volume --stream 3 --set 1 > /dev/null 2>&1
  media volume --stream 5 --set 1 > /dev/null 2>&1
  media volume --stream 9 --set 1 > /dev/null 2>&1
}

# 拉起 App
start_app() {
  am start-foreground-service -n com.cc10.assistant/.AssistantService > /dev/null 2>&1
}

# 首轮：最多重试 10 次，等系统组件就绪
i=0
while [ $i -lt 10 ]
do
  pidof com.cc10.assistant > /dev/null 2>&1 && break
  start_app
  sleep 6
  i=`expr $i + 1`
done

lock_volume

# 常驻守护：每 20 秒检查一次，App 不在就拉起
while true
do
  pidof com.cc10.assistant > /dev/null 2>&1 || start_app
  sleep 20
done