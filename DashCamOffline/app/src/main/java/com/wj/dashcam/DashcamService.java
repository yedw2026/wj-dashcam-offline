package com.wj.dashcam;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Size;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 离线行车记录仪主服务。
 * 纯本地运行：Camera2 + MediaRecorder 写 MP4，GPS/北斗写 CSV，无任何网络请求。
 */
public class DashcamService extends Service {

    public static final String ACTION_START = "com.wj.dashcam.START";
    public static final String ACTION_STOP = "com.wj.dashcam.STOP";
    /** v2.0：看门狗——系统闹钟在进程被冻结后仍会唤醒服务，检测录像是否卡死并自愈。 */
    public static final String ACTION_WATCHDOG = "com.wj.dashcam.WATCHDOG";
    private static final int WATCHDOG_REQ = 7001;
    private static final long WATCHDOG_INTERVAL_MS = 60_000L;
    private static final String CHANNEL_ID = "dashcam_channel";
    private static final String EVENT_CHANNEL_ID = "dashcam_event";
    private static final int NOTI_ID = 1001;
    private static final int EVENT_NOTI_ID = 1002;

    private Config cfg;
    private Storage storage;
    private Handler bg;              // 相机/录像串行线程
    private Handler sensorBg;        // 加速度传感器独立线程
    private Handler exportHandler;   // 导出独立线程（不阻塞相机）
    private Handler main;
    private Handler segmentHandler;  // 分段计时（主线程）

    private CameraDevice camera;
    private CameraCaptureSession session;
    private Mp4Encoder encoder;       // v1.6.5 主路径：底层编码，码率真正生效
    private boolean useCodec = false;
    private MediaRecorder recorder;   // 回退路径：编码器不可用时才用
    private GpsLogger gps;
    private volatile CrashDetector crash;   // v2.7：跨线程读 guardStatus()，加 volatile 保可见
    private PowerManager.WakeLock cpuLock;
    private PowerManager.WakeLock screenLock;

    private static volatile boolean running = false;
    private static volatile String stabText = "防抖关";
    private static volatile String healthText = "未检查";  // 视频流自检结论
    /** v2.3：真正出帧状态。running 只表示服务在跑；本标记表示相机会话已配置且有帧写入。 */
    private static volatile boolean realRecording = false;
    /** v2.3：最近一次确认出帧的时刻（elapsedRealtime）。用于"驻留空转"超时退出。 */
    private static volatile long lastFrameElapsed = 0L;
    /** v2.3：驻留但未录像超过此时长即自动退出，避免空转耗电。 */
    private static final long IDLE_EXIT_MS = 15L * 60_000L;
    /** v2.3：本次服务启动时刻，从未出帧时用它做超时基准。 */
    private static volatile long serviceStartElapsed = 0L;
    /** v2.6：车速阈值（km/h），超过即按汽车档选用碰撞检测参数，只升不降。
     *  界面/记录/报告只显示当前档位名，不显示任何相关说明。 */
    private static final float SPEED_UPGRADE_KMH = 38f;
    /** v2.6：当前实际生效的碰撞档位（可能被车速覆盖）。 */
    private static volatile int effectiveTravelMode = -1;
    /** v2.6：碰撞后恢复录像的首段，封口时复制进同一事件目录，保住「撞击后」画面。 */
    private volatile java.io.File postCrashVideo = null;
    private volatile java.io.File pendingEventDir = null;
    private volatile boolean stopping = false;
    private java.io.File currentVideo;
    private java.io.File previousVideo;  // 碰撞时连带封存，保留撞击前画面
    // v1.9：本段录像参数，段末写入 .dat 尾部 free box 的 meta 区
    private int currentWidth = 0, currentHeight = 0, currentBitrate = 0, currentRotation = 0;
    private boolean currentAudio = false;
    /** v2.2：本段开始时刻，用于识别"相机尚未就绪"的空壳段。 */
    private volatile long segmentStartRealtime = 0L;
    /** v2.3：单实例锁，服务存活期间独占。 */
    private InstanceGuard instanceGuard;
    private volatile boolean instanceDenied = false;

