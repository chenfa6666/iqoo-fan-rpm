#!/system/bin/sh
echo "=== 电脑模式是否激活 ==="
settings get secure desktop_mode 2>/dev/null
settings get global desktop_mode 2>/dev/null
echo "外部显示:"
dumpsys display 2>/dev/null | grep -E 'mDisplayId|state=|DisplayDeviceInfo' | head -8

echo ""
echo "=== 电脑模式相关进程 ==="
for p in com.vivo.desktop.systemui com.vivo.desktop.launcher com.vivo.multifreeform; do
  pid=$(pidof $p)
  echo "  $p = ${pid:-未运行}"
done

echo ""
echo "=== LSPosed scope ==="
sqlite3 /data/adb/lspd/config/modules_config.db \
  "select app_pkg_name from scope where module_pkg_name='com.littlesauce.fanrpm';" 2>&1

echo ""
echo "=== 模块是否启用 ==="
sqlite3 /data/adb/lspd/config/modules_config.db \
  "select module_pkg_name, enabled from modules_state;" 2>&1

echo ""
echo "=== 最近的 FanRpm 日志（全部）==="
logcat -d -t 5000 2>/dev/null | grep -a 'FanRpm' | grep -av adbd | sed -E 's/^.*\[FanRpm\]/[FanRpm]/' | tail -10
echo "(空表示 hook 未触发)"
