package com.wj.dashcam;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.SystemClock;

/**
 * 碰撞（冲击）检测：只读本机加速度传感器，不联网。
 * 判据是「合加速度的瞬时变化量」，静止时约 9.81 m/s²，急刹/颠簸/撞击会突变。
 *
 * v1.6：按交通方式分档。颠簸越大的载体阈值越高，避免误触发。
 *
 * v2.7：误报抑制（用户 2026-12-02 指令）。阈值偏低时，启动装夹、收车取下、
 *       支架松动等「手机未处于稳定状态」的动作会连发误报；每次误报都要封存
 *       两段 1080p 录像（实测约 260~500MB），而 v2.6 起事件目录已改为不自动
 *       删除，空间会被迅速吃光。五层抑制全部只在「判定层」：不改用户设置、
 *       不删任何文件、不产生事件目录、不复制视频 —— 从源头省空间。
 *
 * v2.8：按用户 2026-12-02 的进一步纠偏，把「大幅提高基础阈值」定为首选，
 *       其余抑制层退为兜底。用户理由（原话归纳）：
 *         ① 撞击本来就是小概率事件，平时根本不该发生触发；
 *         ② 真撞击后若「记录中断」（断电/摔坏/进程被杀），不再写入新录像，
 *            自然不存在循环覆盖问题；若「失控状态下继续记录」，才有覆盖可能，
 *            而 v2.6 已把撞击前后段复制进独立 Events 目录（不参与覆盖、不自动删），
 *            证据本来就不会被覆盖掉；
 *         ③ 因此没有必要为「怕漏」把阈值设低 —— 低阈值带来的频繁误报，
 *            才是事件目录吃满空间的真正来源。
 *       落地：
 *         · THRESHOLD[][] 整体上调约 2.5 倍（汽车·中档 12 → 30 m/s²），
 *           装夹（15~25）、取下（10~20）、支架松动（18）连「候选」都够不着，
 *           平时 0 触发、0 封存、0 字节；所有抑制层自然休眠，不被误报推高。
 *         · 【关键修正】强冲击直通线必须与基础阈值「解耦」：v2.7 是
 *           baseThreshold × 2.2，若照搬，阈值 30 会把直通线抬到 66，
 *           真撞击（仿真 45 m/s²）反而被挡 → 漏报。故改为固定绝对量级
 *           STRONG_ABS_DELTA（40 m/s² ≈ 4.1g），只随钝化倍数放大，
 *           不随基础阈值放大；另设 HARD_ABS_DELTA（70 m/s² ≈ 7.1g）
 *           绝对直通，钝化到顶也保证极端真撞击不漏。
 *         · 好处：平时不触发 → 钝化档位长期为 0 → 真撞击来时直通线
 *           始终停在最低值，记录最可靠。这正好对应「撞击是小概率事件」。
 *
 * 抑制层（v2.7 建，v2.8 保留作兜底）：
 *   ① 稳定基线：扰动指数滑动平均刻画持续晃动，未稳定不派发；平稳 2.5 秒解锁。
 *   ①-b 延迟确认窗：中等冲击延后 200ms，窗内仍有扰动则判装夹/取下动作取消。
 *   ② 启动最长等待 20 秒：即使一直未稳也强制解锁一次，避免检测永久失效。
 *   ③ 强冲击直通：delta ≥ 固定绝对线，不受稳定基线与钝化阈值限制，立即封存。
 *   ④ 频繁触发自适应钝化：60 秒窗口内候选 ≥4 次 → 有效阈值与直通线同步上调
 *      （1.0→1.6→2.2→2.8 倍），冷却同步加长；90 秒无候选逐档回落。
 *   附：基础冷却 12/14/16/14 秒（按档位），防一次事故余震连发封存。
 *   被抑制的候选只计数、不派发、不封存，并留痕在 guardStatus() 供审计。
 */
public class CrashDetector {

    public interface Listener {
        /** peakG：冲击瞬间的合加速度，单位 g（1g ≈ 9.81 m/s²） */
        void onCrash(float peakG, long whenMs);
    }

    /** 交通方式。仅影响碰撞检测参数，不影响录像参数。 */
    public static final int MODE_CAR = 0;      // 汽车
    public static final int MODE_EBike = 1;    // 电动车
    public static final int MODE_BIKE = 2;     // 自行车
    public static final int MODE_WALK = 3;     // 步行

