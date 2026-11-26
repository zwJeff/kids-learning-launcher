# 星星儿童桌面 · Kids Learning Launcher

一款运行在**安卓平板（横屏）**上的儿童学习激励 + HOME 桌面应用。

孩子完成每日任务获得星星，用星星解锁应用、兑换愿望、推进闯关地图；家长通过 PIN 门禁管理任务、屏幕时间、应用白名单与必做规则。所有数据均为真实持久化，不含任何演示数据。

> 本项目为**个人自用**项目，非商业用途。关于素材与许可，见文末说明。

---

## 功能概览

| 模块 | 说明 |
| --- | --- |
| 星星闯关 | 9 张自绘主题地图，每张 6 个关卡；当天累计达标后**次日**推进一关，本图通关后换下一张；每日全勤点亮神秘宝箱（+3★） |
| 每日任务 | 必做 / 选做、建议时长、按墙上时钟计时（可暂停）、拍照记录、家长确认后星星到账；未确认的任务跨天自动结转 |
| 家长专区 | 自设 4 位 PIN + 大写汉字数字乘除法；离开家长页立即上锁、1 分钟无操作自动上锁；可选解锁时长 10 / 20 / 30 / 60 分钟 / 不限时 |
| 桌面管控 | 应用白名单、每日总时长、单应用时限、禁用时段「该休息啦」、必做任务优先门禁、长按拖动排序、学习类应用金框 |
| 最晚完成时间 | 到点必做未完成即全屏硬锁定；家长密码验证**通过后**才单独设置解禁时长；临时解禁到期会再次锁定，或跨 24:00 恢复 |
| 任务专注 | 手动「开始任务」才计时；进行中屏幕常亮、静置降低窗口亮度；**任务时间不计入屏幕时间** |
| 成长与账单 | 成长图鉴（真实连续天数 / 徽章）、愿望小屋、星星账单（含历史流水回填，不虚构时间与余额） |
| 备份 | WebDAV + Basic Auth，AES-256-GCM 加密 JSON |
| 声音 | 10 段童声激励语音 + WebAudio 合成的 8-bit 音效 |

## 技术架构

**Java WebView 壳 + 单页 HTML/CSS/JS**，不使用 Gradle / Android Studio，纯命令行构建。

- `launcher/assets/starquest.html`：主框架（星星闯关 + 统一家长专区），也是 HOME 落地页
- `launcher/assets/index.html`：桌面子页，嵌在主框架 `data-page="desktop"` 的 iframe 中
- 两个 JS 桥：`AppBridge`（桌面管控、安装应用、启动应用）、`QuestBridge`（状态持久化、童声、拍照、WebDAV）
- 父子 iframe 通过 `postMessage` 通信；`@JavascriptInterface` 回调 WebView 一律经 `runOnUiThread` 包装
- 持久化：`SharedPreferences` + 加密 JSON（`stars/pending` 双余额、`bills`、`pendingQueue`、`ledger` 等）
- `MonitorService` 常驻守护：用量统计、禁用时段、时限节流、硬锁定悬浮窗
- 构建链：`aapt2 → javac → d8 → zipalign → apksigner`

冷启动默认进入「我的桌面」tab；返回键在桌面不翻页，其它页回桌面，不进系统桌面。

## 目录结构

```
launcher/          当前版本（合并版，包名 com.youchuang.starquest）
  assets/          两个 HTML、migrate.json、10 段童声
  java/.../        MainActivity / Store / MonitorService / LockOverlay / QuestSupport 等
  res/             icon、颜色、样式、device_admin 与网络安全配置
  AndroidManifest.xml
  build.sh         一键构建脚本
android/           早期独立版《星星闯关》v1.x（历史归档）
design/            UI 原型 HTML
儿童桌面-PRD-v1.0.md   产品需求与逐版本验证记录
```

## 构建

需要自备 JDK 17+ 与 Android SDK（build-tools 34.0.0、platforms android-34），按以下目录放在仓库根目录的 `.toolchain/` 下（该目录已被 `.gitignore` 排除）：

```
.toolchain/jdk/Contents/Home/
.toolchain/sdk/build-tools/34.0.0/     (aapt2, d8, zipalign, apksigner)
.toolchain/sdk/platforms/android-34/android.jar
```

```bash
cd launcher
bash build.sh
# 产出 ../星星儿童桌面-v2.9.5.apk
adb install -r ../星星儿童桌面-v2.9.5.apk
```

`build.sh` 在缺少 `debug.keystore` 时会用标准调试口令自行生成一张自签名证书。

> ⚠️ **签名私钥未包含在仓库中**。自行生成的证书与原作者设备上的证书不同，因此从本仓库构建的 APK **无法覆盖安装**已有版本（会提示签名不一致），需要先卸载或使用自己的证书体系。请勿把任何 `.keystore` 提交到仓库。

## 数据与隐私

本仓库**仅包含源码与文档**，以下内容一律不上传：

- 签名私钥 / 自签名证书（`*.keystore`）
- 本地 Android 工具链（约 800MB）
- 真机数据与快照（`SharedPreferences`、备份文件）
- 真机截图与界面预览（含儿童昵称、真实任务与星星数据）
- 历史版本 APK 二进制产物

文档与源码中的儿童昵称、设备序列号、真实家长 PIN 哈希与证书指纹均已做泛化处理。项目运行时的数据全部保存在设备本地，WebDAV 备份由使用者自行配置，仓库中不含任何账号或口令。

## 许可与素材说明

本项目**仅供个人学习与非商业使用**，禁止商用、转售或用于任何营利场景。详见 [LICENSE](LICENSE)。

界面中的地图、角色、宝箱、问号砖等均为 **CSS/SVG 自绘**，音效与音乐由 **WebAudio 实时合成**，未打包任何官方游戏素材、图片或音频。Mario / Super Mario 及相关标识为 Nintendo Co., Ltd. 的商标；本项目与 Nintendo 无任何关联，也未经其授权或认可。

## 版本

当前源码版本 **2.9.5**（versionCode 20）。逐版本功能与验证记录见 `儿童桌面-PRD-v1.0.md`。
