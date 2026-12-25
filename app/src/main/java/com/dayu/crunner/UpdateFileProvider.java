package com.dayu.crunner;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.UriMatcher;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.Locale;

public final class UpdateFileProvider extends ContentProvider {
    private static final int APK = 1;
    private UriMatcher matcher;

    @Override public void attachInfo(Context context, ProviderInfo info) {
        if (info.exported) throw new SecurityException("Update provider must not be exported");
        if (!info.grantUriPermissions) throw new SecurityException("Update provider must grant URI permissions");
        super.attachInfo(context, info);
    }

    @Override public boolean onCreate() {
        matcher = new UriMatcher(UriMatcher.NO_MATCH);
        matcher.addURI(getContext().getPackageName() + ".updates", "apk", APK);
        return true;
    }

    private File file(Uri uri) throws FileNotFoundException {
        if (matcher.match(uri) != APK) throw new FileNotFoundException("Unknown update file");
        File base = new File(getContext().getCacheDir(), "updates").getAbsoluteFile();
        File apk = new File(base, AppUpdater.APK_NAME).getAbsoluteFile();
        try {
            if (!apk.getCanonicalPath().startsWith(base.getCanonicalPath() + File.separator) || !apk.isFile()) {
                throw new FileNotFoundException("Update APK not found");
            }
        } catch (java.io.IOException e) {
            throw new FileNotFoundException("Update APK path is invalid");
        }
        return apk;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!("r".equals(mode) || "rt".equals(mode))) throw new FileNotFoundException("Read-only update file");
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) { return "application/vnd.android.package-archive"; }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        File apk;
        try { apk = file(uri); } catch (FileNotFoundException e) { return null; }
        String[] columns = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        android.database.MatrixCursor cursor = new android.database.MatrixCursor(columns);
        Object[] row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) row[i] = AppUpdater.APK_NAME;
            else if (OpenableColumns.SIZE.equals(columns[i])) row[i] = apk.length();
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("Read-only provider"); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException("Read-only provider"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only provider");
    }
}
