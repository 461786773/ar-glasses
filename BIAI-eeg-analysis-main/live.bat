@echo off
setlocal EnableExtensions DisableDelayedExpansion
rem Live temporary-firmware EEG window. 115200 8N1.
rem   live.bat [--demo]
rem Keep this file ASCII so cmd.exe can parse it under any Windows code page.

cd /d "%~dp0"

set "VENV_PY=%~dp0.venv\Scripts\python.exe"
set "PYCMD=%VENV_PY%"
set "PYARGS="
call :probe_python && goto :python_found

rem Probe the executables selected by PATH before looking in installation folders.
for %%P in (py.exe) do set "PYCMD=%%~$PATH:P"
set "PYARGS=-3"
call :probe_python && goto :python_found

for %%P in (python.exe) do set "PYCMD=%%~$PATH:P"
set "PYARGS="
call :probe_python && goto :python_found

for /d %%D in (
  "%LOCALAPPDATA%\Programs\Python\Python3*"
  "%ProgramFiles%\Python3*"
  "%APPDATA%\uv\python\cpython-3*"
  "%USERPROFILE%\miniconda3"
  "%USERPROFILE%\anaconda3"
) do (
  set "PYCMD=%%~fD\python.exe"
  call :probe_python && goto :python_found
)

echo No usable Python 3 installation was found.
echo Install Python 3 from https://www.python.org/downloads/windows/
echo and check "Add python.exe to PATH". Then run live.bat again.
echo.
pause
exit /b 1

:python_found
chcp 65001 >nul
set "PYTHONIOENCODING=utf-8"
set "PYTHONUTF8=1"

"%PYCMD%" %PYARGS% -c "import tkinter" >nul 2>&1 || goto :tk_error
"%PYCMD%" %PYARGS% -c "import numpy, matplotlib, serial; from serial.tools import list_ports" >nul 2>&1 && goto :launch

if /i "%PYCMD%"=="%VENV_PY%" goto :install_dependencies

echo Creating the project virtual environment in .venv...
"%PYCMD%" %PYARGS% -m venv "%~dp0.venv" || goto :venv_error
set "PYCMD=%VENV_PY%"
set "PYARGS="
call :probe_python || goto :venv_error

:install_dependencies
echo Installing dependencies in .venv. Please wait...
"%PYCMD%" -m pip --version >nul 2>&1 || (
  "%PYCMD%" -m ensurepip --upgrade || goto :install_error
)
"%PYCMD%" -m pip install -r "%~dp0requirements.txt" || goto :install_error
"%PYCMD%" -c "import numpy, matplotlib, serial; from serial.tools import list_ports" || goto :install_error

:launch
"%PYCMD%" %PYARGS% "%~dp0live_gui.py" %*
set "ERR=%ERRORLEVEL%"
if not "%ERR%"=="0" (
  echo.
  echo The live window failed with exit code %ERR%. See the messages above.
  pause
)
exit /b %ERR%

:tk_error
echo This Python installation is missing tkinter.
echo Modify the official Python installation and enable "tcl/tk and IDLE", then retry.
pause
exit /b 1

:venv_error
echo.
echo Could not create a usable virtual environment in "%~dp0.venv".
echo Check that the project folder is writable and that Python includes venv and ensurepip.
pause
exit /b 1

:install_error
echo.
echo Dependency installation or verification failed. Check your network and installation permissions.
echo You can also run this command from Command Prompt:
echo   "%PYCMD%" -m pip install -r "%~dp0requirements.txt"
pause
exit /b 1

:probe_python
if not defined PYCMD exit /b 1
if not exist "%PYCMD%" exit /b 1
"%PYCMD%" %PYARGS% -c "import sys; sys.exit(sys.version_info[0] != 3)" >nul 2>&1 && exit /b 0
exit /b 1
