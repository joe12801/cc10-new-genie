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

App 内 `startMuteLoop()` 每 **120ms** 重置 genie 组为 0（genie 每次播报前会自行把音量调回去，轮询周期就是漏音窗口），播放用 `MediaPlayer.setAudioStreamType(STREAM_ALARM)`。

> 2026-12-01 补充实测：`setStreamVolume(stream, 0, 0)` **不会**给该流打 `Muted=true` 标记（dumpsys 里仍是 `Muted: false`），
> 因此把 genie 组压到 0 不会触发「设备禁止唤醒」。之前误判为必须留 1，是当年用了 `setStreamMute()` 造成的。
> 若某天唤醒异常，把 `config.json` 的 `genie_volume` 改成 1 即可回滚，无需重新打包。

### 音量怎么调（实体键为什么没用）

硬件音量键在**后台播放**时改的是 `STREAM_MUSIC`，而这条流被我们压成 0 用来封精灵，所以按实体键等于没反应
（Service 拿不到按键事件，`setVolumeControlStream` 只对 Activity 有效）。**电视全屏播放时例外** ——
`TvActivity` 里设了 `setVolumeControlStream(STREAM_ALARM)`，那时实体键是好的。

所以音量统一走语音，改的是我们自己的 `STREAM_ALARM`：

| 说法 | 效果 |
|---|---|
| 声音小一点 / 小声点 / 太吵了 | 减 10 |
| 声音大一点 / 大点声 | 加 10 |
| 声音小很多 / 太大 | 减 20 |
| 音量调到 60 / 音量 60 | 直接设，范围 3~100 |
| 音量最大 / 音量最小 | 100 / 3 |

调完播报「音量 N」，并写回 `config.json` 的 `alarm_volume`（同时写一份 `files/alarm_vol.txt`，
防止 config.json 被 root 改属主后应用写不进去）。配置里的 `alarm_volume` 也当作开机默认值。

**唯一例外：看视频期间**。nPlayer 这类第三方播放器只认 `STREAM_MUSIC`，而这条流平时是 0，
所以 `handleMovie()` 会设 `musicUnlockUntil`（4 小时），静音循环在这段时间内把整组流恢复到
`max(alarm_volume, 50)`，官方音量也一起放开。说「停止」或「再见」会立刻清零并重新压回去。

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

## 说「再见」= 退下（静默模式）

说「再见 / 拜拜 / 晚安 / 退下 / 歇着 / 关闭监听 / 别听了」：

1. 立即停掉正在放的音乐和电视
2. 回一句「好的，我先退下了」
3. 进入 **30 分钟静默**（`config.json` 的 `goodbye_minutes` 可改）

静默期间**一个字都不出**：不播唤醒应答音、不处理任何指令、不接话。半夜的误唤醒也不会突然「我在」。

恢复方式：

- 静默期内连喊两声「天猫精灵」（8 秒内）→ 播「我在」，恢复
- 或说「醒醒 / 起来 / 别睡了 / 取消 / 恢复」→ 直接恢复
- 或等 30 分钟自动恢复

> **做不到的事**：这套是应用层静默，麦克风并没有真的关。真正的闭麦是设备顶部的静音键（硬件）或断电，
> App 没有关麦权限 —— 系统里没有可用的麦克风静音接口，`persist.sys.audio.ali_mic_mute`
> 只有 `factorytest` 在引用，改了也不影响已经打开的 AWB 录音通道。

## 调参

- 唤醒/识别灵敏度、回答风格：改 `config.json` 的 `system_prompt`。
- 音色：`tts_voice`（如 `zh-CN-YunxiNeural` 男声）。
- genie 静音重置周期：`AssistantService.startMuteLoop()` 的 `sleep`。

## 多轮对话

聊天带上下文记忆：`chatHistory` 保存最近 12 条消息（约 6 轮），每次连同系统提示一起发给大模型。

- 仅聊天累积历史；点歌/播放控制不污染上下文。
- 闲聊超过 5 分钟自动清空历史。
- 说「换个话题 / 重新开始 / 清除记忆 / 忘记之前」手动重置。

## 唤醒应答（本地「我在」）

genie 自己的「我在」被静音后，唤醒会没有声音反馈。App 监听 logcat 中 `VadStateMachine` 的
`dirty=天猫精灵`，一旦检测到唤醒词就用 `SoundPool` 立即播放本地 `wake.wav`（「我在」），走 `STREAM_ALARM`，低延迟。

- 音频资产：`app/wake.wav`（16kHz 单声道，edge-tts 生成「我在」后 ffmpeg 转 WAV）。
- 部署时推到设备：`adb push app/wake.wav /data/data/com.cc10.assistant/files/wake.wav`。
- 每次唤醒只应答一次（`wakeAcked` 去重），识别到完整查询后复位。

## 音乐播放（对接 MeowMusicServer）

