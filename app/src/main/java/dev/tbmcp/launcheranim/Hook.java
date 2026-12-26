package dev.tbmcp.launcheranim;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 系统桌面 17.3.12 (com.android.launcher) —— 纯 3D 透视倾斜【启动】动画模块。
 *
 * 只保留一件事：打开应用动画期间，给窗口 leash / 图标层 leash 追加 4x4 透视旋转
 * （rotateX 由动画进度 + 图标纵向位置驱动，rotateY/rotateX 额外叠加陀螺仪姿态变化）。
 * 不再修改：速度档位 / 动画时长 / 弹簧参数 / 压力降级 / 关闭动画（保留原版“投篮”）。
 */
public final class Hook implements IXposedHookLoadPackage {
    private static final String TAG = "LauncherAnimTuner";
    private static final String PKG_LAUNCHER = "com.android.launcher";
    private static final String CLS_APP = "com.android.common.LauncherApplication";

    private static ClassLoader sClassLoader;
    private static Context sAppContext;
    private static volatile Config sConfig = new Config();
    private static volatile boolean sBootstrapped;
    private static volatile boolean sConfigLoaded;
    /** 注意：Hook 类在进程非常早期（zygote 特化阶段）就会初始化，不能在这里 new Handler。 */
    private static Handler sHandler;
    private static final Runnable sRetry = new Runnable() {
        @Override
        public void run() {
            if (sConfigLoaded || sAppContext == null || sHandler == null) {
                return;
            }
            if (!reloadConfig()) {
                sHandler.postDelayed(this, 1000L);
            }
        }
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!PKG_LAUNCHER.equals(lpparam.packageName)) {
            return;
        }
        sClassLoader = lpparam.classLoader;
        log("loaded in " + lpparam.packageName + " process=" + lpparam.processName);

        hookApplicationOnCreate();
        Tilt3D.hook(sClassLoader);
    }

    static Config config() {
        return sConfig;
    }

    static boolean isEnabled() {
        return sConfig.enabled;
    }

    static int maxAngleDeg() {
        return sConfig.maxAngleDeg;
    }

    static int gyroPct() {
        return sConfig.gyroPct;
    }

    static boolean isLog() {
        return sConfig.log;
    }

    static Context appContext() {
        return sAppContext;
    }

    private static void hookApplicationOnCreate() {
        try {
            XposedHelpers.findAndHookMethod(CLS_APP, sClassLoader, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Context ctx = AndroidAppHelper.currentApplication();
                    if (ctx == null && param.thisObject instanceof Context) {
                        ctx = (Context) param.thisObject;
                    }
                    bootstrap(ctx);
                }
            });
        } catch (Throwable t) {
            log("hook LauncherApplication.onCreate failed: " + t);
        }
    }

    private static synchronized void bootstrap(Context ctx) {
        if (sBootstrapped || ctx == null) {
            return;
        }
        sAppContext = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        sBootstrapped = true;
        sHandler = new Handler(Looper.getMainLooper());
        if (!reloadConfig()) {
            // 刚开机/刚安装时 ContentProvider 可能还不可用（作者应用的 stopped 状态），每秒重试
            sHandler.postDelayed(sRetry, 1000L);
        }
        try {
            sAppContext.getContentResolver().registerContentObserver(Config.URI, false,
                    new ContentObserver(new Handler(Looper.getMainLooper())) {
                        @Override
                        public void onChange(boolean selfChange) {
                            reloadConfig();
                            if (sConfig.log) {
                                log("config reloaded by content-observer");
                            }
                        }
                    });
        } catch (Throwable t) {
            log("register content observer failed: " + t);
        }
    }

    /** @return true = 成功从 ContentProvider 读到配置 */
    private static boolean reloadConfig() {
        Config c = new Config();
        boolean ok = false;
        try {
            Bundle b = sAppContext.getContentResolver().call(
                    Config.URI, ConfigProvider.METHOD_GET_CONFIG, null, null);
            if (b != null) {
                c.enabled = b.getBoolean(Config.KEY_ENABLED, true);
                c.maxAngleDeg = Config.clampMaxAngle(
                        b.getInt(Config.KEY_MAX_ANGLE_DEG, Config.DEFAULT_MAX_ANGLE));
                c.gyroPct = Config.clampGyroPct(
                        b.getInt(Config.KEY_GYRO_PCT, Config.DEFAULT_GYRO_PCT));
                c.log = b.getBoolean(Config.KEY_LOG, false);
                ok = true;
            } else {
                log("config provider returned null, using defaults");
            }
        } catch (Throwable t) {
            log("read config provider failed, using defaults: " + t);
        }
        sConfig = c;
        if (ok) {
            sConfigLoaded = true;
        }
        log("config: enabled=" + c.enabled
                + " maxAngleDeg=" + c.maxAngleDeg
                + " gyroPct=" + c.gyroPct
                + " log=" + c.log + " loaded=" + ok);
        return ok;
    }

    static void log(String msg) {
        XposedBridge.log(TAG + ": " + msg);
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
    }
}
