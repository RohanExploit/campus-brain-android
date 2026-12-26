# Gives GitHub the app's signing key, so the release workflow can sign builds.
# Run once from the repository folder, on the computer that has
# android-app/keystore.properties. Needs the GitHub CLI, signed in (gh auth login).
# The values go straight to GitHub's encrypted secrets and are never shown.
$ErrorActionPreference = 'Stop'
# Otherwise Windows PowerShell can put an invisible mark (a BOM) in front of
# text it pipes to gh, and the stored password would be wrong.
[Console]::InputEncoding = $OutputEncoding = New-Object Text.UTF8Encoding $false
$repo = 'RohanExploit/campus-brain-android'
$app = Join-Path $PSScriptRoot '..\android-app'

# Gradle reads this file with java.util.Properties, where a backslash is an escape
# and the text is Latin-1. Reading it any other way could send a wrong password.
function ConvertFrom-JavaValue([string]$text) {
    [regex]::Replace($text, '\\(u[0-9A-Fa-f]{4}|.)', {
        param($m)
        $e = $m.Groups[1].Value
        if ($e.Length -eq 5) { return [string][char][Convert]::ToInt32($e.Substring(1), 16) }
        switch -CaseSensitive ($e) { 't' { "`t" } 'n' { "`n" } 'r' { "`r" } 'f' { "`f" } default { $e } }
    })
}

$props = @{}
$file = (Resolve-Path (Join-Path $app 'keystore.properties')).Path
foreach ($line in [IO.File]::ReadAllLines($file, [Text.Encoding]::GetEncoding(28591))) {
    if ($line -match '^\s*([^#!=:\s]+)\s*[=:]\s*(.*)$') { $props[$Matches[1]] = ConvertFrom-JavaValue $Matches[2] }
}
foreach ($name in 'storeFile', 'storePassword', 'keyAlias', 'keyPassword') {
    if (-not $props[$name]) { throw "keystore.properties has no $name" }
}

$store = (Resolve-Path (Join-Path $app $props.storeFile)).Path
$secrets = [ordered]@{
    ANDROID_KEYSTORE_BASE64   = [Convert]::ToBase64String([IO.File]::ReadAllBytes($store))
    ANDROID_KEYSTORE_PASSWORD = $props.storePassword
    ANDROID_KEY_ALIAS         = $props.keyAlias
    ANDROID_KEY_PASSWORD      = $props.keyPassword
}
foreach ($name in $secrets.Keys) {
    # gh drops the line ending that PowerShell adds to piped text.
    $secrets[$name] | gh secret set $name --repo $repo
    if ($LASTEXITCODE -ne 0) { throw "gh could not set $name" }
}
Write-Host 'Done. The next change to the app on main will be published by itself.'
