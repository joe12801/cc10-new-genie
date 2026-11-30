#!/usr/bin/env python3
# edge-tts HTTP service for CC10 assistant (server-side)
# GET /tts?text=...&voice=zh-CN-XiaoxiaoNeural -> audio/mpeg
import asyncio, urllib.parse, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import edge_tts

DEFAULT_VOICE = "zh-CN-XiaoxiaoNeural"

def synth(text, voice):
    async def run():
        comm = edge_tts.Communicate(text, voice)
        buf = []
        async for chunk in comm.stream():
            if chunk["type"] == "audio":
                buf.append(chunk["data"])
        return b"".join(buf)
    return asyncio.run(run())

class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        sys.stderr.write("[tts] " + (a[0] % a[1:]) + "\n")
    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        if u.path != "/tts":
            self.send_response(404); self.end_headers(); return
        q = urllib.parse.parse_qs(u.query)
        text = (q.get("text", [""])[0]).strip()
        voice = q.get("voice", [DEFAULT_VOICE])[0]
        if not text:
            self.send_response(400); self.end_headers(); self.wfile.write(b"missing text"); return
        try:
            audio = synth(text, voice)
            self.send_response(200)
            self.send_header("Content-Type", "audio/mpeg")
            self.send_header("Content-Length", str(len(audio)))
            self.end_headers()
            self.wfile.write(audio)
        except Exception as e:
            self.send_response(500); self.end_headers(); self.wfile.write(str(e).encode())

if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 5050
    print(f"edge-tts on 0.0.0.0:{port}", flush=True)
    ThreadingHTTPServer(("0.0.0.0", port), H).serve_forever()