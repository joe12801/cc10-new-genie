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
如果用 root 重建过 files 里的配置，除了 `chown -R u0_a19:u0_a19 .../files`，还必须
`restorecon -R .../files`；否则文件会留在 `system_data_file`，属主正确也仍被 SELinux 拒绝写入。

**唯一例外：看视频期间**。nPlayer 这类第三方播放器只认 `STREAM_MUSIC`，而这条流平时是 0，
所以 `handleMovie()` 会设 `musicUnlockUntil`（4 小时），静音循环在这段时间内把整组流恢复到
`max(alarm_volume, 50)`，官方音量也一起放开。说「停止」或「再见」会立刻清零并重新压回去。

## 精简版 `lite/`（包名 `com.cc10.xiaozhi`，独立的小智 App）

上面那套是「原厂天猫精灵当唤醒/ASR + 大模型」的完整版。**精简版**是另起炉灶的独立 App：
默认 **Porcupine 英文唤醒「Hey Google」**（Android 版补丁库 + AAR 自带 Android ppn；可用 `xz_wake_engine=sherpa` 一键回退旧的 sherpa-onnx 中文 KWS「小智小智」）
→ 小智云协议（OTA→WSS→Opus 双向）→ 直接对接小智云端，
**不需要原厂 genie、不需要大模型服务器**，保留最常用的动作（点歌/歌单/我喜欢的/最近播放/切歌、开应用、音量、报时、回桌面）；
带**连续对话**（照 phone-assistant / `xiaozhi-assistant` 抄的 90s 会话 + 自动续听）、**本地零模型快答**（freefall 思路）、
**warm 低延迟播报**、**开机自启**、**悬浮球 + 悬浮对话面板**（照 phone-assistant 的 AssistantOverlay 移植）、**联网搜索**（Tavily，本地工具）。
不装 `com.cc10.assistant` 也能单独跑，对 1GB 内存的 CC10 更轻（APK ~30.9MB，Opus 同样走原生 `libopus.so`）。

```
lite/
  app/src/com/cc10/xiaozhi/
    LiteService.java      前台服务：生命周期、应用解析/打开、音量(STREAM_ALARM)、快答 TTS 缓存/播放、调试入口、状态行
    XiaozhiBridge.java    状态机：唤醒→暂停音乐→听音→上行→等回复→TTS→续听/回 KWS（会话截止、MCP 工具调用、六钟计时）
    LiteQuick.java        本地零模型快答白名单解析（音乐/音量/开应用/回桌面/重启设备/报时）+ 固定文案
    LiteTools.java        10 个 MCP 工具：music_play / music_playlist / music_control / app_open / app_list / volume / time_now / home / device_reboot / tavily_search(联网搜索)
    LiteMusic.java        Meow Music 播放器：单曲 /stream_pcm、歌单/我喜欢 /api/user/playlists、最近播放 /api/history、队列+预取切歌，MediaPlayer STREAM_ALARM
    LiteOverlay.java      悬浮球 + 悬浮对话面板（TYPE_APPLICATION_OVERLAY，状态变色/拖动贴边/气泡/打字/麦克风按钮/6s 自动收起）
    MainActivity.java     深色状态页 + 打字发送 + 「连续对话 开/关」「悬浮球 开/关」开关
    BootReceiver.java     开机自启（BOOT_COMPLETED / QUICKBOOT_POWERON）+ 确保无线 adb 5555
    OpusCodec/WsClient/XiaozhiClient/OtaClient/XzRecorder/XzPlayer/Kws/KwsModel/WakeWords  复用完整版底层（只改 package）
    PvWake.java           Porcupine 唤醒封装：nativeLibraryDir 加载补丁库、解包 assets/pv、init/process/delete
  app/src/ai/picovoice/porcupine/PvBridge.java  把 package-private 的 PorcupineNative 暴露给 PvWake 的最小桥
  app/jni/xzopus.c        JNI 包装（符号改为 Java_com_cc10_xiaozhi_OpusCodec_*）
  app/build.sh            打包脚本（javac→d8→aapt2→zip→zipalign→apksigner，产物 build/lite.apk）
  scripts/deploy.sh       同步源码→构建→push→安装(-g)→force-stop→启动 LiteService→装 service.d 自启脚本
  scripts/cc10_xiaozhi.sh 开机自启 + 常驻守护（Magisk service.d，ROM 拦截 BOOT_COMPLETED 时的实际拉起方式）
  app/wake.wav            唤醒提示音（哔）
```

要点：
- **唤醒引擎默认 Porcupine（英文「Hey Google」）**：取 Maven `ai.picovoice:porcupine-android:2.2.1` 的 armeabi-v7a 库，
  照 `wakeup-free` 思路打 1 处 2 字节补丁绕过激活（`0x9AE8: beq -> b`，已实测 `INIT_OK`），
  用 AAR 自带的 Android 版内置英文 ppn（16 个：alexa/americano/blueberry/bumblebee/computer/grapefruit/grasshopper/
  hey_barista/hey_google/hey_siri/jarvis/ok_google/pico_clock/picovoice/porcupine/terminator；在设备上逐个 `INIT_OK`），
  当前用 `hey_google.ppn`。模型与 ppn 打进 `assets/pv/`（解包到 `files/models/pv/`，按 APK `lastUpdateTime` 判断刷新），
  原生库打进 `lib/armeabi-v7a/libpv_porcupine.so`。帧长 512（32ms），`xz kws ready` 日志带 `engine=porcupine`。
  ppn 平台绑定：树莓派版 `hi-ada` 等不能给 Android 库用（会报 keyword file incorrect format）。
  切换引擎：`adb shell am start-foreground-service -n com.cc10.xiaozhi/.LiteService --es xz_wake_engine sherpa|porcupine`（重启服务生效）；
  灵敏度：`--es xz_pv_sens 0.5`（0~1）。`xz_kws_file` 离线 wav 自检两种引擎都支持。
  2026-12-18 真机实测（CC10，同一份 APK）：待命 CPU **54% → 7~8%**（/proc 20s 平均）、PSS **70.1MB → 34.0MB**、
  Native Heap **24.8MB → 3.5MB**、KWS 就绪 **6011ms → 26~92ms**；三段 edge-tts「Hey Google」wav 经 `xz_kws_file` 全部命中。
  界面/通知/悬浮面板里的提示词跟随引擎显示（`WakeWords.display`）。
- **音乐走 `STREAM_ALARM`**：原厂精灵（若还在跑）会把 `STREAM_MUSIC/TTS` 压到 0，只有闹钟流（40~50）能出声。
- **听音录音源用 `MIC`，别用 `VOICE_RECOGNITION`**：原厂精灵（`com.alibaba.ailabs.genie.smartapp:core`）常驻以
  `VOICE_RECOGNITION` 录 16k/4 通道，小智听音若也用该源，上行音频会被处理坏、云端把说话识别成「嗯不。」「我。」→
  刚唤醒就回一句并回待命。`XzRecorder` 已改为优先 `MIC`（与 KWS 同源，实测扬声器回放「现在几点了」可正确识别）。
  另：`am force-stop com.alibaba.ailabs.genie.smartapp` 后系统会立刻把它重新拉起，占麦依旧。
