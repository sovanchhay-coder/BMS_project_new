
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

echo Running %MAIN_CLASS%...
java "--enable-native-access=ALL-UNNAMED" -cp "%CP%" %MAIN_CLASS%

endlocal
