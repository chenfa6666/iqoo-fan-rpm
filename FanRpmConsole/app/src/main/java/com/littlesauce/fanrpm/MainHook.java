package com.littlesauce.fanrpm;

import android.app.Activity;
import android.content.Context;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.util.List;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 风扇转速显示。
 *
 *  控制台 com.vivo.vivoconsole  散热风扇卡片，风扇容器下方
 *  设置   com.android.settings  散热风扇页，插图底部
 *
 * 取数优先级：
 *   1. Settings.Global.fan_rpm_cache   （root 侧桥接写入，主路径）
 *   2. SensorManager type=66633        （权限允许时直接读 SSC 传感器）
 *
 * 采样周期由 SSC 固件固定 6 秒，两条路径都一样。
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String PKG_CONSOLE = "com.vivo.vivoconsole";
    private static final String PKG_SETTINGS = "com.android.settings";

    private static final String TAG = "fan_rpm_view";
    private static final String KEY_RPM = "fan_rpm_cache";

    /* 控制台布局 res/dx.xml = layout/fan_panel_layout */
    private static final int ID_FAN_ROOT = 0x7f090126; // ConstraintLayout fan_module_root
    private static final int ID_FAN_ANIM = 0x7f090197; // FrameLayout 风扇动画 144dp


    private static final int TYPE_FAN_SPEED = 66633;
    private static final int POLL_MS = 1500;

    /** Settings.Global 一旦有有效值，传感器不再覆盖 UI */
    private static volatile boolean sSettingsActive = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (PKG_CONSOLE.equals(lp.packageName)) {
            hookConsole();
        } else if (PKG_SETTINGS.equals(lp.packageName)) {
            hookSettings(lp);
        } else if (PKG_GAMECUBE.equals(lp.packageName)) {
            hookGameCube(lp);
        } else if (PKG_DESKTOP_UI.equals(lp.packageName)) {
            hookDesktopUi(lp);
        }
    }

    // ==================================================== 电脑模式状态栏

    private static final String PKG_DESKTOP_UI = "com.vivo.desktop.systemui";
    private static final String CLS_DESK_STATUSBAR =
            "com.vivo.desktop.systemui.statusbar.ui.view.PhoneStatusBarView";
    /** desktop_status_bar.xml 里右侧图标行（status_bar_actions_container） */
    private static final int ID_DESK_ACTIONS = 0x7f0a034b;

    /**
     * PhoneStatusBarView.onFinishInflate 结束时布局已完整，
     * 往 status_bar_actions_container 的第 0 个位置插入，
     * 即排在剪切板、通知、信号、电池、日期、时钟之前。
     */
    private void hookDesktopUi(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(CLS_DESK_STATUSBAR, lp.classLoader,
                    "onFinishInflate", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                injectDesktopStatusBar((ViewGroup) p.thisObject);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            XposedBridge.log("[FanRpm] desktop statusbar hooked");
        } catch (Throwable t) {
            XposedBridge.log("[FanRpm] desktop statusbar: " + t);
        }
    }

    private static void injectDesktopStatusBar(ViewGroup root) {
        View v = root.findViewById(ID_DESK_ACTIONS);
        if (!(v instanceof ViewGroup)) {
            XposedBridge.log("[FanRpm] desk: actions container not found");
            return;
        }
        ViewGroup actions = (ViewGroup) v;
        if (actions.findViewWithTag(TAG) != null) {
            return;
        }

        final Context ctx = root.getContext();
        TextView tv = new TextView(ctx);
        tv.setTag(TAG);
        tv.setText("-- RPM");
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTextColor(0xE6FFFFFF);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setIncludeFontPadding(false);
        tv.setSingleLine(true);
        // 状态栏很窄，去掉背景，右侧留 6dp 与剪切板图标隔开
        tv.setPadding(dp(ctx, 4), 0, dp(ctx, 6), 0);
        // 前面挂一个风扇图标
        try {
            Drawable icon = makeFanIcon(ctx, dp(ctx, 18), 0xE6FFFFFF);
            tv.setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null);
            tv.setCompoundDrawablePadding(dp(ctx, 3));
        } catch (Throwable t) {
            XposedBridge.log("[FanRpm] desk icon: " + t);
        }

        actions.addView(tv, 0);
        bind(tv);
        // 点击弹出风扇控制面板
        tv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    showDeskFanPanel(v);
                } catch (Throwable t) {
                    XposedBridge.log("[FanRpm] desk popup: " + t);
                }
            }
        });
        XposedBridge.log("[FanRpm] desk: rpm inserted at index 0, children="
                + actions.getChildCount());
    }

    // ==================================================== 状态栏风扇面板

    /* 控制台写入的键（Settings.Secure） */
    private static final String K_FAN_SWITCH = "vivo_cooling_fan_switch";
    private static final String K_FAN_SWITCH_STATE = "vivo_cooling_fan_switch_state";
    private static final String K_FAN_MODE = "vivo_cooling_fan_mode_selection";
    private static final String K_FAN_AUTO_STOP = "vivo_cooling_fan_auto_stop_switch_state";

    private static final int MODE_LOW = 0;
    private static final int MODE_SMART = 50;
    private static final int MODE_FAST = 100;
    private static final String K_FAN_PROGRESS = "vivo_cooling_fan_mode_progress";

    private static void showDeskFanPanel(final View anchor) {
        final Context ctx = anchor.getContext();
        int cText = 0xFFF0F0F0;
        int cSub = 0x99FFFFFF;
        int cAccent = 0xFFFFD54A;

        LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF2181818);
        bg.setCornerRadius(dp(ctx, 14));
        bg.setStroke(dp(ctx, 1), 0x33FFFFFF);
        panel.setBackground(bg);

        // ---------- 标题行：散热风扇 + 当前转速 ----------
        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(ctx);
        title.setText("散热风扇");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        title.setTextColor(cText);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        final TextView rpmVal = new TextView(ctx);
        rpmVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        rpmVal.setTextColor(cAccent);
        rpmVal.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(rpmVal);
        panel.addView(head);

        // ---------- 风扇总开关 ----------
        LinearLayout swRow = new LinearLayout(ctx);
        swRow.setOrientation(LinearLayout.HORIZONTAL);
        swRow.setGravity(Gravity.CENTER_VERTICAL);
        swRow.setPadding(0, dp(ctx, 9), 0, 0);

        TextView swLabel = new TextView(ctx);
        swLabel.setText("风扇开关");
        swLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        swLabel.setTextColor(cText);
        swRow.addView(swLabel, new LinearLayout.LayoutParams(0, -2, 1f));

        final TextView swBtn = new TextView(ctx);
        swBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        swBtn.setGravity(Gravity.CENTER);
        swBtn.setPadding(dp(ctx, 12), dp(ctx, 5), dp(ctx, 12), dp(ctx, 5));
        final int[] fanOn = {readSecure(ctx, K_FAN_SWITCH, 1)};
        renderToggle(ctx, swBtn, fanOn[0] == 1);
        swBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fanOn[0] = fanOn[0] == 1 ? 0 : 1;
                writeSecure(ctx, K_FAN_SWITCH, fanOn[0]);
                writeSecure(ctx, K_FAN_SWITCH_STATE, fanOn[0]);
                renderToggle(ctx, swBtn, fanOn[0] == 1);
            }
        });
        LinearLayout.LayoutParams swlp = new LinearLayout.LayoutParams(-2, -2);
        swlp.setMargins(dp(ctx, 8), 0, 0, 0);
        swRow.addView(swBtn, swlp);
        panel.addView(swRow);

        // ---------- 模式选择 ----------
        panel.addView(sectionLabel(ctx, "模式选择", cSub));

        final LinearLayout modeRow = new LinearLayout(ctx);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {"低噪音", "智能", "疾速"};
        final int[] values = {MODE_LOW, MODE_SMART, MODE_FAST};
        final TextView[] btns = new TextView[3];
        final SeekBar[] seekRef = new SeekBar[1];
        final int curMode = readSecure(ctx, K_FAN_MODE, MODE_SMART);
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView b = new TextView(ctx);
            b.setText(names[i]);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            b.setGravity(Gravity.CENTER);
            b.setPadding(0, dp(ctx, 7), 0, dp(ctx, 7));
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    writeSecure(ctx, K_FAN_MODE, values[idx]);
                    styleModeBtns(ctx, btns, values, idx);
                    // 只有疾速模式允许调节转速档位
                    SeekBar s = seekRef[0];
                    if (s != null) {
                        boolean fast = values[idx] == MODE_FAST;
                        s.setEnabled(fast);
                        s.setAlpha(fast ? 1f : 0.35f);
                    }
                }
            });
            btns[i] = b;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (i > 0) {
                lp.setMargins(dp(ctx, 5), 0, 0, 0);
            }
            modeRow.addView(b, lp);
        }
        panel.addView(modeRow);
        styleModeBtns(ctx, btns, values, nearestModeIndex(curMode));

        // ---------- 疾速转速调节 ----------
        panel.addView(sectionLabel(ctx, "疾速转速调节", cSub));

        SeekBar seek = new SeekBar(ctx);
        seek.setMax(100);
        seek.setProgress(readSecure(ctx, K_FAN_PROGRESS, 100));
        seek.setPadding(dp(ctx, 12), 0, dp(ctx, 12), 0);
        boolean fastInit = nearestModeIndex(curMode) == 2;
        seek.setEnabled(fastInit);
        seek.setAlpha(fastInit ? 1f : 0.35f);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) {
                    writeSecure(ctx, K_FAN_PROGRESS, p);
                }
            }

            @Override public void onStartTrackingTouch(SeekBar s) { }

            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        panel.addView(seek);
        seekRef[0] = seek;

        // ---------- 自动启停 ----------
        LinearLayout stopRow = new LinearLayout(ctx);
        stopRow.setOrientation(LinearLayout.HORIZONTAL);
        stopRow.setGravity(Gravity.CENTER_VERTICAL);
        stopRow.setPadding(0, dp(ctx, 9), 0, 0);

        TextView stopLabel = new TextView(ctx);
        stopLabel.setText("根据温度自动启停");
        stopLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        stopLabel.setTextColor(cText);
        stopRow.addView(stopLabel, new LinearLayout.LayoutParams(0, -2, 1f));

        final TextView stopBtn = new TextView(ctx);
        stopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        stopBtn.setGravity(Gravity.CENTER);
        stopBtn.setPadding(dp(ctx, 12), dp(ctx, 5), dp(ctx, 12), dp(ctx, 5));
        final int[] autoStop = {readSecure(ctx, K_FAN_AUTO_STOP, 1)};
        renderToggle(ctx, stopBtn, autoStop[0] == 1);
        stopBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                autoStop[0] = autoStop[0] == 1 ? 0 : 1;
                writeSecure(ctx, K_FAN_AUTO_STOP, autoStop[0]);
                renderToggle(ctx, stopBtn, autoStop[0] == 1);
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
        slp.setMargins(dp(ctx, 8), 0, 0, 0);
        stopRow.addView(stopBtn, slp);
        panel.addView(stopRow);

        int width = dp(ctx, 258);
        final PopupWindow popup = new PopupWindow(panel, width, -2, true);
        popup.setOutsideTouchable(true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
        int offsetX = -Math.max(0, width - dp(ctx, 110));
        popup.showAsDropDown(anchor, offsetX, dp(ctx, 4));

        updatePopupRpm(ctx, rpmVal);
    }

    private static TextView sectionLabel(Context ctx, String text, int color) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTextColor(color);
        tv.setPadding(0, dp(ctx, 8), 0, dp(ctx, 4));
        return tv;
    }


    /** 画一个五叶风扇图标：宽扇形叶片 + 中心轴孔 */
    private static Drawable makeFanIcon(Context ctx, int sizePx, int color) {
        if (sizePx <= 0) {
            sizePx = 36;
        }
        Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.FILL);

        float cx = sizePx / 2f;
        float cy = sizePx / 2f;
        float r = sizePx * 0.47f;        // 外半径
        float inR = sizePx * 0.10f;      // 叶片内缘（轴孔外沿）
        float span = 52f;                // 每片占 52°，5 片共 260°，留 20° 间隙

        RectF outerRect = new RectF(cx - r, cy - r, cx + r, cy + r);
        RectF innerRect = new RectF(cx - inR, cy - inR, cx + inR, cy + inR);

        for (int i = 0; i < 5; i++) {
            c.save();
            c.rotate(i * 72f, cx, cy);

            Path path = new Path();
            // 内缘起点（-90° 即正上方）
            path.moveTo(cx, cy - inR);
            // 直线拉到外缘
            path.lineTo(cx, cy - r);
            // 外弧顺时针扫过 span
            path.arcTo(outerRect, -90f, span, false);
            // 拉回内缘终点
            float endDeg = -90f + span;
            double rad = Math.toRadians(endDeg);
            path.lineTo(cx + (float) (inR * Math.cos(rad)),
                    cy + (float) (inR * Math.sin(rad)));
            // 内弧逆时针收回
            path.arcTo(innerRect, endDeg, -span, false);
            path.close();

            c.drawPath(path, p);
            c.restore();
        }

        // 轴孔：挖出透明小圆
        p.setColor(0x00000000);
        p.setStyle(Paint.Style.FILL);
        c.drawCircle(cx, cy, inR * 0.72f, p);

        return new BitmapDrawable(ctx.getResources(), bmp);
    }

    private static void updatePopupRpm(Context ctx, TextView tv) {        int rpm = readSettings(ctx);
        if (rpm < 0) {
            tv.setText("-- RPM");
        } else if (rpm == 0) {
            tv.setText("停止");
        } else {
            tv.setText(rpm + " RPM");
        }
    }

    private static void styleModeBtns(Context ctx, TextView[] btns, int[] values, int sel) {
        for (int i = 0; i < btns.length; i++) {
            boolean on = i == sel;
            GradientDrawable d = new GradientDrawable();
            d.setCornerRadius(dp(ctx, 9));
            if (on) {
                d.setColor(0xFFFFD54A);
                btns[i].setTextColor(0xFF1A1A1A);
            } else {
                d.setColor(0x22FFFFFF);
                btns[i].setTextColor(0xCCFFFFFF);
            }
            btns[i].setBackground(d);
        }
    }

    private static int nearestModeIndex(int mode) {
        if (mode < 25) {
            return 0;
        }
        if (mode < 75) {
            return 1;
        }
        return 2;
    }

    private static void renderToggle(Context ctx, TextView btn, boolean on) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(ctx, 11));
        d.setColor(on ? 0xFFFFD54A : 0x33FFFFFF);
        btn.setBackground(d);
        btn.setText(on ? "开" : "关");
        btn.setTextColor(on ? 0xFF1A1A1A : 0xCCFFFFFF);
    }


    /** 写 Settings.Secure；SystemUI 是 system uid，具备 WRITE_SECURE_SETTINGS */
    private static void writeSecure(Context ctx, String key, int value) {
        try {
            Settings.Secure.putInt(ctx.getContentResolver(), key, value);
            XposedBridge.log("[FanRpm] desk write " + key + "=" + value);
        } catch (Throwable t) {
            XposedBridge.log("[FanRpm] desk write fail: " + t);
        }
    }

    private static int readSecure(Context ctx, String key, int def) {
        try {
            return Settings.Secure.getInt(ctx.getContentResolver(), key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    // ==================================================== 游戏魔盒

    private static final String PKG_GAMECUBE = "com.vivo.gamecube";
    private static final String CLS_FAN_ABS =
            "com.vivo.gameassistant.coolingfan.CoolingFanAbsView";

    /** 散热风扇设置页：标题行容器 / 标题 / 开关 */
    private static final int ID_GC_TITLE_ROW = 0x7f0a0b40;
    private static final int ID_GC_TITLE = 0x7f0a0221;
    private static final int ID_GC_SWITCH = 0x7f0a0222;
    /** 性能面板卡片：风扇动画图标 */
    private static final int ID_GC_FAN_ANIM = 0x7f0a008c;


    /**
     * 两个界面共用一个基类 CoolingFanAbsView，它在构造器里 inflate 布局，
     * 所以 hook 构造器是最早能拿到完整视图树的位置。
     */
    private void hookGameCube(XC_LoadPackage.LoadPackageParam lp) {
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                try {
                    onCoolingFanViewCreated(p.thisObject);
                } catch (Throwable ignored) {
                }
            }
        };
        try {
            XposedHelpers.findAndHookConstructor(CLS_FAN_ABS, lp.classLoader,
                    Context.class, cb);
            XposedBridge.log("[FanRpm] gc ctor(Context) hooked");
        } catch (Throwable t) {
            XposedBridge.log("[FanRpm] gc ctor1: " + t);
        }
        try {
            XposedHelpers.findAndHookConstructor(CLS_FAN_ABS, lp.classLoader,
                    Context.class, AttributeSet.class, cb);
            XposedBridge.log("[FanRpm] gc ctor(Context,AttributeSet) hooked");
        } catch (Throwable t) {
            XposedBridge.log("[FanRpm] gc ctor2: " + t);
        }
    }

    private static void onCoolingFanViewCreated(Object view) {
        if (!(view instanceof ViewGroup)) {
            return;
        }
        String cn = view.getClass().getName();
        ViewGroup root = (ViewGroup) view;
        if (cn.endsWith("CoolingFanSettingsView")) {
            injectGcSettings(root);
        } else if (cn.endsWith("CoolingFanView")) {
            injectGcPanel(root);
        }
    }

    /** 截图 2：散热风扇设置页，插在"散热风扇"标题右侧 */
    private static void injectGcSettings(ViewGroup root) {
        View row = root.findViewById(ID_GC_TITLE_ROW);
        if (!(row instanceof ViewGroup)) {
            XposedBridge.log("[FanRpm] gc settings: title row not found");
            return;
        }
        final ViewGroup rg = (ViewGroup) row;
        if (rg.findViewWithTag(TAG) != null) {
            return;
        }

        final Context ctx = root.getContext();
        final TextView tv = buildView(ctx);
        tv.setId(View.generateViewId());
        rg.addView(tv);

        // ConstraintSet 在 vivo 定制的 RoundCard 里不生效，改成布局完成后手动定位
        tv.post(new Runnable() {
            @Override
            public void run() {
                try {
                    View title = rg.findViewById(ID_GC_TITLE);
                    View sw = rg.findViewById(ID_GC_SWITCH);
                    if (title == null) {
                        XposedBridge.log("[FanRpm] gc settings: title null");
                        return;
                    }
                    // 同 panel：addView 后未 layout，宽高都是 0，先 measure
                    tv.measure(
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                    int tw = tv.getMeasuredWidth();
                    int th = tv.getMeasuredHeight();
                    if (tw <= 0) {
                        tw = dp(ctx, 60);
                    }
                    if (th <= 0) {
                        th = dp(ctx, 16);
                    }

                    int gap = dp(ctx, 8);
                    float x = title.getRight() + gap;
                    // 别压到开关
                    if (sw != null && sw.getLeft() > 0) {
                        float limit = sw.getLeft() - tw - gap;
                        if (x > limit) {
                            x = limit;
                        }
                    }
                    if (x < 0) {
                        x = 0;
                    }
                    tv.setX(x);
                    tv.setY(title.getTop() + (title.getHeight() - th) / 2f);
                    XposedBridge.log("[FanRpm] gc settings placed x=" + x
                            + " y=" + tv.getY() + " w=" + tw + " titleR=" + title.getRight());
                } catch (Throwable t) {
                    XposedBridge.log("[FanRpm] gc settings place: " + t);
                }
            }
        });
        bind(tv);
    }

    /** 截图 1：性能面板，贴在风扇图标正下方 */
    private static void injectGcPanel(final ViewGroup root) {
        if (root.findViewWithTag(TAG) != null) {
            return;
        }
        final Context ctx = root.getContext();
        final TextView tv = buildView(ctx);
        // 这个界面不需要半透明底色块，文字直接压在卡片上
        tv.setBackground(null);

        root.post(new Runnable() {
            @Override
            public void run() {
                try {
                    View fan = root.findViewById(ID_GC_FAN_ANIM);
                    if (fan == null) {
                        XposedBridge.log("[FanRpm] gc panel: fan view not found");
                        return;
                    }
                    ViewParent fp = fan.getParent();
                    if (!(fp instanceof ViewGroup)) {
                        XposedBridge.log("[FanRpm] gc panel: fan parent invalid");
                        return;
                    }
                    ViewGroup fb = (ViewGroup) fp;
                    if (fb.findViewWithTag(TAG) != null) {
                        return;
                    }
                    // 同一实例可能被重复 add，先摘掉旧 parent
                    ViewParent old = tv.getParent();
                    if (old instanceof ViewGroup) {
                        ((ViewGroup) old).removeView(tv);
                    }
                    fb.addView(tv);
                    tv.measure(
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                    int tw = tv.getMeasuredWidth();
                    int th = tv.getMeasuredHeight();
                    if (tw <= 0) {
                        tw = dp(ctx, 60);
                    }
                    if (th <= 0) {
                        th = dp(ctx, 16);
                    }

                    // 中心对准风扇图标：CoolingFanAnimateView 撑满容器，
                    // getWidth() 是容器宽度，没法用它算图标中心，
                    // 按视觉实测取容器左起 34dp（风扇图标圆心）
                    final float centerX = dp(ctx, 34);
                    float y = fan.getBottom() - th + dp(ctx, 8);
                    if (y < 0) {
                        y = 0;
                    }
                    tv.setX(centerX - tw / 2f);
                    tv.setY(y);
                    // 文本宽度变化时以 centerX 为轴左右对称扩展
                    tv.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                        @Override
                        public void onLayoutChange(View v, int l, int t, int r, int b,
                                                   int ol, int ot, int or, int ob) {
                            v.setX(centerX - (r - l) / 2f);
                        }
                    });
                    XposedBridge.log("[FanRpm] gc panel below fan"
                            + " fanB=" + fan.getBottom()
                            + " fanW=" + fan.getWidth() + " fanH=" + fan.getHeight()
                            + " tw=" + tw + " th=" + th
                            + " cx=" + centerX + " x=" + tv.getX() + " y=" + y);
                    bind(tv);
                } catch (Throwable t) {
                    XposedBridge.log("[FanRpm] gc panel place: " + t);
                }
            }
        });
    }


    // ==================================================== 控制台

    private void hookConsole() {
        XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                final Activity a = (Activity) p.thisObject;
                if (a == null || a.isFinishing()) {
                    return;
                }
                Runnable r = new Runnable() {
                    @Override
                    public void run() {
                        attachConsole(a);
                    }
                };
                a.runOnUiThread(r);
                new Handler(Looper.getMainLooper()).postDelayed(r, 600L);
            }
        });
    }

    private static void attachConsole(Activity act) {
        try {
            View root = act.findViewById(ID_FAN_ROOT);
            if (!(root instanceof ViewGroup)) {
                return;
            }
            View anchor = root.findViewById(ID_FAN_ANIM);
            if (anchor == null) {
                return;
            }
            ViewGroup parent = (ViewGroup) root;
            if (parent.findViewWithTag(TAG) != null) {
                return;
            }

            TextView tv = buildView(act);
            ViewGroup.LayoutParams lp = constraintLp(parent, anchor, act);
            if (lp != null) {
                parent.addView(tv, lp);
            } else if (anchor instanceof ViewGroup) {
                FrameLayout.LayoutParams f = new FrameLayout.LayoutParams(-2, -2);
                f.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                ((ViewGroup) anchor).addView(tv, f);
            } else {
                return;
            }
            bind(tv);
        } catch (Throwable t) {
            XposedBridge.log("[FanRpm] console: " + t);
        }
    }

    /**
     * ConstraintLayout 的 LayoutParams 会被 R8 混淆成 y.e 并改字段名，
     * 不能按类名判断，靠 topToBottom 字段探测是否成立。
     */
    private static ViewGroup.LayoutParams constraintLp(ViewGroup parent, View anchor, Context ctx) {
        try {
            ViewGroup.LayoutParams base = new ViewGroup.LayoutParams(-2, -2);
            Object o = XposedHelpers.callMethod(parent, "generateLayoutParams", base);
            if (!(o instanceof ViewGroup.LayoutParams)) {
                return null;
            }
            ViewGroup.LayoutParams lp = (ViewGroup.LayoutParams) o;
            int id = anchor.getId();
            if (!setInt(lp, "topToBottom", id)) {
                return null;
            }
            setInt(lp, "startToStart", id);
            setInt(lp, "endToEnd", id);
            setInt(lp, "topMargin", dp(ctx, 8));
            return lp;
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================================================== 设置页

    private void hookSettings(XC_LoadPackage.LoadPackageParam lp) {
        // 往 PreferenceScreen 对象树里插一个真实 Preference，
        // 由 vivo 自己的 PreferenceAdapter 渲染，卡片样式自动继承
        hookPreferenceInjection(lp);
    }

    // ==================================================== Preference 注入

    private static final String KEY_PREF = "fan_rpm_pref_readout";

    /**
     * 散热风扇页是 AndroidX Preference 页面，PreferenceScreen inflate 完成后
     * 会连续调用 addPreference。在这里捕获 PreferenceScreen 实例，
     * 延迟一拍再插我们的 Preference，保证页面已建好。
     */
    private void hookPreferenceInjection(final XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> groupCls = XposedHelpers.findClass(
                    "androidx.preference.PreferenceGroup", lp.classLoader);
            Class<?> prefCls = XposedHelpers.findClass(
                    "androidx.preference.Preference", lp.classLoader);
            XposedHelpers.findAndHookMethod(groupCls, "addPreference", prefCls,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            Object group = p.thisObject;
                            if (!isPreferenceScreen(group)) {
                                return;
                            }
                            final Object screen = group;
                            final ClassLoader cl = lp.classLoader;
                            Handler h = new Handler(Looper.getMainLooper());
                            h.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    injectRpmPreference(screen, cl);
                                }
                            }, 600L);
                        }
                    });
            XposedBridge.log("[FanRpm] preference hook ok");
        } catch (Throwable t) {
            XposedBridge.log("[FanRpm] preference hook fail: " + t);
        }
    }

    private static boolean isPreferenceScreen(Object o) {
        if (o == null) {
            return false;
        }
        Class<?> c = o.getClass();
        int guard = 0;
        while (c != null && guard++ < 12) {
            if ("androidx.preference.PreferenceScreen".equals(c.getName())) {
                return true;
            }
            c = c.getSuperclass();
        }
        return false;
    }


    /** 散热风扇页独有的首个条目，用来区分当前 PreferenceScreen 是不是目标页 */
    private static final String KEY_PAGE_ANCHOR = "cooling_fan_effect_adjust_illustration";

    /** 幂等插入，"实时转速" 一行 */
    private static void injectRpmPreference(Object screen, ClassLoader cl) {
        try {
            // 页面门禁：PreferenceGroup.addPreference 会对设置里所有页面触发，
            // 必须确认这是散热风扇页，否则蓝牙/WLAN 等页面也会被插进来
            Object pageAnchor = XposedHelpers.callMethod(screen, "findPreference", KEY_PAGE_ANCHOR);
            if (pageAnchor == null) {
                return;
            }

            Object exist = XposedHelpers.callMethod(screen, "findPreference", KEY_PREF);
            if (exist != null) {
                return;
            }

            Context ctx = (Context) XposedHelpers.callMethod(screen, "getContext");
            if (ctx == null) {
                return;
            }
            Class<?> pc = XposedHelpers.findClass("androidx.preference.Preference", cl);
            Object pref = pc.getConstructor(Context.class).newInstance(ctx);

            XposedHelpers.callMethod(pref, "setKey", KEY_PREF);
            XposedHelpers.callMethod(pref, "setTitle", "实时转速");
            XposedHelpers.callMethod(pref, "setSummary", "-- RPM");
            XposedHelpers.callMethod(pref, "setPersistent", false);
            XposedHelpers.callMethod(pref, "setSelectable", false);

            // 插到第一个卡片（内含散热风扇开关的那个 PreferenceCategory）最前面，
            // 卡片背景由 vivo 的 Adapter 渲染，天然带框
            Object card = findFirstCard(screen);
            if (card != null) {
                XposedHelpers.callMethod(pref, "setOrder", -1);
                XposedHelpers.callMethod(card, "addPreference", pref);
                XposedBridge.log("[FanRpm] preference injected into first card");
            } else {
                XposedHelpers.callMethod(pref, "setOrder", 999);
                XposedHelpers.callMethod(screen, "addPreference", pref);
                XposedBridge.log("[FanRpm] preference injected into screen");
            }
            startPreferenceUpdate(pref);
        } catch (Throwable t) {
            XposedBridge.log("[FanRpm] inject preference: " + t);
        }
    }

    /** 找第一个带子项的 PreferenceCategory（即装着散热风扇开关的那张卡片） */
    private static Object findFirstCard(Object screen) {
        try {
            int n = (Integer) XposedHelpers.callMethod(screen, "getPreferenceCount");
            for (int i = 0; i < n; i++) {
                Object p = XposedHelpers.callMethod(screen, "getPreference", i);
                if (p == null || !"PreferenceCategory".equals(p.getClass().getSimpleName())) {
                    continue;
                }
                Integer childs = (Integer) XposedHelpers.callMethod(p, "getPreferenceCount");
                if (childs != null && childs > 0) {
                    return p;
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("[FanRpm] findFirstCard: " + t);
        }
        return null;
    }


    private static void startPreferenceUpdate(final Object pref) {        final Handler h = new Handler(Looper.getMainLooper());
        h.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Context ctx = (Context) XposedHelpers.callMethod(pref, "getContext");
                    if (ctx != null) {
                        int rpm = readSettings(ctx);
                        if (rpm >= 0) {
                            XposedHelpers.callMethod(pref, "setSummary",
                                    rpm > 0 ? (rpm + " RPM") : "停止");
                        }
                    }
                } catch (Throwable ignored) {
                }
                h.postDelayed(this, POLL_MS);
            }
        });
    }


    // ==================================================== UI

    private static TextView buildView(Context ctx) {
        TextView tv = new TextView(ctx);
        tv.setTag(TAG);
        tv.setText("-- RPM");
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        tv.setTextColor(0xE6FFFFFF);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setIncludeFontPadding(false);
        tv.setPadding(dp(ctx, 7), dp(ctx, 2), dp(ctx, 7), dp(ctx, 2));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x4D000000);
        bg.setCornerRadius(dp(ctx, 7));
        tv.setBackground(bg);
        return tv;
    }

    private static void show(TextView tv, int rpm) {
        if (rpm > 0) {
            tv.setText(rpm + " RPM");
            tv.setTextColor(0xE6FFFFFF);
        } else {
            tv.setText("停止");
            tv.setTextColor(0x99FFFFFF);
        }
    }

    // ==================================================== 数据

    private static void bind(TextView tv) {
        startSettingsPolling(tv);
        tryRegisterSensor(tv);
    }

    /** 主路径：root 读 PEM，失败再退回 Settings.Global */
    private static void startSettingsPolling(final TextView tv) {
        final Handler h = new Handler(Looper.getMainLooper());
        h.post(new Runnable() {
            @Override
            public void run() {
                int rpm = readRpm();
                if (rpm >= 0) {
                    sSettingsActive = true;
                    show(tv, rpm);
                } else {
                    rpm = readSettings(tv.getContext());
                    if (rpm >= 0) {
                        sSettingsActive = true;
                        show(tv, rpm);
                    } else if (!sSettingsActive) {
                        tv.setText("等待数据");
                        tv.setTextColor(0x99FFFFFF);
                    }
                }
                h.postDelayed(this, POLL_MS);
            }
        });
    }

    // ==================================================== root 读取

    private static final String KEY_PEM = "/proc/pem/thml_fan_type";

    private static final String[] SU_PATHS = {
            "/system/bin/su", "/system/xbin/su", "/debug_ramdisk/su",
            "/data/adb/ksu/bin/su", "/data/adb/magisk/su", "/sbin/su",
    };

    private static boolean sLogged = false;

    private static int readRpm() {
        // 1. 直接读（platform_app 域有机会被放行）
        int v = readFile();
        if (v >= 0) {
            once(true, "direct", v);
            return v;
        }
        // 2. 走 su
        v = readSu();
        if (v >= 0) {
            once(true, "su", v);
            return v;
        }
        once(false, "none", -1);
        return -1;
    }

    private static void once(boolean ok, String how, int v) {
        if (sLogged) {
            return;
        }
        sLogged = true;
        String su;
        try {
            su = String.valueOf(new File("/system/bin/su").exists());
        } catch (Throwable t) {
            su = "err:" + t.getClass().getSimpleName();
        }
        try {
            XposedBridge.log("[FanRpm] read=" + how + " ok=" + ok + " value=" + v
                    + " su=" + su + " uid=" + android.os.Process.myUid());
        } catch (Throwable ignored) {
        }
    }

    private static int readFile() {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader(KEY_PEM));
            return parse(r.readLine());
        } catch (Throwable t) {
            return -1;
        } finally {
            if (r != null) {
                try {
                    r.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static int readSu() {
        for (String su : SU_PATHS) {
            try {
                if (!new File(su).exists()) {
                    continue;
                }
            } catch (Throwable ignored) {
                continue;
            }
            int v = exec(su);
            if (v >= 0) {
                return v;
            }
        }
        return -1;
    }

    private static int exec(String su) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{su, "-c", "cat " + KEY_PEM});
            BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line = out.readLine();
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                p.destroy();
                return -1;
            }
            return parse(line);
        } catch (Throwable t) {
            return -1;
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 解析 "c800385,19280" 取第二段 */
    private static int parse(String line) {
        if (line == null) {
            return -1;
        }
        int i = line.indexOf(',');
        if (i < 0 || i + 1 >= line.length()) {
            return -1;
        }
        String v = line.substring(i + 1).trim();
        if (v.isEmpty()) {
            return -1;
        }
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int readSettings(Context ctx) {
        try {
            return Settings.Global.getInt(ctx.getContentResolver(), KEY_RPM, -1);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 备路径：传感器。仅在 Settings.Global 没有值时才更新 UI */
    private static void tryRegisterSensor(final TextView tv) {
        try {
            SensorManager sm = (SensorManager) tv.getContext()
                    .getSystemService(Context.SENSOR_SERVICE);
            if (sm == null) {
                return;
            }
            Sensor target = null;
            List<Sensor> all = sm.getSensorList(Sensor.TYPE_ALL);
            if (all != null) {
                for (Sensor s : all) {
                    if (s.getType() == TYPE_FAN_SPEED) {
                        target = s;
                        break;
                    }
                }
            }
            if (target == null) {
                XposedBridge.log("[FanRpm] sensor absent");
                return;
            }

            SensorEventListener l = new SensorEventListener() {
                @Override
                public void onSensorChanged(final SensorEvent e) {
                    if (sSettingsActive || e == null || e.values == null || e.values.length < 1) {
                        return;
                    }
                    final int rpm = Math.round(e.values[0]);
                    tv.post(new Runnable() {
                        @Override
                        public void run() {
                            show(tv, rpm);
                        }
                    });
                }

                @Override
                public void onAccuracyChanged(Sensor s, int a) {
                }
            };
            boolean ok = sm.registerListener(l, target, 200000);
            XposedBridge.log("[FanRpm] sensor register=" + ok);
        } catch (Throwable t) {
            XposedBridge.log("[FanRpm] sensor: " + t);
        }
    }

    // ==================================================== 工具

    private static boolean setInt(Object obj, String field, int value) {
        try {
            obj.getClass().getField(field).setInt(obj, value);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int dp(Context ctx, float v) {
        return (int) (ctx.getResources().getDisplayMetrics().density * v + 0.5f);
    }
}