- **音乐服务器（MeowMusicServer `http://192.168.2.221:2233`，照完整版 CC10 接入）**：
  - 单曲点歌 `music_play` → `GET /stream_pcm?song=&singer=` 取 `audio_url` 播放；
  - 歌单/收藏/最近播放 `music_playlist` → 带 `X-Device-Token: <music_token>` 调 `GET /api/user/playlists`
    （按歌单名/歌手名模糊匹配：周杰伦 179 首、王菲、张学友、刘德华、王杰、Beyond、程响、我喜欢…；
    「我喜欢的/收藏」→ 名字含「喜欢」的歌单；「最近播放/最近常听」→ `GET /api/history?limit=30` 的 `recent`）；
  - 队列连播：一首播完自动下一首，起播后后台 `prefetch` 预取下一首地址，切歌 `instant start`（服务端解析缓存过就秒切）；
  - 控制 `music_control`：pause / resume / stop / next / prev（「下一首/上一首/切歌/换一首」同时进本地快答）；
  - `music_token` 在 SharedPreferences（`xz.xml`）里：Meow Music 网页「设备管理」绑定 CC10 后的设备 token，
    用 `am start-foreground-service -n com.cc10.xiaozhi/.LiteService --es xz_music_token <token>` 写入并重建播放器；
    状态行显示 `music=playing: 王菲 - 嘿 [1/6 王菲]  token=on`。
- **放歌时唤醒防回环**：唤醒若音乐在播 → 先 `pause()`（prepare 中也算）；10s/30s 无人声超时自动 `resume()`；
  真识别到话则保持暂停；TTS 后若音乐仍在播（`musicBusy`）**不做 follow-up 续听**，直接回 KWS 待命，
  否则麦克风全是歌声 → 云端反复识别「嗯。」死循环。
- **多轮连续对话（照 phone-assistant / `xiaozhi-assistant` 抄）**：默认开启（`xz_continue` 默认 `1`，设 `0` 关，界面顶部有开关）。
  唤醒/说话把 `sessionUntil` 推到 `now+90s`；每轮播完 `resumeAfterSpeak()`：连续对话且 `now<sessionUntil` 且没在放歌 →
  等 `400ms` 自动续听（`startListening(cc, true)`），否则回 KWS 待命。续听/听音 10s 没人说话 → `sessionUntil=0` 回待命；
  只有语气词/噪音的 stt 也直接清会话回待命；打字发送（`sendText`）是 `sessionUntil=0` 一问一答不续听。
  放歌时（`musicBusy`）不做续听。注：续听开着时附近电视/人声也会被云端当成人话接（和 phone 版一样），嫌吵把开关关掉即可。
- **本地零模型快答（freefall 思路）**：`LiteQuick.parse` 白名单（音乐 暂停/继续/停止、音量 大/小/静音/取消/调到N、
  回桌面、打开某应用、报时/日期/星期）一旦 stt 命中且本地办得了（`canQuick`）→ `runQuick`：`abort("quick")` 掐掉云端这一轮，
  本地直接执行 + 局域网 TTS（`tts_url` 默认 `http://192.168.2.221:5050/tts`，`zh-CN-XiaoxiaoNeural`）缓存 mp3 用 `MediaPlayer(STREAM_ALARM)` 念出，
  念完走 `resumeAfterSpeak()`（或回待命）。abort 后云端晚到的 `tts/start|stop|audio|reply|tools/call` 在 `quickBusy/quickUntil(1.5s)`
  窗口内一律丢弃，工具调用回「已由本地直接执行，无需重复操作。」不重复执行（防「声音大一点」被云端再调一次 volume）。
  固定文案开机 1.5s 后后台预合成进 `cache/ttscache`，命中后念出只要百毫秒级。报时/日期故意不本地快答（现场合成 ~5s，云端 `time_now` 首音 ~1.9s）。
  唤醒时 `wakeFlow` 已先暂停音乐，所以「暂停播放」本地确认、「继续播放」`music.resume()` 直接接上。
- **warm 预热 + 低延迟播放**：`XzPlayer.warm(sampleRate)` 在 `onReady` / 每轮 TTS 后先把 `AudioTrack` 建好（只建不播），
  云端 `tts/start` 一到直接写首帧；API 26+ 申请 `PERFORMANCE_MODE_LOW_LATENCY`，不支持退回普通模式；`finish()` 按 `playbackHeadPosition` 放完尾音。
- **六钟打点**：每轮打一行 `xz latency turn#N 唤醒→开麦=… 开麦→识别=… 识别→首句=… 识别→起播=… 识别→首音=… 起播→首音=… 首音→念完=… 唤醒→首音=… | why`，
  同时存进 `status()` 的 `lastLatency`，用来对比快答/云端/续听各段耗时。
- **联网搜索（Tavily，本地 MCP 工具 `tavily_search`）**：控制台「扩展能力 → 联网搜索」是小智官方 `web_search`（账号共用 50 次/月，
  实测搜 `phone-assistant` 返回中文 SEO 文、效果一般）；另外在 Lite 里加了一个本地工具 `tavily_search`（参数 `query` / 可选 `max_results` 默认 5），
  由设备直连 `POST https://api.tavily.com/search`（`search_depth=basic`、`include_answer=true`，Connect 4s / Read 12s），
  返回「综合回答 + 前 N 条 标题/来源/摘要」给云端 LLM 用粤语口语总结。工具描述写了「用户说联网搜索/上网搜/帮我搜/查网上资料时优先调用」，
  实测云端优先选 `tavily_search` 而不是内置 `web_search`。
  Tavily Key 存在 `xz.xml` 的 `tavily_key`（**不进 git**，公开仓库），写入：
  `am start-foreground-service -n com.cc10.xiaozhi/.LiteService --es xz_tavily_key tvly-xxx`；
  没配 key 时工具返回「还没配置联网搜索的密钥（Tavily API Key）…」不报错。
  控制台侧 `https://xiaozhi.me/console/agents` → 天猫精灵-CC10 → 配置 → 扩展能力 → 官方服务「联网搜索」保持勾选
  （保存走 `POST /api/agents/2860681/config`，`mcp_endpoints` 含 `123`=webSearch，另 `2`天气 `9`音乐 `101`新闻 `104`知识库）。
- **重启设备本身（天猫精灵盒子）**：语音说「重启天猫精灵 / 重启小智 / 重启设备」→ 本地快答 `power(reboot)`：
  本地 TTS 念「好的，正在重启天猫精灵。」（固定文案已预热）→ 等 0.8s 尾音 → `su -c /system/bin/reboot`；
  打字/云端路径 `device_reboot` 工具 → 回「大约三秒后重启…」，3.5s 后 `su` 重启，让云端 TTS 确认语有机会播完。
  依赖 Magisk su 授权（本机已给 uid 10075 写 `policies policy=2`）；重启失败会记 `xz quick reboot: ok=false` 并回待命。
