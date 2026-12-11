# -*- coding: utf-8 -*-
"""
v2.8 碰撞阈值上调 —— 空跑 / 独立回读校验脚本（纯本地，无第三方库，不联网）

【它不是什么】
    这不是 APK 里的字节码执行，而是把 CrashDetector.java 的判定逻辑按同一套
    参数逐行复现，在装到真机之前独立验证：大幅提高基础阈值后「平时零触发」、
    且「真撞击不漏」。参数与 Java 源码一一对应。

【v2.8 相对 v2.7 的两处关键变化】
    ① 基础阈值大幅提高（汽车·中档 12 → 30 m/s²，约 2.5 倍）—— 用户 2026-12-02
       纠偏：撞击是小概率事件，平时不该发生；真撞击后要么记录中断（不产生覆盖），
       要么失控续录（撞击前后段已封存进独立 Events 目录，同样不会被覆盖），
       所以没必要为「怕漏」把阈值设低。「大幅提升阈值」是首选。
    ② 强冲击直通线必须与基础阈值解耦、固定为绝对量级。
       v2.7 是 baseThreshold × 2.2 = 26.4；若照搬到 30 的阈值会变成 66，
       真撞击（仿真 45）反被挡掉 → 漏报。v2.8 改为固定 STRONG_ABS=40
       （随钝化倍数放大，但不随基础阈值放大）+ HARD_ABS=70 绝对直通。

【参数来源】CrashDetector.java（汽车 · 中档灵敏度，出厂默认）
    v2.8: baseThreshold = 30.0     THRESHOLD[0][1]
          STRONG_ABS    = 40.0     HARD_ABS = 70.0
          strongLine    = 40.0 × dullF（随钝化）
          baseCooldown  = 12000 ms  COOLDOWN[0]
          quietLine     = max(3.0, 30*0.5) = 15.0 m/s²
    v2.7: baseThreshold = 12.0     strong = 12×2.2 = 26.4（不随钝化）
          quietLine     = 6.0
    共同: EMA_ALPHA=0.08  DISTURB_LIMIT=0.35
          ARM_DELAY_MS=2500   ARM_MAX_WAIT_MS=20000
          CONFIRM_MS=200   CONFIRM_DISTURB_MIN=2
          CANDIDATE_WINDOW_MS=60000   DULL_TRIGGER=4   RECOVER_MS=90000
          DULL_FACTORS=[1.0,1.6,2.2,2.8]   DULL_COOLDOWN_STEP=4000
          采样周期 dt=20 ms（SENSOR_DELAY_GAME 约 50Hz）
    v2.6 旧逻辑：threshold=12.0、cooldown=3000、无任何抑制。

【空间估算依据】自行车路测分析报告-1130.md 第十二节实测：
    1920×1080、6.91~7.95 Mbps、每段约 300s → 单段约 260~300 MB；
    一次误报封存「当前段 + 前一段」两段，按保守 380 MB/次估算。

用法：python 碰撞误报抑制-仿真验证.py
"""

BOOT_OFFSET = 3_600_000        # 模拟手机已开机 1 小时；真机 event.timestamp 是 uptime 毫秒
DT = 20                         # ms
EMA_ALPHA = 0.08
DISTURB_LIMIT = 0.35
QUIET_RATIO = 0.5
QUIET_MIN = 3.0
ARM_DELAY = 2_500
ARM_MAX_WAIT = 20_000
CONFIRM_MS = 200
CONFIRM_DISTURB_MIN = 2
CAND_WINDOW = 60_000
DULL_TRIGGER = 4
RECOVER = 90_000
DULL = [1.0, 1.6, 2.2, 2.8]
DULL_CD_STEP = 4_000
BASE_CD = 12_000
MB_PER_SAVE = 380               # 一次封存约 380 MB（保守）

# v2.8 参数
V28_TH = 30.0
V28_STRONG = 40.0
V28_HARD = 70.0
# v2.7 参数
V27_TH = 12.0
V27_STRONG = 12.0 * 2.2        # 26.4，v2.7 不随钝化放大


