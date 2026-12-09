@echo off
title KidWatch — Server Internet Otomatis (Cloudflare Tunnel)
color 0B
echo ====================================================================
echo   KIDWATCH — LAUNCHER SERVER INTERNET OTOMATIS (TANPA SETTING)
echo ====================================================================
echo.

cd /d "%~dp0server"

if not exist "node_modules" (
    echo [1/3] Menginstal library server pertama kali...
    call npm install
    if errorlevel 1 (
        echo GAGAL menginstal library server. Pastikan Node.js terpasang.
        pause
        exit /b 1
    )
)

echo [2/3] Menjalankan Server Relay KidWatch di port 3000...
start "KidWatch Relay Server (Jangan Ditutup)" cmd /k "cd /d "%~dp0server" && node src/server.js"

timeout /t 2 /nobreak >nul

echo [3/3] Membuka jalur internet gratis lewat Cloudflare Quick Tunnel...
echo.
echo ====================================================================
echo  CARA PAKAI:
echo  1. Tunggu beberapa detik sampai muncul link berakhiran:
echo        https://xxxx-xxxx-xxxx.trycloudflare.com
echo  2. Ketik link tersebut di aplikasi HP Anak (Alamat Server Relay).
echo  3. Buka link yang SAMA di browser HP / Laptop Orang Tua.
echo  4. Biarkan jendela ini tetap terbuka selama sedang memantau.
echo ====================================================================
echo.

npx --yes cloudflared tunnel --url http://localhost:3000
pause
