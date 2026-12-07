# 控制台风扇转速

iQOO 控制台 / 设置页 的散热风扇卡片实时转速显示。

LSPosed 模块 + 一个常驻 root shell 桥接。控制台和设置页各自从 `Settings.Global.fan_rpm_cache` 读取，桥接负责把 `/proc/pem/thml_fan_type` 里的真实转速写进去。

## 支持设备

| 项 | 值 |
|---|---|
| 机型 | iQOO 15 Ultra（V2546A / PD2546） |
| 系统 | Android 17（SDK 37），kernel 6.12.58 |
| Root | KernelSU + Zygisk Next + LSPosed |
| 风扇模组 | TD_1503（DTS label） |

其它带 `pwm-fan` 且暴露 `/proc/pem/thml_fan_type` 的 vivo/iQOO 机型理论上通用，未验证。

## 架构

```
模块 app (com.littlesauce.fanrpm, 需 KernelSU 授权 root)
  └─ FanService（前台服务）
       └─ su -c "setsid sh bridge.sh &"
            └─ root shell（脱离 app 进程组，清后台不受影响）
                 ├─ cat /proc/pem/thml_fan_type   → "c800385,19280"
                 └─ settings put global fan_rpm_cache 19280
                                  ↓
控制台 (com.vivo.vivoconsole)       设置 (com.android.settings)
  └─ Activity.onResume                └─ PreferenceGroup.addPreference
     addView(TextView)                   插入真实 Preference 对象
       ↓                                   ↓
   每 1.5 秒读 Settings.Global       每 1.5 秒读 Settings.Global
```

## 为什么需要 root 桥接

风扇转速只存在于内核私有节点 `/proc/pem/thml_fan_type` 里，该节点的 SELinux 标签是 `proc_pem`，**只有 root 域能读**：

| 身份 | 读取结果 |
|---|---|
| `u:r:ksu:s0`（root） | ✅ `100385,19280` |
| `u:r:shell:s0`（adb / Shizuku） | ❌ Permission denied |
| `u:r:platform_app_36:s0`（控制台） | ❌ Permission denied |

厂商传感器 `android.sensor.fan_speed`（type 66633）也是一条路，但 `minDelay=0` 被 `SensorService` 判为高频传感器，注册需要 `HIGH_SAMPLING_RATE_SENSORS`，控制台没声明这条权限，`registerListener` 直接返回 false。

所以模块 app 自己申请 root、自己维护常驻 shell，是唯一可行的取数方式。

## 为什么转速要等几秒

三层延迟叠加：

1. **SSC 固件 6 秒** —— GPIO 216 的脉冲计数在 ADSP 的传感器核里做，固件按 6 秒周期出一次值
2. **桥接 2 秒** —— `bridge.sh` 的轮询间隔
3. **UI 1.5 秒** —— 控制台/设置的读取间隔

启动后约 2~8 秒出现第一个有效值，取决于启动时刻落在 6 秒周期的哪个位置。风扇停转时显示 0，属正常空闲状态（`fan_auto_stop 1`）。

## 编译

### GitHub Actions

仓库自带 `.github/workflows/build.yml`：

- **打 tag 自动发布**：`git tag v1.2.3 && git push origin v1.2.3`
- **手动触发**：Actions → Build & Release → Run workflow，可自定义版本号、versionCode、是否发布、是否预发布

版本号 `1.2.3` 会自动推导 versionCode `10203`，也可以在手动触发时覆盖。

### 本地构建

**Linux / macOS**

```bash
export ANDROID_HOME=/path/to/android-sdk
bash build.sh 10203 1.2.3
```

**Windows**

```powershell
# 需要 JDK 17 解压到 work\tools\jdk17\
powershell -ExecutionPolicy Bypass -File build.ps1
```

两者流程一致：`aapt2 compile` → `aapt2 link` → 塞 assets → `javac` → `d8` → 合成 → `zipalign` → `apksigner`。

## 安装

```bash
adb push 控制台风扇转速-v1.0.0.apk /data/local/tmp/app.apk
adb shell su -c "pm install -r -t /data/local/tmp/app.apk"
```

vivo 的安装器会拦 `adb install`（`User rejected permissions`），必须走 `pm install`。必要时先关验证：

```bash
adb shell su -c "settings put global verifier_verify_adb_installs 0"
adb shell su -c "settings put global package_verifier_enable 0"
```

配置：

1. **KernelSU** 里允许「控制台风扇转速」root
2. **LSPosed** 作用域勾选 控制台 + 设置（模块已静态声明，安装后自动应用）
3. 打开一次模块 app 启动服务

## 使用

打开模块 app 会看到状态面板：

```
◆ 服务        运行中
◆ root shell  存活 / 已运行 8 分 47 秒 / 实例数 1
◆ 数据        18920 RPM / 链路正常
```

底部两个按钮：

- **清理 root shell** —— 杀掉全部 shell，`supervise()` 5 秒后会自动补一个
- **重启 root shell** —— 先清理再拉起，PID 会变

## 已知限制

- **设置页依赖注入时机**：`com.android.settings` 是 `system_app` 域，某些 ROM 会拦截 LSPosed 注入，此时设置页无转速但控制台正常
- **重装 APK 会留下旧 shell**：root shell 是独立会话，不随 app 卸载退出。旧版本残留时手动清一次 `pkill -f bridge.sh`
- **2 秒滞后**：`Settings.Global` 里的值相对真实转速有 2 秒以内的延迟

## 逆向资料

`dump/` 下有风扇通路的完整分析：

- `fan-analysis-report.md` —— 全链路报告（DTS、字符设备、SSC 传感器、PEM 寄存器、闭环算法）
- `fan_recon.txt` —— 首轮全域扫描原始结果
- `strings/` —— `thermal-engine-v2` 的 fan 相关字符串

关键结论：PWM 走 `/dev/fanpwm`（char 467），RPM 走 GPIO 216 的脉冲计数，闭环由 `thermal-engine-v2` 的 `vivo_fan_duty_monitor` + `vivo_fan_closed_loop_thread` 负责，参数 `±5 offset 限幅 / 最多 10 次调整 / 总时长 2 分钟` 硬编码在二进制里。

## License

MIT
