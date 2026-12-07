package com.littlesauce.fanrpm;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 桥接控制面板：启动 FanService，实时显示取数链路状态，并提供手动清理/重启。
 */
public class MainActivity extends Activity {

    private static final String KEY = "fan_rpm_cache";

    private TextView status;
    private Button btnKill, btnRestart;
    private final Handler h = new Handler(Looper.getMainLooper());

    private int lastVal = Integer.MIN_VALUE;
    private long lastChangeAt = 0L;
    private int changeCount = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(48), dp(24), dp(24));

        status = new TextView(this);
        status.setTextSize(14f);
        status.setLineSpacing(9f, 1f);
        status.setTypeface(Typeface.MONOSPACE);
        root.addView(status);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, dp(24), 0, 0);

        btnKill = new Button(this);
        btnKill.setText("清理 root shell");
        btnKill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FanService s = FanService.get();
                if (s != null) {
                    s.killAllShells();
                }
            }
        });
        bar.addView(btnKill, new LinearLayout.LayoutParams(0, -2, 1f));

        btnRestart = new Button(this);
        btnRestart.setText("重启 root shell");
        btnRestart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FanService s = FanService.get();
                if (s != null) {
                    s.restartShell();
                }
            }
        });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, -2, 1f);
        rlp.setMargins(dp(12), 0, 0, 0);
        bar.addView(btnRestart, rlp);

        root.addView(bar);
        setContentView(root);

        Intent i = new Intent(this, FanService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }

        h.post(update);
    }

    private final Runnable update = new Runnable() {
        @Override
        public void run() {
            StringBuilder sb = new StringBuilder();

            sb.append("◆ 服务\n");
            sb.append("  状态      : ")
                    .append(FanService.sServiceRunning ? "运行中" : "未运行").append('\n');

            sb.append("\n◆ root shell\n");
            if (FanService.sShellAlive) {
                sb.append("  状态      : 存活\n");
                // 用 ps ELAPSED 的真实运行时长，5 秒采样一次、每秒插值
                if (FanService.sShellElapsed >= 0) {
                    long live = FanService.sShellElapsed
                            + (System.currentTimeMillis() - FanService.sShellElapsedAt) / 1000;
                    sb.append("  已运行    : ").append(fmt(live)).append('\n');
                } else {
                    sb.append("  已运行    : 读取中…\n");
                }
            } else {
                sb.append("  状态      : 未启动\n");
            }
            sb.append("  实例数    : ").append(FanService.sShellCount).append('\n');
            sb.append("  累计启动  : ").append(FanService.sSpawnCount).append(" 次\n");
            if (!FanService.sLastError.isEmpty()) {
                sb.append("  错误      : ").append(FanService.sLastError).append('\n');
            }

            int v = -1;
            try {
                v = Settings.Global.getInt(getContentResolver(), KEY, -1);
            } catch (Throwable ignored) {
            }

            sb.append("\n◆ 数据\n");
            if (v >= 0) {
                if (v != lastVal) {
                    lastVal = v;
                    lastChangeAt = System.currentTimeMillis();
                    changeCount++;
                }
                long ago = lastChangeAt == 0
                        ? 0 : (System.currentTimeMillis() - lastChangeAt) / 1000;
                sb.append("  当前转速  : ").append(v).append(" RPM\n");
                sb.append("  最后变化  : ").append(ago).append(" 秒前\n");
                sb.append("  变化次数  : ").append(changeCount).append('\n');
                if (v == 0) {
                    sb.append("  链路      : 空闲（风扇停转）\n");
                } else {
                    sb.append("  链路      : ")
                            .append(ago <= 10 ? "正常" : "停滞").append('\n');
                }
            } else {
                sb.append("  当前转速  : 无数据\n");
                sb.append("  链路      : 未建立\n");
            }

            sb.append("\n──────────────\n");
            sb.append("◆ 为什么转速不是立刻出现\n");
            sb.append("  1. SSC 固件每 6 秒采样一次 GPIO 216 脉冲\n");
            sb.append("  2. root shell 每 2 秒轮询 /proc/pem\n");
            sb.append("  3. 控制台 / 设置 每 1.5 秒读 Settings.Global\n");
            sb.append("  所以启动后约 2~8 秒才有第一个有效值。\n");
            sb.append("  风扇停转时显示 0，属正常空闲状态。\n");

            sb.append("\n◆ 权限\n");
            sb.append("  需在 KernelSU 中允许本应用 root\n");
            sb.append("  控制台 / 设置 从 Settings.Global 读取该值");

            status.setText(sb.toString());

            FanService s = FanService.get();
            btnKill.setEnabled(s != null);
            btnRestart.setEnabled(s != null);

            h.postDelayed(this, 1000L);
        }
    };

    private String fmt(long sec) {
        if (sec < 60) {
            return sec + " 秒";
        }
        long m = sec / 60;
        long s = sec % 60;
        if (m < 60) {
            return m + " 分 " + s + " 秒";
        }
        long hh = m / 60;
        return hh + " 时 " + (m % 60) + " 分";
    }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private int dp(int v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }
}
