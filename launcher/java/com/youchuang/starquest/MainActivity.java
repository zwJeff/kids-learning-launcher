package com.youchuang.starquest;

import android.Manifest;
import android.app.Activity;
import android.app.AppOpsManager;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.app.admin.DevicePolicyManager;
import android.app.role.RoleManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.util.Base64;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 星星儿童桌面 · 主界面（HOME 桌面）
 * v2.1：主页直接使用《星星闯关》主 UI 框架（左栏 + HUD + 地图页），
 *       原桌面页作为「🪐 我的桌面」tab 内的 iframe 子页嵌入，不再双 Activity 互跳。
 *
 * 全屏 WebView 承载 UI；原生层负责：
 *  - 配置/用量持久化（Store）
 *  - 枚举已安装应用并输出图标给网页
 *  - 按白名单启动应用、启动会话计时
 *  - 门禁密码校验（密码哈希只在原生层）
 *  - 系统权限引导：默认桌面 / 使用情况 / 悬浮窗 / 通知 / 设备管理器
 *  - 内置星星闯关能力（QuestSupport：状态 / 童声 / 拍照 / WebDAV）与闯关数据汇总
 *
 * 合并版：桌面与星星闯关共用一个 APK / 一个包名 / 一套家长密码。
 * 闯关页童声由 QuestSupport 用 MediaPlayer 播放 assets/voice/*.m4a；
 * 其余音效由网页 WebAudio 合成，不引入任何外部音频文件。
 * 限制的实际执行在 MonitorService（前台服务常驻，即使桌面不在前台也能工作）。
 */
public class MainActivity extends Activity {

    private WebView web;
    private Store store;
    private QuestSupport quest;      // 闯关页原生能力（状态/童声/拍照/WebDAV）
    private boolean pageReady = false;
    /** 页面加载完成前的 JS 调用要排队，不能只留最后一条（否则门禁请求会被 refresh 冲掉） */
    private final ArrayList<String> pendingJs = new ArrayList<String>();
    private boolean receiverOn = false;

    /* v2.6：任务进行中保持常亮；静置 30 秒只降低本窗口亮度，绝不改系统全局亮度 */
    private boolean focusMode = false, dimmed = false;
    private static final long DIM_DELAY_MS = 30000L;
    private static final float DIM_BRIGHTNESS = 0.30f;
    private final Handler focusHandler = new Handler(Looper.getMainLooper());
    private final Runnable dimTask = new Runnable() {
        @Override public void run() { if (focusMode) applyDim(true); }
    };

