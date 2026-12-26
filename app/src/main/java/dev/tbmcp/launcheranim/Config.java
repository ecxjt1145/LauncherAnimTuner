package dev.tbmcp.launcheranim;

import android.net.Uri;

/** 模块配置（Activity / ContentProvider / Xposed Hook 共用） */
public final class Config {
    public static final String PREFS = "settings";
    public static final String AUTHORITY = "dev.tbmcp.launcheranim.config";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY + "/config");

    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_MAX_ANGLE_DEG = "max_angle_deg";
    public static final String KEY_GYRO_PCT = "gyro_pct";
    public static final String KEY_LOG = "log";

    /** 最大倾斜角度（°）默认 45；旧版被固定钳死在 36°。上限 60°。 */
    public static final int DEFAULT_MAX_ANGLE = 45;
    public static final int MAX_ANGLE_LIMIT = 60;
    /** 陀螺仪叠加灵敏度（%），0 = 关闭陀螺仪叠加 */
    public static final int DEFAULT_GYRO_PCT = 100;

    public boolean enabled = true;
    public int maxAngleDeg = DEFAULT_MAX_ANGLE;
    public int gyroPct = DEFAULT_GYRO_PCT;
    public boolean log = false;

    public static int clampMaxAngle(int deg) {
        if (deg < 0) return 0;
        return Math.min(deg, MAX_ANGLE_LIMIT);
    }

    public static int clampGyroPct(int pct) {
        if (pct < 0) return 0;
        return Math.min(pct, 200);
    }
}
