package com.cc10.assistant;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * 定位 / 解包 sherpa-onnx KWS 模型。
 *
 * 盒子上 /data/data/com.cc10.assistant/files/models/kws 已经放好了 int8 模型
 * （encoder-epoch-12-...int8.onnx 这类长文件名），优先直接用；
 * 万一数据被清了，就从 APK 的 assets/kws 拷一份回来。
 */
final class KwsModel {

    static final String TAG = "CC10Assistant";
    static final String DIR = "models/kws";
    private static volatile File cached;

    private KwsModel() {}

    static synchronized File ensure(Context ctx) {
        if (cached != null && usable(cached)) return cached;

        File dir = new File(ctx.getFilesDir(), DIR);
        if (usable(dir)) {
            cached = dir;
            return dir;
        }

        try {
            AssetManager am = ctx.getAssets();
            String[] names = am.list("kws");
            if (names == null || names.length == 0) {
                Log.w(TAG, "xz kws: no model on device and no assets/kws");
                return null;
            }
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(TAG, "xz kws: mkdir failed " + dir);
                return null;
            }
            for (String n : names) {
                InputStream in = am.open("kws/" + n);
                FileOutputStream out = new FileOutputStream(new File(dir, n));
                byte[] buf = new byte[8192];
                int k;
                while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
                out.flush();
                out.close();
                in.close();
            }
            if (usable(dir)) {
                cached = dir;
                Log.i(TAG, "xz kws: unpacked assets/kws -> " + dir);
                return dir;
            }
        } catch (Exception e) {
            Log.w(TAG, "xz kws: unpack failed: " + e.getMessage());
        }
        return null;
    }

    static boolean usable(File dir) {
        return encoderOf(dir) != null && decoderOf(dir) != null && joinerOf(dir) != null
                && new File(dir, "tokens.txt").isFile();
    }

    static File encoderOf(File dir) { return find(dir, "encoder"); }
    static File decoderOf(File dir) { return find(dir, "decoder"); }
    static File joinerOf(File dir) { return find(dir, "joiner"); }

    private static File find(File dir, String prefix) {
        if (dir == null) return null;
        File f = new File(dir, prefix + ".onnx");
        if (f.isFile() && f.length() > 0) return f;
        File[] list = dir.listFiles();
        if (list != null) {
            for (File x : list) {
                String n = x.getName();
                if (n.startsWith(prefix) && n.endsWith(".onnx") && x.isFile() && x.length() > 0) return x;
            }
        }
        return null;
    }
}
