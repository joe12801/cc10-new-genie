package com.cc10.assistant;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Map;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 最小 WebSocket 客户端（RFC 6455，ws:// 与 wss://）。
 *
 * 只用标准 Socket + SSLSocket，不引入 okhttp：盒子只有 1GB 内存，APK 越小越好。
 * 支持文本/二进制帧、分片重组、ping/pong、close；20 秒发一次 ping 保活。
 */
final class WsClient {

    static final String TAG = "CC10Assistant";

    interface Listener {
        void onOpen();
        void onText(String text);
        void onBinary(byte[] data, int len);
        void onClosed(String reason);
    }

    private final String url;
    private final Map<String, String> headers;
    private final Listener listener;
    private final SecureRandom rnd = new SecureRandom();
    private final Object writeLock = new Object();

    private volatile Socket socket;
    private volatile InputStream in;
    private volatile OutputStream out;
    private volatile boolean closed;
    private volatile boolean localClose;
    private volatile boolean notified;
    private Thread reader;
    private Thread pinger;

    WsClient(String url, Map<String, String> headers, Listener listener) {
        this.url = url;
        this.headers = headers;
        this.listener = listener;
    }

    void connect() {
        reader = new Thread(new Runnable() {
            @Override public void run() { runLoop(); }
        }, "xz-ws");
        reader.setDaemon(true);
        reader.start();
    }

    boolean isOpen() {
        Socket s = socket;
        return !closed && s != null && !s.isClosed();
    }

    private void runLoop() {
        String reason = "closed";
        try {
            // java.net.URL 不认 ws/wss 协议，换成等价的 http/https 只用来拆 host/port/path
            String raw = url;
            String scheme;
            if (raw.startsWith("wss://")) {
                scheme = "wss";
                raw = "https://" + raw.substring(6);
            } else if (raw.startsWith("ws://")) {
                scheme = "ws";
                raw = "http://" + raw.substring(5);
            } else {
                throw new IOException("unsupported ws url: " + url);
            }
            URL u = new URL(raw);
            String host = u.getHost();
            int port = u.getPort() > 0 ? u.getPort() : ("wss".equals(scheme) ? 443 : 80);
            String path = u.getFile();
            if (path == null || path.length() == 0) path = "/";

            Socket s;
            if ("wss".equals(scheme)) {
                SSLSocket ss = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
                ss.connect(new InetSocketAddress(host, port), 12000);
                try {
                    SSLParameters p = ss.getSSLParameters();
                    p.setServerNames(Collections.singletonList(new SNIHostName(host)));
                    ss.setSSLParameters(p);
                } catch (Throwable ignored) {}
                ss.startHandshake();
                s = ss;
            } else {
                s = new Socket();
                s.connect(new InetSocketAddress(host, port), 12000);
            }
            s.setTcpNoDelay(true);
            s.setSoTimeout(0);
            socket = s;
            in = new BufferedInputStream(s.getInputStream());
            out = s.getOutputStream();

            // ---- HTTP 升级握手 ----
            byte[] nonce = new byte[16];
            rnd.nextBytes(nonce);
            String key = android.util.Base64.encodeToString(nonce, android.util.Base64.NO_WRAP);
            StringBuilder sb = new StringBuilder();
            sb.append("GET ").append(path).append(" HTTP/1.1\r\n");
            sb.append("Host: ").append(host);
            if (!((port == 443 && "wss".equals(scheme)) || (port == 80 && "ws".equals(scheme)))) {
                sb.append(':').append(port);
            }
            sb.append("\r\n");
            sb.append("Upgrade: websocket\r\n");
            sb.append("Connection: Upgrade\r\n");
            sb.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
            sb.append("Sec-WebSocket-Version: 13\r\n");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            sb.append("\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();

            String resp = readHttpHead(in);
            int lineEnd = resp.indexOf("\r\n");
            String status = lineEnd > 0 ? resp.substring(0, lineEnd) : resp;
            if (!status.contains(" 101")) throw new IOException("ws handshake failed: " + status);
            if (localClose) throw new IOException("closed locally");

            closed = false;
            Log.i(TAG, "xz ws open " + host + path);
            listener.onOpen();
            startPing();

            // ---- 读帧 ----
            ByteArrayOutputStream frag = null;
            int fragOp = 0;
            while (!closed) {
                int b0 = in.read();
                if (b0 < 0) { reason = "eof"; break; }
                int b1 = in.read();
                if (b1 < 0) { reason = "eof"; break; }
                boolean fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    int x = in.read();
                    int y = in.read();
                    if (x < 0 || y < 0) { reason = "eof"; break; }
                    len = ((x & 0xFF) << 8) | (y & 0xFF);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        int c = in.read();
                        if (c < 0) throw new IOException("eof");
                        len = (len << 8) | (c & 0xFF);
                    }
                }
                if (len < 0 || len > 4L * 1024 * 1024) throw new IOException("frame too large: " + len);
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    readFully(in, mask, 0, 4);
                }
                byte[] payload = new byte[(int) len];
                if (len > 0) readFully(in, payload, 0, (int) len);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                }

