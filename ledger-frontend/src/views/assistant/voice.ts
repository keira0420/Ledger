import { computed, onBeforeUnmount, ref } from "vue";

const MAX_SECONDS = 20;
const RATE = 16000;
type Stage = "idle" | "requesting" | "recording" | "transcribing" | "review";

function pcmWav(samples: Float32Array): Blob {
    const bytes = new ArrayBuffer(44 + samples.length * 2);
    const view = new DataView(bytes);
    function tag(offset: number, value: string) {
        for (let i = 0; i < value.length; i++) view.setUint8(offset + i, value.charCodeAt(i));
    }
    tag(0, "RIFF");
    view.setUint32(4, bytes.byteLength - 8, true);
    tag(8, "WAVE");
    tag(12, "fmt ");
    view.setUint32(16, 16, true);
    view.setUint16(20, 1, true);
    view.setUint16(22, 1, true);
    view.setUint32(24, RATE, true);
    view.setUint32(28, RATE * 2, true);
    view.setUint16(32, 2, true);
    view.setUint16(34, 16, true);
    tag(36, "data");
    view.setUint32(40, samples.length * 2, true);
    samples.forEach((sample, index) => {
        const clipped = Math.max(-1, Math.min(1, sample));
        view.setInt16(44 + index * 2, Math.round(clipped * (clipped < 0 ? 32768 : 32767)), true);
    });
    return new Blob([bytes], { type: "audio/wav" });
}

async function decodeRecording(recording: Blob): Promise<Blob> {
    const audio = new AudioContext();
    try {
        const decoded = await audio.decodeAudioData(await recording.arrayBuffer());
        const count = Math.min(MAX_SECONDS * RATE, Math.round(decoded.duration * RATE));
        if (count < RATE / 5) throw new Error("录音太短，请重新录制。");
        const offline = new OfflineAudioContext(1, count, RATE);
        const source = offline.createBufferSource();
        source.buffer = decoded;
        source.connect(offline.destination);
        source.start();
        return pcmWav((await offline.startRendering()).getChannelData(0));
    } finally {
        await audio.close();
    }
}

export function useVoiceDraft() {
    const stage = ref<Stage>("idle");
    const transcript = ref("");
    const error = ref("");
    const supported = typeof navigator.mediaDevices?.getUserMedia === "function" && typeof MediaRecorder !== "undefined";
    const working = computed(() => ["requesting", "recording", "transcribing"].includes(stage.value));
    let version = 0;
    let recorder: MediaRecorder | undefined;
    let stream: MediaStream | undefined;
    let request: AbortController | undefined;
    let timer: ReturnType<typeof setTimeout> | undefined;

    function release() {
        clearTimeout(timer);
        timer = undefined;
        stream?.getTracks().forEach(track => track.stop());
        stream = undefined;
        recorder = undefined;
    }

    function cancel() {
        version += 1;
        request?.abort();
        request = undefined;
        if (recorder?.state === "recording") recorder.stop();
        release();
        transcript.value = "";
        error.value = "";
        stage.value = "idle";
    }

    async function transcribe(parts: BlobPart[], mime: string, current: number) {
        if (current !== version) return;
        release();
        stage.value = "transcribing";
        try {
            if (!parts.length) throw new Error("没有录到声音，请重新录制。");
            const wav = await decodeRecording(new Blob(parts, { type: mime }));
            if (current !== version) return;
            request = new AbortController();
            const response = await fetch("/voice-api/transcribe", { method: "POST", body: wav, signal: request.signal });
            const data = await response.json().catch(() => ({}));
            if (!response.ok || typeof data.text !== "string" || !data.text.trim()) {
                throw new Error(data.error || "本地语音服务暂不可用，可以改用文字输入。");
            }
            if (current !== version) return;
            transcript.value = data.text.trim();
            stage.value = "review";
        } catch (e) {
            if (current !== version) return;
            error.value = e instanceof Error && e.name === "Error" ? e.message : "无法处理录音，请重试或使用文字输入。";
            stage.value = "idle";
        } finally {
            if (current === version) request = undefined;
        }
    }

    function stop() {
        clearTimeout(timer);
        if (recorder?.state === "recording") recorder.stop();
    }

    async function start() {
        if (!supported || stage.value !== "idle") return;
        const current = ++version;
        stage.value = "requesting";
        error.value = "";
        try {
            const microphone = await navigator.mediaDevices.getUserMedia({ audio: true });
            if (current !== version) {
                microphone.getTracks().forEach(track => track.stop());
                return;
            }
            stream = microphone;
            const active = new MediaRecorder(microphone);
            recorder = active;
            const parts: BlobPart[] = [];
            active.addEventListener("dataavailable", event => { if (event.data.size) parts.push(event.data); });
            active.addEventListener("stop", () => { void transcribe(parts, active.mimeType, current); }, { once: true });
            active.addEventListener("error", () => {
                if (current !== version) return;
                cancel();
                error.value = "录音中断，请检查麦克风或改用文字输入。";
            }, { once: true });
            active.start();
            stage.value = "recording";
            timer = setTimeout(stop, MAX_SECONDS * 1000);
        } catch (e) {
            if (current !== version) return;
            release();
            stage.value = "idle";
            error.value = e instanceof DOMException && e.name === "NotAllowedError"
                ? "麦克风权限未开启。可以允许录音权限后重试，或继续打字。"
                : "无法访问麦克风。请检查录音设备，或继续打字。";
        }
    }

    onBeforeUnmount(cancel);
    return { stage, transcript, error, supported, working, start, stop, cancel };
}
