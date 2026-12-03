param(
    [string]$Recording = (Join-Path $PSScriptRoot 'api.jfr')
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path -LiteralPath $Recording -PathType Leaf)) {
    throw "Recording file not found: $Recording"
}
$recordingPath = (Resolve-Path -LiteralPath $Recording).Path
Write-Output "Recording $recordingPath"

jfr summary $recordingPath
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

foreach ($view in @('hot-methods', 'allocation-by-class', 'allocation-by-site', 'gc-pauses')) {
    jfr view $view $recordingPath
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
