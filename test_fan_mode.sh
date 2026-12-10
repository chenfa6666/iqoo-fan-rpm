#!/system/bin/sh
echo "=== 初始 ==="
echo "mode_selection = $(settings get secure vivo_cooling_fan_mode_selection)"
echo "mode_progress  = $(settings get secure vivo_cooling_fan_mode_progress)"
echo "duty_cycle     = $(settings get global fan_duty_cycle)"
echo "pem            = $(cat /proc/pem/thml_fan_type 2>/dev/null)"

echo ""
echo "=== 切换到 低噪音 (mode_selection=0) ==="
settings put secure vivo_cooling_fan_mode_selection 0
sleep 6
echo "duty_cycle = $(settings get global fan_duty_cycle)"
echo "pem        = $(cat /proc/pem/thml_fan_type 2>/dev/null)"

echo ""
echo "=== 切换到 疾速 (mode_selection=100) ==="
settings put secure vivo_cooling_fan_mode_selection 100
sleep 6
echo "duty_cycle = $(settings get global fan_duty_cycle)"
echo "pem        = $(cat /proc/pem/thml_fan_type 2>/dev/null)"

echo ""
echo "=== 恢复 智能 (mode_selection=50) ==="
settings put secure vivo_cooling_fan_mode_selection 50
sleep 4
echo "duty_cycle = $(settings get global fan_duty_cycle)"
echo "pem        = $(cat /proc/pem/thml_fan_type 2>/dev/null)"
