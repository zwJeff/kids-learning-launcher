package com.youchuang.starquest;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 星星闯关的原生能力支撑（v2.1）。
 *
 * 主页改为「星星闯关主 UI 框架」后，原先由 QuestActivity 承担的状态持久化、
 * 童声播放、拍照、WebDAV 加密备份等能力必须挂到 HOME Activity 的 WebView 上。
 * 这里把 QuestActivity.Bridge 及其实现整体抽成与 Activity 生命周期解耦的 helper：
 *   - MainActivity 注入本类的 Bridge 为 "QuestBridge"（闯关页使用）
 *   - MainActivity 注入自己的 Bridge 为 "AppBridge"（桌面 iframe 使用）
 *   - 相机结果、MediaPlayer 释放由 MainActivity 转发 / 调用
 *
 * 与独立版《星星闯关》共用 starquest 偏好与 photos 私有目录，升级不丢数据。
 */
public class QuestSupport {

    private static final String ENC_PREFIX = "SQENC1:";
    private static final String STATE_KEY  = "state";
    private static final int REQ_PHOTO = 4201;
    private static final String PHOTO_AUTHORITY = "com.youchuang.starquest.photos";

    private final Activity act;
    private final WebView web;
    private final Store store;
    private final SharedPreferences prefs;
    private String pendingPhotoTag;
    private Uri pendingPhotoUri;
    private MediaPlayer voicePlayer;

    public QuestSupport(Activity act, WebView web, Store store) {
        this.act = act;
        this.web = web;
        this.store = store;
        this.prefs = act.getSharedPreferences("starquest", Context.MODE_PRIVATE);
    }

    /** 注入到 WebView 的 JS 对象名：QuestBridge */
    public Bridge bridge() { return new Bridge(); }

    private void js(final String script) {
        act.runOnUiThread(new Runnable() { @Override public void run() {
            try { web.evaluateJavascript(script, null); } catch (Exception ignored) { }
        }});
    }

    /** 由 MainActivity.onDestroy 调用 */
    public void onDestroy() {
        if (voicePlayer != null) {
            try { voicePlayer.release(); } catch (Exception ignored) { }
            voicePlayer = null;
        }
    }

    public class Bridge {

        @JavascriptInterface
        public String loadState() { return prefs.getString(STATE_KEY, ""); }

        @JavascriptInterface
        public void saveState(String json) { prefs.edit().putString(STATE_KEY, json).apply(); }

        @JavascriptInterface
        public void setDavCfg(String json) { prefs.edit().putString("davcfg", json).apply(); }

        /* ---- 与桌面管控层共用 ---- */

        /** v2.1：主页即闯关框架，「回桌面」= 切到桌面 tab，不再切换 Activity */
        @JavascriptInterface public void goHome() { js("window.goHome && window.goHome()"); }

        /** 播放 assets/voice/<key>.m4a —— 与独立版《星星闯关》完全相同的童声激励 */
        @JavascriptInterface public void playVoice(final String key) {
            act.runOnUiThread(new Runnable() { @Override public void run() { doPlayVoice(key); } });
        }

        /** 闯关家长专区复用桌面 PIN（4 位数字，加盐哈希只在原生层） */
        @JavascriptInterface public boolean hasPin() { return store.hasPin(); }
        @JavascriptInterface public boolean checkPin(String pin) { return store.checkPin(pin); }
        @JavascriptInterface public void setPin(String pin) { store.setPin(pin); }

        /** 领取「学习类应用时长」赚到的星星，领取后清零 */
        @JavascriptInterface public int takeStars() { return store.takePendingStars(); }
        /** 主页内切换 tab 时同步守护服务的计时归属 */
        @JavascriptInterface public void setQuestActive(boolean on) { store.setQuestActive(on); }

        @JavascriptInterface public boolean isLocked() { return store.isLocked(); }

        @JavascriptInterface
        public void vibrate() {
            try {
                Vibrator v = (Vibrator) act.getSystemService(Context.VIBRATOR_SERVICE);
                if (v == null || !v.hasVibrator()) return;
                if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(32, VibrationEffect.DEFAULT_AMPLITUDE));
                else v.vibrate(32);
            } catch (Exception ignored) { }
        }

