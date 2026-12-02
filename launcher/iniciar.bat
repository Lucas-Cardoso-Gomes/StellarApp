@echo off
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start_observatory.ps1"
if errorlevel 1 (
    echo.
    echo [ERRO] O Observatorio encerrou com codigo de erro %errorlevel%.
    pause
)
