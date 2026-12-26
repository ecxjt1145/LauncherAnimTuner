package dev.tbmcp.launcheranim;

import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * 纯 3D 透视倾斜（仅应用【打开】动画）。
 *
 * 每帧在桌面原有 2D setMatrix 之后，追加一次
 *   SurfaceControl.Transaction.setTransformationMatrix4x4(sc, float[16])
 * 给窗口 leash / 图标层 leash 加带透视的 3D 旋转：
 *
 *   rx(progress) = 4·p·(1-p) · maxAngle · shapeDir(图标纵向位置)
 *   ry(progress) = 0
 *   rx += gyroPitchΔ · 陀螺仪灵敏度        （手机俯仰变化 → rotateX）
 *   ry += gyroRollΔ  · 陀螺仪灵敏度        （手机左右倾 → rotateY）
 *
 *   w = 1 + k·z（k = 1.2·perspective/height），靠近“近端”的一边放大。
 * 角度统一钳制在 ±maxAngle（设置里可调 0~60°，默认 45°，旧版固定 36°）。
 *
 * 关闭动画（startAppCloseWindowAnim / 手势返回等）完全不碰，保留 ColorOS 原版“投篮”抛物线。
 * 2D setMatrix 保留（位置/裁剪/圆角可见区正确），4x4 只做叠加，动画结束自动写回单位矩阵。
 */
final class Tilt3D {
    private Tilt3D() {
    }

    private static final float PERSPECTIVE = 1.0f;
    private static final long STATE_TTL_MS = 120L;

    private static final float[] IDENTITY = new float[]{
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
    };

    private static final Map<Matrix, State> sByMatrix =
            Collections.synchronizedMap(new WeakHashMap<Matrix, State>());
    private static final Map<Object, Boolean> sTilted =
            Collections.synchronizedMap(new WeakHashMap<Object, Boolean>());
    /** RectTransformHelper 构造时传入的 sourceRectF（17.3.12 实测是全屏矩形，仅作 fallback） */
    private static final Map<Object, RectF> sIconRect =
            Collections.synchronizedMap(new WeakHashMap<Object, RectF>());
    /** 正在执行 startAppLaunchWindowAnim 时图标 View 的中心（屏幕坐标），用于关联到随后构造的 helper */
    private static final ThreadLocal<float[]> sCurIcon = new ThreadLocal<float[]>();
    private static final Map<Object, float[]> sIconCenter =
            Collections.synchronizedMap(new WeakHashMap<Object, float[]>());
    /** TransformParams -> {dir, known?1:0, iconCy}：给图标层（IconLayerUpdater）复用同一方向 */
    private static final Map<Object, float[]> sParamsDir =
            Collections.synchronizedMap(new WeakHashMap<Object, float[]>());
    /** f.h 执行期间的 {fObj, params}，供 xi.q$b.i(f.e) 解析图标层状态 */
    private static final ThreadLocal<Object[]> sFState = new ThreadLocal<Object[]>();

    private static final ThreadLocal<State> sPending = new ThreadLocal<State>();
    private static final ThreadLocal<float[]> sLight = new ThreadLocal<float[]>();

    private static volatile Method sSet4x4;
    private static volatile Class<?> sQbClass;

    static final class State {
        float progress;
        float dir;
        float cx, cy, height;
        float iconCy;
        boolean known;
        boolean fromIcon; // true = 图标层（IconLayerUpdater f.d 裁剪矩形）
        Matrix layerMatrix; // 图标层的 2D 矩阵（用于把屏幕坐标换算回图标 buffer 坐标）
        long at;
    }

    /** 窗口层同一帧的屏幕空间几何：crop 中心在屏幕上的位置、crop 的屏幕高度 */
    private static volatile float sWinScreenCx = -1f;
    private static volatile float sWinScreenCy = -1f;
    private static volatile float sWinScreenH = -1f;

    /** 最近一次捕获的图标/任务卡纵向中心（屏幕坐标）+ 时间：给不走 startAppLaunchWindowAnim 的打开动画兜底
     *  （SWIPE_BREAK_LAUNCH、LAUNCH_FROM_RECENTS 等快速/打断启动） */
    private static volatile float sLastAnchorY = -1f;
    private static volatile long sLastAnchorAt;
    private static final long ANCHOR_FALLBACK_TTL_MS = 2500L;
    /** buildBreakOpenAnimation 期间 TaskViewSimulator 任务矩形的中心 Y（屏幕坐标） */
    private static final ThreadLocal<Float> sTmpAnchor = new ThreadLocal<Float>();

