package com.wj.dashcam;

import android.content.Context;
import android.location.Location;
import android.location.LocationManager;
import android.location.OnNmeaMessageListener;
import android.os.SystemClock;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 卫星授时（v1.7）—— 解决「无网无卡、关机丢时钟」场景下字幕时间错误。
 *
 * 原理：GPS/北斗接收机从卫星星历解算 UTC 时间，经 NMEA 语句输出，
 *       完全不依赖手机系统时钟。即使手机时间回到 1970 或出厂日期，
 *       只要定位成功，卫星时间依然准确。
 *
 * 时间源优先级：
 *   1) $xxZDA  —— 年月日时分秒俱全，最优
 *   2) $xxRMC  —— 年月日时分秒 + 定位有效标志
 *   3) $xxGGA  —— 只有时分秒，日期沿用最近一次 ZDA/RMC
 *   4) Location.getTime() —— 部分 ROM 用系统时间，仅作兜底且过滤明显错误值
 *
 * 说明：普通 APP 无权修改系统时间（需系统签名/root），本类只提供可信时间给字幕/CSV。
 */
public class SatTime {
    private static final SatTime INSTANCE = new SatTime();
    public static SatTime get() { return INSTANCE; }

    private static final long STALE_MS = 10 * 60 * 1000L;   // 超过 10 分钟视为过期

    private volatile String beijingText = null;   // yyyy-MM-dd HH:mm:ss（北京时间）
    private volatile String beijingClock = null;  // HH:mm:ss
    private volatile long utcEpochMs = -1;
    private volatile String source = "";
    private volatile long lastUpdateElapsed = -1;
    private volatile int lastYear = -1, lastMonth = -1, lastDay = -1;

    private LocationManager lm;
    private OnNmeaMessageListener nmea;

    public void start(Context ctx) {
        if (lm != null) return;                       // 幂等，避免重复注册
        try {
            lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;
            nmea = (message, timestamp) -> parse(message);
            lm.addNmeaListener(nmea);
        } catch (Exception e) {
            lm = null;
            nmea = null;
        }
    }

    public void stop() {
        if (lm != null && nmea != null) {
            try { lm.removeNmeaListener(nmea); } catch (Exception ignored) { }
        }
        lm = null;
        nmea = null;
    }

    /** 卫星北京时间，格式 yyyy-MM-dd HH:mm:ss；无有效卫星时间返回 null。 */
    public synchronized String beijingText() {
        if (beijingText == null) return null;
        if (SystemClock.elapsedRealtime() - lastUpdateElapsed > STALE_MS) return null;
        return beijingText;
    }

    /** 卫星北京时间，格式 HH:mm:ss；无有效卫星时间返回 null。 */
    public synchronized String beijingClock() {
        if (beijingClock == null) return null;
        if (SystemClock.elapsedRealtime() - lastUpdateElapsed > STALE_MS) return null;
        return beijingClock;
    }

    public synchronized String source() { return source; }
    public synchronized boolean available() { return beijingText() != null; }

    /** 自检显示用：卫星时间状态摘要。 */
    public synchronized String describe() {
        String t = beijingText();
        if (t == null) return "卫星时间：等待定位（无网无卡时约 30 秒–2 分钟）";
        return "卫星时间：" + t + "（北京时间，来源 " + source + "）";
    }

    private void parse(String msg) {
        if (msg == null || msg.length() < 12 || msg.charAt(0) != '$') return;
        int star = msg.indexOf('*');
        String body = star > 0 ? msg.substring(1, star) : msg.substring(1);
        String[] f = body.split(",");
        if (f.length < 2) return;
        String type = f[0];
        try {
            if (type.endsWith("ZDA") && f.length >= 5) {
                // $GNZDA,172535.000,28,11,2026,00,00*XX
                apply(f[1], intOf(f[2]), intOf(f[3]), intOf(f[4]), "ZDA");
            } else if (type.endsWith("RMC") && f.length >= 10 && "A".equals(f[2])) {
                // $GNRMC,172535.000,A,lat,N,lon,E,0.00,0.00,281126,,,A*XX
                String date = f[9];
                if (date != null && date.length() == 6) {
                    apply(f[1], intOf(date.substring(0, 2)), intOf(date.substring(2, 4)),
                            2000 + intOf(date.substring(4, 6)), "RMC");
                }
            } else if (type.endsWith("GGA") && lastYear > 0) {
                // $GNGGA,172535.000,... 无日期，沿用 ZDA/RMC 的最近日期
                apply(f[1], lastDay, lastMonth, lastYear, "GGA");
            }
        } catch (Exception ignored) { }
    }

    /** Location 兜底：仅 GPS provider 且时间看起来合理时采用，不覆盖更好的 NMEA 时间。 */
    public synchronized void fromLocation(Location l) {
        if (l == null || available()) return;
        if (!LocationManager.GPS_PROVIDER.equals(l.getProvider())) return;
        long t = l.getTime();
        if (t < 1_000_000_000_000L) return;   // 2001 年以前，判为系统时钟错乱
        SimpleDateFormat bj = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        bj.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        SimpleDateFormat clk = new SimpleDateFormat("HH:mm:ss", Locale.US);
        clk.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        beijingText = bj.format(new Date(t));
        beijingClock = clk.format(new Date(t));
        utcEpochMs = t;
        source = "GPS定位";
        lastUpdateElapsed = SystemClock.elapsedRealtime();
    }

    private synchronized void apply(String time, int day, int month, int year, String src) {
        if (time == null || time.length() < 6) return;
        int hh = intOf(time.substring(0, 2));
        int mm = intOf(time.substring(2, 4));
        int ss = intOf(time.substring(4, 6));
        if (hh > 23 || mm > 59 || ss > 59) return;
        if (year < 2000 || year > 2100 || month < 1 || month > 12 || day < 1 || day > 31) return;

        int ms = 0;
        if (time.length() >= 9 && time.charAt(6) == '.') {
            try { ms = intOf(time.substring(7, 9)); } catch (Exception ignored) { }
        }

        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        cal.clear();
        cal.set(year, month - 1, day, hh, mm, ss);
        cal.set(Calendar.MILLISECOND, ms);
        utcEpochMs = cal.getTimeInMillis();

        lastYear = year;
        lastMonth = month;
        lastDay = day;

        SimpleDateFormat bj = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        bj.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        SimpleDateFormat clk = new SimpleDateFormat("HH:mm:ss", Locale.US);
        clk.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        beijingText = bj.format(new Date(utcEpochMs));
        beijingClock = clk.format(new Date(utcEpochMs));
        source = src;
        lastUpdateElapsed = SystemClock.elapsedRealtime();
    }

    private static int intOf(String s) {
        try { return Integer.parseInt(s); } catch (Exception e) { return -1; }
    }
}
