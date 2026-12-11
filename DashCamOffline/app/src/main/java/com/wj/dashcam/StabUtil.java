package com.wj.dashcam;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;

/**
 * 防抖能力探测与请求应用。
 * v1.6：OIS（硬件级）与 EIS（电子级）分开控制。
 * EIS 在部分华为/荣耀机型开启后会导致相机无帧输出（MP4 只有音频），故默认关闭。
 */
public class StabUtil {

    public static class Info {
        public boolean ois = false;
        public boolean eis = false;

        public String label() {
            if (ois && eis) return "OIS+EIS 防抖";
            if (ois) return "OIS 光学防抖";
            if (eis) return "EIS 电子防抖";
            return "本机不支持防抖";
        }
    }

    /** 读取后置摄像头静态能力，不打开相机、不占用摄像头。 */
    public static Info probe(Context ctx) {
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return new Info();
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                return read(ch);
            }
        } catch (Exception ignored) { }
        return new Info();
    }

    /**
     * 把防抖开关写进本次录像的 CaptureRequest，返回实际启用的描述。
     * @param ois 光学防抖（硬件，安全）
     * @param eis 电子防抖（软件裁切，部分机型致无画面）
     */
    public static String apply(CaptureRequest.Builder req, CameraCharacteristics ch,
                               boolean ois, boolean eis) {
        if (ch == null || (!ois && !eis)) return "防抖关";
        Info info = read(ch);
        boolean appliedOis = false, appliedEis = false;
        try {
            if (ois && info.ois) {
                req.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
                appliedOis = true;
            }
            if (eis && info.eis) {
                req.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
                appliedEis = true;
            }
        } catch (Exception ignored) { }
        if (appliedOis && appliedEis) return "OIS+EIS 防抖";
        if (appliedOis) return "OIS 防抖";
        if (appliedEis) return "EIS 防抖";
        return "防抖不可用";
    }

    /** 兼容旧调用 */
    public static String apply(CaptureRequest.Builder req, CameraCharacteristics ch, boolean enabled) {
        return apply(req, ch, enabled, false);
    }

    private static Info read(CameraCharacteristics ch) {
        Info info = new Info();
        int[] oisModes = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (oisModes != null) {
            for (int m : oisModes) {
                if (m == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) info.ois = true;
            }
        }
        int[] eisModes = ch.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
        if (eisModes != null) {
            for (int m : eisModes) {
                if (m == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) info.eis = true;
            }
        }
        return info;
    }
}