对接 [MeowMusicServer-multisource](https://github.com/joe12801/MeowMusicServer-multisource)（局域网多音源音乐服务器），语音点歌：

| 说法 | 行为 |
|---|---|
| 「我想听周杰伦的晴天」 | 大模型解析出 song/singer → `GET /stream_pcm?song=&singer=` 取 `audio_url` → 播放 |
| 「我想听周杰伦的歌单」 | 大模型列出该歌手 10 首代表作歌名 → 逐首 `/stream_pcm` 连播 |
| 「播放我喜欢的」 | 带设备 token 调 `/api/user/playlists` 取「我喜欢」歌单连播 |
| 「下一首 / 上一首 / 暂停 / 继续播放 / 停止」 | 播放控制 |

- 音乐与 TTS 都走独立的 `STREAM_ALARM`，不受 genie 静音影响。
- 聊天时自动暂停音乐，回答完毕恢复。
- 单曲无需鉴权；歌单/收藏需要在 `config.json` 填 `music_token`（MeowMusicServer 的设备 token，见其 `devices.json` 或网页端绑定设备后 `/api/esp32/sync`）。
- 意图解析用大模型输出 JSON（`type=song/playlist/favorite`），点歌单时由大模型直接生成歌名列表，绕开服务器搜索接口。

## 电影点播（对接 movie_service.py）

音乐有 MeowMusicServer 负责「歌名 → 地址」，电影没有对应服务，所以 PC 上另跑一个聚合服务：

```
server/movie_service.py   端口 8897
  GET /search?wd=英雄      聚合搜索，返回 JSON（多条结果 + m3u8 直链）
  GET /play?wd=英雄&i=0    302 到第 i 条直链
  GET /health              出口地区 + 源可用性
```

| 说法 | 行为 |
|---|---|
| 「我想看电影流浪地球」 | 搜片 → 取第一条直链 → 全屏播放 |
| 「我想看让子弹飞」 | 同上（不含「电影」二字也认） |
| 「我要流浪地球」 | 同上（连「看」都没有也认，见下一节） |
| 「暂停 / 继续 / 停止」 | 控制当前电影 |

- 源清单来自 `movie_sources.json` 的 `remote_list`（远程 JSON，自动缓存到 `movie_sources_cache.json`），`allow` 是白名单。
- **出口地区很关键**：多数影视源封境外 IP（403 `The region has been denied`）。服务启动时探测出口，境外才启用白名单，国内放开全部源。
- 播放优先用内置 `TvActivity`（能语音暂停）；若硬解失败（MT8167 吃不下 H.264 High@5.1 这类参数），自动转交 nPlayer 软解。
- **视频期间要放开 `STREAM_MUSIC`**：这条流平时被压成 0 封精灵，nPlayer 只认它，不放开就是「有画面没声音」。
  解锁窗口是「搜索/起播这 2 分钟 + 内置播放器处于电影模式期间」，关掉播放器立刻恢复静音；
  交给 nPlayer 时才续 3 小时。以前是无条件放开 4 小时，片看完了精灵的声音全漏出来。

## 官方影视技能抢播（说「我要流浪地球」弹出优酷）

原厂云端会把「我要流浪地球」判定成点播，直接起 `com.youku.iot`：

```
START u0 {act=android.intent.action.VIEW
          dat=ykiot://yingshi_detail?id=efcdfcb66fd346f9b2a9&from=com.alibaba.ailabs.genie.launcher
          cmp=com.youku.iot/com.youku.tv.detailV2.YkiotDetailActivity}
```

它的音量被我们压成 0（听不见），但**画面照弹**，而且优酷没登录过就一直停在用户协议页。
两层处理：

1. **卸载（用户 0）** —— 从根上不弹：`scripts/block-youku.sh`（`cmd package uninstall --user 0 com.youku.iot`）。
   APK 仍在 `/data/app`，随时可用 `scripts/restore-youku.sh` 装回来。
2. **App 内拦截兜底** —— `startLogcatReader()` 额外盯 `ActivityManager:I` 的 `START u0` 行，命中
   `com.youku.iot` / `com.ailabs.youku.iot` / `cn.cmvideo.car.play` / `com.qiyi.video` 就：
   - `su -c am force-stop <pkg>` 立刻掐掉（即使包被卸了，AMS 也会先打这行 START，所以信号仍然可靠）
   - 用**刚才那句话**（`lastQuery`）改走我们自己的片源重新搜 —— 官方 Intent 里只有一个内容 id，拿不到片名，
     但它触发的前提就是「这句话被判定为点播」，所以复用原话即可
   - 顺手 `handleAbort++` + `stopSpeak()`，把正在念的大模型闲聊掐掉，避免它拖住点播

开关：`config.json` 的 `block_official_video`（默认 `true`）。


## 依赖与边界

- 需要一台常开服务器跑大模型 API 与 edge-tts（本项目两者都放同一台 NAS）。
- 唤醒词固定为「天猫精灵」（genie 云端 ASR 与其硬件唤醒词绑定，无法解耦）。
- 刷机有变砖/失保风险；`boot_repack.py` 只改 boot 分区，BROM 可救。

## 致谢

- [lumentinker/cc10-mac-root](https://github.com/lumentinker/cc10-mac-root) — CC10 root / adb 解锁方案与 `init.cc10root.rc`
- [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) — 语音引擎（本项目最终用 genie 云端 ASR，sherpa 用于前期唤醒词验证）
- [edge-tts](https://github.com/rany2/edge-tts) — 微软云端 TTS