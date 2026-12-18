@echo off
setlocal
cd /d "%~dp0"
set "JAVA_EXE=java.exe"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
if exist "runtime\bin\java.exe" set "JAVA_EXE=%CD%\runtime\bin\java.exe"
rem The bundled Java starts without a console window, unless startup is being measured.
if not defined THYSTTV_PERF if exist "runtime\bin\javaw.exe" (
  start "" "%CD%\runtime\bin\javaw.exe" -Dskiko.rendering.windows.direct3DSynchronousLiveResize=true -cp "app\*" thysttv.MainKt
  exit /b 0
)
"%JAVA_EXE%" -Dskiko.rendering.windows.direct3DSynchronousLiveResize=true -cp "app\*" thysttv.MainKt
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" pause
exit /b %RC%
