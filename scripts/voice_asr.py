import argparse
import io
import json
import re
import threading
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


RATE = 16000
MAX_SECONDS = 20
MAX_BYTES = RATE * MAX_SECONDS * 2 + 1024
MODEL_CACHE = (Path.home() / ".cache" / "modelscope" / "models" /
               "iic--speech_paraformer-large_asr_nat-zh-cn-16k-common-vocab8404-online" /
               "snapshots" / "master")


def read_pcm(data: bytes) -> bytes:
    try:
        with wave.open(io.BytesIO(data), "rb") as audio:
            if (audio.getnchannels(), audio.getsampwidth(), audio.getframerate()) != (1, 2, RATE):
                raise ValueError("录音格式应为 16 kHz 单声道 WAV")
            count = audio.getnframes()
            if not RATE // 5 <= count <= RATE * MAX_SECONDS:
                raise ValueError("录音长度需要在 0.2 到 20 秒之间")
            frames = audio.readframes(count)
            if len(frames) != count * 2:
                raise ValueError("录音文件不完整，请重新录制")
            return frames
    except (EOFError, wave.Error) as error:
        raise ValueError("无法读取录音，请重新录制") from error


class Transcriber:
    def __init__(self, model_path: Path):
        if not (model_path / "model.pt").is_file() or not (model_path / "config.yaml").is_file():
            raise ValueError("找不到本地 Paraformer 模型，请通过 --model 指定已下载的模型目录")
        import numpy as np
        from funasr import AutoModel

        self.np = np
        self.lock = threading.Lock()
        self.model = AutoModel(model=str(model_path), device="cpu", ncpu=2, disable_update=True)

    def __call__(self, pcm: bytes) -> str:
        samples = self.np.frombuffer(pcm, dtype="<i2").astype("float32") / 32768.0
        if float(self.np.max(self.np.abs(samples))) < 0.001:
            return ""
        chunk_size = [0, 10, 5]
        stride = chunk_size[1] * 960
        cache = {}
        parts = []
        with self.lock:
            for start in range(0, len(samples), stride):
                end = min(start + stride, len(samples))
                result = self.model.generate(input=samples[start:end], cache=cache, is_final=end == len(samples),
                                             chunk_size=chunk_size, encoder_chunk_look_back=4,
                                             decoder_chunk_look_back=1, batch_size=1, disable_pbar=True)
                parts.extend(row["text"] for row in result if row.get("text"))
        return "".join(parts).strip()


class VoiceServer(ThreadingHTTPServer):
    def __init__(self, port: int, transcribe):
        super().__init__(("127.0.0.1", port), VoiceHandler)
        self.transcribe = transcribe


class VoiceHandler(BaseHTTPRequestHandler):
    def setup(self):
        self.request.settimeout(25)
        super().setup()

    def allowed(self) -> bool:
        expected = f"127.0.0.1:{self.server.server_port}"
        origin = self.headers.get("Origin")
        return self.headers.get("Host") == expected and (
            not origin or bool(re.fullmatch(r"http://(?:localhost|127\.0\.0\.1)(?::[0-9]{1,5})?", origin))
        )

    def write_json(self, status: int, payload: dict):
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if not self.allowed():
            return self.write_json(403, {"error": "语音服务仅在本机使用"})
        if self.path == "/voice-api/health":
            return self.write_json(200, {"status": "ready", "engine": "local-paraformer"})
        self.write_json(404, {"error": "接口不存在"})

    def do_POST(self):
        if not self.allowed():
            return self.write_json(403, {"error": "语音服务仅在本机使用"})
        if self.path != "/voice-api/transcribe":
            return self.write_json(404, {"error": "接口不存在"})
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if self.headers.get_content_type() != "audio/wav" or not 0 < size <= MAX_BYTES:
                raise ValueError("只接受 20 秒以内的 WAV 录音")
            pcm = read_pcm(self.rfile.read(size))
        except (ValueError, TimeoutError) as error:
            return self.write_json(400, {"error": str(error)})
        try:
            text = self.server.transcribe(pcm)
        except (OSError, RuntimeError, ValueError):
            return self.write_json(500, {"error": "本地语音识别失败，请重试或用文字输入"})
        if not text:
            return self.write_json(422, {"error": "没有识别到文字，请重新录音或用文字输入"})
        self.write_json(200, {"text": text})


def main():
    parser = argparse.ArgumentParser(description="启动 Ledger 的本地普通话语音识别服务")
    parser.add_argument("--model", type=Path, default=MODEL_CACHE)
    parser.add_argument("--port", type=int, default=5051)
    args = parser.parse_args()
    with VoiceServer(args.port, Transcriber(args.model)) as server:
        print(f"Ledger voice ASR ready at http://127.0.0.1:{server.server_port}", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
