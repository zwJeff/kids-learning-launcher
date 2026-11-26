package com.youchuang.starquest;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 全屏休息覆盖层：当孩子正在使用某个 App 时触发限制，
 * 悬浮窗直接盖住它（比「把桌面拉回前台」更可靠，不受后台启动 Activity 限制影响）。
 * 样式与网页休息页保持一致：深蓝星空 + 打瞌睡的月亮 + 温和文案。
 */
public class LockOverlay {

    private static View root = null;
    private static WindowManager wm = null;
    private static TextView reasonView = null;
    private static boolean lateShown = false;

    public static synchronized boolean isShown() { return root != null; }
    public static synchronized boolean isLateShown() { return lateShown; }

    public static synchronized void show(Context ctx, String reason) {
        if (!Settings.canDrawOverlays(ctx)) return;
        if (root != null) {
            if (reasonView != null) reasonView.setText(reason);
            return;
        }
        try {
            wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return;

            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);
            box.setPadding(40, 40, 40, 40);
            GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0xFF2B3A75, 0xFF51489E, 0xFF7E6BC4});
            box.setBackground(bg);
            box.setClickable(true);
            box.setFocusable(true);
            box.setOnKeyListener(new View.OnKeyListener() {
                @Override public boolean onKey(View v, int code, KeyEvent e) {
                    return code == KeyEvent.KEYCODE_BACK;   // 吞掉返回键
                }
            });

            TextView moon = new TextView(ctx);
            moon.setText("🌙");
            moon.setTextSize(88);
            moon.setGravity(Gravity.CENTER);
            box.addView(moon);

            TextView title = new TextView(ctx);
            title.setText("该休息啦");
            title.setTextColor(Color.WHITE);
            title.setTextSize(34);
            title.setGravity(Gravity.CENTER);
            title.setShadowLayer(3, 0, 3, 0x44000000);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tp.topMargin = 12;
            box.addView(title, tp);

            reasonView = new TextView(ctx);
            reasonView.setText(reason == null || reason.isEmpty() ? "今天的屏幕时间用完啦" : reason);
            reasonView.setTextColor(0xDDFFFFFF);
            reasonView.setTextSize(17);
            reasonView.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rp.topMargin = 14;
            box.addView(reasonView, rp);

            TextView hint = new TextView(ctx);
            hint.setText("去望望窗外、动动身体，明天再来冒险吧 🌟");
            hint.setTextColor(0xAAFFFFFF);
            hint.setTextSize(14);
            hint.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            hp.topMargin = 8;
            box.addView(hint, hp);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams rowp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rowp.topMargin = 36;

            Button gate = makeButton(ctx, "家长解锁 🔑", 0xFFFFD24C, 0xFFD79B12);
            gate.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    openLauncher(ctx, true);
                }
            });
            row.addView(gate);

            Button home = makeButton(ctx, "回到桌面 👋", 0x33FFFFFF, 0x22000000);
            LinearLayout.LayoutParams hp2 = (LinearLayout.LayoutParams) home.getLayoutParams();
            if (hp2 == null) hp2 = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            hp2.leftMargin = 20;
            home.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    openLauncher(ctx, false);
                }
            });
            row.addView(home, hp2);
            box.addView(row, rowp);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                          | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                          | WindowManager.LayoutParams.FLAG_FULLSCREEN
                          | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                          | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.CENTER;
            wm.addView(box, lp);
            root = box;
        } catch (Exception ignored) { root = null; }
    }

    /** v2.9：未按时完成必做任务 —— 黑色半透明硬锁定悬浮窗。
     *  整个平板被盖住且吞掉返回键，没有「回到桌面」入口，只有「家长解禁」；
     *  解禁按钮只把本应用带回前台展开密码输入，遮罩本身始终不消失。
     *  画面只用时钟 / 闪电 / 蘑菇等卡通警示符号，不描绘任何儿童受罚场景。 */
    public static synchronized void showLate(Context ctx, String deadline) {
        if (!Settings.canDrawOverlays(ctx)) return;
        if (root != null && lateShown) {
            if (reasonView != null) setLateReason(deadline);
            return;
        }
        hide();
        try {
            wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return;

            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);
            box.setPadding(56, 56, 56, 56);
            box.setBackgroundColor(0xE6090612);      // 黑色半透明，底下内容仍隐约可见
            box.setClickable(true);                   // 彻底吃掉点击，不允许穿透
            box.setFocusable(true);
            box.setOnKeyListener(new View.OnKeyListener() {
                @Override public boolean onKey(View v, int code, KeyEvent e) {
                    return code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_APP_SWITCH;
                }
            });

            TextView art = new TextView(ctx);
            art.setText("⏰  ⚡  🍄");
            art.setTextSize(64);
            art.setGravity(Gravity.CENTER);
            box.addView(art);

            TextView title = new TextView(ctx);
            title.setText("未按时完成必做任务");
            title.setTextColor(0xFFFFD34E);
            title.setTextSize(38);
            title.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tp.topMargin = 18;
            box.addView(title, tp);

            TextView sub = new TextView(ctx);
            sub.setText("后果很严重！");
            sub.setTextColor(0xFFFFFFFF);
            sub.setTextSize(30);
            sub.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            sp.topMargin = 6;
            box.addView(sub, sp);

            reasonView = new TextView(ctx);
            setLateReason(deadline);
            reasonView.setTextColor(0xCCFFFFFF);
            reasonView.setTextSize(18);
            reasonView.setGravity(Gravity.CENTER);
            reasonView.setLineSpacing(8, 1);
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rp.topMargin = 26;
            box.addView(reasonView, rp);

            Button gate = makeButton(ctx, "🔑 家长解禁", 0xFFFFC93C, 0xFFD79B12);
            gate.setTextColor(0xFF3A2400);
            gate.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try { Store.get(ctx).openLateGate(5); } catch (Exception ignored) { }
                    hide();
                    try {
                        Intent i = new Intent(ctx, MainActivity.class);
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        i.putExtra("showLateGate", true);
                        ctx.startActivity(i);
                    } catch (Exception ignored) { }
                }
            });
            LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            gp.topMargin = 44;
            box.addView(gate, gp);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                          | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                          | WindowManager.LayoutParams.FLAG_FULLSCREEN
                          | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                          | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.CENTER;
            wm.addView(box, lp);
            root = box;
            lateShown = true;
        } catch (Exception ignored) { root = null; lateShown = false; }
    }

    private static void setLateReason(String deadline) {
        reasonView.setText("今天 " + (deadline == null || deadline.isEmpty() ? "20:30" : deadline)
                + " 前没有做完必做任务，平板已暂停使用\n"
                + "请家长输入密码解禁，或等到 24:00 自动恢复");
    }

    private static Button makeButton(Context ctx, String text, int fill, int stroke) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setTextSize(18);
        b.setTextColor(0xFFFFFFFF);
        b.setAllCaps(false);
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(60);
        g.setStroke(3, 0xFF3A3A45);
        b.setBackground(g);
        b.setPadding(34, 12, 34, 12);
        return b;
    }

    private static void openLauncher(Context ctx, boolean gate) {
        try {
            Intent i = new Intent(ctx, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra(gate ? "showGate" : "showLock", true);
            ctx.startActivity(i);
        } catch (Exception ignored) { }
    }

    public static synchronized void hide() {
        if (root != null && wm != null) {
            try { wm.removeViewImmediate(root); } catch (Exception ignored) { }
        }
        root = null;
        reasonView = null;
        lateShown = false;
    }
}