- **开机自启**：APK 里的 `BootReceiver` 监听 `BOOT_COMPLETED` + `QUICKBOOT_POWERON`，但**这台 CC10 的 ROM 会拦截三方 App 开机广播拉起**：
  logcat 实测 `BroadcastQueue: Unable to launch app com.cc10.xiaozhi for broadcast BOOT_COMPLETED: process is not permitted.`
  + `am_broadcast_discard_app ... com.cc10.xiaozhi/.BootReceiver`，`onReceive` 不会执行。
  实际生效的是 Magisk service.d 脚本 `lite/scripts/cc10_xiaozhi.sh`（`deploy.sh` 自动装到 `/data/adb/service.d/cc10_xiaozhi.sh`）：
  等 `sys.boot_completed=1` 后 `am start-foreground-service -n com.cc10.xiaozhi/.LiteService`，首轮重试 10 次 + 之后每 20s 守护拉起；
  日志 `lite boot: service.d start[ service]`（`log -p i -t CC10Assistant`）。BootReceiver 仍保留（换 ROM / 关掉拦截时可用）。
- **播报中可打断**：TTS 期间同时跑 KWS，再喊一声「小智小智」→ `barge-in wake` 立刻停播、`abort` 旧轮次、重新开麦听（10s 无人声超时回待命）。
- **语气词过滤**：只有语气词/噪音的 stt（嗯/哦/啊/嗯嗯…长度≤3）直接丢弃 `abort("noise")` 回待命，不触发 LLM 闲聊。
- **界面**（`MainActivity`，手机 App 风格）：沉浸全屏 + 按状态变色的呼吸球（待命蓝/唤醒青/听绿/思考黄/说话紫）+ 你/小智对话气泡 + 能力标签 + 底部输入栏；点球=模拟唤醒；顶部「连续对话 开/关」「悬浮球 开/关」按钮。
- **悬浮球 + 悬浮面板**（`LiteOverlay`，照 phone-assistant `AssistantOverlay` / `OrbView` / `MicButton` 移植，Java 重写）：
  - 84px 悬浮球常驻在所有应用/桌面之上（`TYPE_APPLICATION_OVERLAY`，`SYSTEM_ALERT_WINDOW` 是 appop，`deploy.sh` 安装后自动 `appops set … allow`）；
    颜色/表情随状态变（待命蓝眼睛眨眼 / 唤醒·在听绿+小嘴 / 思考橙三点 / 说话亮蓝竖条 / 离线灰闭眼），可拖动、松手吸到最近一侧，位置存 `xz.xml` 的 `float_x/float_y`；
  - 点球 = 展开底部面板并直接开麦（`debugWake`）；说「小智小智」唤醒或云端回复时面板自动升起；面板里：你/小智气泡（轮询 `xz.lastStt/lastReply`，
    quick 快答也把 `lastReply = say` 落下来）、状态提示行、底部麦克风按钮（待命白=按我说 / 在听绿+波纹 / 想和说压暗=点一下打断，对应 `debugWake` / `interrupt("overlay")`）、
    标题栏「连续对话 开/关」、「⌨」打字行（默认藏，点开才去掉 `FLAG_NOT_FOCUSABLE` 抢焦点弹输入法，发送走 `xz.sendText`）、「✕」收起；
  - 面板收起只是最小化，球还在；回到待命 6 秒没动静自动收起（正在打字时不收）；`xz_float=0` 关掉悬浮球，默认开（`1`）。
    注意：该 CC10 ROM 上三方 App 的悬浮窗可正常挂载（`dumpsys window windows` 里 `appop=SYSTEM_ALERT_WINDOW`），不像 BOOT_COMPLETED 被拦。
- 应用解析：`LiteService.APP_ALIAS` 别名表 + `CATEGORY_LAUNCHER/LEANBACK_LAUNCHER` 动态列表模糊匹配，
  过滤 `com.alibaba*/com.aliyun*/com.ailabs*/com.aligenie*`；别名命中时播报用别名原文（如「红果短剧」）。
- 调试入口（`am start-foreground-service -n com.cc10.xiaozhi/.LiteService …`）：
  `--es xz_text "…"` 打字直达云端、`--ez xz_wake_now true` 模拟唤醒、`--ez xz_status true` 状态行（含 `cont=on/off session=Ns overlay=on/off`）、
  `--es xz_audio_file <16k s16le pcm>` 文件当麦克风上行（要求待命态）、`--es xz_kws_file <wav>` 离线测唤醒、`--es xz_play_wav <wav>` 从喇叭放（测放歌中唤醒/续听轮说话）、
  `--es xz_music_token <token>` 写音乐服务器设备 token、`--es xz_tavily_key <tvly-xxx>` 写 Tavily 联网搜索 Key、`--es xz_music_playlist <歌单/歌手>` 直接测歌单播放、
  `--ez xz_reboot true` 直接测重启设备、`--ez xz_float true/false` 开关悬浮球。
