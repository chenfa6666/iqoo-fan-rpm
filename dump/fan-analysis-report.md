# iQOO 15 Ultra (V2546A / canoe) 风扇 PWM & RPM 全链路分析

采集：2026-12-07 16:04 ~ 16:13
设备：V2546A (PD2546)，Android 17 (SDK 37)，kernel 6.12.58-android16-6，canoe
Root：KernelSU (`u:r:ksu:s0`)，SELinux Enforcing
风扇模组：**TD_1503**（DTS label）

---

## 一、一句话答案

**PWM 在 `/dev/fanpwm`（字符设备，写 0-255）；RPM 在内核里根本没有节点，它来自 GPIO 216 的脉冲计数，由 SSC 传感器 `fan_speed_detect` 和 PEM MCU 两路各自采集，用户态分别从 `android.sensor.fan_speed`(66633) 和 `/proc/pem/thml_fan_type` 拿到。**

---

## 二、硬件层（DTS + 原理图信息）

```
/proc/device-tree/soc/pwm-fan/
├── compatible          = "pwm-fan"
├── label               = "TD_1503"
├── pwms                = <0x738  0x1  0x00009c40>
│                          │      │     └ period 40000 ns → 25 kHz
│                          │      └────── channel 1
│                          └───────────── phandle → pmh0101-pwm
├── fan-supply          = phandle 0x443 → rpmh-regulator-b1b-e0
├── fan-shift-en-gpios  = phandle 0x336 → 电平转换器使能
├── pinctrl-0 / -1      = 0x739 / 0x73a
└── pinctrl-names       = "default" "normal"
```

**PWM 控制器**：`/sys/class/pwm/pwmchip1`，`compatible = qcom,pmh0101-pwm`，npwm=4，挂在 `c426000.spmi:pmh0101@1:led-controller` 下。
另一个 `pwmchip0`（`qcom,pmk8850-pwm`，npwm=2）与风扇无关。

**转速反馈引脚**：GPIO **216**，来自 SSC 配置：
```json
// /vendor/etc/sensors/config/vsen_fan_speed_detect.json
"fan_speed_detect_0_platform": {
  "owner": "fan_speed_detect",
  "dri_irq_num":        { "data": "216" },   ← 脉冲中断线
  "irq_is_chip_pin":    { "data": "1"   },
  "irq_pull_type":      { "data": "0"   },
  "irq_drive_strength": { "data": "0"   },
  "vddio_rail":         { "data": "/pmic/client/sensor_vddio" },
  "rail_on_state":      { "data": "2"   }
}
```

即：风扇转速线接在 SoC 的 GPIO 216 上，作为脉冲输入，由两个消费者各自计数。

---

## 三、PWM 通路（输入侧）

### 3.1 内核驱动

模块：`vivo_pwm_fan`（built-in，`/proc/modules` 里 refcnt=4）
platform device：`soc:pwm-fan`
绑定驱动：`/sys/bus/platform/drivers/pwm-fan`

kallsyms 关键符号：
```
pwm_fan_probe            pwm_fan_get_max_state
set_pwm                  pwm_fan_get_cur_state
__set_pwm (行 326)       pwm_fan_set_cur_state
fanpwm_write (行 574)    pwm_fan_cooling_ops
fanpwm_offset_write (704) pwm_fan_power_off
pulse_handler            pwm_fan_shutdown
sample_timer             fanpwm_wq
fanpwm_read              g_pwm_fan_ctx
init_dev_fanpwm          pwm_fan_get_cooling_data
pwm_fan_clear_global_ctx pwm_gpio_init_pinctrl
```

> `pulse_handler` / `sample_timer` 这套 RPM 采集框架在驱动里存在，但本机 DTS 未把 tach 接到内核 GPIO，实测 read 恒为 0，属于死代码。

### 3.2 字符设备接口

```
crw-rw-r-- 1 root system u:object_r:vendor_thermal_configs:s0  467, 0  /dev/fanpwm
crw-rw-r-- 1 root system u:object_r:vendor_thermal_configs:s0  466, 0  /dev/fanpwm_offset
```

- `/dev/fanpwm`：写 0-255 = 目标占空比
- `/dev/fanpwm_offset`：写负数 = 闭环微调量
- **读两个设备都恒返回 0**（4/8/16/32/64/128 字节 × 12 次采样全零）

class 节点下只有 `dev` / `uevent` / `power`，**没有任何数值属性文件**，控制全靠 write()。

### 3.3 实际生效公式

dmesg 直接给出：
```
__set_pwm: pwm_value 78, pwm_target_value 83, pwm_offset_value -5
```
**最终占空比 = target + offset**，offset 为负值做闭环收敛。

