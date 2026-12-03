@echo off
REM ANL Project — build all components in order.
REM Requirements: JDK 21 on PATH, internet access (first run downloads Gradle + Fabric).
REM
REM Output artifacts:
REM   anl-packager\build\anl-packager.jar     — .anlpack pack/unpack/genkey CLI
REM   anl-backend\build\anl-backend.jar       — invite-code auth backend
REM   anl-bootstrapper\build\anl-bootstrapper.jar  — Java agent (fat jar with ASM)
REM   anl-launcher\build\anl-launcher.jar     — Swing launcher
REM   decoy-mod\build\libs\decoy-1.0.0.jar    — test decoy mod (after Gradle completes)

setlocal enabledelayedexpansion
set ROOT=%~dp0

echo ================================================================
echo  ANL — building all components
echo ================================================================

REM ---- anl-packager ----
echo.
echo [1/4] Building anl-packager...
set SRC=%ROOT%anl-packager\src\main\java\dev\anl\pack
set OUT=%ROOT%anl-packager\build
mkdir "%OUT%\classes" 2>nul
javac --release 21 -d "%OUT%\classes" "%SRC%\AnlPackager.java" || goto :err
echo Main-Class: dev.anl.pack.AnlPackager> "%OUT%\MANIFEST.MF"
jar cfm "%OUT%\anl-packager.jar" "%OUT%\MANIFEST.MF" -C "%OUT%\classes" . || goto :err
echo     anl-packager.jar OK

REM ---- anl-backend ----
echo.
echo [2/4] Building anl-backend...
set SRC=%ROOT%anl-backend\src\main\java\dev\anl\backend
set OUT=%ROOT%anl-backend\build
mkdir "%OUT%\classes" 2>nul
javac --release 21 -d "%OUT%\classes" "%SRC%\AnlBackend.java" || goto :err
echo Main-Class: dev.anl.backend.AnlBackend> "%OUT%\MANIFEST.MF"
jar cfm "%OUT%\anl-backend.jar" "%OUT%\MANIFEST.MF" -C "%OUT%\classes" . || goto :err
echo     anl-backend.jar OK

REM ---- anl-bootstrapper ----
echo.
echo [3/4] Building anl-bootstrapper (shaded agent jar)...
set LIB=%ROOT%anl-bootstrapper\lib
set SRC=%ROOT%anl-bootstrapper\src\main\java
set TOOLS=%ROOT%anl-bootstrapper\tools
set OUT=%ROOT%anl-bootstrapper\build
REM clean the build staging dirs so no stale ASM leaks into the fat jar
rmdir /s /q "%OUT%\classes" 2>nul
rmdir /s /q "%OUT%\asm-extract" 2>nul
rmdir /s /q "%OUT%\tools" 2>nul
mkdir "%OUT%\classes"
mkdir "%OUT%\asm-extract"
mkdir "%OUT%\tools"
set CP=%LIB%\asm.jar;%LIB%\asm-commons.jar;%LIB%\asm-tree.jar
javac --release 21 -cp "%CP%" -d "%OUT%\classes" ^
    "%SRC%\dev\anl\bootstrap\AnlPack.java" ^
    "%SRC%\dev\anl\bootstrap\Bridge.java" ^
    "%SRC%\dev\anl\bootstrap\KeyReceiver.java" ^
    "%SRC%\dev\anl\bootstrap\KnotHook.java" ^
    "%SRC%\dev\anl\bootstrap\BootstrapAgent.java" || goto :err

REM Extract ASM into its OWN dir (kept out of classes), drop ASM's own META-INF
pushd "%OUT%\asm-extract"
jar xf "%LIB%\asm.jar"
jar xf "%LIB%\asm-commons.jar"
jar xf "%LIB%\asm-tree.jar"
rmdir /s /q META-INF 2>nul
popd

REM Write agent manifest (ASCII, no BOM)
set MANIFEST=%OUT%\MANIFEST.MF
>"%MANIFEST%" echo Premain-Class: dev.anl.bootstrap.BootstrapAgent
>>"%MANIFEST%" echo Agent-Class: dev.anl.bootstrap.BootstrapAgent
>>"%MANIFEST%" echo Can-Retransform-Classes: true
>>"%MANIFEST%" echo Can-Redefine-Classes: true

REM Build the UNSHADED fat jar (our classes + raw ASM), then shade ASM into a private package.
REM Shading is REQUIRED: the agent lands on the system classpath and Fabric's LoaderUtil aborts
REM launch on "duplicate ASM classes". Relocate rewrites org/objectweb/asm -> dev/anl/shadow/asm.
jar cfm "%OUT%\anl-bootstrapper-unshaded.jar" "%MANIFEST%" -C "%OUT%\classes" . -C "%OUT%\asm-extract" . || goto :err
javac --release 21 -cp "%CP%" -d "%OUT%\tools" "%TOOLS%\Relocate.java" || goto :err
del "%OUT%\anl-bootstrapper.jar" 2>nul
java -cp "%CP%;%OUT%\tools" Relocate "%OUT%\anl-bootstrapper-unshaded.jar" "%OUT%\anl-bootstrapper.jar" || goto :err
del "%OUT%\anl-bootstrapper-unshaded.jar" 2>nul
echo     anl-bootstrapper.jar OK (shaded: org/objectweb/asm -^> dev/anl/shadow/asm)

REM ---- anl-launcher ----
echo.
echo [4/4] Building anl-launcher...
set SRC=%ROOT%anl-launcher\src\main\java
set OUT=%ROOT%anl-launcher\build
mkdir "%OUT%\classes" 2>nul
javac --release 21 -d "%OUT%\classes" ^
    "%SRC%\dev\anl\launcher\KeyServer.java" ^
    "%SRC%\dev\anl\launcher\MinecraftLauncher.java" ^
    "%SRC%\dev\anl\launcher\AnlLauncher.java" || goto :err
echo Main-Class: dev.anl.launcher.AnlLauncher> "%OUT%\MANIFEST.MF"
jar cfm "%OUT%\anl-launcher.jar" "%OUT%\MANIFEST.MF" -C "%OUT%\classes" . || goto :err
echo     anl-launcher.jar OK

echo.
echo ================================================================
echo  All components built successfully.
echo.
echo  Next steps:
echo    1. Build decoy mod:  cd decoy-mod ^& gradlew build
echo    2. Pack decoy:       java -jar anl-packager\build\anl-packager.jar genkey
echo                         java -jar anl-packager\build\anl-packager.jar pack ...
echo    3. Start backend:    java -jar anl-backend\build\anl-backend.jar
echo    4. Run launcher:     java -jar anl-launcher\build\anl-launcher.jar
echo ================================================================
goto :eof

:err
echo.
echo ERROR: build step failed. See output above.
exit /b 1
