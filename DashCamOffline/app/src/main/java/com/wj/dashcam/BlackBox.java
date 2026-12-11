package com.wj.dashcam;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;

/**
 * v2.6 汽车黑匣子采样器（纯本地，不联网）。
 *
 * 采集四套传感器，全部保留符号，撞击/急刹时可为负值：
 *   TYPE_ACCELEROMETER        含重力三轴 ax/ay/az（m/s²）
 *   TYPE_LINEAR_ACCELERATION  去重力线性三轴 lx/ly/lz（m/s²，急刹/撞击通常为负）
 *   TYPE_GYROSCOPE            三轴角速度 gx/gy/gz（rad/s，有符号）
 *   TYPE_ROTATION_VECTOR      手机方向 → 方位角 azimuth / 俯仰 pitch / 横滚 roll（度）
 *
 * v2.6 新增「手机方向改变」记录。v2.5 只有 gyroZ（绕 Z 轴的瞬时旋转速率），
 * 既不含 X/Y 轴，也不含绝对朝向/姿态，不足以表征方向改变；故补三轴角速度与
 * 方向角，并在每条记录给出相对上一条的方向变化量 oriDelta（度）。
 * 无旋转矢量传感器的机型用加速度近似俯仰/横滚，方位角记 ORI_NA。
 *
 * 对外两类数据：
 *   1) snapshot() 每条低频记录（约 2 秒一条）附带当前快照与
 *      「本周期最大有符号冲击变化量 impact」= 合加速度相对上一采样的带符号
 *      变化峰值（mag - prevMag），减速/撞击为负，加速/颠簸为正。
 *   2) trace()    碰撞瞬间导出最近 TRACE_WINDOW_MS 毫秒的高频波形，
 *      以「相对碰撞时刻的毫秒」为时间轴写入 free box 的 meta 区（8 列不变）。
 *
 * 生命周期随录像服务：ACTION_START 时 start()，stopAll()/onDestroy() 时 stop()。
 * 未开始录像时不注册传感器，不额外耗电。
 */
public class BlackBox implements SensorEventListener {

    private static final BlackBox INSTANCE = new BlackBox();
    public static BlackBox get() { return INSTANCE; }

    /** 碰撞轨迹保留窗口：碰撞前最多 3 秒高频样本 */
    private static final long TRACE_WINDOW_MS = 3000L;
    /** 缓冲上限，防极端机型高频回调撑爆内存（约 3 秒 × 100Hz × 1.5 冗余） */
    private static final int TRACE_MAX = 512;
    /** 方向传感器不可用时的占位值（度）。 */
    public static final float ORI_NA = -999f;

    /** 一条记录的快照；字段全部有符号。 */
    public static final class Snap {
        public float ax, ay, az;      // 含重力加速度三轴 m/s²
        public float lx, ly, lz;      // 线性（去重力）加速度三轴 m/s²
        public float gx, gy, gz;      // 三轴角速度 rad/s
        public float mag;             // 三轴合加速度 m/s²
        public float impact;          // 本周期最大有符号冲击变化量 m/s²（负=减速/撞击）
        public float azimuth, pitch, roll;  // 手机方向角（度）
        public float oriDelta;        // 相对上一条记录的方向变化量（度）
    }

    private static final class Sample {
        long at;                      // elapsedRealtime
        float ax, ay, az, lx, ly, lz, gz, mag;
    }

    private final Snap cur = new Snap();
    private final Deque<Sample> buf = new ArrayDeque<>();
    private final float[] rotMatrix = new float[9];
    private final float[] orient = new float[3];

    private SensorManager sm;
    private Sensor accSensor, linSensor, gyrSensor, rotSensor;
    private Handler handler;
    private boolean running = false;
    private boolean hasPrevMag = false;
    private float prevMag = 0f;
    /** 自上次 snapshot 以来，带符号变化量中「绝对值最大」的那个值 */
    private float pendingImpact = 0f;

    /** v2.6：上一条快照的方向角，用于算 oriDelta。 */
    private boolean hasPrevOri = false;
    private float prevAzimuth = 0f, prevPitch = 0f, prevRoll = 0f;

    public synchronized void start(Context ctx, Handler h) {
        if (running) return;
        this.handler = h;
        this.sm = (SensorManager) ctx.getApplicationContext()
                .getSystemService(Context.SENSOR_SERVICE);
        if (sm == null) return;
        accSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        linSensor = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
        gyrSensor = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        rotSensor = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        hasPrevMag = false;
        pendingImpact = 0f;
        hasPrevOri = false;
        cur.azimuth = ORI_NA; cur.pitch = 0f; cur.roll = 0f;
        buf.clear();
        try {
            if (accSensor != null)
                sm.registerListener(this, accSensor, SensorManager.SENSOR_DELAY_GAME, handler);
            if (linSensor != null)
                sm.registerListener(this, linSensor, SensorManager.SENSOR_DELAY_GAME, handler);
            if (gyrSensor != null)
                sm.registerListener(this, gyrSensor, SensorManager.SENSOR_DELAY_GAME, handler);
            if (rotSensor != null)
                sm.registerListener(this, rotSensor, SensorManager.SENSOR_DELAY_GAME, handler);
            running = true;
        } catch (Exception ignored) {
            running = false;
        }
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        try { if (sm != null) sm.unregisterListener(this); } catch (Exception ignored) { }
        buf.clear();
        hasPrevMag = false;
        pendingImpact = 0f;
        hasPrevOri = false;
    }

