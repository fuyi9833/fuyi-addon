package fuyi.modid.testfly.navigation;

/**
 * 拐点接近规则（纯逻辑，不 import Minecraft，可脱离游戏自测）。
 *
 * <p><b>为什么要有这个类</b>（dev 2.0.226 实跑教训，日志实证）：
 * 甲飞引擎 {@code applyDirFly} 是「<b>整向量覆盖</b>」——每 tick 把速度设成 方向 × speed，
 * 而 speed 有防失速下限 {@link #MIN_STEP}（0.6 格/tick）。于是：
 *
 * <ol>
 *   <li><b>到达阈值必须大于一 tick 的最小步长</b>。设了 0.45 而最小步长 0.6：走一步就跨过拐点，
 *       目标点由上方变下方 → 方向反转 → 再走一步又跨回，形成 bang-bang 弹跳。
 *       定量地：以步长 s 在拐点两侧来回弹，弹跳的固定点是 s/2，只有 {@code s/2 <= 阈值} 才可能命中；
 *       s=1.7、阈值=0.45 时永远命中不了（2.0.226 日志里 setY 在 +1.65/-1.70 之间无限翻转就是它）。</li>
 *   <li><b>接近转向拐点必须减速</b>：{@link #approachSpeed} 在 {@link #SLOW_RADIUS} 格内把注入速度
 *       压到 {@link #MIN_STEP}，保证"一步 0.6 格"不会跳过 {@link #TURN_ARRIVE} 的到达窗口
 *       （0.6 &lt; 2×0.75，数学上必定命中一次）。</li>
 *   <li><b>"先平飞补齐水平偏移"也必须满足同一条判据（2.0.234 实跑教训）</b>：{@link #LEVEL_ALIGN}
 *       那一支原来用用户设置「对齐容差 0.4」当窗口，而平飞一步是 0.6~1.7 格 → 每 tick 跨过窗口、
 *       瞄准反向 180° → 在箱列上方左右横移（日志：`dir(yaw=91.2…)`/`dir(yaw=-88.8…)` 逐 tick 翻转、
 *       pitch `-0.0`/`-90.0` 交替、3 秒不爬升）。现在窗口用 {@link #effectiveAlignTol}
 *       （≥{@link #MIN_ALIGN_TOL}=0.75）、平飞支速度压到 {@link #alignStep}，并加
 *       {@link #KEEP_ALIGN_TOL} 滞回，避免"平飞/纯竖直"每 tick 重判。</li>
 * </ol>
 *
 * <p>阈值/减速两件事合起来才成立：只放阈值不减速度，高速下仍会擦肩而过。
 */
public final class CornerApproach {
    private CornerApproach() {}

    /**
     * 一段飞行该怎么瞄准（纯决策，供自测）：
     * <ul>
     *   <li>{@link #LEVEL_ALIGN}：垂直段但人还没对齐该列（水平偏移超容差）→ <b>先平飞补齐水平偏移</b>。
     *       旧写法按"段轴=垂直"直接 pitch=±90 去凑一个横向偏移的拐点 → 水平偏移永不变 → 原地上下弹。</li>
     *   <li>{@link #PURE_VERTICAL}：垂直段且已对齐 → pitch=±90（水平分量恒 0，纯升降）。</li>
     *   <li>{@link #LEVEL_CRUISE}：水平段 → <b>pitch 恒 0</b>（高度基准铁律：水平段只追水平投影，
     *       绝不用离散方块中心层去追连续脚高，否则 pitch 微抖 → 甲飞上下飘）。</li>
     * </ul>
     */
    public enum Aim { LEVEL_ALIGN, PURE_VERTICAL, LEVEL_CRUISE }

    /** 选择瞄准方式：水平段永远 LEVEL_CRUISE；垂直段先看横向对齐没对齐。 */
    public static Aim aimFor(boolean verticalSegment, double horizontalOffset, double alignTol) {
        return aimFor(verticalSegment, horizontalOffset, alignTol, false);
    }