    /**
     * 窗口层（RectTransformHelper）最近一帧的 progress。
     * 17.3.12 的打开动画里，图标层与窗口层各自跑一条进度：图标层领先（例如 icon p=0.46 时 window p=0.30），
     * 两层在交接瞬间同时可见。若各自用各自的 progress 算倾角，两层角度不同 → 画面像两张卡片叠在一起。
     * 这里让图标层复用窗口层同一帧的 progress，保证交接时两层 4x4 完全一致（屏幕空间逐元素相同）。
     */
    private static volatile float sWinProgress = -1f;
    private static volatile long sWinAt;

    static void hook(ClassLoader cl) {
        try {
            Class<?> rth = XposedHelpers.findClassIfExists(
                    "com.android.quickstep.util.animation.RectTransformHelper", cl);
            Class<?> tp = XposedHelpers.findClassIfExists(
                    "com.android.quickstep.util.animation.RectTransformHelper$TransformParams", cl);
            Class<?> giC = XposedHelpers.findClassIfExists("gi.c", cl);
            Class<?> qCls = XposedHelpers.findClassIfExists("xi.q", cl);
            Class<?> niE = XposedHelpers.findClassIfExists("ni.e", cl);
            if (rth != null && tp != null && giC != null && qCls != null && niE != null) {
                Class<?> giCArr = Array.newInstance(giC, 0).getClass();
                XposedHelpers.findAndHookMethod(rth, "a",
                        tp, giCArr, int.class, qCls, niE, RectF.class, boolean.class, RectF.class, giC,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    register(param);
                                } catch (Throwable t) {
                                    if (Hook.isLog()) {
                                        Hook.log("Tilt3D.register err: " + t);
                                    }
                                }
                            }
                        });
                Hook.log("Tilt3D: RectTransformHelper.a hooked");

