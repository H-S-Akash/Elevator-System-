@echo off
setlocal
cd /d "%~dp0"

where javac >nul 2>&1
if errorlevel 1 (
    for /d %%D in ("C:\Program Files\Eclipse Adoptium\jdk-17*") do (
        if exist "%%~fD\bin\javac.exe" (
            set "JAVA_HOME=%%~fD"
            set "PATH=%%~fD\bin;%PATH%"
        )
    )
)

where javac >nul 2>&1
if errorlevel 1 (
    echo Error: javac not found on PATH. Please restart your terminal or install JDK 17.
    exit /b 1
)

echo Compiling ElevatorServer.java...
javac ElevatorServer.java
if errorlevel 1 (
    echo Compilation failed.
    exit /b 1
)

echo Starting ElevatorServer at http://localhost:8080 ...
java ElevatorServer
