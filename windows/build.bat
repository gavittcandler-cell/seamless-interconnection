@echo off
setlocal enabledelayedexpansion

set "SCRIPT_DIR=%~dp0"
set "BUILD_DIR=%SCRIPT_DIR%build"
set "OBJ_DIR=%BUILD_DIR%\obj"

if not exist "%BUILD_DIR%" mkdir "%BUILD_DIR%"
if not exist "%OBJ_DIR%" mkdir "%OBJ_DIR%"
if not exist "%OBJ_DIR%\test" mkdir "%OBJ_DIR%\test"

set "VCVARS=C:\Program Files (x86)\Microsoft Visual Studio\18\BuildTools\VC\Auxiliary\Build\vcvars64.bat"
if not exist "%VCVARS%" set "VCVARS=C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat"
if not exist "%VCVARS%" set "VCVARS=C:\Program Files\Microsoft Visual Studio\2022\Community\VC\Auxiliary\Build\vcvars64.bat"
if not exist "%VCVARS%" (
    echo [ERROR] vcvars64.bat not found
    exit /b 1
)

call "%VCVARS%" >nul
if errorlevel 1 (
    echo [ERROR] Failed to initialize MSVC x64 environment
    exit /b 1
)

set "CPP_STD_FLAGS=/std:c++20"
if "%WindowsSDKVersion:~0,6%"=="10.0.1" set "CPP_STD_FLAGS=/std:c++17 /await /wd5205"
set "COMMON_FLAGS=/nologo %CPP_STD_FLAGS% /EHsc /utf-8 /W4 /O2 /DNDEBUG /DUNICODE /D_UNICODE"

echo [1/3] Compiling SeamlessWindows.exe ...
rc /nologo /fo "%OBJ_DIR%\app_icon.res" "%SCRIPT_DIR%src\app_icon.rc"
if errorlevel 1 (
    echo [ERROR] Resource compilation failed
    exit /b 1
)
cl %COMMON_FLAGS% /Fo"%OBJ_DIR%\\" ^
    "%SCRIPT_DIR%src\utf8_util.cpp" ^
    "%SCRIPT_DIR%src\config_store.cpp" ^
    "%SCRIPT_DIR%src\rolling_logger.cpp" ^
    "%SCRIPT_DIR%src\single_instance.cpp" ^
    "%SCRIPT_DIR%src\autostart_manager.cpp" ^
    "%SCRIPT_DIR%src\clipboard_writer.cpp" ^
    "%SCRIPT_DIR%src\clipboard_reader.cpp" ^
    "%SCRIPT_DIR%src\hotkey_util.cpp" ^
    "%SCRIPT_DIR%src\hotkey_dialog.cpp" ^
    "%SCRIPT_DIR%src\frame_reassembler.cpp" ^
    "%SCRIPT_DIR%src\p2p_protocol.cpp" ^
    "%SCRIPT_DIR%src\content_validator.cpp" ^
    "%SCRIPT_DIR%src\media_clipboard.cpp" ^
    "%SCRIPT_DIR%src\p2p_server.cpp" ^
    "%SCRIPT_DIR%src\recovery_guard.cpp" ^
    "%SCRIPT_DIR%src\ble_gatt_server.cpp" ^
    "%SCRIPT_DIR%src\tray_app.cpp" ^
    "%SCRIPT_DIR%src\main.cpp" ^
    "%OBJ_DIR%\app_icon.res" ^
    /Fe:"%BUILD_DIR%\SeamlessWindows.exe" ^
    /link /SUBSYSTEM:WINDOWS WindowsApp.lib User32.lib Shell32.lib Gdi32.lib Advapi32.lib Ole32.lib Setupapi.lib Ws2_32.lib Iphlpapi.lib Bcrypt.lib Windowscodecs.lib

if errorlevel 1 (
    echo [ERROR] SeamlessWindows.exe build failed
    exit /b 1
)

echo [2/3] Compiling SeamlessTests.exe ...
cl %COMMON_FLAGS% /Fo"%OBJ_DIR%\test\\" ^
    "%SCRIPT_DIR%src\utf8_util.cpp" ^
    "%SCRIPT_DIR%src\config_store.cpp" ^
    "%SCRIPT_DIR%src\rolling_logger.cpp" ^
    "%SCRIPT_DIR%src\single_instance.cpp" ^
    "%SCRIPT_DIR%src\autostart_manager.cpp" ^
    "%SCRIPT_DIR%src\clipboard_writer.cpp" ^
    "%SCRIPT_DIR%src\clipboard_reader.cpp" ^
    "%SCRIPT_DIR%src\hotkey_util.cpp" ^
    "%SCRIPT_DIR%src\frame_reassembler.cpp" ^
    "%SCRIPT_DIR%src\p2p_protocol.cpp" ^
    "%SCRIPT_DIR%src\content_validator.cpp" ^
    "%SCRIPT_DIR%src\media_clipboard.cpp" ^
    "%SCRIPT_DIR%src\recovery_guard.cpp" ^
    "%SCRIPT_DIR%tests\unit_tests.cpp" ^
    /Fe:"%BUILD_DIR%\SeamlessTests.exe" ^
    /link /SUBSYSTEM:CONSOLE User32.lib Shell32.lib Advapi32.lib Ole32.lib Setupapi.lib Bcrypt.lib Windowscodecs.lib

if errorlevel 1 (
    echo [ERROR] SeamlessTests.exe build failed
    exit /b 1
)

echo [3/3] Running unit tests ...
"%BUILD_DIR%\SeamlessTests.exe"
if errorlevel 1 (
    echo [ERROR] Unit tests failed
    exit /b 1
)

echo [OK] Build and unit tests succeeded:
dir /b "%BUILD_DIR%\SeamlessWindows.exe" "%BUILD_DIR%\SeamlessTests.exe"
exit /b 0
