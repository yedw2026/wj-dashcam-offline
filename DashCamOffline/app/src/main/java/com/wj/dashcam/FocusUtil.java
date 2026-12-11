package com.wj.dashcam;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CameraMetadata;

/**
 * 对焦控制（v1.6.3）：行车记录专用。
 *
 * 问题：CONTINUOUS_VIDEO 连续自动对焦会被挡风玻璃反光、仪表台、近处贴纸拉焦，
 *      导致远处路况发虚。行车记录应锁定无穷远。
 *
 * 无穷远写法：AF_MODE_OFF + LENS_FOCUS_DISTANCE=0（屈光度 0 = 无穷远）。
 * 但并非所有机型支持手动对焦，强行写不支持的键会抛异常/导致无画面。
 * 因此先探测能力，分三档：
 *   ① 支持 AF_MODE_OFF 且对焦距离已标定 → 锁无穷远（最理想）
 *   ② 只有 EDOF / FIXED / 固定焦距镜头 → 不动（本来就是全景深，不跑焦）
 *   ③ 探测失败 → 保守回退 CONTINUOUS_VIDEO（与旧版行为一致）
 */
public final class FocusUtil {
    private FocusUtil() { }

    public static final class Info {
        public final boolean canManual;      // 能否手动设对焦距离
        public final boolean fixedFocus;     // 固定焦距（无需对焦）
        public final int mode;               // 最终采用的 AF 模式
        public final String label;           // 中文描述
        Info(boolean canManual, boolean fixedFocus, int mode, String label) {
            this.canManual = canManual;
            this.fixedFocus = fixedFocus;
            this.mode = mode;
            this.label = label;
        }
        public String label() { return label; }
    }

    /** 探测后置摄像头的对焦能力，只读，不占相机。 */
    public static Info probe(Context ctx) {
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return probe((CameraCharacteristics) null);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                return probe(ch);
            }
        } catch (Exception ignored) { }
        return probe((CameraCharacteristics) null);
    }

    static Info probe(CameraCharacteristics ch) {
        if (ch == null) return new Info(false, false,
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                "无法探测 · 回退连续对焦");

        int[] modes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (modes == null || modes.length == 0) return new Info(false, true,
                CameraMetadata.CONTROL_AF_MODE_OFF, "固定焦距（无需对焦）");

        boolean hasOff = contains(modes, CameraMetadata.CONTROL_AF_MODE_OFF);
        boolean hasEdof = contains(modes, CameraMetadata.CONTROL_AF_MODE_EDOF);
        Float minDist = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        Integer calib = ch.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION);
        boolean calibrated = calib != null
                && calib == CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED;
        // 最小对焦距离为 0 或 null 表示固定焦距镜头
        boolean fixed = minDist == null || minDist <= 0.0001f;

        if (hasOff && !fixed && calibrated) {
            return new Info(true, false, CameraMetadata.CONTROL_AF_MODE_OFF,
                    "可锁无穷远（已标定）");
        }
        if (hasOff && !fixed) {
            return new Info(true, false, CameraMetadata.CONTROL_AF_MODE_OFF,
                    "可锁无穷远（近似标定）");
        }
        if (fixed || hasEdof) {
            return new Info(false, true, CameraMetadata.CONTROL_AF_MODE_OFF,
                    "固定焦距 / EDOF（全程清晰，不跑焦）");
        }
        return new Info(false, false, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                "仅连续对焦（回退旧行为）");
    }

    /**
     * 写 CaptureRequest。enabled=false 时保持旧版连续对焦（给用户一个回退开关）。
     * 返回状态文本，供通知与自检显示。
     */
    static String apply(CaptureRequest.Builder req, CameraCharacteristics ch, boolean enabled) {
        Info info = probe(ch);
        if (enabled && info.canManual) {
            // 无穷远：屈光度 0.0f。设 AF_MODE_OFF 后再写距离，顺序不能反。
            // 华为等机型对未声明支持的键会抛异常，用 try-catch 保底回退，绝不让录像中断。
            try {
                req.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
                req.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.0f);
                return "无穷远对焦";
            } catch (Exception ignored) {
                return fallback(req);
            }
        }
        if (enabled && info.fixedFocus) {
            // 固定焦距/EDOF：不写 AF_MODE，避免部分机型不接受 OFF
            return "固定对焦";
        }
        return fallback(req);
    }

    private static String fallback(CaptureRequest.Builder req) {
        try {
            req.set(CaptureRequest.CONTROL_AF_MODE,
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        } catch (Exception ignored) { }
        return "连续对焦（回退）";
    }

    private static boolean contains(int[] arr, int v) {
        for (int x : arr) if (x == v) return true;
        return false;
    }
}
