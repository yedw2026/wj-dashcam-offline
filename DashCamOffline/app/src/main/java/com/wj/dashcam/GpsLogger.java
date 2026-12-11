package com.wj.dashcam;

import android.content.Context;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * v1.9：定位采集改为「全部数据内嵌 + 明文简字幕」双通道。
 *  - 详细数据在内存中累积，段末随 FreeBox 追加进 .dat 尾部 free box；
 *  - 明文 .srt 仅保留时间轴 + 车速（时间+车速），便于播放器直接加载；
 *  - 不再生成 .gps.csv / .wj，Dashcam 目录只剩 .dat 与 .srt。
 * v2.5：每条记录追加 9 个黑匣子字段（有符号加速度等），共 29 字段；
 *        碰撞瞬间把高频波形写入 meta 区的 impact_trace 行。
 * v2.6：再追加 6 个方向字段（gyroX/gyroY/azimuth/pitch/roll/oriDelta），共 35 字段；
 *        恢复实时车速回调（供服务按车速选用合适的碰撞档位，界面不显示相关说明）。
 * 全部本地运行，不联网、不上传。
 */
public class GpsLogger {
    /** v2.6：实时车速回调（km/h）。服务据此选用合适的碰撞检测档位。 */
    public interface SpeedListener { void onSpeed(float kmh); }

    private final Context ctx;
    private final File videoFile;
    private final File srtFile;
    private final Handler handler;
    private final long videoStartElapsedMs;
    private final String extraMeta;
    private final SpeedListener speedListener;

    private SrtLogger srt;
    private boolean running = false;
    private int seq = 0;
    private final List<String> records = new ArrayList<>();

    private int gpsSats = 0, beiDouSats = 0, glonassSats = 0, galileoSats = 0;
    private volatile Location lastLocation = null;
    /** v2.5：本段首条记录的北京时间，用于补真正的段开始时刻。 */
    private String firstRecordBeijing = null;
    /** v2.5：碰撞瞬间导出的高频波形（meta 区 impact_trace 行）。 */
    private final StringBuilder impactTrace = new StringBuilder();

    // v2.1：无卫星定位时的心跳。超过 HEARTBEAT_GAP_MS 没有真实定位回调，
    // 就强制写一条「速度为0或无GPS/北斗信号」，保证时间线连续。
    private static final long HEARTBEAT_INTERVAL_MS = 2000L;
    private static final long HEARTBEAT_GAP_MS = 1900L;
    public static final String HEARTBEAT_SRT_TEXT = "速度为0或无GPS/北斗信号";
    public static final String HEARTBEAT_EVENT = "NO_GNSS";
    private long lastWriteRealtimeMs = 0L;

