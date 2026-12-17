package com.cc10.xiaozhi;

import java.util.Calendar;

/**
 * 本地即时命令（照 freefall 的「零模型即时命令」+ phone-ai-assistant/QuickCmd 抄过来）。
 *
 * 云端一轮「识别→首句→首音」要好几秒；「暂停播放」「静音」「打开设置」「现在几点」
 * 这类话答案固定、动作简单，没必要等云端大模型。云端语音识别结果一到
 * （XiaozhiBridge.onSpeechText），认出是这类句子就短路：本地执行 + 本地出声。
 *
 * 只做「听懂了没」和「怎么答」的纯逻辑；白名单之外的话一律返回 null，交给云端，
 * 宁可漏认也别误认。
 */
final class LiteQuick {

    static final int K_CLOCK = 1;
    static final int K_OPEN_APP = 2;
    static final int K_VOLUME = 3;
    static final int K_MUSIC = 4;
    static final int K_HOME = 5;
    static final int K_POWER = 6;

    static final int CLOCK_TIME = 1;
    static final int CLOCK_DATE = 2;
    static final int CLOCK_WEEKDAY = 3;

    static final class Cmd {
        int kind;
        int clockKind;
        String app;
        String action;
        int value;

        @Override public String toString() {
            switch (kind) {
                case K_CLOCK: return "clock(" + clockKind + ")";
                case K_OPEN_APP: return "open(" + app + ")";
                case K_VOLUME: return "volume(" + action + (value >= 0 ? "," + value : "") + ")";
                case K_MUSIC: return "music(" + action + ")";
                case K_HOME: return "home";
                case K_POWER: return "power(" + action + ")";
                default: return "?";
            }
        }
    }

    /** 句尾语气词，识别出来不影响意思，匹配前先削掉。 */
    private static final String TAIL = "啊呀啦吧呢吗嘛哦喔哈呗吖㗎喇囉咩";

