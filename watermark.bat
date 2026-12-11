@echo off
setlocal
set "HERE=%~dp0"
set "SRC=%HERE%ImageWatermark.java"
set "BUILD=%HERE%build"

set "JAVAC=javac"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\javac.exe" set "JAVAC=%JAVA_HOME%\bin\javac.exe"
set "JAVA=java"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA=%JAVA_HOME%\bin\java.exe"

if not exist "%SRC%" (
  echo [ERROR] Cannot find ImageWatermark.java next to this script.
  exit /b 1
)
if not exist "%BUILD%" mkdir "%BUILD%" >nul 2>&1

"%JAVAC%" -encoding UTF-8 -d "%BUILD%" "%SRC%" 2>&1
if errorlevel 1 (
  echo [ERROR] Compile failed. Make sure a JDK is installed and JAVA_HOME is correct.
  exit /b 1
)
"%JAVA%" -Dwm.via.cmd=1 -cp "%BUILD%" ImageWatermark %*
exit /b %ERRORLEVEL%
