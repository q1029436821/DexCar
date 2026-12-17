@echo off
setlocal
if "%DIST_URL%"=="" set "DIST_URL=https://services.gradle.org/distributions/gradle-8.10.2-bin.zip"
if "%DIST_NAME%"=="" set "DIST_NAME=gradle-8.10.2"
if "%GRADLE_USER_HOME%"=="" set "GRADLE_USER_HOME=%USERPROFILE%\.gradle"
set "CACHE=%GRADLE_USER_HOME%\dexcar-gradle"
set "GRADLE_DIR=%CACHE%\%DIST_NAME%"
if not exist "%GRADLE_DIR%\bin\gradle.bat" (
  if not exist "%CACHE%" mkdir "%CACHE%"
  echo Downloading %DIST_URL% ...
  powershell -NoProfile -ExecutionPolicy Bypass -Command "Invoke-WebRequest -Uri '%DIST_URL%' -OutFile '%CACHE%\%DIST_NAME%.zip'; Expand-Archive -Force '%CACHE%\%DIST_NAME%.zip' '%CACHE%'"
)
call "%GRADLE_DIR%\bin\gradle.bat" %*
