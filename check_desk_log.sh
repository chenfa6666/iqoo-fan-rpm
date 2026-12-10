#!/system/bin/sh
echo "=== FanRpm desk 日志 ==="
logcat -d -t 4000 2>/dev/null | grep -a 'FanRpm' | grep -a 'desk' | sed -E 's/^.*\[FanRpm\]/[FanRpm]/' | tail -10
echo "(空 = 注入未触发或日志被冲掉)"

echo ""
echo "=== 全部 FanRpm 日志 ==="
logcat -d -t 4000 2>/dev/null | grep -a 'FanRpm' | grep -av adbd | sed -E 's/^.*\[FanRpm\]/[FanRpm]/' | tail -12

echo ""
echo "=== SystemUI 进程 ==="
pidof com.vivo.desktop.systemui

echo ""
echo "=== cache / pem / mode ==="
echo "cache = $(settings get global fan_rpm_cache)"
echo "pem   = $(cat /proc/pem/thml_fan_type 2>/dev/null)"
echo "mode  = $(settings get secure vivo_cooling_fan_mode_selection)"
echo "autostop = $(settings get secure vivo_cooling_fan_auto_stop_switch_state)"
