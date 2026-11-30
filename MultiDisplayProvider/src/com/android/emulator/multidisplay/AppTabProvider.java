package com.android.emulator.multidisplay;

import android.app.ActivityTaskManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.UserHandle;

public final class AppTabProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String pkg, Bundle extras) {
        getContext().enforceCallingPermission("com.android.launcher3.permission.OPEN_KEMU_APP_TAB",
                "Launcher permission required");
        if (!UserHandle.SYSTEM.equals(Binder.getCallingUserHandle())) return Bundle.EMPTY;
        if ("openSettings".equals(method) && "com.android.systemui".equals(getCallingPackage())) {
            return AppTabSessions.open(getContext(), "com.android.settings", true,
                    ActivityTaskManager.INVALID_TASK_ID, Long.MAX_VALUE);
        }
        if (!"com.android.launcher3".equals(getCallingPackage())) {
            return Bundle.EMPTY;
        }
        if ("refreshFocus".equals(method)) AppTabSessions.refreshFocus();
        if ("open".equals(method) && pkg != null) {
            int recentTaskId = extras == null ? ActivityTaskManager.INVALID_TASK_ID
                    : extras.getInt("recentTaskId", ActivityTaskManager.INVALID_TASK_ID);
            return AppTabSessions.open(getContext(), pkg, extras != null && extras.getBoolean("shortcut"),
                    recentTaskId, extras == null ? Long.MAX_VALUE : extras.getLong("deadline", Long.MAX_VALUE));
        }
        return Bundle.EMPTY;
    }

    @Override public Cursor query(Uri uri, String[] columns, String filter, String[] args,
            String order) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String filter, String[] args) {
        throw new UnsupportedOperationException();
    }
    @Override public int delete(Uri uri, String filter, String[] args) {
        throw new UnsupportedOperationException();
    }
}