---

## 四、RPM 通路（输出侧）—— 内核完全缺席

### 4.1 内核侧确认缺失

```
/sys/class/hwmon/  →  只有 hwmon0 (qti_btl = 电池温度记录器)
```
没有 `fan1_input`，没有 `pwm1`。
`/sys/class/thermal/cooling_device33` 的 `type=pwm-fan`，但 `max_state=0`、`cur_state=0`，是空壳注册，thermal 框架驱动不了它。

### 4.2 来源 A：SSC 传感器（给应用层看）

```
/sys/class/thermal 无对应
dumpsys sensorservice:
  0x000a2adf  fan_speed  Non-wakeup | vivo | ver:1
              type: android.sensor.fan_speed(66633)  flags:0x2
              samplingPeriod = 200000 us
```

framework 里的传感器常量名：**`android.sensor.vivo_fan_speed_detect`**（framework.jar classes2.dex）

logcat 原始事件（5 个 float）：
```
fan_speed_event: 19200.000000, 1.000000, 959.000000, 5.000000, 0.000000, 0.000000
                 ↑ RPM         ↑ 有效     ↑ RPM/20     ↑ 窗口
```
字段 2 ≈ RPM/20（19200→959, 19820→991, 19440→972），是脉冲计数值。

订阅者（均为 uid 1000 / system）：
- `com.pemPieProcess`
- `com.ueppp.misc.temperature.AirCoolingScene`
- `f3.a`（混淆的内部类）

### 4.3 来源 B：PEM MCU（给控制层用）

```
/proc/pem/thml_fan_type   (-rw-rw-rw-, u:object_r:proc_pem:s0)
读出的内容形如：  c900385,19440
                  ↑ 寄存器   ↑ RPM
```

配合 dmesg：
```
pem_driver: pem_thml_fan_type_store type: c900385,19220
pem_driver: pem_thml_fan_type_read ppos 270  15
```

PEM 寄存器语义（从日志归纳）：

| 寄存器 | 含义 | 观测值 |
|---|---|---|
| `c900385` | 当前 RPM | 19200 / 19340 / 19420 … |
| `c900303` | 场景/模式回读 | 19200 |
| `c900185` | 状态值 | 0 / 4720 |
| `c900186` | 状态值 | 0 |
| `c900104` | 兜底值 | — |
| `c900285` | 状态值 | 8720 |

写格式：`<reg>,<val>`，正好 15 字节（`ppos 270 15`）。

---

## 五、控制层：thermal-engine-v2 闭环算法

进程：`/vendor/bin/thermal-engine-v2`（重启后 PID 8483）
打开的设备：`fd → /dev/fanpwm`、`fd → /dev/fanpwm_offset`
依赖库：`libvivo-thermal.so`（461 KB，**不含任何 fan 字符串，风扇逻辑全在主程序里**）

### 5.1 线程与函数

```
vivo_fan_duty_monitor        ← 轮询 /dev/fanpwm 当前 duty
vivo_fan_closed_loop_thread  ← PID 闭环
vivo_fan_parameter_config    ← 读写 /proc/pem/thml_fan_type
vivo_fan_closed_loop         ← 闭环主体
fan_pwm_ramp                 ← 渐变线程
fan_action / fan_dev_add     ← 动作下发
fan_param_execute_handle     ← 参数执行
fan_scene_handle             ← 场景切换
fan_exception_handle         ← 异常处理
fan_is_user_change_handle    ← 用户手动干预
fan_is_need_limit_handle     ← 限速判定
fan_night_fast_charge_limit_handle  ← 夜间快充限速
fan_monster_enhancement_ratio_handle ← 性能模式增强
```

### 5.2 闭环硬编码参数（从二进制字符串直接读出）

| 参数 | 值 | 字符串证据 |
|---|---|---|
| 补偿量限幅 | **±5** | `Compensation limit reached (+/-5). Skipping.` |
| 最大调整次数 | **10** | `Max adjustments limit (10). Stop adjusting.` |
| 总时长上限 | **2 分钟** | `Total time limit (>2min). Stop adjusting.` |
| 等待窗口 | **>5s 且 ≥2 次采样** | `Wait condition met (Time > 5s && Count >= 2)` |
| 强制检查超时 | **>10s** | `Wait timeout (>10s). Forcing check` |
| 死区 | **Margin** | `Check RPM: %d, Target: %d (Diff: %d, Margin: %d)` |
| duty 上限 | **100** | `Total duty > 100, keep original compensation %d` |
| howling 重试 | **<3 次** | `howling_exception_retry_count %d < 3` |
| 渐变 | max_step / interval 可配 | `ramp init ok, current_pwm=%d, max_step=%d, interval=%dms` |

