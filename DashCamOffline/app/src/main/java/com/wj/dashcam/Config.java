package com.wj.dashcam;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.Locale;

/** 预设参数：全部保存在手机本地，不联网、不上传。 */
public class Config {
    private static final String PREF = "dashcam_cfg";

    private static final String K_SEGMENT_MIN = "segment_min";
    private static final String K_QUALITY = "quality";      // 0=1080p, 1=720p
    private static final String K_AUDIO = "audio";
    private static final String K_GNSS = "gnss";
    private static final String K_SUBTITLE = "subtitle";
    private static final String K_KEEP_GB = "keep_gb";
    private static final String K_KEEP_SCREEN = "keep_screen";
    private static final String K_CRASH = "crash";
    private static final String K_CRASH_SENS = "crash_sens";      // 0=高 1=中 2=低
    private static final String K_CRASH_PREV = "crash_prev";
    private static final String K_STAB = "stabilization";
    private static final String K_AUTO_EXPORT = "auto_export";
    // v1.6 新增
    private static final String K_TRAVEL = "travel_mode";         // 0=汽车 1=电动车 2=自行车 3=步行
    private static final String K_EIS = "eis";                    // 电子防抖：部分机型致无画面，默认关
    private static final String K_COMPAT = "compat_mode";         // 0=自动 1=强制兼容 2=关闭兼容
    private static final String K_FOCUS_INF = "focus_infinity";   // 锁定无穷远对焦（防近物拉焦）
    // v1.8 新增
    private static final String K_SUBTITLE_MODE = "subtitle_mode"; // 0=简单srt 1=详细wj 2=两者
    // v1.8.2 新增：免责声明同意版本（条款变更时 +1 强制重新同意）
    private static final String K_DISCLAIMER_VER = "disclaimer_ver";
    private static final int DISCLAIMER_VER = 1;

    private final SharedPreferences sp;

    public Config(Context c) {
        sp = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public int segmentMinutes() { return sp.getInt(K_SEGMENT_MIN, 3); }
    public void setSegmentMinutes(int v) { sp.edit().putInt(K_SEGMENT_MIN, v).apply(); }

    public int quality() { return sp.getInt(K_QUALITY, 0); }
    public void setQuality(int v) { sp.edit().putInt(K_QUALITY, v).apply(); }

    public boolean audio() { return sp.getBoolean(K_AUDIO, false); }
    public void setAudio(boolean v) { sp.edit().putBoolean(K_AUDIO, v).apply(); }

    public boolean gnss() { return sp.getBoolean(K_GNSS, true); }
    public void setGnss(boolean v) { sp.edit().putBoolean(K_GNSS, v).apply(); }

    public boolean subtitle() { return sp.getBoolean(K_SUBTITLE, true); }
    public void setSubtitle(boolean v) { sp.edit().putBoolean(K_SUBTITLE, v).apply(); }

    public int keepGb() { return sp.getInt(K_KEEP_GB, 8); }
    public void setKeepGb(int v) { sp.edit().putInt(K_KEEP_GB, v).apply(); }

    public boolean keepScreen() { return sp.getBoolean(K_KEEP_SCREEN, true); }
    public void setKeepScreen(boolean v) { sp.edit().putBoolean(K_KEEP_SCREEN, v).apply(); }

    public boolean crashEnabled() { return sp.getBoolean(K_CRASH, true); }
    public void setCrashEnabled(boolean v) { sp.edit().putBoolean(K_CRASH, v).apply(); }

    public int crashSensitivity() { return sp.getInt(K_CRASH_SENS, 1); }
    public void setCrashSensitivity(int v) { sp.edit().putInt(K_CRASH_SENS, v).apply(); }

    /** 碰撞时是否连带封存前一段录像（保留撞击前画面） */
    public boolean crashKeepPrev() { return sp.getBoolean(K_CRASH_PREV, true); }
    public void setCrashKeepPrev(boolean v) { sp.edit().putBoolean(K_CRASH_PREV, v).apply(); }

    /** 光学防抖（硬件级，不裁画面、不影响帧输出） */
    public boolean stabilization() { return sp.getBoolean(K_STAB, true); }
    public void setStabilization(boolean v) { sp.edit().putBoolean(K_STAB, v).apply(); }

    /** v1.8：自动导出默认关闭，改为界面上专用「导出」按钮手动触发 */
    public boolean autoExport() { return sp.getBoolean(K_AUTO_EXPORT, false); }
    public void setAutoExport(boolean v) { sp.edit().putBoolean(K_AUTO_EXPORT, v).apply(); }

    /** v1.8：字幕模式 0=简单(.srt 仅时间+车速) 1=详细(.wj 全参数文本) 2=两者 */
    public int subtitleMode() { int v = sp.getInt(K_SUBTITLE_MODE, 2); return (v >= 0 && v <= 2) ? v : 2; }
    public void setSubtitleMode(int v) { sp.edit().putInt(K_SUBTITLE_MODE, v).apply(); }

    public boolean simpleSrt() { return subtitleMode() == 0 || subtitleMode() == 2; }
    public boolean detailWj() { return subtitleMode() == 1 || subtitleMode() == 2; }

    /** v1.8.2：免责声明是否已同意当前版本 */
    public boolean disclaimerAgreed() { return sp.getInt(K_DISCLAIMER_VER, 0) >= DISCLAIMER_VER; }
    public void setDisclaimerAgreed() { sp.edit().putInt(K_DISCLAIMER_VER, DISCLAIMER_VER).apply(); }

    /** 交通方式：0=汽车 1=电动车 2=自行车 3=步行；仅影响碰撞检测参数 */
    public int travelMode() { int v = sp.getInt(K_TRAVEL, 0); return (v >= 0 && v <= 3) ? v : 0; }
    public void setTravelMode(int v) { sp.edit().putInt(K_TRAVEL, v).apply(); }

    /** 电子防抖：默认关闭。华为/荣耀等机型开启后可能导致相机无帧输出（只有音频） */
    public boolean eis() { return sp.getBoolean(K_EIS, false); }
    public void setEis(boolean v) { sp.edit().putBoolean(K_EIS, v).apply(); }

    /** 兼容模式：0=自动(华为/荣耀自动开启) 1=强制 2=关闭 */
    public int compatRaw() { int v = sp.getInt(K_COMPAT, 0); return (v >= 0 && v <= 2) ? v : 0; }
    public void setCompatRaw(int v) { sp.edit().putInt(K_COMPAT, v).apply(); }

    public boolean compatMode(Context c) {
        int v = compatRaw();
        if (v == 1) return true;
        if (v == 2) return false;
        String maker = Build.MANUFACTURER.toLowerCase(Locale.US);
        return maker.contains("huawei") || maker.contains("honor");
    }

    /** 锁定无穷远对焦：避免挡风玻璃反光/近处物体把焦点拉走。默认开，异常时可关回退连续对焦 */
    public boolean focusInfinity() { return sp.getBoolean(K_FOCUS_INF, true); }
    public void setFocusInfinity(boolean v) { sp.edit().putBoolean(K_FOCUS_INF, v).apply(); }

    /** 自检发现"只有音频"时永久强制兼容模式，避免下次录像重现 */
    public void forceCompatMode() { sp.edit().putInt(K_COMPAT, 1).apply(); }
}
