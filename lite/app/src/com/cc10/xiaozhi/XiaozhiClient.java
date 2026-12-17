package com.cc10.xiaozhi;

import android.util.Log;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 小智 WebSocket 协议（移植自 phone-ai-assistant/XiaozhiClient.kt）。
 *
 * 一条连接上跑完「听 → 想 → 说」：上行是原始 Opus 帧，下行也是，
 * 中间夹着 JSON 控制消息（hello / stt / tts / llm / mcp）。
 */
final class XiaozhiClient {

    static final String TAG = "CC10Assistant";

    interface Listener {
        void onConnected();
        void onSessionReady();
        void onSpeechText(String text);
        void onReplyText(String text);
        void onTtsStart(int sampleRate);
        void onTtsAudio(short[] pcm);
        void onTtsStop();
        void onMcp(JSONObject payload);
        void onClosed(String reason);
        void onAlert(String status, String message);
    }

    private final String url;
    private final String deviceId;
    private final String clientId;
    private final String token;
    private final Listener listener;
    private final OpusCodec codec = new OpusCodec();

    private WsClient ws;
    private volatile String sessionId = "";
    private volatile boolean ready;
    private volatile int ttsRate = 24000;
    private volatile boolean ttsStarted;
    private volatile boolean mutingPlaceholder;
    private volatile int decodeErrors;
    private volatile int audioFrames;

    XiaozhiClient(String url, String deviceId, String clientId, String token, Listener listener) {
        this.url = url;
        this.deviceId = deviceId;
        this.clientId = clientId;
        this.token = token;
        this.listener = listener;
    }

    boolean isReady() { return ready; }

    /** 服务端 hello 里报的 TTS 采样率（默认 24000），给播放器预热用。 */
    int ttsSampleRate() { return ttsRate; }

    void connect() {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("Protocol-Version", "1");
        h.put("Device-Id", deviceId);
        h.put("Client-Id", clientId);
        h.put("Authorization", "Bearer " + token);
        ws = new WsClient(url, h, new WsClient.Listener() {
            @Override public void onOpen() {
                Log.i(TAG, "xz ws connected");
                try {
                    JSONObject hello = new JSONObject();
                    hello.put("type", "hello");
                    hello.put("version", 1);
                    hello.put("transport", "websocket");
                    // 只报 mcp：报 aec 会被服务端直接断开（2026-12 起，不回 hello 也不回 ping）
                    JSONObject features = new JSONObject();
                    features.put("mcp", true);
                    hello.put("features", features);
                    JSONObject ap = new JSONObject();
                    ap.put("format", "opus");
                    ap.put("sample_rate", OpusCodec.INPUT_RATE);
                    ap.put("channels", 1);
                    ap.put("frame_duration", OpusCodec.FRAME_MS);
                    hello.put("audio_params", ap);
                    ws.sendText(hello.toString());
                    listener.onConnected();
                } catch (Exception e) {
                    Log.w(TAG, "xz hello failed", e);
                }
            }

            @Override public void onText(String text) {
                handleJson(text);
            }

            @Override public void onBinary(byte[] data, int len) {
                handleBinary(data, len);
            }

            @Override public void onClosed(String reason) {
                ready = false;
                listener.onClosed(reason);
            }
        });
        ws.connect();
    }

