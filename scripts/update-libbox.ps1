param(
    [string]$LibboxVersion = "1.14.7",
    [string]$MieruVersion = "3.40.0"
)

$ErrorActionPreference = "Stop"
$ProjectRoot = Split-Path -Parent $PSScriptRoot
$TargetAar = Join-Path $ProjectRoot "app\libs\libbox.aar"
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $TargetAar) | Out-Null

$Url = "https://github.com/singbox-android/libbox/releases/download/$LibboxVersion/libbox.aar"
Write-Host "Downloading sing-box libbox.aar v$LibboxVersion ..."
curl.exe -L --fail --retry 3 -o $TargetAar $Url

$JniRoot = Join-Path $ProjectRoot "app\src\main\jniLibs"
$TmpMieru = Join-Path $env:TEMP "mieru_update_tmp"
Remove-Item -Recurse -Force $TmpMieru -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$TmpMieru\arm64","$TmpMieru\amd64","$TmpMieru\armv7" | Out-Null

curl.exe -sL --fail -o "$TmpMieru\arm64.tar.gz" "https://github.com/enfein/mieru/releases/download/v$MieruVersion/mieru_${MieruVersion}_android_arm64.tar.gz"
curl.exe -sL --fail -o "$TmpMieru\amd64.tar.gz" "https://github.com/enfein/mieru/releases/download/v$MieruVersion/mieru_${MieruVersion}_linux_amd64.tar.gz"
curl.exe -sL --fail -o "$TmpMieru\armv7.tar.gz" "https://github.com/enfein/mieru/releases/download/v$MieruVersion/mieru_${MieruVersion}_linux_armv7.tar.gz"

tar.exe -xzf "$TmpMieru\arm64.tar.gz" -C "$TmpMieru\arm64"
tar.exe -xzf "$TmpMieru\amd64.tar.gz" -C "$TmpMieru\amd64"
tar.exe -xzf "$TmpMieru\armv7.tar.gz" -C "$TmpMieru\armv7"

New-Item -ItemType Directory -Force "$JniRoot\arm64-v8a","$JniRoot\armeabi-v7a","$JniRoot\x86_64" | Out-Null
Copy-Item -Force "$TmpMieru\arm64\mieru" "$JniRoot\arm64-v8a\libmieru.so"
Copy-Item -Force "$TmpMieru\armv7\mieru" "$JniRoot\armeabi-v7a\libmieru.so"
Copy-Item -Force "$TmpMieru\amd64\mieru" "$JniRoot\x86_64\libmieru.so"
Remove-Item -Recurse -Force $TmpMieru -ErrorAction SilentlyContinue
Write-Host "Updated libbox v$LibboxVersion and libmieru v$MieruVersion successfully."
