# Read-only. Works over USB or wireless ADB. Only numeric Murmur diagnostics leave the phone.
param([string]$Serial, [switch]$SelfTest, [ValidateRange(1,48)][int]$Last = 48)
$ErrorActionPreference = 'Stop'

function Get-StageDuration([long]$EndMs, [long]$StartMs) {
    if ($EndMs -ge $StartMs -and $StartMs -ge 0) { return $EndMs - $StartMs }
}

function Convert-SnapSample([string]$Line) {
    if ($Line.Trim() -notmatch '^SnapTiming (?:[a-zA-Z]+=-?\d+ *)+$') {return}
    $v = @{}
    foreach ($m in [regex]::Matches($Line,'([a-zA-Z]+)=(-?\d+)')) { $v[$m.Groups[1].Value]=[long]$m.Groups[2].Value }
    foreach ($field in 'idle cold detect checked launch create ready worker allocated startCall mic firstAudio posted handoff stopDispatch lastBuffer released copied'.Split(' ')) {
        if (!$v.ContainsKey($field)) {throw "Missing metric $field"}
    }
    $kind = if ($v.cold) {'cold'} elseif ($v.idle -eq 1) {'idle'} elseif ($v.idle -eq 0) {'repeat'} else {'first'}
    $provider = switch ($v.provider) {
        1 {'Gemini'}
        2 {'Live'}
        3 {'Groq'}
        4 {'Offline'}
        default {'Unknown'}
    }
    if ($v.batchRetry -eq 1) { $provider += '>Gemini' }
    if ($v.ContainsKey('groqRetry') -and $v.groqRetry -eq 1) { $provider += '>Groq' }
    if ($v.ContainsKey('fallback') -and $v.fallback -ge 0) { $provider += '>Offline' }
    $hasLiveDone = $v.ContainsKey('liveDone') -and $v.liveDone -ge 0
    $hasGroq = $v.ContainsKey('groqStart') -and $v.groqStart -ge 0
    $hasFallback = $v.ContainsKey('fallback') -and $v.fallback -ge 0
    $batchOrigin = if ($hasLiveDone -and $v.batchRetry -eq 1) { $v.liveDone } elseif ($v.ContainsKey('prepared')) { $v.prepared } else { -1 }
    $cloudEnd = if ($hasGroq) { $v.groqStart } elseif ($hasFallback) { $v.fallback } elseif ($v.ContainsKey('recognized')) { $v.recognized } else { -1 }
    $groqEnd = if ($hasFallback) { $v.fallback } elseif ($v.ContainsKey('recognized')) { $v.recognized } else { -1 }
    $offMode = if ($v.ContainsKey('offlineMode')) {
        switch ($v.offlineMode) { 1 {'NPU'} 2 {'CPU'} default {$null} }
    }
    [pscustomobject]@{
        Provider=$provider
        Build=if ($v.ContainsKey('build')) {$v.build} else {18}
        Kind=$kind; Idle=$v.idle; Detect=Get-StageDuration $v.detect 0
        Checks=Get-StageDuration $v.checked $v.detect
        Bridge=Get-StageDuration $v.launch $v.checked
        Activity=Get-StageDuration $v.create $v.launch
        Setup=Get-StageDuration $v.ready $v.create
        Queue=Get-StageDuration $v.worker $v.ready
        Allocate=Get-StageDuration $v.allocated $v.worker
        Thread=Get-StageDuration $v.startCall $v.allocated
        StartCall=Get-StageDuration $v.mic $v.startCall
        Mic=Get-StageDuration $v.mic 0
        FirstAudio=Get-StageDuration $v.firstAudio 0
        Posted=Get-StageDuration $v.posted 0
        Handoff=Get-StageDuration $v.handoff 0
        AudioMs=$(if ($v.ContainsKey('audioMs')) {Get-StageDuration $v.audioMs 0})
        StopKey=Get-StageDuration $v.stopDispatch 0
        LiveEnd=$(if ($v.ContainsKey('liveEnd')) {Get-StageDuration $v.liveEnd 0})
        LastRead=Get-StageDuration $v.lastBuffer 0
        Release=Get-StageDuration $v.released $v.lastBuffer
        Prep=$(if ($v.ContainsKey('prepared')) {Get-StageDuration $v.prepared $v.released})
        LiveWait=$(if ($hasLiveDone -and $v.ContainsKey('prepared')) {Get-StageDuration $v.liveDone $v.prepared})
        Recognize=$(if ($batchOrigin -ge 0 -and $cloudEnd -ge 0) {Get-StageDuration $cloudEnd $batchOrigin})
        GroqRetry=$(if ($hasGroq -and $groqEnd -ge 0) {Get-StageDuration $groqEnd $v.groqStart})
        OfflineRetry=$(if ($hasFallback -and $v.ContainsKey('recognized')) {Get-StageDuration $v.recognized $v.fallback})
        OffMode=$offMode
        LiveErr=$(if ($v.ContainsKey('liveErr') -and $v.liveErr -ne 0) {$v.liveErr})
        BatchErr=$(if ($v.ContainsKey('batchErr') -and $v.batchErr -ne 0) {$v.batchErr})
        GroqErr=$(if ($v.ContainsKey('groqErr') -and $v.groqErr -ne 0) {$v.groqErr})
        Finalize=$(if ($v.ContainsKey('delivering')) {Get-StageDuration $v.delivering $v.recognized})
        Write=$(if ($v.ContainsKey('delivering')) {Get-StageDuration $v.copied $v.delivering})
        AfterRelease=Get-StageDuration $v.copied $v.released
        Clipboard=Get-StageDuration $v.copied 0
    }
}