    /** 守护服务判定触发限制后通知桌面立即弹出休息页 */
    private final BroadcastReceiver lockReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (i == null) return;
            // v2.9：最晚完成时间的硬锁定状态变化，通知网页立刻刷新全屏遮罩
            if (MonitorService.ACTION_LATE.equals(i.getAction())) {
                js("window.__lateRefresh && window.__lateRefresh()");
                return;
            }
            if (!MonitorService.ACTION_LOCK.equals(i.getAction())) return;
            js("window.__refresh && window.__refresh()");
            js("window.__lock && window.__lock(" + JSONObject.quote(store.lockReason()) + ")");
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        hideSystemBars();
        store = Store.get(this);

        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(false);
        // v2.1：桌面页以 file:// iframe 嵌入主框架，需要允许父子 frame 互访，
        // 否则 iframe 内拿不到注入的 AppBridge，也会退化成演示数据。
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.setBackgroundColor(0xFF8ED2FF);
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) {
                pageReady = true;
                for (String s : pendingJs) v.evaluateJavascript(s, null);
                pendingJs.clear();
                js("window.__refresh && window.__refresh()");
                js("window.__syncQuest && window.__syncQuest()");
                js("window.__lateRefresh && window.__lateRefresh()");
                if (store.isLocked() && "quiet".equals(store.lockKind()))
                    js("window.__lock && window.__lock(" + JSONObject.quote(store.lockReason()) + ")");
            }
            /** 照片文件不在 APK 里也不塞进状态 JSON：JS 用 sq.local 域名直接读私有目录 */
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (u != null && "sq.local".equals(u.getHost()) && u.getPath() != null
                        && u.getPath().startsWith("/photo/")) {
                    File f = new File(new File(getFilesDir(), "photos"), u.getLastPathSegment());
                    if (f.isFile()) {
                        try { return new WebResourceResponse("image/jpeg", "UTF-8", new FileInputStream(f)); }
                        catch (Exception ignored) { }
                    }
                }
                return super.shouldInterceptRequest(view, req);
            }
        });
        web.setWebChromeClient(new WebChromeClient());
        // v2.8：桌面图标支持长按拖动排序，长按事件必须交给网页处理；
        // 旧的 OnLongClickListener 会把长按整个吃掉，这里只保留「不可长按选中」。
        web.setLongClickable(false);
        // 双桥：AppBridge = 桌面管控（iframe 内的 index.html 使用）
        //       QuestBridge = 闯关能力（主框架 starquest.html 使用）
        quest = new QuestSupport(this, web, store);
        web.addJavascriptInterface(new Bridge(), "AppBridge");
        web.addJavascriptInterface(quest.bridge(), "QuestBridge");
        web.loadUrl("file:///android_asset/starquest.html");
        handleAction(getIntent());
    }

    @Override protected void onStart() {
        super.onStart();
        if (!receiverOn) {
            IntentFilter f = new IntentFilter(MonitorService.ACTION_LOCK);
            f.addAction(MonitorService.ACTION_LATE);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(lockReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(lockReceiver, f);
            receiverOn = true;
        }
        startMonitor();
    }

    @Override protected void onStop() {
        store.setForeground(false);
        if (receiverOn) {
            try { unregisterReceiver(lockReceiver); } catch (Exception ignored) { }
            receiverOn = false;
        }
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        store.setForeground(true);
        hideSystemBars();
        if (focusMode) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            scheduleDim();
        }
        // 从被启动的应用返回：没有「使用情况访问」权限时，用启动会话的时长兜底计时。
        // v2.9.4：会话里属于「任务进行中」的整段时间要扣掉，做任务不占屏幕时间。
        String pkg = store.sessionPkg();
        long since = store.sessionSince();
        if (!pkg.isEmpty() && since > 0 && !hasUsageAccess()) {
            long until = System.currentTimeMillis();
            long dur = (until - since) - store.taskMsInWindow(since, until);
            if (dur > 0) store.addUsageUncapped(pkg, dur);
        }
        store.clearSession();
        // v2.9.1：回到本应用前台时撤掉系统悬浮窗，由网页 #lateShade 单层接管
        // （避免两层遮罩重影）；离开本应用由 MonitorService 立刻把悬浮窗加回来，
        // 所以按 Home / 最近任务 / 切到设置都不会露出可操作的界面。
        LockOverlay.hide();
        js("window.__refresh && window.__refresh()");
        js("window.__syncQuest && window.__syncQuest()");
        js("window.__lateRefresh && window.__lateRefresh()");
        if (store.isLocked() && "quiet".equals(store.lockKind()))
            js("window.__lock && window.__lock(" + JSONObject.quote(store.lockReason()) + ")");
    }

    @Override protected void onPause() {
        super.onPause();
        // 退到后台时还原亮度，避免把亮度带进别的应用
        if (focusMode) { focusHandler.removeCallbacks(dimTask); applyDim(false); }
    }

    @Override protected void onDestroy() {
        focusHandler.removeCallbacks(dimTask);
        if (quest != null) quest.onDestroy();
        super.onDestroy();
    }

    /** 任意触摸都算「有操作」：立刻恢复亮度并重新计时静置 */
    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (focusMode) {
            if (dimmed) applyDim(false);
            scheduleDim();
        }
        return super.dispatchTouchEvent(ev);
    }

    /** 相机结果由 QuestSupport 处理（拍照在主框架页面里发起） */
    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (quest != null) quest.onActivityResult(req, res, data);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAction(intent);
    }

    private void handleAction(Intent i) {
        if (i == null) return;
        if (i.getBooleanExtra("showLateGate", false)) {
            // v2.9：悬浮窗「家长解禁」→ 把本应用带回前台并展开遮罩内的密码输入，
            // 遮罩始终不消失，孩子点多少下也绕不过去。
            js("window.__showLateGate && window.__showLateGate()");
        } else if (i.getBooleanExtra("showGate", false)) js("window.__showGate && window.__showGate()");
        else if (i.getBooleanExtra("timeUp", false)) {
            // v2.8：总时长/单应用时限耗尽只是回到桌面内容，绝不弹「该休息啦」，
            // 也不切页打断正在计时的任务（守护服务已按 quest_active 做过保护）。
            js("window.__timeUp && window.__timeUp()");
            toastMsg("今天的屏幕时间用完啦，先玩会儿桌面吧");
        } else if (i.getBooleanExtra("showLock", false) && store.isLocked()
                && "quiet".equals(store.lockKind()))
            js("window.__lock && window.__lock(" + JSONObject.quote(store.lockReason()) + ")");
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    /** 主框架 handleBack() 决定翻页；返回 false 时也不退出（这是 HOME 桌面） */
    @Override public void onBackPressed() {
        web.evaluateJavascript(
            "(function(){try{return !!(window.handleBack&&handleBack());}catch(e){return false;}})()",
            new ValueCallback<String>() {
                @Override public void onReceiveValue(String value) {
                    // 不做任何事：无论返回值如何都不允许退出桌面
                }
            });
    }

    private void hideSystemBars() {
        // v2.6：默认桌面不常亮（系统正常息屏），只有任务进行中由 setFocusMode 临时保持常亮
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
              | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
              | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
              | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
              | View.SYSTEM_UI_FLAG_FULLSCREEN
              | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    /* ---------------- v2.6 任务专注模式：常亮 + 静置降亮度 ---------------- */

    private void applyDim(boolean dim) {
        if (dimmed == dim) return;   // 幂等：避免反复 setAttributes 造成闪屏 / 页面重绘
        try {
            Window w = getWindow();
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.screenBrightness = dim ? DIM_BRIGHTNESS
                    : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            w.setAttributes(lp);
            dimmed = dim;
        } catch (Exception ignored) { }
    }

    private void scheduleDim() {
        focusHandler.removeCallbacks(dimTask);
        focusHandler.postDelayed(dimTask, DIM_DELAY_MS);
    }

    /** 由网页在进入 / 离开任务页时调用；@JavascriptInterface 在 JavaBridge 线程，需回主线程 */
    public void applyFocusMode(final boolean on) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                focusMode = on;
                if (on) {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    applyDim(false);
                    scheduleDim();
                } else {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    focusHandler.removeCallbacks(dimTask);
                    applyDim(false);
                }
            }
        });
    }

    private void js(final String script) {
        if (!pageReady) { pendingJs.add(script); return; }
        // @JavascriptInterface 运行在 JavaBridge 线程，evaluateJavascript 必须回主线程，
        // 否则桌面 iframe 里的 B.openQuest() 会静默失败（v2.1 真机验证发现）。
        runOnUiThread(new Runnable() { @Override public void run() {
            try { web.evaluateJavascript(script, null); } catch (Exception ignored) { }
        }});
    }

    /* ---------------- 权限与系统能力 ---------------- */

    private void startMonitor() {
        try {
            Intent i = new Intent(this, MonitorService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Exception ignored) { }
    }

    public boolean hasUsageAccess() {
        try {
            AppOpsManager aom = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) return false;
            int mode = aom.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(), getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) { return false; }
    }

    public boolean isDefaultHome() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            return ri != null && ri.activityInfo != null
                    && getPackageName().equals(ri.activityInfo.packageName);
        } catch (Exception e) { return false; }
    }

    public boolean isAdminActive() {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
            return dpm != null && dpm.isAdminActive(new ComponentName(this, AdminReceiver.class));
        } catch (Exception e) { return false; }
    }

    /* ---------------- JS Bridge ---------------- */

    private class Bridge {

        @JavascriptInterface public String config() { return store.configJson(); }

        @JavascriptInterface public void saveConfig(String json) { store.saveConfig(json); }

        /** v2.8：只合并写入传入字段，避免主框架与桌面 iframe 互相覆盖配置 */
        @JavascriptInterface public void mergeConfig(String partial) { store.mergeConfig(partial); }

        /** v2.8：桌面长按拖动排序，顺序单独存一个字段 */
        @JavascriptInterface public void setAppOrder(String json) { store.setAppOrder(json); }

        /** v2.6：任务进行中不黑屏，静置时只降低亮度 */
        @JavascriptInterface public void setFocusMode(boolean on) { applyFocusMode(on); }

        /** v2.9.4：任务进行中（已点「开始任务」）→ 守护服务不把这段时间计入屏幕时间 */
        @JavascriptInterface public void setTaskRunning(boolean on) { store.setTaskRunning(on); }
        @JavascriptInterface public void setTaskApp(String pkg) { store.setTaskApp(pkg); }

        /** v2.9.4：家长 PIN 解锁时长状态与手动恢复管控 */
        @JavascriptInterface public String parentUnlockStatus() { return store.parentUnlockStatus().toString(); }
        @JavascriptInterface public void grantParentUnlock(int minutes) { store.grantParentUnlock(minutes); }
        @JavascriptInterface public void endParentUnlock() {
            store.endParentUnlock();
            js("window.__refresh && window.__refresh()");
            toastMsg("✓ 已恢复管控");
        }

        /** 系统能力状态，首次引导页据此勾选完成度 */
        @JavascriptInterface public String status() {
            try {
                return new JSONObject()
                        .put("hasPin", store.hasPin())
                        .put("defaultHome", isDefaultHome())
                        .put("usage", hasUsageAccess())
                        .put("overlay", Settings.canDrawOverlays(MainActivity.this))
                        .put("admin", isAdminActive())
                        .put("locked", store.isLocked())
                        .toString();
            } catch (Exception e) { return "{}"; }
        }

        /** 已安装且有启动入口的应用；图标转成 96px PNG dataURL 直接给 <img> 用 */
        @JavascriptInterface public String installedApps() {
            JSONArray arr = new JSONArray();
            try {
                PackageManager pm = getPackageManager();
                List<PackageInfo> list = pm.getInstalledPackages(0);
                for (PackageInfo pi : list) {
                    if (pi == null || pi.applicationInfo == null) continue;
                    String pkg = pi.applicationInfo.packageName;
                    if (getPackageName().equals(pkg)) continue;
                    Intent launch = pm.getLaunchIntentForPackage(pkg);
                    if (launch == null) continue;
                    JSONObject o = new JSONObject();
                    o.put("pkg", pkg);
                    o.put("name", pi.applicationInfo.loadLabel(pm).toString());
                    o.put("icon", iconData(pi.applicationInfo.loadIcon(pm)));
                    o.put("system", (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
                    arr.put(o);
                }
            } catch (Exception ignored) { }
            return arr.toString();
        }

        /** 按白名单启动应用；被限制时直接进休息页 */
        @JavascriptInterface public void launch(String pkg) {
            if (Store.QUEST_PKG.equals(pkg)) { openQuest(); return; }
            try {
                if (!canOpen(pkg)) return;
                Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
                if (i == null) { toastMsg("找不到这个应用"); return; }
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                store.startSession(pkg);
                store.setQuestActive(false);   // v2.8：外部应用在前台时按真实包名计时/限时
                startActivity(i);
            } catch (Exception e) { toastMsg("打不开这个应用"); }
        }

        /** v2.9：任务卡片里的软件入口与桌面图标走完全相同的 canOpen 规则
         *  （PIN / 白名单 / 禁用时段 / 每日总时长 / 单应用时限 / 超时硬锁定）。
         *  唯一例外：当前这一关是「必做任务」时豁免「必做门禁」这一条，
         *  否则孩子还没做完必做任务就打不开做任务要用的软件，会形成死锁。
         *  非必做任务的关联应用没有任何豁免。 */
        @JavascriptInterface public void launchTaskApp(final String pkg, final boolean mustCurrent) {
            try {
                if (pkg == null || pkg.length() == 0) { toastMsg("还没有关联学习应用"); return; }
                if (!canOpen(pkg, mustCurrent)) return;
                Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
                if (i == null) { toastMsg("还没有安装这个学习应用哦"); return; }
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                store.startSession(pkg);
                store.setQuestActive(false);   // v2.8：学习应用的使用时长要算到它自己头上
                startActivity(i);
            } catch (Exception e) { toastMsg("打不开这个学习应用"); }
        }

        /** v2.1：星星闯关就是主页框架，点金色星球只切回地图 tab，不再启动 Activity */
        @JavascriptInterface public void openQuest() {
            try {
                if (!canOpen(Store.QUEST_PKG)) return;
                js("window.__goMap && window.__goMap()");
            } catch (Exception e) { toastMsg("打不开星星闯关"); }
        }

        /** 家长中心「星星闯关」页：闯关状态 + 学习奖励统计 */
        @JavascriptInterface public String questSummary() {
            try {
                JSONObject o = store.rewardStats();
                String raw = getSharedPreferences("starquest", MODE_PRIVATE).getString("state", "");
                if (!raw.isEmpty()) {
                    JSONObject s = new JSONObject(raw);
                    o.put("stars", s.optInt("stars", 0));
                    o.put("pending", s.optInt("pending", 0));
                    o.put("streak", s.optInt("streak", 0));
                    o.put("kidName", s.optString("kidName", "宝贝"));
                    JSONArray tasks = s.optJSONArray("tasks");
                    int done = 0;
                    if (tasks != null) for (int i = 0; i < tasks.length(); i++)
                        if (tasks.optJSONObject(i) != null
                                && tasks.optJSONObject(i).optBoolean("done", false)) done++;
                    o.put("done", done);
                    o.put("taskTotal", tasks == null ? 0 : tasks.length());
                }
                return o.toString();
            } catch (Exception e) { return store.rewardStats().toString(); }
        }

        /** 家长临时退回系统桌面：放行 15 分钟，避免守护服务把系统桌面拦下 */
        @JavascriptInterface public void exitToSystem() {
            store.grantParentSession(15);
            try {
                PackageManager pm = getPackageManager();
                Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
                List<ResolveInfo> rs = pm.queryIntentActivities(home, 0);
                for (ResolveInfo ri : rs) {
                    if (ri.activityInfo == null || getPackageName().equals(ri.activityInfo.packageName)) continue;
                    Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
                    i.setPackage(ri.activityInfo.packageName);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                    toastMsg("已临时放行 15 分钟，可从系统设置改回默认桌面");
                    return;
                }
                startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_HOME_SETTINGS)); } catch (Exception ignored) { }
            }
        }

        /** v2.2：必做任务门禁状态（孩子端星球角标、家长端应用管理共用） */
        @JavascriptInterface public String questGate() { return store.questGate().toString(); }

        @JavascriptInterface public String usageToday() { return store.today().toString(); }

        @JavascriptInterface public String history() { return store.history(7).toString(); }

        @JavascriptInterface public boolean isLocked() { return store.isLocked(); }
        @JavascriptInterface public String lockReason() { return store.lockReason(); }

        /** 家长在门禁验证通过后解除锁定，并按所选时长临时放行（10/20/30/60 分 / 不限时）。
         *  v2.9：硬锁定只能由 unblockLate 解除，这里不放行。 */
        @JavascriptInterface public void unlock(int minutes) {
            if (store.lateBlockedNow()) return;
            store.unlock();
            store.grantParentUnlock(minutes);
            LockOverlay.hide();
            js("window.__refresh && window.__refresh()");
            toastMsg(minutes > 0 ? "✓ 已解锁 " + minutes + " 分钟，到时自动恢复管控"
                                 : "✓ 已解锁，今天 24:00 自动恢复管控");
        }

        /* ---- v2.9：必做任务最晚完成时间 ---- */
        @JavascriptInterface public String lateStatus() { return store.lateStatus().toString(); }

        /** 密码由网页遮罩收集并先用 checkPin 校验；minutes=0 表示「不限时」（当天有效） */
        @JavascriptInterface public void unblockLate(int minutes) {
            store.unblockLate(minutes);
            LockOverlay.hide();
            js("window.__lateRefresh && window.__lateRefresh()");
            js("window.__refresh && window.__refresh()");
            toastMsg(minutes > 0 ? "✓ 临时解禁 " + minutes + " 分钟，到点未完成会再次锁定"
                                 : "✓ 今日锁定已解除");
        }

        @JavascriptInterface public void lockNow(String reason, String kind) {
            store.lock(reason, kind);
            showLockPage();
        }

        @JavascriptInterface public boolean hasPin() { return store.hasPin(); }
        @JavascriptInterface public void setPin(String pin) { store.setPin(pin); }
        @JavascriptInterface public boolean checkPin(String pin) { return store.checkPin(pin); }

        @JavascriptInterface public void grantParentSession(int minutes) { store.grantParentSession(minutes); }
        @JavascriptInterface public void endParentSession() { store.endParentSession(); }

        /* ---- 权限引导 ---- */
        @JavascriptInterface public void setDefaultHome() {
            store.grantParentSession(10);
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    RoleManager rm = (RoleManager) getSystemService(Context.ROLE_SERVICE);
                    if (rm != null && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                        startActivity(rm.createRequestRoleIntent(RoleManager.ROLE_HOME));
                        return;
                    }
                }
                startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (Exception ignored) { }
            }
        }

        @JavascriptInterface public void openUsageSettings() {
            store.grantParentSession(10);
            try { startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)); }
            catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())));
                } catch (Exception ignored) { }
            }
        }

        @JavascriptInterface public void openOverlaySettings() {
            store.grantParentSession(10);
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) { }
        }

        @JavascriptInterface public void requestAdmin() {
            store.grantParentSession(10);
            try {
                ComponentName cn = new ComponentName(MainActivity.this, AdminReceiver.class);
                Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, cn);
                i.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                        "开启后可防止孩子直接卸载儿童桌面");
                startActivity(i);
            } catch (Exception ignored) { }
        }

        @JavascriptInterface public void requestNotifications() {
            runOnUiThread(new Runnable() { @Override public void run() {
                if (Build.VERSION.SDK_INT >= 33
                        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7001);
                }
            }});
        }

        /* ---- 反馈 ---- */
        @JavascriptInterface public void vibrate() {
            try {
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v == null || !v.hasVibrator()) return;
                if (Build.VERSION.SDK_INT >= 26)
                    v.vibrate(VibrationEffect.createOneShot(28, VibrationEffect.DEFAULT_AMPLITUDE));
                else v.vibrate(28);
            } catch (Exception ignored) { }
        }

        @JavascriptInterface public void toast(String msg) { toastMsg(msg); }
    }

    private void showLockPage() {
        js("window.__lock && window.__lock(" + JSONObject.quote(store.lockReason()) + ")");
    }

    private void toastMsg(final String msg) {
        runOnUiThread(new Runnable() { @Override public void run() {
            Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
        }});
    }

    private String appLabel(String pkg) {
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
            return getPackageManager().getApplicationLabel(ai).toString();
        } catch (Exception e) { return "这个应用"; }
    }

    private String iconData(Drawable d) {
        if (d == null) return "";
        try {
            int size = 96;
            Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            d.setBounds(0, 0, size, size);
            d.draw(c);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.PNG, 100, bo);
            b.recycle();
            return "data:image/png;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) { return ""; }
    }

    private void lockNowInner(String reason, String kind) {
        store.lock(reason, kind);
        showLockPage();
    }

    /** 启动前统一检查：硬锁定 / 设置完成 / 未锁定 / 白名单 / 必做门禁 /
     *  禁用时段 / 每日总时长 / 单应用时限。桌面图标与任务卡片共用这一条链路。 */
    private boolean canOpen(String pkg) { return canOpen(pkg, false); }

    /** waiveQuestGate 只豁免「必做任务门禁」，其它规则一条不少 */
    private boolean canOpen(String pkg, boolean waiveQuestGate) {
        try {
            if (store.lateBlockedNow()) { toastMsg("未按时完成必做任务，平板已暂停使用"); return false; }
            if (!store.hasPin()) { toastMsg("请先完成家长设置"); return false; }
            // v2.9.4：家长 PIN 临时解锁窗口内跳过时间类限制与必做门禁，
            // 白名单（家长没放行过的应用）与硬锁定仍然生效。
            boolean tempUnlock = store.parentUnlockActive();
            // v2.6：只有禁用时段（quiet）才显示休息页；其它旧锁一律清掉后继续判断
            if (store.isLocked()) {
                if (!tempUnlock && "quiet".equals(store.lockKind())) { showLockPage(); return false; }
                store.unlock();
            }
            if (!store.whitelisted(pkg)) { toastMsg("这个应用还没有被放行哦"); return false; }
            // v2.2：必做关卡没完成前，默认不放行任何应用（豁免名单与内置闯关除外）
            // v2.9：仅「当前必做任务本身」豁免，避免打不开做任务要用的学习软件
            if (!tempUnlock && !waiveQuestGate && store.appBlockedByQuest(pkg)) {
                toastMsg("先完成今天的必做关卡，就能打开应用啦 🚩");
                js("window.__goToday && window.__goToday()");
                return false;
            }
            if (!tempUnlock && store.quietNow()) { lockNowInner("现在是休息时间，小星星也要睡觉啦", "quiet"); return false; }
            if (!tempUnlock) {
                JSONObject t = store.today();
                // v2.6：总时长 / 单应用时限只做提示与拦截，不再弹「该休息啦」
                if (t.optLong("remainingMs", 0) <= 0) { toastMsg("今天的屏幕时间用完啦，先玩会儿桌面吧"); return false; }
                JSONObject per = t.optJSONObject("per");
                int lim = store.appLimitMinutes(pkg);
                if (lim > 0 && per != null && per.optLong(pkg, 0) >= lim * 60000L) {
                    String name = Store.QUEST_PKG.equals(pkg) ? "星星闯关" : appLabel(pkg);
                    toastMsg("「" + name + "」今天玩够啦，换个星球吧");
                    return false;
                }
            }
            return true;
        } catch (Exception e) { return false; }
    }
}