### 5.3 实测闭环样本

```
16:11:42  Check RPM: 19340, Target: 18500 (Diff: 840, Margin: 555)
          Adjusted Offset: -4 (Base Duty: 100)

16:11:49  Wait condition met (Time > 5s && Count >= 2). State -> CHECK
          Check RPM: 19820, Target: 18500 (Diff: 1320, Margin: 555)
          Adjusted Offset: -1 (Base Duty: 100)

16:12:00  Wait timeout (>10s). Forcing check. State -> CHECK
          Check RPM: 19420, Target: 18500 (Diff: 920, Margin: 555)
          Adjusted Offset: -2 (Base Duty: 100)
```

**目标 RPM 18500 对应 Base Duty 100**，每超出 margin 就往下压 offset 一格。

### 5.4 状态机

```
IDLE ──(duty 变化)──> WAITING ──(Time>5s && Count>=2)──> CHECK
  ↑                        │                               │
  │                        └──(>10s 超时)──────────────────┤
  │                                                        ↓
  └──(Duty Mismatch / 超出 ±5 / 调整 10 次 / 超 2min)── 调整 offset
```

特殊分支：
- `Ramping, skip closed loop` — 渐变期间不跑闭环
- `Filter Wait Phase` — 滤波等待，忽略更新
- `First read. Sync duty to %d. Skip closed loop.` — 首次读同步
- `No matching RPM target, Skip Closed Loop` — 无目标表项
- `RPM within target range.` — 已在死区内

### 5.5 异常码

```
FAN_START_NO_EXCEPTION
FAN_START_NOT_WORK_EXCEPTION          风扇不转
FAN_START_SPEED_TOO_LOW_EXCEPTION     转速过低
FAN_START_SPEED_CHANGE_EXCEPTION      转速跳变
FAN_START_HOWLING_EXCEPTION           啸叫
FAN_STOP_NO_EXCEPTION
FAN_STOP_NOT_STOP_EXCEPTION           停不下来
```

### 5.6 场景/模式变量（logcat 实测）

```
fan_scene 85 / tmp_fan_scene 3     ← 当前场景 85，目标场景 3
fan_mode 3
fan_param_id 6 → 1
fan_auto_stop 1                    ← 自动停转开
fan_monster_enhancement_ratio 100  ← 性能模式增强比例
limit_fan_pwm 0
fan_start_exception 0 / fan_stop_exception 0
```

---

## 六、应用/framework 层

### 6.1 SystemServer 的 FanPwmMonitor

`services.jar` → `classes3.dex`，类名与字段：
```
fanPwmMonitor        ← 监控线程
fanInit / fanUninit
"fan support "       ← 读 getprop ro.vivo.fan.support
"/dev/fanpwm"        ← 直接打开设备
"fan_duty_cycle"     ← Settings.Global 键名
```
它只读 `/dev/fanpwm`（`O_RDONLY`，fd 1264），把 duty 写进 `content://settings/global/fan_duty_cycle`，然后：
```
SettingsProvider: Notifying for 0: content://settings/global/fan_duty_cycle
AudioSystem: setParameters: fan_duty_cycle=1
```
Audio 服务订阅了这个值做音效联动。

### 6.2 系统属性

```
ro.vivo.fan.support                          = 1
persist.vivo.fan.support_type                = 1
persist.vivo.audio.feature.fan_duty_record.enable = true
```

---

## 七、完整链路图

