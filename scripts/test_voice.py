import io
import json
import wave
from unittest import TestCase

from eval_voice import VOICE_CASES, compare_text
from voice_asr import RATE, read_pcm


def wav(rate=RATE, frames=RATE):
    output = io.BytesIO()
    with wave.open(output, "wb") as audio:
        audio.setparams((1, 2, rate, frames, "NONE", "not compressed"))
        audio.writeframes(b"\0\0" * frames)
    return output.getvalue()


class VoiceTests(TestCase):
    def test_amount_decimal_is_preserved_and_cannot_match_wrong_magnitude(self):
        case = json.loads(VOICE_CASES.read_text(encoding="utf-8"))[0]
        self.assertEqual(compare_text(case, "支付宝付午餐38.5元。 ")["status"], "passed")
        self.assertEqual(compare_text(case, "支付宝付午餐385元")["status"], "failed")
        self.assertEqual(compare_text(case, "支付宝付午餐138.5元")["status"], "failed")
        self.assertEqual(compare_text(case, "支付宝付午餐一百三十八元五角")["status"], "failed")

    def test_pcm_rejects_invalid_audio_and_excess_length(self):
        self.assertEqual(len(read_pcm(wav())), RATE * 2)
        for sample in (b"not-wav", wav(rate=24000), wav(frames=20 * RATE + 1)):
            with self.subTest(size=len(sample)), self.assertRaises(ValueError):
                read_pcm(sample)
