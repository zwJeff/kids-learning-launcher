package com.youchuang.starquest;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

/**
 * 全部管控状态：家长配置、每日用量、锁定状态、门禁密码、启动会话、闯关联动。
 * 纯 SharedPreferences + JSON，无需 Room/Gradle 依赖。
 * 配置里不含密码明文或哈希，密码单独以「随机盐 + SHA-256」保存。
 *
 * 合并版：包名统一为 com.youchuang.starquest，首次启动会从 assets/migrate.json
 * 导入旧版 com.youchuang.kidslauncher 的配置与密码（一次性，不覆盖已有数据）。
 */
public class Store {

    /** 内置星星闯关的虚拟包名：用于按天计时、单应用时限与家长中心展示 */
    public static final String QUEST_PKG = "com.youchuang.starquest.quest";

    private static final String PREF = "kidslauncher";
    private static Store INSTANCE;
    private final Context app;
    private final SharedPreferences p;
    private final SimpleDateFormat dayFmt = new SimpleDateFormat("yyyyMMdd", Locale.CHINA);
    /** 闯关状态里的 dayKey 格式（yyyy-MM-dd），用于校验「必做任务」是否是今天完成的 */
    private final SimpleDateFormat questDayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA);

    public static synchronized Store get(Context c) {
        if (INSTANCE == null) INSTANCE = new Store(c.getApplicationContext());
        return INSTANCE;
    }

    private Store(Context c) {
        app = c;
        p = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /* ---------------- 家长配置 ---------------- */

    public String configJson() {
        String s = p.getString("config", "");
        if (s.isEmpty()) {
            s = migrateAsset();
            if (s.isEmpty()) s = defaultConfig();
            p.edit().putString("config", s).apply();
        }
        return normalize(s);
    }

    public JSONObject config() {
        try { return new JSONObject(configJson()); }
        catch (Exception e) { return new JSONObject(); }
    }

    public void saveConfig(String json) { p.edit().putString("config", json).apply(); }

    /** v2.8：父子页面各自只写自己负责的字段，合并写入避免覆盖对方的设置
     *  （桌面 iframe 写 appOrder、主框架家长专区写时间规则，二者曾互相冲掉）。 */
    public void mergeConfig(String partial) {
        try {
            JSONObject o = new JSONObject(configJson());
            JSONObject add = new JSONObject(partial);
            Iterator<String> it = add.keys();
            while (it.hasNext()) { String k = it.next(); o.put(k, add.get(k)); }
            saveConfig(o.toString());
        } catch (Exception ignored) { }
    }

    /** 桌面图标排序：只写 appOrder，不碰其它配置 */
    public void setAppOrder(String json) {
        try {
            JSONArray a = new JSONArray(json);
            mergeConfig(new JSONObject().put("appOrder", a).toString());
        } catch (Exception ignored) { }
    }

    /** 版本升级时补齐新增配置项；themeEpoch=2 起默认主题为马里奥 */
    private String normalize(String s) {
        try {
            JSONObject o = new JSONObject(s);
            boolean changed = false;
            if (o.optInt("themeEpoch", 0) < 2) {
                o.put("theme", "mario");
                o.put("themeEpoch", 2);
                changed = true;
            }
            if (!o.has("learningApps")) { o.put("learningApps", new JSONArray()); changed = true; }
            // v2.8：桌面图标自定义顺序；旧配置补空数组，绝不编造顺序
            if (!o.has("appOrder")) { o.put("appOrder", new JSONArray()); changed = true; }
            // v2.8：家长设置的每日总时长必须落在合法区间，避免旧配置里的脏值让规则静默失效
            int tm = o.optInt("totalMinutes", 60);
            int fixed = Math.max(15, Math.min(240, tm));
            if (tm != fixed) { o.put("totalMinutes", fixed); changed = true; }
            // v2.2：必做任务解锁应用。升级时默认开启总规则、豁免名单为空、不强制等家长确认
            if (!o.has("mustTaskGate")) { o.put("mustTaskGate", true); changed = true; }
            if (!o.has("gateNeedConfirm")) { o.put("gateNeedConfirm", false); changed = true; }
            if (!o.has("gateExempt")) { o.put("gateExempt", new JSONArray()); changed = true; }
            // v2.9：旧配置补齐必做优先 / 最晚完成时间，全部取保守默认值
            if (!o.has("mustFirst")) { o.put("mustFirst", true); changed = true; }
            if (!o.has("mustFirstAll")) { o.put("mustFirstAll", true); changed = true; }
            if (!o.has("lateOn")) { o.put("lateOn", false); changed = true; }
            if (!o.has("lateTime")) { o.put("lateTime", "20:30"); changed = true; }
            String[][] bools = {{"questEnabled", "1"}, {"learnReward", "1"}, {"timeUnlock", "1"}};
            for (String[] d : bools) {
                if (!o.has(d[0])) { o.put(d[0], true); changed = true; }
            }
            String[][] ints = {{"questLimitMinutes", "0"}, {"starPerMinutes", "10"},
                              {"unlockPerStars", "5"}, {"bonusCapMinutes", "30"}};
            for (String[] d : ints) {
                if (!o.has(d[0])) { o.put(d[0], Integer.parseInt(d[1])); changed = true; }
            }
            if (changed) { s = o.toString(); saveConfig(s); }
            return s;
        } catch (Exception e) { return s; }
    }

    /** 旧版桌面（com.youchuang.kidslauncher）的配置与密码一次性迁移 */
    private String migrateAsset() {
        try {
            InputStream is = app.getAssets().open("migrate.json");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            is.close();
            JSONObject m = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
            String pin = m.optString("pin", "");
            if (!pin.isEmpty() && !hasPin()) p.edit().putString("pin", pin).apply();
            JSONObject cfg = m.optJSONObject("config");
            return cfg == null ? "" : cfg.toString();
        } catch (Exception e) { return ""; }
    }

    public static String defaultConfig() {
        try {
            JSONObject o = new JSONObject();
            o.put("setupDone", false);
            o.put("childName", "宝贝");
            o.put("avatar", "🦊");
            o.put("theme", "mario");
            o.put("themeEpoch", 2);
            o.put("sound", true);
            o.put("totalMinutes", 60);
            o.put("whitelist", new JSONArray());
            o.put("appOrder", new JSONArray());
            o.put("appLimits", new JSONObject());
            // 时段规则默认全部关闭：避免家长晚上装好就被立刻锁定，按需在家长中心启用
            o.put("quiet", new JSONArray()
                    .put(new JSONObject().put("start", "21:00").put("end", "07:00").put("on", false))
                    .put(new JSONObject().put("start", "12:30").put("end", "13:30").put("on", false)));
            o.put("eyeCare", true);
            o.put("remindBefore5", true);
            o.put("mathGate", true);
            // 星星闯关内置 + 学习奖励
            o.put("questEnabled", true);
            o.put("questLimitMinutes", 0);
            o.put("learningApps", new JSONArray());
            o.put("learnReward", true);
            o.put("timeUnlock", true);
            o.put("starPerMinutes", 10);
            o.put("unlockPerStars", 5);
            o.put("bonusCapMinutes", 30);
            // v2.2 默认：所有应用都要等今天的必做关卡完成后才能启用
            o.put("mustTaskGate", true);
            o.put("gateNeedConfirm", false);
            o.put("gateExempt", new JSONArray());
            // v2.9：必做任务优先 + 最晚完成时间。默认关闭硬锁定，避免家长刚装好就被锁
            o.put("mustFirst", true);
            o.put("mustFirstAll", true);
            o.put("lateOn", false);
            o.put("lateTime", "20:30");
            return o.toString();
        } catch (Exception e) { return "{}"; }
    }

    public boolean questEnabled() { return config().optBoolean("questEnabled", true); }

    /* ---------------- v2.2：必做任务解锁应用 ----------------
       规则：默认所有「非豁免」应用都要等今天的必做关卡完成后才能启用；
       内置星星闯关永远豁免（否则孩子无法完成任务，形成死锁）；
       家长可在「应用管理」里逐个打开豁免开关，或整体关闭这条规则。
       判定下沉到原生层，MainActivity 启动前与 MonitorService 前台轮询都会检查。 */

    public boolean mustTaskGateOn() { return config().optBoolean("mustTaskGate", true); }

    /** 是否必须家长确认通过才算「完成」；默认关闭，避免家长漏确认把孩子卡住 */
    public boolean gateNeedConfirm() { return config().optBoolean("gateNeedConfirm", false); }

    public boolean gateExempt(String pkg) {
        if (pkg == null) return false;
        if (QUEST_PKG.equals(pkg)) return true;      // 内置闯关必须随时可进
        JSONArray a = config().optJSONArray("gateExempt");
        if (a == null) return false;
        for (int i = 0; i < a.length(); i++) if (pkg.equals(a.optString(i))) return true;
        return false;
    }

    /** 今天的必做关卡是否全部完成；数据损坏 / 无必做任务时不拦截 */
    public boolean mustTasksDone() {
        try {
            String raw = app.getSharedPreferences("starquest", Context.MODE_PRIVATE)
                    .getString("state", "");
            if (raw.isEmpty()) return true;         // 首次启动，闯关状态还没落盘，不误锁
            JSONObject s = new JSONObject(raw);
            if (!questDayFmt.format(new Date()).equals(s.optString("dayKey", ""))) return false;
            JSONArray tasks = s.optJSONArray("tasks");
            if (tasks == null) return false;         // 还没有编排今日关卡 → 不放行
            boolean needConfirm = gateNeedConfirm();
            int must = 0;
            for (int i = 0; i < tasks.length(); i++) {
                JSONObject t = tasks.optJSONObject(i);
                if (t == null || !t.optBoolean("must", false)) continue;
                must++;
                if (!t.optBoolean("done", false) || t.optBoolean("rejected", false)) return false;
                if (needConfirm && !t.optBoolean("confirmed", false)) return false;
            }
            // must == 0 表示家长一个必做关卡都没标：规则不能静默失效，
            // 否则「默认所有应用都要完成必做任务」会变成一句空话
            return must > 0;
        } catch (Exception e) { return true; }
    }

    /** 某个应用此刻是否被「必做任务」规则挡住 */
    public boolean appBlockedByQuest(String pkg) {
        if (!mustTaskGateOn()) return false;
        if (QUEST_PKG.equals(pkg)) return false;
        if (gateExempt(pkg)) return false;
        return !mustTasksDone();
    }

    /** 给网页层的门禁状态快照（孩子端星球角标 + 家长端应用管理） */
    public JSONObject questGate() {
        try {
            String raw = app.getSharedPreferences("starquest", Context.MODE_PRIVATE)
                    .getString("state", "");
            JSONObject s = raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
            JSONArray tasks = s.optJSONArray("tasks");
            int total = 0, done = 0, confirmed = 0;
            if (tasks != null) for (int i = 0; i < tasks.length(); i++) {
                JSONObject t = tasks.optJSONObject(i);
                if (t == null || !t.optBoolean("must", false)) continue;
                total++;
                if (t.optBoolean("done", false) && !t.optBoolean("rejected", false)) done++;
                if (t.optBoolean("confirmed", false)) confirmed++;
            }
            JSONObject cfg = config();
            return new JSONObject()
                    .put("gate", mustTaskGateOn())
                    .put("needConfirm", gateNeedConfirm())
                    .put("mustTotal", total)
                    .put("mustDone", done)
                    .put("mustConfirmed", confirmed)
                    .put("today", questDayFmt.format(new Date()).equals(s.optString("dayKey", "")))
                    .put("unlocked", mustTasksDone())
                    .put("exempt", cfg.optJSONArray("gateExempt") == null
                            ? new JSONArray() : cfg.optJSONArray("gateExempt"));
        } catch (Exception e) { return new JSONObject(); }
    }

    public boolean whitelisted(String pkg) {
        if (pkg == null) return false;
        if (QUEST_PKG.equals(pkg)) return questEnabled();
        JSONArray a = config().optJSONArray("whitelist");
        if (a == null) return false;
        for (int i = 0; i < a.length(); i++) if (pkg.equals(a.optString(i))) return true;
        return false;
    }

    /** 单个应用每日上限（分钟），0 = 不限时 */
    public int appLimitMinutes(String pkg) {
        if (pkg == null) return 0;
        if (QUEST_PKG.equals(pkg)) return config().optInt("questLimitMinutes", 0);
        return config().optJSONObject("appLimits") == null ? 0
                : config().optJSONObject("appLimits").optInt(pkg, 0);
    }

    public int totalMinutes() {
        int m = config().optInt("totalMinutes", 60);
        return Math.max(5, Math.min(240, m));   // v2.8：家长页可设 15–240 分，越界值收敛
    }

    /** 时段禁用：支持跨天（21:00–07:00） */
    public boolean quietNow() {
        JSONArray arr = config().optJSONArray("quiet");
        if (arr == null) return false;
        Calendar c = Calendar.getInstance();
        int now = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject q = arr.optJSONObject(i);
            if (q == null || !q.optBoolean("on", false)) continue;
            int s = hhmm(q.optString("start", "21:00"));
            int e = hhmm(q.optString("end", "07:00"));
            if (s < 0 || e < 0) continue;
            boolean inside = s <= e ? (now >= s && now < e) : (now >= s || now < e);
            if (inside) return true;
        }
        return false;
    }

    private static int hhmm(String v) {
        try {
            String[] a = v.split(":");
            return Integer.parseInt(a[0]) * 60 + Integer.parseInt(a[1]);
        } catch (Exception e) { return -1; }
    }

    /* ---------------- 使用量（按天存，保留历史供周报） ---------------- */

    public String dayKey(Calendar c) { return "usage_" + dayFmt.format(c.getTime()); }

    private JSONObject readDay(Calendar c) {
        try {
            String s = p.getString(dayKey(c), "");
            if (!s.isEmpty()) return new JSONObject(s);
        } catch (Exception ignored) { }
        try { return new JSONObject().put("total", 0).put("per", new JSONObject()); }
        catch (Exception e) { return new JSONObject(); }
    }

    private void writeDay(Calendar c, JSONObject o) {
        p.edit().putString(dayKey(c), o.toString()).apply();
    }

    /** 累计一次前台时长；单次上限 15s，避免息屏/休眠被算进去 */
    public void addUsage(String pkg, long ms) {
        if (pkg == null || ms <= 0 || ms > 15000) return;
        addUsageUncapped(pkg, ms);
    }

    /** 启动会话降级计时：一次写入整个会话时长（上限 6 小时，防止异常值） */
    public void addUsageUncapped(String pkg, long ms) {
        if (pkg == null || ms <= 0 || ms > 6 * 3600 * 1000L) return;
        try {
            Calendar c = Calendar.getInstance();
            JSONObject d = readDay(c);
            d.put("total", d.optLong("total", 0) + ms);
            JSONObject per = d.optJSONObject("per");
            if (per == null) per = new JSONObject();
            per.put(pkg, per.optLong(pkg, 0) + ms);
            d.put("per", per);
            writeDay(c, d);
        } catch (Exception ignored) { }
    }

    /** 今日用量 + 剩余毫秒（含学习奖励解锁的时长），直接给 JS 用 */
    public JSONObject today() {
        try {
            JSONObject d = readDay(Calendar.getInstance());
            long total = d.optLong("total", 0);
            long limit = (totalMinutes() + bonusMinutes()) * 60000L;
            return new JSONObject()
                    .put("date", dayFmt.format(new Date()))
                    .put("totalMs", total)
                    .put("limitMs", limit)
                    .put("remainingMs", Math.max(0, limit - total))
                    .put("bonusMinutes", bonusMinutes())
                    // v2.9.4：任务进行中的时间不进 total，单独展示，家长能核对真实口径
                    .put("taskMs", taskMsToday())
                    .put("taskRunning", isTaskRunning())
                    .put("parentUnlock", parentUnlockActive())
                    .put("per", d.optJSONObject("per") == null ? new JSONObject() : d.optJSONObject("per"));
        } catch (Exception e) { return new JSONObject(); }
    }

    /** 最近 n 天用量（家长报告柱状图） */
    public JSONArray history(int days) {
        JSONArray a = new JSONArray();
        SimpleDateFormat label = new SimpleDateFormat("MM/dd", Locale.CHINA);
        for (int i = days - 1; i >= 0; i--) {
            Calendar c = Calendar.getInstance();
            c.add(Calendar.DAY_OF_YEAR, -i);
            JSONObject d = readDay(c);
            try {
                a.put(new JSONObject()
                        .put("label", label.format(c.getTime()))
                        .put("ms", d.optLong("total", 0)));
            } catch (Exception ignored) { }
        }
        return a;
    }

    /* ---------------- 星星闯关联动：学习赚星星 / 星星解锁时长 ---------------- */

    /** 守护服务每次轮询调用：按今日「学习类应用」时长结算星星与奖励时长 */
    public void updateRewards() {
        try {
            JSONObject cfg = config();
            if (!cfg.optBoolean("learnReward", true) && !cfg.optBoolean("timeUnlock", true)) return;
            long learning = learningMs();
            int perMin = Math.max(1, cfg.optInt("starPerMinutes", 10));
            long earned = learning / (perMin * 60000L);
            String day = dayFmt.format(new Date());
            int awarded = day.equals(p.getString("reward_day", "")) ? p.getInt("reward_awarded", 0) : 0;
            int pending = p.getInt("reward_pending", 0);
            int fresh = (int) Math.max(0, earned - awarded);
            if (cfg.optBoolean("learnReward", true)) pending += fresh;

            int bonus = 0;
            if (cfg.optBoolean("timeUnlock", true)) {
                int perStars = Math.max(1, cfg.optInt("unlockPerStars", 5));
                int cap = Math.max(0, cfg.optInt("bonusCapMinutes", 30));
                bonus = Math.min(cap, (int) (earned / perStars) * 5);
            }
            p.edit().putString("reward_day", day)
                    .putInt("reward_awarded", (int) earned)
                    .putInt("reward_pending", pending)
                    .putInt("bonus_minutes", bonus).apply();
        } catch (Exception ignored) { }
    }

    /** 今日学习类应用累计时长（毫秒） */
    public long learningMs() {
        try {
            JSONArray apps = config().optJSONArray("learningApps");
            JSONObject per = readDay(Calendar.getInstance()).optJSONObject("per");
            if (apps == null || per == null) return 0;
            long sum = 0;
            for (int i = 0; i < apps.length(); i++) sum += per.optLong(apps.optString(i), 0);
            return sum;
        } catch (Exception e) { return 0; }
    }

    /** 闯关页面启动时领取待发放的学习奖励星星（领取后清零） */
    public int takePendingStars() {
        int n = p.getInt("reward_pending", 0);
        if (n > 0) p.edit().putInt("reward_pending", 0).apply();
        return n;
    }

    public int pendingStars() { return p.getInt("reward_pending", 0); }
    public int awardedStars() {
        return dayFmt.format(new Date()).equals(p.getString("reward_day", ""))
                ? p.getInt("reward_awarded", 0) : 0;
    }
    public int bonusMinutes() {
        return dayFmt.format(new Date()).equals(p.getString("reward_day", ""))
                ? p.getInt("bonus_minutes", 0) : 0;
    }

    public JSONObject rewardStats() {
        try {
            return new JSONObject()
                    .put("pendingStars", pendingStars())
                    .put("awardedStars", awardedStars())
                    .put("learningMs", learningMs())
                    .put("bonusMinutes", bonusMinutes());
        } catch (Exception e) { return new JSONObject(); }
    }

    /** 内置闯关页面是否在前台（守护服务据此把本包的前台时间计到闯关头上） */
    public void setQuestActive(boolean f) { p.edit().putBoolean("quest_active", f).apply(); }
    public boolean isQuestActive() { return p.getBoolean("quest_active", false); }

    /* ---------------- v2.9.4：任务进行中不计入屏幕时间 ----------------
       从孩子点「开始任务」到完成 / 换关 / 跨天 / 冷启动为止，本应用与「当前任务
       关联的学习软件」的前台时长都不写进当日 total / per；切去游戏、视频等其它
       应用照常计时。时间区间按天保存，供「无使用情况权限」的启动会话兜底扣除，
       也供状态栏展示「今日任务时间」。绝不改动历史真实用量。 */

    public void setTaskApp(String pkg) {
        p.edit().putString("task_app", pkg == null ? "" : pkg).apply();
    }
    public String taskApp() { return p.getString("task_app", ""); }

    /** 网页在开始 / 结束任务时同步；跨天自动清掉昨天的区间与运行标志 */
    public void setTaskRunning(boolean on) {
        long now = System.currentTimeMillis();
        String day = dayFmt.format(new Date());
        if (!day.equals(p.getString("task_day", ""))) {
            p.edit().putString("task_day", day)
                    .putString("task_spans", "[]")
                    .putBoolean("task_running", false)
                    .putLong("task_since", 0)
                    .putString("task_app", "").apply();
        }
        boolean was = p.getBoolean("task_running", false);
        if (was == on) return;
        if (was) closeTaskSpan(now);
        p.edit().putBoolean("task_running", on)
                .putLong("task_since", on ? now : 0).apply();
    }

    /** 把刚结束的一段任务区间落盘；最多留 200 段，避免长期不结束把文件撑大 */
    private void closeTaskSpan(long now) {
        long since = p.getLong("task_since", 0);
        if (since <= 0 || now <= since) return;
        try {
            JSONArray a = new JSONArray(p.getString("task_spans", "[]"));
            JSONArray out = new JSONArray();
            for (int i = Math.max(0, a.length() - 199); i < a.length(); i++) out.put(a.get(i));
            out.put(new JSONArray().put(since).put(now));
            p.edit().putString("task_spans", out.toString()).putLong("task_since", 0).apply();
        } catch (Exception ignored) { }
    }

    public boolean isTaskRunning() {
        return dayFmt.format(new Date()).equals(p.getString("task_day", ""))
                && p.getBoolean("task_running", false);
    }

    /** 今日累计任务时长（毫秒）：已结束的区间 + 正在进行中的这一段 */
    public long taskMsToday() {
        if (!dayFmt.format(new Date()).equals(p.getString("task_day", ""))) return 0;
        long sum = 0;
        try {
            JSONArray a = new JSONArray(p.getString("task_spans", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONArray r = a.optJSONArray(i);
                if (r != null) sum += Math.max(0, r.optLong(1, 0) - r.optLong(0, 0));
            }
        } catch (Exception ignored) { }
        if (p.getBoolean("task_running", false) && p.getLong("task_since", 0) > 0)
            sum += Math.max(0, System.currentTimeMillis() - p.getLong("task_since", 0));
        return sum;
    }

    /** 启动会话兜底：[since,until] 内属于任务进行中的毫秒数，结算时整段扣掉 */
    public long taskMsInWindow(long since, long until) {
        if (until <= since) return 0;
        if (!dayFmt.format(new Date()).equals(p.getString("task_day", ""))) return 0;
        long sum = 0;
        try {
            JSONArray a = new JSONArray(p.getString("task_spans", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONArray r = a.optJSONArray(i);
                if (r == null) continue;
                sum += overlap(r.optLong(0, 0), r.optLong(1, 0), since, until);
            }
        } catch (Exception ignored) { }
        if (p.getBoolean("task_running", false) && p.getLong("task_since", 0) > 0)
            sum += overlap(p.getLong("task_since", 0), until, since, until);
        return Math.min(until - since, sum);
    }

    private static long overlap(long s, long e, long ws, long we) {
        long a = Math.max(s, ws), b = Math.min(e, we);
        return b > a ? b - a : 0;
    }

    /* ---------------- v2.9.4：家长 PIN 解锁时长 ----------------
       家长验证密码后可以选 10 / 20 / 30 / 60 分钟或「不限时」。有效期内守护服务
       与启动门禁跳过屏幕时间 / 单应用时限 / 禁用时段 / 必做门禁，到期自动恢复；
       「不限时」= 今天 24:00 前有效，跨天自动失效，不会留下永久后门。 */

    public void grantParentUnlock(int minutes) {
        long until = minutes > 0 ? System.currentTimeMillis() + minutes * 60000L : endOfToday();
        p.edit().putString("pu_day", dayFmt.format(new Date()))
                .putLong("pu_until", until)
                .putInt("pu_minutes", minutes).apply();
    }

    public boolean parentUnlockActive() {
        return dayFmt.format(new Date()).equals(p.getString("pu_day", ""))
                && p.getLong("pu_until", 0) > System.currentTimeMillis();
    }

    public void endParentUnlock() {
        p.edit().remove("pu_until").remove("pu_minutes").remove("pu_day").apply();
    }

    public JSONObject parentUnlockStatus() {
        try {
            boolean on = parentUnlockActive();
            long until = on ? p.getLong("pu_until", 0) : 0;
            int m = on ? p.getInt("pu_minutes", 0) : 0;
            return new JSONObject()
                    .put("active", on)
                    .put("minutes", m)
                    .put("unlimited", on && m == 0)
                    .put("leftMs", on ? Math.max(0, until - System.currentTimeMillis()) : 0);
        } catch (Exception e) { return new JSONObject(); }
    }

    private long endOfToday() {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 23);
        c.set(Calendar.MINUTE, 59);
        c.set(Calendar.SECOND, 59);
        c.set(Calendar.MILLISECOND, 999);
        return c.getTimeInMillis();
    }

    /* ---------------- v2.9：必做任务最晚完成时间（硬锁定） ----------------
       家长启用并设好 lateTime 后，到点若当天必做任务仍未全部完成，立即进入
       「未按时完成」硬锁定：网页全屏黑色半透明遮罩 + 系统级悬浮窗，平板无法使用。
       锁定当天不会因任务后来补做而自动消失，只能由家长输入密码解禁，或跨过
       24:00 自动恢复。状态存在 SharedPreferences，杀进程 / 重启平板也不会被绕过。 */

    public boolean lateOn() { return config().optBoolean("lateOn", false); }

    public String lateTime() {
        String t = config().optString("lateTime", "20:30");
        return hhmm(t) < 0 ? "20:30" : t;
    }

    /** 硬锁定是否已生效；顺带完成跨天清零与「家长当天已解禁」判定 */
    public boolean lateBlockedNow() {
        String day = dayFmt.format(new Date());
        if (!day.equals(p.getString("late_day", ""))) {
            // 跨过 24 点：昨天的锁定、解禁记录、门禁窗口全部失效
            p.edit().putString("late_day", day)
                    .putBoolean("late_blocked", false)
                    .remove("late_pardon_day")
                    .remove("late_pardon_until")
                    .remove("late_pardon_minutes")
                    .remove("late_gate_until").apply();
        }
        if (!lateOn()) {
            if (p.getBoolean("late_blocked", false))
                p.edit().putBoolean("late_blocked", false).apply();
            return false;
        }
        if (day.equals(p.getString("late_pardon_day", ""))) return false;   // v2.9 旧版：当天整日解禁
        // v2.9.4：按时长暂缓解禁。窗口到期后若已过点且必做仍未完成，下面会重新触发锁定。
        if (p.getLong("late_pardon_until", 0) > System.currentTimeMillis()) return false;
        if (p.getBoolean("late_blocked", false)) return true;   // 一旦触发，当天不再自动解除
        int dl = hhmm(lateTime());
        if (dl < 0) return false;
        Calendar c = Calendar.getInstance();
        int now = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        if (now < dl || mustTasksDone()) return false;
        p.edit().putBoolean("late_blocked", true).apply();
        return true;
    }

    /** 家长在遮罩上输入正确密码后解禁。minutes>0 = 临时解禁这么多分钟，
     *  到期若必做仍未完成会重新锁上；minutes=0（不限时）= 今天 24:00 前一直有效，
     *  等价于 v2.9 的「当天不再触发」。跨天记录一律自动失效。 */
    public void unblockLate(int minutes) {
        long until = minutes > 0 ? System.currentTimeMillis() + minutes * 60000L : endOfToday();
        p.edit().putLong("late_pardon_until", until)
                .putInt("late_pardon_minutes", minutes)
                .remove("late_pardon_day")       // 旧字段会让整日放行，必须清掉
                .putBoolean("late_blocked", false)
                .remove("late_gate_until").apply();
    }

    /** 悬浮窗「家长解禁」按钮让位给网页密码输入的短窗口；超时后悬浮窗自动回来 */
    public void openLateGate(long minutes) {
        p.edit().putLong("late_gate_until", System.currentTimeMillis() + minutes * 60000L).apply();
    }
    public boolean lateGateOpen() {
        return p.getLong("late_gate_until", 0) > System.currentTimeMillis();
    }

    /** 给网页遮罩与家长页用的真实状态快照 */
    public JSONObject lateStatus() {
        try {
            String raw = app.getSharedPreferences("starquest", Context.MODE_PRIVATE)
                    .getString("state", "");
            JSONObject s = raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
            JSONArray tasks = s.optJSONArray("tasks");
            int total = 0, done = 0;
            if (tasks != null) for (int i = 0; i < tasks.length(); i++) {
                JSONObject t = tasks.optJSONObject(i);
                if (t == null || !t.optBoolean("must", false)) continue;
                total++;
                if (t.optBoolean("done", false) && !t.optBoolean("rejected", false)) done++;
            }
            Calendar c = Calendar.getInstance();
            int left = Math.max(0, 1440
                    - (c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)));
            long pardonUntil = p.getLong("late_pardon_until", 0);
            boolean pardon = pardonUntil > System.currentTimeMillis();
            return new JSONObject()
                    .put("on", lateOn())
                    .put("time", lateTime())
                    .put("blocked", lateBlockedNow())
                    .put("mustTotal", total)
                    .put("mustDone", done)
                    .put("until", String.format(Locale.CHINA, "%02d:%02d", left / 60, left % 60))
                    .put("today", dayFmt.format(new Date()))
                    .put("pardon", pardon)
                    .put("pardonMinutes", pardon ? p.getInt("late_pardon_minutes", 0) : 0)
                    .put("pardonLeftMs", pardon ? Math.max(0, pardonUntil - System.currentTimeMillis()) : 0);
        } catch (Exception e) { return new JSONObject(); }
    }

    /* ---------------- 锁定 ---------------- */

    public boolean isLocked() { return p.getBoolean("locked", false); }
    public String lockReason() { return p.getString("lock_reason", "今天的屏幕时间用完啦"); }
    public String lockKind() { return p.getString("lock_kind", "total"); }

    public void lock(String reason, String kind) {
        p.edit().putBoolean("locked", true)
                .putString("lock_reason", reason)
                .putString("lock_kind", kind).apply();
    }

    public void unlock() { p.edit().putBoolean("locked", false).remove("lock_reason").apply(); }

    /** 桌面 Activity 是否在前台：服务据此决定要不要盖原生覆盖层 */
    public void setForeground(boolean f) { p.edit().putBoolean("fg", f).apply(); }
    public boolean isForeground() { return p.getBoolean("fg", false); }

    /** 家长在管理页时，临时放行（去系统设置授权不会被自己的管控拦下） */
    public void grantParentSession(long minutes) {
        p.edit().putLong("parent_until", System.currentTimeMillis() + minutes * 60000L).apply();
    }
    public long parentUntil() { return p.getLong("parent_until", 0); }
    public void endParentSession() { p.edit().remove("parent_until").apply(); }

    /* ---------------- 门禁密码（盐 + SHA-256） ---------------- */

    public boolean hasPin() { return !p.getString("pin", "").isEmpty(); }

    public void setPin(String pin) {
        String salt = Long.toHexString(System.nanoTime()) + Long.toHexString(System.currentTimeMillis());
        p.edit().putString("pin", salt + ":" + sha(salt + "|" + pin)).apply();
    }

    public boolean checkPin(String pin) {
        String saved = p.getString("pin", "");
        int i = saved.indexOf(':');
        if (i <= 0 || pin == null) return false;
        String salt = saved.substring(0, i);
        return saved.substring(i + 1).equals(sha(salt + "|" + pin));
    }

    private static String sha(String s) {
        try {
            byte[] b = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x & 0xff));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }

    /* ---------------- 启动会话（无使用情况权限时的计时降级） ---------------- */

    public void startSession(String pkg) {
        p.edit().putString("session_pkg", pkg).putLong("session_since", System.currentTimeMillis()).apply();
    }
    public String sessionPkg() { return p.getString("session_pkg", ""); }
    public long sessionSince() { return p.getLong("session_since", 0); }
    public void clearSession() { p.edit().remove("session_pkg").remove("session_since").apply(); }
}