    /** 心跳任务运行在本段录制的 bg Handler 上，不额外起线程。 */
    private final Runnable heartbeatTask = new Runnable() {
        @Override public void run() {
            if (!running) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastWriteRealtimeMs >= HEARTBEAT_GAP_MS) {
                writeHeartbeat(now);
                lastWriteRealtimeMs = now;
            }
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS);
        }
    };

    private final GnssStatus.Callback gnssCb = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus status) {
            gpsSats = beiDouSats = glonassSats = galileoSats = 0;
            for (int i = 0; i < status.getSatelliteCount(); i++) {
                if (!status.usedInFix(i)) continue;
                switch (status.getConstellationType(i)) {
                    case GnssStatus.CONSTELLATION_GPS: gpsSats++; break;
                    case GnssStatus.CONSTELLATION_BEIDOU: beiDouSats++; break;
                    case GnssStatus.CONSTELLATION_GLONASS: glonassSats++; break;
                    case GnssStatus.CONSTELLATION_GALILEO: galileoSats++; break;
                    default: break;
                }
            }
        }
    };

    private final LocationListener locListener = new LocationListener() {
        @Override public void onLocationChanged(Location l) { write(l); }
        @Override public void onStatusChanged(String p, int s, Bundle e) { }
        @Override public void onProviderEnabled(String p) { }
        @Override public void onProviderDisabled(String p) { }
    };

    /**
     * @param videoFile  当前 .dat 文件，段末把内嵌数据追加进去
     * @param srtFile    明文简字幕（时间+车速）
     * @param extraMeta  由调用方传入的录像参数（分辨率/码率/设备等），可为空
     */
    public GpsLogger(Context ctx, File videoFile, File srtFile, Handler handler,
                     long videoStartElapsedMs, String extraMeta) {
        this(ctx, videoFile, srtFile, handler, videoStartElapsedMs, extraMeta, null);
    }

    /** v2.6：带实时车速回调的构造；speedListener 可为 null。 */
    public GpsLogger(Context ctx, File videoFile, File srtFile, Handler handler,
                     long videoStartElapsedMs, String extraMeta, SpeedListener speedListener) {
        this.ctx = ctx;
        this.videoFile = videoFile;
        this.srtFile = srtFile;
        this.handler = handler;
        this.videoStartElapsedMs = videoStartElapsedMs;
        this.extraMeta = extraMeta;
        this.speedListener = speedListener;
    }

    public void start() {
        if (running) return;
        try {
            if (srtFile != null) {
                srt = new SrtLogger(srtFile);
                srt.start();
            }
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000, 3, locListener);
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000, 3, locListener);
            lm.registerGnssStatusCallback(gnssCb);
            running = true;
            lastWriteRealtimeMs = SystemClock.elapsedRealtime();
            handler.postDelayed(heartbeatTask, HEARTBEAT_INTERVAL_MS);
        } catch (Exception e) {
            running = false;
        }
    }

    /**
     * 段末调用：先由调用方停止编码器（moov 已写入），再调本方法把详细数据
     * 以 free box 形式追加到 .dat 末尾，并收尾字幕。
     * 返回是否成功写入内嵌数据。
     */
    public synchronized boolean stopAndEmbed() {
        if (!running) return false;
        running = false;
        handler.removeCallbacks(heartbeatTask);
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null) {
                lm.removeUpdates(locListener);
                lm.unregisterGnssStatusCallback(gnssCb);
            }
        } catch (Exception ignored) { }

        if (srt != null) { srt.stop(); srt = null; }
        return embed();
    }

    /** 兼容旧调用：只停不写；新路径请用 stopAndEmbed()。 */
    public void stop() { stopAndEmbed(); }

    private boolean embed() {
        if (videoFile == null || !videoFile.isFile()) return false;
        StringBuilder meta = new StringBuilder();
        meta.append("WJDASH_EMBEDDED_DATA v2.6\n");
        meta.append("video=").append(videoFile.getName()).append("\n");
        meta.append("device=").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append('\n');
        meta.append("android=").append(Build.VERSION.RELEASE)
                .append(" api").append(Build.VERSION.SDK_INT).append('\n');
        meta.append("app_version=v2.8\n");
        // v2.5：原 segment_start_* 实际是封口时刻，改名澄清；另补真正的段开始时刻
        String nowBeijing = safeTime(SatTime.get().beijingText());
        String nowSystem = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date());
        String beginBeijing = firstRecordBeijing == null ? nowBeijing : firstRecordBeijing;
        meta.append("segment_begin_beijing=").append(beginBeijing).append('\n');
        meta.append("segment_end_beijing=").append(nowBeijing).append('\n');
        meta.append("segment_end_system=").append(nowSystem).append('\n');
        if (extraMeta != null && !extraMeta.isEmpty()) {
            meta.append(extraMeta.endsWith("\n") ? extraMeta : extraMeta + "\n");
        }
        meta.append("fields=").append(FreeBox.FIELD_LINE).append('\n');
        meta.append("note=时间轴 relMs 以本段录像开始为 0 点；北京时由 GPS/北斗 NMEA 授时，无卫星时回退系统时间\n");
        meta.append("heartbeat=每2秒检查，超过1.9秒无定位回调则写一条 event=NO_GNSS 记录（坐标/车速写0），"
                + "字幕写「速度为0或无GPS/北斗信号」\n");
        meta.append("blackbox=accX/accY/accZ 为含重力三轴加速度(m/s²)，linX/linY/linZ 为去重力线性加速度(m/s²)，"
                + "gyroX/gyroY/gyroZ 为三轴角速度(rad/s)，accMag 为合加速度(m/s²)，"
                + "impact 为本周期最大有符号冲击变化量(m/s²)；全部有符号，撞击/急刹通常为负值\n");
        meta.append("orientation=azimuth/pitch/roll 为手机方向角(度，由旋转矢量传感器求得；-999 表示该机型无此传感器)，"
                + "oriDelta 为相对上一条记录的方向变化量(度)，用于记录手机方向改变\n");
        if (impactTrace.length() > 0) meta.append(impactTrace);
        return FreeBox.append(videoFile, meta.toString(), records);
    }

    private static String safeTime(String s) { return s == null ? "--" : s; }

    /** 供调用方读取已采集条数（自检显示）。 */
    public synchronized int recordCount() { return records.size(); }

    private synchronized void write(Location l) {
        if (!running || l == null) return;
        lastLocation = l;
        long elapsedMs = (l.getElapsedRealtimeNanos() / 1_000_000L) - videoStartElapsedMs;
        if (elapsedMs < 0) elapsedMs = 0;

        SatTime.get().fromLocation(l);
        final String satTime = SatTime.get().beijingText();
        final String timeSrc = satTime != null ? SatTime.get().source() : "system";

        String systemT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date(l.getTime()));
        String beijingT = satTime != null
                ? satTime + systemT.substring(systemT.length() - 4)
                : systemT;

        lastWriteRealtimeMs = SystemClock.elapsedRealtime();
        // v2.6：把实时车速交给服务，用于选用合适的碰撞检测档位（界面不显示相关说明）
        if (speedListener != null && l.hasSpeed()) {
            try { speedListener.onSpeed(l.getSpeed() * 3.6f); } catch (Exception ignored) { }
        }
        addRecord(l, elapsedMs, beijingT, timeSrc, systemT, "");

        if (srt != null) {
            // 明文简字幕：仅时间（SRT 时间轴）+ 车速
            srt.add(elapsedMs, SrtLogger.buildSimpleText(l));
        }
    }

    /**
     * v2.1：无定位心跳。坐标写 0 并在 event 字段标 NO_GNSS，明确区分"没信号"与"真的在 0 点"。
     * 字幕正文固定为「速度为0或无GPS/北斗信号」，不再输出误导性的 000 km/h。
     */
    private synchronized void writeHeartbeat(long nowRealtime) {
        if (!running) return;
        long elapsedMs = nowRealtime - videoStartElapsedMs;
        if (elapsedMs < 0) elapsedMs = 0;

        String systemT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date());
        String satTime = SatTime.get().beijingText();
        String timeSrc = satTime != null ? SatTime.get().source() : "system";
        String beijingT = satTime != null
                ? satTime + systemT.substring(systemT.length() - 4)
                : systemT;

        if (firstRecordBeijing == null) firstRecordBeijing = beijingT;
        // 记录最后已知定位的卫星数，但坐标/车速一律写无效值(0)，event 标 NO_GNSS
        records.add(FreeBox.buildRecord(++seq, elapsedMs, beijingT, timeSrc, systemT,
                0f, 0.0, 0.0, 0.0, 0f,
                gpsSats, beiDouSats, glonassSats, galileoSats,
                "none", 0f, System.currentTimeMillis(), 0f, 0f, HEARTBEAT_EVENT,
                BlackBox.get().snapshot()));

        if (srt != null) srt.add(elapsedMs, HEARTBEAT_SRT_TEXT);
    }

    private void addRecord(Location l, long elapsedMs, String beijingT, String timeSrc,
                           String systemT, String event) {
        float kmh = l.hasSpeed() ? l.getSpeed() * 3.6f : 0f;
        float acc = l.hasAccuracy() ? l.getAccuracy() : 0f;
        float vAcc = 0f, sAcc = 0f;
        if (Build.VERSION.SDK_INT >= 26) {
            vAcc = l.hasVerticalAccuracy() ? l.getVerticalAccuracyMeters() : 0f;
            sAcc = l.hasSpeedAccuracy() ? l.getSpeedAccuracyMetersPerSecond() : 0f;
        }
        if (firstRecordBeijing == null) firstRecordBeijing = beijingT;
        records.add(FreeBox.buildRecord(++seq, elapsedMs, beijingT, timeSrc, systemT,
                kmh, l.getLatitude(), l.getLongitude(),
                l.hasAltitude() ? l.getAltitude() : 0.0,
                l.hasBearing() ? l.getBearing() : 0f,
                gpsSats, beiDouSats, glonassSats, galileoSats,
                l.getProvider(), acc, l.getTime(), vAcc, sAcc, event,
                BlackBox.get().snapshot()));
    }

    /**
     * 碰撞标记：写入内嵌数据的 event 字段（不再污染明文简字幕）。
     * v2.5：同时把碰撞前最多 3 秒的高频加速度波形导入 meta 区 impact_trace 行，
     * 并把本次有符号冲击值写进记录，供事后还原撞击过程。
     */
    public synchronized void markCrash(float peakG) {
        if (!running) return;
        String ev = "CRASH_" + String.format(Locale.US, "%.1f", peakG) + "g";
        long nowRealtime = SystemClock.elapsedRealtime();
        long t = nowRealtime - videoStartElapsedMs;
        if (t < 0) t = 0;
        try {
            String tr = BlackBox.get().trace(nowRealtime);
            if (!tr.isEmpty()) impactTrace.append("impact_event=").append(ev).append('\n').append(tr);
        } catch (Exception ignored) { }
        BlackBox.Snap bb = BlackBox.get().snapshot();
        Location l = lastLocation;
        if (l != null) {
            String systemT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                    .format(new Date(l.getTime()));
            addRecordWithSnap(l, t, safeTime(SatTime.get().beijingText()),
                    SatTime.get().source(), systemT, ev, bb);
        } else {
            records.add(FreeBox.buildRecord(++seq, t, safeTime(SatTime.get().beijingText()),
                    SatTime.get().source(), "--", 0f, 0, 0, 0, 0,
                    gpsSats, beiDouSats, glonassSats, galileoSats, "none", 0f, 0L, 0f, 0f, ev, bb));
        }
    }

    /** 碰撞记录专用：复用已取的快照，避免重复 snapshot 把冲击峰值清零。 */
    private void addRecordWithSnap(Location l, long elapsedMs, String beijingT, String timeSrc,
                                   String systemT, String event, BlackBox.Snap bb) {
        float kmh = l.hasSpeed() ? l.getSpeed() * 3.6f : 0f;
        float acc = l.hasAccuracy() ? l.getAccuracy() : 0f;
        float vAcc = 0f, sAcc = 0f;
        if (Build.VERSION.SDK_INT >= 26) {
            vAcc = l.hasVerticalAccuracy() ? l.getVerticalAccuracyMeters() : 0f;
            sAcc = l.hasSpeedAccuracy() ? l.getSpeedAccuracyMetersPerSecond() : 0f;
        }
        if (firstRecordBeijing == null) firstRecordBeijing = beijingT;
        records.add(FreeBox.buildRecord(++seq, elapsedMs, beijingT, timeSrc, systemT,
                kmh, l.getLatitude(), l.getLongitude(),
                l.hasAltitude() ? l.getAltitude() : 0.0,
                l.hasBearing() ? l.getBearing() : 0f,
                gpsSats, beiDouSats, glonassSats, galileoSats,
                l.getProvider(), acc, l.getTime(), vAcc, sAcc, event, bb));
    }

    /** 碰撞事件报告用：最后已知定位与卫星数。 */
    public String snapshot() {
        Location l = lastLocation;
        if (l == null) {
            return "最后定位：无（隧道/室内或定位未开启）";
        }
        float kmh = l.hasSpeed() ? l.getSpeed() * 3.6f : 0f;
        return String.format(Locale.US,
                "最后定位：纬度 %.7f 经度 %.7f | 车速 %.0f km/h | 海拔 %.0f m | 北斗 %d 星 GPS %d 星 GLONASS %d 星 Galileo %d 星 | 定位来源 %s",
                l.getLatitude(), l.getLongitude(), kmh,
                l.hasAltitude() ? l.getAltitude() : 0.0,
                beiDouSats, gpsSats, glonassSats, galileoSats, l.getProvider());
    }

    public boolean isRunning() { return running; }
}
