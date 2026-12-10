<#
.SYNOPSIS
    重新生成 references/file-index.md（按包分组的类索引）。

.DESCRIPTION
    扫描 app/src/main/java/com/kooo/evcam 下所有 .java，提取类名、行数和类注释首行，
    输出 markdown 表格。类注释优先取紧邻的 /** ... */，其次取上方 5 行内的 // 注释。

.EXAMPLE
    powershell -NoProfile -ExecutionPolicy Bypass -File .opencode\skills\evcam-dev\scripts\gen-file-index.ps1
#>
param(
    [string]$Root = "",
    [string]$Out = ""
)

$ErrorActionPreference = "Stop"

if ([string]::IsNullOrWhiteSpace($Root)) {
    $Root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot "..\..\..\..")).Path
}
if ([string]::IsNullOrWhiteSpace($Out)) {
    $Out = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot "..\references\file-index.md"))
}

$src = Join-Path $Root "app\src\main\java\com\kooo\evcam"
if (-not (Test-Path -LiteralPath $src)) {
    throw "source dir not found: $src"
}

$files = Get-ChildItem -LiteralPath $src -Recurse -Filter *.java | Sort-Object FullName
$entries = @()

foreach ($f in $files) {
    $lines = [System.IO.File]::ReadAllLines($f.FullName, [System.Text.Encoding]::UTF8)
    if ($lines.Count -eq 0) { continue }

    $classIdx = -1
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match '^\s*(?:(?:public|final|abstract|static|strictfp)\s+)*(?:class|interface|enum|@interface)\s+[A-Za-z_]\w*') {
            $classIdx = $i
            break
        }
    }
    if ($classIdx -lt 0) { continue }

    $summary = ""
    $js = -1
    $limit = [Math]::Max(0, $classIdx - 80)
    for ($i = $classIdx - 1; $i -ge $limit; $i--) {
        if ($lines[$i] -match '^\s*/\*\*') { $js = $i; break }
        if ($lines[$i].Trim().Length -gt 0 -and $lines[$i] -notmatch '^\s*(\*|//|@)') { break }
    }
    if ($js -ge 0) {
        for ($i = $js; $i -lt $classIdx; $i++) {
            $t = $lines[$i]
            $t = $t -replace '^\s*/\*\*', ''
            $t = $t -replace '^\s*\*/', ''
            $t = $t -replace '^\s*\*\s?', ''
            $t = $t.Trim()
            if ($t.Length -eq 0) { continue }
            if ($t.StartsWith('@')) { break }
            $summary = $t
            break
        }
    }
    if ([string]::IsNullOrWhiteSpace($summary)) {
        $limit2 = [Math]::Max(0, $classIdx - 6)
        for ($i = $classIdx - 1; $i -ge $limit2; $i--) {
            if ($lines[$i] -match '^\s*//\s*(\S.*)$') { $summary = $Matches[1].Trim(); break }
            if ($lines[$i].Trim().Length -gt 0) { break }
        }
    }
    if ([string]::IsNullOrWhiteSpace($summary)) { $summary = "—" }
    $summary = $summary -replace '\|', '\|'

    $rel = [System.IO.Path]::GetDirectoryName($f.FullName.Substring($src.Length).TrimStart('\', '/'))
    if ([string]::IsNullOrWhiteSpace($rel)) { $rel = "(root)" }
    $rel = $rel -replace '\\', '/'

    $entries += [pscustomobject]@{
        Group   = $rel
        Name    = $f.BaseName
        Loc     = $lines.Count
        Summary = $summary
    }
}

$totalLoc = ($entries | Measure-Object -Property Loc -Sum).Sum
$stamp = Get-Date -Format "yyyy-MM-dd HH:mm"

$sb = New-Object System.Text.StringBuilder
[void]$sb.AppendLine("# 文件索引")
[void]$sb.AppendLine("")
[void]$sb.AppendLine("> 自动生成，请勿手改：``powershell -NoProfile -ExecutionPolicy Bypass -File .opencode/skills/evcam-dev/scripts/gen-file-index.ps1``（macOS/Linux: ``bash .opencode/skills/evcam-dev/scripts/gen-file-index.sh``）")
[void]$sb.AppendLine(">")
[void]$sb.AppendLine("> 生成时间 $stamp ｜ 共 **$($entries.Count)** 个类 / **$totalLoc** 行")
[void]$sb.AppendLine("")

$groups = $entries | Group-Object Group | Sort-Object { if ($_.Name -eq '(root)') { '' } else { $_.Name } }

foreach ($g in $groups) {
    [void]$sb.AppendLine("## $($g.Name)")
    [void]$sb.AppendLine("")
    [void]$sb.AppendLine("| 类 | 行数 | 职责 |")
    [void]$sb.AppendLine("|---|---:|---|")
    foreach ($e in ($g.Group | Sort-Object -Property Loc -Descending)) {
        [void]$sb.AppendLine("| ``$($e.Name)`` | $($e.Loc) | $($e.Summary) |")
    }
    [void]$sb.AppendLine("")
}

$content = $sb.ToString().Replace("`r`n", "`n").TrimEnd("`n") + "`n"
$utf8 = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($Out, $content, $utf8)

Write-Host "[OK] $($entries.Count) classes / $totalLoc lines -> $Out"