- 构建环境（本机 `E:/cc10-build`）：JDK17、`bt/android-10`（d8/aapt2/zipalign/apksigner）、平台 android-8.1.0、sherpa-onnx jar+so、zig 0.13.0 交叉编 `libxzopus.so`。
- 实测（CC10 `192.168.2.230:5555`，包 29.7MB，12-17）：
  - 连续对话：`xz_audio_file q_open.pcm`（打开设置）→ 本地 `open(设置)` → `quick done 1666ms` → `follow-up in 400ms (session left 88s)` → `listen start follow-up` → 10s 无人 → `listen timeout follow=true | 续听沉默` → 回 KWS（`session=0`）。
  - 真机两轮：`xz_wake_now` + 喇叭 `q_time.wav`（现在几点了，走云端 `time_now`，`唤醒→首音=5478ms`）→ 400ms 续听 → `q_open.wav`（打开设置，本地快答 `识别→首句=375ms`）→ 续听。
  - 快答防重复：`声音大一点` → 本地 `volume(up)` 一次，`STREAM_ALARM 30→40`（仅 +10），云端晚到的 `tools/call` 被回「已由本地直接执行…」。
  - 放歌快答：`播放晴天` → 唤醒（`wake: music paused ok=true`）→ 喇叭 `q_resume.wav`（继续播放）→ `xz quick: 继续播放。 -> music(resume)`、`quick done 1869ms spoken=true`、`no follow-up: music playing`、`music=playing: 晴天`；
    `q_pause.wav`（暂停播放）→ `music(pause)` 本地确认 + 续听。
  - 音乐服务器歌单（20:14–20:18）：设备 token `xz_music_token` 写入后 `music=playing: 王菲 - 嘿 [1/6 王菲] token=on`；
    `xz_music_playlist 周杰伦` → `music playlist: 周杰伦 -> 周杰伦 (179 songs)` → `[1/179] 发如雪` → `prefetched [1]: 晴天` → `music started`；
    `我喜欢的` → 我喜欢 4 首；`最近播放` → 15 首；不存在 → 列出 `我喜欢、王杰、Beyond、张学友、周杰伦、刘德华、程响、王菲、最近播放`；
    打字「我想听王菲的歌单」→ 云端调 `music_playlist {"name":"王菲"}` → `[1/6] 王菲 - 嘿`；
    `xz_audio_file q_next.pcm`（待命态直接注入）→ `xz quick: 下一首。 -> music(next)` → `[2/59] Beyond - 海阔天空`（`url prefetched, instant start`）→ `quick done 1435ms`；
    云端 `music_control pause` → `music=paused [2/59 Beyond]` → 注入 `q_resume.pcm` → `music(resume)` → `music=playing: Beyond - 海阔天空 [2/59 Beyond]`。
  - 开机自启 / 重启（12-17 20:41–20:51 真机复验）：
    - 语音重启：唤醒 + 喇叭 `q_reboot.wav`（重启天猫精灵）→ `xz stt: 重启天猫精灵。` → `xz quick: 重启天猫精灵。 -> power(reboot)` →
      `quick done in 3363ms spoken=true` → `su` 重启，设备掉线 ~35s 后自动回网（无线 adb 5555 在）；
    - ROM 拦截：重启后 `BOOT_COMPLETED` 投递到 `com.cc10.xiaozhi/.BootReceiver` 被系统丢弃（`process is not permitted` / `am_broadcast_discard_app`），
      BootReceiver 未执行 → 加 `service.d/cc10_xiaozhi.sh` 后再次重启，**无需手工操作**：`am_proc_start ... com.cc10.xiaozhi/.LiteService`（20:49:01）、服务就绪待命；
    - 云端工具：`xz_text '重启天猫精灵'` → `tool> device_reboot {} (37ms) -> 好的，大约三秒后重启天猫精灵设备…` → 回复「好喔，天猫精灵马上重启啦」→ 重启后脚本又自动拉起，`lite status: state=standby … cont=on session=0 music=idle`。
  - 联网搜索（12-17 21:44–21:52 真机复验）：
    - 控制台侧确认官方「联网搜索」已启用（`mcp_endpoints` 含 `123`，保存 `POST /api/agents/2860681/config` 成功）；打字「联网搜索 phone-assistant」→ 官方 `web_search {"search_query":"phone-assistant"}`（`monthly_usage:6`，5 条结果，返回的是「智能手机助手英语」等泛结果）。
    - 写入 Tavily Key 后同句再测：`xz< mcp tools/call tavily_search {"query":"phone-assistant"}` → `lite tavily search ok q=phone-assistant n=5 2932ms` → 回粤语「phone-assistant 就係 AI 電話助手，用人工智能幫你接電話同打電話嘅軟件…」，云端优先选了本地 `tavily_search`。
    - 语音路径（`xz_wake_now` + 喇叭 `t_search.wav`「联网搜索 phone assistant」，当时 STREAM_ALARM 仅 8% 太小声听不到，调到 50% 后）→ `xz stt: 联网搜索 don assistant 。` → 同样调 `tavily_search` 并粤语作答；`phone` 被云端 ASR 听成 `don` 属识别问题，不影响搜索链路。
  - 悬浮球（12-17 21:03–21:09 真机复验，设备 1280x800 / density 1）：
    - 挂载：`lite overlay: attached`，`dumpsys window windows` 见 `Window{… com.cc10.xiaozhi} appop=SYSTEM_ALERT_WINDOW`，状态行 `overlay=on`；桌面/系统设置上面都能看到右侧 84px 蓝色双眼球；
    - 点球：`input tap` 球心 → 面板升起 + `xz wake hit: 小智小智` → `listen start`，面板里绿波纹麦克风 + 「在听…」；
    - 对话：监听中说「打开设置」→ 本地快答气泡「打开设置。」/「好的。」，面板盖在已打开的系统设置之上；续听/播完回待命 6 秒后面板自动收起、球回到右侧；
    - 拖动：`input swipe` 球到左侧 → 吸边 `float_x=6 float_y=280`，再拖回右侧 `float_x=1190`；
    - 打字：点「⌨」出输入行，输入 hello 点「发送」→ `xz sendText: hell` → 云端回复气泡「那先这样呀，」；点「✕」收起回球；
    - 开关：`--ez xz_float false` → `lite overlay: detached`（窗口数 0），`true` → `attached`（窗口数 1）。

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
  cc10_root.sh           Magisk service.d：开机校正 ROOT 为永久允许+不弹提示（防断电回滚）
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

App 用 root 读 logcat，需在 Magisk 中为该应用 uid 授权 root（或 `magisk --sqlite "INSERT OR REPLACE INTO policies (uid,policy,until,logging,notification) VALUES (<uid>,2,0,0,0)"`）。`policy=2` 是永久允许，`logging=0、notification=0` 才能避免每次 su 都弹提示并拉起 Magisk 管理器。助手启动时会重新校正这三个值，但不能绕过 Magisk 对未授权应用的询问。

**断电重启后授权被回滚**（2026-12-03 实测）：magisk.db 在断电瞬间没落盘，开机读到旧的 `policy=1`，助手 su 全被拒绝、授权界面反复弹。解法是 `scripts/cc10_root.sh` 放进 `/data/adb/service.d/`——它由 Magisk 以 root 执行，不经过 su 授权，直接改库并 `sync` 落盘。注意两个坑：`magisk --sqlite` 执行 `PRAGMA table_info` 会把 magiskd 搞崩；`am force-stop com.topjohnwu.magisk` 会把 magiskd 一起杀掉（之后整机 su 报 `No daemon is currently running`，需 root 执行 `magisk --daemon` 恢复）。

### 5. 开机自启

把 `scripts/cc10_app.sh`、`scripts/wireless-adb.sh`、`scripts/cc10_root.sh` 放到设备 `/data/adb/service.d/` 并 `chmod 755`。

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
  GET /hls?u=<直链>        抓 m3u8 并补全路径后返回（见下方「分片地址不规范」）
  GET /hs/<pid>/<n>.ts     分片代理：长连接 + 落盘缓存 + 预取（hls_proxy.py）
  GET /health              出口地区 + 源可用性 + 分片缓存命中率
