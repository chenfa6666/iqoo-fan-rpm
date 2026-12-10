#!/system/bin/sh
echo "=== 状态栏 UI（找 RPM）==="
uiautomator dump /data/local/tmp/desk.xml >/dev/null 2>&1
cat /data/local/tmp/desk.xml 2>/dev/null | grep -oE 'text="[^"]*RPM[^"]*"[^>]*bounds="[^"]*"'
echo ""
echo "=== 顶部状态栏所有文字 ==="
cat /data/local/tmp/desk.xml 2>/dev/null | tr '<' '\n' | grep -oE 'text="[^"]+"[^>]*bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -12
echo ""
echo "=== 日志 ==="
logcat -d -t 3000 2>/dev/null | grep -a 'FanRpm' | grep -a 'desk' | sed -E 's/^.*\[FanRpm\]/[FanRpm]/' | tail -6
