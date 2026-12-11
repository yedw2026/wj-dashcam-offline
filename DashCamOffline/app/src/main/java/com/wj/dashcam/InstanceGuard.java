package com.wj.dashcam;

import android.app.ActivityManager;
import android.content.Context;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;

/**
 * v2.3：单实例守卫。防止同一程序的多个副本/多次启动同时录像。
 *
 * 两层检测：
 *  1) 文件独占锁：应用私有目录 .instance.lock，进程存活期间持锁；
 *     进程被杀时系统自动释放锁，不会残留"假占用"。
 *     同一包名的不同版本共享私有目录，因此旧版未退出的进程也能被挡住。
 *  2) 运行服务扫描：ActivityManager 查本包名是否已有 DashcamService 在跑，
 *     作为文件锁之外的补充判定。
 *
 * 注意：厂商"应用分身/双开"会隔离私有目录与包名，属于另一个应用实例，
 * 本机制无法跨分身检测；已如实告知用户。
 */
public class InstanceGuard {
    private FileLock lock;
    private RandomAccessFile raf;

    /** 尝试获取独占锁。成功返回守卫（退出时须 release），失败返回 null 表示已有实例。 */
    public static InstanceGuard acquire(Context ctx) {
        try {
            File dir = ctx.getFilesDir();
            if (dir == null) return null;
            File f = new File(dir, ".instance.lock");
            RandomAccessFile r = new RandomAccessFile(f, "rw");
            FileChannel ch = r.getChannel();
            FileLock fl = ch.tryLock();
            if (fl == null) {
                try { r.close(); } catch (Exception ignored) { }
                return null;
            }
            InstanceGuard g = new InstanceGuard();
            g.lock = fl;
            g.raf = r;
            return g;
        } catch (Exception e) {
            // 同一 JVM 内重复获取会抛 OverlappingFileLockException —— 同样视为已有实例
            return null;
        }
    }

    public void release() {
        try { if (lock != null && lock.isValid()) lock.release(); } catch (Exception ignored) { }
        try { if (raf != null) raf.close(); } catch (Exception ignored) { }
        lock = null;
        raf = null;
    }

    /** 本包名的录像服务是否已在运行。 */
    public static boolean serviceRunning(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            for (ActivityManager.RunningServiceInfo info : am.getRunningServices(64)) {
                if (info.service == null) continue;
                if (ctx.getPackageName().equals(info.service.getPackageName())
                        && DashcamService.class.getName().equals(info.service.getClassName())) {
                    return true;
                }
            }
        } catch (Exception ignored) { }
        return false;
    }
}