if ($SelfTest) {
    $sample = 'SnapTiming idle=1 cold=0 detect=3 checked=6 launch=10 create=30 ready=40 worker=45 allocated=80 startCall=82 mic=112 firstAudio=163 posted=50 handoff=99 stopDispatch=8 lastBuffer=78 released=84 copied=310'
    $r = Convert-SnapSample $sample
    if ($r.Kind -ne 'idle' -or $r.Bridge -ne 4 -or $r.StartCall -ne 30 -or $r.AfterRelease -ne 226 -or $r.Mic -ne 112) {throw 'Stage mismatch'}
    if ($null -ne (Convert-SnapSample ($sample.Replace('copied=310','copied=-1'))).Clipboard) {throw 'Invented missing completion'}
    if ($null -ne (Convert-SnapSample 'unrelated text')) {throw 'Bad filter'}
    $next = Convert-SnapSample ($sample + ' build=19 prepared=95 recognized=300 delivering=307')
    if ($next.Prep -ne 11 -or $next.Recognize -ne 205 -or $next.Finalize -ne 7 -or $next.Write -ne 3) {throw 'Bad stop breakdown'}
    $retry = Convert-SnapSample ($sample + ' build=20 provider=2 liveEnd=80 batchRetry=1 prepared=95 fallback=120 recognized=300 delivering=307')
    if ($retry.LiveEnd -ne 80 -or $retry.Provider -ne 'Live>Gemini>Offline' -or $retry.Recognize -ne 25 -or $retry.OfflineRetry -ne 180) {throw 'Bad retry breakdown'}
    $cascade = Convert-SnapSample ($sample + ' build=22 provider=2 liveEnd=80 liveDone=140 liveErr=12 batchRetry=1 batchErr=503 groqRetry=1 groqStart=190 groqErr=429 fallback=240 offlineMode=1 audioMs=4200 prepared=95 recognized=300 delivering=307')
    if ($cascade.Provider -ne 'Live>Gemini>Groq>Offline' -or $cascade.LiveWait -ne 45 -or $cascade.Recognize -ne 50 -or $cascade.GroqRetry -ne 50 -or $cascade.OfflineRetry -ne 60 -or $cascade.OffMode -ne 'NPU' -or $cascade.LiveErr -ne 12 -or $cascade.BatchErr -ne 503 -or $cascade.GroqErr -ne 429 -or $cascade.AudioMs -ne 4200) {throw 'Bad cascade breakdown'}
    'Snap timing self-test passed'
    return
}

$target = @()
if ($Serial) { $target = @('-s',$Serial) }
$lines = adb @target shell "dumpsys activity service com.murmur.app.beta/com.murmur.app.DictationService | grep 'SnapTiming ' || true; dumpsys activity service com.murmur.snap/.KeyService | grep -E 'KeyLaunch |KeyFinish ' || true"
if ($LASTEXITCODE -ne 0) { throw 'Check ADB and make sure Murmur Key is listening.' }
$lines | Where-Object { $_.Trim() -match '^Key(Launch|Finish) (?:[a-zA-Z]+=-?\d+ *)+$' }
$rows = @($lines | ForEach-Object { Convert-SnapSample $_ } | Select-Object -Last $Last)
if (!$rows.Count) { 'No completed system Live Alert samples available. Start and finish a real Snap Key session, then rerun.'; return }
'Milliseconds, oldest to newest. Blanks indicate unavailable timings.'
$rows | Format-Table Build,Provider,Kind,AudioMs,Detect,Checks,Bridge,Activity,Setup,Queue,Allocate,Thread,StartCall,Mic,FirstAudio,Posted,Handoff -AutoSize | Out-String -Width 220
$rows | Format-Table Build,Provider,Kind,StopKey,LiveEnd,LastRead,Release,Prep,LiveWait,Recognize,GroqRetry,OfflineRetry,OffMode,LiveErr,BatchErr,GroqErr,Finalize,Write,AfterRelease,Clipboard -AutoSize | Out-String -Width 240
foreach ($group in ($rows | Group-Object Build,Provider,Kind)) {
    foreach ($name in 'Mic','FirstAudio','Handoff','Clipboard') {
        $numbers = @($group.Group | ForEach-Object { if($null -ne $_.$name){ $_.$name } } | Sort-Object)
        if ($numbers.Count) {
            $middle = ($numbers[[math]::Floor(($numbers.Count-1)/2)] + $numbers[[math]::Floor($numbers.Count/2)]) / 2
            "$($group.Name) $name n=$($numbers.Count) median=$middle max=$($numbers[-1])"
        }
    }
}