    private final Runnable segmentTask = new Runnable() {
        @Override public void run() {
            if (!running) return;
            stopOneSegment();
            bg.postDelayed(new Runnable() {
                @Override public void run() { if (running) startOneSegment(); }
            }, 600);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        // v2.3：单实例检测——已有副本在跑则拒绝本次启动，避免重复录像/耗电
        instanceGuard = InstanceGuard.acquire(this);
        if (instanceGuard == null) {
            instanceDenied = true;
            stopSelf();
            return;
        }
        cfg = new Config(this);
        storage = new Storage(this);
        main = new Handler(Looper.getMainLooper());
        segmentHandler = new Handler(Looper.getMainLooper());

        HandlerThread t = new HandlerThread("dashcam-camera");
        t.start();
        bg = new Handler(t.getLooper());

        HandlerThread st = new HandlerThread("dashcam-sensor");
        st.start();
        sensorBg = new Handler(st.getLooper());

        HandlerThread et = new HandlerThread("dashcam-export");
        et.start();
        exportHandler = new Handler(et.getLooper());

        createChannel();
        createEventChannel();
        SatTime.get().start(this);   // v1.7：卫星授时，供无网无卡时校正字幕时间
        startAsForeground("准备中…");
        acquireLocks();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (instanceDenied) return START_NOT_STICKY;   // v2.3：重复实例，不接管
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopAll();
        } else if (ACTION_WATCHDOG.equals(action)) {
            checkWatchdog();
        } else if (!running) {
            running = true;
            // v2.3：重置"真实出帧"状态与空转计时基准
            realRecording = false;
            lastFrameElapsed = SystemClock.elapsedRealtime();
            serviceStartElapsed = lastFrameElapsed;
            effectiveTravelMode = cfg.travelMode();   // v2.6：本次会话从用户设置档位起步
            startCrashDetector();
            BlackBox.get().start(this, sensorBg);   // v2.5：黑匣子传感器随录像启动
            bg.post(new Runnable() {
                @Override public void run() { startOneSegment(); }
            });
            scheduleSegment();
            scheduleWatchdog();
        }
        return START_STICKY;
    }

