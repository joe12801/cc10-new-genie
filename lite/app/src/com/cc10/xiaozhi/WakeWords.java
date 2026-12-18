package com.cc10.xiaozhi;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.HashSet;
import java.util.Set;

/**
 * 唤醒词表（移植自 phone-ai-assistant/WakeWords.kt）。
 *
 * sherpa-onnx 中文 KWS（zipformer2）的 tokens.txt 是整套带声调的拼音声韵母表，
 * 换词不用重训模型：把词的拼音拼成一行写进 keywords.txt 即可。
 * 格式：每字拆成「声母 + 带调韵母」，空格分开，行尾 @ 后面跟给人看的名字。
 * 声调必须写在韵母上（iǎo、āo、īng），写成 "xiao zhi" 一个 token 都对不上。
 */
final class WakeWords {

    static final String TAG = "CC10Assistant";
    static final String DEFAULT = "小智小智";

    // ---- 引擎选择：xz_wake_engine = "porcupine"（默认）| "sherpa"（回退旧中文 KWS）----
    static final String ENGINE_KEY = "xz_wake_engine";
    static final String ENGINE_PORCUPINE = "porcupine";
    static final String ENGINE_SHERPA = "sherpa";
    /** Porcupine 引擎当前使用的内置英文唤醒词（Android AAR 自带 Android 版 ppn）。 */
    static final String PV_WAKE = "Hey Google";
    static final String PV_PPN = "hey_google.ppn";
    /** 灵敏度 0.0~1.0（xz_pv_sens 可调；越大越灵敏、误唤醒也越多）。 */
    static final float PV_SENS_DEFAULT = 0.5f;

    /** 预置词，均已核对设备 tokens.txt 里每个 token 存在 */
    static final String[][] PRESETS = {
            {"小智小智", "x iǎo zh ì x iǎo zh ì"},
            {"小智", "x iǎo zh ì"},
            {"你好小智", "n ǐ h ǎo x iǎo zh ì"},
            {"天猫精灵", "t iān m āo j īng l íng"},
            {"你好天猫", "n ǐ h ǎo t iān m āo"},
            {"小爱同学", "x iǎo ài t óng x ué"},
            {"豆包豆包", "d òu b āo d òu b āo"},
            {"嘿小智", "h ēi x iǎo zh ì"},
    };

    private WakeWords() {}

    static boolean isPorcupine(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences("xz", Context.MODE_PRIVATE);
            String e = sp.getString(ENGINE_KEY, ENGINE_PORCUPINE);
            return !ENGINE_SHERPA.equalsIgnoreCase(e == null ? "" : e.trim());
        } catch (Exception e) {
            return true;
        }
    }

    static float pvSensitivity(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences("xz", Context.MODE_PRIVATE);
            String s = sp.getString("xz_pv_sens", "");
            if (s != null && s.trim().length() > 0) {
                float v = Float.parseFloat(s.trim());
                if (v > 0.0f && v < 1.0f) return v;
            }
        } catch (Exception ignored) {}
        return PV_SENS_DEFAULT;
    }

    /** 界面上显示的唤醒词：Porcupine 引擎固定 Hey Google；sherpa 用配置里的中文词。 */
    static String display(Context ctx, String cfgWord) {
        return isPorcupine(ctx) ? PV_WAKE : labelOf(cfgWord);
    }

    static String pinyinOf(String word) {
        String w = word == null ? "" : word.trim();
        for (String[] p : PRESETS) {
            if (p[0].equals(w)) return p[1];
        }
        return w;
    }

    static String labelOf(String word) {
        String w = word == null ? "" : word.trim();
        return w.length() == 0 ? DEFAULT : w;
    }

    static String lineOf(String word) {
        return pinyinOf(word) + " @" + labelOf(word);
    }

    /**
     * 把当前唤醒词落到模型目录的 keywords.txt 上。
     * 拼音里只要有一个 token 不在词表里就整串退回默认词——写进去 sherpa 会直接 abort。
     * 返回真正生效的那一行。
     */
    static String install(File dir, String word) {
        Set<String> tokens = tokensOf(dir);
        String want = labelOf(word);
        String line = lineOf(want);
        if (!valid(line, tokens)) {
            Log.w(TAG, "xz wake word \"" + want + "\" pinyin not in tokens, fallback " + DEFAULT);
            line = lineOf(DEFAULT);
        }
        File f = new File(dir, "keywords.txt");
        try {
            String cur = f.exists() ? readText(f).trim() : "";
            if (!line.equals(cur)) {
                FileOutputStream out = new FileOutputStream(f);
                out.write((line + "\n").getBytes("UTF-8"));
                out.flush();
                out.close();
                Log.i(TAG, "xz wake word -> " + line);
            }
        } catch (Exception e) {
            Log.w(TAG, "xz keywords.txt write failed: " + e.getMessage());
        }
        return line;
    }

    private static boolean valid(String line, Set<String> tokens) {
        int at = line.indexOf('@');
        String body = (at >= 0 ? line.substring(0, at) : line).trim();
        if (body.length() == 0) return false;
        String[] parts = body.split("\\s+");
        for (String t : parts) {
            if (t.length() > 0 && !tokens.contains(t)) return false;
        }
        return true;
    }

    private static Set<String> tokensOf(File dir) {
        Set<String> set = new HashSet<String>();
        File f = new File(dir, "tokens.txt");
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String l;
            while ((l = r.readLine()) != null) {
                int sp = l.indexOf(' ');
                String t = (sp >= 0 ? l.substring(0, sp) : l).trim();
                if (t.length() > 0) set.add(t);
            }
            r.close();
        } catch (Exception e) {
            Log.w(TAG, "xz tokens.txt read failed: " + e.getMessage());
        }
        return set;
    }

    private static String readText(File f) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String l;
        while ((l = r.readLine()) != null) sb.append(l).append('\n');
        r.close();
        return sb.toString();
    }
}
