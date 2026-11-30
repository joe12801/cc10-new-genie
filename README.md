# cc10-new-genie

把闲置的**天猫精灵 CC10**（AILABS_S3 / 联发科 MT8167 / Android 8.1 / armeabi-v7a）改造成接入**自定义大模型**的语音助手：保留原厂「天猫精灵」硬件唤醒词与云端 ASR，回答由你自己的 OpenAI 兼容大模型生成，edge-tts 朗读。原厂 genie 被静音，不会抢话。

## 效果

喊「天猫精灵，给我讲个笑话」→ 原厂唤醒 + 云端识别 → 你的大模型生成回答 → edge-tts 朗读。genie 全程不出声。

## 架构

```
天猫精灵硬件唤醒 + 云端ASR
        │  (root 读 logcat: NativeClientCallback finish=1 asr=...)
        ▼
助手 App (com.cc10.assistant, 前台服务)
        │  HTTP POST /v1/chat/completions  (enable_thinking=false)
        ▼
OpenAI 兼容大模型 (局域网服务器)
        │  回答文本
        ▼
edge-tts 服务 (GET /tts?text=...&voice=zh-CN-XiaoxiaoNeural)
        │  mp3
        ▼
MediaPlayer 播放 —— 走 STREAM_ALARM（闹钟流）
```

## ⚠️ 关键坑：音频流音量绑定

MT8167 把 **`STREAM_TTS`（genie 播报）和 `STREAM_MUSIC` 等的扬声器音量绑在一起**。
直接静音 genie（`setStreamVolume(STREAM_TTS, 0)`）会**连助手回复一起静音**。

**破解**：助手回复改走 **`STREAM_ALARM`（闹钟流）**，它的扬声器音量独立。
- genie 组（TTS/MUSIC/NOTIFICATION/…）持续置 0 → genie 哑巴
- `STREAM_ALARM` 置 80 → 助手回复正常响

App 内 `startMuteLoop()` 每 3 秒重置 genie 组为 0（genie 会自行恢复音量），播放用 `MediaPlayer.setAudioStreamType(STREAM_ALARM)`。

## 目录

```
app/                     安卓助手 App（纯 Java，无 native 依赖）
  src/com/cc10/assistant/
    AssistantService.java   核心：logcat 截 ASR + LLM + edge-tts + 闹钟流播放 + genie 静音
    MainActivity.java       状态页 + 测试按钮
    AsrReceiver.java        广播接收（可选外部触发）
    BootReceiver.java       开机自启
  AndroidManifest.xml
  build.sh               手动打包脚本（javac + d8 + aapt2 + apksigner，无需 Gradle）
server/
  tts_server.py          edge-tts HTTP 服务（/tts），部署在常开服务器
scripts/
  cc10_app.sh            Magisk service.d：开机启动助手
  wireless-adb.sh        Magisk service.d：开机保留无线 adb (5555)
boot/
  init.cc10root.rc       注入 boot ramdisk 的开机解锁 adb 脚本
  boot_inspect.py        解析 Android boot 镜像 / 列出 ramdisk
  boot_repack.py         往 boot 注入 init.cc10root.rc 并重打包
config.example.json      配置模板（复制为 config.json 填入你的地址/密钥）
```

## 部署步骤

### 1. 解锁 adb（已 root 的机器）

CC10 原厂 adbd 被阿里定制锁定：`adb devices` 显示 device，但 `adb shell` 立即 `error: closed`。
开关是 `persist.sys.adb.enabled` 与标志文件 `/data/misc/adb/disabled`。

- 用 `boot/boot_repack.py` 把 `boot/init.cc10root.rc` 注入你的 Magisk boot 镜像，经 MTK BROM 刷回 boot 分区（参考 [cc10-mac-root](https://github.com/lumentinker/cc10-mac-root)，Windows 用 mtkclient + UsbDk）。
- 或已 root 时在设备终端执行：
  ```sh
  su
  rm -f /data/misc/adb/disabled
  setprop persist.sys.adb.enabled 1
  stop adbd && start adbd
  ```

### 2. 部署 edge-tts 服务（常开服务器）

```sh
python3 -m venv ~/voice/venv
~/voice/venv/bin/pip install edge-tts
~/voice/venv/bin/python server/tts_server.py 5050
# 开机自启：crontab -e 加
# @reboot cd ~/voice && nohup ./venv/bin/python tts_server.py 5050 > tts.log 2>&1 &
```

### 3. 编译安装助手 App

需要 JDK 17、Android build-tools（aapt2/d8/apksigner/zipalign）、platform android-27 的 android.jar。
编辑 `app/build.sh` 顶部路径后：

```sh
cd app && bash build.sh
adb install -r -t -g build/assistant.apk
```

> 老版本 adb 的 `install` 可能失效，可用会话式：
> `cmd package install-create -r -t -g` → `install-write -S <size> <sid> base -`（stdin 流式）→ `install-commit <sid>`。

### 4. 配置

```sh
cp config.example.json config.json   # 填入 llm_url / llm_key / tts_url
adb push config.json /data/data/com.cc10.assistant/files/config.json
```

App 用 root 读 logcat，需在 Magisk 中为该应用 uid 授权 root（或 `magisk --sqlite "INSERT OR REPLACE INTO policies (uid,policy,until,logging,notification) VALUES (<uid>,2,0,1,0)"`）。

### 5. 开机自启

把 `scripts/cc10_app.sh`、`scripts/wireless-adb.sh` 放到设备 `/data/adb/service.d/` 并 `chmod 755`。

## 调参

- 唤醒/识别灵敏度、回答风格：改 `config.json` 的 `system_prompt`。
- 音色：`tts_voice`（如 `zh-CN-YunxiNeural` 男声）。
- genie 静音重置周期：`AssistantService.startMuteLoop()` 的 `sleep`。

## 依赖与边界

- 需要一台常开服务器跑大模型 API 与 edge-tts（本项目两者都放同一台 NAS）。
- 唤醒词固定为「天猫精灵」（genie 云端 ASR 与其硬件唤醒词绑定，无法解耦）。
- 刷机有变砖/失保风险；`boot_repack.py` 只改 boot 分区，BROM 可救。

## 致谢

- [lumentinker/cc10-mac-root](https://github.com/lumentinker/cc10-mac-root) — CC10 root / adb 解锁方案与 `init.cc10root.rc`
- [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) — 语音引擎（本项目最终用 genie 云端 ASR，sherpa 用于前期唤醒词验证）
- [edge-tts](https://github.com/rany2/edge-tts) — 微软云端 TTS