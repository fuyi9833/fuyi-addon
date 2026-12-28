package fuyi.modid.testfly.navigation;

/**
 * 水平段「高度保持 + 掉高判定」的唯一实现（纯逻辑、零依赖，devtest 可自测）。
 *
 * <p><b>为什么单独抽出来（2.0.233 的根因修复）</b>：2.0.232 之前这两件事各写各的，基准还不一样——
 * 高度保持用「本段进入的连续脚高 {@code segEnterY}」，掉高守卫却用「当前航点层
 * {@code waypoints[wpIdx].y}」。于是实测出现：本段在 -41.5 层进入，一路掉到 -44.6
 * （掉 3.1 格），旧判据（体心 -44.1 相对航点层 -42.5 只算掉 1.6 格 &lt; 2.5）判不出来，
 * 结果先被 {@code GRIND_TICKS=60} 的"贴墙磨"抓走 → 日志只报"卡住"、不报"掉高"，
 * 用户看到的就是"掉高度被方块卡住"。
 *
 * <p>现在两个判断共用<b>同一基准、同一组系数</b>，结构上不可能再分叉：
 * 基准一律是「本段进入的连续脚高」（铁律：以玩家的脚为基准，不追离散方块中心层）。
 */
public final class AltitudeGuard {
    /** 死区（格）：偏差在此范围内一律不修正（铁律：水平段 pitch 恒 0、不许抖）。 */
    public static final double DEAD_ZONE = 0.35;
    /** 修正增益：竖直分量 = clamp(掉高 × GAIN, ±上限)。 */
    // ★2.3.39（用户："两条线…就是为了诊断什么段掉了高度，要在这里把他改掉不掉高度啊"）：
    //   实测最常见的债是 0.6~0.9 格，旧系数 0.25×0.7≈0.175 → 被 MAX_HOLD=0.15 夹住 → 每 tick 只补 0.15，
    //   要 4~6 tick 才回来，飞起来就是"一直在慢慢掉、紫线跟红线对不上"。增益与常规上限都提上去。
    public static final double GAIN = 0.45;
    /** 常规修正上限（格/tick）。 */
    public static final double MAX_HOLD = 0.30;
    /** 掉高超过这个量就不再"温和修正"，改用大力抬升。 */
    public static final double BIG_LOSS = 0.6;
    /**
     * 大力抬升上限（格/tick）。为什么需要它：甲飞滑翔态本身每 tick 都在吃重力
     * （原版 -0.08×0.98 ≈ -0.0784 格/tick，速度越低掉得越凶），而引擎只在
     * {@code isGliding()} 的 tick 写速度；0.15 的温和上限在"滑翔闪断 + 贴墙磨"时顶不住，
     * 实测 4 秒掉 3 格。0.35 ≈ 4.5 倍重力，才真的能爬回来。
     */
    public static final double MAX_HOLD_BIG = 0.35;
    /**
     * "向下修正"的权限上限（格/tick）。为什么几乎不许往下压：水平段主动下压会把甲飞**压进结构里**
     * —— 实测 2.0.236 就是从 -41.5 一路压到 -45，正好落在垛口墙顶上，随后水平撞垛口、彻底卡死。
     * 用户的规则里水平段只要求"维持高度"，降层一律走垂直段，所以向下权限给到最小。
     */
    public static final double MAX_HOLD_DOWN = 0.05;
    /**
     * 掉高超过这个量（相对本段进入脚高）→ 判定"修正顶不住"，必须重新规划。
     * 2.0.232 是 2.5（且相对航点层）：掉 3 格都没触发，先被 60 tick 贴墙磨抓走，故收到 1.5。
     */
    public static final double REPLAN_LOSS = 1.5;

    private AltitudeGuard() {
    }

    /** 低于本段进入脚高多少格（正数 = 已掉高；负数 = 上飘）。 */
    public static double lost(double footY, double segEnterY) {
        return segEnterY - footY;
    }

    /**
     * 水平段「维持高度」的竖直分量（格/tick，正数 = 向上补）：
     * 死区内恒 0（不抖）；向上按增益修正（掉得多时上限放大到 {@link #MAX_HOLD_BIG}），
     * 向下几乎不给权限（{@link #MAX_HOLD_DOWN}）—— 见该常量的注释。
     */
    public static double holdVy(double footY, double segEnterY) {
        double dy = lost(footY, segEnterY);
        if (Math.abs(dy) <= DEAD_ZONE) return 0.0;
        double max = Math.abs(dy) > BIG_LOSS ? MAX_HOLD_BIG : MAX_HOLD;
        return clamp(dy * GAIN, -MAX_HOLD_DOWN, max);
    }

    /** 是否已掉高到"必须重新规划"（只判向下；向上飞高不判，那是爬升/补偏移）。 */
    public static boolean mustReplan(double footY, double segEnterY) {
        return lost(footY, segEnterY) > REPLAN_LOSS;
    }

    /** 是否已进入"大力抬升"区间（日志/诊断用）。 */
    public static boolean needsStrongClimb(double footY, double segEnterY) {
        return lost(footY, segEnterY) > BIG_LOSS;
    }

    /** 与 {@code MathHelper.clamp} 同语义的本地实现，保持本类零依赖（devtest 直接编译）。 */
    public static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