server/pick_sources.py    源体检：78 个源跑固定关键词打分，结果写回 allow
```

| 说法 | 行为 |
|---|---|
| 「我想看电影流浪地球」 | 搜片 → 取第一条直链 → 全屏播放 |
| 「我想看战狼这部电影」 | 同上（「这部电影」这类话尾巴不会进搜索词） |
| 「我要流浪地球」 | 同上（连「看」都没有也认，见下一节） |
| 「暂停 / 继续 / 停止」 | 控制当前电影（内置播放器时可用） |

### 片名和选片都交给大模型

这句「我想看战狼这部电影」以前会播错片，两层原因：

1. 客户端按规则切词，删掉「电影」后剩 **「战狼这部」**；采集站对脏词并不严格，
   会把刚入库的一堆剧照单全收（实测第一条是《第五名发家》）。
2. 服务端只按「标题包含关键词」粗排，压根对不上的结果也照样返回、照样播。

现在：
- `llmExtractTitle()` 用单轮独立 system 的模型调用抽片名（6 秒超时，失败回退规则切词）。
  模型写「（空）」这类占位符也会被识别成空，不会拿它去搜。
- `llmPickItem()` 用模型从候选里挑：「战狼」会同时回来战狼2 / 战狼犬 / 战狼传说 / 战狼归来，
  由模型判断用户要哪部；**模型说一条都不像时直接回「没找到」，不硬播**。
- 标题与片名完全一致时跳过选片调用（省一两秒）。
- 播报带年份：「正在播放战狼（2015）」，用户能立刻听出是不是要的那部。

### 源怎么挑：pick_sources.py 打分

`python pick_sources.py` 用 5 个关键词（含冷门的《让子弹飞》《大明王朝1566》）跑全部 78 个源，
按「能搜到 50% + 搜得准 30% + 快 20%」打分。实测只有 13 个能用，前 9 名：

```
魔都资源 .940   非凡资源 .920   海豚资源 .914   无尽资源 .878   金鹰点播 .875
红牛资源3 .848  U酷资源88 .835  360资源 .756   百度云资源 .536
```

`allow` 就按这个顺序排，`max_sources` = 白名单长度（全查）。同分时按源质量排，
同一部片不会因为「哪个源先返回」而在源之间乱跳。标题与关键词对不上的一律丢弃，
宁可报没找到也不播错片。单源最多 30 条、并发 12 路，搜索从 9~24 秒降到 3 秒左右。

### 分片地址不规范：走 /hls 代理改写

采集站有两套 m3u8 写法（同一批 CMS 模板）：

| 写法 | 例子 | 播放器表现 |
|---|---|---|
| 相对路径 | `3000k/hls/mixed.m3u8` | 自己拼得对，直接播 |
| 省略域名的绝对路径 | `/2024.../hls/index.m3u8` | 拼成 `.../hls/2024.../` → 404，nPlayer 报「不可播放：110」 |

魔都、U酷这两个分数最高的源正好是后面那种，AES-128 的 key URI 也是这种路径。
本地改写试过：MediaPlayer 不认带 AES 的本地 m3u8，nPlayer 又读不到应用私有目录。
最终改成走 PC 端 `/hls?u=`：服务端抓 m3u8、把每行路径补成绝对地址再返回。

**分片也从源站直连改成了走本机代理**（`/hs/<pid>/<序号>.ts`，见 `hls_proxy.py`）。
原因是一卡一卡的根子不在码率，而在每条分片都新开一条 TLS 连接：

| | 每片耗时 | 说明 |
|---|---|---|
| 播放器直连源站 | 1.00 ~ 1.70 s | 每片一次 TLS 握手 |
| 服务端复用长连接 | 0.20 ~ 0.38 s | 同一条连接连续拉 |
| 命中落盘缓存 | 0.005 ~ 0.03 s | 预取已经拉到本地 |

而一条分片只播 2~3 秒（`EXTINF` 均值 2.97s），握手吃掉一半时间，稍有抖动就断。
实测源站码率 1.2Mbps、带宽其实有 2.6Mbps（两倍余量），照样卡。

代理做了三件事：**长连接复用**（空闲连接池，不能用 threading.local —— 服务是
ThreadingHTTPServer，一个请求一个线程，线程一换连接就白建）、**分片落盘缓存**
（`hls_cache/`，上限 3GB，LRU）、**顺序预取**（取第 N 片时后台拉 N+1~N+4）。
改完实测 0.33s/片（冷）→ 0.09s/片（热），36 片连续播放零慢片。

顺带把自签证书的源救回来了：不少采集站分片域名用自签证书，Android 严格校验
直接拒（表现就是「此文件不可播放」）；服务端忽略校验就能拉。

注意 nPlayer 对 HLS **没有离线缓存入口**（只有单文件的 HTTP/SMB/WebDAV 能下载），
所以「先缓存再看」这条路在采集站上走不通 —— 也就没必要走，代理转发之后已经跑得比
播放快十几倍了。

客户端播前会预检每条源，**m3u8 一律换成 `/hls?u=` 代理地址**（不再区分播放器拼不拼
得对 —— 分片代理解决的是一卡一卡，不是路径）。改完仍先喂内置播放器，这样语音暂停
还能用；解不了由 12 秒看门狗转 nPlayer。之前那种「空等 110 秒」是分片路径没补全
导致的，现在分片都是完整绝对地址，不会了。

- 源清单来自 `movie_sources.json` 的 `remote_list`（远程 JSON，自动缓存到 `movie_sources_cache.json`），`allow` 是白名单。
- **出口地区很关键**：多数影视源封境外 IP（403 `The region has been denied`）。服务启动时探测出口，境外直接砍掉名单外的源；国内名单外仍保留在后，顺序靠后会被 `max_sources` 截断。
- `demo` 默认关闭：以前搜不到会回一段测试片（Big Buck Bunny），播出去就是「视频不对」。
- 播放优先用内置 `TvActivity`（能语音暂停）；若硬解失败（MT8167 吃不下 H.264 High@5.1 这类参数），自动转交 nPlayer 软解。
- **视频期间要放开 `STREAM_MUSIC`**：这条流平时被压成 0 封精灵，nPlayer 只认它，不放开就是「有画面没声音」。
  解锁窗口是「搜索/起播这 2 分钟 + 内置播放器处于电影模式期间」，关掉播放器立刻恢复静音；
  交给 nPlayer 时才续 3 小时。以前是无条件放开 4 小时，片看完了精灵的声音全漏出来。

### 网盘片源（夸克）：采集站没有的片从这儿补

采集站聚合了 78 个源，主流片基本都有；实在没有的走夸克网盘（`server/quark_source.py`）。
链路：搜分享（lovebits 三个接口）→ **转存到自己网盘** → 取官方转码 m3u8。

为什么必须转存：分享态的 `video_preview` 是**试看**，几分钟就断；转存后 `/file/play`
给的才是整片（实测《沙丘2》165.8 分钟、998 段）。代价是转存要占网盘空间，所以
按分享 ID 缓存 fid（同一部不重复转存），只保留最近 10 部，超了删最旧的。

为什么服务端要代理：夸克的 m3u8 **和分片都认 cookie**，不带就 `412`，播放器自己拉不了。

```
GET /quark/search?wd=沙丘2   -> 搜+转存+取流，返回一条 items（url 是代理地址）
GET /qc.m3u8?fid=<fid>       -> 带 cookie 取列表，每行改写成 /qc.seg?u=<base64>
GET /qc.seg?u=<base64>       -> 带 cookie 取分片原样回吐（支持 Range，能拖进度）
```

cookie 放 `server/quark_cookie.txt`（已 gitignore），也可以给环境变量 `QUARK_COOKIE`。

**清晰度受账号等级限制**：非会员 `/file/play` 只返回 480p 一档（480x270 / 0.5Mbps），
时长是完整的；会员账号会自动选到最高一档（代码取 `video_list` 里 height 最大的），
所以换 cookie 就行，不用改代码。

客户端只在采集站**确实搜不到**时才走这条（慢 3~15 秒）；想反过来（网盘优先）
把 `config.json` 里的 `movie_quark_first` 设成 `"1"`。

### YouTube 片源：只在明说「油管」时才走

家里另有一台服务器跑 `mp3.994938.xyz`（yt-dlp + ffmpeg 包的 API，见它的 `/docs`），
能搜 YouTube、提 mp3、抽字幕。电影这边只用了它的视频能力。

**它有个坑**：前台 `/api/video` 会被判「不是人」直接 502（`Sign in to confirm you're not a bot`），
但后台任务 `/api/video/jobs` 是通的（走 WARP 出口）。所以顺序必须是先建任务、等下载完，
再取文件 —— 那一步已经是本地缓存，直链 8MB/s 且支持 Range。

