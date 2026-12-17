package com.cc10.assistant;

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
