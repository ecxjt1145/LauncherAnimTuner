package dev.tbmcp.launcheranim;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/**
 * 陀螺仪姿态源（旋转矢量传感器）。
 *
 *  - 只在打开动画进行期间注册采样（SENSOR_DELAY_GAME），动画结束 350ms 后自动注销；
 *  - 动画开始后的第一帧采样记作基准姿态（pitch/roll），之后的姿态变化量（度）会叠加到
 *    Tilt3D 的 4x4 透视矩阵上：pitch 变化 → rotateX，roll 变化 → rotateY；
 *  - 传感器优先级：GAME_ROTATION_VECTOR（无磁力计干扰）→ ROTATION_VECTOR → GRAVITY → ACCELEROMETER。
 */
final class GyroTilt {
    private GyroTilt() {
    }

    private static final long IDLE_TIMEOUT_MS = 350L;
    /** 低通滤波系数：越大越跟手，越小越平滑 */
    private static final float LERP = 0.35f;

    private static SensorManager sSm;
    private static Sensor sSensor;
    private static boolean sInited;
    private static boolean sRegistered;

    private static boolean sHasBase;
    private static float sBasePitch;
    private static float sBaseRoll;
    private static volatile float sPitchDelta;
    private static volatile float sRollDelta;
    private static long sLastSeen;

    private static final float[] sRot = new float[9];
    private static final float[] sOri = new float[3];

    private static final Handler sHandler = new Handler(Looper.getMainLooper());
    private static final Runnable sIdle = new Runnable() {
        @Override
        public void run() {
            if (SystemClock.uptimeMillis() - sLastSeen >= IDLE_TIMEOUT_MS) {
                stop();
            }
        }
    };

    private static final SensorEventListener sListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            handle(event);
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
        }
    };

    /** 当前动画帧还活着 → 保活采样；会在第一帧建立基准姿态 */
    static void touch() {
        try {
            if (!Hook.isEnabled() || Hook.gyroPct() <= 0) {
                stop();
                return;
            }
            if (!ensureInit()) {
                return;
            }
            if (!sRegistered) {
                sHasBase = false;
                sPitchDelta = 0f;
                sRollDelta = 0f;
                sRegistered = sSm.registerListener(sListener, sSensor, SensorManager.SENSOR_DELAY_GAME);
                if (Hook.isLog()) {
                    Hook.log("GyroTilt: start sampling sensor=" + sSensor.getName()
                            + " type=" + sSensor.getType() + " registered=" + sRegistered);
                }
            }
            sLastSeen = SystemClock.uptimeMillis();
            sHandler.removeCallbacks(sIdle);
            sHandler.postDelayed(sIdle, IDLE_TIMEOUT_MS);
        } catch (Throwable t) {
            if (Hook.isLog()) {
                Hook.log("GyroTilt.touch err: " + t);
            }
        }
    }

    /** 动画结束后由 idle 定时器调用，注销监听并清零 */
    static void stop() {
        try {
            if (sRegistered && sSm != null) {
                sSm.unregisterListener(sListener);
                if (Hook.isLog()) {
                    Hook.log("GyroTilt: stop sampling");
                }
            }
        } catch (Throwable ignored) {
        }
        sRegistered = false;
        sHandler.removeCallbacks(sIdle);
        sHasBase = false;
        sPitchDelta = 0f;
        sRollDelta = 0f;
    }

    /** 相对动画开始基准的俯仰变化（度），用于 rotateX */
    static float pitchDeltaDeg() {
        return sPitchDelta;
    }

    /** 相对动画开始基准的左右变化（度），用于 rotateY */
    static float rollDeltaDeg() {
        return sRollDelta;
    }

    private static synchronized boolean ensureInit() {
        if (sInited) {
            return sSm != null && sSensor != null;
        }
        sInited = true;
        try {
            Context ctx = Hook.appContext();
            if (ctx == null) {
                ctx = AndroidAppHelper.currentApplication();
            }
            if (ctx == null) {
                return false;
            }
            sSm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
            if (sSm == null) {
                return false;
            }
            Sensor s = sSm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
            if (s == null) s = sSm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            if (s == null) s = sSm.getDefaultSensor(Sensor.TYPE_GRAVITY);
            if (s == null) s = sSm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            sSensor = s;
            if (Hook.isLog()) {
                Hook.log("GyroTilt: sensor=" + (s == null ? "null"
                        : s.getName() + " (type " + s.getType() + ")"));
            }
        } catch (Throwable t) {
            if (Hook.isLog()) {
                Hook.log("GyroTilt.ensureInit err: " + t);
            }
        }
        return sSm != null && sSensor != null;
    }

    private static void handle(SensorEvent event) {
        try {
            int type = event.sensor.getType();
            float pitch;
            float roll;
            if (type == Sensor.TYPE_GAME_ROTATION_VECTOR
                    || type == Sensor.TYPE_ROTATION_VECTOR) {
                SensorManager.getRotationMatrixFromVector(sRot, event.values);
                SensorManager.getOrientation(sRot, sOri);
                pitch = (float) Math.toDegrees(sOri[1]);
                roll = (float) Math.toDegrees(sOri[2]);
            } else {
                // 退路：重力/加速度计，靠重力分量估俯仰与左右倾角
                float ax = event.values[0];
                float ay = event.values[1];
                float az = event.values[2];
                double n = Math.sqrt(ax * ax + ay * ay + az * az);
                if (n < 0.5d) {
                    return;
                }
                pitch = (float) Math.toDegrees(Math.atan2(ay, az));
                roll = (float) Math.toDegrees(Math.atan2(-ax, Math.sqrt(ay * ay + az * az)));
            }
            if (!sHasBase) {
                sBasePitch = pitch;
                sBaseRoll = roll;
                sHasBase = true;
                if (Hook.isLog()) {
                    Hook.log("GyroTilt: base pitch=" + String.format("%.1f", pitch)
                            + " roll=" + String.format("%.1f", roll));
                }
                return;
            }
            float dp = normDeg(pitch - sBasePitch);
            float dr = normDeg(roll - sBaseRoll);
            sPitchDelta += (dp - sPitchDelta) * LERP;
            sRollDelta += (dr - sRollDelta) * LERP;
        } catch (Throwable t) {
            if (Hook.isLog()) {
                Hook.log("GyroTilt.handle err: " + t);
            }
        }
    }

    private static float normDeg(float d) {
        while (d > 180f) d -= 360f;
        while (d < -180f) d += 360f;
        return d;
    }
}
