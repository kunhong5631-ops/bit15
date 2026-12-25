# Shared helpers for the analyze-bot-logs scripts. Dot-source it: . "$PSScriptRoot/common.ps1"

# Every line of a bot's log: the gzipped daily rollovers in logs/<bot>/archive/ (oldest first), then the
# current log. The log rolls at midnight, so reading only the current file silently drops older days.
function Read-BotLog([string]$Bot, [string]$LogRoot = "logs") {
    $dir = Join-Path $LogRoot $Bot
    $lines = New-Object System.Collections.Generic.List[string]
    foreach ($gz in Get-ChildItem (Join-Path $dir "archive") -Filter *.gz -ErrorAction SilentlyContinue | Sort-Object Name) {
        $fs = [IO.File]::OpenRead($gz.FullName)
        $reader = New-Object IO.StreamReader((New-Object IO.Compression.GZipStream($fs, [IO.Compression.CompressionMode]::Decompress)), [Text.Encoding]::UTF8)
        foreach ($l in ($reader.ReadToEnd() -split "`n")) { $lines.Add($l) }
        $reader.Close()
    }
    $current = Join-Path $dir "$Bot.log"
    if (Test-Path $current) {
        # The running container keeps the file open for writing, so open it with shared read/write access
        $fs = New-Object IO.FileStream((Resolve-Path $current).Path, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::ReadWrite)
        $reader = New-Object IO.StreamReader($fs, [Text.Encoding]::UTF8)
        foreach ($l in ($reader.ReadToEnd() -split "`n")) { $lines.Add($l) }
        $reader.Close()
    }
    return $lines
}

# Log lines look like "2026-10-30 09:13:27.867 PM EDT  INFO 1 --- [...] ...". Returns a DateTime, or $null.
function Get-LogTime([string]$Line) {
    if ($Line -match '^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)\.\d+ (AM|PM)') {
        return [datetime]::ParseExact("$($Matches[1]) $($Matches[2])", 'yyyy-MM-dd hh:mm:ss tt', $null)
    }
    return $null
}

function Read-Trades([string]$Bot, [string]$LogRoot = "logs") {
    $csv = Join-Path (Join-Path $LogRoot $Bot) "$Bot-trades.csv"
    if (-not (Test-Path $csv)) { return @() }
    return Import-Csv $csv | ForEach-Object { $_ | Add-Member -NotePropertyName when -NotePropertyValue ([DateTimeOffset]::Parse($_.time).LocalDateTime) -PassThru }
}

function Fee([double]$Price) { 0.07 * $Price * (1 - $Price) }

# Results and model volatility for every market, from Strat1's calibration lines (Strat1 logs them for every
# market, so other strategies borrow them). Keyed by ticker: @{ result = 'YES'/'NO'; sigma = $/s at ~T-120 }.
function Get-MarketInfo([string]$LogRoot = "logs") {
    $info = @{}
    foreach ($l in Read-BotLog "bit15-strat1" $LogRoot) {
        if ($l -match 'Yolo RESULT (\S+) -> (YES|NO)') {
            $t = $Matches[1]; $r = $Matches[2]
            if (-not $info.ContainsKey($t)) { $info[$t] = @{} }
            $info[$t].result = $r
        }
        if ($l -match 'Yolo CALIBRATE (\S+) \| .* at (\d+)s .*sigma \$([\d.]+)/s') {
            $t = $Matches[1]; $sec = [int]$Matches[2]; $s = [double]$Matches[3]
            if ($sec -gt 60) {
                if (-not $info.ContainsKey($t)) { $info[$t] = @{} }
                $info[$t].sigma = $s
            }
        }
    }
    return $info
}
