@echo off
setlocal
cd /d "%~dp0"
set "JAVA_EXE=java.exe"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
if exist "runtime\bin\java.exe" set "JAVA_EXE=%CD%\runtime\bin\java.exe"
"%JAVA_EXE%" -Dskiko.rendering.windows.direct3DSynchronousLiveResize=true -cp "app\*" thysttv.MainKt
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" pause
exit /b %RC%
