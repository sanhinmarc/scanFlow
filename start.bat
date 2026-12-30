@echo off
chcp 65001 >nul
echo ============================================
echo   ScanFlow FR - Lecteur Webtoon Traduit
echo ============================================
echo.
cd /d "%~dp0backend"
set LOCAL_IP=
for /f "usebackq delims=" %%i in (`".venv\Scripts\python.exe" -c "import socket; s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.connect(('8.8.8.8',80)); print(s.getsockname()[0]); s.close()" 2^>nul`) do set LOCAL_IP=%%i
echo Ouvre sur ce PC :         http://localhost:8000
if not "%LOCAL_IP%"=="" (
  echo Ouvre sur ton telephone : http://%LOCAL_IP%:8000
  echo ^(Assure-toi que le PC et le telephone sont sur le meme Wi-Fi^)
)
echo.
echo Appuie sur Ctrl+C pour arreter le serveur.
echo.
".venv\Scripts\python.exe" -m uvicorn main:app --host 0.0.0.0 --port 8000
pause
