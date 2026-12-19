@echo off
rem ThystTV runs a copy of this from its "update" folder after it has closed. It moves the running version to
rem update\old and the new one from update\new into its place. If that fails, it puts the old version back.
setlocal
cd /d "%~dp0.." 2>nul || exit /b 1
if not exist "update\new\Start-ThystTV.cmd" exit /b 1
if not exist "update\old" md "update\old"

for %%F in ("update\new\*.*") do if exist "%%~nxF" copy /y "%%~nxF" "update\old\" >nul
call :all "" "update\old\" || goto undo
call :all "update\new\" "" || goto undo
if not exist "runtime\bin\javaw.exe" goto undo
copy /y "update\new\*.*" . >nul || goto undo
goto start

:undo
echo failed> "update\failed"
for %%D in (app runtime player-host) do if exist "update\old\%%D" (
  if exist "%%D" rd /s /q "%%D"
  call :one "update\old\%%D" "%%D"
)
copy /y "update\old\*.*" . >nul 2>nul

:start
.\Start-ThystTV.cmd
exit /b

rem The folder with Java goes first: it is in use until the app has closed completely.
:all
for %%D in (runtime player-host app) do call :one "%~1%%D" "%~2%%D" || exit /b 1
exit /b 0

rem Windows refuses to move a folder while a file in it is in use, so this waits up to half a minute.
:one
if not exist "%~1" exit /b 0
set /a TRIES=0
:again
move "%~1" "%~2" >nul 2>nul && exit /b 0
set /a TRIES+=1
if %TRIES% geq 30 exit /b 1
ping -n 2 127.0.0.1 >nul
goto again
