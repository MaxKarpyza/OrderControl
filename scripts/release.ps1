param(
    [string]$Note = "",
    [switch]$NoPush,
    [int]$Bump = 1,
    [switch]$Minor
)

# Поднимает версию, коммитит, ставит тег vX.Y.Z и пушит.
# Пуш тега запускает GitHub Actions: сборка, подпись и публикация релиза.
# -Bump задаёт шаг versionCode: по умолчанию +1.
# -Minor переводит на следующую minor-ветку: 0.0.163 → 0.1.0.

$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
$buildFile = Join-Path $root "app\build.gradle.kts"
$versionsFile = Join-Path $root "doc\versions.md"

function Invoke-Git {
    & git -C $root @args
    if ($LASTEXITCODE -ne 0) {
        throw "git $($args -join ' ') завершился с кодом $LASTEXITCODE"
    }
}

$utf8 = New-Object System.Text.UTF8Encoding($false)
$text = [IO.File]::ReadAllText($buildFile)

$codeMatch = [regex]::Match($text, 'versionCode = (\d+)')
if (-not $codeMatch.Success) { throw "versionCode не найден в app/build.gradle.kts" }
if ($Bump -lt 1) { throw "Bump должен быть не меньше 1" }

$nameMatch = [regex]::Match($text, 'versionName = "(\d+)\.(\d+)\.(\d+)"')
if (-not $nameMatch.Success) { throw "versionName не найден в app/build.gradle.kts" }
$verMajor = [int]$nameMatch.Groups[1].Value
$verMinor = [int]$nameMatch.Groups[2].Value
$verPatch = [int]$nameMatch.Groups[3].Value

$newCode = [int]$codeMatch.Groups[1].Value + $Bump
if ($Minor) {
    $verMinor++
    $verPatch = 0
} else {
    $verPatch++
}
$newName = "$verMajor.$verMinor.$verPatch"

if (-not $Note) {
    $Note = "Релиз $newName"
}

$text = [regex]::Replace($text, 'versionCode = \d+', "versionCode = $newCode")
$text = [regex]::Replace($text, 'versionName = "[^"]+"', "versionName = `"$newName`"")
[IO.File]::WriteAllText($buildFile, $text, $utf8)

$row = "| $newName | $Note |"
$doc = [IO.File]::ReadAllText($versionsFile).TrimEnd()
[IO.File]::WriteAllText($versionsFile, "$doc`r`n$row`r`n", $utf8)

Invoke-Git add -A
Invoke-Git commit -m "release $newName"
Invoke-Git tag "v$newName"

if ($NoPush) {
    Write-Host "Версия $newName подготовлена. Запушите: git push; git push --tags"
} else {
    Invoke-Git push
    Invoke-Git push --tags
    Write-Host "Тег v$newName отправлен. Сборка и релиз: https://github.com/MaxKarpyza/OrderControl/actions"
}
