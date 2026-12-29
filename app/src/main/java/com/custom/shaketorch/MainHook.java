package com.custom.shaketorch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    private static boolean isInitialized = false;
    private static boolean isTorchOn = false;
    private static String rearCameraId = null;

    // 摇晃算法参数
    private static final float FIRST_SHAKE_THRESHOLD = 14.5f; // 第一下完整甩动确认阈值 (m/s^2)
    private static final float SECOND_START_THRESHOLD = 7.5f; // 第二下反向刚起步即触发的阈值 (m/s^2)
    private static final float YZ_MAX_RATIO = 0.85f;          // Y/Z轴合加速度相对X轴的最大容忍比例
    private static final long SHAKE_WINDOW_MS = 450L;         // 第一下到第二下起步的最大时间窗口
    private static final long COOLDOWN_MS = 1200L;            // 触发后的冷却时间，防止第二下甩动惯性导致连触

    private long firstShakeTime = 0L;
    private long lastTriggerTime = 0L;
    private int firstDirection = 0; // 0: 未开始, 1: 正方向, -1: 负方向

    private PowerManager.WakeLock screenOffWakeLock;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"android".equals(lpparam.packageName)) {
            return;
        }

        try {
            Class<?> atClass = XposedHelpers.findClass("android.app.ActivityThread", lpparam.classLoader);
            XposedHelpers.findAndHookMethod(atClass, "systemMain", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (isInitialized) return;
                    isInitialized = true;
                    // 延迟 8 秒初始化，彻底避开开机阶段的系统服务抢占，确保绝不卡米
                    new Handler(Looper.getMainLooper()).postDelayed(() -> {
                        try {
                            Object activityThread = param.getResult();
                            Context sysContext = (Context) XposedHelpers.callMethod(activityThread, "getSystemContext");
                            if (sysContext != null) {
                                initShakeService(sysContext);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log("ShakeTorch init error: " + t.getMessage());
                        }
                    }, 8000L);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch hook error: " + t.getMessage());
        }
    }

    private void initShakeService(Context context) {
        SensorManager sensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        CameraManager cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        Vibrator vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);

        if (sensorManager == null || cameraManager == null || powerManager == null) {
            return;
        }

        // 1. 查找后置带闪光灯的摄像头ID
        try {
            for (String id : cameraManager.getCameraIdList()) {
                CameraCharacteristics chars = cameraManager.getCameraCharacteristics(id);
                Boolean hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash) && facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    rearCameraId = id;
                    break;
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch camera search error: " + t.getMessage());
            return;
        }

        if (rearCameraId == null) return;

        // 2. 监听系统手电筒真实状态，保持状态同步
        try {
            cameraManager.registerTorchCallback(new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (rearCameraId.equals(cameraId)) {
                        isTorchOn = enabled;
                    }
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (Throwable ignored) {}

        // 3. 配置息屏唤醒锁（确保息屏休眠时传感器不中断）
        screenOffWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShakeTorch:SensorLock");
        screenOffWakeLock.setReferenceCounted(false);

        IntentFilter screenFilter = new IntentFilter();
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        context.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                    if (screenOffWakeLock != null && !screenOffWakeLock.isHeld()) {
                        screenOffWakeLock.acquire();
                    }
                } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                    if (screenOffWakeLock != null && screenOffWakeLock.isHeld()) {
                        screenOffWakeLock.release();
                    }
                }
            }
        }, screenFilter);

        if (!powerManager.isInteractive() && !screenOffWakeLock.isHeld()) {
            screenOffWakeLock.acquire();
        }

        // 4. 优先使用线性加速度传感器（剔除重力），不支持则降级为普通加速度传感器
        Sensor linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
        final boolean useLinear = (linearAccel != null);
        Sensor targetSensor = useLinear ? linearAccel : sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);

        if (targetSensor == null) return;

        final float[] gravity = new float[3];

        SensorEventListener listener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
                try {
                    float lx, ly, lz;
                    if (useLinear) {
                        lx = event.values[0];
                        ly = event.values[1];
                        lz = event.values[2];
                    } else {
                        final float alpha = 0.8f;
                        gravity[0] = alpha * gravity[0] + (1 - alpha) * event.values[0];
                        gravity[1] = alpha * gravity[1] + (1 - alpha) * event.values[1];
                        gravity[2] = alpha * gravity[2] + (1 - alpha) * event.values[2];
                        lx = event.values[0] - gravity[0];
                        ly = event.values[1] - gravity[1];
                        lz = event.values[2] - gravity[2];
                    }

                    long now = System.currentTimeMillis();
                    if (now - lastTriggerTime < COOLDOWN_MS) {
                        return;
                    }

                    // 超出时间窗口未开始第二下，重置第一下状态
                    if (firstDirection != 0 && (now - firstShakeTime > SHAKE_WINDOW_MS)) {
                        firstDirection = 0;
                    }

                    float absX = Math.abs(lx);
                    float yzMag = (float) Math.hypot(ly, lz);

                    // 严格保持 X 轴主导，兼容 Y/Z 轴自然伴随晃动
                    if (yzMag > absX * YZ_MAX_RATIO) {
                        return;
                    }

                    int currentDir = lx > 0 ? 1 : -1;

                    if (firstDirection == 0) {
                        // 阶段一：等待第一下完整甩动达到峰值阈值
                        if (absX >= FIRST_SHAKE_THRESHOLD) {
                            firstDirection = currentDir;
                            firstShakeTime = now;
                        }
                    } else {
                        if (currentDir == firstDirection) {
                            // 仍在第一下同向惯性冲程中，刷新时间戳以保证衔接流畅
                            if (absX >= FIRST_SHAKE_THRESHOLD) {
                                firstShakeTime = now;
                            }
                        } else {
                            // 阶段二：方向已反转，只要第二下刚起步达到起手阈值立即触发
                            if (absX >= SECOND_START_THRESHOLD) {
                                firstDirection = 0;
                                lastTriggerTime = now;
                                toggleTorch(cameraManager, vibrator);
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };

        sensorManager.registerListener(listener, targetSensor, SensorManager.SENSOR_DELAY_GAME);
        XposedBridge.log("ShakeTorch: Service initialized successfully.");
    }

    private void toggleTorch(CameraManager cameraManager, Vibrator vibrator) {
        try {
            boolean targetState = !isTorchOn;
            cameraManager.setTorchMode(rearCameraId, targetState);
            isTorchOn = targetState;

            if (vibrator != null && vibrator.hasVibrator()) {vibrator.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE));
}
} catch (Throwable t) {
XposedBridge.log("ShakeTorch toggle failed: " + t.getMessage());
}
}
}
