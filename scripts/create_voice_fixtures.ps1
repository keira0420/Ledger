param([string]$Voice = 'Microsoft Huihui Desktop')
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Speech
$root = Split-Path $PSScriptRoot -Parent
$cases = Get-Content -LiteralPath (Join-Path $root 'evals/ledger_parse/voice_cases.json') -Raw -Encoding utf8 | ConvertFrom-Json
$out = Join-Path $root 'output/voice-fixtures'
New-Item -ItemType Directory -Force -Path $out | Out-Null
$format = [System.Speech.AudioFormat.SpeechAudioFormatInfo]::new(16000,
    [System.Speech.AudioFormat.AudioBitsPerSample]::Sixteen, [System.Speech.AudioFormat.AudioChannel]::Mono)
$synth = [System.Speech.Synthesis.SpeechSynthesizer]::new()
try {
    $synth.SelectVoice($Voice)
    foreach ($case in $cases) {
        if ($case.id -notmatch '^[a-z0-9-]+$') { throw 'Invalid voice case ID.' }
        $synth.SetOutputToWaveFile((Join-Path $out ($case.id + '.wav')), $format)
        $synth.Speak($case.text)
        $synth.SetOutputToNull()
    }
} finally { $synth.Dispose() }
Write-Output $out
