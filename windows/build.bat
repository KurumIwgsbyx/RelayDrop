@echo off
setlocal
dotnet build "%~dp0RelayDrop.csproj" -c Release -v minimal
if %ERRORLEVEL% neq 0 exit /b %ERRORLEVEL%

echo.
echo Build succeeded: %~dp0bin\Release\RelayDrop.exe
