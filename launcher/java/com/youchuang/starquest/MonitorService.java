package com.youchuang.starquest;

import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.os.PowerManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.provider.Settings;

import org.json.JSONObject;

import java.util.Calendar;
import java.util.List;

/**
 * 守护服务：即使儿童桌面不在前台，也持续：
 *  1. 通过 UsageStatsManager 识别前台应用并累计使用时长
 *  2. 拦截未放行的应用、执行每日总时长 / 单应用时长 / 禁用时段三类规则
 *  3. 触发限制时显示全屏休息覆盖层 + 把桌面拉回前台
 *
 * 没有「使用情况访问」权限时降级为「启动会话计时」（只能统计从本桌面启动的 App）。
 */
public class MonitorService extends Service {

    public static final String ACTION_LOCK = "com.youchuang.starquest.ACTION_LOCK";
    /** v2.9：最晚完成时间硬锁定状态变化，通知网页立刻刷新全屏遮罩 */
    public static final String ACTION_LATE = "com.youchuang.starquest.ACTION_LATE";
    private static final String CHANNEL = "kids_monitor";
    private static final long POLL_MS = 3000;
    private static final long BRING_INTERVAL = 8000;
    /** v2.8：总时长/单应用时限耗尽时拉回桌面的节流间隔，避免反复打断 */
    private static final long LIMIT_BRING_INTERVAL = 60000;

    private final Handler h = new Handler(Looper.getMainLooper());
    private Store store;
    private String lastFg = null;
    private long lastTick = 0;
    private long lastBring = 0;
    private long lastLimitBring = 0;
    private boolean wasLocked = false;
    private boolean wasLate = false;

