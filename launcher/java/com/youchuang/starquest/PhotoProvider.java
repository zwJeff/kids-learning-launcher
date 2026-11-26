package com.youchuang.starquest;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 给系统相机提供一个「可写」的 content:// Uri，拍照结果落在应用私有目录。
 * 纯 framework 实现，不需要 androidx / FileProvider 依赖。
 * 仅 exported=false + 临时 grantUriPermission，其他应用无法枚举本目录。
 */
public class PhotoProvider extends ContentProvider {

    private File dir() {
        File d = new File(getContext().getFilesDir(), "photos");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private File fileFor(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("/") || name.contains("..") || !name.matches("[A-Za-z0-9_.-]+")) {
            name = "shot.jpg";
        }
        return new File(dir(), name);
    }

    @Override public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = fileFor(uri);
        int m;
        try { m = ParcelFileDescriptor.parseMode(mode == null ? "r" : mode); }
        catch (Exception e) { m = ParcelFileDescriptor.MODE_READ_ONLY; }
        return ParcelFileDescriptor.open(f, m | ParcelFileDescriptor.MODE_CREATE);
    }

    /** 部分相机会先 query 文件名/大小，需要提供 OpenableColumns */
    @Override
    public Cursor query(Uri uri, String[] projection, String sel, String[] args, String sort) {
        File f = fileFor(uri);
        MatrixCursor c = new MatrixCursor(new String[]{
                OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[]{f.getName(), f.length()});
        return c;
    }

    @Override public String getType(Uri uri) { return "image/jpeg"; }
    @Override public Uri insert(Uri uri, ContentValues v) { return uri; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
