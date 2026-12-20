@echo off
chcp 65001 > nul
python -X utf8 "%~dp0zayita_mcp.py" --install
set "install_result=%errorlevel%"
pause
exit /b %install_result%
