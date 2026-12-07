package com.littlesauce.fanrpm;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;

/**
 * 常驻 root shell 桥接。
 *
 *  1. 脚本落地到 app 私有目录，用 setsid 启动，脱离 app 进程组
 *  2. 存活检测用 ps 计数，保证系统里始终只有一个 shell
 *  3. onDestroy 不杀 shell，清后台后它继续写 Settings.Global
 */
public class FanService extends Service {

    private static final String TAG = "FanRpm";

    private static final String SCRIPT =
            "#!/system/bin/sh\n"
                    + "while true; do\n"
                    + "  v=$(cat /proc/pem/thml_fan_type 2>/dev/null | cut -d, -f2 | tr -d ' ')\n"
                    + "  if [ -n \"$v\" ]; then\n"
                    + "    settings put global fan_rpm_cache \"$v\" 2>/dev/null\n"
                    + "  fi\n"
                    + "  sleep 2\n"
                    + "done\n";

    /** 只匹配真正的 bridge 进程，不会误伤 pkill/ps 自身 */
    private static final String KILL_CMD =
            "ps -A -o PID,ARGS 2>/dev/null | grep 'bridge\\.sh' | grep -v grep "
                    + "| awk '{print $1}' | xargs -r kill -9";

    private static final String COUNT_CMD =
            "ps -A -o ARGS 2>/dev/null | grep 'bridge\\.sh' | grep -v grep | wc -l";

    private volatile boolean running = true;
    private Thread worker;

    private static volatile FanService sInstance;

    /* ===== 对外状态 ===== */
    public static volatile boolean sServiceRunning = false;
    public static volatile boolean sShellAlive = false;
    /** shell 的真实已运行秒数（来自 ps ELAPSED），-1 表示未知 */
    public static volatile long sShellElapsed = -1L;
    /** 上面那个数值的采样时刻，用于每秒插值 */
    public static volatile long sShellElapsedAt = 0L;
    public static volatile long sSpawnCount = 0L;
    public static volatile int sShellCount = 0;
    public static volatile String sLastError = "";

    public static FanService get() {
        return sInstance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        sServiceRunning = true;
        startForeground(1, buildNotification());
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                supervise();
            }
        }, "fanrpm-bridge");
        worker.start();
        Log.i(TAG, "service onCreate uid=" + android.os.Process.myUid());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        sServiceRunning = true;
        return START_STICKY;
    }

    /** 维持"恰好一个" root shell */
    private void supervise() {
        while (running) {
            try {
                int n = countShells();
                sShellCount = n;
                if (n == 1) {
                    // 读真实已运行时长，而不是"检测到的时刻"
                    long e = shellUptimeSeconds();
                    if (e >= 0) {
                        sShellElapsed = e;
                        sShellElapsedAt = System.currentTimeMillis();
                    }
                    sShellAlive = true;
                } else if (n > 1) {
                    killAllShells();
                    sShellAlive = false;
                } else {
                    sShellAlive = false;
                    spawnShell();
                }
            } catch (Throwable t) {
                sShellAlive = false;
                sLastError = t.getClass().getSimpleName() + ": " + t.getMessage();
                Log.w(TAG, "supervise: " + t);
            }
            try {
                Thread.sleep(5000L);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    /** 读 shell 进程的真实已运行秒数（ps ELAPSED），失败返回 -1 */
    private long shellUptimeSeconds() {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c",
                    "ps -A -o ELAPSED,ARGS 2>/dev/null | grep 'bridge\\.sh' "
                            + "| grep -v grep | awk '{print $1}' | head -1"});
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line = r.readLine();
            p.waitFor();
            return parseElapsed(line);
        } catch (Throwable t) {
            return -1L;
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** "04:56" → 296；"01:04:56" → 3896；"2-01:04:56" → 176696 */
    private static long parseElapsed(String s) {
        if (s == null) {
            return -1L;
        }
        s = s.trim();
        if (s.isEmpty()) {
            return -1L;
        }
        long days = 0;
        int dash = s.indexOf('-');
        if (dash > 0) {
            try {
                days = Long.parseLong(s.substring(0, dash));
            } catch (NumberFormatException e) {
                return -1L;
            }
            s = s.substring(dash + 1);
        }
        String[] parts = s.split(":");
        long sec = 0;
        for (String x : parts) {
            try {
                sec = sec * 60 + Long.parseLong(x);
            } catch (NumberFormatException e) {
                return -1L;
            }
        }
        return days * 86400 + sec;
    }

    public int countShells() {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", COUNT_CMD});
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line = r.readLine();
            p.waitFor();
            if (line == null) {
                return 0;
            }
            return Integer.parseInt(line.trim());
        } catch (Throwable t) {
            return 0;
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 杀掉全部 root shell（供按钮调用） */
    public void killAllShells() {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", KILL_CMD});
            p.waitFor();
        } catch (Throwable t) {
            sLastError = "kill: " + t.getMessage();
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
        sShellAlive = false;
        sShellCount = 0;
        sSpawnCount = 0L;
        Log.i(TAG, "all shells killed");
    }

    /** 先清干净再启动一个（供按钮调用） */
    public void restartShell() {
        killAllShells();
        spawnShell();
    }

    private void spawnShell() {
        try {
            File f = new File(getFilesDir(), "bridge.sh");
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(SCRIPT.getBytes("UTF-8"));
            fos.close();
            f.setReadable(true, false);
            f.setExecutable(true, false);

            Runtime.getRuntime().exec(new String[]{"su", "-c",
                    "setsid sh " + f.getAbsolutePath() + " >/dev/null 2>&1 &"});
            sSpawnCount++;
            sLastError = "";
            Log.i(TAG, "root shell spawned via setsid");
        } catch (Throwable t) {
            sLastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.w(TAG, "spawnShell: " + t);
        }
    }

    private Notification buildNotification() {
        String ch = "fanrpm_bridge";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel c = new NotificationChannel(
                        ch, "风扇转速桥接", NotificationManager.IMPORTANCE_MIN);
                c.setShowBadge(false);
                nm.createNotificationChannel(c);
            }
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, ch)
                : new Notification.Builder(this);
        return b.setContentTitle("风扇转速桥接")
                .setContentText("运行中")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        running = false;
        sServiceRunning = false;
        sInstance = null;
        if (worker != null) {
            worker.interrupt();
        }
        super.onDestroy();
    }
}
