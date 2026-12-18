package com.cc10.xiaozhi;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.res.AssetManager;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Porcupine 离线唤醒（Android 版 libpv_porcupine.so + wakeup-free 激活绕过补丁）。
 *
 * 模型资源随 APK 放在 assets/pv/（porcupine_params.pv + 各内置英文词 ppn），
 * 首次唤醒或升级 APK 后解包到 files/models/pv/；ppn 平台绑定，Android 库只能用
 * AAR 自带的 Android 版 ppn（树莓派/Windows 版会被拒）。
 */
final class PvWake {

    static final String TAG = "CC10Assistant";
    static final String DIR = "models/pv";
    static final String MODEL = "porcupine_params.pv";
    private static boolean loaded;

    private PvWake() {}

    /** 显式从 nativeLibraryDir 加载补丁库（System.load 走绝对路径，避免 loadLibrary 找不到）。 */
    static synchronized void loadLib(Context ctx) {
        if (loaded) return;
        File f = new File(ctx.getApplicationInfo().nativeLibraryDir, "libpv_porcupine.so");
        System.load(f.getAbsolutePath());
        loaded = true;
        Log.i(TAG, "xz pv lib loaded " + f.getAbsolutePath()
                + " ver=" + ai.picovoice.porcupine.PvBridge.version()
                + " rate=" + ai.picovoice.porcupine.PvBridge.sampleRate()
                + " frame=" + ai.picovoice.porcupine.PvBridge.frameLength());
    }

    /** 把 assets/pv 解包到 files/models/pv（按 APK lastUpdateTime 判断是否需重解）。 */
    static synchronized File ensureAssets(Context ctx) {
        File dir = new File(ctx.getFilesDir(), DIR);
        long stamp = 0;
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            stamp = pi.lastUpdateTime;
        } catch (Exception ignored) {}
        File stampFile = new File(dir, "stamp");
        if (dir.isDirectory() && stampFile.isFile() && stamp > 0) {
            try {
                FileInputStream in = new FileInputStream(stampFile);
                byte[] b = new byte[32];
                int n = in.read(b);
                in.close();
                long cur = Long.parseLong(new String(b, 0, n).trim());
                if (cur == stamp && new File(dir, MODEL).length() > 0) return dir;
            } catch (Exception ignored) {}
        }
        try {
            AssetManager am = ctx.getAssets();
            String[] names = am.list("pv");
            if (names == null || names.length == 0) {
                Log.w(TAG, "xz pv: no assets/pv");
                return null;
            }
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            byte[] buf = new byte[16384];
            for (String n : names) {
                InputStream in = am.open("pv/" + n);
                FileOutputStream out = new FileOutputStream(new File(dir, n));
                int k;
                while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
                out.flush();
                out.close();
                in.close();
            }
            if (stamp > 0) {
                FileOutputStream so = new FileOutputStream(stampFile);
                so.write(Long.toString(stamp).getBytes("UTF-8"));
                so.close();
            }
            Log.i(TAG, "xz pv: unpacked assets/pv (" + names.length + " files) -> " + dir);
            return dir;
        } catch (Exception e) {
            Log.w(TAG, "xz pv: unpack failed " + e);
            return null;
        }
    }

    /** 初始化引擎；返回原生句柄（用完后 delete）。 */
    static long init(Context ctx, String ppn, float sens) throws Exception {
        File dir = ensureAssets(ctx);
        if (dir == null) throw new IllegalStateException("pv assets missing");
        File fModel = new File(dir, MODEL);
        File fPpn = new File(dir, ppn);
        if (!fPpn.isFile()) throw new IllegalStateException("pv ppn missing: " + ppn);
        loadLib(ctx);
        return ai.picovoice.porcupine.PvBridge.init(
                fModel.getAbsolutePath(),
                new String[]{fPpn.getAbsolutePath()},
                new float[]{sens});
    }

    static int process(long handle, short[] frame) throws Exception {
        return ai.picovoice.porcupine.PvBridge.process(handle, frame);
    }

    static int frameLength() {
        return ai.picovoice.porcupine.PvBridge.frameLength();
    }

    static void delete(long handle) {
        if (handle == 0) return;
        try { ai.picovoice.porcupine.PvBridge.delete(handle); } catch (Throwable ignored) {}
    }
}
