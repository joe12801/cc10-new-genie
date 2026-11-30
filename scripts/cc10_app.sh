#!/system/bin/sh
# Start CC10 assistant app at boot (backup to BOOT_COMPLETED receiver)
sleep 45
am start-foreground-service -n com.cc10.assistant/.AssistantService >/dev/null 2>&1