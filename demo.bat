@echo off
call "%~dp0watermark.bat" --demo -o "%~dp0watermark-demo.png"
echo.
echo Done. Output: %~dp0watermark-demo.png
pause
