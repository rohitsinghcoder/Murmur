# Optional Windows diagnostic for a single USB-connected, authorized Android phone.
# No settings changes, permission grants or log files. Only button markers are counted.
param(
    [ValidateRange(5, 45)][int]$Seconds = 20,
    [switch]$SelfTest
)

$ErrorActionPreference = 'Stop'
$pattern = 'KEYCODE_(ACTION_BUTTON[A-Z0-9_]*|SNAP_KEY[A-Z0-9_]*|PLUS_KEY[A-Z0-9_]*|OPLUS_ACTION[A-Z0-9_]*|AI_BUTTON[A-Z0-9_]*)'
function Measure-SnapMarkers {
    param([string[]]$Lines)
    $events = @{}
    $up = @{}
    foreach ($line in $Lines) {
        if ($line -notmatch $pattern) { continue }
        $marker = $Matches[0]
        if (!$events.ContainsKey($marker)) { $events[$marker]=0 }
        $events[$marker]++
        if ($line -match 'ACTION_UP' -and $line -match 'downTime=(\d+)' ) {
            $down = $Matches[1]
            if ($line -match 'eventTime=(\d+)') {
                $evt = $Matches[1]
                $up["$marker $down $evt"] = $marker
            }
        }
    }
    if (!$events.Count) { return }
    foreach ($name in $events.Keys) {
        [PSCustomObject]@{Key=$name;MatchingLines=$events[$name];DistinctTimedReleases=@($up.Values | Where-Object {$_ -eq $name}).Count}
    }
}

if ($SelfTest) {
    $simulated = @(
        'KEYCODE_ACTION_BUTTON_CLICK ACTION_DOWN downTime=1 eventTime=1'
        'KEYCODE_ACTION_BUTTON_CLICK ACTION_UP downTime=1 eventTime=2'
        'KEYCODE_ACTION_BUTTON_CLICK ACTION_UP downTime=1 eventTime=2'
        'KEYCODE_ACTION_BUTTON_CLICK ACTION_UP downTime=3 eventTime=4'
        'KEYCODE_VOLUME_UP ACTION_UP downTime=5 eventTime=6'
    )
    $counts = @(Measure-SnapMarkers $simulated)
    if ($counts.Count -ne 1 -or $counts[0].MatchingLines -ne 4 -or
        $counts[0].DistinctTimedReleases -ne 2) { throw 'Event count mismatch' }
    if (@(Measure-SnapMarkers @('KEYCODE_VOLUME_DOWN')).Count) { throw 'Unexpected match' }
    'Synthetic checks passed'
    return
}

$device = adb -d get-state 2>$null
if ($LASTEXITCODE -ne 0 -or $device -ne 'device') {
    throw 'Connect one phone via USB and approve debugging on the phone.'
}
# Filtering happens on the phone. Never print the contents of matching lines.
$filter = "logcat -b main,system,events -v brief -v uid --uid=1000 -T 1 -e '$pattern'"
Write-Host "Press and release Snap Key three times, two seconds apart, within $Seconds seconds."
$markers = adb -d shell "timeout $Seconds $filter"
$code = $LASTEXITCODE
if ($code -notin 0,124,143 -or (adb -d get-state 2>$null) -ne 'device') {
    throw 'Could not complete the USB check. Check the connection and logcat support.'
}
$counts = @(Measure-SnapMarkers @($markers))
if ($counts.Count) { $counts } else {
    'No known Snap Key markers in the system stream during this check.'
}
