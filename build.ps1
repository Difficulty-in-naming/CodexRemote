param([string]$Sdk="$env:LOCALAPPDATA\Android\Sdk", [switch]$HostOnly, [switch]$AndroidOnly, [switch]$Preview)
$ErrorActionPreference='Stop'
$PSNativeCommandUseErrorActionPreference=$true
$build=Join-Path $PSScriptRoot '../build'
$deps=Join-Path $PSScriptRoot '../deps'
$bt=Join-Path $Sdk 'build-tools/36.0.0'
$android=Join-Path $Sdk 'platforms/android-35/android.jar'
$src=Join-Path $PSScriptRoot 'android'
New-Item -ItemType Directory -Force -Path $build,$deps | Out-Null
function Build-Android {
    $exe=if ($IsWindows) {'.exe'} else {''}
    $d8=if ($IsWindows) {'d8.bat'} else {'d8'}
    New-Item -ItemType Directory -Force -Path "$out/gen","$out/obj","$out/dex"|Out-Null
    if (!(Test-Path "$deps/core.jar")) {
        Invoke-WebRequest https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar -OutFile "$deps/core.jar"
    }
    $libs=@("$deps/core.jar")
    foreach ($jar in 'org/java-websocket/Java-WebSocket/1.6.1/Java-WebSocket-1.6.1.jar',
                     'org/slf4j/slf4j-api/2.0.16/slf4j-api-2.0.16.jar',
                     'org/slf4j/slf4j-nop/2.0.16/slf4j-nop-2.0.16.jar') {
        $file=Join-Path $deps (Split-Path $jar -Leaf)
        if (!(Test-Path $file)) {
            Invoke-WebRequest "https://repo.maven.apache.org/maven2/$jar" -OutFile $file
        }
        $libs+=$file
    }
    foreach ($artifact in 'commonmark','commonmark-ext-gfm-tables','commonmark-ext-gfm-strikethrough') {
        $file="$artifact-0.22.0.jar"
        if (!(Test-Path "$deps/$file")) {
            Invoke-WebRequest "https://repo.maven.apache.org/maven2/org/commonmark/$artifact/0.22.0/$file" -OutFile "$deps/$file"
        }
        $libs+="$deps/$file"
    }
    & "$bt/aapt2$exe" compile --dir "$src/res" -o "$out/res.zip"
    $variant=@()
    $manifest="$src/AndroidManifest.xml"
    if ($Preview) {
        $variant=@('--rename-manifest-package','studio.minigames.codexremote.preview')
        (Get-Content $manifest -Raw).Replace('codexremote.updates','codexremote.preview.updates') |
            Set-Content "$out/AndroidManifest.xml" -Encoding utf8
        $manifest="$out/AndroidManifest.xml"
    }
    & "$bt/aapt2$exe" link -I $android -o "$out/base.apk" -A "$src/notices" --manifest $manifest --java "$out/gen" @variant "$out/res.zip"
    $files=Get-ChildItem "$src/java","$out/gen" -Recurse -Filter '*.java'
    $boot=$android,"$bt/core-lambda-stubs.jar" -join [IO.Path]::PathSeparator
    javac -encoding UTF-8 -g:none -source 8 -target 8 -bootclasspath $boot -cp ($libs -join [IO.Path]::PathSeparator) -d "$out/obj" $files.FullName
    jar cf "$out/classes.jar" -C "$out/obj" .
    & "$bt/$d8" --release --min-api 26 --lib $android --output "$out/dex" "$out/classes.jar" @libs
    jar uf "$out/base.apk" -C "$out/dex" classes.dex
    $apk=if ($Preview) {"$build/preview-unsigned.apk"} else {"$build/CodexRemote-unsigned.apk"}
    & "$bt/zipalign$exe" -f 4 "$out/base.apk" $apk
    & "$bt/zipalign$exe" -c 4 $apk
    & "$bt/aapt$exe" dump badging $apk | Select-String 'package:|launchable-activity|sdkVersion|debuggable'
    if ($Preview) {
        python "$PSScriptRoot/sign_preview.py" $bt $apk
        Remove-Item -LiteralPath $apk
    }
}
if (!$HostOnly) {
    $out=Join-Path (Resolve-Path -LiteralPath $build).Path '.android'
    New-Item -ItemType Directory -Path $out | Out-Null
    try {
        Build-Android
    } finally {
        Remove-Item -LiteralPath $out -Recurse -Force
    }
}
if (!$AndroidOnly) {
    $env:PYTHONPATH=$deps,"$PSScriptRoot/host" -join [IO.Path]::PathSeparator
    $env:PYINSTALLER_CONFIG_DIR="$build/cache"
    python "$PSScriptRoot/ci/package_desktop.py"
}
