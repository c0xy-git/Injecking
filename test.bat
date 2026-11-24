@echo off
setlocal EnableDelayedExpansion
cd /d "%~dp0"
call build.bat
if errorlevel 1 exit /b 1
if not exist build\test-classes mkdir build\test-classes
(for /r src\test\java %%f in (*.java) do (
  set "sourcePath=%%f"
  echo "!sourcePath:\=/!"
)) > build\test-sources.list
javac --release 17 -encoding UTF-8 -cp build\classes -d build\test-classes @build\test-sources.list
if errorlevel 1 exit /b 1
java -Djava.awt.headless=true -ea -cp build\classes;build\test-classes io.injacking.AnalyzerTests