    /**
     * 带滞回的瞄准选择（2.0.234）：{@code alreadyVertical} = 本段已经进入"纯竖直"状态，
     * 此时用更宽的 {@link #KEEP_ALIGN_TOL} 才退出，避免鞘翅物理把横向动量留一点就每 tick 重判、
     * 在"平飞补偏移 / 纯竖直"之间翻转（实跑就是箱子上方左右横移 3 秒）。
     */
    public static Aim aimFor(boolean verticalSegment, double horizontalOffset, double alignTol, boolean alreadyVertical) {
        if (!verticalSegment) return Aim.LEVEL_CRUISE;
        double tol = alreadyVertical ? Math.max(alignTol, KEEP_ALIGN_TOL) : alignTol;
        return horizontalOffset <= tol ? Aim.PURE_VERTICAL : Aim.LEVEL_ALIGN;
    }

    /** 引擎 dirFly 的注入速度下限（对应 GrimElytraEngine.MIN_DIR_SPEED）：一 tick 至少走这么多格。 */
    public static final double MIN_STEP = 0.6;
    /** 转向拐点的到达阈值（格）：必须 &gt; MIN_STEP，否则永远擦肩而过 → 弹跳。 */
    public static final double TURN_ARRIVE = 0.75;
    /**
     * "对齐判定窗口"的下限（格）：和平飞一步的步长配套。判据同 {@link #TURN_ARRIVE}——
     * 窗口必须让"一步最小步长 0.6"两次之内必定落进去（0.6 &lt; 2×0.75）。
     */
    public static final double MIN_ALIGN_TOL = 0.75;
    /** 已经进入纯竖直后，水平偏移要涨到这个值才退回"先平飞补齐"（滞回，防逐 tick 翻转）。 */
    public static final double KEEP_ALIGN_TOL = 1.0;
    /** 距转向拐点多少格开始减速（压到 {@link #SLOW_STEP}）。 */
    public static final double SLOW_RADIUS = 2.0;
    /**
     * ★2.3.30（用户："慢段是平飞也会出现的"）：靠近转向拐点时压到的速度。
     *
     * <p>原来是压到 {@link #MIN_STEP}=0.6 —— 古代城 A* 出来的路是**密集锯齿**（拐点常常只隔 1~2 格），
     * 于是整段飞行几乎一直落在 {@link #SLOW_RADIUS}=2 格的减速圈里，**平飞也常年 0.60**
     * （实测 `[FlyLog][FLY] dir(yaw=3.9 pitch=-0.0 spd=0.60)`、`dir(yaw=-89.0 pitch=-0.0 spd=0.60)`）。
     * 现在压到 1.0：仍然满足本项目的不变式「**一步 &lt; 2×到达窗口**」（1.0 &lt; 2×{@link #TURN_ARRIVE}=1.5，
     * 所以 0.75 的窗口两 tick 之内必定命中一次，不会擦肩而过），但锯齿段的速度提高 2/3。
     */
    public static final double SLOW_STEP = 1.0;
    /** 注入速度上限（对应引擎 dirSpeed 上限）。 */
    public static final double MAX_STEP = 1.7;

    /**
     * 按拐点前剩余距离平滑收速。引擎实际步长最低为 MIN_STEP，因此目标从 MAX_STEP
     * 线性降至 MIN_STEP；转向以外的航段不使用此曲线。
     */
    public static double cornerBrakeSpeed(double speed, double distance, double window, boolean turn) {
        if (!turn || distance > window) return speed;
        double span = Math.max(1.0e-9, window - TURN_ARRIVE);
        double progress = Math.max(0.0, Math.min(1.0, (distance - TURN_ARRIVE) / span));
        double ceiling = MIN_STEP + (MAX_STEP - MIN_STEP) * progress;
        return Math.max(MIN_STEP, Math.min(speed, ceiling));
    }

    /** 实际使用的对齐窗口：用户设置可以更严，但不能小于和平飞步长配套的 {@link #MIN_ALIGN_TOL}。 */
    public static double effectiveAlignTol(double wantedAlignTol) {
        return Math.max(wantedAlignTol, MIN_ALIGN_TOL);
    }