                // 构造时抓 sourceRectF（17.3.12 大多用 2 参构造 (RectF, AnimationType)，
                // 少数用 3 参 (RectF sourceRectF, RectF realWindowRectF, AnimationType)）。
                Class<?> animType = XposedHelpers.findClassIfExists(
                        "com.oplus.animation.core.controller.AnimationType", cl);
                if (animType != null) {
                    XposedHelpers.findAndHookConstructor(rth, RectF.class, animType,
                            new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    Object r = param.args[0];
                                    if (r instanceof RectF) {
                                        sIconRect.put(param.thisObject, new RectF((RectF) r));
                                        float[] ic = sCurIcon.get();
                                        if (ic == null) {
                                            ic = fallbackAnchor(param.args[1]);
                                        }
                                        if (ic != null) {
                                            sIconCenter.put(param.thisObject, ic);
                                        }
                                        if (Hook.isLog()) {
                                            Hook.log("Tilt3D: ctor2 sourceRect=" + r
                                                    + " iconCenter=" + (ic == null ? "null" : ic[1])
                                                    + " type=" + param.args[1]);
                                        }
                                    }
                                }
                            });
                    XposedHelpers.findAndHookConstructor(rth, RectF.class, RectF.class, animType,
                            new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    Object r = param.args[0];
                                    if (r instanceof RectF) {
                                        sIconRect.put(param.thisObject, new RectF((RectF) r));
                                        float[] ic = sCurIcon.get();
                                        if (ic == null) {
                                            ic = fallbackAnchor(param.args[2]);
                                        }
                                        if (ic != null) {
                                            sIconCenter.put(param.thisObject, ic);
                                        }
                                        if (Hook.isLog()) {
                                            Hook.log("Tilt3D: ctor3 sourceRect=" + r
                                                    + " windowRect=" + param.args[1]
                                                    + " iconCenter=" + (ic == null ? "null" : ic[1])
                                                    + " type=" + param.args[2]);
                                        }
                                    }
                                }
                            });
                    Hook.log("Tilt3D: RectTransformHelper constructors hooked");
                } else {
                    Hook.log("Tilt3D: AnimationType class not found; icon rect fallback to field a");
                }

                // 图标位置：只 hook startAppLaunchWindowAnim（打开方向）。
                // 不 hook startAppCloseWindowAnim → 关闭动画拿不到图标中心 → register() 直接跳过，
                // 原版“投篮”抛物线动画完全不受影响。
                try {
                    Class<?> transHelper = XposedHelpers.findClass(
                            "com.android.launcher3.anim.OplusLauncherAppTransitionHelper", cl);
                    Class<?> giE = XposedHelpers.findClass("gi.e", cl);
                    Class<?> l0 = XposedHelpers.findClass("ma.l0", cl);
                    Class<?> siA = XposedHelpers.findClass("si.a", cl);
                    XposedHelpers.findAndHookMethod(transHelper, "startAppLaunchWindowAnim",
                            View.class, giE, Rect.class, boolean.class, l0, siA, int.class, String.class,
                            new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) {
                                    captureIcon((View) param.args[0]);
                                }

                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    sCurIcon.remove();
                                }
                            });
                    Hook.log("Tilt3D: startAppLaunchWindowAnim hooked (open-only icon position)");
                } catch (Throwable t) {
                    Hook.log("Tilt3D: hook launch window anim failed: " + t);
                }
            } else {
                Hook.log("Tilt3D: RectTransformHelper classes missing, skip");
            }
        } catch (Throwable t) {
            Hook.log("Tilt3D: hook RectTransformHelper.a failed: " + t);
        }

        // AppLaunchAnimUtil 轻量路径：onUpdate(progress) 内部调用 xi.q$b.i(Matrix)
        // 只处理 $isOpen == true 的打开动画
        try {
            Class<?> light1 = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.anim.light.AppLaunchAnimUtil$getLightWindowAnimation$1", cl);
            if (light1 != null) {
                XposedHelpers.findAndHookMethod(light1, "onUpdate", float.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (!Hook.isEnabled()) {
                                sLight.remove();
                                return;
                            }
                            boolean isOpen = XposedHelpers.getBooleanField(param.thisObject, "$isOpen");
                            if (!isOpen) {
                                sLight.remove();
                                return;
                            }
                            float progress = ((Float) param.args[0]).floatValue();
                            float iconY = XposedHelpers.getFloatField(param.thisObject, "$centerY");
                            sLight.set(new float[]{progress, iconY});
                            GyroTilt.touch();
                        } catch (Throwable t) {
                            sLight.remove();
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        sLight.remove();
                    }
                });
                Hook.log("Tilt3D: AppLaunchAnimUtil$getLightWindowAnimation$1.onUpdate hooked");
            }
        } catch (Throwable t) {
            Hook.log("Tilt3D: hook light onUpdate failed: " + t);
        }

        // 图标层（IconLayerUpdater = com.android.quickstep.util.animation.f）：
        // 图标层也会对图标表面（FloatingIconView leash）调用 xi.q$b.i(f.e)，
        // 这里在 f.h 前记录 {f, params}，等 xi.q$b.i(f.e) 时按 f.d 生成并绑定 State。
        try {
            Class<?> fu = XposedHelpers.findClassIfExists(
                    "com.android.quickstep.util.animation.f", cl);
            Class<?> tp = XposedHelpers.findClassIfExists(
                    "com.android.quickstep.util.animation.RectTransformHelper$TransformParams", cl);
            Class<?> rot = XposedHelpers.findClassIfExists(
                    "com.oplus.animation.core.util.RotationAnimUtil$RotationDirection", cl);
            Class<?> xiq = XposedHelpers.findClassIfExists("xi.q", cl);
            Class<?> scCls = XposedHelpers.findClassIfExists("android.view.SurfaceControl", cl);
            if (fu != null && tp != null && rot != null && xiq != null && scCls != null) {
                XposedHelpers.findAndHookMethod(fu, "h", tp, boolean.class, RectF.class,
                        scCls, xiq, boolean.class, Matrix.class, rot, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                sFState.set(new Object[]{param.thisObject, param.args[0]});
                            }

                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                sFState.remove();
                            }
                        });
                Hook.log("Tilt3D: IconLayerUpdater f.h hooked");
            } else {
                Hook.log("Tilt3D: f.h classes missing, skip (f=" + fu + " tp=" + tp + " rot=" + rot + ")");
            }
        } catch (Throwable t) {
            Hook.log("Tilt3D: hook f.h failed: " + t);
        }

        // xi.q$b.i(Matrix) -> 原 setMatrix 之后追加 4x4 tilt
        try {
            Class<?> qb = XposedHelpers.findClassIfExists("xi.q$b", cl);
            if (qb == null) {
                Hook.log("Tilt3D: xi.q$b not found");
                return;
            }
            sQbClass = qb;
            sSet4x4 = XposedHelpers.findMethodExact(qb, "j", float[].class);
            XposedHelpers.findAndHookMethod(qb, "i", Matrix.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        sPending.set(resolve(param.args[0]));
                    } catch (Throwable t) {
                        sPending.remove();
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        apply4x4(param);
                    } catch (Throwable t) {
                        if (Hook.isLog()) {
                            Hook.log("Tilt3D.apply4x4 err: " + t);
                        }
                    } finally {
                        sPending.remove();
                    }
                }
            });
            Hook.log("Tilt3D: xi.q$b.i(Matrix) hooked (4x4 tilt after setMatrix)");
        } catch (Throwable t) {
            Hook.log("Tilt3D: hook xi.q$b.i failed: " + t);
        }

        hookExtraAnchors(cl);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float shapeDir(float dir) {
        float mag = Math.min(Math.abs(dir), 1f) * 0.5f + 0.5f;
        return dir <= 0f ? -mag : mag;
    }

    // ---------------------------------------------------------------- state

    /**
     * RectTransformHelper.a 每帧结束时记录：
     *   progress = TransformParams.l（17.3.12 的 progress 字段）
     *   dir      = 图标中心相对屏幕中心的归一化纵坐标（-1 顶 .. 1 底）
     * 绑定到 helper.d（Matrix 对象），供 xi.q$b.i(Matrix) 识别。
     */
    private static void captureIcon(View v) {
        if (v == null) {
            sCurIcon.remove();
            return;
        }
        try {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            int w = v.getWidth();
            int h = v.getHeight();
            float cx = loc[0] + w / 2f;
            float cy = loc[1] + h / 2f;
            sCurIcon.set(new float[]{cx, cy});
            sLastAnchorY = cy;
            sLastAnchorAt = SystemClock.uptimeMillis();
            if (Hook.isLog()) {
                Hook.log("Tilt3D: captureIcon view=" + v.getClass().getSimpleName()
                        + " loc=" + loc[0] + "," + loc[1] + " size=" + w + "x" + h
                        + " centerY=" + cy);
            }
        } catch (Throwable t) {
            sCurIcon.remove();
        }
    }

    /** AnimationType.isOpenAnim 私有字段（失败时按枚举名兜底） */
    private static boolean isOpenAnim(Object type) {
        if (type == null) {
            return false;
        }
        try {
            return XposedHelpers.getBooleanField(type, "isOpenAnim");
        } catch (Throwable t) {
            String s = String.valueOf(type);
            return s.contains("LAUNCH") || s.equals("RESIDENT_REMOTE");
        }
    }

    /**
     * 打开动画没走 startAppLaunchWindowAnim 时的锚点兜底：
     *  - SWIPE_BREAK_LAUNCH（打断上滑/快速再启动）：buildBreakOpenAnimation 里 TaskViewSimulator 的任务矩形中心；
     *  - LAUNCH_FROM_RECENTS（最近任务点开）：vc.h 抓到的 TaskView 中心；
     *  - 其它打开类型：最近一次捕获的图标中心（2.5s 内）。
     */
    private static float[] fallbackAnchor(Object animType) {
        String nm = String.valueOf(animType);
        // AnimationType.isOpenAnim 为 true 的都是打开类型；SWIPE_BREAK_LAUNCH 的枚举标志是 false，
        // 但它是「上滑返回途中打断、应用重新铺满」的打开方向动画，也要倾斜。
        boolean open = isOpenAnim(animType) || "SWIPE_BREAK_LAUNCH".equals(nm);
        if (!open) {
            return null; // 关闭/侧滑方向一律不碰（保留原版“投篮”）
        }
        Float t = sTmpAnchor.get();
        if (t != null && t > 0f) {
            if (Hook.isLog()) {
                Hook.log("Tilt3D: fallbackAnchor(" + nm + ") from breakLaunch cy=" + t);
            }
            return new float[]{0f, t};
        }
        if (sLastAnchorY > 0f
                && SystemClock.uptimeMillis() - sLastAnchorAt <= ANCHOR_FALLBACK_TTL_MS) {
            if (Hook.isLog()) {
                Hook.log("Tilt3D: fallbackAnchor(" + nm + ") from lastIcon cy=" + sLastAnchorY);
            }
            return new float[]{0f, sLastAnchorY};
        }
        return null;
    }

    /**
     * 额外锚点来源（只用于打开类型）：
     *  1) SwipeBreakLaunchAnimCreator$Companion.buildBreakOpenAnimation(params) → TaskViewSimulator 任务矩形中心
     *  2) com.android.quickstep.vc.h(RecentsView, View, gi.c[]) → TaskView 屏幕中心（最近任务启动）
     */
    private static void hookExtraAnchors(ClassLoader cl) {
        try {
            Class<?> sb = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.anim.engine.creator.SwipeBreakLaunchAnimCreator$Companion", cl);
            Class<?> params = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.anim.engine.factory.SwipeBreakLaunchAnimRunner$Params", cl);
            if (sb != null && params != null) {
                XposedHelpers.findAndHookMethod(sb, "buildBreakOpenAnimation", params,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    Object sim = XposedHelpers.callMethod(param.args[0], "getTaskViewSimulator");
                                    // TaskViewSimulator.d（RectF）= 经矩阵映射后的屏幕矩形；退回 c（Rect）
                                    float cy = -1f;
                                    Object rf = XposedHelpers.getObjectField(sim, "d");
                                    if (rf instanceof RectF && !((RectF) rf).isEmpty()) {
                                        cy = ((RectF) rf).centerY();
                                    } else {
                                        Object r = XposedHelpers.getObjectField(sim, "c");
                                        if (r instanceof Rect && !((Rect) r).isEmpty()) {
                                            cy = ((Rect) r).exactCenterY();
                                        }
                                    }
                                    if (cy > 0f) {
                                        sTmpAnchor.set(cy);
                                        sLastAnchorY = cy;
                                        sLastAnchorAt = SystemClock.uptimeMillis();
                                        if (Hook.isLog()) {
                                            Hook.log("Tilt3D: breakLaunch anchor cy=" + cy
                                                    + " d=" + rf);
                                        }
                                    }
                                } catch (Throwable t) {
                                    if (Hook.isLog()) {
                                        Hook.log("Tilt3D: breakLaunch anchor err " + t);
                                    }
                                }
                            }

                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                sTmpAnchor.remove();
                            }
                        });
                Hook.log("Tilt3D: SwipeBreakLaunchAnimCreator.buildBreakOpenAnimation hooked");
            }
        } catch (Throwable t) {
            Hook.log("Tilt3D: hook SwipeBreakLaunch failed: " + t);
        }

        try {
            Class<?> vc = XposedHelpers.findClassIfExists("com.android.quickstep.vc", cl);
            Class<?> recentsView = XposedHelpers.findClassIfExists(
                    "com.android.quickstep.views.RecentsView", cl);
            Class<?> giC = XposedHelpers.findClassIfExists("gi.c", cl);
            if (vc != null && recentsView != null && giC != null) {
                Class<?> giCArr = Array.newInstance(giC, 0).getClass();
                XposedHelpers.findAndHookMethod(vc, "h", recentsView, View.class, giCArr,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    Object res = param.getResult();
                                    if (res instanceof View) {
                                        int[] loc = new int[2];
                                        ((View) res).getLocationOnScreen(loc);
                                        float cy = loc[1] + ((View) res).getHeight() / 2f;
                                        if (cy > 0f) {
                                            sLastAnchorY = cy;
                                            sLastAnchorAt = SystemClock.uptimeMillis();
                                            if (Hook.isLog()) {
                                                Hook.log("Tilt3D: recents TaskView anchor cy=" + cy);
                                            }
                                        }
                                    }
                                } catch (Throwable t) {
                                    if (Hook.isLog()) {
                                        Hook.log("Tilt3D: recents anchor err " + t);
                                    }
                                }
                            }
                        });
                Hook.log("Tilt3D: quickstep.vc.h(TaskView) hooked");
            }
        } catch (Throwable t) {
            Hook.log("Tilt3D: hook quickstep.vc.h failed: " + t);
        }
    }

    private static void register(XC_MethodHook.MethodHookParam param) {
        if (!Hook.isEnabled()) {
            return;
        }
        Object helper = param.thisObject;
        Object params = param.args[0];
        if (params == null) {
            return;
        }
        try {
            if (XposedHelpers.getBooleanField(params, "D")) {
                return; // isTaskView：recents 任务卡不倾斜
            }
        } catch (Throwable ignored) {
        }
        float progress;
        try {
            progress = XposedHelpers.getFloatField(params, "l");
        } catch (Throwable t) {
            return;
        }

        // 只有 startAppLaunchWindowAnim 抓过图标的【打开】动画才有 sIconCenter；
        // 关闭动画没有绑定 → 直接跳过（保留原版投篮）。
        float[] ic = sIconCenter.get(helper);
        if (ic == null || !(ic[1] > 0f)) {
            return;
        }
        float iconCy = ic[1];

        android.util.DisplayMetrics dm = android.content.res.Resources.getSystem().getDisplayMetrics();
        if (dm == null || dm.heightPixels <= 0 || dm.widthPixels <= 0) {
            return;
        }
        float h = dm.heightPixels;
        float w = dm.widthPixels;
        float dir = clamp((iconCy / h) * 2f - 1f, -1f, 1f);

        // 4x4 的旋转中心/透视高度必须用「窗口当前这一帧的裁剪矩形」RectTransformHelper.c，
        // 而不是全屏矩形——参考成品 zuyqaSetMatrix 也是用 mClipRect（空时回退窗口矩形）：
        // 交接时窗口的裁剪矩形 == 图标层的裁剪矩形 → 两层得到逐元素相同的 4x4，画面才不会错位叠影。
        float cx = w / 2f;
        float cy = h / 2f;
        float height = h;
        try {
            Object cropObj = XposedHelpers.getObjectField(helper, "c");
            if (cropObj instanceof Rect) {
                Rect crop = (Rect) cropObj;
                if (!crop.isEmpty() && crop.height() > 0) {
                    cx = crop.exactCenterX();
                    cy = crop.exactCenterY();
                    height = crop.height();
                }
            }
        } catch (Throwable ignored) {
        }

        Object m = XposedHelpers.getObjectField(helper, "d");
        if (!(m instanceof Matrix)) {
            return;
        }
        State st = new State();
        st.progress = progress;
        st.dir = dir;
        st.iconCy = iconCy;
        st.known = true;
        st.cx = cx;
        st.cy = cy;
        st.height = height;
        st.at = SystemClock.uptimeMillis();
        sByMatrix.put((Matrix) m, st);
        sParamsDir.put(params, new float[]{dir, 1f, iconCy});
        sWinProgress = progress;
        sWinAt = st.at;
        try {
            Object mo = XposedHelpers.getObjectField(helper, "d");
            if (mo instanceof Matrix) {
                float[] v = new float[9];
                ((Matrix) mo).getValues(v);
                float sx = v[0] * st.cx + v[1] * st.cy + v[2];
                float sy = v[3] * st.cx + v[4] * st.cy + v[5];
                float det = Math.abs(v[0] * v[4] - v[1] * v[3]);
                float sc = (float) Math.sqrt(det);
                if (sc > 1e-4f) {
                    sWinScreenCx = sx;
                    sWinScreenCy = sy;
                    sWinScreenH = st.height * sc;
                }
            }
        } catch (Throwable ignored) {
        }

        // 打开动画正在跑 → 让陀螺仪采样保活（第一帧记基准姿态）
        GyroTilt.touch();
    }

    private static State resolve(Object matrix) {
        if (!Hook.isEnabled() || !(matrix instanceof Matrix)) {
            return null;
        }
        State st = sByMatrix.get(matrix);
        if (st != null) {
            if (SystemClock.uptimeMillis() - st.at <= STATE_TTL_MS) {
                return st;
            }
            return null;
        }
        Object[] fs = sFState.get();
        if (fs != null) {
            try {
                Object fObj = fs[0];
                Object fMatrix = XposedHelpers.getObjectField(fObj, "e");
                if (fMatrix == matrix) {
                    Object params = fs[1];
                    float[] pd = params == null ? null : sParamsDir.get(params);
                    Rect crop = (Rect) XposedHelpers.getObjectField(fObj, "d");
                    if (pd != null && crop != null && !crop.isEmpty()) {
                        State s = new State();
                        s.progress = XposedHelpers.getFloatField(params, "l");
                        s.dir = pd[0];
                        s.known = pd[1] > 0.5f;
                        s.iconCy = pd[2];
                        s.cx = crop.exactCenterX();
                        s.cy = crop.exactCenterY();
                        s.height = crop.height();
                        s.fromIcon = true;
                        s.layerMatrix = (Matrix) matrix;
                        s.at = SystemClock.uptimeMillis();
                        return s;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        float[] light = sLight.get();
        if (light != null) {
            // 轻量路径：屏幕全屏矩形 (0,0,w,h)，方向由 onUpdate 的 $centerY 推算
            android.util.DisplayMetrics dm = android.content.res.Resources.getSystem().getDisplayMetrics();
            if (dm == null || dm.heightPixels <= 0) {
                return null;
            }
            State s = new State();
            s.progress = light[0];
            s.dir = clamp((light[1] / dm.heightPixels) * 2f - 1f, -1f, 1f);
            s.known = light[1] > 0f;
            s.iconCy = light[1];
            s.cx = dm.widthPixels / 2f;
            s.cy = dm.heightPixels / 2f;
            s.height = dm.heightPixels;
            s.at = SystemClock.uptimeMillis();
            return s;
        }
        return null;
    }

    // ----------------------------------------------------------------- 4x4

    private static void apply4x4(XC_MethodHook.MethodHookParam param) {
        Object qb = param.thisObject;
        Object sc = XposedHelpers.getObjectField(qb, "a");
        if (sc == null) {
            return;
        }
        State st = sPending.get();
        boolean want = Hook.isEnabled() && st != null
                && (SystemClock.uptimeMillis() - st.at <= STATE_TTL_MS);
        boolean wasTilted = sTilted.remove(sc) != null;
        if (!want) {
            if (wasTilted) {
                set4x4(qb, IDENTITY);
                if (Hook.isLog()) {
                    Hook.log("Tilt3D: reset identity");
                }
            }
            return;
        }

        float maxRad = (float) Math.toRadians(Hook.maxAngleDeg());
        float rawP = st.progress;
        // 图标层：与窗口层同一帧对齐 progress，避免交接时两层倾角不同（两个画面叠在一起）
        if (st.fromIcon && sWinProgress >= 0f
                && (st.at - sWinAt) <= 60L && (sWinAt - st.at) <= 60L) {
            rawP = sWinProgress;
        }
        float p = clamp(rawP, 0f, 1f);
        // 动画包络：p=0.5 时为 1，p=0 / p=1 时为 0（起点、终点都自动回正）
        // p≈0/1 时直接归零，避免进度浮点 0.999 残留零点几度的倾斜
        float env = (p <= 0.001f || p >= 0.999f) ? 0f : 4f * p * (1f - p);
        // 基准动画倾角：p=0.5 时达到 maxAngle（图标在最顶/最底时 shapeDir=±1）
        float rx = st.known ? env * maxRad * shapeDir(st.dir) : 0f;
        float ry = 0f;

        // 陀螺仪姿态叠加：相对动画起始帧的姿态变化（同样乘包络，动画结束归零）
        int gyroPct = Hook.gyroPct();
        if (gyroPct > 0) {
            float gain = gyroPct / 100f * env;
            rx += (float) Math.toRadians(GyroTilt.pitchDeltaDeg() * gain);
            ry += (float) Math.toRadians(GyroTilt.rollDeltaDeg() * gain);
        }
        rx = clamp(rx, -maxRad, maxRad);
        ry = clamp(ry, -maxRad, maxRad);

        if (Math.abs(rx) < 1e-5f && Math.abs(ry) < 1e-5f) {
            set4x4(qb, IDENTITY);
            sTilted.put(sc, Boolean.TRUE);
            return;
        }

        float k = (PERSPECTIVE * 1.2f) / st.height;
        float pivX = st.cx;
        float pivY = st.cy;

        // 图标层：换算成与窗口层完全相同的「屏幕空间变换」（同一旋转中心、同一透视强度）。
        // 图标层的 4x4 作用在它自己的 buffer 坐标里，再由它的 2D 矩阵映射到屏幕：
        //   - 旋转中心：把窗口 crop 中心的屏幕坐标经图标层 2D 矩阵的逆变换映射回图标 buffer 坐标；
        //   - 透视强度：k_buf = (1.2 / 窗口 crop 屏幕高度) * 图标层 2D 缩放。
        // 这样交接时两层在同一屏幕上做同一件事，不会出现「两张卡片角度/梯形不一致」。
        if (st.fromIcon && st.layerMatrix != null
                && sWinScreenH > 0f && sWinScreenCx >= 0f
                && Math.abs(st.at - sWinAt) <= 60L) {
            try {
                float[] v = new float[9];
                st.layerMatrix.getValues(v);
                float det = Math.abs(v[0] * v[4] - v[1] * v[3]);
                float hIcon = (float) Math.sqrt(det);
                Matrix inv = new Matrix();
                if (hIcon > 1e-4f && st.layerMatrix.invert(inv)) {
                    float[] pt = new float[]{sWinScreenCx, sWinScreenCy};
                    inv.mapPoints(pt);
                    pivX = pt[0];
                    pivY = pt[1];
                    k = (PERSPECTIVE * 1.2f / sWinScreenH) * hIcon;
                }
            } catch (Throwable ignored) {
            }
        }

        float[] m = buildMatrix(rx, ry, pivX, pivY, k);
        set4x4(qb, m);
        sTilted.put(sc, Boolean.TRUE);

        if (Hook.isLog()) {
            String sname = "?";
            try {
                sname = String.valueOf(XposedHelpers.callMethod(sc, "getName"));
            } catch (Throwable ignored) {
            }
            Hook.log("Tilt3D: tilt p=" + String.format("%.2f", p)
                    + (st.fromIcon ? "(icon)" : "")
                    + " iconY=" + String.format("%.0f", st.iconCy)
                    + " dir=" + String.format("%.2f", st.dir)
                    + " rx=" + String.format("%.1f", Math.toDegrees(rx)) + "deg"
                    + " ry=" + String.format("%.1f", Math.toDegrees(ry)) + "deg"
                    + " gyro=" + String.format("%.1f", GyroTilt.pitchDeltaDeg())
                    + "/" + String.format("%.1f", GyroTilt.rollDeltaDeg())
                    + " rect=" + String.format("%.0f", st.cx) + "," + String.format("%.0f", st.cy)
                    + "," + String.format("%.0f", st.height)
                    + " piv=" + String.format("%.0f", pivX) + "," + String.format("%.0f", pivY)
                    + " k=" + String.format("%.4f", k)
                    + " sc=" + sname);
        }
    }

    /**
     * 行主序 4x4：M = T(cx,cy) · P(k) · Rx(rx) · Ry(ry) · T(-cx,-cy)
     *   P: w' = w + k·z（透视）
     * rx 只有时与参考成品 ZuyqaWindowTilt 的矩阵逐元素一致。
     */
    private static float[] buildMatrix(float rx, float ry, float cx, float cy, float k) {
        float cosX = (float) Math.cos(rx);
        float sinX = (float) Math.sin(rx);
        float cosY = (float) Math.cos(ry);
        float sinY = (float) Math.sin(ry);

        float[] mRx = new float[]{
                1f, 0f, 0f, 0f,
                0f, cosX, -sinX, 0f,
                0f, sinX, cosX, 0f,
                0f, 0f, 0f, 1f
        };
        float[] mRy = new float[]{
                cosY, 0f, sinY, 0f,
                0f, 1f, 0f, 0f,
                -sinY, 0f, cosY, 0f,
                0f, 0f, 0f, 1f
        };
        float[] mP = new float[]{
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, k, 1f
        };
        float[] mT = new float[]{
                1f, 0f, 0f, cx,
                0f, 1f, 0f, cy,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f
        };
        float[] mTi = new float[]{
                1f, 0f, 0f, -cx,
                0f, 1f, 0f, -cy,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f
        };
        float[] r = mul4(mRx, mRy);
        r = mul4(mP, r);
        r = mul4(r, mTi);
        r = mul4(mT, r);
        return r;
    }

    private static float[] mul4(float[] a, float[] b) {
        float[] r = new float[16];
        for (int i = 0; i < 4; i++) {
            int ai = i * 4;
            for (int j = 0; j < 4; j++) {
                float s = 0f;
                for (int x = 0; x < 4; x++) {
                    s += a[ai + x] * b[x * 4 + j];
                }
                r[ai + j] = s;
            }
        }
        return r;
    }

    private static void set4x4(Object qb, float[] arr) {
        try {
            Method m = sSet4x4;
            if (m == null) {
                return;
            }
            m.invoke(qb, new Object[]{arr});
        } catch (Throwable t) {
            if (Hook.isLog()) {
                Hook.log("Tilt3D.set4x4 err: " + t);
            }
        }
    }
}