def run(samples, base_th, strong_base, strong_scales, hard_abs=None):
    """逐行复现 CrashDetector.java 判定层。
    strong_scales: v2.8 直通线随钝化放大；v2.7 不放大。
    返回 (派发次数, 抑制次数, 最高钝化档, 派发时刻秒列表)
    """
    start = BOOT_OFFSET
    quiet_line = max(QUIET_MIN, base_th * QUIET_RATIO)
    ema = 0.0
    stable_since = 0
    armed = False
    force_armed = False
    dull = 0
    cands = []
    last_cand = start
    last_trigger = 0
    dispatched = 0
    suppressed = 0
    max_dull = 0
    fire_times = []
    prev_mag = None
    pending_since = 0
    pending_disturb = 0
    pending_t = 0

    for t, delta in samples:
        now = BOOT_OFFSET + t
        if prev_mag is None:       # 首帧只建立基线
            prev_mag = 9.81
            continue
        # ① 稳定基线
        sample = 1.0 if delta >= quiet_line else 0.0
        ema = ema * (1.0 - EMA_ALPHA) + sample * EMA_ALPHA
        if ema > DISTURB_LIMIT:
            stable_since = 0
            armed = False
        else:
            if stable_since == 0:
                stable_since = now
            if now - stable_since >= ARM_DELAY:
                armed = True
        # ② 启动最长等待（只强制一次）
        if not force_armed and now - start >= ARM_MAX_WAIT:
            force_armed = True
            armed = True
        # ④-a 钝化回落
        if dull > 0 and now - last_cand >= RECOVER:
            dull -= 1
            last_cand = now
        # ①-b 延迟确认窗
        if pending_since > 0:
            if sample >= 1.0:
                pending_disturb += 1
            if now - pending_since >= CONFIRM_MS:
                pend_cd = BASE_CD + dull * DULL_CD_STEP
                if pending_disturb >= CONFIRM_DISTURB_MIN:
                    suppressed += 1
                elif now - last_trigger >= pend_cd:
                    last_trigger = now
                    dispatched += 1
                    fire_times.append(pending_t / 1000.0)
                else:
                    suppressed += 1
                pending_since = 0
            continue
        # ③④ 候选判定（v2.8 直通线与基础阈值解耦）
        dull_f = DULL[dull]
        eff_th = base_th * dull_f
        strong_line = strong_base * (dull_f if strong_scales else 1.0)
        strong = (hard_abs is not None and delta >= hard_abs) or delta >= strong_line
        if not strong and delta < eff_th:
            continue
        cands = [c for c in cands if now - c <= CAND_WINDOW]
        cands.append(now)
        last_cand = now
        if len(cands) >= DULL_TRIGGER and dull < len(DULL) - 1:
            dull += 1
            max_dull = max(max_dull, dull)
        eff_cd = BASE_CD + dull * DULL_CD_STEP
        if (armed or strong) and now - last_trigger >= eff_cd:
            if strong:              # 强冲击直通，立即封存
                last_trigger = now
                dispatched += 1
                fire_times.append(t / 1000.0)
            else:                   # 中等冲击开确认窗
                pending_since = now
                pending_disturb = 0
                pending_t = t
        else:
            suppressed += 1
    return dispatched, suppressed, max_dull, fire_times


def run_v26(samples):
    """v2.6 旧逻辑：阈值 12、冷却 3000、无稳定判据 / 无钝化 / 无强冲击直通"""
    last_trigger = 0
    fired = 0
    prev = None
    for t, delta in samples:
        now = BOOT_OFFSET + t
        if prev is None:
            prev = 9.81
            continue
        if delta >= 12.0 and now - last_trigger >= 3000:
            last_trigger = now
            fired += 1
    return fired


def make(seconds, shock_fn, quiet=0.6):
    """按 20ms 生成采样；quiet 为平稳时的基础微振动幅度，shock_fn(t_ms)->附加冲击"""
    out = []
    n = int(seconds * 1000 / DT)
    import random
    random.seed(20261202)
    for i in range(n):
        t = i * DT
        d = abs(random.gauss(0, quiet))
        add = shock_fn(t)
        if add:
            d = abs(add)
        out.append((t, d))
    return out


def scene_start_mount():
    """场景1 启动装夹：前 6 秒每 100ms 一次 15~25 的手持晃动，之后平稳"""
    def shock(t):
        if t < 6000 and t % 100 < DT:
            return 15 + (t % 11)
        return None
    return make(15, shock)


def scene_pickup():
    """场景2 收车取下：平稳 30 秒后持续 5 秒晃动（每 100ms 10~20），再平稳 5 秒"""
    def shock(t):
        if 30_000 <= t < 35_000 and t % 100 < DT:
            return 10 + (t % 11)
        return None
    return make(40, shock)


def scene_real_crash():
    """场景3 平稳行驶 10 秒后单点真实撞击 delta=45（≥ v2.8 直通线 40）"""
    def shock(t):
        if 10_000 <= t < 10_000 + DT:
            return 45.0
        return None
    return make(15, shock)


def scene_loose_mount():
    """场景4 支架松动：平稳 5 秒后每 8 秒一次 delta=18 的颠簸，持续 2 分钟"""
    def shock(t):
        if t >= 5000 and (t - 5000) % 8000 < DT:
            return 18.0
        return None
    return make(125, shock)


def scene_crash_after_dull():
    """场景5 支架松动 + 末尾 121 秒处真撞击 45：验证高阈值下钝化不误升、真撞击仍直通"""
    s = scene_loose_mount()
    s.append((121_000, 45.0))
    s.sort(key=lambda x: x[0])
    return s