实测：720p、635 秒的短片 161MB，46 秒下完（3.5MB/s）；经本机代理吐给电视约 1.85MB/s，
对 720p 的 0.3MB/s 够用四倍。

```
GET /yt/search?wd=Big Buck Bunny        -> 搜 8 条（id/title/dur/channel/thumb）
GET /yt/prepare?wd=...&h=720            -> 建缓存任务并等最多 20 秒；ready=true 才给 url
GET /yt.mp4?id=<vid>&h=720              -> 本机代理 mp4，支持 Range
```

key 放 `server/yt_key.txt`（已 gitignore），缓存记录写 `yt_ready.json`。

**为什么不默认兜底**：YouTube 上没有院线片，搜《沙丘2》只会拿到预告和影评，播了就是坑。
所以只有话里带「YouTube / 油管 / 优兔」才走这条；采集站和夸克都失败时也不自动落过去。

### 百度网盘：能放，但被限速到 0.17MB/s

语音里点名「百度网盘」才走（`/bd/search` → `/bd.mp4`）。整片 mp4 直接透传，nPlayer
按 Range 边下边播，比夸克的 2 秒一片更稳；代价是这个号 `vip_type=0`，带宽被压死：

| 测法 | 结果 |
|---|---|
| `netdisk;P2SP;2.2.60.26` + Range 1MB | 0.19 MB/s |
| 同上 + Range 4MB | 降到 0.07 MB/s |
| 同上 + Range 8MB / 16MB | **403**（大 Range 直接被拒） |
| 浏览器 UA / okhttp UA | 403 或 0.04~0.08 MB/s |
| `xpan/file?method=streaming`（转码 HLS） | 400（非会员不给） |

所以只做到「点了能放、能拖」，做不到「流畅」：2.2GB 的 1080p 要下三个多小时，
播到没缓冲的地方就得停。`search()` 会顺手测一次真实速度写进条目的 `mbps`，
客户端按它播报「每秒只有 190KB，快进要等」，免得用户以为播放器坏了。

两个必须知道的坑：

- **分享失效率极高**。实测搜「沙丘2」返回三条百度链接，两条 `share link status is abnormal`，
  只有一条是活的（还是个「沙丘1-2」合集目录）。所以 `max_probe=4`，死链跳过继续试。
- **dlink 认双 UA**。拿链接用浏览器 UA，下文件必须 `netdisk;P2SP;2.2.60.26`，
  用浏览器 UA 下文件一律 403 —— 不是偶发。
- 选片挑「1080p 里最小的」，**不挑 4K**：0.17MB/s 下 6.6GB 的 2160p 要下十一个小时。

换成 SVIP 的 cookie 后这条会自动变快，代码不用改（`mbps` 会自己上去）。

### 夸克：优先让电视上的 App 自己播（quark_app.py）

电视装了夸克网盘 TV 版（`com.quark.yun.tv`）之后，**不用再代理 HLS**：
API 转存过去的文件会直接出现在 App 的列表里，点开就是 App 自己的播放器 ——
1080p、带字幕、能拖，比非会员那路 480p 转码流强得多。

链路：`/qapp/play?wd=沙丘2`
1. `quark_source.prepare()` 搜片 + 转存（约 7 秒，接口）
2. `quark_app.play()` 用 adb 操作电视（约 16 秒）：
   `am force-stop` 冷启动（转存的新文件要重新加载才看得见）→ `uiautomator dump`
   读列表文字和坐标 → 按文件名前缀匹配 → `input tap` 点开
3. 失败就返回 `ok:false`，客户端自动退回 `/qc.m3u8` 那条 API 链路

踩过的坑：

- **快应用的 text 都带 `[C@1a784f` 前缀**，匹配前必须剥掉。
- **文件名是截断显示的**（`...Atmos.H.264.m`），所以只拿前 14 个字符去比，
  而且要 `rsplit("/")` 切掉 `目录/` 前缀 —— 否则拿目录名去找，永远找不到。
- **冷启动会停在「最近观看」**，那里只有一两项，必须先点「全部文件」tab。
  判断依据是右上角有没有「仅视频 / 排序视图」。
- **控制键**：`MEDIA_PLAY_PAUSE(85)` 不认，按了毫无反应；`DPAD_CENTER(23)` 才是
  播放页的开关（出控制条 + 暂停/继续）。退出要按两次 BACK。
- **静音循环会把 App 的声音也压掉**（声音在别人进程里）。所以要给一段
  `quarkAppUntil` 解锁窗口，再用 `isMusicActive()` 兜住「用户提前退出」。
- **adb 黑窗口**：服务是 pythonw 起的，子进程默认会新建控制台，每次 dump 闪一下。
  所有 `subprocess.run` 都加了 `creationflags=CREATE_NO_WINDOW`。

一个前提：这条依赖 PC 上的 adb 连着电视。adb 断了会退回 API 链路（480p），不会没画面。

## 怎么用语音触发（以及为什么曾经「说了没反应」）

两步，缺一不可：

1. 先说唤醒词 **「天猫精灵」**，等它回一声「我在」（本地 `wake.wav`，不联网）；
2. 再说指令。不用背固定句式：**「我要看短剧万妖图录传」「放个万妖图录传」「跳到第二十集」「下一集」** 都行。

### 播放中：返回上一层，还是整个退出

这两个动作以前混在一起，一「退」就是 force-stop，播到一半想回列表看一眼再点
下一集就没路走了（用户 2026-12-03 的原话：「我正在播余欢水，想返回百度网盘里面，
不是退出百度网盘」）。现在分开：

| 说法 | 做什么 |
|---|---|
| 「返回上一步」「退回上一层」「上一级」「回到列表」「退出播放」 | 只按返回键，**不关 App**：播放页 → 刚点播的那个剧集目录，列表页 → 上一层目录 |
| 「退出百度网盘」「关掉 / 关闭 / 不看了」 | force-stop 整个 App |

实现细节（都是实测出来的，别再想当然）：

- 网盘**播放页（VideoPlayerActivity）短按返回只收控制条**，连按三次都还在播；
  **长按返回**才真的退出播放器、回到列表。所以 `/bdapp/back` 在播放页是
  「短按一次（关控制条/选集面板）+ 长按」。
- 列表页短按返回就是上一层（03 → 12），按一次 dump 一次，看到面包屑变了就停，
  「我的文件」根目录不按（在那儿按会 finish 掉 Activity）。
- `t.length() > 10` 是控制词的上限，长句交给大模型；「返回」类词太短，得先用
  `backWord` 抢在 `exitWord` 前面判，否则「退出播放」会被当成退出整个 App。
