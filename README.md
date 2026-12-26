# LauncherAnimTuner — ColorOS 17 系统桌面 3D 陀螺仪启动动画

面向 **系统桌面 17.3.12（com.android.launcher）** 的 LSPosed / Xposed 模块。

只在「打开应用」动画上叠加 4×4 透视倾斜 + 陀螺仪姿态变化；不修改速度档位、动画时长、
弹簧参数、压力降级，也不碰关闭方向（保留 ColorOS 原版“投篮”抛物线动画）。

## 原理

- 每帧在桌面原有 2D `setMatrix` 之后，追加一次
  `SurfaceControl.Transaction.setTransformationMatrix4x4(sc, float[16])`，
  同时作用于窗口 leash（`transition-leash`）与图标层 leash（`iconViewSurface`）。
- 倾角 `rx = 4·p·(1-p) · maxAngle · shapeDir(图标纵向位置)`（p = 动画进度，p=0/1 自动归零）。
- 打开动画期间读取旋转矢量传感器，首帧记基准姿态，之后 `pitchΔ → +rx`、`rollΔ → +ry`，
  动画结束约 0.35s 后自动注销监听。
- 图标层与窗口层共用同一帧 progress，图标层 4×4 换算到与窗口层相同的屏幕空间变换
  （pivot = `M_icon⁻¹(窗口裁剪矩形中心)`，透视 `k = 1.2 / 窗口裁剪屏幕高度 × 图标层缩放`），
  避免两层交接时出现画面错位/叠影。
- 只处理打开方向：`startAppLaunchWindowAnim`、`SWIPE_BREAK_LAUNCH`（恢复图标位置
  `RectTransformHelper`）、`LAUNCH_FROM_RECENTS`（`quickstep.vc.h` 的 TaskView 中心）等；
  关闭 / 侧滑 / 手势返回不介入。

## 设置（应用内）

| 项 | 说明 |
|---|---|
| 启用 3D 透视倾斜 | 总开关（默认开） |
| 最大倾斜角度 | 0° ~ 60°，默认 45° |
| 陀螺仪灵敏度 | 0% ~ 200%，100% 基准，0% 关闭陀螺仪叠加 |
| 调试日志 | LSPosed 日志过滤 `LauncherAnimTuner` |

配置通过模块自带的 ContentProvider 提供给桌面进程，改动即时生效，无需重启桌面。

## 构建（Termux，无 Gradle）

依赖 `javac`、`d8`、`aapt2`、`zipalign`、`apksigner`，以及 Android SDK 的 `android.jar`
和 Xposed API 82 的 `api-82.jar`：

```sh
ANDROID_JAR=/path/to/android.jar XPOSED_API_JAR=/path/to/api-82.jar ./build_termux.sh
```

产物：`out/LauncherAnimTuner.apk`。首次构建会自动生成调试签名 `keystore.jks`（不入库）。

## 安装

1. 安装 APK，在 LSPosed / 其他 Xposed 框架中启用本模块，作用域勾选 **系统桌面**
   （`com.android.launcher`）。
2. 强行停止系统桌面或重启。
3. LSPosed 日志 TAG：`LauncherAnimTuner`。
