@echo off
setlocal DisableDelayedExpansion
cd /d "%~dp0" 2>nul && goto here
echo ThystTV cannot start from a network folder. Copy its folder to this PC first.
pause
exit /b 1

:here
rem An update that was cut off, for example by a shutdown, is finished first. After that it starts ThystTV itself.
if not "%~1"=="" goto ready
if not exist "update\installing" goto ready
if not exist "update\failed" if exist "runtime\bin\javaw.exe" if exist "app" if exist "player" if exist "player-host" goto ready
if exist "update\install-update.cmd" "update\install-update.cmd"

:ready
set "JAVA_EXE=java.exe"
rem After a minute without a collection Java makes one, and gives Windows back the memory that starting took.
set "JAVA_OPTS=-Dskiko.rendering.windows.direct3DSynchronousLiveResize=true -XX:G1PeriodicGCInterval=60000"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
if not exist "runtime\bin\java.exe" goto run
set "JAVA_EXE=%CD%\runtime\bin\java.exe"
rem Java does not start from a folder with letters that this Windows language does not have. Asking takes a moment, so it is done once per folder.
set "ASKED="
if exist "runtime\folder.txt" set /p ASKED=<"runtime\folder.txt"
if "%ASKED%"=="%CD%" goto starts
"runtime\bin\java.exe" -version >nul 2>nul || goto folder
<nul 2>nul set /p "=%CD%" >"runtime\folder.txt"

:starts
rem ThystTV makes this archive of its classes in the background after its first start. It halves the time later starts take.
if exist "runtime\startup.jsa" set "JAVA_OPTS=%JAVA_OPTS% -XX:SharedArchiveFile=runtime\startup.jsa"
rem The bundled Java starts without a console window, unless startup is being measured.
if defined THYSTTV_PERF goto run
start "" "%CD%\runtime\bin\javaw.exe" %JAVA_OPTS% -cp "app\*" thysttv.MainKt
exit /b 0

:run
"%JAVA_EXE%" %JAVA_OPTS% -cp "app\*" thysttv.MainKt
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" pause
exit /b %RC%

:folder
echo ThystTV's Java does not start from this folder:
echo "%CD%"
echo If its path has special letters, move the folder, for example to C:\ThystTV. Java says:
"runtime\bin\java.exe" -version
pause
exit /b 1
