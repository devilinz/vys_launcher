@echo off
REM ANL Integration Test — runs M0-M4 signal checks without a live Minecraft.
REM Tests: packager roundtrip, backend /session + /key, bootstrapper agent loading.
REM
REM Prerequisites: run build-all.bat first; decoy-mod built to decoy-mod\build\libs\decoy-1.0.0.jar

setlocal enabledelayedexpansion
set ROOT=%~dp0
set PASS=0
set FAIL=0

echo ================================================================
echo  ANL Integration Test
echo ================================================================

REM ---- T1: packager genkey ----
echo.
echo [T1] anl-packager genkey...
for /f %%K in ('java -jar "%ROOT%anl-packager\build\anl-packager.jar" genkey') do set KEY=%%K
if "%KEY%"=="" ( echo FAIL: no key generated & set /a FAIL+=1 ) else ( echo PASS: key=%KEY:~0,8%... & set /a PASS+=1 )

REM ---- T2: packager pack/unpack roundtrip on a known jar ----
echo.
echo [T2] anl-packager pack/unpack roundtrip...
set PAYLOAD=%ROOT%m0-test\payload\payload.jar
set BLOB=%ROOT%anl-packager\build\t2.anlpack
set UNPACKED=%ROOT%anl-packager\build\t2-out.jar
java -jar "%ROOT%anl-packager\build\anl-packager.jar" pack "%PAYLOAD%" "%BLOB%" "%KEY%" >nul 2>&1
java -jar "%ROOT%anl-packager\build\anl-packager.jar" unpack "%BLOB%" "%UNPACKED%" "%KEY%" >nul 2>&1
for /f %%H in ('java -jar "%ROOT%anl-packager\build\anl-packager.jar" sha256 "%PAYLOAD%"') do set SHA_ORIG=%%H
for /f %%H in ('java -jar "%ROOT%anl-packager\build\anl-packager.jar" sha256 "%UNPACKED%"') do set SHA_OUT=%%H
if "%SHA_ORIG%"=="%SHA_OUT%" ( echo PASS: roundtrip SHA-256 matches & set /a PASS+=1 ) else ( echo FAIL: SHA-256 mismatch & set /a FAIL+=1 )

REM ---- T3: backend health check ----
echo.
echo [T3] anl-backend /health...
set BACKEND_JAR=%ROOT%anl-backend\build\anl-backend.jar
set ANL_INVITE_FILE=%ROOT%anl-backend\invite-codes.json
start /b java -jar "%BACKEND_JAR%" >"%ROOT%anl-backend\build\t3-stdout.txt" 2>&1
ping -n 3 127.0.0.1 >nul
powershell -Command "try { $r=(Invoke-WebRequest 'http://localhost:3000/health' -UseBasicParsing -TimeoutSec 5).Content; if ($r -like '*ok*true*') { exit 0 } else { exit 1 } } catch { exit 1 }"
if %errorlevel%==0 ( echo PASS: /health returned ok:true & set /a PASS+=1 ) else ( echo FAIL: /health not reachable & set /a FAIL+=1 )

REM ---- T4: backend /session + /key flow ----
echo.
echo [T4] anl-backend /session + /key flow...
powershell -NoProfile -Command "& { $b=(@{invite='INVITE-EXEMPLO-0001';username='TestUser';launcherVersion='1.0.0'}|ConvertTo-Json -Compress); $sess=Invoke-RestMethod 'http://localhost:3000/session' -Method POST -Body $b -ContentType 'application/json'; $url='http://localhost:3000/key?session='+$sess.sessionId+'&keyToken='+$sess.keyToken; $key=Invoke-RestMethod $url; if($key.alg -eq 'AES-256-GCM' -and $key.key.Length -eq 64){Write-Host 'PASS: session+key flow OK';exit 0}else{Write-Host 'FAIL: unexpected key response';exit 1} }"
if %errorlevel%==0 ( set /a PASS+=1 ) else ( set /a FAIL+=1 )

REM Kill backend
taskkill /f /im java.exe /fi "WINDOWTITLE eq*anl-backend*" >nul 2>&1
powershell -Command "Get-Process java -ErrorAction SilentlyContinue | Where-Object {$_.MainWindowTitle -eq ''} | Select-Object -Last 1 | Stop-Process -Force -ErrorAction SilentlyContinue"

REM ---- T5: bootstrapper agent manifest check ----
echo.
echo [T5] anl-bootstrapper agent manifest...
powershell -NoProfile -Command "Add-Type -Assembly System.IO.Compression.FileSystem; $zip=[System.IO.Compression.ZipFile]::OpenRead('%ROOT%anl-bootstrapper\build\anl-bootstrapper.jar'); $e=$zip.GetEntry('META-INF/MANIFEST.MF'); $r=New-Object System.IO.StreamReader($e.Open()); $c=$r.ReadToEnd(); $r.Close(); $zip.Dispose(); if($c -like '*Premain-Class: dev.anl.bootstrap.BootstrapAgent*'){Write-Host 'PASS: Premain-Class correct';exit 0}else{Write-Host \"FAIL: $c\";exit 1}"
if %errorlevel%==0 ( set /a PASS+=1 ) else ( set /a FAIL+=1 )

REM ---- T6: decoy mod jar exists (M1) ----
echo.
echo [T6] decoy-mod built...
if exist "%ROOT%decoy-mod\build\libs\decoy-1.0.0.jar" (
    echo PASS: decoy-1.0.0.jar exists
    set /a PASS+=1
) else (
    echo SKIP: decoy-1.0.0.jar not yet built ^(run: cd decoy-mod ^& gradlew build^)
)

echo.
echo ================================================================
echo  Results: %PASS% passed, %FAIL% failed
echo ================================================================
if %FAIL% gtr 0 exit /b 1
exit /b 0
