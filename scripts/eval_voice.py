import argparse
import json
import re
import sys
import unicodedata
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, Request, build_opener

from eval_ledger import EVAL_DIR, FixtureBlocked, LocalLedger, NoRedirect, grade


ROOT = EVAL_DIR.parents[1]
VOICE_CASES = EVAL_DIR / "voice_cases.json"
DEFAULT_AUDIO = ROOT / "output" / "voice-fixtures"
NUMBER_CHARS = "0-9零〇一二两三四五六七八九十百千万亿点."


def comparable(text: str) -> str:
    text = unicodedata.normalize("NFKC", text).casefold()
    return "".join(char for index, char in enumerate(text)
                   if not char.isspace() and (not unicodedata.category(char).startswith("P")
                       or (char == "." and 0 < index < len(text) - 1 and text[index - 1].isdigit()
                           and text[index + 1].isdigit())))


def compare_text(case: dict, transcript: str) -> dict:
    actual = comparable(transcript)

    def contains(token: str) -> bool:
        value = comparable(token)
        prefix = f"(?<![{NUMBER_CHARS}])" if re.match(f"[{NUMBER_CHARS}]", value) else ""
        return bool(re.search(prefix + re.escape(value), actual))

    missing = [alternatives for alternatives in case["key_terms"]
               if not any(contains(token) for token in alternatives)]
    return {"status": "passed" if not missing else "failed", "reference": case["text"], "transcript": transcript,
            "same_normalized_text": actual == comparable(case["text"]), "missing_key_terms": missing}


class VoiceClient:
    def __init__(self, url: str):
        if not re.fullmatch(r"http://127\.0\.0\.1:[0-9]{1,5}", url):
            raise ValueError("录音评测只连接本机语音服务")
        self.url = url
        self.opener = build_opener(ProxyHandler({}), NoRedirect())

    def transcribe(self, wav: Path) -> str:
        request = Request(f"{self.url}/voice-api/transcribe", data=wav.read_bytes(),
                          headers={"Content-Type": "audio/wav"})
        with self.opener.open(request, timeout=40) as response:
            payload = json.loads(response.read(32_768))
        return payload["text"]


def run_cases(cases: list[dict], audio_dir: Path, voice: VoiceClient, ledger: LocalLedger | None) -> dict:
    results = []
    for case in cases:
        try:
            transcript = voice.transcribe(audio_dir / (case["id"] + ".wav"))
            asr = compare_text(case, transcript)
        except HTTPError as error:
            status = "failed" if error.code == 422 else "blocked"
            asr = {"status": status, "reference": case["text"], "reason": f"语音服务 HTTP {error.code}"}
        except (OSError, URLError, ValueError, KeyError) as error:
            asr = {"status": "blocked", "reference": case["text"], "reason": type(error).__name__}
        row = {"case": case["id"], "type": case["type"], "audio": case["id"] + ".wav", "asr": asr}
        if ledger:
            original = {**case, "group": "文字"}
            row["typed_draft"] = grade(original, ledger.predict(original), 1)
            row["voice_draft"] = {"status": "blocked", "reason": "没有可用的语音转写"}
            if "transcript" in asr:
                spoken = {**case, "group": "语音", "text": asr["transcript"]}
                row["voice_draft"] = grade(spoken, ledger.predict(spoken), 1)
        results.append(row)
    return {"mode": "asr_and_live_drafts" if ledger else "local_asr_only", "cases": len(results), "results": results}


def main() -> int:
    parser = argparse.ArgumentParser(description="对照同一句记账话术的文字和语音转写")
    parser.add_argument("--audio-dir", type=Path, help="已准备的配对录音目录")
    parser.add_argument("--voice-url", default="http://127.0.0.1:5051")
    parser.add_argument("--base-url", default="http://127.0.0.1:5050/api")
    parser.add_argument("--live", action="store_true", help="额外使用真实记账接口对比两种输入的草稿")
    parser.add_argument("--output", type=Path, default=ROOT / "output" / "ledger-voice-comparison.json")
    args = parser.parse_args()
    try:
        cases = json.loads(VOICE_CASES.read_text(encoding="utf-8"))
        voice = VoiceClient(args.voice_url)
        ledger = LocalLedger(args.base_url) if args.live else None
        if ledger:
            ledger.prepare()
        report = run_cases(cases, args.audio_dir or DEFAULT_AUDIO, voice, ledger)
    except (OSError, ValueError, FixtureBlocked) as error:
        print(f"评测未开始：{error}", file=sys.stderr)
        return 2
    states = [row[key]["status"] for row in report["results"]
              for key in ("asr", "typed_draft", "voice_draft") if key in row]
    report["audio_source"] = "自备录音" if args.audio_dir else "默认 Windows Microsoft Huihui Desktop 合成普通话"
    output = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(output, encoding="utf-8")
    print(output, end="")
    return 2 if "blocked" in states else int("failed" in states)


if __name__ == "__main__":
    if not sys.stdout.isatty():
        sys.stdout.reconfigure(encoding="utf-8")
    sys.exit(main())
