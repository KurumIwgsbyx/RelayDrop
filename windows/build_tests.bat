@echo off
setlocal
dotnet build "%~dp0tests\RelayDropTests.csproj" -c Release -v minimal
if %ERRORLEVEL% neq 0 exit /b %ERRORLEVEL%

echo.
echo Running integration tests...
"%~dp0tests\bin\Release\RelayDropTests.exe"