        /** kind: test | backup | restore；结果异步回调 window.__dav(kind, jsonString) */
        @JavascriptInterface
        public void dav(final String kind, final String payload) {
            new Thread(new Runnable() { @Override public void run() { doDav(kind, payload); } }, "webdav").start();
        }

        /** 是否具备拍照能力（无相机时 JS 走图库/降级） */
        @JavascriptInterface
        public boolean canTakePhoto() {
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            return !act.getPackageManager().queryIntentActivities(i, PackageManager.MATCH_DEFAULT_ONLY).isEmpty();
        }

        /** 调起系统相机；结果异步回调 window.__onPhoto(tag, dataUrl, status) */
        @JavascriptInterface
        public void takePhoto(final String tag) {
            act.runOnUiThread(new Runnable() { @Override public void run() { startCamera(tag); } });
        }

        /** 把压缩后的照片写入私有目录，JS 状态里只保留一个短 key */
        @JavascriptInterface
        public boolean savePhoto(String key, String dataUrl) {
            File f = photoFile(key + ".jpg");
            if (f == null || dataUrl == null) return false;
            int comma = dataUrl.indexOf(',');
            if (comma < 0) return false;
            try {
                byte[] bin = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
                FileOutputStream os = new FileOutputStream(f);
                os.write(bin); os.flush(); os.close();
                return true;
            } catch (Exception e) { return false; }
        }

        @JavascriptInterface
        public void deletePhoto(String key) {
            File f = photoFile(key + ".jpg");
            if (f != null && f.isFile()) f.delete();
        }

        /** 供 <img> 使用：返回 dataURL，避免依赖 WebView 拦截自定义域名 */
        @JavascriptInterface
        public String photoData(String key) {
            File f = photoFile(key + ".jpg");
            if (f == null || !f.isFile()) return "";
            try {
                return "data:image/jpeg;base64," +
                        Base64.encodeToString(readBytes(new FileInputStream(f)), Base64.NO_WRAP);
            } catch (Exception e) { return ""; }
        }