- 别的 App（nplayer、夸克之类）说「返回」只发一次 `KEYCODE_BACK`，走
  `genericAppControl`。

### 指定片源：把网盘名字说出来

不说盘名时默认走采集站（1080p、秒开）。想让某条链路直接上，就把盘名说进句子里：

| 说法 | 走哪条 |
|---|---|
| 「我要看电影沙丘2」 | 采集站优先；搜不到才自动落夸克 |
| 「我要夸克网盘的沙丘2」「用网盘放沙丘2」 | 直接夸克：480p，整片能拖 |
| 「我要百度网盘的沙丘2」 | 直接百度：1080p 整片，但限速 0.17MB/s |
| 「我要看 YouTube 上的 XXX」 | YouTube：先缓存再播 |

几个实现细节，避免下次又踩：

- `stripSourceWords()` 会先把「夸克网盘 / 百度网盘 / 网盘 / 云盘 / 直链」这些词剔掉，
  再交给模型抽片名。不剔的话模型会抽出「夸克网盘沙丘2」，搜什么都搜不到。
- 点名了网盘但网盘里没有，不会直接回「没找到」：自动换采集站，播完补一句
  「网盘里没有，用片源播放 XXX」—— 让用户知道走的是哪条路。
- 「百度」两个字单独出现不算触发（「百度一下」也是百度），得带「网盘 / 云盘」，
  或配合「看 / 放 / 播 / 找」。
- `isMovie()` 里网盘词直接判 true：**「我要夸克网盘的沙丘2」连动词都没有**，
  靠「看 / 放」判定会漏掉，「的的」这种口误也照样能进。

### 识别文本从哪来：`SessionDispatch`

程序不接麦克风，是截原厂 genie 的 logcat。**这一点踩过大坑**：老固件把识别结果打成
`finish=1, asr=...`，后来 genie 的 UI 换了一版，这行彻底消失，程序于是「一个字都听不到」，
现象就是喊完唤醒词、说完整句，电视毫无反应，而官方技能照常响应——很容易误判成
「被官方抢走了」。其实是我们读错了地方。新格式是：

```
E/SessionDispatch: sessionId = 1967766, isFinished = 1, text = 我要看短剧万妖屠龙传
```

三点值得记：

- 用 `SessionDispatch` 而不是 `SessionManager`：前者已经把「天猫精灵」唤醒词剥掉了，
  `SessionManager` 那行会是 `天猫精灵我要看短剧…`；
- 只认 `isFinished = 1`。`isFinished = 0` 是逐字增量（「我」「我要」「我要看」…），
  拿它当指令会一句话触发十几次；
- 光喊唤醒词也会凑出一句 `text = 天猫`，要按正则滤掉。

### 意图交给大模型判，不靠关键词

原来靠 `text.contains("短剧")` 分流，两处必漏：

- 「放个万妖图录传」里根本没有「短剧」二字，于是落到 `isMovie`，被拿去苹果 CMS 搜，
  那边没有短剧，只能回「没找到」；
- 生僻剧名总被 ASR 听成谐音：万妖图录传 → 万妖屠龙传、赘婿 → 坠婿、斩神 → 战神。
  拿错名字去搜，轻则搜到别的剧，重则一条都没有。

现在整句交给模型判一次，输出 `{"intent":"drama","title":"万妖图录传"}`，顺手把谐音写对。
`intent` 限定在 drama / movie / music / volume / control / tv / chat 里。判定结果优先于
关键词；模型判成 chat 时也会压住后面 `isMovie` 的宽口径——否则「我看不懂这个」里的
「看」会被当成点播。

**模型挂了不会哑**：`llmRoute` 5 秒超时就返回空串，自动退回原来的关键词链路；
音量、暂停、上一集/下一集这类确定性高的指令仍然在本地秒判，不进模型。

## 短剧点播（走电视上自带的红果短剧）

短剧首选电视上本来就装着的 **红果短剧**（`com.hongguotv.nativeapp`），不自己找片源：
正版、有观看记录、一集放完自己接下一集。只有它拿不到（没登录、进程被禁）才退回
`server/drama_service.py` 那套自建中继。

它左下角有个「扫码」，点开会把它自己变成一台局域网遥控台，手机浏览器打开就能搜剧、
选片、跳集。我们直接调这台遥控台的接口，比照着屏幕点坐标强得多：接口收中文（不用赌
拼音）、按 id 播放（不会点岔）、一次请求到底，还能回读当前播到第几集。

```
POST {base}/api
  Content-Type: application/json
  X-Control-Request: 1          少这个头 → 403
  Origin: http://<ip>:<port>    必须是这个值 → 否则 403
  Referer: {base}

{"action":"status"}                              → 当前标题/第几集/playing
{"action":"search","kind":"search","page":1,"query":"万妖图录传"}
{"action":"play","id":"<id>","source":"search","scope":0}
{"action":"next"|"previous"|"pause"|"resume"|"forward"|"backward"}
{"action":"episode","value":20}                   → 跳到第 20 集
{"action":"speed","value":1.5} / {"action":"quality","value":1080}
```

### 退出红果之后还能直接说吗

**能。不需要手动打开红果，也不需要先说「打开红果」。** 直接「天猫精灵」+「播放短剧万妖图录传」即可，
程序自己会把红果拉起来、点开遥控台、搜索开播。

现实里「退出红果」有三种状态，耗时差很多：

| 状态 | 怎么判断 | 耗时 | 走的路 |
|---|---|---|---|
| 还在前台播 | 前台就是红果 | 2~5 秒 | 缓存地址直接下指令 |
| 按返回退到桌面，进程还活着 | `pidof` 有值、前台不是它 | ~17 秒 | 拉前台 → 读堆拿新地址 |
| 进程被系统回收／强杀 | `pidof` 为空 | ~20 秒 | 拉前台 → 点一次「扫码」 |

第二、三种都要「拉前台」是因为源码里 `PhoneConsole.stop()` 在切后台时会把遥控服务
关掉，地址随之作废；进程被杀后服务更是压根没起，只能点一次扫码让它重新长出来。
这两档都已经把无效动作去掉了：后台状态不会再去读堆（读了也是 16MB 空堆），
全新进程直接跳过读堆去点扫码，各省 6~8 秒。

### 地址为什么不能写死（重点）

