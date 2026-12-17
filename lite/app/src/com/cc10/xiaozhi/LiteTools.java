package com.cc10.xiaozhi;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 精简版小智的 MCP 工具集（9 个）：
 *   music_play     点一首歌并播放
 *   music_playlist 播放音乐服务器上的歌单（歌手歌单 / 我喜欢 / 最近播放）
 *   music_control  暂停 / 继续 / 停止 / 下一首 / 上一首
 *   app_open       打开应用
 *   app_list       列出常用应用
 *   volume         音量
 *   time_now       当前时间
 *   home           回到桌面
 *   device_reboot  重启天猫精灵设备本身
 *
 * 工具都返回一句给云端 LLM 看的中文结果，云端会把结果念给用户听。
 */
final class LiteTools {

    static final String TAG = "CC10Assistant";

    private final LiteService svc;

    LiteTools(LiteService svc) {
        this.svc = svc;
    }

    // ------------------------------------------------------------ 工具定义

    private static JSONObject obj(String key, String type, String desc) throws Exception {
        return new JSONObject().put("type", type).put("description", desc);
    }

    private static JSONObject schema(JSONObject props, JSONArray required) throws Exception {
        JSONObject s = new JSONObject();
        s.put("type", "object");
        s.put("properties", props == null ? new JSONObject() : props);
        if (required != null && required.length() > 0) s.put("required", required);
        return s;
    }

    private static JSONObject tool(String name, String desc, JSONObject schema) throws Exception {
        return new JSONObject().put("name", name).put("description", desc).put("inputSchema", schema);
    }

    JSONArray listJson() {
        JSONArray arr = new JSONArray();
        try {
            // 1. music_play
            JSONObject p = new JSONObject();
            p.put("song", obj("song", "string", "歌名，例如：晴天、稻香"));
            p.put("singer", obj("singer", "string", "歌手名，可选，例如：周杰伦"));
            arr.put(tool("music_play",
                    "点一首具体的歌并立即播放。用户说想听某首歌、来一首XX时调用；如果是想听某歌手的歌单/全部歌曲、我喜欢的、最近播放，用 music_playlist。",
                    schema(p, new JSONArray().put("song"))));

            // 1b. music_playlist
            JSONObject plp = new JSONObject();
            plp.put("name", obj("name", "string", "歌单名或歌手名，例如：周杰伦、王菲、我喜欢、最近播放"));
            arr.put(tool("music_playlist",
                    "播放音乐服务器里的歌单（连播整个歌单，可切下一首/上一首）：歌手歌单（如周杰伦、王菲、张学友）、我喜欢的、最近播放。用户说想听某歌手的歌、播放我喜欢的、放歌单、最近常听时调用。",
                    schema(plp, new JSONArray().put("name"))));

            // 2. music_control
            JSONObject mc = new JSONObject();
            mc.put("action", new JSONObject().put("type", "string")
                    .put("enum", new JSONArray().put("pause").put("resume").put("stop").put("next").put("prev"))
                    .put("description", "pause 暂停；resume 继续播放；stop 停止播放；next 下一首；prev 上一首"));
            arr.put(tool("music_control", "控制正在播放的音乐：暂停、继续、停止、下一首、上一首。", schema(mc, new JSONArray().put("action"))));

            // 3. app_open
            JSONObject ap = new JSONObject();
            ap.put("name", obj("name", "string", "应用名称，例如：设置、红果短剧、优酷、浏览器、当贝市场、百度网盘"));
            arr.put(tool("app_open", "打开设备上已安装的应用。用户说打开某个应用时调用。", schema(ap, new JSONArray().put("name"))));

            // 4. app_list
            arr.put(tool("app_list", "列出设备上已安装的常用应用名称（不确定有什么应用时先查）。", schema(null, null)));

            // 5. volume
            JSONObject vp = new JSONObject();
            vp.put("action", new JSONObject().put("type", "string")
                    .put("enum", new JSONArray().put("up").put("down").put("set").put("mute").put("unmute").put("get"))
                    .put("description", "up 调大；down 调小；set 设为指定百分比（配合 value）；mute 静音；unmute 取消静音；get 查询当前音量"));
            vp.put("value", obj("value", "integer", "当 action=set 时必填，0-100 的音量百分比"));
            arr.put(tool("volume", "调节或查询设备音量。", schema(vp, new JSONArray().put("action"))));

            // 6. time_now
            arr.put(tool("time_now", "查询当前的日期、星期和时间。用户问今天几号、星期几、几点时调用。", schema(null, null)));

            // 7. home
            arr.put(tool("home", "回到桌面、退出当前打开的应用。", schema(null, null)));

            // 8. device_reboot
            arr.put(tool("device_reboot",
                    "重启天猫精灵设备本身（重启小智盒子/机器）。只在用户明确要求「重启天猫精灵 / 重启设备 / 重启小智 / 重启盒子」时调用。",
                    schema(null, null)));
        } catch (Exception e) {
            android.util.Log.w(TAG, "lite tools build failed: " + e);
        }
        return arr;
    }

    // ------------------------------------------------------------ 工具分发

    String call(String name, JSONObject args) {
        try {
            if ("music_play".equals(name)) {
                String song = args.optString("song", "").trim();
                String singer = args.optString("singer", "").trim();
                if (song.length() == 0) {
                    if (singer.length() == 0) return "没说要听什么歌，请再问一下用户想听哪首歌。";
                    song = singer;
                    singer = "";
                }
                return svc.musicPlay(song, singer);
            }
            if ("music_playlist".equals(name)) {
                String n = args.optString("name", "").trim();
                if (n.length() == 0) return "没说要播放哪个歌单，请再问一下用户想听谁歌单或哪首歌。";
                return svc.musicPlayByName(n);
            }
            if ("music_control".equals(name)) {
                return svc.musicControl(args.optString("action", "").trim());
            }
            if ("app_open".equals(name)) {
                String n = args.optString("name", "").trim();
                if (n.length() == 0) return "没说要打开哪个应用。";
                return svc.openAppByName(n);
            }
            if ("app_list".equals(name)) {
                return svc.appListText();
            }
            if ("volume".equals(name)) {
                return svc.volumeAction(args.optString("action", "").trim(), args.optInt("value", -1));
            }
            if ("time_now".equals(name)) {
                return svc.timeNowText();
            }
            if ("home".equals(name)) {
                return svc.goHome();
            }
            if ("device_reboot".equals(name)) {
                return svc.rebootSoon();
            }
            return "没有这个工具：" + name;
        } catch (Throwable e) {
            android.util.Log.w(TAG, "lite tool " + name + " err: " + e);
            return "执行失败：" + e.getMessage();
        }
    }
}