        /** 当前所有照片 key，逗号分隔，供 JS 清理无引用照片 */
        @JavascriptInterface
        public String photoList() {
            StringBuilder sb = new StringBuilder();
            File d = new File(act.getFilesDir(), "photos");
            File[] fs = d.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    if (!f.getName().endsWith(".jpg")) continue;
                    if (sb.length() > 0) sb.append(',');
                    sb.append(f.getName().substring(0, f.getName().length() - 4));
                }
            }
            return sb.toString();
        }

        /** WebDAV 备份时把所有照片一起打包（key -> base64），换机后可完整恢复 */
        @JavascriptInterface
        public String photoBundle() {
            JSONObject o = new JSONObject();
            File d = new File(act.getFilesDir(), "photos");
            File[] fs = d.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    if (!f.getName().endsWith(".jpg")) continue;
                    try {
                        byte[] b = readBytes(new FileInputStream(f));
                        o.put(f.getName().substring(0, f.getName().length() - 4),
                              Base64.encodeToString(b, Base64.NO_WRAP));
                    } catch (Exception ignored) { }
                }
            }
            return o.toString();
        }

        @JavascriptInterface
        public int putPhotoBundle(String json) {
            int n = 0;
            try {
                JSONObject o = new JSONObject(json);
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    File f = photoFile(k + ".jpg");
                    if (f == null) continue;
                    FileOutputStream os = new FileOutputStream(f);
                    os.write(Base64.decode(o.getString(k), Base64.DEFAULT));
                    os.flush(); os.close(); n++;
                }
            } catch (Exception ignored) { }
            return n;
        }
    }


    /** 与独立版 MainActivity.doPlayVoice 一致；key 限定小写字母防路径穿越 */
    private void doPlayVoice(String key) {
        if (key == null || !key.matches("[a-z]+")) return;
        try {
            if (voicePlayer != null) {
                try { voicePlayer.stop(); voicePlayer.release(); } catch (Exception ignored) { }
                voicePlayer = null;
            }
            AssetFileDescriptor afd = act.getAssets().openFd("voice/" + key + ".m4a");
            MediaPlayer mp = new MediaPlayer();
            mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            afd.close();
            mp.setVolume(0.95f, 0.95f);
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer p) {
                    p.release();
                    if (voicePlayer == p) voicePlayer = null;
                }
            });
            mp.prepare();
            mp.start();
            voicePlayer = mp;
        } catch (Exception ignored) { }   // 缺资源时由网页层降级到 WebAudio
    }


    /* ---------------- 拍照 ---------------- */
    private File photoFile(String name) {
        if (name == null || !name.matches("[A-Za-z0-9_.-]+")) return null;
        File d = new File(act.getFilesDir(), "photos");
        if (!d.exists()) d.mkdirs();
        return new File(d, name);
    }

    private byte[] readBytes(InputStream is) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        is.close();
        return bo.toByteArray();
    }

    private void startCamera(String tag) {
        try {
            Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            List<ResolveInfo> targets = act.getPackageManager()
                    .queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY);
            if (targets.isEmpty()) { photoCallback(tag, "", "nocam"); return; }

            String name = "shot_" + System.currentTimeMillis() + ".jpg";
            File f = photoFile(name);
            if (f == null) { photoCallback(tag, "", "error"); return; }
            Uri uri = Uri.parse("content://" + PHOTO_AUTHORITY + "/" + name);
            intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            for (ResolveInfo ri : targets) {
                String pkg = ri.activityInfo != null ? ri.activityInfo.packageName : null;
                if (pkg != null) act.grantUriPermission(pkg, uri,
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            pendingPhotoTag = tag;
            pendingPhotoUri = uri;
            act.startActivityForResult(intent, REQ_PHOTO);
        } catch (Exception e) {
            photoCallback(tag, "", "error");
        }
    }

    public void onActivityResult(int req, int res, Intent data) {
        if (req != REQ_PHOTO) return;
        String tag = pendingPhotoTag;
        Uri uri = pendingPhotoUri;
        pendingPhotoTag = null; pendingPhotoUri = null;
        if (tag == null) return;
        String name = uri != null ? uri.getLastPathSegment() : null;
        File f = name != null ? photoFile(name) : null;
        if (res != Activity.RESULT_OK) {
            if (f != null && f.isFile()) f.delete();   // 取消拍照不留临时文件
            photoCallback(tag, "", "cancel"); return;
        }
        try {
            String dataUrl = null;
            if (f != null && f.isFile() && f.length() > 0) dataUrl = compressPhoto(f);
            if (f != null && f.isFile()) f.delete();    // 原始大图不保留，只留压缩后的版本
            // 少数相机不写 EXTRA_OUTPUT，只回传缩略图，这里兜底
            if (dataUrl == null && data != null && data.getExtras() != null) {
                Object thumb = data.getExtras().get("data");
                if (thumb instanceof Bitmap) dataUrl = bitmapToDataUrl((Bitmap) thumb);
            }
            if (dataUrl == null) { photoCallback(tag, "", "error"); return; }
            photoCallback(tag, dataUrl, "ok");
        } catch (Exception e) {
            photoCallback(tag, "", "error");
        }
    }

    /** 缩略图兜底：缩到最长边 720px 后压成 JPEG dataURL */
    private String bitmapToDataUrl(Bitmap bmp) {
        try {
            float scale = Math.min(1f, 720f / Math.max(bmp.getWidth(), bmp.getHeight()));
            Bitmap out = scale < 1f
                    ? Bitmap.createScaledBitmap(bmp,
                        Math.max(1, Math.round(bmp.getWidth() * scale)),
                        Math.max(1, Math.round(bmp.getHeight() * scale)), true)
                    : bmp;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, 72, bo);
            if (out != bmp) out.recycle();
            return "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) { return null; }
    }

    /** 解码时按尺寸降采样 + 按 EXIF 转正 + 缩到最长边 720px，压成 JPEG */
    private String compressPhoto(File f) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            InputStream is = new FileInputStream(f);
            BitmapFactory.decodeStream(is, null, bounds);
            is.close();
            int w = bounds.outWidth, h = bounds.outHeight;
            if (w <= 0 || h <= 0) return null;
            int sample = 1;
            while (Math.max(w, h) / sample > 1400) sample *= 2;
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inSampleSize = sample;
            is = new FileInputStream(f);
            Bitmap bmp = BitmapFactory.decodeStream(is, null, opt);
            is.close();
            if (bmp == null) return null;

            int deg = 0;
            try {
                ExifInterface ex = new ExifInterface(f.getAbsolutePath());
                int ori = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                if (ori == ExifInterface.ORIENTATION_ROTATE_90) deg = 90;
                else if (ori == ExifInterface.ORIENTATION_ROTATE_180) deg = 180;
                else if (ori == ExifInterface.ORIENTATION_ROTATE_270) deg = 270;
            } catch (Exception ignored) { }
            if (deg != 0) {
                Matrix m = new Matrix(); m.postRotate(deg);
                Bitmap r = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                if (r != bmp) { bmp.recycle(); bmp = r; }
            }
            float scale = Math.min(1f, 720f / Math.max(bmp.getWidth(), bmp.getHeight()));
            int tw = Math.max(1, Math.round(bmp.getWidth() * scale));
            int th = Math.max(1, Math.round(bmp.getHeight() * scale));
            Bitmap out = Bitmap.createScaledBitmap(bmp, tw, th, true);
            if (out != bmp) bmp.recycle();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, 72, bo);
            out.recycle();
            return "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) { return null; }
    }

    private void photoCallback(final String tag, final String dataUrl, final String status) {
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    web.evaluateJavascript("window.__onPhoto && window.__onPhoto(" +
                            JSONObject.quote(tag) + "," + JSONObject.quote(dataUrl) + "," +
                            JSONObject.quote(status) + ")", null);
                } catch (Exception ignored) { }
            }
        });
    }

    /* ---------------- WebDAV ---------------- */
    private String buildUrl(String base, String path) throws Exception {
        if (!base.endsWith("/")) base += "/";
        String[] segs = path.replace('\\', '/').split("/");
        StringBuilder sb = new StringBuilder(base);
        for (String seg : segs) {
            if (seg.isEmpty()) continue;
            sb.append(URLEncoder.encode(seg, "UTF-8").replace("+", "%20")).append("/");
        }
        String u = sb.toString();
        if (!path.trim().endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    private HttpURLConnection open(String url, String method, String auth) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setRequestProperty("Authorization", auth);
        c.setRequestProperty("User-Agent", "StarQuest/1.0 (Android WebDAV)");
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(true);
        return c;
    }

    /** 若用户在路径里写了子目录，尝试用 MKCOL 创建（失败不影响后续，错误会由 PUT 明确报出） */
    private void ensureDir(String fileUrl, String auth, String originalPath) {
        if (originalPath == null || originalPath.indexOf('/') < 0) return;
        try {
            URI u = new URI(fileUrl);
            String raw = u.getRawPath();
            int last = raw.lastIndexOf('/');
            if (last <= 0) return;
            String dirUrl = fileUrl.substring(0, fileUrl.indexOf(raw)) + raw.substring(0, last) + "/";
            HttpURLConnection c = (HttpURLConnection) new URL(dirUrl).openConnection();
            try {
                Field f = HttpURLConnection.class.getDeclaredField("method");
                f.setAccessible(true);
                f.set(c, "MKCOL");
                c.setRequestProperty("Authorization", auth);
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.getResponseCode();
            } catch (Exception ignored) { }
            c.disconnect();
        } catch (Exception ignored) { }
    }

    private String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    private void doDav(String kind, String payload) {
        try {
            JSONObject p = new JSONObject(payload);
            String base = p.getString("url"), path = p.getString("path");
            String user = p.getString("user"), pass = p.getString("pass");
            String url = buildUrl(base, path);
            String auth = "Basic " + Base64.encodeToString(
                    (user + ":" + pass).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            String salt = base + "|" + path;

            if ("test".equals(kind)) {
                HttpURLConnection c = open(url, "GET", auth);
                int code = c.getResponseCode();
                c.disconnect();
                if (code == 401 || code == 403) {
                    fail(kind, "账号或应用专用密码不对。坚果云需在网页端「账户信息 → 安全选项」生成第三方应用密码，登录密码是连不上的。");
                } else if (code >= 400 && code != 404) {
                    fail(kind, "服务器返回 " + code + "，请检查服务器地址是否正确。");
                } else {
                    succeed(kind, code == 404 ? "认证通过，云端还没有备份文件" : "认证通过，已找到云端备份", null);
                }
                return;
            }

            if ("backup".equals(kind)) {
                ensureDir(url, auth, path);
                String body = ENC_PREFIX + encrypt(p.getString("body"), pass, salt);
                byte[] data = body.getBytes(StandardCharsets.UTF_8);
                HttpURLConnection c = open(url, "PUT", auth);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/octet-stream; charset=utf-8");
                c.setFixedLengthStreamingMode(data.length);
                OutputStream os = c.getOutputStream();
                os.write(data);
                os.flush();
                os.close();
                int code = c.getResponseCode();
                c.disconnect();
                if (code == 200 || code == 201 || code == 204) {
                    succeed(kind, "已加密上传 " + Math.max(1, data.length / 1024) + " KB", null);
                } else if (code == 401 || code == 403) {
                    fail(kind, "没有写入权限：检查应用专用密码，或改用不带子目录的文件名。");
                } else if (code == 409) {
                    fail(kind, "远程目录不存在。请先在网盘里手动创建，或把「远程文件名」改成不带斜杠的形式。");
                } else {
                    fail(kind, "服务器返回 " + code);
                }
                return;
            }

            if ("restore".equals(kind)) {
                HttpURLConnection c = open(url, "GET", auth);
                int code = c.getResponseCode();
                if (code == 404) { c.disconnect(); fail(kind, "云端还没有备份文件，请先备份一次"); return; }
                if (code != 200) { c.disconnect(); fail(kind, "读取失败，服务器返回 " + code); return; }
                String raw = readAll(c.getInputStream());
                c.disconnect();
                String plain;
                if (raw.startsWith(ENC_PREFIX)) plain = decrypt(raw.substring(ENC_PREFIX.length()), pass, salt);
                else plain = raw;                       // 兼容早期明文备份
                succeed(kind, "已读取并解密云端备份", plain);
                return;
            }
            fail(kind, "未知的操作类型");
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            fail(kind, m);
        }
    }

    private void succeed(String kind, String msg, String data) {
        try {
            JSONObject r = new JSONObject();
            r.put("ok", true);
            r.put("msg", msg);
            if (data != null) r.put("data", data);
            callback(kind, r.toString());
        } catch (Exception e) { callback(kind, "{\"ok\":true,\"msg\":\"完成\"}"); }
    }

    private void fail(String kind, String msg) {
        try {
            JSONObject r = new JSONObject();
            r.put("ok", false);
            r.put("msg", msg);
            callback(kind, r.toString());
        } catch (Exception e) { callback(kind, "{\"ok\":false,\"msg\":\"失败\"}"); }
    }

    private void callback(final String kind, final String json) {
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    web.evaluateJavascript("window.__dav && window.__dav(" +
                            JSONObject.quote(kind) + "," + JSONObject.quote(json) + ")", null);
                } catch (Exception ignored) { }
            }
        });
    }

    /* ---------------- AES-256-GCM 加密（密钥由 WebDAV 应用密码派生，不上传） ---------------- */
    private byte[] deriveKey(String pass, String salt) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(pass.toCharArray(),
                salt.getBytes(StandardCharsets.UTF_8), 60000, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).getEncoded();
        } finally { spec.clearPassword(); }
    }

    private String encrypt(String plain, String pass, String salt) throws Exception {
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(deriveKey(pass, salt), "AES"), new GCMParameterSpec(128, iv));
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] all = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, all, 0, iv.length);
        System.arraycopy(ct, 0, all, iv.length, ct.length);
        return Base64.encodeToString(all, Base64.NO_WRAP);
    }

    private String decrypt(String b64, String pass, String salt) throws Exception {
        byte[] all = Base64.decode(b64, Base64.DEFAULT);
        byte[] iv = Arrays.copyOfRange(all, 0, 12);
        byte[] ct = Arrays.copyOfRange(all, 12, all.length);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(deriveKey(pass, salt), "AES"), new GCMParameterSpec(128, iv));
        return new String(c.doFinal(ct), StandardCharsets.UTF_8);
    }
}