    private void handleJson(String text) {
        try {
            JSONObject json = new JSONObject(text);
            String type = json.optString("type");
            String sub = json.optString("state");
            String brief = text.length() > 200 ? text.substring(0, 200) : text;
            Log.i(TAG, "xz< " + type + (sub.length() > 0 ? "/" + sub : "") + " " + brief);

            if ("hello".equals(type)) {
                sessionId = json.optString("session_id");
                JSONObject ap = json.optJSONObject("audio_params");
                if (ap != null) {
                    int r = ap.optInt("sample_rate");
                    if (r > 0) ttsRate = r;
                }
                ready = true;
                listener.onSessionReady();
            } else if ("stt".equals(type)) {
                String said = json.optString("text");
                if (said.length() > 0) listener.onSpeechText(said);
            } else if ("llm".equals(type)) {
                String t = json.optString("text");
                if (t.length() > 0) listener.onReplyText(t);
            } else if ("mcp".equals(type)) {
                JSONObject payload = json.optJSONObject("payload");
                if (payload != null) listener.onMcp(payload);
            } else if ("alert".equals(type)) {
                listener.onAlert(json.optString("status"), json.optString("message"));
            } else if ("goodbye".equals(type)) {
                ttsStarted = false;
                Log.i(TAG, "xz goodbye: " + json.optString("reason"));
            } else if ("tts".equals(type)) {
                if ("start".equals(sub)) {
                    int r = json.optInt("sample_rate");
                    if (r > 0) ttsRate = r;
                    mutingPlaceholder = false;
                    listener.onTtsStart(ttsRate);
                } else if ("sentence_start".equals(sub)) {
                    String line = json.optString("text");
                    // "%xxx" 是服务端给工具调用占的位，不是要念的话
                    if (line != null && line.trim().startsWith("%")) {
                        mutingPlaceholder = true;
                        Log.i(TAG, "xz tts placeholder, audio muted: " + line.trim());
                    } else if (line != null && line.length() > 0) {
                        mutingPlaceholder = false;
                        listener.onReplyText(line);
                    }
                } else if ("stop".equals(sub)) {
                    ttsStarted = false;
                    mutingPlaceholder = false;
                    Log.i(TAG, "xz tts done frames=" + audioFrames + " decodeErrors=" + decodeErrors);
                    audioFrames = 0;
                    decodeErrors = 0;
                    listener.onTtsStop();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "xz bad json: " + (text != null && text.length() > 80 ? text.substring(0, 80) : text));
        }
    }

    private void handleBinary(byte[] data, int len) {
        if (len < 2) return;
        if (mutingPlaceholder) return;
        if (!ttsStarted) {
            ttsStarted = true;
            Log.i(TAG, "xz tts audio first frame, rate=" + ttsRate);
            listener.onTtsStart(ttsRate);
        }
        audioFrames++;
        try {
            byte[] packet = (len == data.length) ? data : java.util.Arrays.copyOf(data, len);
            short[] pcm = codec.decode(packet, ttsRate);
            if (pcm.length > 0) listener.onTtsAudio(pcm);
        } catch (Exception e) {
            if (decodeErrors++ < 3) Log.w(TAG, "xz opus decode fail: " + e.getMessage());
        }
    }

    void startListening(String mode) {
        if (!ready) return;
        try {
            send(json("listen").put("state", "start").put("mode", mode).toString());
        } catch (Exception e) {
            Log.w(TAG, "xz startListening err", e);
        }
    }

    void stopListening() {
        if (!ready) return;
        try {
            send(json("listen").put("state", "stop").toString());
        } catch (Exception e) {
            Log.w(TAG, "xz stopListening err", e);
        }
    }

    /** 用打字代替说话：listen/detect 带上 text，云端照常走 LLM → TTS。 */
    void sendText(String text) {
        if (!ready) return;
        try {
            send(json("listen").put("state", "detect").put("text", text).toString());
        } catch (Exception e) {
            Log.w(TAG, "xz sendText err", e);
        }
    }

    void abort() { abort("wake_word_detected"); }

    void abort(String reason) {
        if (!ready) return;
        try {
            send(json("abort").put("reason", reason).toString());
        } catch (Exception e) {
            Log.w(TAG, "xz abort err", e);
        }
    }

    void sendAudio(byte[] frame) {
        WsClient w = ws;
        if (w == null) return;
        try {
            w.sendBinary(frame, frame.length);
        } catch (Exception e) {
            Log.w(TAG, "xz sendAudio err: " + e.getMessage());
        }
    }

    void sendMcp(JSONObject payload) {
        try {
            JSONObject m = new JSONObject();
            m.put("session_id", sessionId);
            m.put("type", "mcp");
            m.put("payload", payload);
            send(m.toString());
        } catch (Exception e) {
            Log.w(TAG, "xz sendMcp err", e);
        }
    }

    void close() {
        ready = false;
        WsClient w = ws;
        ws = null;
        if (w != null) w.close();
    }

    private JSONObject json(String type) {
        try {
            JSONObject o = new JSONObject();
            o.put("session_id", sessionId);
            o.put("type", type);
            return o;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void send(String payload) {
        WsClient w = ws;
        if (w == null) return;
        String brief = payload.length() > 160 ? payload.substring(0, 160) : payload;
        Log.i(TAG, "xz> " + brief);
        try {
            w.sendText(payload);
        } catch (Exception e) {
            Log.w(TAG, "xz send err: " + e.getMessage());
        }
    }
}
