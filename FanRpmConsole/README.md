# 控制台风扇转速显示 (FanRpmConsole)

LSPosed 模块：在 iQOO「控制台」散热风扇卡片下方、设置页风扇插图底部显示实时转速。

## 架构

```
                 ┌─ root shell 桥接（外部，可选）
                 │   /data/adb/fanbridge.sh
                 │   每 2 秒读 /proc/pem/thml_fan_type
                 │   写 settings put global fan_rpm_cache
                 ↓
        Settings.Global.fan_rpm_cache  ──┐
                                        │  主路径：轮询 1.5s
   SSC/ADSP GPIO 216 脉冲               │
        ↓                               ↓
   android.sensor.fan_speed      MainHook.bind()
   (type 66633, 6s 周期)  ───────→ 备路径：SensorManager
                                        ↓
                                   TextView 显示
```

**取数优先级**：`Settings.Global` → 传感器。

- `Settings.Global` 一旦有有效值，`sSettingsActive` 置位，传感器不再覆盖 UI
- 传感器只在权限允许时才有数据（当前控制台没有 `HIGH_SAMPLING_RATE_SENSORS`，注册会被拒）

## 注入点

| 目标 | 包名 | 位置 |
|---|---|---|
| 控制台 | `com.vivo.vivoconsole` | `Activity.onResume` → `id/fan_module_root` (0x7f090126) |
| 设置 | `com.android.settings` | `VivoCoolingFanIllustrationPreference.onBindVivoHolder` → 字段 `c` |

控制台的风扇动画容器是 `FrameLayout` **0x7f090197**（144dp）。

### 位置策略

`ConstraintLayout.LayoutParams` 被 R8 混淆成 `y.e`，**字段名也一起被混淆**，反射 `topToBottom` 必然失败。所以：

1. 先用 `parent.generateLayoutParams()` 拿到正确类型，再探 `topToBottom` 字段
2. 探测失败则退回到 `anchor`（风扇容器）内部底部居中

当前实际走的是第 2 条。

## 数据源说明

### Settings.Global（主路径）

键名 `fan_rpm_cache`，写入方式：

```sh
settings put global fan_rpm_cache 19280
```

模块读取：

```java
Settings.Global.getInt(cr, "fan_rpm_cache", -1)
```

不需要权限，读取端零依赖。

### 传感器（备路径）

`android.sensor.fan_speed`，type **66633**，由 GPIO 216 脉冲经 SSC 计数得出，固件固定 6 秒一报。

RegisterListener 会被 `SensorService::getPermissionType` 拒绝：

```cpp
if (minDelay == 0) return HIGH_SAMPLING_RATE;   // 需要 HIGH_SAMPLING_RATE_SENSORS
```

`getSensorList` 能拿到对象，但 `registerListener` 返回 false —— 这是最容易误判的地方。

## 精简记录

| 项 | v6 | v7 |
|---|---|---|
| dex | 18084 B | **10784 B** |
| 源码 | ~700 行 | **~290 行** |
| 数据源 | 传感器 → root shell → Settings.Global | **Settings.Global → 传感器** |
| system_server hook | 有 | **已移除** |
| su / exec 相关 | ~120 行 | **全删** |
| 日志 | 逐条打印传感器列表 | 只留 `sensor register=` |

移除 root shell 的原因：app 进程的 mount namespace 是 zygote fork 时的快照，看不到 KernelSU 挂进 `/system` 的 su，`Runtime.exec` 一律 `error=2`。这条路径在 app 内永远不会通，留着只是死代码。

## 编译

```powershell
# 需要 JDK 17 在 work\tools\jdk17\
powershell -ExecutionPolicy Bypass -File build.ps1
```

流程：`aapt2 compile` → `aapt2 link` → 塞 assets → `javac` → `d8` → 合成 → `zipalign` → `apksigner`

## 安装

vivo 的安装器会拦 adb 安装（`User rejected permissions`），用 pm 绕过：

```powershell
adb push 控制台风扇转速.apk /data/local/tmp/fanrpm.apk
adb shell pm install -r -t /data/local/tmp/fanrpm.apk
```

## 作用域

```
com.vivo.vivoconsole
com.android.settings
```

---

# 配套：root 桥接

模块只负责显示，数据由外部 root shell 喂进来。

## 脚本

`/data/adb/fanbridge.sh`

```sh
#!/system/bin/sh
while true; do
  v=$(cat /proc/pem/thml_fan_type 2>/dev/null | cut -d, -f2 | tr -d ' \r\n')
  [ -n "$v" ] && settings put global fan_rpm_cache "$v"
  sleep 2
done
```

数据源 `/proc/pem/thml_fan_type` 内容格式：

```
c800385,19280
  ↑状态字   ↑RPM
```

## 启动

```powershell
adb shell "su -c 'nohup sh /data/adb/fanbridge.sh >/dev/null 2>&1 &'"
```

验证：

```powershell
adb shell settings get global fan_rpm_cache
```

## 开机自启

`/data/adb/service.d/fanrpm_bridge.sh`，延迟 45 秒等系统服务就绪。

**仅硬重启生效**。软重启（`ctl.restart zygote`）不触发 `service.d`，需要手动跑一次上面的启动命令。

## 注意

桥接进程死了不会报错，UI 会停在最后一个值上。看到转速不动，先确认：

```powershell
adb shell "ps -A -o PID,ARGS | grep fb.sh"
```
