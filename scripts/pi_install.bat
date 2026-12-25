@echo off
chcp 65001 >nul
setlocal EnableExtensions
rem ============================================================================================================
rem  Cài APK tất cả trong một (OBD Gateway + UI luyện tập "Nhịp lái") lên Raspberry Pi 4 chạy AOSP 16 / LineageOS qua ADB.
rem
rem  Cách dùng (từ thư mục gốc repo, sau khi build APK: cd android, rồi gradlew :gateway:assembleDebug):
rem      scripts\pi_install.bat 10.170.251.14          ADB qua Wi-Fi (cổng mặc định 5555)
rem      scripts\pi_install.bat 10.170.251.14:5555     chỉ rõ cổng
rem      scripts\pi_install.bat                        ADB qua cáp USB-C (chỉ một thiết bị đang cắm)
rem
rem  Trên Pi: Settings > System > Raspberry Pi settings > bật ADB. IP xem ở Settings > About tablet.
rem ============================================================================================================

set "ROOT=%~dp0.."
set "PKG=com.obdpi.gateway"
set "APK=%ROOT%\android\gateway\build\outputs\apk\debug\gateway-debug.apk"

set "ADB=adb"
where adb >nul 2>&1 || set "ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"
if /i not "%ADB%"=="adb" if not exist "%ADB%" (
    echo [LỖI] Không tìm thấy adb. Cài Android SDK Platform-Tools hoặc thêm platform-tools vào PATH.
    exit /b 1
)

if not exist "%APK%" (
    echo [LỖI] Chưa có %APK%
    echo        Build trước:  cd android  rồi  gradlew :gateway:assembleDebug
    exit /b 1
)

set "TARGET="
set "DEV="
if not "%~1"=="" (
    set "TARGET=%~1"
    echo %~1| find ":" >nul || set "TARGET=%~1:5555"
)
if defined TARGET (
    echo === Kết nối %TARGET% ...
    "%ADB%" connect %TARGET%
    set "DEV=-s %TARGET%"
)

"%ADB%" %DEV% get-state >nul 2>&1
if errorlevel 1 (
    echo [LỖI] Không thấy Pi qua ADB. Kiểm tra: cùng mạng Wi-Fi, đã bật ADB trên Pi, đã bấm Allow trên màn hình Pi,
    echo        tắt VPN trên laptop. Thử lại: "%ADB%" connect ^<IP^>:5555
    exit /b 1
)
echo === Phiên bản Android / API trên Pi (cần Android 8+, AOSP 16 = API 36):
"%ADB%" %DEV% shell getprop ro.build.version.release
"%ADB%" %DEV% shell getprop ro.build.version.sdk

echo === Cài Nhịp lái (gateway + UI luyện tập, một APK) ...
"%ADB%" %DEV% install -r "%APK%"
if errorlevel 1 (
    echo [LỖI] Cài APK thất bại. Nếu báo INSTALL_FAILED_UPDATE_INCOMPATIBLE: "%ADB%" %DEV% uninstall %PKG% rồi chạy lại.
    exit /b 1
)

echo === Cấp quyền Bluetooth + thông báo, miễn tối ưu pin ...
"%ADB%" %DEV% shell pm grant %PKG% android.permission.BLUETOOTH_CONNECT
"%ADB%" %DEV% shell pm grant %PKG% android.permission.POST_NOTIFICATIONS
"%ADB%" %DEV% shell dumpsys deviceidle whitelist +%PKG% >nul

rem Từ 0.5.0 UI luyện tập nằm sẵn trong APK này. App UI riêng cũ (com.obdpi.trainer) không cần nữa: chỉ nhắc, không tự gỡ.
"%ADB%" %DEV% shell pm path com.obdpi.trainer >nul 2>&1
if not errorlevel 1 (
    echo [LƯU Ý] Pi còn app UI riêng cũ com.obdpi.trainer. Không cần nữa, gỡ nếu muốn: "%ADB%" %DEV% uninstall com.obdpi.trainer
)

echo === Mở Nhịp lái (cũng để tự chạy được sau khi Pi khởi động lại) ...
"%ADB%" %DEV% shell am start -n %PKG%/.SetupActivity >nul

echo.
echo XONG. Trên màn hình Pi, app Nhịp lái tự làm theo thứ tự:
echo   1. Xin quyền Bluetooth + thông báo (script đã cấp sẵn)
echo   2. Bật Bluetooth, tìm Vgate đã ghép đôi (ghép "Android-Vlink" PIN 1234 trong Settings ^> Bluetooth trước),
echo      kết nối xe và báo từng bước: OK / lỗi gì / cách sửa. Lỗi thì gateway tự thử lại.
echo   3. Kết nối xe OK: tự vào màn hình luyện tập. Nút "Chạy giả lập" để thử không cần xe.
echo   Tự chạy gateway khi Pi khởi động: nút Chẩn đoán ^> tick "Tự chạy khi Raspberry Pi khởi động".
echo Xem log:  "%ADB%" %DEV% logcat -s obdpi
endlocal