    public synchronized boolean isRunning() { return running; }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (e == null || e.values == null) return;
        synchronized (this) {
            int type = e.sensor.getType();
            if (type == Sensor.TYPE_GYROSCOPE) {
                if (e.values.length >= 3) {
                    cur.gx = e.values[0]; cur.gy = e.values[1]; cur.gz = e.values[2];
                }
                return;
            }
            if (type == Sensor.TYPE_LINEAR_ACCELERATION) {
                if (e.values.length >= 3) {
                    cur.lx = e.values[0]; cur.ly = e.values[1]; cur.lz = e.values[2];
                }
                return;
            }
            if (type == Sensor.TYPE_ROTATION_VECTOR) {
                applyRotation(e.values);
                return;
            }
            if (type != Sensor.TYPE_ACCELEROMETER || e.values.length < 3) return;

            float x = e.values[0], y = e.values[1], z = e.values[2];
            cur.ax = x; cur.ay = y; cur.az = z;
            float mag = (float) Math.sqrt(x * x + y * y + z * z);
            cur.mag = mag;

            // 无旋转矢量传感器时，用加速度近似俯仰/横滚（方位角仍记占位值）
            if (rotSensor == null) pitchRollFromAcc(x, y, z);

            if (hasPrevMag) {
                // 带符号变化量：撞击/急刹导致合加速度下降 → 负值
                float delta = mag - prevMag;
                if (Math.abs(delta) > Math.abs(pendingImpact)) pendingImpact = delta;
            }
            prevMag = mag;
            hasPrevMag = true;

            Sample s = new Sample();
            s.at = SystemClock.elapsedRealtime();
            s.ax = x; s.ay = y; s.az = z;
            s.lx = cur.lx; s.ly = cur.ly; s.lz = cur.lz;
            s.gz = cur.gz; s.mag = mag;
            buf.addLast(s);
            while (buf.size() > TRACE_MAX) buf.removeFirst();
            long cutoff = s.at - TRACE_WINDOW_MS;
            while (!buf.isEmpty() && buf.peekFirst().at < cutoff) buf.removeFirst();
        }
    }

    /** 旋转矢量 → 方向角（度）。用 Android 官方 getOrientation，避免自推公式。 */
    private void applyRotation(float[] v) {
        try {
            SensorManager.getRotationMatrixFromVector(rotMatrix, v);
            SensorManager.getOrientation(rotMatrix, orient);
            cur.azimuth = (float) Math.toDegrees(orient[0]);   // -180..180
            cur.pitch   = (float) Math.toDegrees(orient[1]);   // -90..90
            cur.roll    = (float) Math.toDegrees(orient[2]);   // -180..180
        } catch (Exception ignored) { }
    }

    /** 无旋转矢量传感器时的兜底：加速度算俯仰/横滚，方位角记占位值。 */
    private void pitchRollFromAcc(float x, float y, float z) {
        double norm = Math.sqrt(x * x + y * y + z * z);
        if (norm < 0.001) return;
        cur.azimuth = ORI_NA;
        cur.pitch = (float) Math.toDegrees(Math.asin(-y / norm));
        cur.roll  = (float) Math.toDegrees(Math.atan2(x, z));
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    /**
     * 取当前快照，清零本周期冲击峰值，并计算相对上一条记录的方向变化量
     * oriDelta（度，三轴角度差的模，方位角按 ±180 环绕归一化）。
     */
    public synchronized Snap snapshot() {
        Snap s = new Snap();
        s.ax = cur.ax; s.ay = cur.ay; s.az = cur.az;
        s.lx = cur.lx; s.ly = cur.ly; s.lz = cur.lz;
        s.gx = cur.gx; s.gy = cur.gy; s.gz = cur.gz;
        s.mag = cur.mag;
        s.impact = pendingImpact;
        s.azimuth = cur.azimuth; s.pitch = cur.pitch; s.roll = cur.roll;
        s.oriDelta = 0f;
        if (hasPrevOri && cur.azimuth != ORI_NA) {
            float dAz = angDiff(cur.azimuth, prevAzimuth);
            float dPi = cur.pitch - prevPitch;
            float dRo = angDiff(cur.roll, prevRoll);
            s.oriDelta = (float) Math.sqrt(dAz * dAz + dPi * dPi + dRo * dRo);
        }
        prevAzimuth = cur.azimuth; prevPitch = cur.pitch; prevRoll = cur.roll;
        hasPrevOri = true;
        pendingImpact = 0f;
        return s;
    }

    /** 角度差归一化到 [-180,180]，处理 ±180 环绕。 */
    private static float angDiff(float a, float b) {
        float d = a - b;
        while (d > 180f) d -= 360f;
        while (d < -180f) d += 360f;
        return d;
    }

    /**
     * 导出碰撞前高频波形。每行一条，格式（列数保持不变，PC 脚本可直接解析）：
     *   impact_trace=relMs,ax,ay,az,lx,ly,lz,gz,mag
     * relMs 为相对碰撞时刻的毫秒（负值 = 碰撞前）。方向数据不进波形，
     * 由该段的 CRASH 记录（35 字段中的 azimuth/pitch/roll/oriDelta）承载。
     */
    public synchronized String trace(long triggerElapsed) {
        if (buf.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Sample s : buf) {
            long rel = s.at - triggerElapsed;
            if (rel > 0) continue;                    // 只取碰撞前
            sb.append("impact_trace=").append(rel).append(',')
                    .append(String.format(Locale.US, "%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f",
                            s.ax, s.ay, s.az, s.lx, s.ly, s.lz, s.gz, s.mag))
                    .append('\n');
        }
        return sb.toString();
    }
}
