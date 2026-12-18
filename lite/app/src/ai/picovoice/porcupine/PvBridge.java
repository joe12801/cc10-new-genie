package ai.picovoice.porcupine;

/**
 * 最小桥：把 PorcupineNative（package-private）暴露给 com.cc10.xiaozhi.PvWake。
 * 厂商 Java 层（Porcupine/Builder）会强制校验 R.raw 资源，自己封装更轻，只依赖原生库。
 * accessKey 传空串：CC10 上用的是 wakeup-free 的激活绕过补丁库，不走授权校验。
 */
public final class PvBridge {

    private PvBridge() {}

    public static String version() {
        return PorcupineNative.getVersion();
    }

    public static int frameLength() {
        return PorcupineNative.getFrameLength();
    }

    public static int sampleRate() {
        return PorcupineNative.getSampleRate();
    }

    public static long init(String modelPath, String[] keywordPaths, float[] sensitivities)
            throws PorcupineException {
        return PorcupineNative.init("", modelPath, keywordPaths, sensitivities);
    }

    public static void delete(long handle) {
        PorcupineNative.delete(handle);
    }

    public static int process(long handle, short[] frame) throws PorcupineException {
        return PorcupineNative.process(handle, frame);
    }
}