    /**
     * ★2.6.40 刀4：<b>末拐点（箱上悬停线格 chest.y+OPEN_HOVER_CELL，★2.6.41 起 = chest.y+3）专用</b>对齐窗口。
     *
     * <p>为什么末拐点要单开一档：中途走廊的偏移是「刚从上一拐点甩出来的」，量级 2~4 格，
     * 必须用宽窗 + 慢步（0.75/0.6）才不会每 tick 跨过窗口、瞄准 180° 翻转（2.0.234 实跑教训）。
     * 而<b>末拐点是要落到箱列正中心正上方</b>的，2.6.39 实跑数据：
     * 成功箱进末段时偏移 0.09~0.84、失败箱进末段时偏移 0.30~0.60 —— 都是<b>亚格级</b>的，
     * 用 0.75 的窗等于「0.6 格偏移也算对齐了」，直接放行下去就偏着下潜。
     *
     * <p>步长必须仍满足本类的不变式「一步 &lt; 2×窗口」：{@link #FINAL_ALIGN_STEP}=0.35 &lt; 2×0.2=0.4。
     *
     * <p>只作用于末拐点，中途走廊一律仍走 {@link #effectiveAlignTol(double)}（0.75/0.6 不动）。
     */
    public static final double FINAL_ALIGN_TOL = 0.2;
    /** ★2.6.40 刀4：末拐点专用「先平飞补齐水平偏移」步长（0.35 < 2×{@link #FINAL_ALIGN_TOL}=0.4）。 */
    public static final double FINAL_ALIGN_STEP = 0.35;

    /** 实际使用的对齐窗口（区分末拐点 / 中途走廊，见 {@link #FINAL_ALIGN_TOL}）。 */
    public static double effectiveAlignTol(double wantedAlignTol, boolean finalWaypoint) {
        return finalWaypoint ? FINAL_ALIGN_TOL : effectiveAlignTol(wantedAlignTol);
    }

    /** "先平飞补齐水平偏移"这一支的注入速度：压到引擎最小步，保证一步不跨过对齐窗口。 */
    public static double alignStep() {
        return MIN_STEP;
    }

    /** 末拐点专用的平飞补偏移步长（见 {@link #FINAL_ALIGN_STEP}）。 */
    public static double alignStep(boolean finalWaypoint) {
        return finalWaypoint ? FINAL_ALIGN_STEP : alignStep();
    }

    /** 到达阈值：转向拐点用 {@link #TURN_ARRIVE}，同向直行的中间点用上层给的宽松值。 */
    public static double arriveTolerance(boolean turn, double straightArrive) {
        return turn ? TURN_ARRIVE : straightArrive;
    }

    /** 注入速度：接近转向拐点时压到 {@link #SLOW_STEP}，保证一步不越界（1.0 < 2×0.75）。 */
    public static double approachSpeed(double speed, double distToWaypoint, boolean turn) {
        if (turn && distToWaypoint < SLOW_RADIUS) return Math.min(speed, SLOW_STEP);
        return speed;
    }

    /** 引擎实际会注入的步长（下限钳制）：dirSpeed 再小也走这么多。 */
    public static double injectedStep(double dirSpeed) {
        return Math.min(MAX_STEP, Math.max(dirSpeed, MIN_STEP));
    }

    /**
     * 以「距离比例速度 + 近拐点减速」飞向拐点，能否保证至少有一 tick 落进容差？（自测用）
     *
     * @param slowNearTurn false = 复现 2.0.226 的旧行为（不减速度），此时高速下会擦肩而过
     */
    public static boolean catchGuaranteed(double tolerance, double startDistance, boolean slowNearTurn) {
        double d = startDistance;
        for (int t = 0; t < 500 && d > 1e-9; t++) {
            if (d <= tolerance) return true;
            double step = injectedStep(Math.min(MAX_STEP, d * 0.6));
            if (slowNearTurn) step = approachSpeed(step, d, true);
            d = Math.abs(d - step);   // 越过拐点后方向反转 → 回弹
        }
        return false;
    }

    public static boolean catchGuaranteed(double tolerance, double startDistance) {
        return catchGuaranteed(tolerance, startDistance, true);
    }
}
