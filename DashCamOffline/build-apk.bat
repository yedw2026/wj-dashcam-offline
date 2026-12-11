@echo off
chcp 65001 >nul
setlocal

set "ROOT=%~dp0"
set "TOOLS=%ROOT%..\buildtools"
set "JAVA_HOME=%TOOLS%\jdk17.0.21_1"
set "GRADLE_HOME=%TOOLS%\gradle-8.7"
set "PATH=%JAVA_HOME%\bin;%GRADLE_HOME%\bin;%PATH%"

echo ============================================
echo  离线行车记录仪 - 一键编译 APK
echo ============================================
echo.
echo [1/3] 检查环境
if not exist "%JAVA_HOME%\bin\java.exe" (
  echo 错误：找不到 JDK：%JAVA_HOME%
  goto fail
)
if not exist "%GRADLE_HOME%\bin\gradle.bat" (
  echo 错误：找不到 Gradle：%GRADLE_HOME%
  goto fail
)
java -version 2>&1 | findstr /i "version"

echo.
echo [2/3] 编译中（首次会下载依赖，请耐心）
cd /d "%ROOT%"
call gradle assembleDebug --no-daemon --console=plain
if errorlevel 1 goto fail

echo.
echo [3/3] 产物
set "APK=%ROOT%app\build\outputs\apk\debug\app-debug.apk"
if exist "%APK%" (
  echo APK 已生成：%APK%
  echo 大小：
  for %%F in ("%APK%") do echo   %%~zF 字节
  copy /Y "%APK%" "%ROOT%离线行车记录仪.apk" >nul
  echo 已复制到：%ROOT%离线行车记录仪.apk
) else (
  echo 错误：未找到 APK 产物
  goto fail
)
echo.
echo 完成。把 APK 拷到手机安装即可。
goto end

:fail
echo.
echo 编译失败，请把上面的报错原文发给助手。
exit /b 1

:end
endlocal
