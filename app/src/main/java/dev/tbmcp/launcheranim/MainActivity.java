package dev.tbmcp.launcheranim;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.Locale;

/** 极简配置界面；所有配置写入模块自身 SharedPreferences，由 ConfigProvider 提供给 Hook 进程。 */
public final class MainActivity extends Activity {
    private static final int COLOR_PRIMARY = 0xFF1B5E20;
    private static final int COLOR_HINT = 0xFF616161;

    private SharedPreferences mPrefs;
    private CheckBox mCbEnabled;
    private SeekBar mAngleBar;
    private TextView mAngleLabel;
    private SeekBar mGyroBar;
    private TextView mGyroLabel;
    private CheckBox mCbLog;
    private TextView mStatus;
    private boolean mLoading;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mPrefs = getSharedPreferences(Config.PREFS, MODE_PRIVATE);
        setContentView(buildUi());
        loadValues();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("3D 陀螺仪启动动画");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
        title.setTextColor(COLOR_PRIMARY);
        title.setPadding(0, 0, 0, dp(8));
        root.addView(title);

        root.addView(hint("目标应用：com.android.launcher（系统桌面 17.3.12）\n"
                + "仅保留：打开应用动画的 4x4 透视倾斜 + 陀螺仪姿态叠加。\n"
                + "不再修改速度档位 / 动画时长 / 弹簧参数 / 关闭动画（保留原版“投篮”抛物线）。\n"
                + "在 LSPosed 中启用本模块并勾选“系统桌面”，Xposed 日志 TAG：LauncherAnimTuner"));

