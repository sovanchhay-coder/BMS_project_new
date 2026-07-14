@echo off
chcp 65001 >nul
setlocal enabledelayedexpansion

set "LIB_DIR=lib"
set "SRC_DIR=src\main\java"
set "TEST_DIR=src\test\java"
set "OUT_DIR=target\classes"
set "TEST_OUT_DIR=target\test-classes"
set "MAIN_CLASS=com.bms.BmsTestRunner"

:: Build classpath from lib/*.jar
set "CP="
for %%j in ("%LIB_DIR%\*.jar") do (
    if defined CP (
        set "CP=!CP!;%%~fj"
    ) else (
        set "CP=%%~fj"
    )
)
set "CP=%CP%;%OUT_DIR%;%TEST_OUT_DIR%"

echo Compiling project...
if not exist "%OUT_DIR%" mkdir "%OUT_DIR%"
if not exist "%TEST_OUT_DIR%" mkdir "%TEST_OUT_DIR%"

:: Collect main Java source files
set "SRC_FILE=%OUT_DIR%\sources.txt"
if exist "%SRC_FILE%" del "%SRC_FILE%"
for /r "%SRC_DIR%" %%f in (*.java) do (
    echo %%~ff >> "%SRC_FILE%"
)

javac --release 21 -encoding UTF-8 -cp "%CP%" -d "%OUT_DIR%" @"%SRC_FILE%"
if errorlevel 1 (
    echo Compilation failed.
    pause
    exit /b 1
)

echo Compiling tests...
javac --release 21 -encoding UTF-8 -cp "%CP%" -d "%TEST_OUT_DIR%" "%TEST_DIR%\com\bms\BmsTestRunner.java"
if errorlevel 1 (
    echo Test compilation failed.
    pause
    exit /b 1
)

echo Running tests...
java -cp "%CP%" %MAIN_CLASS%
if errorlevel 1 (
    echo Tests failed.
    pause
    exit /b 1
)

endlocal