    /**
     * v2.8：各交通方式的灵敏度阈值（m/s² 变化量），下标 [交通方式][灵敏度 高/中/低]。
     * 相对 v2.7 整体上调约 2.5 倍 —— 用户明确「大幅提升阀值是首选」。
     * 默认（汽车·中）30 m/s² ≈ 3.1g 突变；装夹/取下/路面颠簸均在此线以下。
     * 旧值备查：汽车 {8,12,18} / 电动车 {12,18,26} / 自行车 {14,20,30} / 步行 {10,15,22}。
     */
    private static final float[][] THRESHOLD = {
            {20.0f, 30.0f, 45.0f},   // 汽车
            {30.0f, 45.0f, 65.0f},  // 电动车：路面颠簸大
            {35.0f, 50.0f, 72.0f},  // 自行车：颠簸更大
            {25.0f, 38.0f, 55.0f}   // 步行：晃动中等，跌倒冲击明显
    };

    /** v2.7：各交通方式的基础冷却（毫秒），由 3~5 秒提高，防连发误报 */
    private static final long[] COOLDOWN = {12000L, 14000L, 16000L, 14000L};

    private static final String[] MODE_NAMES = {"汽车", "电动车", "自行车", "步行"};
    private static final String[] SENS_NAMES = {"高", "中", "低"};

    // ---------------- v2.8 首选手段：大幅提高的基础阈值 ----------------
    // 改这里即可整体调灵敏度；数值越大越不容易触发、越省空间。
    // 注意：改大后请同步复核 STRONG_ABS_DELTA，别让真撞击被挡（见类注释）。

    // ---------------- v2.8 强冲击直通线（与基础阈值解耦，固定绝对量级） ----------------
    /** 强冲击直通基准（m/s²）。只随钝化倍数放大，不随基础阈值放大。
     *  40 m/s² ≈ 4.1g 的合加速度瞬时突变，明显高于手持装夹/取下动作。 */
    private static final float STRONG_ABS_DELTA = 40.0f;
    /** 极端强冲击绝对直通（m/s²）。钝化到顶也不受限制，保证真实剧烈撞击绝不漏。 */
    private static final float HARD_ABS_DELTA = 70.0f;

    // ---------------- v2.7 误报抑制参数（v2.8 保留作兜底） ----------------
    private static final float EMA_ALPHA = 0.08f;         // 扰动指数滑动平均系数
    private static final float DISTURB_LIMIT = 0.35f;     // 持续扰动判定线
    private static final float QUIET_RATIO = 0.5f;        // 扰动判定线 = 基础阈值 × 此系数
    private static final float QUIET_MIN = 3.0f;           // 扰动判定线下限 m/s²
    private static final long ARM_DELAY_MS = 2500L;       // 平稳多久判定「已稳定」
    private static final long ARM_MAX_WAIT_MS = 20000L;   // 启动最长等待（超时强制解锁一次）
    // ①-b 延迟确认窗：从平稳突然转入持续晃动时，EMA 需数帧才越线，第一帧会被
    //     误判为撞击（空跑仿真场景 2 实测）。故中等冲击不立即派发，再看 200ms
    //     内是否仍有扰动：有 → 装夹/取下动作，取消；无 → 孤立冲击，补发。
    private static final long CONFIRM_MS = 200L;
    private static final int CONFIRM_DISTURB_MIN = 2;
    private static final long CANDIDATE_WINDOW_MS = 60000L; // 候选冲击统计窗口
    private static final int DULL_TRIGGER = 4;           // 窗口内候选数达此值升一档
    private static final long RECOVER_MS = 90000L;      // 无候选多久回落一档
    private static final float[] DULL_FACTORS = {1.0f, 1.6f, 2.2f, 2.8f};
    private static final long DULL_COOLDOWN_STEP = 4000L; // 每升一档额外冷却
    private static final int CAND_SLOTS = 32;             // 候选时间戳环形槽位

    private final SensorManager sm;
    private final Sensor acc;
    private final Handler handler;
    private final Listener listener;

    private volatile int curMode, curSens;
    private volatile float baseThreshold;
    private volatile long baseCooldown;

    private boolean running = false;
    private boolean hasPrev = false;
    private float prevMag = 0f;
    private long lastTrigger = 0L;
    private volatile float peakDelta = 0f;  // 本次运行最大冲击变化量（自检用）

    // v2.7 会话状态（随实例，服务停止即销毁；切档复用实例故不丢失）
    private long startMs = 0L;
    private float disturbEma = 0f;
    private long stableSinceMs = 0L;
    private boolean armed = false;
    private boolean forceArmed = false;
    private int dullIndex = 0;
    private final long[] candidateTimes = new long[CAND_SLOTS];
    private int candIdx = 0;
    private long lastCandidateMs = 0L;
    private int suppressed = 0;   // 会话累计被抑制的候选冲击次数
    private int dispatched = 0;   // 会话累计派发的碰撞事件次数
    private long pendingSince = 0L;   // 延迟确认窗起点（0 = 无待确认）
    private float pendingG = 0f;      // 待确认冲击的强度
    private int pendingDisturb = 0;   // 确认窗内后续扰动帧数