        root.addView(section("1. 开关"));
        mCbEnabled = new CheckBox(this);
        mCbEnabled.setText("启用 3D 透视倾斜（仅应用打开动画）");
        mCbEnabled.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        mCbEnabled.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                save();
            }
        });
        root.addView(mCbEnabled);
        root.addView(hint("每帧在正常 2D setMatrix 之后追加 SurfaceControl.Transaction"
                + ".setTransformationMatrix4x4，只作用于打开的窗口与图标层；"
                + "关闭回桌面、手势返回等保持系统原样。"));

        root.addView(section("2. 卡片倾斜角度上限"));
        mAngleLabel = new TextView(this);
        mAngleLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        mAngleLabel.setTextColor(0xFF212121);
        root.addView(mAngleLabel);
        mAngleBar = new SeekBar(this);
        mAngleBar.setMax(Config.MAX_ANGLE_LIMIT); // 0° ~ 60°
        mAngleBar.setPadding(0, dp(8), 0, dp(8));
        mAngleBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                updateAngleLabel(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                save();
            }
        });
        root.addView(mAngleBar);
        root.addView(hint("0° ~ 60°，默认 45°。旧版把上限固定钳在 36°，现在上限提高并可自由调节。\n"
                + "倾角 = 4·p·(1-p) · 最大倾角 · shapeDir(图标纵向位置)：\n"
                + "p=0.5 时达到峰值；图标越靠屏幕顶/底越接近上限，越靠中间越小（最小 50%）。\n"
                + "设为 0° 时动画倾斜消失，只剩陀螺仪叠加。"));

        root.addView(section("3. 陀螺仪叠加"));
        mGyroLabel = new TextView(this);
        mGyroLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        mGyroLabel.setTextColor(0xFF212121);
        root.addView(mGyroLabel);
        mGyroBar = new SeekBar(this);
        mGyroBar.setMax(200); // 0% ~ 200%
        mGyroBar.setPadding(0, dp(8), 0, dp(8));
        mGyroBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                updateGyroLabel(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                save();
            }
        });
        root.addView(mGyroBar);
        root.addView(hint("0% ~ 200%，100% 为基准，0% 关闭陀螺仪叠加。\n"
                + "打开动画期间读取旋转矢量传感器（GAME_ROTATION_VECTOR → ROTATION_VECTOR → "
                + "GRAVITY → ACCELEROMETER）：\n"
                + "相对动画起始帧的姿态变化，pitch 变化 → 叠加 rotateX，roll 变化 → 叠加 rotateY，\n"
                + "最终角度仍钳制在“最大倾斜角度”以内。动画结束约 0.35 秒后自动注销传感器。"));

        root.addView(section("4. 其它"));
        mCbLog = new CheckBox(this);
        mCbLog.setText("输出调试日志（LSPosed 日志过滤 LauncherAnimTuner）");
        mCbLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        mCbLog.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                save();
            }
        });
        root.addView(mCbLog);

        mStatus = new TextView(this);
        mStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        mStatus.setTextColor(COLOR_PRIMARY);
        mStatus.setPadding(0, dp(16), 0, 0);
        root.addView(mStatus);

        return scroll;
    }

    private void loadValues() {
        mLoading = true;
        mCbEnabled.setChecked(mPrefs.getBoolean(Config.KEY_ENABLED, true));
        int angle = Config.clampMaxAngle(
                mPrefs.getInt(Config.KEY_MAX_ANGLE_DEG, Config.DEFAULT_MAX_ANGLE));
        mAngleBar.setProgress(angle);
        updateAngleLabel(angle);
        int gyro = Config.clampGyroPct(
                mPrefs.getInt(Config.KEY_GYRO_PCT, Config.DEFAULT_GYRO_PCT));
        mGyroBar.setProgress(gyro);
        updateGyroLabel(gyro);
        mCbLog.setChecked(mPrefs.getBoolean(Config.KEY_LOG, false));
        mLoading = false;
        refreshStatus();
    }

    private void updateAngleLabel(int deg) {
        mAngleLabel.setText(String.format(Locale.US, "最大倾斜角度：%d°", deg));
    }

    private void updateGyroLabel(int pct) {
        mGyroLabel.setText(String.format(Locale.US, "陀螺仪灵敏度：%d%%", pct));
    }

    private void save() {
        if (mLoading) return;
        boolean enabled = mCbEnabled.isChecked();
        int angle = Config.clampMaxAngle(mAngleBar.getProgress());
        int gyro = Config.clampGyroPct(mGyroBar.getProgress());
        boolean log = mCbLog.isChecked();
        mPrefs.edit()
                .putBoolean(Config.KEY_ENABLED, enabled)
                .putInt(Config.KEY_MAX_ANGLE_DEG, angle)
                .putInt(Config.KEY_GYRO_PCT, gyro)
                .putBoolean(Config.KEY_LOG, log)
                .apply();
        try {
            getContentResolver().notifyChange(Config.URI, null);
        } catch (Throwable ignored) {
        }
        refreshStatus();
    }

    private void refreshStatus() {
        boolean enabled = mPrefs.getBoolean(Config.KEY_ENABLED, true);
        int angle = Config.clampMaxAngle(
                mPrefs.getInt(Config.KEY_MAX_ANGLE_DEG, Config.DEFAULT_MAX_ANGLE));
        int gyro = Config.clampGyroPct(
                mPrefs.getInt(Config.KEY_GYRO_PCT, Config.DEFAULT_GYRO_PCT));
        boolean log = mPrefs.getBoolean(Config.KEY_LOG, false);
        mStatus.setText("已保存：" + (enabled ? "开启" : "关闭")
                + " · 最大倾角 " + angle + "°"
                + " · 陀螺仪 " + gyro + "%"
                + (log ? " · 日志开" : ""));
    }

    private TextView section(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        tv.setTextColor(COLOR_PRIMARY);
        tv.setPadding(0, dp(22), 0, dp(8));
        return tv;
    }

    private TextView hint(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTextColor(COLOR_HINT);
        tv.setLineSpacing(0f, 1.15f);
        tv.setPadding(0, dp(6), 0, dp(6));
        return tv;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
