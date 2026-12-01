#!/system/bin/sh
# CC10 assistant 开机自启（Magisk service.d）
# 带重试：开机阶段系统组件可能未就绪，单次启动容易失败

sleep 40

i=0
while [ $i -lt 10 ]
do
  pidof com.cc10.assistant > /dev/null 2>&1 && exit 0
  am start-foreground-service -n com.cc10.assistant/.AssistantService > /dev/null 2>&1
  sleep 6
  pidof com.cc10.assistant > /dev/null 2>&1 && sleep 3 && exit 0
  i=`expr $i + 1`
done