```
                        ┌──────────────────────────────────────┐
                        │ 应用层 (AirCoolingScene / f3.a)       │
                        │  SensorManager:                      │
                        │  android.sensor.vivo_fan_speed_detect │
                        └──────────────▲───────────────────────┘
                                       │ 200ms
                        ┌──────────────┴───────────────────────┐
                        │ framework.jar  SensorService          │
                        │ services.jar   FanPwmMonitor ─────────┼──> Settings.Global.fan_duty_cycle
                        │                       │ read /dev/fanpwm
                        └───────────────────────┼───────────────┘
                                                │
   ┌────────────────────────────────────────────┼──────────────────────────────┐
   │                                            │                              │
   │  ┌─────────────────────────────────────────▼──────────────────────────┐   │
   │  │ thermal-engine-v2  (PID 8483)                                       │   │
   │  │   vivo_fan_duty_monitor      ← read /dev/fanpwm                     │   │
   │  │   vivo_fan_closed_loop_thread ← PID: ±5 / 10 次 / 2min / margin      │   │
   │  │   vivo_fan_parameter_config  ← /proc/pem/thml_fan_type              │   │
   │  │   fan_pwm_ramp               ← 渐变下发                              │   │
   │  └───────┬───────────────────────────────────────────┬─────────────────┘   │
   │          │ write PWM                                 │ read RPM              │
   │          ▼                                           ▼                       │
   │  ┌───────────────────────────┐          ┌──────────────────────────────┐   │
   │  │ vivo_pwm_fan (built-in)   │          │ pem_driver (built-in)        │   │
   │  │   /dev/fanpwm      (467)  │          │   /proc/pem/thml_fan_type    │   │
   │  │   /dev/fanpwm_offset (466)│          │   reg c900385 = RPM          │   │
   │  │   __set_pwm(target+offset)│          │   reg c900303 = scene        │   │
   │  └───────────┬───────────────┘          └──────────────▲───────────────┘   │
   │              │                                          │                   │
   │              ▼                                          │                   │
   │  ┌───────────────────────────┐          ┌───────────────┴──────────────┐   │
   │  │ pwmchip1 (pmh0101-pwm)    │          │ SSC / ADSP                    │   │
   │  │   channel 1 @ 25 kHz      │          │   fan_speed_detect 传感器     │   │
   │  │   ↓ pinctrl-0/1           │          │   vsen_fan_speed_detect.json  │   │
   │  │   ↓ fan-shift-en-gpios    │          │   dri_irq_num = GPIO 216      │   │
   │  │   ↓ rpmh-regulator-b1b    │          │   → android.sensor.fan_speed  │   │
   │  └───────────┬───────────────┘          └───────────────▲──────────────┘   │
   │              │                                          │                   │
   │              ▼                            GPIO 216 脉冲输入                  │
   │      ┌───────────────┐                                  │                   │
   └─────>│ 风扇 TD_1503  │──────────────────────────────────┘                   │
          └───────────────┘
```

---

## 八、要动手改的话，动哪里

| 目标 | 正确落点 | 注意 |
|---|---|---|
| 读实时转速 | 监听 `android.sensor.fan_speed` (type 66633) | 200ms 一次，字段 0 = RPM |
| 读当前占空比 | `content://settings/global/fan_duty_cycle` | SystemServer 已维护，不需要自己 open |
| 直接控制转速 | `write(/dev/fanpwm, 0..255)` | 会被 thermald 的闭环/ramp 覆盖 |
| 微调补偿 | `write(/dev/fanpwm_offset, -N)` | 限幅 ±5，超了被跳过 |
| 关掉闭环 | `kill thermal-engine-v2` | 会触发热保护，慎 |
| 读 PEM 状态 | `/proc/pem/thml_fan_type` | 只读安全 |

---

## 九、⚠️ 踩过的坑

| 节点 | 后果 |
|---|---|
| `/proc/pem/pem_pid_time` | **读取即内核 panic，设备重启**（已实测触发一次） |
| `/proc/pem/aprocess` | 同族节点，未测，绕开 |
| `/dev/fanpwm` read | 恒返回 0，别当作转速接口 |
| `cooling_device33/cur_state` | max_state=0，写入行为未定义 |

重启副作用：临时 KernelSU 的 `/system/bin/su`（塞在只读 /system）会随重启消失，需要重新激活。

---

## 十、产物清单

```
C:\Users\Chen\Desktop\iqoo15ULTR\
├── dump\
│   ├── dmesg.txt                    34241 行
│   ├── logcat_all.txt               333920 行
│   ├── fan_recon.txt                489 行 首轮扫描
│   ├── probe2..6.txt                DT / 字符设备 / kallsyms / proc 接口
│   ├── fetch-vendor.log             vendor 拉取记录
│   └── strings\
│       ├── thermal-engine-v2.fanstrings.txt   257 条 fan 相关字符串
│       ├── thermal-engine-v2.all.txt          69574 条全量
│       ├── services.jar.fanctx.txt            FanPwmMonitor 上下文
│       └── framework.jar.fanctx.txt           vivo_fan_speed_detect 常量
├── bin\fandump\
│   ├── thermal-engine-v2            12.8 MB
│   ├── libvivo-thermal.so           461 KB
│   ├── libthermalclient.so          69 KB
│   ├── libperf-thermalprovider.so   69 KB
│   ├── android.hardware.thermal-service.qti  303 KB
│   ├── services.jar                 38.5 MB
│   ├── framework.jar                55.1 MB
│   ├── runtime_fan.txt              运行时闭环日志
│   ├── sensors\config\vsen_fan_speed_detect.json   ★ GPIO 216
│   ├── sensors\config\（全部 45 个 SSC 配置）
│   └── thermal\thermal_config.xml   结温/寿命策略（无风扇段）
└── *.sh / *.py                      采集与分析脚本
```
