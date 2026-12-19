@echo off
setlocal EnableDelayedExpansion
cd /d "%~dp0"
if not exist out mkdir out
dir /s /b src\*.java > out\sources.txt
type nul > out\sources.tmp
for /f "delims=" %%f in (out\sources.txt) do (
    set "source=%%f"
    set "source=!source:\=\\!"
    @echo "!source!" >> out\sources.tmp
)
move /y out\sources.tmp out\sources.txt >nul
javac -encoding UTF-8 -cp "resources;lib\sqlite-jdbc-3.50.3.0.jar;lib\slf4j-api-1.7.36.jar" -d out @out\sources.txt
if errorlevel 1 (
    echo.
    echo Compilation failed.
    exit /b 1
)
java --enable-native-access=ALL-UNNAMED -cp "out;resources;lib\sqlite-jdbc-3.50.3.0.jar;lib\slf4j-api-1.7.36.jar;lib\slf4j-nop-1.7.36.jar" quizmaster.QuizMasterApp
if errorlevel 1 (
    echo.
    echo QuizMaster exited with an error.
    exit /b 1
)
endlocal
