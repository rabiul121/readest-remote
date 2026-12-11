@echo off
setlocal
cd /d "%~dp0"
py -3 -m pip install -r requirements-build.txt
if errorlevel 1 exit /b 1
if not exist build mkdir build
py -3 -m PyInstaller --noconfirm --clean --onefile --noconsole --name ReadestRemoteReceiver --specpath build --workpath build\pyinstaller --collect-all pystray --collect-all cryptography --add-data "%~dp0remote_ui.html;." receiver.py
if errorlevel 1 exit /b 1
echo Built: %~dp0dist\ReadestRemoteReceiver.exe
