# Measures how fast vork-photos opens cold on a device: force-stop, start, wait for the
# app's "first rows in N ms" log line, then TOTAL PSS after 10 s. Prints each run and the median.
param(
    [Parameter(Mandatory = $true)][string]$Serial,
    [int]$Runs = 5,
    [string]$Adb = "C:\Android\Sdk\platform-tools\adb.exe",
    [string]$Package = "org.vork.photos"
)
$ErrorActionPreference = "Continue"
$results = @()
for ($i = 1; $i -le $Runs; $i++) {
    & $Adb -s $Serial shell am force-stop $Package | Out-Null
    Start-Sleep -Seconds 2
    & $Adb -s $Serial logcat -c | Out-Null
    $start = & $Adb -s $Serial shell am start -W -n "$Package/.MainActivity"
    $launch = ($start | Select-String "TotalTime:\s*(\d+)").Matches | ForEach-Object { $_.Groups[1].Value }
    $ms = $null
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline -and $null -eq $ms) {
        $log = & $Adb -s $Serial logcat -d
        $m = $log | Select-String "first rows in (\d+) ms" | Select-Object -First 1
        if ($m) { $ms = [int]$m.Matches[0].Groups[1].Value } else { Start-Sleep -Milliseconds 300 }
    }
    Start-Sleep -Seconds 10
    $mem = & $Adb -s $Serial shell dumpsys meminfo $Package
    $pss = ($mem | Select-String "^\s*TOTAL(?: PSS:)?\s+(\d+)" | Select-Object -First 1)
    $pssKb = if ($pss) { [int]$pss.Matches[0].Groups[1].Value } else { $null }
    Write-Host ("run {0}: first rows {1} ms, am start TotalTime {2} ms, PSS {3} KB" -f $i, $ms, $launch, $pssKb)
    $results += [pscustomobject]@{ Ms = $ms; Pss = $pssKb }
}
$vals = $results | Where-Object { $null -ne $_.Ms } | ForEach-Object { $_.Ms } | Sort-Object
if ($vals.Count -gt 0) {
    $n = $vals.Count
    $median = if ($n % 2) { $vals[($n - 1) / 2] } else { ($vals[$n / 2 - 1] + $vals[$n / 2]) / 2 }
    Write-Host "median first rows: $median ms ($n of $Runs runs reported)"
} else {
    Write-Host "no run reported first rows"
}