    static String clean(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (!Character.isWhitespace(c)) sb.append(c);
        }
        String s = sb.toString();
        while (s.length() > 0) {
            char c = s.charAt(s.length() - 1);
            if (TAIL.indexOf(c) >= 0 || "。！？!?.,，、~～…".indexOf(c) >= 0) {
                s = s.substring(0, s.length() - 1);
            } else break;
        }
        while (s.length() > 0 && "，,。".indexOf(s.charAt(0)) >= 0) s = s.substring(1);
        return s;
    }

    /** 削掉尾部「一下 / 下」这类软尾巴（「打开微信一下」「暂停一下」）。 */
    static String stripSoftTail(String raw) {
        String s = raw == null ? "" : raw.trim();
        String[] tails = {"一下下", "一下", "下"};
        boolean changed = true;
        while (changed && s.length() > 0) {
            changed = false;
            for (String t : tails) {
                if (s.endsWith(t) && s.length() > t.length()) {
                    s = s.substring(0, s.length() - t.length());
                    changed = true;
                }
            }
        }
        return s;
    }

    private static boolean inSet(String s, String... arr) {
        for (String x : arr) if (x.equals(s)) return true;
        return false;
    }

    // ------------------------------------------------------------ 数字（0~100，阿拉伯或中文）

    static int parseNumber(String s) {
        if (s == null || s.length() == 0) return -1;
        boolean digits = true;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) { digits = false; break; }
        }
        if (digits) {
            try { return Integer.parseInt(s); } catch (Exception e) { return -1; }
        }
        final String cn = "零一二两三四五六七八九";
        int total = 0, cur = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '两') { cur = 2; continue; }
            int d = cn.indexOf(c);
            if (d >= 0) { cur = d; continue; }
            if (c == '十') {
                if (cur == 0) cur = 1;
                total += cur * 10;
                cur = 0;
                continue;
            }
            if (c == '百') {
                if (cur == 0) cur = 1;
                total += cur * 100;
                cur = 0;
                continue;
            }
            return -1;
        }
        return total + cur;
    }

    // ------------------------------------------------------------ 解析

    private static final String[] MUSIC_PAUSE = {
            "暂停", "暂停播放", "暂停音乐", "暂停放歌", "音乐暂停", "先暂停", "先暂停播放",
            "把音乐暂停", "把歌暂停", "停一下音乐"
    };
    private static final String[] MUSIC_RESUME = {
            "继续", "继续播放", "继续放", "继续放歌", "继续听", "接着放", "接着播放",
            "恢复播放", "继续播", "继续播放音乐"
    };
    private static final String[] MUSIC_STOP = {
            "停止播放", "停止音乐", "停止放歌", "关掉音乐", "关闭音乐", "别放了", "不要放了", "停止"
    };
    private static final String[] MUSIC_NEXT = {
            "下一首", "下一首歌", "下一曲", "下首歌", "切歌", "换一首", "换首歌", "换一首歌"
    };
    private static final String[] MUSIC_PREV = {
            "上一首", "上一首歌", "上一曲", "上首歌"
    };

    private static final String[] VOL_UP = {
            "声音大一点", "声音大点", "大声一点", "大声点", "音量大一点", "音量调大", "音量调大一点",
            "把声音调大", "调大音量", "声音调大", "声音大一些", "大点声"
    };
    private static final String[] VOL_DOWN = {
            "声音小一点", "声音小点", "小声一点", "小声点", "音量小一点", "音量调小", "音量调小一点",
            "把声音调小", "调小音量", "声音调小", "声音小一些", "小点声", "声音太大了"
    };
    private static final String[] VOL_MUTE = {
            "静音", "关闭声音", "关掉声音", "音量静音", "把声音关掉", "静音吧"
    };
    private static final String[] VOL_UNMUTE = {
            "取消静音", "解除静音", "打开声音", "恢复声音", "取消静音吧", "解除静音吧"
    };

    private static final String[] HOME = {
            "回到桌面", "回桌面", "回主页", "回到主页", "回主界面", "回到主界面",
            "回首页", "回到首页", "退出到桌面", "回电视主页", "回到电视主页"
    };

    private static final String[] POWER_REBOOT = {
            "重启", "重新启动", "重启设备", "重启天猫精灵", "重启小智", "重启盒子",
            "重启一下天猫精灵", "重启一下设备", "重新启动天猫精灵", "重启机器", "重启一下小智"
    };

    /** 认出是本地即时命令就返回它；不是（或者拿不准）返回 null，交给云端。 */
    static Cmd parse(String raw) {
        String s = clean(raw);
        if (s.length() == 0) return null;
        String t = stripSoftTail(s);

        Cmd c;
        // 1) 音乐控制
        if (inSet(t, MUSIC_PAUSE)) { c = new Cmd(); c.kind = K_MUSIC; c.action = "pause"; return c; }
        if (inSet(t, MUSIC_RESUME)) { c = new Cmd(); c.kind = K_MUSIC; c.action = "resume"; return c; }
        if (inSet(t, MUSIC_STOP)) { c = new Cmd(); c.kind = K_MUSIC; c.action = "stop"; return c; }
        if (inSet(t, MUSIC_NEXT)) { c = new Cmd(); c.kind = K_MUSIC; c.action = "next"; return c; }
        if (inSet(t, MUSIC_PREV)) { c = new Cmd(); c.kind = K_MUSIC; c.action = "prev"; return c; }

        // 2) 音量
        if (inSet(t, VOL_UP)) { c = new Cmd(); c.kind = K_VOLUME; c.action = "up"; c.value = -1; return c; }
        if (inSet(t, VOL_DOWN)) { c = new Cmd(); c.kind = K_VOLUME; c.action = "down"; c.value = -1; return c; }
        if (inSet(t, VOL_MUTE)) { c = new Cmd(); c.kind = K_VOLUME; c.action = "mute"; c.value = -1; return c; }
        if (inSet(t, VOL_UNMUTE)) { c = new Cmd(); c.kind = K_VOLUME; c.action = "unmute"; c.value = -1; return c; }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "^(?:把|将)?(?:音量|声音)(?:调到|调成|调至|设置为|设成|开到|改为|为)?(?:百分之)?([0-9零一二两三四五六七八九十百]+)(?:%|％)?$")
                .matcher(t);
        if (m.matches()) {
            int v = parseNumber(m.group(1));
            if (v >= 0 && v <= 100) {
                c = new Cmd();
                c.kind = K_VOLUME;
                c.action = "set";
                c.value = v;
                return c;
            }
        }

        // 3) 回桌面
        if (inSet(t, HOME)) { c = new Cmd(); c.kind = K_HOME; return c; }

        // 3b) 重启设备本身
        if (inSet(t, POWER_REBOOT)) { c = new Cmd(); c.kind = K_POWER; c.action = "reboot"; return c; }

        // 4) 时间 / 日期 / 星期
        String q = t.replaceFirst("^(?:请问|麻烦|帮我|问一下|告诉我)+", "");
        q = q.replaceFirst("^(?:现在|目前|这会儿|今天|今日)+", "");
        q = q.replaceFirst("^是", "");
        if (q.matches("^(?:几点|几点钟|什么时间|多少点|啥时间)(?:了|啦|钟|钟了|啊)?$")) {
            c = new Cmd(); c.kind = K_CLOCK; c.clockKind = CLOCK_TIME; return c;
        }
        if (q.matches("^(?:星期几|礼拜几|周几)(?:了|啦)?$")) {
            c = new Cmd(); c.kind = K_CLOCK; c.clockKind = CLOCK_WEEKDAY; return c;
        }
        if (q.matches("^(?:几号|几月几号|几月几日|几多号|日期|什么日子)(?:了|啦)?$")) {
            c = new Cmd(); c.kind = K_CLOCK; c.clockKind = CLOCK_DATE; return c;
        }

        // 5) 打开应用（是否能解析成具体应用由调用方判断；解析不到就不短路，交云端）
        java.util.regex.Matcher om = java.util.regex.Pattern.compile(
                "^(?:请|帮我|麻烦)?(?:打开一下|打开|开一下|开启|启动|点开|开下|开)(.+)$")
                .matcher(t);
        if (om.matches()) {
            String app = om.group(1).trim();
            if (app.length() > 0 && app.length() <= 16) {
                c = new Cmd();
                c.kind = K_OPEN_APP;
                c.app = app;
                return c;
            }
        }
        return null;
    }

    // ------------------------------------------------------------ 本地播报文案

    static String clockText(int kind, long nowMs) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(nowMs);
        String[] wd = {"日", "一", "二", "三", "四", "五", "六"};
        if (kind == CLOCK_TIME) {
            int h = cal.get(Calendar.HOUR_OF_DAY);
            int mi = cal.get(Calendar.MINUTE);
            if (mi == 0) return "现在是" + h + "点整。";
            return "现在是" + h + "点" + (mi < 10 ? "零" + mi : String.valueOf(mi)) + "分。";
        }
        if (kind == CLOCK_WEEKDAY) {
            return "今天是星期" + wd[cal.get(Calendar.DAY_OF_WEEK) - 1] + "。";
        }
        if (kind == CLOCK_DATE) {
            return "今天是" + (cal.get(Calendar.MONTH) + 1) + "月" + cal.get(Calendar.DAY_OF_MONTH) + "日。";
        }
        return "";
    }

    /** 音量 set 的本地播报文案（动态，需要现场合成；其余快答文案走固定缓存）。 */
    static String volumeSetText(int value) {
        return "音量已调到百分之" + value + "。";
    }
}
