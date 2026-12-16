param([string]$Sdk="$env:LOCALAPPDATA/Android/Sdk")
$ErrorActionPreference='Stop'
Set-Location $PSScriptRoot
$tools="$PSScriptRoot/../inventory-android/.tools"
$env:JAVA_HOME="$tools/jdk17/jdk-17.0.21+9"
$env:GRADLE_USER_HOME="$tools/gradle-user-home"
$env:ANDROID_HOME=$Sdk
('sdk.dir='+$Sdk.Replace('\','/')) | Set-Content local.properties -Encoding ASCII
& "$tools/gradle-8.13/bin/gradle.bat" :app:assembleDebug --console=plain --no-daemon
if($LASTEXITCODE -ne 0){throw 'Build failed'}
Write-Output 'APK: app/build/outputs/apk/debug/app-debug.apk'
