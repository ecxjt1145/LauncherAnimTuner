package dev.tbmcp.launcheranim;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;

/** 向系统桌面进程（Xposed Hook）提供只读配置。exported=true，无需权限。 */
public final class ConfigProvider extends ContentProvider {
    public static final String METHOD_GET_CONFIG = "get_config";

    private static final String[] COLUMNS = new String[]{
            Config.KEY_ENABLED,
            Config.KEY_MAX_ANGLE_DEG,
            Config.KEY_GYRO_PCT,
            Config.KEY_LOG
    };

    @Override
    public boolean onCreate() {
        return true;
    }

    private Config readConfig() {
        Context ctx = getContext();
        Config c = new Config();
        if (ctx == null) return c;
        SharedPreferences sp = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        c.enabled = sp.getBoolean(Config.KEY_ENABLED, true);
        c.maxAngleDeg = Config.clampMaxAngle(sp.getInt(Config.KEY_MAX_ANGLE_DEG, Config.DEFAULT_MAX_ANGLE));
        c.gyroPct = Config.clampGyroPct(sp.getInt(Config.KEY_GYRO_PCT, Config.DEFAULT_GYRO_PCT));
        c.log = sp.getBoolean(Config.KEY_LOG, false);
        return c;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        if (method == null || METHOD_GET_CONFIG.equals(method)) {
            Config c = readConfig();
            out.putBoolean(Config.KEY_ENABLED, c.enabled);
            out.putInt(Config.KEY_MAX_ANGLE_DEG, c.maxAngleDeg);
            out.putInt(Config.KEY_GYRO_PCT, c.gyroPct);
            out.putBoolean(Config.KEY_LOG, c.log);
        }
        return out;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        Config c = readConfig();
        MatrixCursor mc = new MatrixCursor(COLUMNS, 1);
        mc.addRow(new Object[]{
                c.enabled ? 1 : 0,
                c.maxAngleDeg,
                c.gyroPct,
                c.log ? 1 : 0
        });
        return mc;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/vnd." + Config.AUTHORITY + ".config";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