def scene_medium_crash():
    """场景6 单点中等撞击 35（介于基础阈值 30 与直通线 40 之间）：
    验证大幅提阈值没有把「孤立中等冲击」全砍掉，仍走候选+确认窗补发。"""
    def shock(t):
        if 10_000 <= t < 10_000 + DT:
            return 35.0
        return None
    return make(15, shock)


def scene_violent_repeat():
    """场景7 极端连续剧烈冲击：每 8 秒一次 delta=50，持续 2 分钟。
    验证钝化仍能把频繁触发压下去（v2.8 < v2.7 < v2.6）。"""
    def shock(t):
        if t >= 5000 and (t - 5000) % 8000 < DT:
            return 50.0
        return None
    return make(125, shock)


def scene_hard_crash():
    """场景8 极端真撞击 80（≥ HARD_ABS 70）：验证绝对直通不漏。"""
    def shock(t):
        if 10_000 <= t < 10_000 + DT:
            return 80.0
        return None
    return make(15, shock)


def check_hard_static():
    """静态校验：HARD 绝对直通在 4 个钝化档位下均成立（不受 strongLine 放大影响）。"""
    lines = []
    for i, f in enumerate(DULL):
        sl = V28_STRONG * f
        ok = (80.0 >= V28_HARD) or (80.0 >= sl)
        lines.append("  dull=%.1fx strongLine=%.1f → 80 %s" %
                     (f, sl, "直通" if ok else "被挡"))
        if not ok:
            return False, lines
    return True, lines


def main():
    scenes = [
        ("1 启动装夹（手机未稳定）", scene_start_mount),
        ("2 收车取下（拿手机动作）", scene_pickup),
        ("3 平稳行驶 + 真实撞击 45", scene_real_crash),
        ("4 支架松动 / 持续颠簸 18", scene_loose_mount),
        ("5 支架松动 + 末尾真撞击 45", scene_crash_after_dull),
        ("6 孤立中等撞击 35", scene_medium_crash),
        ("7 极端连续冲击 50", scene_violent_repeat),
        ("8 极端真撞击 80", scene_hard_crash),
    ]
    print("=" * 88)
    print("v2.8 大幅提高阈值 · 空跑仿真（参数逐行复现 CrashDetector.java，非字节码）")
    print("=" * 88)
    print("%-32s %8s %8s %8s %10s %10s" %
          ("场景", "v2.8封存", "v2.7封存", "v2.6封存", "最高钝化", "省下空间"))
    print("-" * 88)
    tot_28 = tot_27 = tot_26 = 0
    results = []
    for name, fn in scenes:
        s = fn()
        n28, sup, dull, times = run(s, V28_TH, V28_STRONG, True, V28_HARD)
        n27, _, _, _ = run(s, V27_TH, V27_STRONG, False)
        n26 = run_v26(s)
        tot_28 += n28
        tot_27 += n27
        tot_26 += n26
        saved = (n26 - n28) * MB_PER_SAVE
        results.append((name, n28, n27, n26, sup, dull, saved, times))
        print("%-32s %8d %8d %8d %9s %8d MB" %
              (name, n28, n27, n26, ("%.1fx" % DULL[dull]), saved))
    print("-" * 88)
    print("%-32s %8d %8d %8d %10s %8d MB" %
          ("合计", tot_28, tot_27, tot_26, "-", (tot_26 - tot_28) * MB_PER_SAVE))
    print()
    print("逐场景触发时刻（秒，v2.8）：")
    for name, n28, n27, n26, sup, dull, saved, times in results:
        print("  %-32s %s" % (name, [round(x, 1) for x in times] if times else "无"))
    print()
    hard_ok, hard_lines = check_hard_static()
    print("HARD 绝对直通静态校验（delta=80）：")
    for ln in hard_lines:
        print(ln)
    print()
    print("【判定标准】")
    print("  场景1/2/4  v2.8 必须为 0（撞击是小概率事件，平时零触发、零空间占用）")
    print("  场景3      v2.8 必须为 1（真撞击不漏，直通线不随基础阈值抬高）")
    print("  场景5      v2.8 需记录末尾真撞击（高阈值下钝化不被误报推高）")
    print("  场景6      v2.8 需为 1（孤立中等冲击仍可记录）")
    print("  场景7      v2.8 < v2.7 < v2.6（钝化对极端频繁触发仍有效）")
    print("  场景8      v2.8 需为 1，且 HARD 在 4 档钝化下均直通")
    r = results
    ok = (r[0][1] == 0 and r[1][1] == 0 and r[3][1] == 0
          and r[2][1] == 1 and r[4][1] == 1 and r[5][1] == 1
          and r[6][1] < r[6][2] < r[6][3]
          and r[7][1] == 1 and hard_ok)
    print()
    print("总体结论：" + ("PASS —— 大幅提阈值为首选、真撞击不漏、钝化兜底仍有效"
                        if ok else "FAIL —— 需复核参数"))
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