    public CrashDetector(Context ctx, Handler handler, int sensitivity, int travelMode, Listener listener) {
        this.handler = handler;
        this.listener = listener;
        this.sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        this.acc = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);

        int m = travelMode;
        if (m < 0 || m >= MODE_NAMES.length) m = MODE_CAR;
        int s = sensitivity;
        if (s < 0 || s > 2) s = 1;
        curMode = m;
        curSens = s;
        baseThreshold = THRESHOLD[m][s];
        baseCooldown = COOLDOWN[m];
    }

    /** 兼容旧调用：默认汽车模式 */
    public CrashDetector(Context ctx, Handler handler, int sensitivity, Listener listener) {
        this(ctx, handler, sensitivity, MODE_CAR, listener);
    }

    /**
     * v2.7：动态切换档位参数（静默按车速选参时复用同一实例）。
     * 只改阈值与冷却，保留稳定基线/钝化/候选/抑制计数等会话状态，避免重建丢失。
     */
    public void setMode(int travelMode) {
        int m = travelMode;
        if (m < 0 || m >= MODE_NAMES.length) m = MODE_CAR;
        int s = curSens;
        if (s < 0 || s > 2) s = 1;
        curMode = m;
        baseThreshold = THRESHOLD[m][s];
        baseCooldown = COOLDOWN[m];
    }

    /** 当前配置的阈值描述，供自检与事件报告使用 */
    public static String describe(int sensitivity, int travelMode) {
        int m = travelMode;
        if (m < 0 || m >= MODE_NAMES.length) m = MODE_CAR;
        int s = sensitivity;
        if (s < 0 || s > 2) s = 1;
        return MODE_NAMES[m] + " · " + SENS_NAMES[s] + "档（阈值 "
                + String.format(java.util.Locale.US, "%.0f", THRESHOLD[m][s]) + " m/s²，冷却 "
                + (COOLDOWN[m] / 1000) + " 秒，误报抑制：高阈值）";
    }

    public static String modeName(int travelMode) {
        int m = travelMode;
        if (m < 0 || m >= MODE_NAMES.length) m = MODE_CAR;
        return MODE_NAMES[m];
    }

    /** 设备是否具备加速度传感器 */
    public static boolean available(Context ctx) {
        SensorManager sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        return sm != null && sm.getSensorList(Sensor.TYPE_ACCELEROMETER).size() > 0;
    }

    /** v2.7：抑制状态快照，写入事件报告 / 自检，便于事后追溯「为何没触发」。
     *  v2.8 增 strongTh：强冲击直通线（固定基准 × 当前钝化倍数）。 */
    public String guardStatus() {
        return "stable=" + (armed ? 1 : 0)
                + " dull=" + dullIndex + "(" + String.format(java.util.Locale.US, "%.1f", DULL_FACTORS[dullIndex]) + "x)"
                + " effTh=" + String.format(java.util.Locale.US, "%.1f", baseThreshold * DULL_FACTORS[dullIndex])
                + " strongTh=" + String.format(java.util.Locale.US, "%.1f", STRONG_ABS_DELTA * DULL_FACTORS[dullIndex])
                + " cand60s=" + candidatesInWindow(SystemClock.elapsedRealtime())
                + " pending=" + (pendingSince > 0L ? 1 : 0)
                + " suppressed=" + suppressed + " dispatched=" + dispatched;
    }

    /** v2.7：会话累计被抑制的候选冲击次数（供外部审计） */
    public int suppressedCount() { return suppressed; }

    public void start() {
        if (running || acc == null || sm == null) return;
        hasPrev = false;
        peakDelta = 0f;
        lastTrigger = 0L;
        startMs = SystemClock.elapsedRealtime();
        disturbEma = 0f;
        stableSinceMs = 0L;
        armed = false;              // 启动先不解锁：覆盖装夹/调整手机的动作
        forceArmed = false;
        dullIndex = 0;
        candIdx = 0;
        for (int i = 0; i < CAND_SLOTS; i++) candidateTimes[i] = 0L;
        lastCandidateMs = startMs;
        suppressed = 0;
        dispatched = 0;
        pendingSince = 0L;
        pendingG = 0f;
        pendingDisturb = 0;
        sm.registerListener(sensorListener, acc, SensorManager.SENSOR_DELAY_GAME, handler);
        running = true;
    }

    public void stop() {
        if (!running) return;
        running = false;
        try { sm.unregisterListener(sensorListener); } catch (Exception ignored) { }
    }

    public boolean isRunning() { return running; }

    /** 自检用：本次运行观测到的最大冲击变化量（m/s²） */
    public float peakDelta() { return peakDelta; }

    private void recordCandidate(long now) {
        candidateTimes[candIdx] = now;
        candIdx = (candIdx + 1) % CAND_SLOTS;
        lastCandidateMs = now;
    }

    private int candidatesInWindow(long now) {
        int n = 0;
        for (int i = 0; i < CAND_SLOTS; i++) {
            long t = candidateTimes[i];
            if (t > 0L && now - t <= CANDIDATE_WINDOW_MS) n++;
        }
        return n;
    }

    private final SensorEventListener sensorListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            if (!running || event == null || event.values == null || event.values.length < 3) return;
            float x = event.values[0], y = event.values[1], z = event.values[2];
            float mag = (float) Math.sqrt(x * x + y * y + z * z);
            if (!hasPrev) {
                prevMag = mag;
                hasPrev = true;
                return;
            }
            float delta = Math.abs(mag - prevMag);
            prevMag = mag;
            if (delta > peakDelta) peakDelta = delta;
            long now = event.timestamp / 1_000_000L;
            if (now <= 0L) now = SystemClock.elapsedRealtime();

            // ① 稳定基线：扰动判定线随档位自适应，避免颠簸载体长期不解锁
            float quietLine = Math.max(QUIET_MIN, baseThreshold * QUIET_RATIO);
            float sample = delta >= quietLine ? 1f : 0f;
            disturbEma = disturbEma * (1f - EMA_ALPHA) + sample * EMA_ALPHA;
            if (disturbEma > DISTURB_LIMIT) {
                stableSinceMs = 0L;
                armed = false;                       // 持续晃动 → 手机未稳定 → 不派发
            } else {
                if (stableSinceMs == 0L) stableSinceMs = now;
                if (now - stableSinceMs >= ARM_DELAY_MS) armed = true;
            }

            // ② 启动最长等待：只强制解锁一次，之后仍受稳定基线约束
            if (!forceArmed && now - startMs >= ARM_MAX_WAIT_MS) {
                forceArmed = true;
                armed = true;
            }

            // ④-a 钝化回落：90 秒无候选降一档，直至恢复用户设定值
            if (dullIndex > 0 && now - lastCandidateMs >= RECOVER_MS) {
                dullIndex--;
                lastCandidateMs = now;                // 重新计时，逐档回落
            }

            // ①-b 延迟确认窗：确认上一记中等冲击是「孤立」还是「持续晃动」
            if (pendingSince > 0L) {
                if (sample >= 1f) pendingDisturb++;
                if (now - pendingSince >= CONFIRM_MS) {
                    long pendCd = baseCooldown + (long) dullIndex * DULL_COOLDOWN_STEP;
                    if (pendingDisturb >= CONFIRM_DISTURB_MIN) {
                        suppressed++;               // 后续仍在晃 → 装夹/取下动作，取消
                    } else if (now - lastTrigger >= pendCd) {
                        lastTrigger = now;
                        dispatched++;
                        listener.onCrash(pendingG, System.currentTimeMillis());
                    } else {
                        suppressed++;
                    }
                    pendingSince = 0L;
                }
                return;      // 确认窗内不再开新候选（稳定基线已在本帧更新）
            }

            // v2.8：普通候选线 = 大幅提高后的基础阈值 × 钝化倍数
            //        强冲击直通线 = 固定绝对量级 × 钝化倍数（不随基础阈值放大）
            //        HARD 绝对直通 = 任何钝化档位都不限制，保证真撞击绝不漏
            float dullF = DULL_FACTORS[dullIndex];
            float effThreshold = baseThreshold * dullF;
            float strongLine = STRONG_ABS_DELTA * dullF;
            boolean strong = delta >= HARD_ABS_DELTA || delta >= strongLine;   // ③ 强冲击直通
            if (!strong && delta < effThreshold) return;                        // 非候选

            // 记录候选（含最终被抑制的），用于频率自适应与审计
            recordCandidate(now);
            int inWindow = candidatesInWindow(now);

            // ④-b 频繁触发自适应钝化：有效阈值与直通线同步上调、冷却加长
            if (inWindow >= DULL_TRIGGER && dullIndex < DULL_FACTORS.length - 1) {
                dullIndex++;
            }

            long effCooldown = baseCooldown + (long) dullIndex * DULL_COOLDOWN_STEP;
            boolean stableOk = armed || strong;
            if (stableOk && now - lastTrigger >= effCooldown) {
                if (strong) {
                    // ③ 强冲击直通：幅度已足够可信，立即封存，
                    //    不进确认窗，避免真实事故后的余震把它取消掉
                    lastTrigger = now;
                    dispatched++;
                    listener.onCrash(mag / 9.81f, System.currentTimeMillis());
                } else {
                    // 中等冲击：开 200ms 确认窗，排除装夹/取下等持续晃动
                    pendingSince = now;
                    pendingG = mag / 9.81f;
                    pendingDisturb = 0;
                }
            } else {
                suppressed++;     // 只计数，不派发 → 不封存 → 不占空间
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) { }
    };
}