    private final Runnable task = new Runnable() {
        @Override public void run() {
            try { tick(); } catch (Exception ignored) { }
            h.postDelayed(this, POLL_MS);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        store = Store.get(this);
        foregroundNotify(false);
        h.postDelayed(task, 1000);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (store == null) store = Store.get(this);
        return START_STICKY;
    }

    @Override public void onDestroy() {
        h.removeCallbacks(task);
        LockOverlay.hide();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    /* ---------------- 前台常驻通知 ---------------- */

    private Notification.Builder builder() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "儿童桌面守护",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("持续看护孩子的使用时间");
                nm.createNotificationChannel(ch);
            }
            return new Notification.Builder(this, CHANNEL);
        }
        return new Notification.Builder(this);
    }

    private void foregroundNotify(boolean locked) {
        try {
            Notification.Builder b = builder()
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(locked ? "休息时间到啦" : "星星儿童桌面守护中")
                    .setContentText(locked ? "点开桌面查看" : "正在帮家长看护使用时间")
                    .setOngoing(true);
            startForeground(1, b.build());
        } catch (Exception ignored) { }
    }

    /* ---------------- 主循环 ---------------- */

    private void tick() {
        long now = System.currentTimeMillis();
        /* v2.9.4：家长 PIN 临时解锁窗口（10/20/30/60 分 / 不限时）与「去系统设置授权」
           共用这条短路。硬锁定优先级最高，先取一次状态，绝不让临时解锁绕过它；
           放行期间不累计屏幕时间，家长额外给的时间不消耗孩子当日额度。 */
        boolean lateNow = store.lateBlockedNow();
        if (!lateNow && (store.parentUntil() > now || store.parentUnlockActive())) {
            // 家长正在管理 / 临时解锁 / 去系统设置授权，避免把自己拦在外面
            LockOverlay.hide();
            lastFg = null;
            lastTick = now;
            return;
        }
        // 首次引导未完成前不执行任何限制：否则家长夜里刚装好就被默认时段锁住，连设置都做不完
        if (!store.config().optBoolean("setupDone", false)) {
            LockOverlay.hide();
            wasLocked = false;
            lastFg = null;
            lastTick = now;
            return;
        }
        // 息屏/锁屏期间不计时、不误判前台应用
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && !pm.isInteractive()) {
            lastFg = null;
            lastTick = now;
            return;
        }

        boolean usageAccess = hasUsageAccess();
        // 内置闯关页与桌面同包：用 QuestActivity 的前台标志把它识别成独立「应用」来计时/限时
        String fg = store.isQuestActive() ? Store.QUEST_PKG : foregroundPackage(now, usageAccess);

        // 累计上一段前台应用的使用时长。
        // v2.9.4：任务进行中，本应用 / 闯关 / 当前任务关联的学习软件都不计入屏幕时间；
        // 孩子切去游戏、视频等其它应用仍然照常计时，避免「开始任务」变成免计时金牌。
        boolean taskExempt = store.isTaskRunning() && taskAllowed(lastFg);
        if (!taskExempt && lastFg != null && lastTick > 0) {
            if (Store.QUEST_PKG.equals(lastFg) && store.whitelisted(Store.QUEST_PKG)) {
                store.addUsage(Store.QUEST_PKG, now - lastTick);
            } else if (usageAccess && !lastFg.equals(getPackageName())
                    && !systemUiAllowed(lastFg) && store.whitelisted(lastFg)) {
                store.addUsage(lastFg, now - lastTick);
            }
        }
        lastFg = fg;
        lastTick = now;

        // 学习类应用时长 -> 星星 / 解锁额外屏幕时间
        store.updateRewards();

        /* v2.9：必做任务最晚完成时间 —— 优先级高于其它所有限制的硬锁定。
           ① 状态持久化在 SharedPreferences，杀进程 / 重启 / 跨天都能正确恢复；
           ② 本应用在前台时由网页全屏黑色半透明遮罩接管，悬浮窗让位；
           ③ 离开本应用（含系统桌面、最近任务）时悬浮窗盖住整个平板；
           ④ 家长验证窗口内悬浮窗暂时让位，超时自动回来，孩子点不掉遮罩。 */
        boolean late = store.lateBlockedNow();
        if (late) {
            /* v2.9.1：本应用在前台时只由网页 #lateShade 单层接管，悬浮窗让位，
               否则两层遮罩会叠出明显重影；一旦离开本应用（系统桌面 / 最近任务 /
               其它 App），悬浮窗立刻盖回来，也堵住「家长解禁 5 分钟窗口期」被
               切到别的应用绕过的漏洞。家长密码窗口只在本应用前台输 PIN 时生效。 */
            boolean appFront = store.isForeground()
                    && (!usageAccess || getPackageName().equals(fg)
                        || Store.QUEST_PKG.equals(fg));
            if (appFront) {
                LockOverlay.hide();
            } else if (Settings.canDrawOverlays(this)) {
                LockOverlay.showLate(this, store.lateStatus().optString("time", "20:30"));
            } else if (now - lastBring > BRING_INTERVAL) {
                lastBring = now;
                bringToFront();       // 没有悬浮窗权限时退回本应用，由网页遮罩接管
            }
            if (!wasLate) {
                wasLate = true;
                try { sendBroadcast(new Intent(ACTION_LATE).setPackage(getPackageName())); }
                catch (Exception ignored) { }
            }
            return;                    // 硬锁定期间不再执行其它限制逻辑
        }
        if (wasLate) {
            wasLate = false;
            LockOverlay.hide();
            try { sendBroadcast(new Intent(ACTION_LATE).setPackage(getPackageName())); }
            catch (Exception ignored) { }
        }

        // v2.6：只有「家长设置的禁用时段」才进入休息页 / 覆盖层；
        // 其它规则仍然拦截并把孩子带回桌面，但绝不显示「该休息啦」。
        String[] violation = violationOf(fg);
        boolean quietBreak = violation != null && "quiet".equals(violation[1]);
        if (quietBreak) {
            if (!store.isLocked() || !"quiet".equals(store.lockKind()))
                store.lock(violation[0], violation[1]);
        } else if (store.isLocked()) {
            store.unlock();     // 顺带清掉旧版本残留的 total / block / must / app 锁
        }

        boolean locked = store.isLocked();
        if (locked != wasLocked) {
            if (locked) {
                // 桌面正在前台时通知它立刻渲染休息页
                try {
                    sendBroadcast(new Intent(ACTION_LOCK).setPackage(getPackageName()));
                } catch (Exception ignored) { }
            }
            foregroundNotify(locked);
            wasLocked = locked;
        }

        if (locked) {
            if (store.isForeground() || getPackageName().equals(fg)) {
                LockOverlay.hide();               // 已经在桌面，由网页渲染休息页
            } else {
                LockOverlay.show(this, store.lockReason());
                if (now - lastBring > BRING_INTERVAL) {
                    lastBring = now;
                    bringToFront();
                    if (!Settings.canDrawOverlays(this)) fullScreenLockNotify();
                }
            }
        } else {
            // v2.6：白名单 / 必做任务 / 单应用时限等其它规则由启动时的 canOpen() 拦截，
            // 不主动拉回前台，避免打断正在计时的学习任务。
            LockOverlay.hide();
        }

        /* v2.8：每日总时长（以及单应用时限）耗尽后必须真的把孩子带回桌面，
           否则「每日时长设置」看起来毫无作用。三条硬约束：
           ① 只有家长开启的禁用时段才显示「该休息啦」，这里只回桌面内容；
           ② 正在闯关/任务页（quest_active）时绝不打断计时；
           ③ 60 秒节流，且只对第三方应用生效，不打断本应用与系统界面。 */
        boolean timeUp = violation != null
                && ("total".equals(violation[1]) || "app".equals(violation[1]));
        // v2.9.4：任务进行中且前台是本应用 / 任务学习软件时不打断；切去玩游戏照常拉回
        boolean taskQuiet = store.isTaskRunning() && taskAllowed(fg);
        if (timeUp && !locked && !store.isQuestActive() && !taskQuiet
                && fg != null && !fg.equals(getPackageName())
                && !Store.QUEST_PKG.equals(fg) && !systemUiAllowed(fg)
                && now - lastLimitBring > LIMIT_BRING_INTERVAL) {
            lastLimitBring = now;
            bringToFront(true);
        }
    }

    /** 返回 {提示语, 规则类型}，null 表示当前合规 */
    private String[] violationOf(String fg) {
        JSONObject t = store.today();
        if (store.quietNow()) return new String[]{"现在是休息时间，小星星也要睡觉啦", "quiet"};
        if (t.optLong("remainingMs", 0) <= 0) return new String[]{"今天的屏幕时间用完啦", "total"};
        if (fg == null || fg.equals(getPackageName()) || systemUiAllowed(fg)) return null;
        if (!store.whitelisted(fg)) return new String[]{"这个应用还没有被放行哦", "block"};
        // v2.2：从桌面以外入口启动的应用，同样要遵守「先完成必做关卡」
        if (store.appBlockedByQuest(fg))
            return new String[]{"先完成今天的必做关卡，就能打开应用啦 🚩", "must"};
        JSONObject per = t.optJSONObject("per");
        int lim = store.appLimitMinutes(fg);
        if (lim > 0 && per != null && per.optLong(fg, 0) >= lim * 60000L) {
            String name = Store.QUEST_PKG.equals(fg) ? "星星闯关" : appLabel(fg);
            return new String[]{"「" + name + "」今天玩够啦，换个星球吧", "app"};
        }
        return null;
    }

    /** 系统界面（通知栏、权限弹窗等）不算孩子在用 App */
    private boolean systemUiAllowed(String pkg) {
        return pkg == null
                || pkg.equals("com.android.systemui")
                || pkg.equals("com.android.permissioncontroller")
                || pkg.equals("com.google.android.permissioncontroller")
                || pkg.equals("com.android.packageinstaller")
                || pkg.equals("com.android.inputmethod.latin")
                || pkg.startsWith("com.android.inputmethod");
    }

    /** v2.9.4：任务进行中只豁免本应用与「当前任务关联的学习软件」的前台时间 */
    private boolean taskAllowed(String pkg) {
        if (pkg == null || systemUiAllowed(pkg)) return true;
        if (getPackageName().equals(pkg) || Store.QUEST_PKG.equals(pkg)) return true;
        String app = store.taskApp();
        return !app.isEmpty() && app.equals(pkg);
    }

    private String appLabel(String pkg) {
        try {
            return getPackageManager().getApplicationLabel(
                    getPackageManager().getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) { return "这个应用"; }
    }

    /* ---------------- 前台应用识别 ---------------- */

    private boolean hasUsageAccess() {
        try {
            AppOpsManager aom = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) return false;
            return aom.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(), getPackageName()) == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) { return false; }
    }

    private String foregroundPackage(long now, boolean usageAccess) {
        if (!usageAccess) {
            String pkg = store.sessionPkg();
            return pkg.isEmpty() ? getPackageName() : pkg;
        }
        try {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) return getPackageName();
            UsageEvents events = usm.queryEvents(now - 12000, now);
            String pkg = null;
            long ts = 0;
            UsageEvents.Event ev = new UsageEvents.Event();
            while (events != null && events.hasNextEvent()) {
                events.getNextEvent(ev);
                int type = ev.getEventType();
                // MOVE_TO_FOREGROUND(1)，Android 10+ 部分场景为 ACTIVITY_RESUMED(8)
                if ((type == UsageEvents.Event.MOVE_TO_FOREGROUND || type == 8)
                        && ev.getTimeStamp() >= ts) {
                    ts = ev.getTimeStamp();
                    pkg = ev.getPackageName();
                }
            }
            if (pkg != null) return pkg;

            // 长时间停留在同一 App 时不会有新的前台事件：改用「最近使用时间」判定
            Calendar c = Calendar.getInstance();
            c.set(Calendar.HOUR_OF_DAY, 0);
            c.set(Calendar.MINUTE, 0);
            c.set(Calendar.SECOND, 0);
            c.set(Calendar.MILLISECOND, 0);
            List<UsageStats> stats = usm.queryUsageStats(
                    UsageStatsManager.INTERVAL_DAILY, c.getTimeInMillis(), now);
            long last = 0;
            if (stats != null) {
                for (UsageStats u : stats) {
                    if (u.getLastTimeUsed() > last && u.getTotalTimeInForeground() > 0) {
                        last = u.getLastTimeUsed();
                        pkg = u.getPackageName();
                    }
                }
            }
            if (pkg != null && now - last < 60000) return pkg;   // 1 分钟内有过使用才算前台
            return lastFg != null ? lastFg : getPackageName();
        } catch (Exception e) { return lastFg != null ? lastFg : getPackageName(); }
    }

    /* ---------------- 把桌面带回前台 ---------------- */

    private void bringToFront() { bringToFront(false); }

    /** timeUp=true 只回桌面内容并刷新时长；false 为禁用时段的休息页 */
    private void bringToFront(boolean timeUp) {
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra(timeUp ? "timeUp" : "showLock", true);
            startActivity(i);
        } catch (Exception ignored) { }   // 被后台启动限制挡下时，覆盖层仍然生效
    }

    /** 没有悬浮窗权限时用全屏通知兜底（锁屏/息屏场景可直达桌面休息页） */
    private void fullScreenLockNotify() {
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            i.putExtra("showLock", true);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(this, 22, i, flags);
            Notification n = builder()
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle("休息时间到啦")
                    .setContentText("点这里回到儿童桌面")
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setFullScreenIntent(pi, true)
                    .setAutoCancel(true)
                    .build();
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(2, n);
        } catch (Exception ignored) { }
    }
}
