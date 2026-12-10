@echo off
title KidWatch — Deploy Gratis 24 Jam ke Cloudflare Workers
color 0A
echo ====================================================================
echo   KIDWATCH — DEPLOY SERVER GRATIS 24 JAM KE CLOUDFLARE WORKERS
echo   (Tanpa Kartu Kredit • Support WebSocket • Tanpa Nyalakan PC)
echo ====================================================================
echo.

cd /d "%~dp0cloudflare-worker"

echo [1/2] Login ke akun Cloudflare gratis kamu (browser akan terbuka)...
echo       Kalau belum punya akun, daftar gratis dulu di dash.cloudflare.com
echo       (TIDAK perlu isi kartu kredit).
echo.
call npx --yes wrangler@latest login
if errorlevel 1 (
    echo Login dibatalkan atau gagal.
    pause
    exit /b 1
)

echo.
echo [2/2] Mengupload server KidWatch ke Cloudflare Workers...
echo.
call npx --yes wrangler@latest deploy
if errorlevel 1 (
    echo Deploy gagal. Lihat pesan error di atas.
    pause
    exit /b 1
)

echo.
echo ====================================================================
echo  SELESAI! Salin alamat https://kidwatch-relay.xxxx.workers.dev di atas
echo  dan masukkan ke aplikasi KidWatch di HP Pengirim & HP Pemantau!
echo ====================================================================
pause