                if (op == 0x8) {
                    reason = "server close" + closeInfo(payload);
                    try { sendFrame(0x8, new byte[0], 0, 0); } catch (Exception ignored) {}
                    break;
                } else if (op == 0x9) {
                    try { sendFrame(0xA, payload, 0, payload.length); } catch (Exception ignored) {}
                } else if (op == 0xA) {
                    // pong：收到就行
                } else if (op == 0x1 || op == 0x2) {
                    if (fin) {
                        deliver(op, payload);
                    } else {
                        frag = new ByteArrayOutputStream();
                        frag.write(payload);
                        fragOp = op;
                    }
                } else if (op == 0x0) {
                    if (frag != null) {
                        frag.write(payload);
                        if (fin) {
                            deliver(fragOp, frag.toByteArray());
                            frag = null;
                        }
                    }
                }
            }
        } catch (Throwable e) {
            if (!localClose) {
                reason = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
        } finally {
            closed = true;
            closeQuietly();
            if (!localClose && !notified) {
                notified = true;
                Log.w(TAG, "xz ws closed: " + reason);
                try {
                    listener.onClosed(reason);
                } catch (Exception ignored) {}
            }
        }
    }

    private void deliver(int op, byte[] payload) {
        try {
            if (op == 0x1) {
                listener.onText(new String(payload, StandardCharsets.UTF_8));
            } else {
                listener.onBinary(payload, payload.length);
            }
        } catch (Exception e) {
            Log.w(TAG, "xz ws deliver err", e);
        }
    }

    private void startPing() {
        pinger = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    while (!closed) {
                        Thread.sleep(20000);
                        if (closed) break;
                        byte[] p = new byte[4];
                        rnd.nextBytes(p);
                        sendFrame(0x9, p, 0, p.length);
                    }
                } catch (Throwable e) {
                    if (!closed) {
                        try {
                            Socket s = socket;
                            if (s != null) s.close();
                        } catch (Exception ignored) {}
                    }
                }
            }
        }, "xz-ping");
        pinger.setDaemon(true);
        pinger.start();
    }

    void sendText(String text) throws IOException {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        sendFrame(0x1, b, 0, b.length);
    }

    void sendBinary(byte[] data, int len) throws IOException {
        sendFrame(0x2, data, 0, len);
    }

    private void sendFrame(int opcode, byte[] data, int off, int len) throws IOException {
        synchronized (writeLock) {
            OutputStream o = out;
            if (o == null || closed) throw new IOException("ws not connected");
            byte[] mask = new byte[4];
            rnd.nextBytes(mask);
            byte[] head;
            if (len < 126) {
                head = new byte[6];
                head[0] = (byte) (0x80 | opcode);
                head[1] = (byte) (0x80 | len);
                System.arraycopy(mask, 0, head, 2, 4);
            } else if (len < 65536) {
                head = new byte[8];
                head[0] = (byte) (0x80 | opcode);
                head[1] = (byte) (0x80 | 126);
                head[2] = (byte) ((len >> 8) & 0xFF);
                head[3] = (byte) (len & 0xFF);
                System.arraycopy(mask, 0, head, 4, 4);
            } else {
                head = new byte[14];
                head[0] = (byte) (0x80 | opcode);
                head[1] = (byte) (0x80 | 127);
                long l = len;
                for (int i = 0; i < 8; i++) head[2 + i] = (byte) ((l >> (8 * (7 - i))) & 0xFF);
                System.arraycopy(mask, 0, head, 10, 4);
            }
            byte[] payload = new byte[len];
            for (int i = 0; i < len; i++) payload[i] = (byte) (data[off + i] ^ mask[i & 3]);
            o.write(head);
            if (len > 0) o.write(payload);
            o.flush();
        }
    }

    void close() {
        localClose = true;
        if (!closed) {
            try { sendFrame(0x8, new byte[0], 0, 0); } catch (Exception ignored) {}
        }
        closed = true;
        closeQuietly();
    }

    private void closeQuietly() {
        try {
            Socket s = socket;
            if (s != null) s.close();
        } catch (Exception ignored) {}
        socket = null;
    }

    private static String readHttpHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int c = in.read();
            if (c < 0) throw new IOException("handshake EOF");
            b.write(c);
            if (b.size() > 32768) throw new IOException("handshake too large");
            if (state == 0 && c == '\r') state = 1;
            else if (state == 1 && c == '\n') state = 2;
            else if (state == 2 && c == '\r') state = 3;
            else if (state == 3 && c == '\n') break;
            else state = (c == '\r') ? 1 : 0;
        }
        return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void readFully(InputStream in, byte[] b, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(b, off + got, len - got);
            if (n < 0) throw new IOException("eof");
            got += n;
        }
    }

    private static String closeInfo(byte[] payload) {
        if (payload == null || payload.length < 2) return "";
        int code = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
        String txt = payload.length > 2 ? new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8) : "";
        return " " + code + (txt.length() > 0 ? " " + txt : "");
    }
}
