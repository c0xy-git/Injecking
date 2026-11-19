@echo off
setlocal EnableDelayedExpansion
cd /d "%~dp0"
where javac >nul 2>nul
if errorlevel 1 (
  echo JDK 17 or newer is required. Add javac to PATH.
  exit /b 1
)
if exist build\classes rmdir /s /q build\classes
mkdir build\classes
(for /r src\main\java %%f in (*.java) do (
  set "sourcePath=%%f"
  echo "!sourcePath:\=/!"
)) > build\sources.list
javac --release 17 -encoding UTF-8 -d build\classes @build\sources.list
if errorlevel 1 exit /b 1
xcopy /e /i /y src\main\resources build\classes >nul
jar --create --file build\injacking.jar --main-class io.injacking.Main -C build\classes .
if errorlevel 1 exit /b 1
echo Built: build\injacking.jar
echo Run: java -jar build\injacking.jar