源码在 [N3urda/hongguoTV](https://github.com/N3urda/hongguoTV)，`PhoneControlServer.kt`：

```kotlin
private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }   // 48 位十六进制
private val host = "${local.hostAddress}:${listener.localPort}"           // ServerSocket(0)，端口随机
val url = "http://$host/$token"
```

而 `PhoneConsole.kt` 里 `stop()`（切后台）会 `close()` 掉服务，`resume()`（回前台）又
`start()` 起一个全新的——**token 和端口每次都换**，且那时 `show=false`，屏幕上根本
不显示新地址。所以「扫一次码把地址记下来」这条路走不通：实测五分钟内换了五个地址。

真正的解法是**从它的进程堆里读**：那个 `url` String 就活在 Java 堆里，我们有 root，
`am dumpheap <pid> /data/local/tmp/hg.hprof` 之后 `grep -a -oE 'http://[0-9.]+:[0-9]+/[0-9a-f]{32,64}'`
就能捞出来。不点屏幕、不看当前是哪个页面，播放页照样能用。

**只有一种情况真的要扫码**：红果进程是全新的（`enabled=false`，服务压根没起）。
这时才会走点屏幕那套兜底：点左下「扫码」→ 不行左滑退出播放页再点 → 还不行按一次
返回退到首页再点。这一档**故意不 force-stop**：杀进程虽然保证落在首页，但会把正在
播的那集直接掐掉、屏幕上连着闪启动画面，看着就是「红果被反复重开」。

### 别让它被反复打开

一次点播里原本有三个地方都会 `am start`（主流程两处 + 兜底梯最后一档），加上 genie
有时把同一句话派发两遍，实测两分半钟能把同一个界面 resume 六次。现在收成三道闸：

- 拉起统一走 `hgLaunch(minGapMs, sleep)`，8 秒内不重复拉；
- 同一句话 2.5 秒内完全一样就丢（只对 6 字以上的长句，`下一集` 这类控制词不挡）；
- 同一部剧 20 秒内再点一次直接忽略——单飞锁挡不住这种，因为第一条一秒多就跑完了。

### 片名说不准的时候怎么猜

红果的搜索框是**严格子串匹配**：搜索词必须原样出现在标题里，多一个字、少一个字、
错一个字都是 0 条。实测：

| 搜索词 | 结果 |
|---|---|
| 聚宝仙盆砸灵根 | 0 条（真名是《聚宝仙盆之杂灵根才是真BOSS》） |
| 聚宝仙盆杂灵根 | 0 条（少个「之」） |
| 聚宝仙盆之神界篇 | 0 条（真名没有那个「之」） |
| 聚宝仙盆 | 10 条 |
| 杂灵根才是真BOSS | 10 条 |

而人说话一定多字、错字，所以「拿原话搜一次」必然死。改成四级梯队：

1. **原词** —— 说准了就直中，最常见，只花一次请求。`万妖图录传` 走的就是这条。
2. **前缀链** —— 从长到短砍，命中即停。保留越长红果排得越准（搜「聚宝仙盆」第一条
   是正季，搜「聚宝」第一条就跑到第十七季去了）。下限取原长的一半：砍掉四分之三还
   叫「同名」不成立 —— 实测「捡了个破盆子砸人升级」砍到「捡了个」，红果真返回三条
   《捡了个失忆女魔头当娘子》这种毫不相干的剧，播出去就是乱放。
3. **中段切片** —— 特征词在后半段的剧（「杂灵根才是真BOSS」比「聚宝仙盆」独特得多），
   按长度递减试中间窗口，最多 6 次。
4. **模型猜名** —— 前面全空，说明用户根本没在念片名（「那个捡了破盆子砸人升级的」），
   让模型联想三个真实存在的中文短剧，再逐个搜。这一步还要求猜出来的名字跟原话至少
   有一个实词重合，否则跳过 —— 模型很容易给出「题材相近」的剧（实测给过《我不是神仙》）。

每一档命中后都过一道**相关性闸**：结果里至少有一条跟原话重合 ≥2 个「实词」汉字
（「的了个一是」这种谁都有，不算）。这道闸专门挡「捡了个」那种假命中。

**选哪一部交给模型。** 搜到 10 条之后不再按字面长度挑，而是把用户原话和真实候选
一起给模型：

- 「砸灵根」→ 它看得出是「杂灵根」的误听，选《聚宝仙盆之杂灵根才是真BOSS》；
- 「破盆子砸人升级」→ 没提具体副标题，按规则选正季《聚宝仙盆》。

提示词里有一条最关键：**同系列有正季时优先选正季，只有用户明确说到副标题里的词**
**（「灵根」「神界」）才选带副标题的那部**。之前拿「聚宝仙盆砸灵根 → 杂灵根」当例子
写在提示词里，结果「破盆子砸人升级」也被带偏到「杂灵根」—— 示例会污染判断，具体
例子已经删掉，只留同音字对（砸≈杂、坠≈赘、战≈斩、屠龙≈图录）。

**多出来的字是判据，不是口水。** 原话比片名多出来的字，如果能在候选标题里找到
（「灵」「根」），说明那是用户真实想说的特征，必须让模型挑；一个都找不到，说明只是
语音听错了（「屠龙」本该是「图录」），直接取同名那条，省掉一次模型调用。

顺带修掉一个旧毛病：以前拿原话跟实际播放的标题比子串来判「有没有播错」，用户一描述
剧情就必然对不上，于是电视上明明在放、嘴里却说「没找到」，还白跑一趟中继。现在只记
一行日志，不再据此判失败。

**边界**：同一部剧重名、同系列几十季的情况，模型也只能按「用户说到哪些字」取舍，
说不清的时候就落在正季上。这是这套方案的合理上限 —— 名字太像的时候，多一个字的
描述往往比多一层猜测更管用。

### 播放控制的坑

- **开播后别按 BACK 关弹窗**：播放页刚起来，一按就退回详情页，等于没播。弹窗会自己收。
- **开播后要补一次 `resume`**：接口回「已发送到电视」、播放页也起来了，但语音播报那一下
  会短暂抢走音频焦点，红果就停在第一帧不动（`media_session` 里 position 定住、`speed=0`），
  而且它自己不会恢复。用户看到的就是「剧打开了但没在放」。
- 选片：完全同名先跳过模型；否则交给模型在真实候选里挑，模型不可用时按「与原话
  共享实词最多」兜底，「第N季」扣分。

| 说法 | 行为 |
|---|---|
| 「我想看短剧聚宝仙盆之杂灵根才是真BOSS」 | 红果内搜索 → 按 id 开播 → 确认标题对得上 |
| 「下一集」「上一集」 | `next` / `previous` |
| 「跳到第二十集」 | `episode{value:20}`，中文数字也认 |
| 「暂停」「继续」「快进」「快退」 | `pause` / `resume` / `forward` / `backward` |

### 红果音量与单集不可播

- 红果和百度网盘使用同一套视频音量：每次新剧开播把功放设到 **30%（0..7 的第 2 档）**，
  系统视频音量沿用 `video_volume`；播放中手动调整不会被定时任务反复盖回去。
- `com.hongguotv.nativeapp` 必须在 `VOL_WHITELIST` 里。否则开播时靠 4 分钟临时解锁还有声音，
  窗口一过就被静音循环压掉；重启后功放归零也无法自动恢复。
- 0.16.30 的「本集没有符合当前清晰度和解码能力的片源」错误页可以从控件树识别。此时
  `active=true` 不代表真的在播；助手会明确提示换集或切换解码方式，不再误报点播成功。
- 更新只从 [N3urda/hongguoTV Releases](https://github.com/N3urda/hongguoTV/releases) 获取。
  CC10 是 Android 8.1 / ARM32，应选 `android6-arm32-v7a.apk`，同签名覆盖安装，不先卸载。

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