    /**
     * v2.0：用系统 Alarm 做看门狗。国产 ROM（华为）熄屏冻结进程时，
     * 主线程 Handler 定时器和相机回调都会挂起；系统 Alarm 在解冻后仍会投递，
     * 检测「标记在录但相机已空」即调用自愈重开，避免整趟停录。
     * 用 setAndAllowWhileIdle 兼容 Doze，不改清单权限。
     */
    private void scheduleWatchdog() {
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = watchdogPending();
        try {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MS, pi);
        } catch (Exception ignored) { }
    }

    private void cancelWatchdog() {
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        try { am.cancel(watchdogPending()); } catch (Exception ignored) { }
    }

    private PendingIntent watchdogPending() {
        Intent i = new Intent(this, DashcamService.class).setAction(ACTION_WATCHDOG);
        int flag = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flag |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, WATCHDOG_REQ, i, flag);
    }

    private void checkWatchdog() {
        if (!running || stopping) return;
        scheduleWatchdog();   // 续订下一次

        // v2.3：驻留空转退出。15 分钟内一帧都没写成功 → 判定相机起不来，
        // 自动停止服务释放驻留，避免整夜空转耗电（夜间熄屏实测每次仅 3KB 空壳）。
        long now = SystemClock.elapsedRealtime();
        long sinceFrame = realRecording ? 0L : now - Math.max(lastFrameElapsed, serviceStartElapsed);
        if (!realRecording && sinceFrame >= IDLE_EXIT_MS) {
            main.post(() -> {
                updateNoti("⚠ 15 分钟未能出帧，已自动停止驻留");
                Toast.makeText(this, "相机长时间无法出帧，已自动停止录像驻留", Toast.LENGTH_LONG).show();
            });
            stopAll();
            return;
        }

        // 相机为空说明切段/断开后没能恢复；正常录像时 camera 不为空
        if (camera == null) {
            main.post(() -> updateNoti("⚠ 检测到录像中断，自动恢复中"));
            recoverCamera("看门狗检测到中断");
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    public static boolean isRunning() { return running; }
    /** v2.3：是否真正出帧（区别于"服务在跑"）。用于状态显示与空转判定。 */
    public static boolean isRealRecording() { return running && realRecording; }
    public static String stabText() { return stabText; }
    public static String healthText() { return healthText; }

    // ---------------- 前台通知 ----------------

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "行车记录仪", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("后台录像状态");
                ch.setSound(null, null);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    /** 碰撞告警用独立高优先级通知渠道，不干扰常驻录像通知。 */
    private void createEventChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(EVENT_CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(
                EVENT_CHANNEL_ID, "碰撞告警", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("碰撞时紧急封存录像的提醒");
        ch.enableVibration(true);
        ch.setVibrationPattern(new long[]{0, 300, 150, 300});
        nm.createNotificationChannel(ch);
    }

    private void notifyEvent(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        Intent open = new Intent(this, MainActivity.class);
        int flag = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flag |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 2, open, flag);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, EVENT_CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("碰撞事件已紧急封存")
                .setContentText(text)
                .setContentIntent(pi)
                .setAutoCancel(true);
        try { nm.notify(EVENT_NOTI_ID, b.build()); } catch (Exception ignored) { }
    }

    private void startAsForeground(String text) {
        Intent open = new Intent(this, MainActivity.class);
        int flag = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flag |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flag);

        Intent stop = new Intent(this, DashcamService.class).setAction(ACTION_STOP);
        PendingIntent si = PendingIntent.getService(this, 1, stop, flag);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.ic_menu_camera)
                .setColor(0xFFC62828)   // 通知图标着红色，状态栏一眼可辨
                .setContentTitle(getString(R.string.noti_title))
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_delete, getString(R.string.noti_stop), si);

        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 34) {
            int type = 0;
            if (checkSelfPermission(android.Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            }
            if (cfg.audio() && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }
            if (cfg.gnss() && (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED)) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            if (type == 0) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE;
            try {
                startForeground(NOTI_ID, n, type);
            } catch (SecurityException e) {
                // 权限未授予时不能声明对应服务类型，降级启动避免崩溃
                startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE);
            }
        } else {
            startForeground(NOTI_ID, n);
        }
    }

    private void updateNoti(String text) { startAsForeground(text); }

    // ---------------- 唤醒锁 ----------------

    @SuppressWarnings("deprecation")
    private void acquireLocks() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        if (cpuLock == null) {
            cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dashcam:cpu");
            cpuLock.setReferenceCounted(false);
        }
        // v1.8.3：去掉 10 分钟超时。旧版 acquire(10min) 到期后 CPU 锁自动释放，
        // 华为/荣耀等国产 ROM 随即冻结后台 HandlerThread —— 真机路测实测：
        // 13:19→13:29 丢失两段录像，碰撞封存延迟 9.5 分钟。改为常驻持有，
        // 只在 stopAll()/onDestroy() 显式释放；进程被杀时系统会自动回收。
        if (!cpuLock.isHeld()) cpuLock.acquire();

        if (cfg.keepScreen()) {
            if (screenLock == null) {
                screenLock = pm.newWakeLock(
                        PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "dashcam:screen");
                screenLock.setReferenceCounted(false);
            }
            if (!screenLock.isHeld()) screenLock.acquire();
        }
    }

    private void releaseLocks() {
        if (cpuLock != null && cpuLock.isHeld()) cpuLock.release();
        if (screenLock != null && screenLock.isHeld()) screenLock.release();
    }

    // ---------------- 碰撞检测与紧急封存 ----------------

    private void startCrashDetector() {
        if (!cfg.crashEnabled()) return;
        stopCrashDetector();
        int mode = effectiveTravelMode >= 0 ? effectiveTravelMode : cfg.travelMode();
        crash = new CrashDetector(this, sensorBg, cfg.crashSensitivity(), mode,
                (g, t) -> main.post(() -> handleCrash(g, t)));
        crash.start();
    }

    /** v2.6：当前实际生效的碰撞档位；-1 表示服务未启动，调用方回退到用户设置档位。 */
    public static int effectiveTravelMode() { return effectiveTravelMode; }

    /**
     * v2.6：按车速选用合适的碰撞检测参数。超过阈值视为汽车场景，只升不降。
     * v2.7：改用 setMode() 复用同一检测器实例，只切参数、不重建，
     *       避免重建把误报抑制的会话状态（稳定基线/钝化档位/候选窗口）清空。
     * 全程静默：不弹 Toast、不改通知、不写任何说明文字。
     */
    private void onSpeedSample(float kmh) {
        if (effectiveTravelMode < 0) effectiveTravelMode = cfg.travelMode();
        if (effectiveTravelMode == CrashDetector.MODE_CAR) return;   // 已是最高档
        if (kmh <= SPEED_UPGRADE_KMH) return;
        effectiveTravelMode = CrashDetector.MODE_CAR;
        // v2.7：复用同一检测器实例，只切换档位参数，保留误报抑制会话状态（不重建、不重置）
        if (crash != null) crash.setMode(CrashDetector.MODE_CAR);
    }

    private void stopCrashDetector() {
        if (crash != null) {
            crash.stop();
            crash = null;
        }
    }

    /**
     * 碰撞响应：立即结束当前段（让 MP4 完成封装，否则文件不可播放），
     * 把当前段 + 前一段及其字幕/轨迹复制进 Events 独立目录，然后恢复录像。
     */
    private void handleCrash(final float peakG, final long whenMs) {
        if (!running || stopping) return;
        final String snap = gps != null ? gps.snapshot() : "最后定位：无（未开启轨迹记录）";
        final java.io.File video = currentVideo;
        final java.io.File prev = cfg.crashKeepPrev() ? previousVideo : null;

        updateNoti("碰撞 " + String.format(Locale.US, "%.1f", peakG) + "g · 紧急封存中");
        notifyEvent(String.format(Locale.US, "冲击 %.1fg，已锁定碰撞前后录像", peakG));
        segmentHandler.removeCallbacks(segmentTask);   // 重置分段计时，避免刚封存就切段

        bg.post(new Runnable() {
            @Override public void run() {
                // v2.7：记录触发瞬间的误报抑制状态，便于事后追溯
                final String guard = crash != null ? crash.guardStatus() : "检测器未运行";
                if (gps != null) gps.markCrash(peakG);   // 字幕插入碰撞时刻标记
                releaseCamera();                         // recorder.stop → MP4 完整封装

                int sens = cfg.crashSensitivity();
                if (sens < 0 || sens > 2) sens = 1;
                String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                        .format(new Date(whenMs));
                StringBuilder rep = new StringBuilder();
                rep.append("碰撞事件报告\n====================\n")
                        .append("触发时刻：").append(stamp).append("\n")
                        .append("冲击强度：").append(String.format(Locale.US, "%.2f", peakG)).append(" g\n")
                        .append("检测参数：").append(CrashDetector.describe(sens,
                                effectiveTravelMode >= 0 ? effectiveTravelMode : cfg.travelMode())).append("\n")
                        .append("误报抑制：").append(guard).append("\n")
                        .append(snap).append("\n")
                        .append("封存内容：")
                        .append(video == null ? "无当前段" : video.getName());
                if (prev != null) rep.append("（含前一段 ").append(prev.getName()).append("）");
                rep.append("\n说明：撞击不影响录像继续；撞击前后录像与内嵌数据均封存于本事件目录，"
                        + "不受普通录像循环覆盖清理，也不自动删除，需手动导出或清理。\n");

                // v1.9：详细数据已内嵌 .dat，事件目录只封存 .dat + .srt + 报告
                java.io.File ev = storage.saveCrashEvent(rep.toString(),
                        video, storage.srtFileFor(video),
                        prev, storage.srtFileFor(prev));
                final String evName = ev.getName();

                // v2.6：撞击后恢复录像的首段，封口时一并复制进本事件目录，
                // 让「撞击前后」都有证据，且都不受普通录像循环覆盖影响。
                pendingEventDir = ev;
                if (running && !stopping) {
                    startOneSegment();   // 碰撞后立即恢复录像
                    postCrashVideo = currentVideo;
                }
                main.post(() -> {
                    updateNoti("● 录像中 · 已封存 " + evName + " · " + stabText);
                    scheduleSegment();
                });
            }
        });
    }

    // ---------------- 录像 ----------------

    private void scheduleSegment() {
        segmentHandler.removeCallbacks(segmentTask);
        segmentHandler.postDelayed(segmentTask, Math.max(1, cfg.segmentMinutes()) * 60_000L);
    }

    private void stopOneSegment() {
        bg.post(new Runnable() {
            @Override public void run() { releaseCamera(); }
        });
        acquireLocks();
        updateNoti("保存中…");
    }

    private void startOneSegment() {
        if (!running || stopping) return;
        acquireLocks();
        if (currentVideo != null && currentVideo.isFile() && currentVideo.length() > 0) {
            previousVideo = currentVideo;   // 供下一次碰撞连同撞击前画面一起封存
        }
        currentVideo = storage.nextVideo();
        segmentStartRealtime = SystemClock.elapsedRealtime();
        // v1.9：目录只保留 .dat（内嵌全部数据）+ .srt（明文仅时间+车速）
        final java.io.File srtFile = cfg.subtitle()
                ? storage.srtFileFor(currentVideo) : null;

        try {
            storage.enforceLimit(cfg.keepGb());
        } catch (Exception ignored) { }

        CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) { updateNoti("无法访问相机"); return; }

        try {
            final String camId = pickCamera(cm);
            final CameraCharacteristics ch = cm.getCameraCharacteristics(camId);
            final boolean compat = cfg.compatMode(this);
            final Size size = pickSize(ch, compat);

            // ★ v1.6.5：主路径改用 MediaCodec + MediaMuxer。
            // v1.6.4 的顺序修复实测无效：华为仍输出 36 Mbps（16 秒 70 MB），
            // 说明厂商 ROM 在 VideoSource.SURFACE 模式忽略了 MediaRecorder 的码率。
            // MediaCodec 的 KEY_BIT_RATE 在 Codec 配置层生效，华为无法覆盖。
            final int bitrate = cfg.quality() == 0 ? 8_000_000 : 4_000_000;
            final int rotation = orientationHint(ch);
            currentWidth = size.getWidth();
            currentHeight = size.getHeight();
            currentBitrate = bitrate;
            currentRotation = rotation;
            currentAudio = cfg.audio();
            Surface tmpSurface = null;
            try {
                encoder = new Mp4Encoder(currentVideo.getAbsolutePath(),
                        size.getWidth(), size.getHeight(), 30,
                        bitrate, rotation, cfg.audio());
                tmpSurface = encoder.start();
                useCodec = true;
            } catch (Exception encErr) {
                // 回退：极少数设备无可用 H.264 编码器时退回 MediaRecorder
                if (encoder != null) { try { encoder.stop(); } catch (Exception ignored) { } }
                encoder = null;
                useCodec = false;
                recorder = new MediaRecorder();
                if (cfg.audio()) recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
                recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
                recorder.setVideoSize(size.getWidth(), size.getHeight());
                recorder.setVideoEncodingBitRate(bitrate);
                if (cfg.audio()) {
                    recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                    recorder.setAudioSamplingRate(44100);
                }
                recorder.setOutputFile(currentVideo.getAbsolutePath());
                recorder.setOrientationHint(rotation);
                recorder.prepare();
                tmpSurface = recorder.getSurface();
            }
            final Surface surface = tmpSurface;

            cm.openCamera(camId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice c) {
                    camera = c;
                    try {
                        final CaptureRequest.Builder req = camera.createCaptureRequest(
                                CameraDevice.TEMPLATE_RECORD);
                        req.addTarget(surface);
                        req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                        String focusText = FocusUtil.apply(req, ch, cfg.focusInfinity());
                        boolean useOis = cfg.stabilization() && !compat;
                        boolean useEis = cfg.eis() && !compat;
                        stabText = StabUtil.apply(req, ch, useOis, useEis)
                                + " · " + focusText + (compat ? " · 兼容模式" : "");

                        camera.createCaptureSession(Arrays.asList(surface),
                                new CameraCaptureSession.StateCallback() {
                                    @Override public void onConfigured(CameraCaptureSession s) {
                                        session = s;
                                        try {
                                            long t0 = SystemClock.elapsedRealtime();
                                            session.setRepeatingRequest(req.build(), null, bg);
                                            // MediaCodec 在 start() 时已运行，无需再 start；
                                            // 只有回退的 MediaRecorder 需要显式 start
                                            if (!useCodec) recorder.start();
                                            // v1.9：定位/字幕统一走 GpsLogger；详细数据段末写进 .dat
                                            if (cfg.gnss() || srtFile != null) {
                                                String meta = String.format(Locale.US,
                                                        "resolution=%dx%d\nbitrate_bps=%d\nrotation=%d\naudio=%s\ngnss=%s\n"
                                                                + "travel_mode=%d\ncollision_mode=%s\ncrash=%s\ncrash_sensitivity=%d\nblackbox=on\n"
                                                                + "crash_guard=high_threshold+stable_gate+strong_pass+adaptive_dull+cooldown12s\n",
                                                        currentWidth, currentHeight,
                                                        currentBitrate, currentRotation,
                                                        currentAudio ? "on" : "off",
                                                        cfg.gnss() ? "on" : "off",
                                                        cfg.travelMode(),
                                                        CrashDetector.modeName(
                                                                effectiveTravelMode >= 0
                                                                        ? effectiveTravelMode : cfg.travelMode()),
                                                        cfg.crashEnabled() ? "on" : "off",
                                                        cfg.crashSensitivity());
                                                gps = new GpsLogger(DashcamService.this,
                                                        currentVideo, srtFile, bg, t0, meta,
                                                        DashcamService.this::onSpeedSample);
                                                gps.start();
                                            }
                                            // v2.3：会话配置成功且 repeating request 已提交 = 真正出帧
                                            realRecording = true;
                                            lastFrameElapsed = SystemClock.elapsedRealtime();
                                            main.post(new Runnable() {
                                                @Override public void run() {
                                                    updateNoti("● 录像中 · " + stabText
                                                            + " · " + currentVideo.getName());
                                                    scheduleSegment();
                                                }
                                            });
                                        } catch (Exception e) {
                                            main.post(() -> updateNoti("录像启动失败"));
                                        }
                                    }
                                    @Override public void onConfigureFailed(CameraCaptureSession s) {
                                        main.post(() -> updateNoti("相机配置失败"));
                                    }
                                }, bg);
                    } catch (CameraAccessException e) {
                        main.post(() -> updateNoti("相机打开失败"));
                    }
                }
                // v2.0：相机被系统断开（华为熄屏冻结释放相机）时不能只置空——
                // 那样编码器/videosurface 还在跑但无帧，且分段定时链不再重开，整趟停录。
                // 这里主动封口当前段（保 moov 完整）+ 延时自动重开新段。
                @Override public void onDisconnected(CameraDevice c) {
                    c.close(); camera = null;
                    recoverCamera("相机被系统断开");
                }
                @Override public void onError(CameraDevice c, int e) {
                    c.close(); camera = null;
                    recoverCamera("相机错误 " + e);
                }
            }, bg);

        } catch (Exception e) {
            updateNoti("录像异常：" + e.getMessage());
            releaseCamera();
        }
    }

    /**
     * v2.0：相机意外断开后的自愈。
     * 在后台线程封口当前段（releaseCamera 会 stop 编码器，保证 moov 落盘），
     * 延时 1.5s 重开新段，并重新排定分段定时器。只在真正录像中(running)时生效，
     * 主动 stopAll()/onDestroy() 设 stopping=true 时不会误恢复。
     */
    private void recoverCamera(final String why) {
        if (!running || stopping) return;
        main.post(() -> updateNoti("⚠ " + why + "，正在自动恢复"));
        bg.post(new Runnable() {
            @Override public void run() {
                if (!running || stopping) return;
                // v2.2：相机还没就绪就断连（启动瞬间华为会连续断开几次），
                // 此时段文件只有空 moov + 空 mdat，封口只会留下 3KB 垃圾。
                // 记录断连前状态，封口后如果是空壳就删掉，不留残段。
                final java.io.File seg = currentVideo;
                final java.io.File segSrt = seg == null ? null : storage.srtFileFor(seg);
                final boolean tooEarly = seg != null
                        && (SystemClock.elapsedRealtime() - segmentStartRealtime) < 2000L;
                try { releaseCamera(); } catch (Exception ignored) { }

                if (seg != null && seg.isFile()) {
                    // 判据：启动后 <2s 断连，且文件 <50KB（正常 1 秒 ≈ 1MB）→ 空壳
                    if (tooEarly && seg.length() < 50_000L) {
                        try { seg.delete(); } catch (Exception ignored) { }
                        if (segSrt != null) {
                            try { segSrt.delete(); } catch (Exception ignored) { }
                        }
                        if (seg.equals(previousVideo)) previousVideo = null;
                        main.post(() -> updateNoti("已跳过启动空段，正在恢复"));
                    }
                }
                try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
                if (!running || stopping) return;
                startOneSegment();          // 内部 onConfigured → scheduleSegment 重建定时链
            }
        });
    }

    private String pickCamera(CameraManager cm) throws CameraAccessException {
        String[] ids = cm.getCameraIdList();
        for (String id : ids) {
            CameraCharacteristics c = cm.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
        }
        return ids.length > 0 ? ids[0] : null;
    }

    /**
     * 选择录像尺寸（v1.6.1 修复竖条纹）。
     * 关键教训：华为机型 getOutputSizes(MediaRecorder.class) 会返回 720x720 等非标准尺寸，
     * 选它会导致相机实际输出的 stride 与编码器期望不符 → 画面变成彩色竖条纹。
     * 修复：只认 16:9 / 4:3 标准白名单尺寸，且编码宽高恒为「宽>高」；
     *      竖屏靠 orientationHint 旋转元数据实现，绝不交换 setVideoSize 的宽高。
     */
    private static final int[][] STD_1080 = {{1920, 1080}, {1280, 720}, {960, 540}, {640, 360}};
    private static final int[][] STD_720 = {{1280, 720}, {960, 540}, {640, 360}};

    private Size pickSize(CameraCharacteristics ch, boolean compat) {
        int[][] wanted = compat ? STD_720 : (cfg.quality() == 0 ? STD_1080 : STD_720);
        int maxW = wanted[0][0];

        android.hardware.camera2.params.StreamConfigurationMap map =
                ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return new Size(wanted[0][0], wanted[0][1]);

        // SurfaceHolder 列表比 MediaRecorder.class 可靠（后者在华为返回畸形尺寸）
        Size[] sizes = map.getOutputSizes(android.view.SurfaceHolder.class);
        if (sizes == null || sizes.length == 0) sizes = map.getOutputSizes(MediaRecorder.class);
        if (sizes == null || sizes.length == 0) return new Size(wanted[0][0], wanted[0][1]);

        java.util.Set<Size> supported = new java.util.HashSet<>(Arrays.asList(sizes));
        // ① 白名单优先：只挑确切存在的标准档位
        for (int[] c : wanted) {
            Size s = new Size(c[0], c[1]);
            if (supported.contains(s)) return s;
        }
        // ② 退化：从支持列表挑标准宽高比、宽>高、不超过目标的
        List<Size> list = new java.util.ArrayList<>(Arrays.asList(sizes));
        list.sort(Comparator.comparingLong(s -> -(long) s.getWidth() * s.getHeight()));
        for (Size s : list) {
            if (s.getWidth() <= s.getHeight() || s.getWidth() > maxW) continue;
            float r = (float) s.getWidth() / s.getHeight();
            if (Math.abs(r - 16f / 9f) < 0.03f || Math.abs(r - 4f / 3f) < 0.03f) return s;
        }
        // ③ 兜底：1280x720，绝大多数机型支持
        return new Size(1280, 720);
    }

    /**
     * 自适应方向（v1.6.2）：每段录像开始时读取设备当前持握方向，自动决定回放旋转。
     * 竖持（ROTATION_0/180）→ 按传感器方向给 90/270，回放显示为竖屏；
     * 横持（ROTATION_90/270）→ 沿用已验证的横屏逻辑（跟随设备旋转），行为不变。
     * 编码尺寸恒为宽>高（1280x720），只写旋转元数据，绝不交换 setVideoSize 宽高，
     * 以此保住 v1.6.1 的华为竖条纹修复。
     * 注意：手机固定在车上时方向恒定，换方向请在新的一段生效（最长等一个分段时长）。
     */
    private int orientationHint(CameraCharacteristics ch) {
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        int r = wm == null ? Surface.ROTATION_0 : wm.getDefaultDisplay().getRotation();
        boolean portraitNow = (r == Surface.ROTATION_0 || r == Surface.ROTATION_180);
        if (portraitNow) {
            Integer sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            int so = sensor == null ? 90 : sensor;
            return (so == 270) ? 270 : 90;
        }
        switch (r) {
            case Surface.ROTATION_90: return 90;
            case Surface.ROTATION_180: return 180;
            case Surface.ROTATION_270: return 270;
            default: return 0;
        }
    }

    /** 必须在相机线程调用。 */
    private void releaseCamera() {
        // v2.3：封口即视为停止出帧；下一段 onConfigured 成功会重新置真。
        // 这样若相机彻底起不来，realRecording 会保持 false，空转超时才能生效。
        realRecording = false;
        // ★ 先停相机帧源，再封口编码器，避免 EOS 前还在塞帧导致 MP4 无 moov
        try { if (session != null) { session.close(); session = null; } } catch (Exception ignored) { }
        try { if (camera != null) { camera.close(); camera = null; } } catch (Exception ignored) { }
        try {
            if (encoder != null) {
                encoder.stop();
            } else if (recorder != null) {
                try { recorder.stop(); } catch (Exception ignored) { }
                recorder.reset();
                recorder.release();
            }
        } catch (Exception ignored) { } finally {
            encoder = null;
            recorder = null;
            useCodec = false;
        }
        // v1.9：必须在编码器 stop() 之后（moov 已落盘）再追加 free box；
        // 否则 box 被 muxer 后续写入覆盖，内嵌数据丢失。
        if (gps != null) {
            try { gps.stopAndEmbed(); } catch (Exception ignored) { }
            gps = null;
        }

        // 视频流自检：无视频轨（只有音频）时自动切兼容模式，避免整趟白录
        final java.io.File finished = currentVideo;
        if (finished != null && finished.isFile() && finished.length() > 0) {
            VideoProbe.Result vp = VideoProbe.check(finished);
            String desc = vp.describe();
            healthText = desc;
            if (!vp.healthy()) {
                // 无画面或畸形尺寸（条纹）：若当前不在兼容模式则强制降级；
                // 已在兼容模式仍异常，说明尺寸白名单另有遗漏，标记通知提示用户
                if (cfg.compatRaw() != 1) {
                    cfg.forceCompatMode();
                    healthText = desc + " → 已切兼容模式";
                    main.post(() -> updateNoti("⚠ 画面异常，已自动切兼容模式"));
                } else {
                    main.post(() -> updateNoti("⚠ 兼容模式下画面仍异常，请反馈"));
                }
            }
        }
        // v2.6：撞击后恢复录像的首段封口后，复制进同一事件目录。
        // 放在 free box 写入与画面自检之后，复制的是含完整内嵌数据的成品 .dat。
        if (pendingEventDir != null && postCrashVideo != null
                && finished != null && finished.equals(postCrashVideo)) {
            try {
                storage.copyIntoEvent(pendingEventDir, finished, storage.srtFileFor(finished));
            } catch (Exception ignored) { }
            postCrashVideo = null;
            pendingEventDir = null;
        }
        // 每段封口后在独立线程自动导出，文件管理器「下载/Dashcam」直接可见
        if (cfg.autoExport() && exportHandler != null) {
            exportHandler.post(() -> ExportUtil.exportNew(DashcamService.this));
        }
    }

    private void stopAll() {
        running = false;
        stopping = true;
        effectiveTravelMode = -1;   // v2.6：停录后主界面回到用户设置档位
        stopCrashDetector();
        BlackBox.get().stop();   // v2.5：停止黑匣子传感器

        segmentHandler.removeCallbacks(segmentTask);
        cancelWatchdog();
        bg.post(new Runnable() {
            @Override public void run() {
                releaseCamera();
                releaseLocks();
                stopping = false;
                stopSelf();
            }
        });
    }

    @Override public void onDestroy() {
        running = false;
        effectiveTravelMode = -1;
        SatTime.get().stop();
        stopCrashDetector();
        BlackBox.get().stop();
        segmentHandler.removeCallbacks(segmentTask);
        cancelWatchdog();
        bg.post(new Runnable() {
            @Override public void run() {
                try { releaseCamera(); } catch (Exception ignored) { }
                releaseLocks();
            }
        });
        if (instanceGuard != null) {
            instanceGuard.release();
            instanceGuard = null;
        }
        super.onDestroy();
    }
}
