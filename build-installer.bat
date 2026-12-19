@echo off
setlocal EnableDelayedExpansion
cd /d "%~dp0"

if exist out\classes rmdir /s /q out\classes
if exist out\installer-input rmdir /s /q out\installer-input
mkdir out\classes
mkdir out\installer-input

dir /s /b src\*.java > out\sources.txt
type nul > out\sources.tmp
for /f "delims=" %%f in (out\sources.txt) do (
    set "source=%%f"
    set "source=!source:\=\\!"
    @echo "!source!" >> out\sources.tmp
)
move /y out\sources.tmp out\sources.txt >nul

javac -encoding UTF-8 -cp "lib\*.jar;resources" -d out\classes @out\sources.txt
if errorlevel 1 exit /b 1

type nul > out\manifest.mf
@echo Manifest-Version: 1.0>> out\manifest.mf
@echo Main-Class: quizmaster.QuizMasterApp>> out\manifest.mf
@echo Enable-Native-Access: ALL-UNNAMED>> out\manifest.mf
@echo Class-Path: lib/sqlite-jdbc-3.50.3.0.jar lib/slf4j-api-1.7.36.jar lib/slf4j-nop-1.7.36.jar>> out\manifest.mf

if exist out\installer-input\QuizMaster.jar del /q out\installer-input\QuizMaster.jar
jar cfm out\installer-input\QuizMaster.jar out\manifest.mf -C out\classes . -C resources .
if errorlevel 1 exit /b 1

if not exist out\installer-input\lib mkdir out\installer-input\lib
copy /y lib\*.jar out\installer-input\lib >nul

if exist out\installer rmdir /s /q out\installer
jpackage --type app-image --input out\installer-input --dest out\installer ^
    --name QuizMaster --main-jar QuizMaster.jar --main-class quizmaster.QuizMasterApp ^
    --app-version 1.0 --java-options "-Djava.awt.headless=false"
if errorlevel 1 exit /b 1

where candle >nul 2>&1
if not errorlevel 1 (
    if exist out\installer-exe rmdir /s /q out\installer-exe
    jpackage --type exe --input out\installer-input --dest out\installer-exe ^
        --name QuizMaster --main-jar QuizMaster.jar --main-class quizmaster.QuizMasterApp ^
        --app-version 1.0 --win-shortcut --win-menu ^
        --java-options "-Djava.awt.headless=false"
    if errorlevel 1 exit /b 1
) else (
    where wix >nul 2>&1
    if not errorlevel 1 (
        if exist out\installer-exe rmdir /s /q out\installer-exe
        jpackage --type exe --input out\installer-input --dest out\installer-exe ^
            --name QuizMaster --main-jar QuizMaster.jar --main-class quizmaster.QuizMasterApp ^
            --app-version 1.0 --win-shortcut --win-menu ^
            --java-options "-Djava.awt.headless=false"
        if errorlevel 1 exit /b 1
    ) else (
        echo WiX Toolset not found. App image was created; EXE installer skipped.
    )
)

endlocal & exit /b 0
