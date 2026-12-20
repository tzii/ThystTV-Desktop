@echo off
rem ThystTV runs a copy of this from its "update" folder after it has closed. It moves the running version to
rem update\old and the new one from update\new into its place. If that fails, it puts the old version back.
rem Every step can be repeated: Start-ThystTV.cmd runs this again when it was cut off, for example by a shutdown.
setlocal DisableDelayedExpansion
cd /d "%~dp0.." 2>nul || exit /b 1
if not exist "update\installing" goto begin
rem Cut off while the old version was being put back, or the new one is damaged by now.
if exist "update\failed" goto undo
if not exist "update\new\Start-ThystTV.cmd" goto undo
:begin
if not exist "update\new\Start-ThystTV.cmd" exit /b 1
if not exist "update\old" md "update\old"
echo installing> "update\installing"

for %%F in ("update\new\*.*") do if exist "%%~nxF" if not exist "update\old\%%~nxF" copy /y "%%~nxF" "update\old\" >nul
rem The folder with Java goes first: it is in use until the app has closed completely. The first versions have no "player".
rem A folder that no longer waits in update\new is already in place, so it isn't taken for an old one.
for %%D in (runtime player player-host app) do if exist "update\new\%%D" if not exist "update\old\%%D" call :one "%%D" "update\old\%%D" || goto undo
for %%D in (runtime player player-host app) do if not exist "%%D" call :one "update\new\%%D" "%%D" || goto undo
if not exist "runtime\bin\javaw.exe" goto undo
copy /y "update\new\*.*" . >nul || goto undo
goto start

:undo
echo failed> "update\failed"
for %%D in (app runtime player player-host) do if exist "update\old\%%D" (
  if exist "%%D" rd /s /q "%%D"
  call :one "update\old\%%D" "%%D"
)
copy /y "update\old\*.*" . >nul 2>nul

:start
del "update\installing" 2>nul
.\Start-ThystTV.cmd installed
exit /b

rem Windows refuses to move a folder while a file in it is in use, so this waits up to half a minute.
:one
set /a TRIES=0
:again
if not exist "%~1" exit /b 0
if not exist "%~2" move "%~1" "%~2" >nul 2>nul && exit /b 0
set /a TRIES+=1
if %TRIES% geq 30 exit /b 1
ping -n 2 127.0.0.1 >nul
goto again
