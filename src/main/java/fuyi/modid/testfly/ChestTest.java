package fuyi.modid.testfly;

import fuyi.modid.Addon;
import fuyi.modid.AutoVaultRunner;
import fuyi.modid.BaritoneBridge;
import fuyi.modid.McApi;
import fuyi.modid.PacketDedup;
import fuyi.modid.SeedStore;
import fuyi.modid.ancient.AncientCityChestFinder;
import fuyi.modid.ancient.AncientCitySearch;
import fuyi.modid.ancient.CubiomesLocator;
import fuyi.modid.ancient.fly.util.FlyInventory;
import fuyi.modid.ancient.fly.util.FlyRotation;
import fuyi.modid.dynamic.DV;
import fuyi.modid.supply.SlotUtil;
import fuyi.modid.testfly.navigation.AltitudeGuard;
import fuyi.modid.testfly.navigation.CornerApproach;
import fuyi.modid.testfly.navigation.FlightCorridor;
import fuyi.modid.testfly.navigation.ForbiddenSpace;
import fuyi.modid.testfly.navigation.GridPathPlanner;
import fuyi.modid.testfly.navigation.LootTransfer;
import fuyi.modid.testfly.navigation.TargetLedger;
import fuyi.modid.testfly.navigation.VisitOrder;
import fuyi.modid.testfly.navigation.WorldSpace;
import fuyi.modid.trade.ContainerSlots;
import meteordevelopment.meteorclient.events.meteor.KeyEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.Renderer3D;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.ItemListSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StringSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.input.KeyAction;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Block;
import net.minecraft.block.ChestBlock;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * 功能开箱测试：古城内「定位 → 苹果箱枚举 → 串联路线 → 鞘翅飞行避障 → 自动收取」的完整闭环。
 *
 * <p>四个环节各自独立、可单独复用：
 * <ul>
 *   <li><b>定位与搜索</b>：{@link CubiomesLocator} 给出候选，{@link AncientCityChestFinder.SearchSession}
 *       用原版结构/群系生成逐候选校验，取<b>第一个真正生成</b>的古城，再逐个箱子掷骰，
 *       记录全部含附魔金苹果的箱子坐标（{@link AncientCitySearch}）。</li>
 *   <li><b>路径规划</b>：{@link VisitOrder} 用最近邻 + 2-opt 把目标箱串成一条尽量短的开链路线；
 *       每段再由 {@link GridPathPlanner}（6 邻 A*，只走纯水平/纯垂直）算出不穿墙的飞行路径。</li>
 *   <li><b>避障</b>：A* 逐格校验碰撞体与区块加载状态，路径天然绕开墙体/地形；飞行中一旦卡住，
 *       立刻从当前位置<b>重新规划</b>（等价于动态绕行），而不是硬顶或直接放弃。</li>
 *   <li><b>航段走廊</b>：规划出来的那条线<b>全程</b>必须满足净空硬约束 —— 垂直于航向的截面上
 *       离任何方块至少两格（侧向 ±2）、上方 2 格、下方 1 格（{@link FlightCorridor}）。
 *       唯一例外是<b>箱子正上方</b>：将要降落开箱、以及开完箱起飞时可以无约束。</li>
 *   <li><b>接近与降落</b>（用户硬要求）：每箱的寻路终点<b>严格是箱子 y + 悬停高度（默认 7）</b>，
 *       而且<b>只允许从正上方竖直进入</b>（从侧面接近的箱子直接跳过）。
 *       到点后先进入 {@code HOLD}<b>原地驻留</b>（默认 1 秒，水平速度被硬写为 0，杜绝"速度太快冲过头"
 *       导致落点歪斜），驻留确认仍在箱列正上方后才 {@code DROP}：<b>关鞘自然竖直掉落</b>到箱顶
 *       （不用甲飞下坠），掉落全程水平速度恒为 0。**上方存在遮挡**（箱顶到悬停格之间有方块）
 *       的箱子同样直接跳过。</li>
 *   <li><b>自动收取</b>：{@link LootTransfer} 逐组搬运附魔金苹果，按容器槽位实际清空判定完成；
 *       开箱超时、空箱、背包满、路径不可达都会落到 {@link TargetLedger} 里明确记录，
 *       绝不计入"已收取"。</li>
 * </ul>
 *
 * <p>与「古城飞行」的分工：本模块只做<b>城内</b>这一段（人已在古城里时开），
 * 不负责从地表入城。若目标古城尚未加载，会明确提示先用「古城飞行」入城。
 */
public class ChestTest extends Module {
    /** 开箱方式；覆写 toString 以在 ClickGUI 显示中文。 */
    public enum ChestMode {
        BREAK("破箱"),
        SEARCH("搜箱");

        private final String label;
        ChestMode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    private enum Phase { LOCATE, PREVIEW, PLAN, TAKEOFF, FLY, ALIGN, HOLD, DROP, WALK, OPEN, LOOT, BREAK, PICKUP, RISE, DONE }

    private final GrimElytraEngine engine = new GrimElytraEngine();
    /**
     * ★2026-09-24：起飞改由本组件负责（甲飞的 {@code engine.tick()/tryStartFallFlying/换装循环} 全部停用）。
     * 与「鞘翅控制」模块用的是同一份实现（{@code testfly.ElytraTakeoff}）。
     */
    private final ElytraTakeoff takeoff = new ElytraTakeoff();
    private Phase phase = Phase.LOCATE;
    /** false = 只搜索坐标 + 画路线（不起飞）；按下「开始搜索」才置 true。 */
    private boolean flying = false;

    // ================= 环节一：定位与搜索 =================
    private boolean locating = false;
    private Future<AncientCitySearch.Result> searchFuture;
    private final AtomicInteger searchProgress = new AtomicInteger();
    private BlockPos currentCity = null;
    private long seed = 0;
    private int cityChestCount = 0;
    /** 预测的苹果箱 → 预估个数；只读快照，供渲染与台账使用。 */
    private Map<BlockPos, Integer> predictedApples = Map.of();
    /** 真实世界扫到的箱子（仅用于核对预测、报告漏预测，绝不悄悄替换目标集）。 */
    private final Set<BlockPos> scannedChests = new HashSet<>();
    private final Set<BlockPos> auditedUnpredicted = new HashSet<>();
    private int scanRadius = 1;
    private int auditTimer = 0;

    // ================= 环节二：路线与目标台账 =================
    private final TargetLedger<BlockPos> ledger = new TargetLedger<>(3);
    private List<BlockPos> route = new ArrayList<>();
    private int routeIdx = 0;
    private BlockPos chest = null;
    private int chestsDone = 0;
    /**
     * ★2.6.119（实跑取证 2026-10-23 16:36:40–16:36:51）：A* 在同一个坏位置连续撞 4 万节点上限时，
     * 旧逻辑把目标直接记 UNREACHABLE，后面即使换到别的房间也不再重试 —— 上一城因此把 10 箱
     * 一次性判死（其中目标 11/12 的预规划其实已经算出 24/49 格路径）。
     * 现在：开箱规划失败先放进“换位重试”队列；等本城其余目标跑完、人已经换到新位置后，
     * 再用同一套严格规则重算一次。第二次仍失败才计入不可达。
     */
    private final List<BlockPos> deferredTargets = new ArrayList<>();
    /** 已经进入“换位重试”轮：这一轮再失败就按原有规则记不可达，避免无限循环。 */
    private boolean retryPass = false;

    // ================= 环节三：A* 规划与避障飞行 =================
    private GridPathPlanner planner = null;
    private List<Vec3d> waypoints = null;
    private int wpIdx = 0;
    /**
     * ★2.6.117（用户 2026-10-22 原话："当玩家在一段路中间的时候，不要删掉已经经过的最后一个拐点，
     * 判断卡住就按原路飞行，同时在飞行之前就从那个拐点处规划新的路径，而且这条路径不能和原来的路径重合"）：
     * 卡住 → **按原路飞回已经经过的最后一个拐点**，到那里重新规划，且新路径**禁止复用旧路前半段**。
     *
     * <p>实现：
     * <ol>
     *   <li>{@link #legPath} 保存当前这一程的完整 A* 路径（规划成功时存下）；</li>
     *   <li>卡住时 {@link #tryRetreat(String)} 把 {@link #retreatWps} 设成"上一个拐点"并进入回退飞行；</li>
     *   <li>回退到位 → {@code phase = PLAN}，{@link #rerouteBlocked} 交给 {@code buildPlanner}
     *       包一层 {@link ForbiddenSpace} —— 新路径不能走旧的那一段（终点前 6 格除外，否则终点进不去）；</li>
     *   <li>最多 {@link #MAX_REROUTES} 次，仍不行才按原逻辑跳过该目标。</li>
     * </ol>
     */
    private List<GridPathPlanner.Cell> legPath = null;
    private boolean retreating = false;
    private List<Vec3d> retreatWps = null;
    private int retreatIdx = 0;
    /** ★2.6.257：回退时"直线被挡 → 竖直脱离"的拍数；回退连续没有靠近的拍数。 */
    private int retreatVerticalTicks = 0;
    private int retreatStuckTicks = 0;
    private java.util.Set<GridPathPlanner.Cell> rerouteBlocked = null;
    private int rerouteTries = 0;
    private static final int MAX_REROUTES = 3;
    /** 回退到位判据（格）。 */
    private static final double RETREAT_ARRIVE = 1.5;
    private int planTicks = 0;
    private int replans = 0;
    private int replanCooldown = 0;
    private double plannedFlyY = 0;
    private static final int PLAN_NODE_BUDGET = 20000;       // 每 tick 最多扩展节点数（★2.3.6：5000→20000；真正的闸门是 8ms）
    private static final long PLAN_NANO_BUDGET = 8_000_000L; // 每 tick 最多占用时间（8ms）
    /**
     * ★2.6.105（用户 2026-10-21 裁定："按照这样增加出城的节点计算预算"）：**出城飞行段单独放开预算。**
     *
     * <p>依据（2.6.104 实跑 latest.log，同一 jar 实测）：吞吐 ≈550 节点/tick ≈ 11 k 节点/秒；
     * 成功的长航段 210~534 节点/格（163 格 ≥34 207、114 格 ≥36 648、68 格 ≥36 344）；
     * 按此外推 150 格要 3.2 万~8 万节点、3~7 秒。而旧预算 20000(+40000) 又被
     * {@code PLAN_TOTAL_TIMEOUT=100 tick}（5 秒 ≈5.5 万节点）封顶 —— 正好卡在 114~150 格这道门槛上：
     * 22:07:04 那次出城（直线 114 格，实际还得绕到"竖井与城体的接口"）烧完 5 秒仍未到终点 → 收飞 → 站住。
     *
     * <p>现在出城这一程：首轮 10 万、加轮 20 万节点，总时长给 {@link #EXIT_PLAN_TOTAL_TIMEOUT}
     * （200 tick = 10 秒 ≈11 万节点）。**开箱那套预算一个字没动。**
     */
    private static final int EXIT_PLAN_MAX_NODES = 100_000;
    /**
     * ★2.6.108（用户 2026-10-22 原话："将单次节点上限提高到最高 50w"）：
     * **单次搜索的节点上限封顶 = 50 万**。撞上限不再重建重算，而是同一个 planner 逐级提：
     * 10 万 → 20 万 → 30 万 → 40 万 → 50 万（每级 +{@link #EXIT_PLAN_MAX_NODES}）。
     *
     * <p>注意：真正能探多少还受 {@link #EXIT_PLAN_TOTAL_TIMEOUT}（200 tick）限制 ——
     * 实测吞吐 1,250 节点/tick 时 200 tick ≈ 25 万，要到 50 万需要约 400 tick。
     */
    private static final int EXIT_PLAN_MAX_NODES_EXTENDED = 500_000;
    /**
     * 出城飞行段的规划**时长**上限（tick）。
     *
     * <p>★2.6.109（用户 2026-10-22 原话："等待不设上限"）：改成 **-1 = 不设上限** ——
     * 出城这一程一直算到「出结果 / 节点上限 50 万 / 结构性失败」为止，不再因为时间被收飞。
     * （2.6.108 的 200 tick 会在约 25 万节点处把它掐掉，50 万上限根本吃不到。）
     */
    private static final int EXIT_PLAN_TOTAL_TIMEOUT = -1;
    /**
     * ★2.3.6：20000 → 80000 → **200000**（加轮 240000 → **1000000**，最多加 2 轮）。
     *
     * <p>为什么还能往上放：2.3.5 实测 **80000 个节点要烧 6 秒**（每 tick 只推进 ~660 个节点、≈12 µs/节点），
     * 于是"节点上限还没探完"就被 `PLAN_TOTAL_TIMEOUT` 掐掉，日志却报成"规则下无合规路径" →
     * 一串箱子被冤枉跳过（用户："那么多箱子，不可能接下来全部都是不可达"）。
     * 根因是 `FlightCorridor.section()` 在热路径里每次重建截面表 + 截面/体格判定没记忆化
     * （每节点约 370 个临时对象）。2.3.6 把这些全部预计算 + 记忆化之后，同样的规则、同样的结果，
     * 每节点成本降到几次 map 命中，一 tick 能吃下几万个节点 —— 上限放到 20 万/100 万才真正用得上，
     * 20 秒的总时限里能探几百万格，长航段才不会再被"预算"判死。
     */
    private static final int PLAN_MAX_NODES = 20000;
    /** 撞了一次节点上限之后"再加一轮"用的上限（长航段用后面几轮才够）。 */
    private static final int PLAN_MAX_NODES_EXTENDED = 40000;
    /** 同一目标最多"再加一轮"几次（0 → 直接判失败，不再无限加）。 */
    private static final int MAX_PLAN_LIMIT_ROUNDS = 1;
    private static final int PLAN_RANGE = 220;               // 水平搜索范围（格）
    private static final int PLAN_TIMEOUT = 100;             // 单次规划硬超时（tick）
    /**
     * ★2.3.25（用户："为什么时间设置这么长？……给你规划下一程路径的时候就是我从一个箱子飞到箱子的时间，
     * 必须保证连续，就是这么短。时间就是生命，我等待的时间一长就会被坚守者攻击"）：
     * **总规划时间封顶 100 tick（5 秒）** —— 目标是任何一次规划都必须在"飞一程"的这个窗口里出结果
     * （有路就走、没路就立刻放下去做别的），绝不让人悬在半空干等。
     *
     * <p>来历（说清楚，不甩锅）：`400 tick` + `20 万/100 万` 是 **2.3.6** 我按当时那句
     * "那么多箱子，不可能接下来全部都是不可达，规则绝不能放宽松"加上去的；现在按你今天的口径收回来：
     * 每节点 ≈12 µs、每 tick 约 660 节点 → 2 万节点 ≈1.5 秒、4 万节点 ≈3 秒，两轮加起来 ≤5 秒，
     * 正好落在一程飞行的尺度里。探不完就如实写"预算用尽"，**不**再拖时间。
     */
    private static final int PLAN_TOTAL_TIMEOUT = 100;
    private static final int MAX_REPLANS = 6;                // 同一箱子最多重规划次数
    private static final int REPLAN_COOLDOWN = 20;           // 两次重规划最小间隔（tick）
    private static final double WP_ARRIVE = 2.2;             // 同向直行中间点的到达阈值
    /** 滑翔闪断的宽限 tick 数：引擎 AUTO_TAKEOFF 通常一两 tick 就恢复滑翔，绝不因此判死。 */
    private static final int NO_GLIDE_GRACE = 40;
    /**
     * ★2.6.37 修1：宽限里"仍未恢复滑翔"达到此 tick 数 → 判定坠落已成事实，脱鞘翅
     * （见 doAlign 宽限分支）。取 5：是注释所说"一两 tick 拉回"正常闪断的 2 倍以上，
     * 保住原"等拉回"设计；人又刚从悬停层掉下不到 1 格，脱甲包在坠落半途就发出。
     */
    private static final int NO_GLIDE_SWAP_AT = 5;
    /** 规划期间人漂离规划起点超过此距离（格）→ 起点已过时，用当前位置重算，避免卡在 wp0。 */
    private static final double STALE_START_DIST = 2.5;    /** 同一箱最多因"起点过时"重算几次（防死循环）。 */
    private static final int MAX_STALE_REPLANS = 3;
    // ================= ★起点自愈（2.3.51）=================
    /**
     * 起点自愈允许的换格半径（格）。**必须明显小于 {@link #STALE_START_DIST}** ——
     * 换得比它远，路刚规划出来就会被"起点过时"检查丢掉，白烧一轮。
     */
    private static final double START_RELOCATE_DIST = 2.0;
    /** 同一格连续规划失败几次才换起点（1 次太急：目标的悬停列本身有问题时会白换）。 */
    private static final int START_RELOCATE_MIN_FAILS = 2;
    // ================= ★纠偏容忍（2.0.247）=================
    /** 判定"大范围"服务端位置校正的距离阈值（格）：小校正（保活/微调）不计入容忍额度。 */
    private static final double BIG_SETBACK_DIST = 1.0;
    /**
     * 同一箱最多容忍几次大范围校正，超过就结构性跳过。
     * 依据（2026-09-16 21:02）：冻结期间客户端每 tick 写 0 却被拉回 11 格、写 +0.717 实际 -0.78 ——
     * 这服 AC 会主动纠正"脱离服务端预测"的甲飞姿态，同一个箱子再试也是同样结果，只会白烧一整个规划循环。
     */
    private static final int MAX_BIG_SETBACKS = 3;
    /** ★两次"因纠偏重规划"之间的最小间隔（tick）。实测校正可以每秒来好几次，不硬限流就是重规划跑步机。 */
    private static final int SETBACK_REACT_COOLDOWN = 40;
    /** ★规划期间"下潜等待落地"的俯仰角（度，正=朝下）：视角是服务端也认的控制通道，用它合法下沉。 */
    private static final float PLAN_DIVE_PITCH = 60.0f;
    /** ★下潜等落地的最长 tick（超时就就地规划，别无限等）。 */
    private static final int PLAN_FALL_MAX_TICKS = 100;
    /**
     * ★放行掉落的**最小**水平窗口（格）—— 2.0.250 治"到箱子附近不肯停下掉落"。
     *
     * <p>判据沿用本项目已验证的不变式「<b>步长 &lt; 2×窗口</b>」（见 {@code CornerApproach.MIN_ALIGN_TOL}）：
     * 对位段引擎最小步长 {@code MIN_DIR_SPEED=0.6} 格/tick、近列时速度 ≤1.0，而设置项「落点容差」
     * 默认只有 **0.5** —— 0.5 的窗口配 0.6~1.0 的步长，**有相当大概率一步直接跨过箱子正上方**，
     * 于是永远等不到 {@code hz <= 容差} 成立 → 在空中一直对位、就是不掉（用户报的 a）。
     * 抬到 ≥0.9（0.9 &gt; 步长/2 恒成立）后必有一次落进窗口；精度由落地后的「贴地走到箱子中心」兜底。
     */
    private static final double MIN_DROP_TOL = 0.45;
    /**
     * ★2026-09-25「近距离刹车 / 停发烟花」策略的常数（用户选的"1+2 稳妥版"）。
     *
     * <p>为什么加（两个实测症状的同一根因）：
     * <ol>
     *   <li><b>来回摇晃</b>：对位注入的步长（旧 `max(0.6, …)`，滑翔物理还会放大到 ~1.3）比放行窗口大，
     *       越过箱子正上方后瞄准角立刻翻 180° → 在柱子两侧来回弹。日志实证（12:55:52）：
     *       `vel(x=-1.27) → (+1.28) → (-1.28)`、`dir(yaw=71.9 → -108.1)`。</li>
     *   <li><b>落在箱子旁边</b>：箱子顶面 0.875 宽、玩家 0.6 宽 → 完整站上箱顶需偏移 ≤0.1375，
     *       能碰到箱子需 ≤0.7375；而放行窗口旧值 0.9 → 掉落起点常在 0.7~0.9，
     *       再叠加自由落体最初那 0.17~0.19 的残余推力就跨过 0.7375（日志：0.73 → 落地 0.91）。</li>
     * </ol>
     */
    private static final double NEAR_TARGET_DIST = 6.0;
    /** ★2.6.151：每隔多少拍验一次「玩家 → 当前拐点」这条就地直线（紫线）有没有被方块挡住。 */
    private static final int CORNER_LINE_CHECK_TICKS = 4;
    /** 近处允许的最低注入速度（必须同时把鞘翅律的防失速下限降下来才真能刹住）。 */
    private static final double NEAR_TARGET_FLOOR = 0.05;
    /** 掉落前"悬停刹一脚"的 tick 数：把残余水平速度泄掉，让自由落体真的是竖直的。 */
    private static final int BRAKE_TICKS = 4;
    /**
     * ★2.3.1 空中进入的"竖直落体起点高度"（相对入口箱）：与入口箱只差这么多格时关鞘自由落体。
     *
     * <p>用户原话："当检测玩家和第一个箱子即入口箱之间没有方块阻挡的时候，进入鞘翅控制模式，
     * 也就是在空中使用鞘翅控制的下降。当与入口箱之间只差三格高的时候，变为和后面一样的竖直落体。"
     */
    private static final int AIR_ENTRY_DROP_HEIGHT = 3;
    /**
     * ★2.6.111（用户 2026-10-22 原话："原先判断开始要进入制动的时候，现在将那个入口改完直接使用
     * 古城内那样的鞘翅平飞，直接平飞到竖井列的顶端方块上落地。"）：
     * <b>入城落地目标格 = 顶端方块上方 2 格</b>（滑翔时头高 = 脚 + 0.6，所以脚正好在方块顶面上方约 1 格）。
     *
     * <p>为什么是 +2 不是 +1：规划器 {@code WorldSpace.clear()} 的 floorFits 要求「脚下那一格」
     * 没有抬高净空；+1 时脚下就是顶端方块本身（碰撞顶面 1.0），bodyHeight=1 的线格判不过。
     * +2 时脚下是空气，规划器能走到；到点关鞘后只落约 1 格，绝不靠落地水。
     */
    private static final int ENTRY_LAND_TARGET_ABOVE = 2;
    /** ★2.6.111：入城落地完成判据 —— 脚踩实地、且离目标列心不超过这个水平半径。 */
    private static final double ENTRY_LAND_RADIUS = 2.5;
    /**
     * ★2.6.120（用户 2026-10-23 原话："降落平飞时，到达竖井上方后，就行鞘翅控制那样
     * 等待平稳降落，否则就会冲出去导致白飞"）：入城落地最后一段的"悬停对准"门槛。
     *
     * <p>以前只要 3D 距离 &lt; {@link #OPEN_ARRIVE_TOL}=1.0 就直接关鞘，哪怕水平还偏 0.4
     * 格、还带着横速，关鞘后就会滑出井口。现在先保持滑翔，用末拐点已有的
     * LEVEL_ALIGN/PURE_VERTICAL 注入把水平压到列心 0.2 格、水平速度 0.05 以下，
     * 再关鞘自由落体最后约 1 格；最多等 40 tick，绝不无限悬停。
     */
    /**
     * ★2.6.135（用户 2026-10-24 原话："一格空间里，你的平飞总是过于急促导致不能对齐进入飞过头然后反复卡"）：
     * **进一格空间前的减速带** —— 末点水平距离 ≤ {@value #FINE_APPROACH_DIST} 格时，速度上限压到
     * {@value #FINE_APPROACH_SPEED} 格/tick（原先是 0.45 的地板，一步必过头）。
     */
    private static final double FINE_APPROACH_DIST = 2.5;
    private static final double FINE_APPROACH_SPEED = 0.15;

    private static final double ENTRY_HOLD_ALIGN = 0.2;
    private static final double ENTRY_HOLD_MAX_HV = 0.05;
    /**
     * ★2.6.131（用户 2026-10-24 原话："还有那个降落怎么一直来回转头？你给我看看鞘翅控制关闭之后怎么样，
     * 完全不动一小会"）：**关鞘之后的"停一小会儿"**。
     *
     * <p>旧代码一关鞘就直接自由落体，落地时竖直速度还在（实跑 10:23 那次"40 tick 仍未完全停稳
     * （水平速度 1.073）→ 兜底关鞘"，落地就带速度，摔伤）。现在关鞘后先
     * **零横速 + 静止 {@value #ENTRY_SETTLE_TICKS} tick 让竖直速度归零**，再让它落最后约 1 格。
     */
    private static final int ENTRY_SETTLE_TICKS = 8;
    /** ★2.6.131：关鞘后是否已进入"静止一小会"（入口落点落地段的阶段标记）。 */
    private boolean entrySettling = false;
    /** ★2.6.131：关鞘后静止了多少 tick。 */
    private int entrySettleTicks = 0;
    private static final int ENTRY_HOLD_MAX_TICKS = 40;
    /**
     * ★2.6.120：竖井 A* 撞上限后的"线段接力"上限。
     *
     * <p>每次只飞到当前可达区域在线段上的最远交点，然后悬停重规划；正常一两跳就能
     * 进井。上限用于防止"每次只前进半格"时无限接力。
     */
    private static final int SHAFT_FALLBACK_MAX_HOPS = 8;
    /** 线段交点容差：可达格离玩家→竖井线段不超过这么多格才认作交点。 */
    private static final double SHAFT_LINE_MAX_PERP = 2.0;
    /** 飞到线段交点多少格内就转悬停重规划。 */
    private static final double SHAFT_FALLBACK_ARRIVE = 1.5;
    /**
     * 爬升/平飞的"实际高差"判据（2.0.237）：|目标航点层 − 当前高度| 超过这个值就必须按升降段处理，
     * 不能只看计划里那一段的轴（否则起飞没爬到层时会一路贴地飞）。
     */
    private static final double VERT_OFFSET_MIN = 1.2;    /** 超过这个高差就直接原地纯升降（先到层，别管横向偏移），避免贴地横飞撞结构。 */
    private static final double VERT_OFFSET_FORCE = 2.5;
    /** 卡住脱困：原地竖直抬升的格数 / 最长 tick / 同一目标最多脱困次数（超过就结构性跳过，绝不死循环）。 */
    private static final double UNSTICK_RISE = 3.0;
    private static final int UNSTICK_TICKS_MAX = 80;
    private static final int MAX_UNSTICK = 2;
    // ★高度保持 / 掉高判定的全部基准与系数统一在 fuyi.modid.testfly.navigation.AltitudeGuard 里
    //   （纯逻辑、devtest 可自测），这里不再单独定义数值常量——2.0.232 就是"两个基准各写各的"
    //   导致实测掉 3 格还没触发掉高、先被 60 tick 贴墙磨抓走（表现为"掉高度被方块卡住"）。
    /** 本段多少 tick 没能更接近当前拐点 → 判定"贴墙磨"（位移检测抓不到缓慢滑动）→ 重新规划。 */
    private static final int GRIND_TICKS = 60;
    /**
     * 落地后"贴地走到箱列中心"的目标精度（格）。几何上限：玩家碰撞箱 0.6、箱顶面 0.875
     * → 要让整个碰撞箱落在箱顶面内，水平偏移必须 ≤ (0.4375-0.3) = 0.1375，取 0.15 留余量。
     */
    private static final double LAND_ALIGN_TOL = 0.15;
    /** 落地微调硬超时（tick）：走不到就按现状开箱/破箱，绝不无限走。 */
    private static final int WALK_TIMEOUT = 60;
    /**
     * ★2.3.41 ③（用户原话："走到箱子上方改用男中音"）：落地后**交给男中音（Baritone）寻路**走到
     * 箱子正上方那一格（目标 = 箱子同列、箱顶上一格的可站格），不再每 tick 改视角 / 按前进键。
     * 重发规则照 {@code AncientCityFly.doExitDig} 的写法：同一目标只发一次；{@code !isPathing} 时
     * 最多再重发 {@value #WALK_REPATH_MAX} 次。
     */
    private static final int WALK_REPATH_MAX = 1;
    /**
     * ★2.3.41 ②（用户原话："箱子在下坠前确认水平没有速度了就让他自由下坠"）：掉落前的水平速度阈值
     * （格/tick）—— {@code |v.x|}、{@code |v.z|} 都 ≤ 它就认为"水平没有速度了"，此后完全自由落体。
     */
    private static final double DROP_HSPEED_EPS = 1.0E-3;
    /** ★2.3.41 ②：掉落前最多等多少 tick 把水平速度压到阈值以下（等不到也照样掉，但会如实打日志）。 */
    private static final int DROP_HSPEED_WAIT_MAX = 20;
    private static final int CLIMB_TIMEOUT = 240;
    private static final int CLIMB_STUCK = 30;
    private int climbTicks = 0;
    /** 本次规划实际使用的走廊规则与豁免区（规划、渲染、诊断共用一份，绝不各算一套）。 */
    private FlightCorridor plannerCorridor = null;
    private FlightCorridor.Waiver plannerWaiver = FlightCorridor.NONE;
    /** 本次规划的严格终点（箱子正上方 chest.y+悬停高度），诊断/渲染共用。 */
    private GridPathPlanner.Cell hoverGoal = null;
    /**
     * ★2.3.1 空中进入的状态：
     * <ul>
     *   <li>{@link #airEntryChest}：外部指定的入口箱（玩家与它竖直无阻挡）；null = 常规规划。</li>
     *   <li>{@link #hoverHeightOverride}：只对这个箱生效的"悬停高度"（= {@value #AIR_ENTRY_DROP_HEIGHT}），
     *       让 ALIGN 降到"差 3 格"、DROP 就从那里开始竖直自由落体。</li>
     *   <li>{@link #airEntryPending}：起飞结束后不按常规转 FLY（没路径），直接转 ALIGN。</li>
     * </ul>
     */
    private BlockPos airEntryChest = null;
    private int hoverHeightOverride = -1;
    private boolean airEntryPending = false;
    /** hoverCell() 的失败原因：上方遮挡（结构性，跳过） vs 区块未加载（暂时，重试）。 */
    private String hoverBlockReason = null;
    private boolean hoverUnloaded = false;
    /** 严格对位计时（ALIGN 阶段）、驻留计时（HOLD 阶段）与自然掉落计时（DROP 阶段）。 */
    private int alignTicks = 0;
    private int holdTickCount = 0;
    /**
     * ★2026-09-24：「已对齐但自己名下还有烟花在烧」的等待计数。
     *
     * <p>为什么要等（修「下落段斜着飞」）：实测 `latest.log` 12:06:36 —— 对齐那一 tick 刚发了一枚
     * 方向 `yaw=95.6` 的烟花（单位向量 = (-0.995, 0, -0.098)，即 -X），随后服务端每 tick 把这份推力
     * 推回来（`速度校正 v=(-0.017~-0.099,-0.17,…)`、`位置校正 Δ=(-0.02~-0.10,0,0)`）；
     * 客户端 `zeroHorizontalVelocity()` 在 tick 头清零也拦不住（速度包在本 tick 的包处理里到达、
     * 排在清零之后）→ 20 tick 累积 -2.3 格，`落点水平偏移 2.238 格`**全是 X**、Z 只偏 0.2，方向完全吻合。
     * 所以掉落前先等这枚烧完（最多 {@link #ROCKET_WAIT_MAX} tick）。
     */
    private int rocketWaitTicks = 0;
    /** ★2026-09-25：掉落前"悬停刹一脚"已用 tick 数（见 {@link #BRAKE_TICKS}）。 */
    private int brakeTicks = 0;
    /** 掉落前等烟花烧完的上限（tick）：4 秒还没烧完就直接掉（不能无限等）。★2.3.53：60→80，让"3 秒墙钟"口径在卡顿下也跑得完。 */
    private static final int ROCKET_WAIT_MAX = 80;
    /**
     * ★2.3.53 ②（用户 2026-09-26）：假设"最近一发烟花还能推我们"的时长（ms）。
     *
     * <p>依据（如实写明这是**我定的**余量，不是用户给的数）：烟花火箭寿命 = {@code 10*(1+飞行时长)+随机}
     * （最长 ≈52 tick ≈ 2.6 s），再加远程服务器/Via/包处理的滞后余量 → 取 **3 秒**。
     * 用户 2026-09-26 的原话只是"改吧"（同意我提的"不依赖客户端实体、最近 N tick 内发过就等够"）。
     */
    private static final long ROCKET_ASSUME_BURN_MS = 3000L;
    /**
     * ★2.3.53 ①：胸槽（穿/脱鞘）变化探针用的上一 tick 胸槽物品 + 本会话 tick 计数（只读、只打日志）。
     */
    private Item lastChestSlotItem = null;
    private int armorProbeTicks = 0;
    /**
     * ★2.3.55（用户 2026-09-26："全修"）：**刹停/驻留/下坠探针**的节拍与计数（只读、只打日志）。
     * 用来回答"到了上方为什么没切甲、在鞘翅上滑翔下沉、最后滑翔中断跳过"。
     */
    private static final int HOLD_PROBE_TICKS = 5;
    private int holdProbeTicks = 0;
    private int holdProbeLastLog = 0;
    private int holdProbeSetbackBase = 0;
    private int holdProbeVelocityBase = 0;
    /**
     * ★2.3.58 ③（用户 2026-09-26："那就2+3吧"）：连续大范围位置校正后"**停注入静止，让服务端与客户端
     * 重新同步**"的剩余 tick（&gt;0 = 正在静止；此期间不理会新的校正、不进相位机）。
     * 依据是 18:59 那 4 箱的探针数据：校正 ≈ 一格位移、方向多变、连竖直 ±1.7 都被顶回来 ⇒
     * 是"这一段运动服务端不认同"，换位置/换路治不了，只能先停手等两边对齐。
     */
    private static final int AC_SETTLE_TICKS = 20;
    private int acSettleTicks = 0;
    private double holdStartOffset = 0;
    /** 同一箱最多重来几次「对位 → 驻留」（驻留期间漂出容差时回炉）。 */
    private int alignAttempts = 0;
    /**
     * 本段水平飞行的「进入高度」基准（<b>连续脚高</b>，不是离散方块中心）：
     * <b>高度保持与掉高判定共用它</b>（{@link AltitudeGuard}）→ 只维持它、不做逐 tick 追层，
     * 既不会抖（脚基准铁律），也不会一路掉高去磨墙。
     */
    private double segEnterY = 0;
    /** segEnterY 是否已记录：未记录时一律不判掉高（避免拿默认值 0 去比）。 */
    private boolean segEnterSet = false;
    /** 已经进入"纯竖直"状态的段号（滞回用，-1 = 未进入）：见 {@link CornerApproach#KEEP_ALIGN_TOL}。 */
    private int alignVerticalIdx = -1;
    /** 卡住脱困：剩余抬升 tick、起始脚高、本目标已脱困次数。 */
    private int unstickTicks = 0;
    private double unstickFromY = 0;
    private int unstickCount = 0;
    /**
     * ★2.3.51（用户："AC 打回问题就按照你说的来"）：本目标是否已经为"服务端连续大范围位置校正"脱困重试过一次。
     * 第一次不再直接跳过目标，而是走既有的脱困（原地竖直抬升 + 重新规划）；同一目标第二次才真跳过。换目标时清零。
     */
    private boolean acUnstickTried = false;
    /**
     * ★2.3.51（用户："起点问题…按你说的来"）：起点自愈 —— 上一次规划失败时用的起点格，以及该格连续失败次数。
     * 同一格连续 2 次规划失败就换一个"三向截面都合格"的附近格重规划一次（见 {@link #tryRelocateStart(String)}）。换目标时清零。
     */
    private GridPathPlanner.Cell lastFailedStart = null;
    private int sameStartFails = 0;

    // ================= 预规划管线（2.0.235 起；2.0.238 队列化；2.0.239 并行化 + 加深） =================
    // 用户要的模型：在 A 点、起飞前就规划好 A→B 与 B→C；飞到 B、准备飞 C 之前，C→D 也已算完 ——
    // 也就是**永远保持"当前一程 + 后面若干程"已规划路线**，处理完一程立刻补下一程。
    //
    // 2.0.238 的教训（日志实证）：一条航段要算 5~15 秒，而箱子每 3~5 秒就消耗一程；当时是
    // "单搜索器串行 + 链式起点"（必须等前一程算完才知道下一程起点）→ 队列长期 0/2 → 每几箱就现算一次。
    // 2.0.239 关键认识：**下一程的起点根本不用等前一程算完**（起点 = 那一箱箱顶上一格，目标一定就知道）
    //   → 改成 preQueue 里每条目自带一个 planner，**并行推进**（每 tick 合计预算封顶），队列加深到 3。
    // 结构性不可用的目标（正上方遮挡）仍在预规划阶段就判掉并记账跳过，队列里永远是可用的航段。
    private static final int PRE_QUEUE_MAX = 3;

    /** 预规划队列里的一条：可能"在算"（planner != null）或"已算好"（waypoints != null）。 */
    private static final class PreEntry {
        BlockPos chest;                      // 这一程要去的箱子
        GridPathPlanner.Cell start;          // 预测起点（前一箱箱顶上一格）
        GridPathPlanner.Cell hover;          // 终点（该箱的悬停格）
        FlightCorridor corridor;
        FlightCorridor.Waiver waiver;
        GridPathPlanner planner;             // 在算时的搜索器
        int ticks;                           // 已算 tick 数
        List<Vec3d> waypoints;               // 算好后的拐点
        int pathLen;
    }

    private final List<PreEntry> preQueue = new ArrayList<>();
    /** 预规划单条 / 每 tick 合计的预算（合计封顶，避免并行时抢帧）。 */
    private static final int PRE_TIMEOUT_TICKS = 400;
    // ★2026-09-24 同步放大（1200/2.4ms/2400/4ms → 3000/5ms/6000/9ms）：
    //   预规划和现算用的是同一个 A*。长航段（40~60 格）在旧预算下"上一段都飞完了它还没算完"
    //   （实测 `预规划这一程还没算完（已 62 tick）→ 只好现算`，于是连续规划等于没生效）。
    private static final int PRE_NODE_BUDGET = 3000;
    private static final long PRE_NANO_BUDGET = 5_000_000L;
    private static final int PRE_TOTAL_NODE_BUDGET = 6000;
    private static final long PRE_TOTAL_NANO_BUDGET = 9_000_000L;
    /**
     * 复用预规划路径时允许的起点漂移（格）：超过就老老实实现算，绝不拿过期路径起飞。
     * 取 1.5 是有依据的——航段走廊本身要求"侧向离任何方块 ≥2 格"，所以整条预规划线两侧各有 2 格余量，
     * 实际起点横向偏 ≤1.5 格仍落在被验证过的净空里；再大就必须用当前位置重算。
     */
    private static final double PRE_REUSE_DRIFT = 0.2;
    /** 本段"贴墙磨"检测：连续多少 tick 没能更接近当前拐点 + 本段到拐点的最近距离。 */
    private int segNoProgress = 0;
    private double segBestDist = Double.MAX_VALUE;
    /** 落地微调（WALK）计时，以及"开箱超时后是否已经重走过一次"。 */
    private int walkTicks = 0;
    private boolean walkRetried = false;
    /** 滑翔闪断连续 tick 计数（ALIGN 阶段宽限用）。 */
    private int noGlideTicks = 0;
    /** 同一箱因"规划起点过时"重算的次数。 */
    private int staleReplans = 0;
    /** 同一目标的累计规划 tick（不被起点过时重算重置）。 */
    private int planTotalTicks = 0;
    /** ★纠偏遥测：已消费到的引擎位置校正计数，以及同一目标累计的"大范围"校正次数。 */
    private int seenSetbacks = 0;
    private int bigSetbacks = 0;
    private int cornerBrakeTicks = 0;   // ★2.6.218 拐点前压速计数
    /** ★2.6.244：上一拍实际注入的速度（起步/换段平滑用，0 = 无历史）。 */
    private double lastInjectedSpeed = 0.0;
    // ★2.6.195（保留）：中等幅度、方向交替的校正检测（反作弊矫正那一类，不属于箱子降落）
    private double lastMediumDx = 0, lastMediumDz = 0;
    private int lastMediumAge = -999;
    private int mediumAlternations = 0;
    /** ★"因纠偏重规划"的硬限流倒计时。 */
    private int setbackReactCd = 0;
    /** ★2.6.43 修问题6：进悬停圈后"还没停住"的累计 tick（离带/拆路清零，满
     *  {@link #OPEN_ARRIVE_GATE_TICKS} 圈内累计 tick 就强制开箱）。 */
    private int arriveGateTicks = 0;
    /** ★2.6.146：悬停圈的"位置没动"判定 —— 上一拍位置与连续没动拍数（速度字段被滑翔物理放大，靠不住）。 */
    private net.minecraft.util.math.Vec3d arriveLastPos = null;
    private int arriveStillTicks = 0;
    /**
     * ★2.6.147（实跑 10:06:45–10:06:49 铁证：目标箱 19/21 水平偏 0.34 格，人在井沿上反复
     * "落地 → 重规划 → 起飞"，x/z 一格没动）：**落地后先走正，再允许起飞**。
     * 这是同一个 1×1 井沿问题 —— 身体还压在井沿上时直接竖直起飞，下一拍又落回原处。
     * 只处理"末拐点 + 箱在下方 + 水平偏 >0.2"这一小块，超时仍回退到原起飞路径，绝不卡死。
     */
    private static final int CHEST_GROUND_ALIGN_MAX_TICKS = 40;
    private int chestGroundAlignIdx = -1;
    private int chestGroundAlignTicks = 0;
    /** ★规划期间"低头下潜等落地"的计数（落地后清零）。 */
    private int planFallTicks = 0;
    /** ★2.6.150：本目标是否已经在规划期补过一次起飞（防止"起飞↔规划"来回打转）。 */
    private boolean planReglideTried = false;
    /** ★2.6.151：「玩家 → 当前拐点」直线（紫线）净空检查的节拍计数。 */
    private int cornerLineCheckTicks = 0;
    private int dropTicks = 0;
    /**
     * ★2.3.41 ②：掉落前"等水平速度压到 0"已用 tick 数（用户要求下坠前确认水平没速度）。
     * <p>（2.3.19 那两个"掉落起点钉死坐标"字段 {@code dropAnchorX/dropAnchorZ} 已随本项一起删除：
     * 用户明确要"自由下坠"，不再每 tick {@code setPosition} 回写。）
     */
    private int dropBrakeTicks = 0;
    /** ★2.3.41 ③：落地走正用男中音——本次走正是否已发过寻路目标 / 是否已重发过一次。 */
    private boolean walkPathSent = false;
    private boolean walkPathResent = false;
    /** ★2.3.21：飞行段"想飞但实际水平速度≈0"的连续 tick 数（撞墙/被服务端拉回的早期识别）。 */
    private int noMoveTicks = 0;
    /** 因服务端校正而重规划时，必须原样使用校正后的身体格，禁止再“自愈”回旧井内起点。 */
    private boolean plannerStartMustBeExact = false;
    /** 起飞后竖直离井：脚底起点与引导 tick。 */
    private double takeoffGuideStartY = Double.NaN;
    private int takeoffGuideTicks = 0;
    /** 普通航线竖向控制器：按拐点锁住俯仰符号，不再逐拍翻面。 */
    private int routeVerticalIdx = -1;
    private float routeVerticalYaw = 0.0f;
    private float routeVerticalPitch = 90.0f;
    /** 箱顶开箱控制器：进入最终箱列后完全脱离普通航线控制器。 */
    private boolean chestTerminalControllerActive = false;
    private float chestTerminalYaw = 0.0f;
    private float chestTerminalPitch = -90.0f;
    private int chestTerminalTicks = 0;
    private double dropStartY = 0;
    private float dropHealth = 0;
    /**
     * 起飞豁免：以起飞点为中心的半边柱（水平 ±N 格、不低于起飞点）视为无约束（"开完箱起飞"）。
     *
     * ★2.6.69（用户 2026-10-13 追问："严格走廊无路？我问你怎么飞过来的，飞过来开箱一路没有问题，
     *   飞回去就没有路啦？"）：**1 → 3**。
     * <p>2.6.68 实跑 22:15:55 铁证：出城规划 UNREACHABLE（严格走廊无路），诊断写得很清楚 ——
     *   <pre>起点 -472179,-41,-140424 三向截面：
     *      东西向=侧向偏移(0,2,-2)：幽匿块
     *      上下向=侧向偏移(-2,0,1)：幽匿脉络
     *      南北向=侧向偏移(-2,2,0)：幽匿脉络
     *   起点自愈：附近 2.0 格内找不到「体积 + 三向截面」都合格的格子</pre>
     *   **不是回程没有路，是出发点四面被幽匿脉络/幽匿块堵死、第一步就迈不出去**。
     *   飞过来没事是因为逐箱飞：每程起点都是上一个箱子正上方（被豁免）；而最后一程的起点是
     *   "开完最后那个箱子悬停的位置"，那一格恰好落在幽匿脉络堆里。
     * <p>只放开**起飞离场这一小块**（水平 3 格、不低于起飞点），出了 3 格走廊规则一字不改；
     * 开箱走位那条物理安全线也一字不改。
     */
    private static final int DEPART_WAIVER_RADIUS = 3;
    /** 严格对位硬超时（tick）：对不出来就跳过这个箱子，绝不带着偏移掉落。 */
    private static final int ALIGN_TIMEOUT = 200;
    /** 驻留硬超时（tick）：停不稳就跳过，绝不让带偏移的掉落发生。 */
    private static final int HOLD_TIMEOUT = 200;
    /** ★2.6.176：驻留已满但自动吃还在进食时，最多再等多少 tick（5 秒）让这一口吃完。 */
    private static final int EAT_HOLD_EXTRA_MAX = 100;
    /**
     * ★2.3.114（用户 2026-09-30："在进入停顿的时候开启原版男中音的自动吃，在打开箱子前关闭。"）：
     * true = 这次驻留的「自动吃」是**我们开的**（开箱前由我们关掉）；用户本来就开着时不置位、也不去关它。
     */
    private boolean autoEatOpenedByHold = false;
    /** 同一箱最多重来 3 轮「对位 → 驻留」，仍停不稳就跳过。 */
    private static final int MAX_ALIGN_ATTEMPTS = 3;
    /** 自然掉落硬超时（tick）。 */
    private static final int DROP_TIMEOUT = 100;
    /** 与悬停点（箱列正上方 chest.y+悬停高度）的 3D 距离小于此值就转 ALIGN（先对位、再驻留、后掉落）。 */
    private static final double ALIGN_ENTER = 2.5;
    /**
     * ★2.6.38（用户裁定原话："换一种思路，不要等了，也不要切甲了，直接沿着轨迹垂直向下飞，
     * 悬停在箱子上方一格开箱然后继续飞"；追问原话："没有任何时刻鞘翅离开控制懂吗？
     * 中途怎么下降避障箱子上面就怎么下降"）：寻路终点 = 箱子正上方的悬停线格。
     * 到点后不 ALIGN/HOLD/DROP/WALK、不换甲 —— 律悬停开箱，开完直接规划下一箱。
     * 中途与末段下降走同一套规划路径（避障、垂直段、拐点铁律全部复用）。
     *
     * <p>★2.6.39（2.6.38「开启后一动不动」实证修复）：线格取 <b>chest.y+2</b>（不是 +1）。
     * 规划器线格 = 头格，体积判据 {@link WorldSpace#clear} 含「脚下那一块碰撞顶面 +1.8 ≤ 体格」
     * （LINE_BODY=1 ⇒ 脚下必须是空气）；若取 chest.y+1，脚下 = 箱子本身（有碰撞）→ clear()
     * 恒 false → 终点不可达 → 每箱烧满两轮 20000 节点才跳过（日志：「两轮搜索都到节点上限」，
     * 玩家全程 onGround 站着 = 「开启功能后直接不动了」）。
     *
     * <p>★2.6.41（用户要求"将箱子处的规划悬停点向上提高一格"）：线格由 chest.y+2 抬到 <b>chest.y+3</b>。
     * <ul>
     *   <li>脚下 = chest+2（空气）✓ —— +1 那条死路（脚下=箱子本身）依旧避开；</li>
     *   <li>交互距离仍然宽裕：到达判据是「脚+0.5 到线格 3D 距离 &lt; OPEN_ARRIVE_TOL=1.0」，
     *       最坏脚 ≤ 线格+0.5 = chest+3.5；滑翔是趴下姿态、眼高约 0.4 ⇒ 眼 ≤ chest+3.9，
     *       箱顶面 chest+0.875 ⇒ 射线 ≤ 3.1 格（<4.5 交互距离）✓。
     *       （2.6.39 那句"射线 ≤4.25"是按<b>站立</b>眼高 1.62 算的保守上界，滑翔姿态根本到不了那个高度。）</li>
     *   <li>随之多验一格严格净空：下降段预验从 chest+4 起（原 chest+3），悬停区 chest+1~+3 走宽松掉落判据。</li>
     * </ul>
     */
    private static final int OPEN_HOVER_CELL = 3;   // 箱上悬停线格（= 箱上第三格；★2.6.41 由 2 抬高一格）
    /** ★2.6.39 FLY→开箱交棒判距（3D，from=脚+0.5）：收紧到 1.0 —— 开箱不再有 ALIGN 二次收敛，
     *  到点必须已在交互距离内：垂直到达时脚 ≤ chest+3.5、眼 ≤ chest+5.12、箱顶 chest+0.87 ⇒ 射线 ≤4.25 格。 */
    private static final double OPEN_ARRIVE_TOL = 1.0;
    /** ★2.6.43 修问题6「到位判定收紧」：交棒开箱的**速度门槛** —— 位置到了还得**停得住**才开。
     *  水平 ≤0.3（末段 PURE_VERTICAL 每 tick 把水平钉 0，基本白给）；
     *  |vy| ≤0.8（末段竖直注入有 0.45 的地板，到位收敛后必然落进来）。
     *
     *  <p>★2.6.46 用户裁定（原话："箱子上面的竖直起落和飞行途中的升高降落不就是同一个道理吗？
     *  代码都一样，你非要给他加一堆额外的东西做什么？"）：2.6.44 为了让末段"不再 ±90 来回翻"，
     *  另造了一套比例收速 + 俯仰限速 + 进圈锁 aim，并把门槛收到 0.15/0.25 —— 等于把<b>末段
     *  从中途那条竖直路里拆了出去</b>。实跑（2.6.44 / 2.6.45 两局）证明拆出去之后末段俯仰角
     *  落到 ≈0°，律注入的横向分量不再是 0（中途段 pitch=±90 时数学上恒为 0），横向速度攒到 1.073，
     *  两条会话 0 箱、全被服务端拽走跳过。⇒ 拆出去的部分全部并回中途那一条，门槛还原 0.3 / 0.8。 */
    private static final double OPEN_ARRIVE_MAX_H = 0.3;
    private static final double OPEN_ARRIVE_MAX_V = 0.8;
    /**
     * ★2.6.47「到点就停」用的注入速度（格/下）：**刚好是每下那点重力**（实测 0.08）。
     *
     * <p>末拐点进了圈之后仍按老规矩注入时，速度地板 0.45 会一步越过目标、下一帧翻面 —— 视角
     * 90 ↔ -90 一帧一变、人上下颠 0.4 格（2.6.46 实跑 15:04:13.80–14.30 逐帧）。停的做法不是
     * 另造手法，就是**不追那 0.45**：俯仰角恒定朝上、速度只给重力那一点，客户端扣完重力正好 0，
     * 人原地不动，视角不再翻。近箱时 {@code amountFloor} 已经是 0.05，所以 0.08 真能按 0.08 注入。
     *
     * <p>注：律的悬停（开箱/取物/静止同步那一路）保持"报 0 + 烟花照放"，与用户手动完全一致 ——
     * 2.6.47 曾经在悬停时报「向上 0.08」，那是我在没弄清原因时加的猜法，已随停发烟花那条一起撤回。
     */
    private static final double OPEN_HOLD_V = 0.08;
    /**
     * ★2.6.142（用户 2026-10-24："这个对齐，在任何需要上下的部分都是有用的，毕竟这样可以去除
     * 向下进入一格空间内开箱的情况"）：**竖直细接近** —— 末拐点水平一进 1 格，竖直方向就不再
     * "瞄准就冲"，改成"顶住 2 拍、挪一小步"的节奏。
     *
     * <p>为什么必须这么做：滑翔的下潜是 0.85~0.96 格/tick（2.6.140 实测），而到位窗口只有 1.0 格，
     * 等于 1~2 拍就穿过去；箱子往往就在那一格空间里，冲进去就卡死（user 说的"向下进入一格空间内开箱"）。
     * 顶住的那 2 拍用 {@link #OPEN_HOLD_V}=0.08 朝上，正好被重力扣平 → 原地不动、下潜动量归零；
     * 第 3 拍才朝下挪 {@link #FINE_VERT_STEP_SPEED}，从零速度起步，实际位移远小于 1 格。
     */
    private static final int FINE_VERT_BRAKE_TICKS = 3;
    private static final double FINE_VERT_STEP_SPEED = 0.25;
    /** ★2.6.154：刹车拍的速度（几乎为 0，但**不取消 travel**）——见刹车分支的说明。 */
    private static final double FINE_VERT_BRAKE_V = 0.02;
    /** 箱顶控制器只在悬停层附近允许交棒；不能在穿过悬停层时靠速度门槛抢开。 */
    private static final double CHEST_HOVER_BAND = 0.35;
    /** 滑翔悬停时速度字段会被物理放大到约 0.85；位置稳定时允许按真实位置判停。 */
    private static final double CHEST_HOLD_REPORTED_MAX_V = 0.90;
    /**
     * ★2.6.143：**往下走**时提前多少格开始"细接近"。
     *
     * <p>上走 2.5 格够了（撞不了东西），下走必须留刹车距离：滑翔下潜 0.85~0.96 格/拍，
     * 只留 2.5 格等于七折就穿过去了（2.6.142 那版就是 2.5，等于没刹）。6 格按节拍 ~0.3 格/拍算
     * 约 1 秒，够把动量收干净再进"一格空间"。
     */
    private static final double FINE_VERT_DOWN_ZONE = 6.0;
    /**
     * ★2.6.145：「先对齐、再上下」的兜底。同一个拐点补横偏补了这么多 tick 还没进 0.2 的窗
     * （墙角顶住、被方块挡、或者那个格子本来就进不去），就把窗口放宽到
     * {@link #V_ALIGN_LOOSE_TOL} 放行 —— 宁可偏一点上下，也绝不在墙角耗死。
     */
    private static final int V_ALIGN_STALL_TICKS = 40;
    private static final double V_ALIGN_LOOSE_TOL = 0.6;
    /** ★2.6.145：本 tick 是否处在「垂直段补横偏」状态（给 applyApproachPolicy 压低注入下限、免掉掉高判定）。 */
    private boolean verticalAlignActive = false;
    /** ★2.6.145：垂直段补横偏的拐点号与累计 tick（换拐点即清零）。 */
    private int vAlignIdx = -1;
    private int vAlignTicks = 0;
    /** ★2.6.145：本拐点是否已经打过"放宽对齐"那条日志（只打一次，别刷屏）。 */
    private boolean vAlignLoosened = false;
    /** ★2.6.142：竖直细接近的节拍计数（1..{@link #FINE_VERT_BRAKE_TICKS}，离开细接近即清零）。 */
    private int fineVertTicks = 0;
    /** ★2.6.148：纯竖直段的俯仰角记忆（±90 只在这个死区外才改，防止人在目标高度上下飘时逐拍翻面）。 */
    private float lastVertPitch = 90.0f;
    /**
     * ★2.6.54（用户裁定"出城问题A"）：出城飞行段**最后下降**的列心对准门槛（格）。
     *
     * <p>和下挖那道 0.2 门槛同一个物理理由：人宽 0.6（±0.3）、井宽 1 格，偏出列心超过 0.2
     * 就有超过 1/3 的脚掌骑在井外那一格上 —— 直落时脚下踩的是井外的顶面，人挂在井沿上下不去
     * （2.6.51 实跑 17:30:08–17:30:13 逐帧，偏 0.26 格，5 秒起落循环、x/z 一格没动）。
     */
    private static final double EXIT_COLUMN_ALIGN = 0.2;
    /** ★2.6.130：空中交接的“到点”半径；必须同时对正列心才交给竖井上升。 */
    private static final double EXIT_AIR_HANDOVER_DIST = 1.0;
    /**
     * ★2.6.147（实跑 10:07:59 铁证：出城接力点距末拐点 1.69 格，旧门槛 1.5 判"没到"，
     * 随后误用最后一段的井口偏移 16.93 格去算空中交接 → 在接力点上下抖死）：
     * 中间接力点只是"路过"，不需要像开箱那样精确停在 1.0 格内；2.0 格就交给
     * {@link #advanceExitChain()}，下一段会从当前位置重新规划，略早一点没有副作用。
     */
    private static final double EXIT_CHAIN_ARRIVE_DIST = 2.0;
    /**
     * ★2.6.110（用户 2026-10-22 原话："把井口周围 3 格也算放行"）：出城终点（竖井列）豁免的水平半径。
     *
     * <p>2.6.104 起豁免半径是 0（只放行井列本身），结果"从旁边房间踏进井列"那一步
     * 卡在**房间那一侧**不满足「侧向±2」——19:10:50 那局 10 万→50 万节点全烧完、人离井才 51.9 格。
     * 放到 3 与出去时的"起飞列 ±3"对称：井口周围 7×7 的列一起放行，那一步两端都过关。
     * 只影响出城飞行段的豁免（开箱不受影响）。
     */
    private static final int EXIT_GOAL_WAIVER_RADIUS = 3;
    /** ★2.6.43：进悬停圈后累计"还没停住"的兜底 tick —— 圈里泡满 2 秒就强制开箱，绝不卡死。 */
    private static final int OPEN_ARRIVE_GATE_TICKS = 40;
    /** ★2.6.43 修问题6「被拽回处理」：被服务端校正后，人离**剩余路径折线** ≤此值（格）就续飞
     *  当前路径，不整段 releaseDropState()+beginLeg() 重规划重进近（走廊侧向 ±2 → 容差给 4 格）。 */
    private static final double SETBACK_CONTINUE_MAX_OFF = 2.0;
    /** 起飞确认滑翔后，先在原列竖直离开井口，再允许第一段水平转向。 */
    private static final double TAKEOFF_MIN_ASCENT = 1.0;
    private static final int TAKEOFF_GUIDE_MAX_TICKS = 8;
    /** ★2.3.39：竖直进来的拐点，"高度上也到了"的容差（格）——超过它就继续飞这一段，不再算到点。 */
    private static final double VERT_ARRIVE_TOL = 0.25;
    /** ★2.3.39：同一个拐点"横向已到、高度差补不下来"的兜底 tick（被方块顶住时放行，绝不卡死）。 */
    private static final int VERT_ARRIVE_STALL = 40;
    /** ★2.3.39：拐点补高兜底的现场（拐点下标 / 累计 tick / 是否已打过日志）。 */
    private int cornerStallIdx = -1;
    private int cornerStallTicks = 0;
    private boolean cornerStallLogged = false;
    /** 拐点切段前的出口连接验证与低频取证。 */
    private int blockedCornerIdx = -1;
    private boolean blockedCornerLogged = false;
    /** 进入 OPEN 时冻结的实际脚底高度；悬停增稳以这个高度为唯一目标。 */
    private double chestHoverAnchorY = Double.NaN;
    private long lastCornerAdvanceAge = Long.MIN_VALUE;
    private int lastTurnAge = -1000;
    private int lastTurnVelocityMismatchAge = -1000;
    private Vec3d lastTurnDir = Vec3d.ZERO;
    /**
     * ★2.6.46（用户裁定）：这里曾有三个"额外的东西"——末段专用的 {@code settleSlewWp / settleSlewPitch}
     * 俯仰限速现场、{@code hoverAtFinalWp} 进圈锁 aim、{@code slewSettlePitch()} 方法，
     * 全部删除。末段开箱与中途竖向现在由 {@link #injectChestTerminalVelocity} 和
     * {@link #injectRouteVerticalVelocity} 分开接管，避免普通航线状态泄漏到箱顶末段。
     * 不再分叉；末段俯仰角由此恢复成中途那条路的 ±90，律注入的横向分量回到 0。
     */
    /**
     * ★2026-09-24 新基准：航段线格 = <b>玩家头部所在方块</b>（滑翔时是趴下姿态，头 = 碰撞箱上沿）。
     *
     * <p>为什么：甲飞一去掉，人全程在滑翔（趴下），旧的"线格 = 脚 + 上方 2 格身体"整套失准。
     * 现在线格只验<b>头那一格</b>，上下净空交给走廊的「上 corridorUp / 下 1」—— 当时是「上4 / 下1」，
     * 两者相加（头格 + 头上 4 + 头下 1 = 6 格）与旧模型（脚格 + 上方 2 格体积 + 脚上下 4/1 = 6 格）
     * <b>净空包络完全等价</b>，只是整体上移到头部。
     * ★2.3.51：corridorUp 由 4 缩到 2（用户要求："上方四格确实该缩小了，改为两格"），
     * 包络随之收到 4 格 —— 这是有意放宽，不是失准。
     */
    private static final int LINE_BODY = 1;
    /** 竖直通道（箱列正上方掉落通道）体积：站立时会 stopGliding（碰撞箱 1.8），保守按 3 格验。 */
    private static final int BODY_HEIGHT = 3;

    // ================= 环节四：收取 =================
    private LootTransfer transfer = null;
    private int openTicks = 0;
    private int openTimer = 0;
    private boolean openSent = false;
    private int lootTicks = 0;
    private int lootTimer = 0;
    private int lootTaken = 0;
    /**
     * ★2.6.98：本箱/本程真正搬走的**物品个数**（不是「搬了几次」）。
     *
     * <p>实跑取证（2026-10-20 20:33:55）：结算写的是「累计附魔金苹果 29 组」，可那 29 是
     * {@link LootTransfer} 的搬动次数（白名单里有附魔之瓶/烤马铃薯/金胡萝卜/紫水晶，不只是苹果），
     * 而且箱子里的附魔之瓶很多是一格 1~3 个，按「组」报就把 29 个说成了 29 组。
     * 现在分别记「本箱物品数 / 本箱苹果数 / 本程物品总数」，结算按**个**报「累计战利品」。
     */
    private int lootItems = 0;
    private int lootApples = 0;
    private int lootItemsTotal = 0;
    private int breakProgress = 0;
    private int waitTicks = 0;
    private int airConfirmTicks = 0;

    private static final int AIM_LOOK = 2;
    private static final int AIM_WAIT = 3;
    private static final int OPEN_TIMEOUT = 120;
    private static final int LOOT_INTERVAL = 3;
    /** 容器已无目标物后，需要连续几次空轮询才认定取完（等服务端确认）。 */
    private static final int LOOT_CONFIRM = 2;
    private static final int LOOT_TIMEOUT = 160;

    // ---- 垃圾丢弃 ----
    private int trashTimer = 0;
    private int trashCooldown = 0;

    // ---- 卡住检测 ----
    private double lastX = 0, lastY = 0, lastZ = 0;
    private int stuckTicks = 0;

    // ---- 设置 ----
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgCorridor = settings.createGroup("航段走廊");
    private final Setting<ChestMode> mode = sgGeneral.add(new EnumSetting.Builder<ChestMode>()
        .name("模式")
        .description("破箱：站在箱顶用斧子挖掉箱子；搜箱：右键打开箱子，只取走附魔金苹果再关屏飞走（箱子保留）。")
        .defaultValue(ChestMode.SEARCH)
        .build()
    );
    private final Setting<String> seedSetting = sgGeneral.add(new StringSetting.Builder()
        .name("种子")
        .description("世界种子（多人服用 /fuyi seed 设置后这里留空读取）")
        .defaultValue("")
        .build()
    );
    private final Setting<Integer> radius = sgGeneral.add(new IntSetting.Builder()
        .name("搜索半径")
        .description("以玩家为中心定位古城的搜索半径（方块）。取半径内【第一个真正生成】的古城。")
        .defaultValue(1024).min(256).max(60000).sliderMin(256).sliderMax(8000)
        .build()
    );
    private final Setting<Boolean> onlyAppleChests = sgGeneral.add(new BoolSetting.Builder()
        .name("只找附魔金苹果")
        .description("开启：只把【掷骰判定真出附魔金苹果】的箱子当目标（推荐）。关闭：该城全部战利品箱都去。")
        .defaultValue(true)
        .build()
    );
    // ================= ★2.6.86：拿取战利品（只列古城箱子真会出的 33 种） =================
    /**
     * ★2.6.65（用户 2026-10-13）：拿取物品白名单。六个开关。
     *
     * <p>★2.6.86（用户 2026-10-15 原话："将古城的所有箱子内的战利品列表加入开箱的可选，
     * 不要使用单独的勾选而是像彗星的其他模块一样从物品中选择"）：
     * 六个 {@link BoolSetting} → 一个 {@link ItemListSetting}，列表**只列古城箱子真会出的 34 种**
     * （{@link #CITY_LOOT}），不是全部物品。
     *
     * <p>为什么改成这样：2.6.65 那六个开关里有两个是错的 ——
     * 「附魔之瓶」被写成「药水 + 显示名含中文『附魔之瓶』」，而附魔之瓶的真身是
     * {@code minecraft:experience_bottle}（独立物品，不是 potion，见 2026-10-15 14:31 那局实跑：
     * 箱子里实际开出 9 个 experience_bottle，一个都没被拿），而且这台没装中文语言包，
     * 显示名是英文，"含中文" 那一半永远为假。按物品本身选就不会再有这种错。
     *
     * <p>清单来源（2026-10-15 从 1.21.8 版本 jar 的战利品表直接读出，不是猜的）：
     * {@code data/minecraft/loot_table/chests/ancient_city.json} 28 种
     * + {@code ancient_city_ice_box.json} 5 种 + 战利品表用 book+附魔函数实际产出的附魔书 1 种 = 34 种。
     */
    private final SettingGroup sgLootWhite = settings.createGroup("拿取战利品");

    /**
     * ★2.6.86：古城箱子**真会开出**的全部 34 种物品 —— 「拿取战利品」列表只列这些。
     *
     * <p>2026-10-15 从 1.21.8 版本 jar（{@code .../versions/1.21.8-Fabric 0.17.3/1.21.8-Fabric 0.17.3.jar}）
     * 里直接读出的战利品表，不是猜的：
     * <ul>
     *   <li>{@code data/minecraft/loot_table/chests/ancient_city.json} —— 28 种（主城箱）</li>
     *   <li>{@code data/minecraft/loot_table/chests/ancient_city_ice_box.json} —— 5 种（冰窖箱）</li>
     *   <li>附魔书 —— 表里写的是 {@code minecraft:book} + {@code enchant_with_levels} 函数，
     *       实际开出来是 {@code ENCHANTED_BOOK}（2026-10-15 14:31 实跑里出现过 5 次）</li>
     * </ul>
     *
     * <p>注意：2.6.65 那六个开关里的「<b>金苹果</b>」古城箱子里根本没有（只有附魔金苹果），
     * 所以 2.6.86 把它从列表里去掉了 —— 换了设置之后旧的勾选会清空，需要重新勾一次。
     */
    private static final Set<Item> CITY_LOOT = Set.of(
        // ---- 主城箱 chests/ancient_city.json（27 种）----
        Items.AMETHYST_SHARD,               // 紫水晶碎片
        Items.BONE,                         // 骨头
        Items.BOOK,                         // 书
        Items.CANDLE,                       // 蜡烛
        Items.COAL,                         // 煤炭
        Items.COMPASS,                      // 罗盘
        Items.DIAMOND_HOE,                  // 钻石锄
        Items.DIAMOND_HORSE_ARMOR,          // 钻石马铠
        Items.DIAMOND_LEGGINGS,             // 钻石护腿
        Items.DISC_FRAGMENT_5,              // 唱片碎片
        Items.ECHO_SHARD,                   // 回响碎片
        Items.ENCHANTED_GOLDEN_APPLE,       // 附魔金苹果
        Items.EXPERIENCE_BOTTLE,            // 附魔之瓶（2.6.65 认成 potion，永远拿不到 → 2.6.86 改正）
        Items.GLOW_BERRIES,                 // 发光浆果
        Items.IRON_LEGGINGS,                // 铁护腿
        Items.LEAD,                         // 拴绳
        Items.LEATHER,                      // 皮革
        Items.MUSIC_DISC_13,                // 唱片13
        Items.MUSIC_DISC_CAT,               // 猫唱片
        Items.MUSIC_DISC_OTHERSIDE,         // 彼岸唱片
        Items.NAME_TAG,                     // 命名牌
        Items.POTION,                       // 药水
        Items.SCULK,                        // 幽匿块
        Items.SCULK_CATALYST,               // 幽匿催发体
        Items.SCULK_SENSOR,                 // 幽匿感测体
        Items.SILENCE_ARMOR_TRIM_SMITHING_TEMPLATE,   // 幽匿锻造模板
        Items.SOUL_TORCH,                   // 灵魂火把
        Items.WARD_ARMOR_TRIM_SMITHING_TEMPLATE,      // 潜影锻造模板
        // ---- 冰窖箱 chests/ancient_city_ice_box.json（5 种）----
        Items.BAKED_POTATO,                 // 烤马铃薯
        Items.GOLDEN_CARROT,                // 金胡萝卜
        Items.PACKED_ICE,                   // 紧密霜石
        Items.SNOWBALL,                     // 雪球
        Items.SUSPICIOUS_STEW,              // 谜之炖菜
        // ---- 实跑补充（表里是 book + 附魔函数）----
        Items.ENCHANTED_BOOK                // 附魔书
    );

    private final Setting<List<Item>> takeLoot = sgLootWhite.add(new ItemListSetting.Builder()
        .name("拿取战利品")
        .description("点开列表（**只列古城箱子真会出的 34 种战利品**）勾选要从箱子里搬走的物品，可勾多个。"
            + "勾中的物品一律搬进背包（同一个盒子），且在城内不会被当成垃圾丢掉。"
            + "默认只勾附魔金苹果（2.6.65 起的旧默认），其余要什么自己勾。")
        .filter(CITY_LOOT::contains)
        .defaultValue(Items.ENCHANTED_GOLDEN_APPLE)
        .build()
    );
    private final Setting<Boolean> fallbackAllWhenNoApple = sgGeneral.add(new BoolSetting.Builder()
        .name("无苹果时退回全城")
        .description("开启：该城掷骰结果一个苹果箱都没有时，改为把全城箱子当目标。默认关闭（无目标就明确报告，不空跑）。")
        .defaultValue(false)
        .build()
    );
    private final Setting<Integer> hoverHeight = sgGeneral.add(new IntSetting.Builder()
        .name("悬停高度")
        .description("寻路唯一终点 = 箱子 y + 本值（严格箱子正上方这么多格，默认 7）。到点后关鞘自然竖直掉落到箱顶，不用甲飞下坠。")
        .defaultValue(7).min(3).max(16).sliderMin(3).sliderMax(16)
        .build()
    );
    private final Setting<Double> dropTol = sgGeneral.add(new DoubleSetting.Builder()
        .name("落点容差")
        .description("空中只要落在箱列这个水平半径内就允许掉落（默认 0.5：落在箱子上或紧邻一格内）。精确对位交给落地后「贴地走到箱子中心」，落点不必踩在箱子上。")
        .defaultValue(0.5).min(0.3).max(1.5).sliderMin(0.3).sliderMax(1.5)
        .build()
    );
    private final Setting<Double> alignTol = sgGeneral.add(new DoubleSetting.Builder()
        .name("对齐容差")
        .description("飞行中「垂直段要先横向对齐该列」的判定阈（格）。默认 0.4，与箱子的落点无关（落点看「落点容差」）。")
        .defaultValue(0.4).min(0.15).max(0.9).sliderMin(0.15).sliderMax(0.9)
        .build()
    );
    private final Setting<Double> dropWindow = sgGeneral.add(new DoubleSetting.Builder()
        .name("落点高度窗口")
        .description("悬停高度（箱 y+悬停高度）往上这个范围内都允许放行掉落（默认 2.5）。调小=更严格贴 chest+y，但到达时略高就会反复对位。")
        .defaultValue(2.5).min(0.5).max(6.0).sliderMin(0.5).sliderMax(6.0)
        .build()
    );
    private final Setting<Integer> holdTicks = sgGeneral.add(new IntSetting.Builder()
        .name("驻留时长")
        .description("严格到达箱列正上方后原地驻留多少 tick 再掉落（20 tick = 1 秒）。驻留期间水平速度恒为 0，避免速度过快冲过头导致落点歪斜。")
        .defaultValue(20).min(0).max(100).sliderMin(0).sliderMax(100)
        .build()
    );
    // ---- 航段走廊（硬要求：规划的线全程在垂直截面上离任何方块至少 N 格，上方 2 格、下方 1 格）----
    private final Setting<Integer> corridorLateral = sgCorridor.add(new IntSetting.Builder()
        .name("侧向净空")
        .description("规划线两侧（垂直于航向）必须空出的格数：线是东西走向时，南北各空这么多；垂直升降段则四周一圈都按这个数。默认 2。")
        .defaultValue(2).min(0).max(6).sliderMin(0).sliderMax(6)
        .build()
    );
    private final Setting<Integer> corridorUp = sgCorridor.add(new IntSetting.Builder()
        .name("线上方净空")
        .description("规划线正上方必须空出的格数（沿线全程）。默认 2（★2.3.51 按用户要求由 4 缩小为 2）。房间内上方不足 2 格的箱子在严格规则下会判不可达（日志会逐条报出）。")
        .defaultValue(2).min(0).max(12).sliderMin(0).sliderMax(12)
        .build()
    );
    private final Setting<Integer> corridorDown = sgCorridor.add(new IntSetting.Builder()
        .name("线下方净空")
        .description("规划线正下方必须空出的格数（沿线全程）。默认 1。")
        .defaultValue(1).min(0).max(6).sliderMin(0).sliderMax(6)
        .build()
    );
    private final Setting<Integer> exemptRadius = sgCorridor.add(new IntSetting.Builder()
        .name("开箱豁免半径")
        .description("唯一豁免区：目标箱正上方这个水平半径内不套用走廊净空（将要降落开箱 / 开完箱起飞）。默认 0 = 只放行箱列本身（最严格）；调大等于允许在箱子上方 ±N 内横移，与「必须从正上方掉落」冲突。")
        .defaultValue(0).min(0).max(8).sliderMin(0).sliderMax(8)
        .build()
    );
    private final Setting<Double> turnPenalty = sgCorridor.add(new DoubleSetting.Builder()
        .name("拐弯代价")
        .description("A* 每拐一个弯额外付的代价（等效\"愿意为少拐一个弯多飞几格\"）。0 = 拐弯免费（旧行为，会出现大量阶梯拐弯）；默认 1.5。")
        .defaultValue(1.5).min(0.0).max(6.0).sliderMin(0.0).sliderMax(6.0)
        .build()
    );
    private final Setting<Boolean> renderCorridor = sgCorridor.add(new BoolSetting.Builder()
        .name("显示走廊")
        .description("在每个拐点画出该段要求的垂直截面净空框（青=航段走廊，灰=豁免区），用于肉眼核对规则。默认关，避免画面过密。")
        .defaultValue(false)
        .build()
    );
    /**
     * ★2026-09-24（新设置，新键名）：搜索启发权重（weighted A*）。
     *
     * <p>为什么必须加：实测长航段（49/60 格）在"精确启发"下要探两万格都摸不到终点，
     * 每段卡 5 秒；而 14~30 格的短航段 1 秒就出结果。给启发式加权重后搜索会"朝终点冲"，
     * 长航段通常几百到几千格就出结果（<b>代价是路径可能比最短多一两个拐点</b>）。
     * 1.0 = 精确最短（慢）；默认 1.5。
     */
    private final Setting<Double> heuristicWeight = sgCorridor.add(new DoubleSetting.Builder()
        .name("搜索启发权重")
        .description("A* 朝终点冲的强度：1.0=精确最短但长航段很慢；越大越快、路径可能多一两个拐点。默认 1.5。")
        .defaultValue(1.5).min(1.0).max(3.0).sliderMin(1.0).sliderMax(3.0)
        .build()
    );
    private final Setting<Double> climbSpeed = sgGeneral.add(new DoubleSetting.Builder()
        .name("爬升速度")
        .description("垂直爬升写入的速度（格/tick）。实际速度取 max(本值, 当前速度)。")
        .defaultValue(0.5).min(0.2).max(1.7).sliderMin(0.2).sliderMax(1.7)
        .build()
    );
    private final Setting<Integer> stuckTimeout = sgGeneral.add(new IntSetting.Builder()
        .name("卡住超时")
        .description("飞行中连续多少 tick 位移几乎为零即判定卡住，触发【重新规划绕行】。")
        .defaultValue(40).min(10).max(400).sliderMin(10).sliderMax(400)
        .build()
    );
    private final Setting<Integer> scanRadiusMax = sgGeneral.add(new IntSetting.Builder()
        .name("核对半径")
        .description("扫描周围真实箱子、用于核对预测的最大半径（只做核对与日志，不改变目标集）。")
        .defaultValue(128).min(16).max(256).sliderMin(16).sliderMax(256)
        .build()
    );
    private final Setting<Boolean> renderRoute = sgGeneral.add(new BoolSetting.Builder()
        .name("显示路线")
        .description("画出路线与路径。淡蓝=串联顺序(只是先后，不含避障)；红=当前段的水平飞行线；橙=爬升；金=下坠+落箱参考线；青绿=预规划队列里已经算好的后续航段(还没开始飞)；洋红=玩家→当前拐点的就地直线(未避障，别当成规划线)；绿框=当前目标箱；深红框=已放弃；灰框=已完成。")
        .defaultValue(true)
        .build()
    );
    private final Setting<Double> routeWidth = sgGeneral.add(new DoubleSetting.Builder()
        .name("线宽")
        .description("路线带宽（格）。越大越粗。")
        .defaultValue(0.25).min(0.05).max(1.0).sliderMin(0.05).sliderMax(1.0)
        .build()
    );
    /**
     * ★2.6.110（用户 2026-10-22 原话："将搜索的过程可视化，搜索的线设置为白色"）：
     * 把 A\* **探索过的格子**用白色框画出来（只画最近探到的那一段，见 {@code SEARCH_DRAW_MAX}）。
     * 与「显示路线」互相独立：路线关掉也能单看搜索光。
     */
    private final Setting<Boolean> renderSearch = sgGeneral.add(new BoolSetting.Builder()
        .name("显示搜索过程")
        .description("把 A* 正在探索的格子画成白色框（每帧最多画 1200 个采样点），用来直观看它往哪铺、铺了多大。")
        .defaultValue(true)
        .build()
    );
    /**
     * ★2.6.135（用户 2026-10-24 原话："计算评估飞行时长 3 的烟花对于这个模块的影响
     * （目前一切测试均使用 1 时长烟花）"）：**烟花飞行时长**（1/2/3）。
     *
     * <p>MC 的推进时长 ≈ 时长 × 20 tick。补烟花的冷却按它推导（见
     * {@code AncientCityFly.fireworkCooldownMs()}），所以换成时长 3 时不必改代码，改这里即可。
     */
    private final Setting<Integer> fireworkFlightTime = sgGeneral.add(new IntSetting.Builder()
        .name("烟花飞行时长")
        .description("身上烟花的 Firework FlightTime（1/2/3）。补烟花冷却 = max(2000ms, 时长×20tick×0.75)："
            + "1/2 都是 2000ms，3 为 2250ms。换了烟花就改这里，别让冷却和实际推进时长脱节。")
        .defaultValue(1).min(1).max(3).sliderRange(1, 3)
        .onChanged(v -> {
            fireworkFlightDurationValue = Math.max(1, Math.min(3, v));
            fuyi.modid.testfly.AncientCityFly.setFireworkFlightDuration(v);
        })
        .build()
    );
    private final Setting<Keybind> startBind = sgGeneral.add(new KeybindSetting.Builder()
        .name("开始搜索")
        .description("开启模块后只搜索坐标并描绘路线（不飞行）；按下此快捷键才开始沿规划路线飞行。")
        .defaultValue(Keybind.none())
        .build()
    );
    private final Setting<Boolean> flyLog = sgGeneral.add(new BoolSetting.Builder()
        .name("飞行日志")
        .description("开启后每 10 tick 打印 [FlyLog]，便于对照鞘翅律相位排查抖动。默认关闭避免刷屏。")
        .defaultValue(false)
        .build()
    );
    private int flyLogTick = 0;
    /**
     * ★2.3.126 临时诊断开关（用户 2026-09-30 说"开"）：**强制打开** YTrace / FlyLog，
     * 用来抓"冻结期间人为什么还往下沉"那一 tick 的来源（`[YTrace] src=…` + `[悬浮] 锁定锚点`）。
     * 抓完这一局把本常量改回 false（或直接删），即恢复成由「飞行日志」设置控制。
     */
    private static final boolean FORCE_FLY_LOG = true;

    public ChestTest() {
        super(Addon.CATEGORY, "开箱测试",
            "古城闭环：种子定位最近古城→掷骰筛出附魔金苹果箱→最近邻串联路线→A* 鞘翅飞行（走廊净空 侧≥2/上2/下1，线格=头格、竖直=趴下正中间；终点=箱列正上方 y+7 且只允许从正上方进入）→原地驻留 1 秒→关鞘自然竖直掉落到箱顶→逐箱自动收取；上方遮挡/只能侧向接近的箱子直接跳过。");
    }

    // ================= 生命周期 =================

    @Override
    public void onActivate() {
        externalSession = false;
        // ★2.6.57 修正：只在整个模块重新启用时清掉"第一程记下的竖井内拐点"，
        //   同一座城的会话重开（重试失败箱子）不清 —— 清了出城就找不到它（2.6.57 实跑 19:16:55）。
        entryExitCorner = null;
        logTag = "[开箱测试]";   // ★2.2.8：以前这里是 `logTag = logTag + ""`（等于没做），被古城飞行用过之后前缀会一直是"古城飞行"
        phase = Phase.LOCATE;
        flying = false;
        locating = false;
        searchFuture = null;
        searchProgress.set(0);
        currentCity = null;
        seed = 0;
        cityChestCount = 0;
        predictedApples = Map.of();
        scannedChests.clear();
        auditedUnpredicted.clear();
        scanRadius = 1;
        route = new ArrayList<>();
        routeIdx = 0;
        chest = null;
        chestsDone = 0;
        lootItems = 0;
        lootApples = 0;
        lootItemsTotal = 0;   // ★2.6.98：整程战利品个数（结算按「个」报）
        planner = null;
        waypoints = null;
        wpIdx = 0;
        planTicks = 0;
        replans = 0;
        replanCooldown = 0;
        clearPrePlan();   // 预规划管线也清空（新一轮重新开始积累）
        deferredTargets.clear();
        retryPass = false;
        climbTicks = 0;
        takeoffGuideStartY = Double.NaN;
        takeoffGuideTicks = 0;
        plannerStartMustBeExact = false;
        plannerCorridor = null;
        plannerWaiver = FlightCorridor.NONE;
        hoverGoal = null;
        alignTicks = 0;
        alignAttempts = 0;
        holdTickCount = 0;
        dropTicks = 0;
        dropBrakeTicks = 0;    // ★2.3.41 ②："掉落前压水平速度"的计数按目标复位
        segEnterSet = false;   // 换目标：本段进入脚高基准作废，等 markSegmentStart 重新记录
        alignVerticalIdx = -1;
        unstickTicks = 0;
        segNoProgress = 0;
        segBestDist = Double.MAX_VALUE;
        noGlideTicks = 0;
        staleReplans = 0;
        planTotalTicks = 0;
        walkTicks = 0;
        walkRetried = false;
        walkPathSent = false;      // ★2.3.41 ③：走正的男中音寻路状态按目标复位
        walkPathResent = false;
        transfer = null;
        openTicks = openTimer = lootTicks = lootTimer = lootTaken = 0;
        openSent = false;
        breakProgress = 0;
        waitTicks = 0;
        airConfirmTicks = 0;
        stuckTicks = 0;
        // ★2.2.9（用户："你确认甲飞一点都没有了对吧？"）：**先点亮律路径再 disable()** ——
        //   否则 disable() 会执行甲飞那套收尾（stopGliding + 换走鞘翅 + 速度清零 + 补发 Full 包）；
        //   律路径下它只做 law.restore() + 松跳键，装备/滑翔交给本模块自己的收尾。
        engine.elytraControlLaw = true;
        engine.disable();
        engine.yTrace = FORCE_FLY_LOG || flyLog.get();   // ★2.3.126 诊断期强制开（见 FORCE_FLY_LOG）
        // ★2026-09-24：开箱测试**整体**改走「鞘翅控制」那套（用户要求："替代原来甲飞的系统"）。
        //   ① 飞行律：ElytraControlLaw（ElytraControl 的逐字复刻，onTravel 里接管）；
        //   ② 起飞/换装：ElytraTakeoff（fuyi ElytraFlight 那套被本服接受过的序列）；
        //   ③ 甲飞全部停用：engine.tick()（穿脱鞘翅循环 + tryStartFallFlying 假离地）、
        //      applyAimVelocity（手写注入）、onPacketSend 的 onGround 伪装、onElytraUpdate 的姿态伪装
        //      —— 引擎只剩两条线还在跑：onTravel 转发给鞘翅律、onPacketReceive 的纠偏遥测。
        //      ★2.2.9 补齐最后一处：disable() 的甲飞收尾（见上）—— 现在甲飞**一条代码路径都不执行**。
        //   engine.enable() 只用来点亮纠偏遥测（onPacketReceive 需要 active）。
        engageFlightStack();
        System.out.println(logTag + " 启动：定位最近古城并预测附魔金苹果箱（模式=" + mode.get() + "）；" + corridorState());
    }

    // ================= ★2.2.8：飞行栈「上岗/下岗」（自己开模块 与 古城飞行接管 共用同一份） =================
    // 用户要求（2026-09-25）："将这套机制整个同步到自动古城之中"。
    //
    // 漏洞实证（2.2.8 前）：上面这套「鞘翅律 + ElytraTakeoff」只在 onActivate 里点亮，
    //   而古城飞行走的是 startExternal() → 只调 resetRunState() —— **没置 elytraControlLaw、没 enable()**。
    //   于是古城飞行的城内段（A* 飞行/对位/驻留/掉落）整段**没有任何速度注入**：
    //   律被 elytraControlLaw=false 挡掉，甲飞被 active=false 挡掉，两边都闭嘴；
    //   同时 2.2.7 的近距策略（law.amountFloor / autoFirework / hoverFreeze）也全部落在死对象上。
    //   现在「上岗/下岗」各只有一处实现，两条入口都必须调，机制不可能再漏。

    /** 上飞行岗：点亮鞘翅律 + 纠偏遥测，起飞组件交回相位机显式 arm。 */
    private void engageFlightStack() {
        engine.elytraControlLaw = true;
        engine.law.tag = logTag + "[鞘翅律]";   // 谁在跑就写谁的前缀（开箱测试 / 古城飞行）
        engine.enable();
        takeoff.enabled = false;   // 起飞按相位显式 arm（beginTakeoff / doRise）
    }

    /** 下飞行岗：律闭嘴、甲飞不跑、起飞组件松手（收尾的脱鞘翅由调用方决定）。 */
    private void disengageFlightStack() {
        takeoff.disarm(mc.player);
        engine.dirFly = false;
        engine.hoverFreeze = false;
        engine.law.hoverAltitudeAssist = false;
        engine.law.hoverAltitudeTargetY = Double.NaN;
        // ★顺序讲究：先 disable() 再关 elytraControlLaw —— disable() 只有在 elytraControlLaw=false 时
        //   才跑甲飞那套收尾（脱鞘翅三步 clickSlot + 速度清零 + 补发 Full 包，正是被服务端纠正的链）。
        //   律路径下 disable() 只做 law.restore() + 松跳键，装备/滑翔留给调用方自己收。
        engine.disable();
        engine.elytraControlLaw = false;
    }


    @Override
    public void onDeactivate() {
        if (searchFuture != null) searchFuture.cancel(true);
        searchFuture = null;
        locating = false;
        closeScreenNow();
        // ★2.3.7（用户："为什么关闭功能了这些东西还是不关闭？！"）：用户手动关掉本模块时，走的是这条
        //   onDeactivate()（不是 stopExternal()）—— 旧写法**不清 externalSession**，于是驱动方
        //   （古城飞行）还以为会话在跑、继续 tick 一个已经下飞行岗的引擎 → "关了却还在跑/什么都不动"。
        //   这里把会话标记一并清掉，让驱动方下一 tick 就能察觉并收尾。
        externalSession = false;
        // ★2026-09-24：先把鞘翅律路径关掉再 disable()（dispatch 顺序无关的保险）——
        //   原来 elytraControlLaw 一直是 true，模块关了律还在跑（一直在放烟花/注入）。
        // ★2.2.8：整段收尾收进 disengageFlightStack()，与「古城飞行」的 startExternal/stopExternal 共用。
        disengageFlightStack();
        unsubscribeExternalRenderer();   // ★2.3.5：保险（正常由 stopExternal 撤）
        releaseKeys();
        clearPrePlan();
        if (mc.player != null) mc.player.stopGliding();
        unequipElytra();
        System.out.println(logTag + " 已停止；本轮结果：" + summary());
    }

    private String summary() {
        long collected = ledger.count(TargetLedger.State.COLLECTED);
        long empty = ledger.count(TargetLedger.State.EMPTY);
        long failed = ledger.count(TargetLedger.State.FAILED);
        long unreachable = ledger.count(TargetLedger.State.UNREACHABLE);
        long missing = ledger.count(TargetLedger.State.MISSING);
        // ★2.6.98：这里原来写「累计附魔金苹果 N 组」，N 却是搬动次数 —— 白名单里的附魔之瓶、
        //   烤马铃薯、金胡萝卜、紫水晶全被算成「附魔金苹果」，一格 1~3 个也被说成「1 组」。
        //   现在按**真实物品个数**报「累计战利品 N 个」；结构性进不去的箱子单独报「不可达」，不再混进"失败"。
        return "收取成功 " + collected + " 箱 / 空箱 " + empty + " / 失败 " + failed
            + " / 不可达 " + unreachable + " / 未处理 " + missing
            + "，累计战利品 " + lootItemsTotal + " 个";
    }

    // ================= 主循环 =================

    /** ★2.6.98：出错 → 右上角红字 + 日志（不再发聊天栏）。 */
    private void hudError(String msg) {
        HudStatus.error(msg);
        System.out.println(logTag + " 错误：" + msg);
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (externalSession) return;      // 外部（古城飞行）接管时由它按 tick 调 tickExternal()
        tickAll();
    }

    /**
     * ★2.3.53 ①（用户 2026-09-26 反馈："第一个，到达上方后不等待就直接切甲，导致水平速度不消，
     * 飞出去落到外面，跳过。"）：**胸槽（穿/脱鞘）变化探针** —— 只读、只打日志，不改任何行为。
     *
     * <p>为什么要有它：那句话里"切甲"发生在哪一 tick，当时的日志**一行都没有** ——
     * 穿/脱鞘是 {@code ElytraTakeoff} / {@code ElytraFlight} 做的，静默进行，只有起飞探针偶尔显示
     * `胸槽=…`。于是无法回答"是刹停之前还是之后换的甲"（这正是用户要定位的因果）。
     * 这里每 tick 比对胸槽物品，一变就打：换了什么、相位、tick、水平速度、vy、onGround、y、
     * 以及<b>距上一枚烟花多久</b>（和 ② 那条守卫同一口径，方便对照"是否被烟花推力带走"）。
     */
    private void probeChestSlot() {
        if (mc.player == null) return;
        armorProbeTicks++;
        Item now = mc.player.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).getItem();
        if (lastChestSlotItem == null) {          // 会话第一 tick 只记基线，不打日志
            lastChestSlotItem = now;
            return;
        }
        if (now == lastChestSlotItem) return;
        Vec3d v = mc.player.getVelocity();
        long sinceFw = FireworkUse.msSinceLastLaunch();
        System.out.println(String.format(
            logTag + "[胸槽] 换甲：%s → %s（相位=%s，t=%d，水平速度=%.3f，vy=%.3f，onGround=%b，y=%.1f，距上一枚烟花=%s）",
            net.minecraft.registry.Registries.ITEM.getId(lastChestSlotItem), net.minecraft.registry.Registries.ITEM.getId(now),
            phase, armorProbeTicks, Math.hypot(v.x, v.z), v.y, mc.player.isOnGround(), mc.player.getY(),
            sinceFw == Long.MAX_VALUE ? "本会话还没发过" : sinceFw + " ms"));
        lastChestSlotItem = now;
    }

    /**
     * 一 tick 的全部工作（自身事件与外部驱动共用同一份，保证两条路径行为完全一致）。
     */
    private int eatPauseTicks = 0;   // ★2.6.225 进食优先暂停计数
    private int eatNoUseTicks = 0;
    private static final int EAT_PAUSE_MAX_TICKS = 160;
    private static final int EAT_NO_USE_MAX_TICKS = 12;
    private void tickAll() {
        if (mc.player == null || mc.world == null) return;
        // ★2.6.225（用户："让自动吃完全优先"）：进食期间暂停一切动作，等自动吃吃完。
        //   与 2.6.223 不同：**只在站在地上时生效**，空中（起飞/滑翔）绝不冻结；
        //   冻结期间只松自己按的键，避免留下卡死的跳键。
        // ★2.6.234 根治：暂停条件改由「自动吃模块自己的状态」驱动 —— 原来挂在"玩家正在使用物品"上，
        //   那个标志一旦残留，门就永远成立、模块被冻死（落地后一直卡住）。模块状态有明确开关，吃完即失效。
        boolean autoEating = false;
        meteordevelopment.meteorclient.systems.modules.player.AutoEat autoEat = null;
        boolean actuallyUsing = false;
        try {
            autoEat = meteordevelopment.meteorclient.systems.modules.Modules.get()
                .get(meteordevelopment.meteorclient.systems.modules.player.AutoEat.class);
            autoEating = autoEat != null && autoEat.isActive() && autoEat.eating;
            actuallyUsing = SlotUtil.isEating(mc.player);
        } catch (Throwable ignored) { }
        if (mc.player.isOnGround() && phase != Phase.TAKEOFF && autoEating) {
            releaseKeys();
            eatPauseTicks++;
            eatNoUseTicks = actuallyUsing ? 0 : eatNoUseTicks + 1;
            boolean watchdog = eatPauseTicks >= EAT_PAUSE_MAX_TICKS
                || eatNoUseTicks >= EAT_NO_USE_MAX_TICKS;
            if (!watchdog) {
                if (eatPauseTicks % 40 == 0) {
                    System.out.println(logTag + " 进食优先：暂停挖掘/开箱/换手 "
                        + eatPauseTicks + " tick（模块 eating=" + autoEating
                        + "，实际使用物品=" + actuallyUsing + "）");
                }
                return;
            }
            System.out.println(logTag + " [进食看门狗] AutoEat 异常占用状态机 " + eatPauseTicks
                + " tick（连续未实际使用物品 " + eatNoUseTicks + " tick，实际使用=" + actuallyUsing
                + "）→ 关闭卡住的 AutoEat 并放行当前相位=" + phase
                + "，位置=" + fmt(mc.player.getBlockPos()));
            try {
                if (autoEat != null && autoEat.isActive()) autoEat.toggle();
            } catch (Throwable ignored) {
                System.out.println(logTag + " [进食看门狗] 关闭异常 AutoEat 失败，仍放行状态机");
            }
            autoEating = false;
            eatPauseTicks = 0;
            eatNoUseTicks = 0;
        } else {
            eatPauseTicks = 0;
            eatNoUseTicks = 0;
        }
        // ★重规划冷却每 tick 统一自减（原来只在 PLAN 阶段自减：飞行中的触发永远等不到冷却归零）
        if (replanCooldown > 0) replanCooldown--;
        if (setbackReactCd > 0) setbackReactCd--;
        checkSetbacks();   // ★纠偏遥测（2.0.247）：服务端一旦拉回，当前位置就不作数了
        probeChestSlot();  // ★2.3.53 ①：胸槽换甲探针（只读、只打日志）
        // ★2.3.57（用户 2026-09-26："那就1吧"）：**进近段探针** —— 每 5 tick 一行覆盖 FLY/ALIGN/HOLD/DROP/WALK。
        //   为什么扩到整段：2.3.55 只把探针挂在"悬停刹/驻留/切甲掉落"三处，**没走到 DROP 的箱子一行都不会打**，
        //   于是 18:48:29 / 18:48:31 那两箱"没切甲、一直在滑翔、被服务端连续大校正打死"的过程完全没数据。
        probeApproach();
        // ★2.6.35 12-A/12-C（用户裁定原话："12-B不改，其他改了。改完编译。"）：**打标记** ——
        //   必须在下面静止同步分支"提前 return"之前置位，本 tick 才吞得到速度包；
        //   HOLD/DROP/ALIGN 的标记在本方法尾部 hoverFreeze 刷新处声明式每 tick 再刷一次。
        engine.suppressVelocityCorrections = acSettleTicks > 0;
        engine.fullCorrectionLog = acSettleTicks > 0;
        // ★2.6.42 拆「静止同步位置锁」（原 2.6.40 刀2 在下一行置 settlePositionLock）：
        //   2.6.41 实跑证明锚点回钉与飞行/服务端校正每 tick 对撞（100~217 格横跳，全会话 524 次"拉回"、
        //   18 次大校正 18 次前置都是"连续 3 次校正→静止同步"）。按用户裁定（"全都改"）拆除 ——
        //   静止同步期只留律一套：dirFly=false → 律 autoHover 零速 + 无重力（服务端实测接受的悬停），
        //   不再第二套写坐标。
        // ★2.3.58 ③：**静止同步期** —— 停注入、原地悬停，不进相位机；到点后重新进近这一箱。
        if (acSettleTicks > 0) {
            acSettleTicks--;
            engine.dirFly = false;             // 停注入（律回悬停：注入 0 + 取消 travel）
            releaseKeys();
            zeroHorizontalVelocity();          // 每 tick 清零水平速度，别让它自己漂
            if (acSettleTicks % 5 == 0 || acSettleTicks == 0) {
                double hz = chest == null ? -1 : Math.hypot(chest.getX() + 0.5 - mc.player.getX(),
                    chest.getZ() + 0.5 - mc.player.getZ());
                System.out.println(String.format(
                    logTag + "[进近探针] 静止同步中（剩余 %d tick）：相位=%s，偏移=%.2f 格，y=%.2f，滑翔=%b，"
                        + "水平速度=%.3f，本段位置校正=%d 次",
                    acSettleTicks, phase, hz, mc.player.getY(), mc.player.isGliding(),
                    Math.hypot(mc.player.getVelocity().x, mc.player.getVelocity().z),
                    engine.setbackCount - holdProbeSetbackBase));
            }
            if (acSettleTicks == 0) {
                // ★2.6.40 刀2：位置锁结束，作废锚点（否则下一箱会钉到这一箱的坐标上）
                engine.clearHoverAnchor();
                // 重新进近这一箱：基线重取（这一段的位置/速度校正不再计入"重试后仍复现"的判定）
                bigSetbacks = 0;
                holdProbeSetbackBase = engine.setbackCount;
                holdProbeVelocityBase = engine.velocityCorrectionCount;
                // ★2.6.43 修问题6「被拽回处理」：静止同步结束 ≠ 必须整段重规划重进近。
                //   人还在**剩余路径带**内（≤4 格）就直接续飞当前路径：waypoints/wpIdx 都没动，
                //   下一 tick doFly 照常注入（engine.dirFly 由 injectSegmentVelocity 重新置回 true）；
                //   被拽出带（>4 格）或本就不在 FLY 才按原样 releaseDropState()+beginLeg()
                //   从当前位置重新规划。拽进墙里走不动的照旧由既有全链兜底
                //   （注入无效 6 tick / 贴墙磨 60 / 掉高 / 卡住 / 600 tick 超时）。
                double off = phase == Phase.FLY && waypoints != null && !waypoints.isEmpty()
                    ? distToRemainingPath(mc.player.getPos()) : Double.MAX_VALUE;
                if (off <= SETBACK_CONTINUE_MAX_OFF) {
                    segNoProgress = 0;
                    segBestDist = Double.MAX_VALUE;
                    noMoveTicks = 0;
                    System.out.println(logTag + " 静止同步结束 → 人离剩余路径 "
                        + String.format("%.2f", off) + " 格（≤" + SETBACK_CONTINUE_MAX_OFF
                        + " 格），校正 " + String.format("%.2f", engine.lastSetbackDist)
                        + " 格 → 已接受服务端位置，续飞当前路径");
                } else {
                    System.out.println(logTag + " 静止同步结束 → 校正超出连续性阈值（路径偏移 "
                        + String.format("%.2f", off) + " 格，最近校正 "
                        + String.format("%.2f", engine.lastSetbackDist)
                        + " 格）→ 重新进近这一箱（从服务端确认后的当前位置重规划）");
                    clearPrePlan();
                    releaseDropState();
                    plannerStartMustBeExact = true;
                    if (chest != null) beginLeg();
                }
            }
            return;
        }
        switch (phase) {
            case LOCATE -> doLocate();
            case PREVIEW -> {
                if (++auditTimer % 10 == 0) auditRealChests();   // 低频核对真实箱子（不影响目标集）
                doPlan(true);
            }
            case PLAN -> doPlan(false);
            case TAKEOFF -> doTakeoff();
            case FLY -> doFly();
            case ALIGN -> doAlign();
            case HOLD -> doHold();
            case DROP -> doDrop();
            case WALK -> doWalk();
            case OPEN -> doOpenChest();
            case LOOT -> doLoot();
            case BREAK -> doBreak();
            case PICKUP -> doPickup();
            case RISE -> doRise();
            case DONE -> { }
        }
        // PLAN【不进】enginePhase：规划期间没有任何飞行动作要做（滑翔律自己会悬停住人）。
        // ★③(2.0.246) 悬浮冻结：规划/预览/驻留期间让鞘翅律把请求向量当 0（滑翔态悬停 = 注入 0 +
        //   取消 travel，实测服务端接受、位置校正不涨）。声明式每 tick 刷新，任何相位切换都不用记得清。
        // ★2.3.115（用户 2026-09-30："不垂直下落而是扭曲滑翔指的是古城内的箱子，我是不是说了次数极多？"）：
        //   当时把 **ALIGN（对位）也塞进了悬浮冻结**，用来压"边滑翔边下沉"。
        // ★2.3.127（用户 2026-09-30 授权"改"，即上一轮给的方案（甲））：**把 ALIGN 从这里去掉，恢复原样**。
        //   为什么必须去掉：`applyHoverFreeze()` 写的是 `setX(0); setY(0); setZ(0)` —— **水平也被冻**，
        //   于是进对位时偏 0.59~0.66（> 放行窗口 0.50）时**模块自己一格都走不动**，只能等服务端校正碰运气
        //   ⇒ 现场（`latest.log` 20:00:27-37 vs 20:00:43-47）一只 0.66 冻死 200 tick 跳过、一只因服务端
        //   校正掉了 0.1 格才勉强进窗口；归档日志对照更清楚：ALIGN 未被冻的 2.3.58 那局 `空箱 14 / 失败 4`、
        //   2.3.113 那局 18 次自由下坠里 17 次落点偏移 0.12~0.42；冻住之后 2.3.122 `空箱 4 / 失败 12`、
        //   2.3.126 `空箱 0 / 失败 1`。**"以前能开十几个"就是被 2.3.115 掐掉的。**
        //   当初要治的"对位下沉"已由 2.3.125 的 A 单独治住（那局 200 tick 里 `y` 纹丝不动、`校正=0`）。
        // ★2.6.38：开箱/取物/破箱/吸取四段改为「悬停在箱子上方一格」进行（用户裁定：鞘翅任何时刻
        //   不离律）—— 这四段与 PLAN/PREVIEW/HOLD 同款律悬停（请求向量当 0 + 取消 travel，
        //   服务端已由 HOLD 段实证接受）。旧流程这四段是"落地站着"，律无需介入。
        engine.hoverFreeze = phase == Phase.PLAN || phase == Phase.PREVIEW || phase == Phase.HOLD
            || phase == Phase.OPEN || phase == Phase.LOOT || phase == Phase.BREAK || phase == Phase.PICKUP;
        boolean chestHoverPhase = phase == Phase.HOLD || phase == Phase.OPEN || phase == Phase.LOOT
            || phase == Phase.BREAK || phase == Phase.PICKUP;
        engine.law.hoverAltitudeAssist = chestHoverPhase && hoverGoal != null
            && mc.player != null && mc.player.isGliding();
        engine.law.hoverAltitudeTargetY = engine.law.hoverAltitudeAssist
            ? (Double.isFinite(chestHoverAnchorY) ? chestHoverAnchorY
                : hoverGoal.y() + 0.5 - ALIGN_REF_HEIGHT)
            : Double.NaN;
        // ★2.6.35 12-A/12-C：静止段标记声明式刷新 —— HOLD/DROP 吞自身速度包（通道级根除横速来源）；
        //   ALIGN 只开全量日志不吞包（对位还在动，速度校正要如实进门），用于对照取证。
        // ★2.6.38：新的静止段 = 悬停开箱四段（OPEN/LOOT/BREAK/PICKUP），与 HOLD 同等待遇。
        engine.suppressVelocityCorrections = phase == Phase.HOLD || phase == Phase.DROP
            || phase == Phase.OPEN || phase == Phase.LOOT || phase == Phase.BREAK || phase == Phase.PICKUP;
        engine.fullCorrectionLog = engine.suppressVelocityCorrections || phase == Phase.ALIGN;
        applyApproachPolicy();   // ★近距离刹车 / 停发烟花（声明式，每 tick 刷新）
        boolean enginePhase = phase == Phase.TAKEOFF || phase == Phase.FLY
            || phase == Phase.ALIGN || phase == Phase.HOLD || phase == Phase.RISE;
        if (enginePhase) {
            engine.yTrace = FORCE_FLY_LOG || flyLog.get();   // ★2.3.126 诊断期强制开（见 FORCE_FLY_LOG）
            double prevY = mc.player.getY();
            // ★2026-09-24：这里原来调 engine.tick()（甲飞：穿脱鞘翅 + 假离地 + START + 烟花助推）。
            //   甲飞整体停用后不再调用；本 tick 的飞行由鞘翅律在 travel 里完成，
            //   起飞由 doTakeoff/doRise 里的 ElytraTakeoff 完成。
            if (FORCE_FLY_LOG || flyLog.get()) logFlight(prevY);   // ★2.3.126 诊断期强制开
        }
        // ★预规划管线：主规划器没在跑时，每 tick 推进一点"下一箱"的路径（含飞行/开箱/取物全程）
        if (phase != Phase.PLAN && phase != Phase.PREVIEW && phase != Phase.DONE) stepPrePlan();
        doTrash();
        // ★2.3.20（用户："长时间不规划路径"）：**每 10 秒一行心跳**，把"在规划中/在飞/在开箱"讲清楚，
        //   免得看起来像卡住不说话（规划一次最长可以烧 PLAN_TOTAL_TIMEOUT=400 tick=20 秒）。
        if (externalSession) {
            sessionTicks++;
            if (sessionTicks % 200 == 0) {
                int explored = plannerResult == null ? 0 : plannerResult.expanded();
                System.out.println(logTag + " 城内会话进行中：" + (sessionTicks / 20) + " 秒，相位=" + phase
                    + "，当前目标 " + (chest == null ? "-" : fmt(chest))
                    + "，已完成 " + chestsDone + "/" + (route == null ? 0 : route.size())
                    + "，已探约 " + explored + " 格");
            }
        }
    }

    /**
     * ★纠偏遥测消费（2.0.247）。服务端一下发位置校正，"我们以为的坐标"就不作数了：
     * <ul>
     *   <li>飞行/对位/驻留/起飞中 → 立刻按新位置重规划（走 {@link #REPLAN_COOLDOWN} 限流，
     *       不再抱着过时航点硬飞）；</li>
     *   <li>规划中 → 不用在这里动手，{@code doPlan} 的"每 tick 起点过时检查"会接手；</li>
     *   <li>同一目标累计多次<b>大范围</b>校正（|Δ| &gt; {@link #BIG_SETBACK_DIST} 格）→ 结构性跳过：
     *       本服 AC 不认当前甲飞姿态，同一个箱子再试还是同样结果。</li>
     * </ul>
     */
    private void checkSetbacks() {
        if (engine.setbackCount == seenSetbacks) return;
        int fresh = engine.setbackCount - seenSetbacks;
        seenSetbacks = engine.setbackCount;
        // ★2.3.58 ③：**静止同步期间不理会校正** —— 这一段是我们主动停注入、等两边对齐，
        //   校正还会继续来（数据实证 18:59 那几箱每 tick 一次、0.97~2.26 格），
        //   拿它继续累计 bigSetbacks 就会在"静止"中途把这一箱判死，等于白静止。
        if (acSettleTicks > 0) return;
        // ★2026-09-24：只有「鞘翅律真的在注入」（= 正在滑翔）时的校正才算"注入被服务端纠正"。
        //   证据（latest.log 20:22:48~20:23:18，2.2.0）：被判"AC 不接受当前甲飞注入"的那些校正，
        //   绝大多数发生在**没有注入**的 tick（滑翔=false —— 鞘翅律第一道判据就 return 了，
        //   客户端被钉住不动、服务端按非滑翔自由落体往下拉）。那是"冻结策略"的问题，
        //   错记成"注入被拒"会把 19 个箱子全结构性跳过（0 箱就是这么来的）。
        //   非滑翔态的校正：只消费计数（seenSetbacks 已推进），不动规划、不累计跳过。
        if (mc.player == null || !mc.player.isGliding()) return;
        boolean big = engine.lastSetbackDist > BIG_SETBACK_DIST;
        // ★2.6.35 1（用户裁定原话："12-B不改，其他改了。改完编译。"）：**判死计数只记非重力方向的拉** ——
        //   纯竖直向下（Δx≈0、Δz≈0、Δy<0）的校正就是服务端按重力把人往下按（静止/下坠段的常态，
        //   数据：`速度校正 v=(0,-0.169,0)`、位置校正 `Δ=(0,-1.70,0)`），拿它累计 bigSetbacks 会在
        //   "人只是被往下按"时把箱子判死（旧逻辑 3 次大校正即跳过）；沿飞行方向/水平/向上的拉
        //   照旧计"大范围"并累计判死（那才是姿态不被服务端认同）。
        // ★2.6.40 刀1：旧判据是**硬阈值** `|Δx|<=0.01 && |Δz|<=0.01` —— 只要横向分量超过 1 厘米就算"非重力"，
        //   而 2.6.39 实跑里的 `Δ=(0.18,-1.67,0.00)`（1.67 格往下压 + 0.18 格微横移）被当成"姿态不认同"
        //   计了一次判死，可它的主导分量明明是竖直向下。改成**方向主导比**：
        //   横向位移必须 ≤ max(0.25, 0.15×|Δy|) 才算"这发主要是往下的"。
        //     · Δ=(0.18,-1.67,0.00)：0.18 ≤ max(0.25,0.2505) → 重力向，不计（旧逻辑会计）
        //     · Δ=(0.00,-1.79,0.01)、(0.00,-1.93,0.01)：0.01 ≤ 0.25 → 重力向，不计（与旧逻辑一致）
        //     · Δ=(-1.18,-0.07,-0.03)、(-1.03,-0.70,-0.02)、(1.13,-0.05,-0.06)：横向 1.03~1.18 ≫ 0.25
        //       → 真·横拉，照旧计判死（这才是姿态不被服务端认同）
        double setbackHorizPull = Math.hypot(engine.lastSetbackDx, engine.lastSetbackDz);
        boolean gravityPull = big && engine.lastSetbackDy < 0
            && setbackHorizPull <= Math.max(0.25, 0.15 * Math.abs(engine.lastSetbackDy));
        if (big && !gravityPull) bigSetbacks++;
        // ★2.0.248：日志只在大校正 / 每 40 次打点 —— 实测一轮跑有 236 次校正（233 次是 <1 格的小校正），
        //   每次都打日志会把行数打爆，也掩盖真正重要的大校正。
        if (big || engine.setbackCount % 40 == 0) {
            System.out.println(String.format(
                logTag + "[纠偏] 服务端位置校正 ×%d（最近 Δ=(%.2f,%.2f,%.2f) |Δ|=%.2f%s）相位=%s 目标=%s",
                fresh, engine.lastSetbackDx, engine.lastSetbackDy, engine.lastSetbackDz, engine.lastSetbackDist,
                big ? (gravityPull ? " 大范围·竖直向下(重力向,不计判死)" : " 大范围") : "", phase, chest == null ? "-" : fmt(chest)));
        }
        // ★2.0.248 小校正（|Δ| ≤ 1 格：保活/微调/悬停期的竖直锯齿）只记账、**绝不动规划**。
        //   旧写法每次校正都 beginLeg() → 实测进入"规划→起飞→立刻纠偏→重规划"死循环，
        //   而且重规划起点每次都是同一个格子（人根本没动）。
        // ★2.6.195（保留）：中等幅度、方向交替的校正 → 立即静止同步（反作弊矫正处理，不动降落逻辑）
        double hdx = engine.lastSetbackDx, hdz = engine.lastSetbackDz;
        double hm = Math.hypot(hdx, hdz);
        if (hm >= 0.5) {
            double prevM = Math.hypot(lastMediumDx, lastMediumDz);
            double dot = (prevM > 1e-6) ? (hdx * lastMediumDx + hdz * lastMediumDz) / (hm * prevM) : 0.0;
            mediumAlternations = (dot < -0.3 && mc.player.age - lastMediumAge <= 10) ? mediumAlternations + 1 : 1;
            lastMediumDx = hdx; lastMediumDz = hdz; lastMediumAge = mc.player.age;
            if (mediumAlternations >= 3) {
                mediumAlternations = 0;
                System.out.println(logTag + " 校正来回拉 → 立即停注入静止同步 " + AC_SETTLE_TICKS + " tick");
                bigSetbacks = 0; setbackReactCd = 0; acSettleTicks = AC_SETTLE_TICKS; engine.dirFly = false;
                return;
            }
        } else { mediumAlternations = 0; }        if (!big) return;
        if (bigSetbacks >= MAX_BIG_SETBACKS) {
            // ★2.3.51（用户："AC打回问题就按照你说的来"）：**先脱困重试一次，第二次才放弃**。
            //   旧行为：撞到 MAX_BIG_SETBACKS 次大校正就 skipTarget —— 这一箱直接判死。
            //   实测那些大校正多发生在"人比规划低 1~1.5 格 → 顶在方块上 → 被服务端按回去"，
            //   属于**位置**问题（抬起来 / 换一条进近就能过），不是"这箱子无解"。
            //   所以第一次先清零额度并按相位做一次恢复动作（FLY → 竖直抬升脱困；ALIGN/HOLD → 脱离相位重进近），
            //   同一目标再撞到 MAX_BIG_SETBACKS 次才真跳过。标志 acUnstickTried 换目标时清零。
            // ★2.3.58 ③（用户 2026-09-26："那就2+3吧"）：**把"抬升 3 格换路"换成"停注入静止同步"**。
            //   依据（2026-09-26 18:59 那 4 箱的探针数据，本次才拿到）：校正每次 0.97~2.26 格（≈一格位移），
            //   方向有沿飞行的也有反的，**垂直方向甚至 ±1.72/±1.70 交替**（`#142/#143 Δ=(0,+1.72,0)`、
            //   `#145 Δ=(0,-1.70,0)`）—— 连我们的竖直爬升都被服务端按它自己的算改掉 ⇒
            //   症结是"**这一段运动服务端不认同、两边每 tick 互相拉扯**"，**换位置/换路治不了**
            //   （旧做法抬升 3 格，抬升本身也被顶回来）。所以改成：**先停注入、静止 AC_SETTLE_TICKS tick，
            //   让服务端与客户端重新同步**，然后重新进近这一箱一次；仍复现才跳过。
            if (!acUnstickTried) {
                acUnstickTried = true;
                System.out.println(logTag + " 连续大范围位置校正 " + bigSetbacks + " 次（最近 "
                    + String.format("%.1f", engine.lastSetbackDist) + " 格，相位=" + phase
                    + "）→ ★2.3.58 不立刻跳过、也不抬升换路（实测抬升也被 ±1.7 顶回来）："
                    + "改为**停注入静止 " + AC_SETTLE_TICKS + " tick 让两边重新同步**，然后重新进近一次");
                bigSetbacks = 0;
                setbackReactCd = 0;      // 允许立刻反应，不再等 SETBACK_REACT_COOLDOWN 限流
                acSettleTicks = AC_SETTLE_TICKS;
                engine.dirFly = false;   // 立刻停注入（律回悬停：注入 0 + 取消 travel）
                return;
            }
            // ★2.3.22（用户："那为什么其他时候正常就这一段掉了？"）：这句原来写"本服 AC 不接受当前鞘翅律注入"
            //   —— 那是**我的推断**，印在日志里像结论。实际同一份日志里，大范围校正只出现在那一段，
            //   且是"水平速度先由 1.15 掉到 0（撞墙）→ 紧接着才有 Δy 向下的校正"，
            //   更像"人比规划低 1~1.5 格 → 顶在方块上 → 服务端把人按回地面"。
            //   改成**只陈述事实**（校正次数/距离 + 当前 y 与悬停格 y），不再替服务端下结论。
            // ★2.6.117（用户 2026-10-22："判断卡住就按原路飞行，同时在飞行之前就从那个拐点处规划新的路径"）：
            //   静止同步也没救回来 → **按原路退回已经经过的最后一个拐点**、在那里重规划，
            //   而且新路径禁用刚才那段（不再直接判死这一箱）。
            if (tryRetreat("服务端连续大范围位置校正 " + bigSetbacks + " 次")) {
                bigSetbacks = 0;
                return;
            }
            skipTarget("服务端连续大范围位置校正 " + bigSetbacks + " 次（最近 "
                + String.format("%.1f", engine.lastSetbackDist) + " 格；当前 y="
                + String.format("%.1f", mc.player.getY())
                + (chest == null ? "" : "，悬停格 y=" + (chest.getY() + OPEN_HOVER_CELL)) + "）（★静止同步重试一次后仍复现）");
            return;
        }
        if (setbackReactCd > 0) return;   // ★硬限流：两次"因纠偏重规划"至少隔 SETBACK_REACT_COOLDOWN tick
        // ★2.6.43 修问题6「被拽回处理」（2.6.42 实跑：19:14:11–13、19:27:36–38 —— 每中一发
        //   1~2 格的大校正就 releaseDropState()+beginLeg() 整段重规划、重新起飞，两秒里
        //   「走廊…规划完成，竖直起飞」连打几遍 = 反复重进近，这就是用户说的"停不住"）：
        //   服务端拽一下 ≠ 路作废。人在**剩余路径带**附近（走廊侧向 ±2 → 容差 4 格）就只记一笔、
        //   续飞当前路径；真被拽出带（>4 格）或不在 FLY 才按原样整段重规划。
        //   拽进墙里走不动的照旧由既有全链兜底：注入无效 6 tick / 贴墙磨 60 / 掉高 / 卡住 / 600 tick 超时。
        switch (phase) {
            case FLY -> {
                setbackReactCd = SETBACK_REACT_COOLDOWN;
                double off = mc.player == null || waypoints == null || waypoints.isEmpty()
                    ? Double.MAX_VALUE : distToRemainingPath(mc.player.getPos());
                if (off <= SETBACK_CONTINUE_MAX_OFF) {
                    segNoProgress = 0;
                    segBestDist = Double.MAX_VALUE;
                    noMoveTicks = 0;
                    System.out.println(logTag + " 被服务端拽回 "
                        + String.format("%.2f", engine.lastSetbackDist) + " 格，人离剩余路径仅 "
                        + String.format("%.2f", off) + " 格（≤" + SETBACK_CONTINUE_MAX_OFF
                        + " 格）→ 服务端位置已成为新基准，续飞当前路径");
                } else {
                    System.out.println(logTag + " 被服务端拽回 "
                        + String.format("%.2f", engine.lastSetbackDist) + " 格，人离剩余路径 "
                        + String.format("%.2f", off) + " 格（>" + SETBACK_CONTINUE_MAX_OFF
                        + " 格，已离开有效路径）→ 从权威位置重新规划");
                    clearPrePlan();
                    releaseDropState();
                    plannerStartMustBeExact = true;
                    beginLeg();   // 位置变了 → 允许复用/现算一条从当前格出发的路
                }
            }
            case ALIGN, HOLD -> {
                setbackReactCd = SETBACK_REACT_COOLDOWN;
                clearPrePlan();
                releaseDropState();
                plannerStartMustBeExact = true;
                beginLeg();   // 位置变了 → 允许复用/现算一条从当前格出发的路
            }
            default -> { }
        }
    }

    private void logFlight(double prevY) {
        double newY = mc.player.getY();
        double dy = newY - prevY;
        if (Math.abs(dy) > 1e-3) {
            String src = engine.wroteYThisTick ? engine.yTraceSrc : "vanilla(physics)";
            System.out.println("[YTrace] phase=" + phase + " src=" + src + " dy=" + String.format("%.4f", dy));
        }
        if (++flyLogTick % 10 == 0) {
            Vec3d v = mc.player.getVelocity();
            System.out.println(String.format(
                "[FlyLog][%s] dir(yaw=%.1f pitch=%.1f spd=%.2f) vel(x=%.2f y=%.2f z=%.2f) glide=%b wp=%d/%s",
                phase, engine.dirYaw, engine.dirPitch, engine.dirSpeed, v.x, v.y, v.z, mc.player.isGliding(),
                wpIdx, waypoints == null ? "-" : waypoints.size()));
        }
    }

    /** 额外快捷键「开始搜索」：先预览，按下此键才起飞。 */
    @EventHandler
    private void onKey(KeyEvent event) {
        if (event.action != KeyAction.Press || !startBind.get().isPressed() || mc.currentScreen != null) return;
        if (flying) return;
        if (chest == null) {
            System.out.println(logTag + " 已按下「开始搜索」，但当前还没有目标箱（等定位/规划完成）");
            return;
        }
        flying = true;
        // 预览期算好的路径若仍贴着当前位置就直接用，否则重算（玩家可能已经走开）。
        if (planner != null && plannerResult != null && plannerResult.status() == GridPathPlanner.Status.FOUND
            && plannerStart != null && plannerStart.distance(startCell()) <= 6) {
            beginTakeoff("复用预览路径");
            fillPreQueue();    // 管线：复用路径也要把队列补齐（当前 + 后面一程）
        } else {
            phase = Phase.PLAN;
            System.out.println(logTag + " 已按下「开始搜索」→ 重新规划后起飞");
        }
    }

    // ================= 环节一：定位与搜索 =================

    private void doLocate() {
        if (locating) {
            AncientCitySearch.Result done = pollSearch();
            if (done == null) return;
            onSearchDone(done);
            return;
        }
        long s = resolveSeed();
        if (s == 0) {
            hudError("未设置世界种子：请用 /fuyi seed <种子> 或在模块里填「种子」后再开启。");
            System.out.println(logTag + " 未设置世界种子 → 停止（不做无种子的猜测式搜索）");
            this.toggle();
            return;
        }
        seed = s;
        try {
            AncientCityChestFinder.Inputs inputs = AncientCityChestFinder.Inputs.capture(mc);
            searchFuture = AncientCitySearch.submit(seed, mc.player.getBlockPos(), radius.get(),
                CubiomesLocator.placementFor(mc), inputs, searchProgress);
            locating = true;
            System.out.println(logTag + " 开始定位：种子 " + seed + "，半径 " + radius.get()
                + "，逐个候选校验群系与结构生成…");
        } catch (Throwable t) {
            hudError("无法读取世界生成数据，定位中止：" + t.getMessage());
            System.out.println(logTag + " 定位初始化失败: " + t);
            this.toggle();
        }
    }

    private AncientCitySearch.Result pollSearch() {
        if (searchFuture == null) { locating = false; return null; }
        if (!searchFuture.isDone()) {
            int p = searchProgress.get();
            if (p > 0 && p % 8 == 0) System.out.println(logTag + " 已校验 " + p + " 个候选…");
            return null;
        }
        try {
            return searchFuture.get();
        } catch (Exception e) {
            System.out.println(logTag + " 定位失败: " + e.getCause());
            hudError("古城定位/箱子预测失败，已停止：" + (e.getCause() == null ? e : e.getCause().getMessage()));
            this.toggle();
            return null;
        } finally {
            locating = false;
            searchFuture = null;
        }
    }

    private void onSearchDone(AncientCitySearch.Result result) {
        if (!isActive()) return;
        if (result.city() == null) {
            System.out.println(logTag + " 半径 " + radius.get() + " 内没有真正生成的古城（已校验 "
                + result.checkedCandidates() + " 个候选）");
            hudError("半径内没有古城：可调大「搜索半径」，或先用「古城飞行」到古城附近。");
            this.toggle();
            return;
        }
        currentCity = result.city();
        List<BlockPos> allChests = result.allChestPositions();
        cityChestCount = allChests.size();
        predictedApples = result.appleChests();
        double dist = Math.sqrt(mc.player.squaredDistanceTo(currentCity.getX() + 0.5, mc.player.getY(), currentCity.getZ() + 0.5));
        System.out.println(logTag + " 定位到古城 " + currentCity.getX() + "," + currentCity.getZ()
            + "（距离 " + String.format("%.0f", dist) + "），全城箱 " + cityChestCount
            + " 个，苹果箱 " + predictedApples.size() + " 个");
        predictedApples.forEach((pos, n) -> System.out.println(logTag + " ★附魔金苹果 x" + n + " @ "
            + pos.getX() + "," + pos.getY() + "," + pos.getZ()));

        List<BlockPos> targets;
        if (!onlyAppleChests.get()) {
            targets = new ArrayList<>(allChests);
            System.out.println(logTag + " 「只找附魔金苹果」已关闭 → 目标 = 全城 " + targets.size() + " 个战利品箱");
        } else if (!predictedApples.isEmpty()) {
            targets = new ArrayList<>(predictedApples.keySet());
        } else if (fallbackAllWhenNoApple.get()) {
            targets = new ArrayList<>(allChests);
            System.out.println(logTag + " 本城无苹果箱 → 按设置退回全城 " + targets.size() + " 个箱子");
        } else {
            targets = new ArrayList<>();
        }
        if (targets.isEmpty()) {
            warning("该古城判定出 0 个附魔金苹果箱（全城战利品箱 %d 个）——没有可收取的目标，模块停止。", cityChestCount);
            System.out.println(logTag + " 无苹果箱 → 停止（如仍想全取，请关闭「只找附魔金苹果」并重开）");
            this.toggle();
            return;
        }
        ledger.reset(targets);
        route = planRoute(targets);
        routeIdx = 0;
        System.out.println(logTag + " 串联路线已生成（" + route.size() + " 箱）：");
        for (int i = 0; i < route.size(); i++) {
            BlockPos p = route.get(i);
            System.out.println("    " + (i + 1) + ". " + p.getX() + "," + p.getY() + "," + p.getZ());
        }
        if (dist > 512) {
            warning("古城离你 %.0f 格，超出城内作业范围：请先用「古城飞行」入城，再开本模块。", dist);
        }
        selectNextTarget();
        if (chest == null) return;
        phase = Phase.PREVIEW;
    }

    /** ★2.6.153：入城落地段的自由落体要用 ElytraFlight 那套落地水（ElytraFlight 不是 Module，
     *  这里单独持有一个实例，只用它的 {@code descentMlgTick}，不 tick 它的其它状态）。 */
    private static final fuyi.modid.ElytraFlight ENTRY_MLG = new fuyi.modid.ElytraFlight();

    /** ★2.6.158：飞行瞄准/到点的参考高度（脚以上多少格）。
     *  用户 2026-10-25："直接让玩家按照头（头还是胸不清楚）对齐就好了" ——
     *  原来用 +0.5（腰），身体实际占脚格/胸格/头格三格，脚踩格底时头就顶出规划线；
     *  改成 **+1.0（胸口）** 后：脚落在 `线-1`（正好是走廊的"下1"）、头落在 `线+1`（在"上2"里），
     *  与 A* 的「侧向±2 / 上2 / 下1」判据正好对齐。 */
    private static final double ALIGN_REF_HEIGHT = 1.0;
    /** ★2.6.158：出城交接前的"转垂直姿态"拍数（pitch ±90 + 水平速度清零，站稳再交给竖井上升）。 */
    private static final int EXIT_POSE_TICKS = 3;
    private int exitPoseTicks = 0;

    /** ★2.6.148：串联顺序的墙钟预算（只给分支限界用；Held-Karp 是确定性的，跑完就完）。 */
    private static final long ROUTE_ORDER_BUDGET_MS = 60;

    /**
     * 串联顺序（开链、不回到起点）。
     *
     * <p>★2.6.148（用户 2026-10-25："单城数箱子 小于15用Held-Karp，16到30用分支限界"）：
     * 按箱数选算法 —— ≤15 Held-Karp 精确 DP、16~30 分支限界（{@link #ROUTE_ORDER_BUDGET_MS} 墙钟闸门，
     * 超时就用已找到的最好解，起步值本来就是启发式，绝不会比原来差）、&gt;30 仍是最近邻 + 2-opt。
     *
     * <p>★2.6.149（用户 2026-10-25："将竖井作为固定终点，如果规划足够优，那么可以直接规划过去不需要接力"）：
     * 竖井列（{@link #exitShaftColumn}，交接时由「古城飞行」给出）作为**固定终点**参与排序 ——
     * 目标函数里最后多一条"最后一个箱子 → 竖井"（只算水平距离，竖直那段落差对谁都一样）。
     * 这样末几箱自然压在竖井附近，出城就能直飞，不必再拿箱子当接力点。
     */
    private List<BlockPos> planRoute(List<BlockPos> targets) {
        Vec3d origin = mc.player.getPos();
        BlockPos terminal = exitShaftColumn;
        java.util.function.ToDoubleFunction<BlockPos> toEnd = null;
        if (terminal != null) {
            final int tx = terminal.getX(), tz = terminal.getZ();
            toEnd = p -> Math.hypot(p.getX() - tx, p.getZ() - tz);
        }
        long t0 = System.nanoTime();
        List<BlockPos> out = VisitOrder.planExact(targets,
            Comparator.comparingInt((BlockPos p) -> p.getY()).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ),
            p -> origin.distanceTo(new Vec3d(p.getX() + 0.5, p.getY() + 1.0, p.getZ() + 0.5)),
            (a, b) -> Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ()) + 1.35 * Math.abs(a.getY() - b.getY()),
            toEnd, ROUTE_ORDER_BUDGET_MS);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        int n = out.size();
        String algo = n <= VisitOrder.HELD_KARP_MAX ? "Held-Karp（精确）"
            : n <= VisitOrder.BRANCH_BOUND_MAX ? "分支限界（" + ROUTE_ORDER_BUDGET_MS + "ms 闸门）"
            : "最近邻+2-opt（>30 箱）";
        double lastToShaft = Double.NaN;
        if (terminal != null && !out.isEmpty()) {
            BlockPos last = out.get(out.size() - 1);
            lastToShaft = Math.hypot(last.getX() - terminal.getX(), last.getZ() - terminal.getZ());
        }
        System.out.println(logTag + " 串联顺序：" + algo + "，" + n + " 箱，用时 " + ms + " ms"
            + (terminal == null ? "（竖井列未知 → 自由终点）"
                : String.format("（竖井 %d,%d 作固定终点，末箱距竖井 %.1f 格）",
                    terminal.getX(), terminal.getZ(), lastToShaft)));
        return out;
    }

    // ================= 外部接管（2.0.241：给「古城飞行」当城内执行器） =================
    // 为什么这么做：古城飞行负责"选城 → 分批东移 → 入城"，而城内每箱那套（A* + 走廊 + 预规划队列 +
    // 对位/驻留/掉落/走正/开箱/破箱/取物/脱困）已经在开箱测试里跑熟了 —— 与其复制一遍，
    // 不如让古城飞行直接**驱动同一个相位机**：本模块不必被打开，由外部每 tick 调 tickExternal()。
    /** true = 由外部模块按 tick 驱动（此时自己不订阅 tick 事件，日志前缀也换成外部模块名）。 */
    private boolean externalSession = false;
    /**
     * ★2.3.5：外部接管时本模块是「未启用」状态 —— <b>Meteor 不会给未启用模块派发事件</b>，
     * 于是 `@EventHandler onRender3D` 根本不会被调用 → 画面上「显示路线」的规划线全没了
     * （用户："规划线去哪里了？"）。这里用和「古城飞行」关模块后那个探针**同一招**：
     * 开外部会话时往事件总线订阅一个替身对象，由它把渲染事件转给本模块的 {@link #onRender3D}。
     */
    private Object externalRenderProbe = null;
    /** 日志前缀（外部模式下由古城飞行设置，便于用户区分谁在说话）。 */
    private String logTag = "[开箱测试]";
    /**
     * ★2.3.11（用户："离开古城你居然蠢到用走？……我从来都说的是像前面开箱一样直接飞过去的吧？"）：
     * 本次外部会话是不是**「出城飞行段」** —— 目标不是箱子、而是出城列上的落脚格；
     * 走的是**与开箱完全相同的那条飞行链**（竖直起飞 → 沿走廊 FLY → ALIGN 对位 → HOLD 驻留 →
     * 关鞘自然掉落），只是**落地即收工**：不贴地走正、不开箱、不取物。
     */
    private boolean exitFlight = false;
    /**
     * ★2.6.111（用户 2026-10-22 原话："原先判断开始要进入制动的时候，现在将那个入口改完直接使用
     * 古城内那样的鞘翅平飞，直接平飞到竖井列的顶端方块上落地。"）：
     * 本次外部会话是**入城落地段** —— 从城外的空中直接走城里开箱/出城那同一条
     * A* + 航段走廊 + 鞘翅律，平飞到竖井列顶端方块正上方，到点关鞘落约 1 格。
     * <b>不俯冲、不放落地水。</b>
     */
    private boolean entryLanding = false;
    /** 入城落地段是否由本模块开着（{@link #stopExternal()} 打日志用）。 */
    private boolean entryLandingSession = false;
    /**
     * ★2.6.112：入城落地段已经接管、但竖井列还没算出来 —— 此时**原地悬停等**
     * （用户原话："如果没有计算出，就停在空中直到计算出来，然后平飞过去"）。
     * 竖井列一算出来，由 {@link #setEntryLandingTarget(BlockPos)} 设目标，转 PLAN 平飞。
     */
    private boolean entryWaiting = false;
    /** ★2.6.120：入城落地已到竖井上方，正在悬停对准（不立刻关鞘）。 */
    private boolean entryLandingHovering = false;
    /** ★2.6.120：入城落地悬停对准已用 tick。 */
    private int entryHoldTicks = 0;
    /** ★2.6.120：当前这一程是不是"撞上限后先飞到线段交点"的接力段。 */
    private boolean shaftPartialLeg = false;
    /** ★2.6.120：已经成功接过几次线段交点（防无限接力）。 */
    private int shaftFallbackHops = 0;
    /** ★2.6.120：当前接力段的目标交点（日志/到达判定用）。 */
    private BlockPos shaftFallbackPoint = null;
    /** 上一段外部会话是不是出城飞行段（只为 {@link #stopExternal()} 打印时区分用）。 */
    private boolean exitFlightSession = false;
    /** ★2.3.13：出城飞行段的**目标格**（结束点那一列里挑出来的可飞格）——是"目标"，不是箱子。 */
    private GridPathPlanner.Cell exitGoal = null;
    /**
     * ★2.6.57（用户 2026-10-13："玩家下挖的时候，到达竖井底部，开始向上起飞的时候，记录第一个水平拐点，
     * 之后完成了开箱之后，就飞行寻路到那个拐点。那个拐点（注意是绝对精确的中心）下落必然在竖井内部。"）：
     * 本次城内会话**第一程**（从竖井底向上起飞那一程）路径上的**第一个水平拐点**。
     *
     * <p>为什么记它：2.6.56 实跑 17:57:20–17:57:22 出城规划两轮都撞节点上限（20000→40000 格），
     * 17:57:22 打出「出城飞行段完成：停在 -514810.9,-48.0,-138975.7」而竖井列在 -514863,-138944
     * —— 差 60.8 格，人根本没起飞；而那一局 17:57:22→17:57:48 那 26 秒是男中音把人拖回竖井的
     * （★2.6.55 已按用户要求删掉那条路，所以现在这条路走不通）。
     *
     * <p>这一格的价值：**它是规划器自己算出来的、位于竖井正中的拐点** —— 竖直上升段的最后一格，
     * 精确中心，人在那里下落必然落进竖井内部；而且它已经过了走廊/体积判据，不需要再去猜哪一格进得去。
     */
    private BlockPos entryExitCorner = null;

    /** ★2.6.61：给「古城飞行」用 —— 城内会话第一程记下的那个竖井内拐点（还没记到就是 null）。 */
    public BlockPos entryExitCorner() { return entryExitCorner; }

    /**
     * ★2.6.105（用户 2026-10-21 口径）：**本次古城的入城竖井列（只取 X/Z）**，由「古城飞行」在交接时写入。
     *
     * <p>用途：{@link #shaftExitCells} 要靠它判断"路径里哪一格还在井列内、下一步横向离开"。
     * 之前 ChestTest 完全不知道井列在哪，于是 2.6.57 只能靠"第一程的第一个水平拐点"，遇到
     * 空中进入那种 0 步第一程就记不到（2.6.104 两城都被 2.6.60 作废）。
     */
    private BlockPos exitShaftColumn = null;

    /** ★2.6.105：交接时告诉本模块"入城竖井列"，供 {@link #shaftExitCells} 认井列。 */
    public void setExitShaftColumn(BlockPos column) { this.exitShaftColumn = column; }

    /**
     * ★2.6.107（用户 2026-10-21 原话："改成门户吧"）：**井列与城体的所有接口格（门户）**。
     *
     * <p>2.6.105 只记"第一个"井内拐点，可一座城的竖井可能在**不同高度**与城体相通
     * （挖穿时经过洞穴/房间/走廊），从哪个口下去代价差很多。这里把每次规划路径里
     * "还在井列内、下一步横向离开"的格**全部**记下来（去重、上限 {@value #EXIT_PORTAL_MAX} 个），
     * 出城时由「古城飞行」挑**离玩家最近的那个**当终点（见 {@code AncientCityFly.doExitFind}）。
     *
     * <p>换城（{@link #clearEntryExitCorner()}）时整表清空，本城重新记。
     */
    private final java.util.List<BlockPos> exitPortals = new java.util.ArrayList<>();

    /** ★2.6.107：一座城最多记多少个门户（防列表膨胀）。 */
    private static final int EXIT_PORTAL_MAX = 16;

    /** ★2.6.107：给「古城飞行」用 —— 本城记下的全部门户格（可能多个；换城即清空）。 */
    public java.util.List<BlockPos> exitPortals() { return exitPortals; }

    /** ★2.6.63：出城飞行段已抵近拐点，正在**用同一条竖直下降注入**往竖井底下落（落地才收工）。 */
    private boolean exitDescending = false;
    /**
     * ★2.6.130（用户 2026-10-24 原话："最后一段飞行也列入规划，平飞向上飞进有井壁的段然后无缝转交上升"）：
     * 出城最终目标 = 井壁段入口格，不是井底空腔。到点**不下降、不落地、不关鞘翅**，保持滑翔直接交给
     * 「古城飞行」的竖井上升段；{@link #exitDescending} 这一段完全跳过。
     *
     * <p>只在最后一段（不是箱子接力点）生效；中间接力仍按原逻辑飞到箱子悬停位再规划下一段。
     */
    private boolean exitAirHandover = false;
    /** ★2.6.63：这段竖直下降跑了多少 tick（只用来打日志/兜底）。 */
    private int exitDropTicks = 0;
    /** ★2.6.63：兜底 —— 最多 12 秒；到点就收工，绝不无限下降。 */
    private static final int EXIT_DROP_MAX_TICKS = 240;
    /**
     * ★2.6.106（用户 2026-10-21 原话："飞回竖井没有精确和归位矫正的步骤，你看飞到箱子上如果歪出去了，
     * 会飞行修正回去对准"）：**出城下降前先"停稳"** —— 照箱子那三步 ALIGN(0.2) → HOLD(速度收 0) → DROP。
     *
     * <p>实测（2.6.105 那局）：到拐点就直接切竖直下降，`PURE_VERTICAL` 的水平分量数学上恒为 0
     * （pitch=±90 ⇒ cos=0），**下降途中一点水平修正都没有**；带着残速往下扎，落地已偏出半格
     * （`停在 -458468.5,-48.1,-122473.7`，列心 -458473.5 → 0.2，再滑就进邻列）。
     * 现在：水平偏移 ≤ {@link #EXIT_COLUMN_ALIGN}（0.2）**且水平速度 ≤ {@link #EXIT_HOLD_MAX_HV}** 才放行下降；
     * 稳不住最多等 {@link #EXIT_HOLD_MAX_TICKS}（2 秒）就照旧下降 —— 绝不卡死在这。
     */
    private static final double EXIT_HOLD_MAX_HV = 0.05;
    /** ★2.6.106：出城下降前"停稳"最多等多少 tick（2 秒）。 */
    private static final int EXIT_HOLD_MAX_TICKS = 40;
    /** ★2.6.106：停稳计时（到拐点后开始数）。 */
    private int exitHoldTicks = 0;
    /**
     * ★2.6.63（用户 2026-10-13 原话："我说的到拐点，向下飞！古城飞行怎么竖直下降就怎么下降，
     * 降落到地面然后走，你不要曲解我的意思。"）：
     * 出城拐点之后，把末拐点**换成脚底下方的目标格**，然后照常落到 {@code injectSegmentVelocity} ——
     * 与进城最后一段下降**同一个 PURE_VERTICAL 注入**（pitch=90、速度地板 0.45、approachSpeed 收速），
     * **不关鞘翅自由落体、不另造下飞手法**（本模块铁律，见文件头 2.3.0 那条）。
     *
     * <p>目标格放在拐点下方 12 格：人踩到竖井底/井里那块实地就 onGround 收工，永远不会进
     * {@code holdingAtChest} 那个"到点就停"分支（1 格内会把速度压到 0.08 并把俯仰翻成朝上）。
     */
    private void beginExitVerticalDescent(ClientPlayerEntity p) {
        exitDescending = true;
        exitDropTicks = 0;
        // ★2.6.90（16:41:48–16:42:00 实跑逐帧：末拐点原先是固定"脚下 12 格"，而井底在 13 格下面 →
        //   人停在井底上方半格、被"到点就停"的悬停规则顶住，永远踩不到地；随后"贴墙磨"把它重规划回拐点、
        //   再卡住收飞，人又掉回井里 —— 用户看到的"在空中上下飞"就是这三段连起来的）。
        //   现在目标 = 这一列**真正的井底再往下 2 格**：
        //   ① 目标永远在人脚下，俯仰角不会再翻成朝上（悬停/爬升）；
        //   ② 人一定落到实地（onGround 收工），不会停在井底上方。
        int floorY = chest.getY() - EXIT_DROP_TARGET_DEPTH;      // 找不到井底时退回原行为
        if (mc.world != null) {
            for (int y = chest.getY() - 1; y >= chest.getY() - 64; y--) {
                BlockPos q = new BlockPos(chest.getX(), y, chest.getZ());
                if (!mc.world.isChunkLoaded(q.getX() >> 4, q.getZ() >> 4)) continue;
                if (!mc.world.getBlockState(q).getCollisionShape(mc.world, q).isEmpty()) {
                    floorY = y - 2;                              // 井底方块再往下 2 格
                    break;
                }
            }
        }
        BlockPos down = new BlockPos(chest.getX(), floorY, chest.getZ());
        waypoints.set(wpIdx, new Vec3d(down.getX() + 0.5, down.getY() + 0.5, down.getZ() + 0.5));
        System.out.println(logTag + " 已抵近出城拐点 " + fmt(chest) + " → **往下飞**"
            + "（末拐点 = 这一列真正的井底再往下 2 格 " + fmt(down)
            + "，走与进城最后一段**同一条**竖直下降注入；落到实地才收工，不撒手不管）");
    }

    /** ★2.6.63：出城拐点下方已经踩到实地 → 收飞交回「古城飞行」（它先对齐列心，对齐了才抬头起飞）。 */
    private void finishExitDescent(ClientPlayerEntity p, String why) {
        System.out.println(String.format(logTag + " 竖直下降落地（%s）：脚 y=%.2f，下落 %d tick，落在 %s"
            + " → 收飞交回「古城飞行」（先对齐列心，对齐了才抬头起飞）",
            why, p.getY(), exitDropTicks, fmt(p.getBlockPos())));
        exitDescending = false;
        exitDropTicks = 0;
        double dy = (chest == null) ? 0.0 : (p.getY() - chest.getY());
        finishExitFlight(0, dy);
    }

    private static final int EXIT_DROP_TARGET_DEPTH = 12;

    /**
     * ★2.6.60（用户 2026-10-13："每次进入新城市，都记录新的竖井的不就行了？你这样作废了，
     * 那这个新的城市不还是没有办法起飞吗？"）：**进新城就把上一座城记下的拐点扔掉**，
     * 让本城的第一程重新记自己那一格。
     *
     * <p>2.6.58 实跑 19:28:39 第一座城记 -516270,-41,-140506，19:32:27 换到第二座城
     * （竖井列 -515679,-143049），19:34:41 出城却拿上一座城那一格当终点（日志自己写「距人 2723.9 格」）。
     * 之前只在 {@code onActivate} 清 —— 换城时模块一直没关过，清零没触发。
     */
    public void clearEntryExitCorner() {
        entryExitCorner = null;
        exitPortals.clear();   // ★2.6.107：换城 → 门户整表清空，本城重新记
    }

    /**
     * ★2.6.105/2.6.107（用户口径）：路径里**所有**"还在竖井列内、下一步就横向离开"的格 = 门户。
     *
     * <p>这一格是"竖直上升段的最后一格"：从它以前都在井列里（1 格宽的井），从它以后才横着飞出去；
     * 人回到这一格往下掉，必然落进井里。一条路径可能多次进出井列（不同高度），全部返回。
     */
    private java.util.List<GridPathPlanner.Cell> shaftExitCells(List<GridPathPlanner.Cell> path) {
        java.util.List<GridPathPlanner.Cell> out = new java.util.ArrayList<>();
        if (path == null || path.isEmpty() || exitShaftColumn == null) return out;
        for (int i = 0; i + 1 < path.size(); i++) {
            GridPathPlanner.Cell a = path.get(i);
            GridPathPlanner.Cell b = path.get(i + 1);
            if (a.x() != exitShaftColumn.getX() || a.z() != exitShaftColumn.getZ()) continue;
            if (b.x() != a.x() || b.z() != a.z()) out.add(a);   // 还在井列内，下一步横向离开 → 门户
        }
        return out;
    }
    /** ★2.3.20：本次外部会话已跑了多少 tick（每 200 tick 打一行"城内会话进行中"心跳）。 */
    private int sessionTicks = 0;

    public boolean isExternalSession() { return externalSession; }

    /** 外部会话是否已经做完（所有目标处理完 / 没有目标）。 */
    public boolean externalFinished() {
        if (entryWaiting) return false;   // ★2.6.112：悬停等竖井选址不算"做完"
        return externalSession && (chest == null || phase == Phase.DONE);
    }

    /**
     * ★2026-10-27：出城飞行严重偏离竖井列时，由「古城飞行」调用强制回正 ——
     * 清掉箱子接力链（不再绕箱子）、把目标直接钉回竖井列出口，并立刻重新规划
     * （从人当前位置沿 A* 走廊飞回竖井列）。用于「被服务端拽回后飞偏进井壁卡死」的脱困。
     */
    public void forceReplanToShaft() {
        if (exitShaftGoalCell == null) return;
        exitChain = null;                 // 不再走箱子接力，直接回竖井
        exitChainIdx = 0;
        exitGoal = exitShaftGoalCell;     // ★把目标钉回竖井列出口
        exitDirectApproach = false;
        replans = 0;                     // 重置重规划额度，避免被 MAX_REPLANS 卡死
        replanCooldown = 0;
        replanOrFail("回正：偏离竖井列轴线，直接重规划回竖井");
    }

    /** ★2.6.112：入城落地段是否正在悬停等竖井列选址。 */
    public boolean isEntryWaiting() {
        return entryLandingSession && entryWaiting;
    }

    /**
     * ★2.3.91（用户 2026-09-28："全部修改"）：本次外部会话里**判死/失败**的箱数。
     *
     * <p>为什么要它：{@link #externalFinished()} 的判据是"台账里没有 PENDING"，而被
     * {@code skipTarget()} 判死的箱子直接进 FAILED、同样离开 PENDING ⇒
     * **"剩下的箱子全判死"也会被判成"处理完毕"**，宿主（古城飞行）于是把这座城
     * {@code markDoneCity} 钉成已探索、永不回城。宿主拿这个计数决定"要不要钉死"。
     */
    public long externalFailedCount() {
        return ledger.count(TargetLedger.State.FAILED);
    }

    /**
     * ★2.6.98：本次外部会话里**结构性不可达**的箱数（上方永久遮挡 / 没有竖直进入通道 / 搜索到节点上限仍无路）。
     * 这些箱子重跑也进不去，宿主只把它们报给用户，**不再拿它们去"再尝试一次"**。
     */
    public long externalUnreachableCount() {
        return ledger.count(TargetLedger.State.UNREACHABLE);
    }

    /** ★2.6.98：HUD 用（只读）—— 城内会话当前环节的中文名。 */
    public String externalPhaseLabel() {
        if (entryWaiting) return "等竖井选址";
        return switch (phase) {
            case LOCATE -> "定位";
            case PREVIEW -> "预览";
            case PLAN -> "规划路线";
            case TAKEOFF -> "起飞";
            case FLY -> "滑翔前往";
            case ALIGN -> "对准箱子";
            case HOLD -> "悬停";
            case DROP -> "下坠";
            case WALK -> "走向箱子";
            case OPEN -> "开箱";
            case LOOT -> "取战利品";
            case BREAK -> "破箱";
            case PICKUP -> "捡掉落物";
            case RISE -> "升回";
            case DONE -> "完成";
        };
    }

    /** ★2.6.98：HUD 用（只读）—— 当前目标序号（1 基）。 */
    public int externalTargetNumber() {
        int total = externalTargetTotal();
        return total <= 0 ? 0 : Math.min(chestsDone + 1, total);
    }

    /** ★2.6.98：HUD 用（只读）—— 本会话目标总数。 */
    public int externalTargetTotal() {
        return ledger.outcomes().size();
    }

    /**
     * ★2.3.111（用户 2026-09-30："什么叫还有 10 个标记未探索，下次回来再探索？这次不成功下次会成功吗？
     * 有没有前往的箱子你不再尝试一次而是说下次再来什么逻辑？"）：
     * 把本会话「判死（FAILED）」的箱子坐标交还宿主，让宿主**立刻在本城重试一轮**
     * （宿主用 {@link #startExternal} 再开一次会话；台账会重新建）。
     */
    public java.util.List<net.minecraft.util.math.BlockPos> externalFailedTargets() {
        java.util.List<net.minecraft.util.math.BlockPos> out = new java.util.ArrayList<>();
        ledger.outcomes().forEach((pos, oc) -> {
            if (pos != null && oc != null && oc.state() == TargetLedger.State.FAILED) {
                out.add(pos);
            }
        });
        return out;
    }

    /**
     * ★2.6.129（用户 2026-10-23 实跑铁证）：出城三段接力选点专用 —— 开箱阶段
     * {@code FAILED} 和 {@code UNREACHABLE} 的箱子都不许再当路标。
     *
     * <p>2.6.127 只排除了 {@code FAILED}，漏了 {@code UNREACHABLE}。日志里同一个箱子
     * {@code -403501,-44,-159265} 先在开箱阶段被判定「正上方通道在 y=-41 断开 → 不可达」，
     * 出城分三段时又被 {@code nearestChestTo} 选中，接力目标直接指向被方块占住的
     * {@code chest.y+3}，白烧规划预算。这里把两种失败状态合并，交给出城接力统一排除。
     *
     * <p>注意：{@link #externalFailedTargets()} 仍然只返回 {@code FAILED} —— 宿主用它做
     * 「本城再试一轮」的清单，不能把结构性不可达的箱子重新塞回去重试。
     */
    public java.util.Set<net.minecraft.util.math.BlockPos> externalUnusableTargets() {
        java.util.Set<net.minecraft.util.math.BlockPos> out = new java.util.HashSet<>();
        ledger.outcomes().forEach((pos, oc) -> {
            if (pos != null && oc != null
                    && (oc.state() == TargetLedger.State.FAILED
                        || oc.state() == TargetLedger.State.UNREACHABLE)) {
                out.add(pos);
            }
        });
        return out;
    }

    /**
     * ★2.6.129：出城接力候选箱必须满足与开箱完全相同的「上方通道」规则。
     *
     * <p>不能只看台账：有些箱子在开箱阶段因为预算/起点问题没走到，台账里没有失败记录，
     * 但它的 y+1..y+3 可能已经被方块占住。直接复用 {@link #hoverCell(BlockPos)}，
     * 保证「上方有遮挡直接放弃」这条规则在开箱和出城接力两条路径上是同一份代码。
     *
     * @return true = 上方通道可用，可以作为出城接力的路标
     */
    public boolean isChestUsableForExitRelay(net.minecraft.util.math.BlockPos c) {
        return c != null && hoverCell(c) != null;
    }

    /**
     * 启动一次"城内开箱会话"：目标清单由外部给定，<b>清洗规则与执行全部由本模块负责</b>，
     * 之后由外部每 tick 调 {@link #tickExternal()}。
     *
     * <p>★2.2.10（用户要求："在古城内完完全全使用开箱测试的代码，其他的任何代码都不要有。"）：
     * 外部传进来的清单也走**本模块自己的城内规则**——禁开箱高度（冰窖/高塔箱 y∈{@code -36,-37,-38}）
     * 在这里剔除，古城飞行那边不再保留同一条规则的第二份实现。
     * 上方遮挡、走廊净空、可达性等一律由本模块的规划/筛选负责。
     *
     * @param targets   候选箱（外部只负责"是哪座城的哪些箱子"，顺序与清洗都在这里做）
     * @param breakMode true = 斧子破箱；false = 开箱搜刮
     * @param onlyApple true = 只把附魔金苹果当目标（影响取物规则与掷骰筛选）
     */
    public void startExternal(List<BlockPos> targets, boolean breakMode, boolean onlyApple) {
        startExternal(targets, breakMode, onlyApple, null);
    }

    /**
     * ★2.3.1（用户要求）：<b>空中进入</b>。当「古城飞行」检测到玩家与入口箱（第一个箱子）之间
     * **竖直无方块阻挡**时，不再往下挖竖井，而是把入口箱交给本模块，由本模块用
     * 「鞘翅控制的下降」把玩家送下去 —— 与后续箱子走**完全相同**的一条链：
     * {@code 起飞(ElytraTakeoff) → ALIGN 对位并下降到 chest.y+}{@value #AIR_ENTRY_DROP_HEIGHT}
     * {@code → HOLD 驻留 → DROP 关鞘竖直自由落体}（"当与入口箱之间只差三格高的时候，变为和后面一样的竖直落体"）。
     * 免掉 A* 规划（城内窄房间里规划本来也出不来路）。
     *
     * @param targets       候选箱（外部只负责"是哪座城的哪些箱子"，顺序与清洗都在这里做）
     * @param breakMode     true = 斧子破箱；false = 开箱搜刮
     * @param onlyApple     true = 只把附魔金苹果当目标（影响取物规则与掷骰筛选）
     * @param airEntryChest 空中进入的入口箱；{@code null} = 常规（从地面/竖井底规划一条路过去）
     */
    public void startExternal(List<BlockPos> targets, boolean breakMode, boolean onlyApple, BlockPos airEntryChest) {
        logTag = "[古城飞行]";
        externalSession = true;
        sessionTicks = 0;                 // ★2.3.20 心跳计时
        entryLanding = false;             // ★2.6.111：开箱会话一定不是入城落地段
        entryLandingSession = false;
        entryWaiting = false;
        exitFlight = false;
        exitFlightSession = false;
        // ★2.6.57 修正：清零**不能**放在这里 —— 同一座城的开箱会话会被重开（★2.3.111：
        //   失败的箱子交还宿主再开一轮），清在这里就把第一程记下的拐点抹掉了。
        //   2.6.57 实跑 19:15:37 记下 -514815,-42,-139308，19:16:55 出城时却说"没记到"，就是这个。
        //   现在只在 onActivate（整个模块重新启用）时清。
        onlyAppleChests.set(onlyApple);
        mode.set(breakMode ? ChestMode.BREAK : ChestMode.SEARCH);
        resetRunState();
        // ★2.2.8（用户要求"将这套机制整个同步到自动古城之中"）：外部接管也必须**上飞行岗** ——
        //   原来这里只 resetRunState()，没点亮鞘翅律，古城飞行的城内段等于没有任何速度注入
        //   （律被 elytraControlLaw=false 挡掉、甲飞被 active=false 挡掉，飞行/对位/驻留/掉落全是死的）。
        engageFlightStack();
        // ★2.3.5：外部接管期间本模块没被"启用"，Meteor 不给未启用模块派发事件 →
        //   把渲染接上，否则「显示路线」的规划线在画面上会整个消失。
        subscribeExternalRenderer();
        // ★2.2.10：城内规则在这里一次性清洗（禁开箱高度）—— 这就是"城内只有这一份代码"的意思。
        List<BlockPos> list = new ArrayList<>();
        int forbidden = 0;
        for (BlockPos c : targets) {
            if (AncientCityChestFinder.FORBIDDEN_CHEST_Y.contains(c.getY())) { forbidden++; continue; }
            list.add(c);
        }
        if (forbidden > 0) {
            System.out.println(logTag + " 城内目标清洗：剔除 " + forbidden + " 个禁开箱高度的箱子（y∈"
                + AncientCityChestFinder.FORBIDDEN_CHEST_Y + "，冰窖/高塔箱）");
        }
        // ★2.3.1：空中进入的入口箱必须还在清洗后的清单里（不在就当没有 → 走常规规划）
        this.airEntryChest = (airEntryChest != null && list.contains(airEntryChest)) ? airEntryChest : null;
        this.hoverHeightOverride = this.airEntryChest != null ? AIR_ENTRY_DROP_HEIGHT : -1;
        ledger.reset(list);
        route = planRoute(list);
        routeIdx = 0;
        flying = true;
        System.out.println(logTag + " 城内开箱会话开始：目标 " + list.size() + " 箱，模式="
            + (breakMode ? "破箱" : "搜箱") + "，只找附魔金苹果=" + onlyApple
            + (this.airEntryChest != null ? "；空中进入入口箱 " + fmt(this.airEntryChest) : ""));
        if (this.airEntryChest != null && beginAirEntry()) return;
        this.airEntryChest = null;
        this.hoverHeightOverride = -1;
        selectNextTarget();
        if (chest == null) return;
        beginLeg();
    }

    /**
     * ★2.3.13（用户："离开古城的鞘翅飞行完全没有规划，完全是直着飞过去的，即使有遮挡。"）：
     * <b>出城飞行段 = 规划飞行</b>：结束点只当**目标格**，走的是与开箱**完全同一条**规划+飞行链
     * （{@code A* + 航段走廊} → 竖直起飞 → 沿路径飞 → 到点收工），**不是** 2.3.12 那种"朝目标直着飞"。
     *
     * <p>与开箱唯一的区别（都因为"目标不是箱子"）：
     * <ol>
     *   <li>目标格不做箱子那套校验（{@code hoverCell()} 的"正上方竖直通道 + 悬停层水平四邻"）——
     *       结束点常在实心岩石里，那套规则必然把它判死（2.3.11 实测：`悬停格 … 周边太窄 → 跳过`）；</li>
     *   <li>终点入边不套 {@code VerticalEntryOnly}（"只允许从正上方竖直掉进箱子"是**箱子**的规则）；</li>
     *   <li>到末拐点**不进 ALIGN/HOLD/DROP**（不对位、不驻留、不开箱），直接收飞交给「古城飞行」去挖。</li>
     * </ol>
     * <b>走廊净空规则一个字没改</b>（侧向±2/上方 corridorUp/下1、豁免、竖直边界全部照旧；corridorUp 本身于 2.3.51 由 4 缩到 2）。
     *
     * @param goalCell 结束点那一列里挑出来的**可飞格**（由「古城飞行」按"尽量远离城中心 + 附近无幽匿感测体/尖啸体 + 人在这一列能待"挑好）
     */
    public void startExternalExitFlight(BlockPos goalCell) {
        startExternalExitFlight(goalCell, false);
    }

    /**
     * ★2.6.130：{@code airHandover=true} 时，最后一段目标就是**井壁段入口**；
     * 到点保持滑翔、空中收飞，直接交给「古城飞行」的竖井上升，不再竖直下降/落地/重新起飞。
     */
    public void startExternalExitFlight(BlockPos goalCell, boolean airHandover) {
        logTag = "[古城飞行]";
        externalSession = true;
        sessionTicks = 0;                 // ★2.3.20 心跳计时
        exitFlight = true;
        exitFlightSession = true;
        entryLanding = false;             // ★2.6.111：出城段一定不是入城落地段
        entryLandingSession = false;
        entryWaiting = false;
        airEntryPending = false;
        this.airEntryChest = null;
        resetRunState();
        exitAirHandover = airHandover;
        engageFlightStack();
        subscribeExternalRenderer();
        chest = goalCell;      // 只当"目标格"用：不校验、不对位、不驻留、不降落、不开箱
        exitShaftGoalCell = new GridPathPlanner.Cell(goalCell.getX(), goalCell.getY(), goalCell.getZ());
        // ★2.6.121（用户 2026-10-23 原话："把玩家到竖井这条线段平均分成三段，每段端点取最近的箱子当目标，
        //   导航到那个箱子的开箱位置，最后一段从那里直接规划到竖井"）：有接力链就先飞第一个箱子。
        exitChainIdx = 0;
        exitDirectApproach = false;
        exitPlanStartMs = System.currentTimeMillis();
        // ★2.6.160（12:32:40 实跑：人已经在竖井里 y=-29，出城却把目标设成**下方 17 格的接力箱**
        //   y=-46.5，于是它在 1 格宽的井里往下飞、每拍在"站立(pitch 0)"和"俯冲(pitch ±90)"之间切，
        //   位置校正 98 次、撞墙 8 次）：**人已经在井列里就绝不接力、绝不下探**，直接规划到井口上升。
        boolean alreadyInShaft = false;
        if (exitShaftGoalCell != null && mc.player != null) {
            double dShaft = Math.hypot(mc.player.getX() - (exitShaftGoalCell.x() + 0.5),
                mc.player.getZ() - (exitShaftGoalCell.z() + 0.5));
            alreadyInShaft = dShaft <= 3.0;
            if (alreadyInShaft && isExitChainIntermediate()) {
                System.out.println(String.format(logTag
                    + " 出城：人已经在竖井列里（离井心 %.1f 格）→ **不走接力、不下探**，直接规划到井口上升",
                    dShaft));
            }
        }
        if (isExitChainIntermediate() && !exitDirectPreferred && !alreadyInShaft) {
            exitGoal = chainCell(exitChainIdx);
            System.out.println(logTag + " 出城分段接力：第 1 段目标 = " + fmtCell(exitGoal)
                + "（箱子接力点；共 " + exitChain.size() + " 个箱子 + 竖井）");
        } else {
            exitGoal = exitShaftGoalCell;
            // ★2.6.130：井壁段入口这一段必须**真正规划**（用户："最后一段飞行也列入规划"），
            // 不能再走 ≤20 格的"直线飞过去"；否则又变成没有规划的直冲。
            exitDirectApproach = !exitAirHandover && exitNearShaftColumn();
        }
        flying = true;
        System.out.println(logTag + " 出城飞行段开始：规划飞往 " + fmt(goalCell)
            + (exitAirHandover
                ? "（**最后一段规划到井壁段入口**；到点保持滑翔、空中交接给竖井上升，不下降/不落地/不重新起飞）"
                : "（与开箱同一条 A* + 航段走廊 + 鞘翅控制；有遮挡就绕，到点即收工，不降落/不开箱）"));
        phase = Phase.PLAN;
    }

    // ================= ★2.6.121：出城"三段接力"（箱子当中间点） =================
    /**
     * ★2.6.121（用户 2026-10-23 原话）：把「玩家 → 竖井」这条线段平均分成三段，每段的端点取
     * **最近的箱子**当目标，先导航到那个箱子的开箱位置；到了再规划下一个三分之一点最近的箱子；
     * 最后从最后一个箱子直接规划到竖井。
     *
     * <p>交给本模块的只有"箱子列表"（{@link #setExitChain}）；箱子的开箱位置 = 箱子上方
     * {@link #OPEN_HOVER_CELL} 格（与开箱同一条悬停线），所以这些点都是**上一轮开箱时真的飞到过**的位置，
     * 反向飞回去比一口气找 50 万节点可靠得多。
     */
    private java.util.List<BlockPos> exitChain = null;
    private int exitChainIdx = 0;
    /** 出城最终目标（竖井列那一格）。 */
    private GridPathPlanner.Cell exitShaftGoalCell = null;
    /**
     * ★2.6.122（用户 2026-10-23 实跑 18:47:39 铁证）：三段接力把人送到离井 **8 格**，
     * 最后一段"规划到井里那一格"却又烧了 10 万→40 万（10 秒）——因为那格本身还是进不去。
     * 所以最后一段**不再搜**：离井列 ≤ {@link #EXIT_DIRECT_APPROACH_DIST} 格时直接直线飞过去，
     * 到列心就交给"停稳 → 竖直下降"。
     */
    private boolean exitDirectApproach = false;
    private static final double EXIT_DIRECT_APPROACH_DIST = 20.0;
    /**
     * ★2.6.155（20:34:27 实跑：33 格直连规划烧了 45 万格 / 20 秒，尖啸→坚守者只有 6.5 秒）：
     * **先试直连，超过这个墙钟时间就换接力链**（接力链由「古城飞行」照算，不再因为"≤96 格"被丢掉）。
     */
    private static final long EXIT_DIRECT_SWITCH_MS = 4000L;
    private boolean exitDirectPreferred = false;
    private long exitPlanStartMs = 0L;

    /** ★2.6.155：由「古城飞行」在交接时设置 —— true = 先试直连规划（接力链当兜底）。 */
    public void setExitDirectPreferred(boolean v) {
        this.exitDirectPreferred = v;
        this.exitPlanStartMs = System.currentTimeMillis();
    }

    /** ★2.6.122：现在离竖井列够近了吗（够近就不规划、直线飞）。 */
    private boolean exitNearShaftColumn() {
        if (exitShaftGoalCell == null || mc.player == null) return false;
        double d = Math.hypot(mc.player.getX() - (exitShaftGoalCell.x() + 0.5),
                              mc.player.getZ() - (exitShaftGoalCell.z() + 0.5));
        return d <= EXIT_DIRECT_APPROACH_DIST;
    }

    /** ★2.6.121：交接时传入"箱子接力点"（按 1/3、2/3 的顺序）。传 null/空 = 不用接力，直接飞竖井。 */
    public void setExitChain(java.util.List<BlockPos> chain) {
        this.exitChain = (chain == null || chain.isEmpty()) ? null : new java.util.ArrayList<>(chain);
        this.exitChainIdx = 0;
    }

    /** ★2.6.121：当前是否还在"往某个箱子接力点飞"（false = 已经在飞竖井最后一段）。 */
    private boolean isExitChainIntermediate() {
        return exitChain != null && exitChainIdx < exitChain.size();
    }

    /** ★2.6.121：接力链第 idx 个点的规划目标（箱子 → 箱子上方悬停格；竖井 → 竖井格本身）。 */
    private GridPathPlanner.Cell chainCell(int idx) {
        BlockPos b = exitChain.get(idx);
        return new GridPathPlanner.Cell(b.getX(), b.getY() + OPEN_HOVER_CELL, b.getZ());
    }

    /** ★2.6.121：到达一个箱子接力点 → 规划下一段（最后一个箱子之后就是竖井）。 */
    private void advanceExitChain() {
        exitChainIdx++;
        if (isExitChainIntermediate()) {
            exitGoal = chainCell(exitChainIdx);
            System.out.println(logTag + " 出城分段接力：已到箱子接力点" + exitChainIdx + "/" + exitChain.size()
                + " → 下一段目标 = " + fmtCell(exitGoal) + "（箱子悬停位）");
        } else {
            exitGoal = exitShaftGoalCell;
            // ★2.6.122：接力把我们已经送到井边（≤20 格）→ 最后一段不搜了，直接直线飞过去。
            // ★2.6.130：空中交接段例外 —— 井壁段入口必须真正规划，不能直线冲。
            exitDirectApproach = !exitAirHandover && exitNearShaftColumn();
            System.out.println(logTag + " 出城分段接力：箱子接力全部走完 → 最后一段"
                + (exitAirHandover ? "规划到井壁段入口 " : "直接规划到竖井 ")
                + (exitGoal == null ? "-" : fmtCell(exitGoal))
                + (exitDirectApproach ? "（已在井边 → 不规划，直线飞过去）"
                    : exitAirHandover ? "（真规划；到点空中交接）" : ""));
        }
        releaseDropState();
        phase = Phase.PLAN;
    }

    /**
     * ★2.6.111（用户 2026-10-22 原话："原先判断开始要进入制动的时候，现在将那个入口改完直接使用
     * 古城内那样的鞘翅平飞，直接平飞到竖井列的顶端方块上落地。"）：<b>入城落地段</b>。
     *
     * <p>与出城飞行段走**同一条**「A* + 航段走廊 + 鞘翅律（古城内那套平飞）」，区别只在目标和收尾：
     * 目标 = 竖井列顶端方块正上方 {@value #ENTRY_LAND_TARGET_ABOVE} 格；到点不俯冲、不放落地水，
     * 关鞘落最后约 1 格，脚踩实地就收工交回「古城飞行」。
     *
     * @param topBlock 竖井列的顶端方块（该列最高的、踩得实的方块；不是空中格）
     */
    public void startExternalEntryLanding(BlockPos topBlock) {
        beginExternalEntryLanding(topBlock == null ? null : topBlock.up(ENTRY_LAND_TARGET_ABOVE));
        if (topBlock != null) {
            System.out.println(logTag + " 入城落地段开始：竖井列 " + topBlock.getX() + "," + topBlock.getZ()
                + " 顶端方块=" + fmt(topBlock) + " → 目标格=" + fmt(chest)
                + "（与开箱/出城同一条 A* + 航段走廊 + 鞘翅平飞；到点关鞘落约 1 格，不俯冲、不放落地水）");
        }
    }

    /**
     * ★2.6.112：入城落地段已经接管、但竖井列还没算出来 —— 先悬停等。
     * 之后由 {@link #setEntryLandingTarget(BlockPos)} 设目标并开始平飞。
     */
    public void startExternalEntryLandingWaiting() {
        beginExternalEntryLanding(null);
        System.out.println(logTag + " 入城落地段开始：竖井列还没算出来 → 先在空中悬停等"
            + "（算出来后平飞过去；不会继续俯冲/落地水）");
    }

    private void beginExternalEntryLanding(BlockPos goal) {
        logTag = "[古城飞行]";
        externalSession = true;
        sessionTicks = 0;                 // ★2.3.20 心跳计时
        entryLanding = true;
        entryLandingSession = true;
        entryWaiting = (goal == null);
        exitFlight = false;
        exitFlightSession = false;
        airEntryPending = false;
        this.airEntryChest = null;
        resetRunState();
        entryRoute = null;
        entryClimbedToC = false;
        entryCDBest = Double.MAX_VALUE;
        entryCDStall = 0;
        entryLiftFloor = 0;
        entryNearAltitudeRecovering = false;
        entrySettling = false;
        entrySettleTicks = 0;
        engageFlightStack();
        subscribeExternalRenderer();
        chest = goal;                     // null = 等竖井选址；非 null = 入城落地的目标格
        exitGoal = goal == null ? null
            : new GridPathPlanner.Cell(goal.getX(), goal.getY(), goal.getZ());
        flying = goal != null;
        phase = Phase.PLAN;
    }

    /**
     * ★2.6.112：竖井列算出来后，把悬停等待转成"平飞过去"。
     * 只在入城落地会话里生效；重复调用（已设过目标）直接忽略。
     */
    public void setEntryLandingTarget(BlockPos topBlock) {
        if (!externalSession || !entryLandingSession || topBlock == null) return;
        if (!entryWaiting) return;
        BlockPos goal = topBlock.up(ENTRY_LAND_TARGET_ABOVE);
        entryWaiting = false;
        chest = goal;
        exitGoal = new GridPathPlanner.Cell(goal.getX(), goal.getY(), goal.getZ());
        flying = true;
        planner = null;
        plannerResult = null;
        planTicks = 0;
        waypoints = null;
        wpIdx = 0;
        hoverGoal = null;
        // ★2.6.120：重新起一段平飞 → 悬停对准/线段接力全部从零开始。
        entryLandingHovering = false;
        entryHoldTicks = 0;
        entrySettling = false;      // ★2.6.131：关鞘后"静止一小会"同样从零开始
        entrySettleTicks = 0;
        entryNearAltitudeRecovering = false;
        entryRoute = null;          // ★2.6.137：新的飞行段 → A→C→D→B 折线作废
        shaftPartialLeg = false;
        shaftFallbackHops = 0;
        shaftFallbackPoint = null;
        phase = Phase.PLAN;
        System.out.println(logTag + " 入城落地段：竖井位置已算出 → 竖井列 "
            + topBlock.getX() + "," + topBlock.getZ() + " 顶端方块=" + fmt(topBlock)
            + " → 目标格=" + fmt(goal) + "，现在平飞过去");
    }

    /**
     * ★2.3.5：外部会话期间把渲染接上（见 {@link #externalRenderProbe} 的说明）。
     * 只在外部接管时用；自己开着模块时模块本身就在事件总线上，不需要替身。
     */
    private void subscribeExternalRenderer() {
        if (externalRenderProbe != null) return;
        Object probe = new Object() {
            @EventHandler
            private void onRenderWhileExternal(Render3DEvent event) {
                if (!externalSession) return;
                onRender3D(event);
            }
        };
        externalRenderProbe = probe;
        meteordevelopment.meteorclient.MeteorClient.EVENT_BUS.subscribe(probe);
        System.out.println(logTag + " 外部接管：已接上「显示路线」渲染（本模块未启用，Meteor 不给未启用模块派发事件）");
    }

    private void unsubscribeExternalRenderer() {
        if (externalRenderProbe == null) return;
        meteordevelopment.meteorclient.MeteorClient.EVENT_BUS.unsubscribe(externalRenderProbe);
        externalRenderProbe = null;
    }

    /**
     * ★2.3.1 空中进入：直接把"入口箱"当目标，从空中用鞘翅下降到 chest.y+{@value #AIR_ENTRY_DROP_HEIGHT}，
     * 再关鞘竖直落体。**不规划路径**（竖直下降不需要走廊），只验"箱列正上方通道通畅"。
     *
     * @return true = 已经转入空中进入流程；false = 通道不满足（调用方退回常规规划）
     */
    private boolean beginAirEntry() {
        GridPathPlanner.Cell hover = airEntryHoverCell(airEntryChest);
        if (hover == null) {
            System.out.println(logTag + " 空中进入不可用（" + (hoverBlockReason == null ? "箱列上方通道不通" : hoverBlockReason)
                + "）→ 退回常规路径规划");
            return false;
        }
        // 目标 = 入口箱（不走串联排序）
        chest = airEntryChest;
        ledger.begin(chest);
        routeIdx = Math.max(0, route.indexOf(chest));
        unstickCount = 0;
        unstickTicks = 0;
        bigSetbacks = 0;
        seenSetbacks = engine.setbackCount;
        releaseDropState();
        hoverGoal = hover;
        airEntryPending = true;
        System.out.println(logTag + " 空中进入：" + fmt(chest) + " 箱列正上方通道通畅 → 鞘翅控制下降；"
            + "与入口箱只差 " + AIR_ENTRY_DROP_HEIGHT + " 格时关鞘竖直落体（与后续箱子同一条链）");
        beginTakeoff("空中进入（入口箱 " + fmt(chest) + "）");
        return true;
    }

    /**
     * 空中进入用的"悬停格"：只要求 **箱列正上方 chest.y+1 … chest.y+3 通畅**（人要沿这一列直着落下去），
     * 不要求水平四邻有空间 —— 那是给"规划飞过去再横向对位"用的；空中进入是竖直下去，1 格宽的竖井/裂隙也要能用。
     */
    private GridPathPlanner.Cell airEntryHoverCell(BlockPos c) {
        hoverBlockReason = null;
        hoverUnloaded = false;
        if (c == null) return null;
        WorldSpace space = new WorldSpace(mc, BODY_HEIGHT);
        int hoverY = c.getY() + AIR_ENTRY_DROP_HEIGHT;
        for (int y = c.getY() + 1; y <= hoverY; y++) {
            GridPathPlanner.Cell cell = new GridPathPlanner.Cell(c.getX(), y, c.getZ());
            if (!space.loaded(cell)) {
                hoverUnloaded = true;
                hoverBlockReason = "箱列正上方 " + fmtCell(cell) + " 所在区块尚未加载";
                return null;
            }
            if (!space.passableForDrop(cell)) {
                String why = space.blockedReason(cell);
                hoverBlockReason = "箱列正上方 y+" + (y - c.getY()) + " 处 " + (why == null ? "未知" : why);
                return null;
            }
        }
        return new GridPathPlanner.Cell(c.getX(), hoverY, c.getZ());
    }

    /** 外部会话结束（外部模块负责调用）：停引擎、松键、把本模块状态复位。 */
    public void stopExternal() {
        if (!externalSession) return;
        externalSession = false;
        sessionTicks = 0;                 // ★2.3.20 心跳计时归零
        unsubscribeExternalRenderer();   // ★2.3.5：先撤渲染替身
        releaseKeys();
        // ★2.2.8：与 onActivate/onDeactivate 对称，走同一份「下飞行岗」（律路径下 disable() 不碰装备，
        //   滑翔由古城飞行自己的 endFlight() 收）。
        disengageFlightStack();
        // ★2.6.130：空中交接时**不许把滑翔收掉**。disengage/ releaseKeys 会松跳键，
        //   这里立刻把跳键按回去，保证交给「古城飞行」竖井上升时鞘翅还在。
        boolean keepGlide = exitAirHandover && mc.player != null && mc.player.isGliding();
        if (keepGlide) {
            takeoff.holdGlideAfterStart = true;
            takeoff.keepGlide(mc.player);
            System.out.println(logTag + " 出城空中交接：**保持滑翔**（跳键按住）→ 下一 tick 直接交给竖井上升");
        }
        exitAirHandover = false;
        releaseDropState();
        clearPrePlan();
        chest = null;
        phase = Phase.DONE;
        // ★2.3.11：出城飞行段没有"箱子账"，别打那行开箱汇总
        // ★2.6.111：入城落地段同样不记账，单独一行。
        if (entryLandingSession) {
            System.out.println(logTag + " 入城落地段结束（这一段只是把玩家平飞到竖井列顶端，不计入开箱账）");
        } else if (exitFlight || exitFlightSession) {
            System.out.println(logTag + " 出城飞行段结束（这一段只是把玩家飞到出城列，不计入开箱账）");
        } else {
            System.out.println(logTag + " 城内开箱会话结束：" + summary());
        }
        exitFlight = false;
        exitFlightSession = false;
        entryLanding = false;
        entryLandingSession = false;
        entryWaiting = false;
        logTag = "[开箱测试]";   // ★2.2.8：还回自己的前缀（同上，原来是 `logTag + ""` 的空操作）
    }

    /** 外部驱动入口（与自身 tick 走同一份 tickAll()）。 */
    public void tickExternal() {
        if (!externalSession) return;
        tickAll();
    }

    /** ★纠偏遥测计数（供古城飞行/日志用）。 */
    public int setbackCount() {
        return engine.setbackCount;
    }

    /** 复位一次运行的全部临时状态（等价 onActivate 里那段，但不碰定位/搜索现场）。 */
    private void resetRunState() {
        locating = false;
        searchFuture = null;
        route = new ArrayList<>();
        routeIdx = 0;
        chest = null;
        chestsDone = 0;
        // ★2.3.1：空中进入的状态每轮清零（startExternal 会按外部参数重新设置）
        airEntryChest = null;
        hoverHeightOverride = -1;
        airEntryPending = false;
        planner = null;
        waypoints = null;
        wpIdx = 0;
        planTicks = 0;
        // ★2.6.106：出城"到拐点先停稳"的计时按会话清零（出城飞行段也走 resetRunState）。
        exitHoldTicks = 0;
        exitDirectApproach = false;   // ★2.6.122：出城最后一段"直线飞"标记按会话清零
        exitAirHandover = false;      // ★2.6.130：默认老路（到点下降）；startExternalExitFlight 会按需置位
        // ★2.6.120：入城落地悬停对准 / 竖井线段接力状态按会话清零。
        entryLandingHovering = false;
        entryHoldTicks = 0;
        shaftPartialLeg = false;
        shaftFallbackHops = 0;
        shaftFallbackPoint = null;
        // ★2.6.117：卡住回退重规划的状态按会话清零。
        retreating = false;
        retreatWps = null;
        retreatIdx = 0;
        rerouteBlocked = null;
        rerouteTries = 0;
        legPath = null;
        replans = 0;
        replanCooldown = 0;
        bigSetbacks = 0;                 // ★纠偏容忍额度：新一轮跑重新计数
        seenSetbacks = engine.setbackCount;
        setbackReactCd = 0;
        lastChestSlotItem = null;        // ★2.3.53 ①：胸槽换甲探针按会话重新取基线
        armorProbeTicks = 0;
        clearPrePlan();
        deferredTargets.clear();
        retryPass = false;
        climbTicks = 0;
        plannerStartMustBeExact = false;
        takeoffGuideStartY = Double.NaN;
        takeoffGuideTicks = 0;
        routeVerticalIdx = -1;
        chestTerminalControllerActive = false;
        chestTerminalTicks = 0;
        routeVerticalYaw = 0.0f;
        routeVerticalPitch = 90.0f;
        chestTerminalYaw = 0.0f;
        chestTerminalPitch = -90.0f;
        plannerCorridor = null;
        plannerWaiver = FlightCorridor.NONE;
        hoverGoal = null;
        alignTicks = 0;
        alignAttempts = 0;
        holdTickCount = 0;
        dropTicks = 0;
        dropBrakeTicks = 0;    // ★2.3.41 ②
        arriveGateTicks = 0;   // ★2.6.147：新会话不继承上一轮的"悬停圈/落地走正"现场
        arriveLastPos = null;
        arriveStillTicks = 0;
        chestGroundAlignIdx = -1;
        chestGroundAlignTicks = 0;
        segEnterSet = false;
        alignVerticalIdx = -1;
        blockedCornerIdx = -1;
        blockedCornerLogged = false;
        chestHoverAnchorY = Double.NaN;
        lastCornerAdvanceAge = Long.MIN_VALUE;
        lastTurnAge = -1000;
        lastTurnVelocityMismatchAge = -1000;
        lastTurnDir = Vec3d.ZERO;
        unstickTicks = 0;
        segNoProgress = 0;
        segBestDist = Double.MAX_VALUE;
        noGlideTicks = 0;
        staleReplans = 0;
        planTotalTicks = 0;
        walkTicks = 0;
        walkRetried = false;
        walkPathSent = false;      // ★2.3.41 ③：走正的男中音寻路状态按目标复位
        walkPathResent = false;
        transfer = null;
        openTicks = openTimer = lootTicks = lootTimer = lootTaken = 0;
        lootItems = 0;        // ★2.6.98：本会话（含重试轮）重新计数；结算按「个」报
        lootApples = 0;
        lootItemsTotal = 0;
        openSent = false;
        breakProgress = 0;
        waitTicks = 0;
        airConfirmTicks = 0;
        stuckTicks = 0;
        engine.yTrace = FORCE_FLY_LOG || flyLog.get();   // ★2.3.126 诊断期强制开（见 FORCE_FLY_LOG）
    }

    private long resolveSeed() {
        String v = seedSetting.get().trim();
        if (!v.isEmpty()) {
            try {
                return Long.parseLong(v);
            } catch (NumberFormatException e) {
                return v.hashCode();
            }
        }
        return SeedStore.getSeed(mc);
    }

    // ================= 环节二：目标选择与台账 =================

    /** 取下一个待处理目标；全部处理完 → DONE。 */
    private void selectNextTarget() {
        List<BlockPos> pending = ledger.pending();
        if (pending.isEmpty()) {
            // ★2.6.119：先跑“换位重试”轮 —— 规划失败暂记 FAILED 的目标，等人换到新位置后
            // 再用同一套严格规则重算一次；第二次仍失败才由 skipUnreachable 记不可达。
            // 实跑依据：16:36:40–16:36:51 同一位置连续把 10 箱判死，而 16:36:51 从同一位置
            // 最终能规划出 208 格路径；说明“当前位置算不出”不等于“本城不可达”。
            if (!retryPass && !deferredTargets.isEmpty()) {
                retryPass = true;
                int reopened = 0;
                for (BlockPos p : List.copyOf(deferredTargets)) {
                    var o = ledger.outcomes().get(p);
                    if (o != null && o.state() == TargetLedger.State.FAILED
                        && ledger.retry(p, "换位后重试")) reopened++;
                }
                System.out.println(logTag + " 本城其余目标已跑完 → 换位重试 " + reopened
                    + " 个先前“当前位置算不出”的箱子（严格规则不变；这次从新位置重算）");
                deferredTargets.clear();
                selectNextTarget();
                return;
            }
            chest = null;
            phase = Phase.DONE;
            System.out.println(logTag + " 全部目标箱已处理完毕。" + summary());
            // ★2.3.31：本城"预测 vs 实开"总账（开箱时逐箱核对，见 LootPredictionProbe）
            fuyi.modid.ancient.LootPredictionProbe.summary();
            return;
        }
        // 按串联路线的顺序取第一个仍在 pending 里的目标
        BlockPos next = null;
        for (BlockPos p : route) {
            if (pending.contains(p)) { next = p; break; }
        }
        if (next == null) next = pending.get(0);
        chest = next;
        ledger.begin(chest);
        unstickCount = 0;    // 换目标才清零脱困计数（脱困本身走的是 releaseDropState，不能清）
        unstickTicks = 0;
        bigSetbacks = 0;     // ★换目标才清零"大范围纠偏"容忍额度
        acUnstickTried = false;   // ★2.3.51 换目标重置"AC 大校正脱困重试"标志
        // ★2.3.57：进近探针按"每一箱的整段进近"重新起算（在这里重置才能覆盖起飞后的 FLY 段）
        holdProbeTicks = 0;
        holdProbeLastLog = 0;
        holdProbeSetbackBase = engine.setbackCount;
        holdProbeVelocityBase = engine.velocityCorrectionCount;
        // ★2.3.51 注意：起点自愈的 lastFailedStart / sameStartFails **故意不在这里清零** ——
        //   要治的正是"同一个坏起点连着废掉好几个目标"（诊断实证：4 个目标共用一格、全以同一理由判死），
        //   换目标就清零的话这个计数永远到不了 2。它自己按"起点格是否变化"滚动，不需要外部重置。
        seenSetbacks = engine.setbackCount;
        releaseDropState();
        routeIdx = Math.max(0, route.indexOf(chest));
        System.out.println(logTag + " 目标 " + (routeIdx + 1) + "/" + route.size() + " → "
            + chest.getX() + "," + chest.getY() + "," + chest.getZ()
            + "（第 " + ledger.outcomes().get(chest).attempts() + " 次尝试）");
    }

    private void targetFailed(String reason) {
        if (chest == null) return;
        // ★2.6.111：入城落地段没有"箱子账" —— 失败就是收飞交回「古城飞行」
        if (entryLanding) {
            System.out.println(logTag + " 入城落地段：" + reason + " → 收飞，交回「古城飞行」");
            finishEntryLanding(mc.player, reason, false);
            return;
        }
        // ★2.3.13：出城飞行段没有"箱子账" —— 失败就是收飞交回（由「古城飞行」就地挖上去）
        if (exitFlight) {
            System.out.println(logTag + " 出城飞行段：" + reason + " → 收飞，交回「古城飞行」就地挖上去");
            finishExitFlight(0, 0);
            return;
        }
        if (ledger.retry(chest, reason)) {
            System.out.println(logTag + " " + reason + " → 稍后重试 " + chest);
            releaseDropState();
            beginLeg();
            return;
        }
        System.out.println(logTag + " " + reason + " → 判定失败，跳过 " + chest);
        ledger.finish(chest, TargetLedger.State.FAILED, 0, reason);
        selectNextTarget();
        if (chest != null) beginLeg();
    }

    /**
     * 跳过这一箱：正上方被遮挡、只能侧向接近、无法严格对齐这类原因<strong>重试也没用</strong>，
     * 直接记账并换下一个箱子（用户规则：这类箱子就是跳过它）。
     * 与 {@link #targetFailed}（可重试的偶发失败）区分开。
     *
     * <p>★2.6.98（实跑取证 2026-10-20 20:33:55–20:34:04）：原来这里一律记 FAILED，宿主于是把
     * 「正上方有遮挡 / 两轮搜索都到节点上限」这类**结构上永远进不去**的箱子也交回来"再尝试一次"，
     * 重跑只用了 9 秒又把同一批箱子按同一理由跳过 —— 用户看到的就是"说重跑，却直接回了竖井"。
     * 现在分成两种账：{@code skipUnreachable()} 记 UNREACHABLE（不重试、结算单独报"不可达"），
     * 只有真正偶发的失败才留在 FAILED 里让宿主重试。
     */
    private void skipTarget(String reason) {
        skipTarget(reason, false);
    }

    /** 结构性不可达：上方永久遮挡 / 没有竖直进入通道 / 路径搜索到节点上限仍无路。永不重试。 */
    private void skipUnreachable(String reason) {
        skipTarget(reason, true);
    }

    /**
     * ★2.6.119：开箱规划失败（严格走廊无路 / 节点上限用尽）先不判死。
     *
     * <p>旧行为是当场 {@link #skipUnreachable(String)}，于是“当前位置算不出”被写成
     * “本城不可达”，后面人换到别的房间也不会再试。实跑 2026-10-23 16:36:40–16:36:51：
     * 10 箱在同一位置连续判死；但同一位置随后又规划出 208 格路径。这里改成先记入
     * {@link #deferredTargets}，等本城其余目标跑完、人已经换位后，再按同一套严格规则重算一次。
     *
     * <p>只暂缓“规划失败”，不动“箱子上方永久遮挡 / 竖直通道被挡”等结构性判定；
     * 第一次暂缓时也不改搜索上限，避免每个算不出的箱子都当场多烧时间。
     */
    private void deferPlanFailure(String reason) {
        if (chest == null) return;
        if (exitFlight || entryLanding || retryPass || deferredTargets.contains(chest)) {
            skipUnreachable(reason);
            return;
        }
        settleBeforeSkip(reason);
        deferredTargets.add(chest);
        ledger.finish(chest, TargetLedger.State.FAILED, 0, "换位后重试：" + reason);
        System.out.println(logTag + " 当前位置规划失败（" + reason + "）→ 先不判死，记入换位重试队列（第 "
            + deferredTargets.size() + " 箱；等本城其余目标跑完再算）");
        releaseDropState();
        selectNextTarget();
        if (chest != null) beginLeg();
    }

    private void skipTarget(String reason, boolean unreachable) {
        if (chest == null) return;
        // ★2.6.111：入城落地段失败 → 收飞交回「古城飞行」（保持滑翔，交给 ElytraFlight 兜底；
        //   不能走 settleBeforeSkip 关鞘掉下去，也不能记箱子账/换下一箱）。
        if (entryLanding) {
            System.out.println(logTag + " 入城落地段：" + reason + " → 收飞，交回「古城飞行」");
            finishEntryLanding(mc.player, reason, false);
            return;
        }
        // ★2.3.58 ②（用户 2026-09-26："那就2+3吧"）：**跳过前先收尾** ——
        //   实测 2026-09-26 18:48:29 / 18:48:31 / 18:59:05 … 那几箱被跳过时，人**还在滑翔**、
        //   有的还带着 1.6 格/tick 的速度被放弃（观感就是"滑翔着被放弃"）。
        //   这里只做收尾：停注入 → 清零水平速度 → 关滑翔；**不改任何"跳不跳过"的判据**。
        settleBeforeSkip(reason);
        // ★2.3.13：出城飞行段没有"箱子账" —— 结构性失败也是收飞交回（就地挖上去）
        if (exitFlight) {
            System.out.println(logTag + " 出城飞行段：" + reason + " → 收飞，交回「古城飞行」就地挖上去");
            finishExitFlight(0, 0);
            return;
        }
        System.out.println(logTag + (unreachable ? " 不可达 " : " 跳过 ") + fmt(chest) + "：" + reason);
        ledger.finish(chest, unreachable ? TargetLedger.State.UNREACHABLE : TargetLedger.State.FAILED, 0, reason);
        releaseDropState();
        selectNextTarget();
        if (chest != null) beginLeg();
    }

    /**
     * ★2.3.58 ②：跳过这一箱之前的收尾（停注入 / 清零水平速度 / 关滑翔）。
     * <p>只做收尾动作，不做任何判定；失败一律静默（收尾绝不能反过来影响主流程）。
     */
    private void settleBeforeSkip(String why) {
        try {
            engine.dirFly = false;            // 停注入（律回悬停分支：注入 0 + 取消 travel）
            engine.hoverFreeze = false;
            releaseKeys();
            zeroHorizontalVelocity();          // 清零水平速度（保留 vy，正常下落）
            // ★2.6.150（实跑 14:08:33–36：跳过一箱后立刻为下一箱规划，人却已经不滑翔 → 自由落体
            //   掉 3.18→5.00→6.67→9.68 格、连吃 6 次 flyIntoWall、烧 2 个图腾）：
            //   **空中一律不许关鞘**。规划期的悬停（hoverFreeze）与烟花推力都只在滑翔态生效，
            //   关了鞘就没人托着人。只有落到地面时关鞘才没有代价。
            if (mc.player != null && mc.player.isGliding()) {
                if (mc.player.isOnGround()) {
                    mc.player.stopGliding();
                    System.out.println(logTag + " 跳过前收尾：已落地 → 停滑翔 + 清零水平速度（原因：" + why + "）");
                } else {
                    System.out.println(logTag + " 跳过前收尾：人还在空中 → **保持滑翔**（规划期要靠它悬停/放烟花），原因："
                        + why);
                }
            }
        } catch (Throwable ignored) {
            // 收尾失败不影响跳过流程
        }
    }

    /**
     * 清掉「当前这一箱」的全部规划/接近/掉落临时状态。
     * 换箱（{@link #selectNextTarget}）与结构跳过（{@link #skipTarget}）都走这里，
     * 保证每个箱子都从零开始：重新规划、重新严格对位、绝不继承上一箱的路径或偏移。
     */
    private void releaseDropState() {
        planner = null;
        plannerResult = null;
        waypoints = null;
        wpIdx = 0;
        planTicks = 0;
        planReglideTried = false;   // ★2.6.150：新目标 → 允许再补一次起飞
        exitPoseTicks = 0;          // ★2.6.158：交接前的"转垂直姿态"计数清零
        cornerLineCheckTicks = 0;   // ★2.6.151：紫线净空检查按目标重新起算
        replans = 0;
        replanCooldown = 0;
        plannerCorridor = null;
        plannerWaiver = FlightCorridor.NONE;
        hoverGoal = null;
        alignTicks = 0;
        alignAttempts = 0;
        holdTickCount = 0;
        dropTicks = 0;
        dropBrakeTicks = 0;    // ★2.3.41 ②
        segEnterSet = false;   // 停机/复位：本段进入脚高基准作废
        alignVerticalIdx = -1;
        unstickTicks = 0;
        unstickCount = 0;
        segNoProgress = 0;
        segBestDist = Double.MAX_VALUE;
        arriveGateTicks = 0;   // ★2.6.43：拆路时"悬停圈停住计时"一并作废
        arriveLastPos = null;  // ★2.6.147：位置判定/落地走正也随拆路复位
        arriveStillTicks = 0;
        chestHoverAnchorY = Double.NaN;
        chestGroundAlignIdx = -1;
        chestGroundAlignTicks = 0;
        exitHoldTicks = 0;     // ★2.6.147：接力换段后"停稳计时"重新起算
        // ★2.6.120：清路 = 当前这程的"入城悬停对准 / 线段接力"现场一起作废。
        entryLandingHovering = false;
        entryHoldTicks = 0;
        shaftPartialLeg = false;
        shaftFallbackPoint = null;
        noGlideTicks = 0;
        staleReplans = 0;
        planTotalTicks = 0;
        walkTicks = 0;
        walkRetried = false;
        walkPathSent = false;      // ★2.3.41 ③：走正的男中音寻路状态按目标复位
        walkPathResent = false;
        routeVerticalIdx = -1;
        chestTerminalControllerActive = false;
        chestTerminalTicks = 0;
        routeVerticalYaw = 0.0f;
        routeVerticalPitch = 90.0f;
        chestTerminalYaw = 0.0f;
        chestTerminalPitch = -90.0f;
        engine.dirFly = false;
    }

    /**
     * ★2.6.43 修问题6「被拽回处理」：当前位置离**剩余路径折线**的最短距离（格）。
     *
     * <p>从上一段（下标 max(0, wpIdx-1)，即人进当前段该走的那条边）一路量到最后一个拐点，
     * 再补上"离终点"一笔。被服务端拽一下之后，只要人还贴着剩余路径这条带
     * （走廊侧向 ±2 → 容差 {@link #SETBACK_CONTINUE_MAX_OFF} 格），路就没作废 ——
     * 续飞当前路径即可，不必 releaseDropState()+beginLeg() 整段重规划重进近。
     */
    private double distToRemainingPath(Vec3d pos) {
        if (waypoints == null || waypoints.isEmpty()) return Double.MAX_VALUE;
        int last = waypoints.size() - 1;
        int start = Math.max(0, Math.min(wpIdx, last) - 1);
        double best = pos.distanceTo(waypoints.get(last));
        for (int i = start; i < last; i++) {
            best = Math.min(best, distPointSegment(pos, waypoints.get(i), waypoints.get(i + 1)));
        }
        return best;
    }

    /** 点到线段的最短距离（格），{@link #distToRemainingPath} 的几何底座。 */
    private static double distPointSegment(Vec3d p, Vec3d a, Vec3d b) {
        Vec3d ab = b.subtract(a);
        double len2 = ab.lengthSquared();
        if (len2 < 1e-9) return p.distanceTo(a);
        double t = Math.max(0.0, Math.min(1.0, p.subtract(a).dotProduct(ab) / len2));
        return p.distanceTo(a.add(ab.multiply(t)));
    }

    private void targetFinished(TargetLedger.State state, int items, int apples, String reason) {
        if (chest == null) return;
        // ★2.3.32（用户："我有可能在古城先开启只搜附魔金，然后打开全体搜索一次，你以此来判断是否有附魔金真假"）：
        //   我们自己从这箱取走过附魔金苹果 → 记住它（本会话一直记得）。这样"全取"那趟再看到这箱子时
        //   只会打"无法判断（我们先取过）"，**不会被误判成假阳性**。
        if (state == TargetLedger.State.COLLECTED && apples > 0) {
            fuyi.modid.ancient.LootPredictionProbe.markHarvested(chest);
        }
        ledger.finish(chest, state, apples, reason);
        chestsDone++;
        selectNextTarget();
        if (chest != null) beginLeg();
    }

    /**
     * 开始新一箱的航段：<b>能复用预规划就直接起飞</b>（零规划等待），否则进 PLAN 现算。
     * 预规划队列由 {@link #fillPreQueue()} 在飞行/开箱期间持续补齐（永远保持"当前 + 后面一程"）。
     */
    private void beginLeg() {
        rerouteTries = 0;   // ★2.6.117：换目标 = "卡住回退重规划"额度重新计
        if (!flying) { phase = Phase.PREVIEW; return; }
        if (adoptPrePlan()) return;
        phase = Phase.PLAN;
    }

    /** 下一个待处理目标箱（按串联路线顺序取第一个仍 pending 的）；没有则 null。 */
    private BlockPos nextPendingChest() {
        List<BlockPos> pending = ledger.pending();
        for (BlockPos p : route) {
            if (pending.contains(p)) return p;
        }
        return pending.isEmpty() ? null : pending.get(0);
    }

    /** 清空整个预规划队列（含所有在算的搜索器）。 */
    private void clearPrePlan() {
        preQueue.clear();
    }

    /** 队列里是否已经有这个箱子（在算或已算好都算）。 */
    private boolean preAlreadyHas(BlockPos c) {
        for (PreEntry e : preQueue) if (e.chest.equals(c)) return true;
        return false;
    }

    /**
     * 补齐预规划队列：按串联顺序把"当前箱之后"的**可用**目标挂成待算航段，直到队列满
     * {@link #PRE_QUEUE_MAX}（默认 3 = 当前一程 + 后面三程在算/已算）。
     *
     * <p>2.0.239：每条目**自带搜索器、并行推进**（不再等前一条算完才开下一条）——
     * 起点只取决于"前一箱的坐标"，目标一确定就知道，根本不需要等前一程算出结果。
     * 另外候选目标在这里就先做结构性预判（{@link #hoverCell} 会打原因）：正上方遮挡 →
     * 立刻记账 FAILED 并换下一个候选；区块未加载则不判死（等靠近再说）。
     */
    private void fillPreQueue() {
        if (chest == null || mc.world == null) return;
        int guard = 0;
        while (preQueue.size() < PRE_QUEUE_MAX && guard++ < 32) {
            // 链式起点：第一条 = 当前箱；后面每条 = 队列尾那条目标箱。
            // ★2026-09-24：起点格改成"站在箱顶时的**头格**" = 箱顶上一格再上 1 格（+2）。
            //   旧值 +1 是"脚格"时代的值；线格现在由 headY() 决定，站箱顶时脚在 +1、头在 +2
            //   （站立碰撞箱 1.8）。+2 这一格也已被 hoverCell() 的"正上方通道"验过是真空。
            BlockPos chainFrom = preQueue.isEmpty() ? chest : preQueue.get(preQueue.size() - 1).chest;
            BlockPos cand = nextPendingAfter(chainFrom);
            // ★★2026-09-25 修「主线程死循环 → 游戏未响应被强关」：
            //   这里原来是一条**无上限**的 while（`while (cand != null && preAlreadyHas(cand)) cand = nextPendingAfter(cand);`）。
            //   当"队列里已经排着 ≥2 个箱子、且路线上再没有别的待处理箱子"时，nextPendingAfter 的
            //   **兜底分支**（忽略顺序、直接返回第一个 pending）会在两个已入队的箱子之间来回返回
            //   A→B→A→B… → 主线程永远出不来 → 渲染线程彻底停转 → Windows 判"未响应"并强关。
            //   实测 2026-09-25 12:56:51：事件日志 Application Hang 1002 / WER `AppHangB1 java.exe 25.0.1.0`；
            //   latest.log 最后一行停在 `12:56:34 预判跳过 -474716,-48,-136751`，之后 17 秒**零输出**
            //   （连 Netty 线程的聊天行、`[纠偏]` 都没有 → 不是渲染卡，是整机死循环）。
            //   现在：试探次数硬上限 = 路线长度 + 8，且兜底自返即停；找不到"还没入队"的候选就结束本轮。
            int hops = 0;
            while (cand != null && preAlreadyHas(cand)) {
                if (++hops > route.size() + 8) { cand = null; break; }
                BlockPos next = nextPendingAfter(cand);
                if (next != null && next.equals(cand)) { cand = null; break; }
                cand = next;
            }
            if (cand == null) return;
            GridPathPlanner.Cell hover = hoverCell(cand);   // 会打日志（"正上方通道在 y=… 断开"等）
            if (hover == null) {
                if (hoverUnloaded) return;                  // 暂时看不到 → 不判死，等靠近再试
                System.out.println(logTag + " 预判跳过 " + fmt(cand) + "："
                    + (hoverBlockReason == null ? "悬停格不可用" : hoverBlockReason) + "（预规划阶段就排除）");
                // ★2.6.43 修问题5 后半「跳过记账」：把 hoverCell 给出的**具体结构原因**记进账本，
                //   不再统一抹成"预规划阶段判定不可用"（原写法让结算里 16 个失败看不出谁是遮挡、
                //   谁是没入边、谁是没加载 —— 对不上账）。
                ledger.finish(cand, TargetLedger.State.FAILED, 0,
                    "预规划跳过：" + (hoverBlockReason == null ? "悬停格不可用" : hoverBlockReason));
                continue;                                   // 换下一个候选
            }
            GridPathPlanner.Cell start = new GridPathPlanner.Cell(chainFrom.getX(), chainFrom.getY() + 2, chainFrom.getZ());
            GridPathPlanner.turnPenalty = turnPenalty.get();
            GridPathPlanner.heuristicWeight = heuristicWeight.get();
            FlightCorridor corr = corridor();
            FlightCorridor.Waiver wv = waiverFor(cand, start);
            int bottom = Math.max(mc.world.getBottomY(), cand.getY() - 48);
            int top = Math.min(mc.world.getTopYInclusive(), cand.getY() + 96);
            PreEntry e = new PreEntry();
            e.chest = cand;
            e.start = start;
            e.hover = hover;
            e.corridor = corr;
            e.waiver = wv;
            e.planner = new GridPathPlanner(new VerticalEntryOnly(new WorldSpace(mc, corr, wv), hover),
                start, List.of(hover), PLAN_MAX_NODES, PLAN_RANGE, bottom, top);
            preQueue.add(e);
            System.out.println(logTag + " 预规划第 " + preQueue.size() + "/" + PRE_QUEUE_MAX + " 程 → "
                + fmt(cand) + "：自 " + fmtCell(start) + " 起（并行算，当前这一程处理期间算好）");
        }
    }

    /** 串联路线上 after 之后的第一个仍 pending 的目标（after 为 null 时就是第一个 pending）。 */
    private BlockPos nextPendingAfter(BlockPos after) {
        List<BlockPos> pending = ledger.pending();
        boolean seen = after == null;
        for (BlockPos p : route) {
            if (!seen) {
                if (p.equals(after)) seen = true;
                continue;
            }
            if (pending.contains(p) && !p.equals(chest)) return p;
        }
        for (BlockPos p : pending) if (!p.equals(chest) && !p.equals(after)) return p;   // 兜底：不在串联里的
        return null;
    }

    /** 每 tick 推进队列里所有"在算"的预规划（并行；合计预算封顶，避免抢帧）。 */
    private void stepPrePlan() {
        fillPreQueue();                      // 先把队列挂满（能并行就并行）
        if (preQueue.isEmpty()) return;
        int nodesLeft = PRE_TOTAL_NODE_BUDGET;
        long nanosLeft = PRE_TOTAL_NANO_BUDGET;
        for (int i = 0; i < preQueue.size(); i++) {
            PreEntry e = preQueue.get(i);
            if (e.planner == null) continue;                 // 已算好，等复用
            if (nodesLeft <= 0 || nanosLeft <= 0) return;    // 本 tick 预算用完，下一 tick 继续
            if (++e.ticks > PRE_TIMEOUT_TICKS) {
                System.out.println(logTag + " 预规划超时（" + PRE_TIMEOUT_TICKS + " tick）→ 丢掉这一条及其后续，到时现算");
                // 后续条目的起点是从这一条的目标链式推出来的 → 一起丢掉，避免起点错位
                for (int k = preQueue.size() - 1; k >= i; k--) preQueue.remove(k);
                fillPreQueue();
                return;
            }
            int budget = Math.min(nodesLeft, PRE_NODE_BUDGET);
            long nano = Math.min(nanosLeft, PRE_NANO_BUDGET);
            GridPathPlanner.Result r = e.planner.step(budget, nano);
            nodesLeft -= budget;
            nanosLeft -= nano;
            switch (r.status()) {
                case SEARCHING -> { }
                case FOUND -> {
                    e.pathLen = r.path().size();
                    e.waypoints = new ArrayList<>();
                    for (GridPathPlanner.Cell c : GridPathPlanner.corners(r.path())) {
                        e.waypoints.add(new Vec3d(c.x() + 0.5, c.y() + 0.5, c.z() + 0.5));
                    }
                    e.planner = null;
                    System.out.println(logTag + " 预规划完成：→ " + fmt(e.chest) + " 路径 " + e.pathLen
                        + " 格 / 拐点 " + e.waypoints.size() + " 个（队列就绪 "
                        + preQueueReadyCount() + "/" + PRE_QUEUE_MAX + "）");
                    fillPreQueue();                          // 立刻补下一条
                }
                default -> {
                    System.out.println(logTag + " 预规划未找到路径（" + r.status() + "）→ 丢掉这一条及其后续，到时按正常流程处理");
                    for (int k = preQueue.size() - 1; k >= i; k--) preQueue.remove(k);
                    fillPreQueue();
                    return;
                }
            }
        }
    }

    /** 队列里"已经算好"的条数（日志用）。 */
    private int preQueueReadyCount() {
        int n = 0;
        for (PreEntry e : preQueue) if (e.waypoints != null) n++;
        return n;
    }

    /**
     * 复用预规划队列里“当前这一箱”那条航段。
     *
     * <p>★2.6.262：预规划只允许在原起点上复用。箱上悬停稳定后，真实起点会比旧预规划
     * 高约 1 格；旧实现在 1.5 格容差内仍复用，再自行插连接点，实际形成了上下闭环。
     * 只要离开预规划起点格，就放弃旧路径并按当前高度重新规划。
     */
    private boolean adoptPrePlan() {
        if (chest == null) return false;
        PreEntry hit = null;
        for (PreEntry e : preQueue) if (e.chest.equals(chest)) { hit = e; break; }
        if (hit == null) {
            // 当前目标不在队列里（重试/换目标导致）→ 清掉过期队列，用当前位置现算
            if (!preQueue.isEmpty()) {
                System.out.println(logTag + " 预规划队列里没有当前目标（" + fmt(chest) + "）→ 清空队列现算");
                preQueue.clear();
            }
            return false;
        }
        if (hit.waypoints == null) {                       // 还在算 → 这就是"每几箱现算一次"的原因，日志写清楚
            System.out.println(logTag + " 预规划这一程还没算完（已 " + hit.ticks + " tick）→ 只好现算");
            preQueue.remove(hit);
            return false;
        }
        GridPathPlanner.Cell now = startCell();
        double drift = hit.start == null ? Double.MAX_VALUE
            : Math.sqrt(Math.pow(now.x() - hit.start.x(), 2) + Math.pow(now.y() - hit.start.y(), 2)
                + Math.pow(now.z() - hit.start.z(), 2));
        if (drift > PRE_REUSE_DRIFT) {
            System.out.println(logTag + " 预规划起点已漂离 " + String.format("%.1f", drift)
                + " 格（> " + PRE_REUSE_DRIFT + "）→ 放弃这一条，用当前位置现算");
            preQueue.remove(hit);
            return false;
        }
        if (hit.waypoints.size() < 2) {                    // 空/单点路径不可用（日志出现过"拐点 0 个"）
            System.out.println(logTag + " 预规划这条拐点不足（" + hit.waypoints.size() + " 个）→ 用当前位置现算");
            preQueue.remove(hit);
            return false;
        }
        int driftX = hit.start == null ? 0 : now.x() - hit.start.x();
        int driftY = hit.start == null ? 0 : now.y() - hit.start.y();
        int driftZ = hit.start == null ? 0 : now.z() - hit.start.z();
        waypoints = new ArrayList<>(hit.waypoints);
        wpIdx = 0;
        skipPassedWaypoints();
        hoverGoal = hit.hover;
        plannerCorridor = hit.corridor;
        plannerWaiver = hit.waiver;
        plannedFlyY = waypoints.get(waypoints.size() - 1).y;
        preQueue.remove(hit);
        System.out.println(String.format(logTag
            + " [预规划复用] 通过：起点漂移 (dx=%d,dy=%d,dz=%d, %.2f 格)，"
            + "首个保留拐点 wpIdx=%d，总拐点 %d，队列就绪 %d/%d → 直接起飞",
            driftX, driftY, driftZ, drift, wpIdx, waypoints.size(),
            preQueueReadyCount(), PRE_QUEUE_MAX));
        beginTakeoff("复用预规划路径");
        fillPreQueue();      // 立刻补上再后面的航段
        return true;
    }

    // ================= 环节三：A* 规划 =================

    private GridPathPlanner.Result plannerResult = null;
    private GridPathPlanner.Cell plannerStart = null;
    /** 「节点超限再加一轮」本目标已用次数（每次 {@link #startPlan()} 归零）。 */
    private int planLimitRounds = 0;

    // ================= 环节三之一：航段走廊（硬净空规则） =================

    /**
     * 本次规划的走廊规则：规划的线<b>全程</b>在垂直于航向的截面上必须离任何方块至少
     * 「侧向 corridorLateral」「上方 corridorUp」「下方 corridorDown」格。
     * 默认 2 / 2 / 1（★2.3.51 上方由 4 改 2）；三项都调成 0 即退回旧行为（只要求体积不穿方块）。
     *
     * <p>★2026-09-24：体积改用 {@link #LINE_BODY}（= 1，只有头那一格）—— 因为线格现在
     * 由 {@link #headY()} 决定（头格）。于是净空相对<b>头部</b>：头上 corridorUp 格、头下 1 格。
     */
    private FlightCorridor corridor() {
        return new FlightCorridor(corridorLateral.get(), corridorUp.get(), corridorDown.get(), LINE_BODY);
    }

    /**
     * 豁免区（唯一允许无约束的地方）：
     * <ol>
     *   <li><b>目标箱正上方</b>：水平 ±开箱豁免半径（默认 0 = 只放行箱列本身）、竖直不限 ——
     *       将要降落开箱、以及开完箱起飞；</li>
     *   <li><b>本次起飞点所在半边柱</b>：水平 ±{@link #DEPART_WAIVER_RADIUS}、不低于起飞点 —— 起飞离场。</li>
     * </ol>
     * 豁免的只是「离方块多远」，体积（能不能站/飞在这个格里）任何情况下都照查。
     */
    private FlightCorridor.Waiver waiver(GridPathPlanner.Cell departure) {
        FlightCorridor.Waiver w = waiverFor(chest, departure);
        // ★★2.6.104（用户 2026-10-21 原话："那就成立豁免区"）：**出城终点所在的竖井列整柱登记为豁免区。**
        //
        //   出城终点按口径钉在「入城竖井列」里那一格（或第一程记下的井内拐点），而竖井是 **1 格宽、四周实心井壁**；
        //   走廊规则要求每条边的<b>两个端点</b>在行进轴的垂直截面上都"侧向±2、上2、下1"全空
        //   （{@link fuyi.modid.testfly.navigation.WorldSpace#corridorClear}）。于是井里那一格**从任何方向都进不去**：
        //   从井里相邻格进 → 同样在井里、同样不合格；从井壁凿进去 → 更不合格。A* 只能把预算烧完。
        //   2.6.103 实跑 21:17:53 铁证：出城终点 -465699,-46,-122301（竖井列），两轮 20000/40000
        //   节点全烧完、一次都没踏进终点 → 收飞 → 人停在 154.9 格外站住。
        //
        //   豁免语义与「目标箱正上方」完全一致（{@link FlightCorridor#aboveChest}）：只豁免"离方块多远"（走廊截面），
        //   体积/单轴步/边界照查。
        //
        // ★2.6.110（用户 2026-10-22 实跑 19:10:50 铁证）：半径 0 不够 —— 井口旁边那间房只有 1~2 格宽，
        //   "从房间踏进井列"那一步是**房间那一侧**不满足「侧向±2」，于是终点永远进不去
        //   （那次 10 万→50 万全烧完，人离井才 51.9 格）。现在把井口周围 ±{@link #EXIT_GOAL_WAIVER_RADIUS}
        //   一起放行（与出去时"起飞列 ±3"对称）：这样"房间 → 井列"那一步两端都豁免。
        if ((exitFlight || entryLanding) && exitGoal != null) {
            w = FlightCorridor.union(w, FlightCorridor.aboveChest(exitGoal.x(), exitGoal.z(),
                EXIT_GOAL_WAIVER_RADIUS));
        }
        return w;
    }

    /**
     * 指定"目标箱"与"起飞点"的豁免区（预规划要给下一箱算，所以不能只看当前 {@code chest}）。
     *
     * @param goalChest 这一次要去的箱子（预规划时 = 下一箱）
     */
    private FlightCorridor.Waiver waiverFor(BlockPos goalChest, GridPathPlanner.Cell departure) {
        FlightCorridor.Waiver w = FlightCorridor.NONE;
        if (goalChest != null) {
            w = FlightCorridor.union(w, FlightCorridor.aboveChest(goalChest.getX(), goalChest.getZ(), exemptRadius.get()));
        }
        if (departure != null) {
            w = FlightCorridor.union(w, FlightCorridor.abovePoint(
                departure.x(), departure.y(), departure.z(), DEPART_WAIVER_RADIUS));
        }
        return w;
    }

    /** 走廊/豁免的当前状态，用于日志一行说清。 */
    private String corridorState() {
        return "走廊 " + corridor().describe() + "；豁免=目标箱列±" + exemptRadius.get()
            + "（仅箱子上方开箱/起飞）+ 起飞列±" + DEPART_WAIVER_RADIUS
            // ★2.6.39：旧文案写死 "chest.y+7"，2.6.38 起终点实为悬停线格（chest.y+OPEN_HOVER_CELL），
            //   日志不许再撒谎；并写明下降段（chest+悬停线格+1 ~ +悬停列高）已按规划判据预验。
            // ★2.6.41：下降段起点也改成跟着 OPEN_HOVER_CELL 走（原写死 chest+3，线格抬到 +3 后会撒谎）。
            + "；终点=箱上悬停线格 chest.y+" + OPEN_HOVER_CELL + "（只允许竖直进入；下降段 chest+"
            + (OPEN_HOVER_CELL + 1) + "~+" + (hoverHeight.get() + 1) + " 已预验）";
    }

    /**
     * ★2026-09-24 水平规划基准 = <b>玩家头部 y</b>（用户规则：水平规划以这个状态下的头部 y 为基准）。
     *
     * <p>甲飞去掉后人全程滑翔 = 趴下姿态，头 = 碰撞箱上沿（趴下 = 脚 + 0.6；站立 = 脚 + 1.8）。
     * 这里读 {@code getBoundingBox().maxY} 而不是写死 0.6 —— 姿态/尺寸一变自动跟着变。
     */
    private double headY() {
        return mc.player.getBoundingBox().maxY;
    }

    /**
     * ★2026-09-24 竖直规划基准 = <b>趴下玩家的正中间</b>（用户规则：竖直上下以趴下玩家的正中间为准）。
     *
     * <p>= 碰撞箱的中垂（滑翔时 = 脚 + 0.3）。竖直段的对位判据、悬停到位窗口、掉落通道下端点
     * 一律用它；水平段的高度保持用 {@link #headY()}。
     */
    private double centerY() {
        var b = mc.player.getBoundingBox();
        return (b.minY + b.maxY) / 2.0;
    }

    /** 规划起点格 = <b>头所在方块</b>（水平规划基准）。 */
    private GridPathPlanner.Cell startCell() {
        ClientPlayerEntity p = mc.player;
        return new GridPathPlanner.Cell(MathHelper.floor(p.getX()), MathHelper.floor(headY()), MathHelper.floor(p.getZ()));
    }

    /**
     * ★2.6.38（用户裁定原话："不要等了，也不要切甲了…悬停在箱子上方一格开箱然后继续飞"）：
     * 寻路唯一终点 = <b>箱子正上方的悬停线格</b>（chest.y + {@link #OPEN_HOVER_CELL}，★2.6.41 起 = chest.y+3，
     * 悬停后人在箱顶上方约两格），没有第二个候选。
     * 旧值「箱上悬停高度（默认 +7）→ ALIGN 对位 → HOLD 驻留 → DROP 掉落 → WALK 走正」整段已退役。
     *
     * <p>同时把「箱顶到悬停位」的竖直通道验掉：整段必须<b>真空</b>（体积判定，含不完整
     * 方块/流体）。只要有一段被挡，就说明箱子正上方站不了人 → 按用户规则<b>直接跳过这个箱子</b>，
     * 不返回任何终点（绝不会退而求其次去找房间内的侧向接近点）。
     *
     * @return 终点格；上方被遮挡时返回 null（原因打印在日志里）
     */
    private GridPathPlanner.Cell hoverCell(BlockPos c) {
        hoverBlockReason = null;
        hoverUnloaded = false;
        WorldSpace space = new WorldSpace(mc, BODY_HEIGHT);
        int hoverY = c.getY() + OPEN_HOVER_CELL;   // ★2.6.38：箱子上方线格（旧：c.getY() + hoverHeightOf(c)）；★2.6.41 抬到 +3
        for (int y = c.getY() + 1; y <= hoverY; y++) {
            GridPathPlanner.Cell cell = new GridPathPlanner.Cell(c.getX(), y, c.getZ());
            if (!space.passableForDrop(cell)) {
                String why = space.blockedReason(cell);
                hoverBlockReason = "正上方 y+" + (y - c.getY()) + " 处 " + (why == null ? "未知" : why);
                System.out.println(logTag + " 箱子 " + fmt(c) + " 正上方通道在 y=" + y + " 断开："
                    + (why == null ? "未知" : why) + " → 上方有遮挡，跳过（用户规则：箱子上方一格必须能悬停）");
                return null;
            }
        }
        GridPathPlanner.Cell hover = new GridPathPlanner.Cell(c.getX(), hoverY, c.getZ());
        if (!space.loaded(hover)) {
            hoverUnloaded = true;
            hoverBlockReason = "悬停格 " + fmtCell(hover) + " 所在区块尚未加载";
            System.out.println(logTag + " 箱子 " + fmt(c) + " 的悬停格 " + fmtCell(hover) + " 尚未加载 → 靠近后重试");
            return null;
        }
        // ★2.6.38：原「悬停格周边四邻必须空（dy 0..2）」检查已删除 —— 它只为 ALIGN 的水平微调服务
        //   （旧注释自述"ALIGN 靠 ≤1~2 格的水平微调把偏移压进容差"）。新流程终点在箱子正上方一格、
        //   由规划路径从正上方进入、到点即律悬停开箱，不再做任何水平对位；保留它反而会把
        //   **贴墙摆放的箱子**（古城里最常见）全部冤杀（墙就是"四邻有方块"）。
        // ★2.3.23（用户："为什么只开了一个箱子就停了？"）→ ★2.6.39 扩成整条下降段预验：
        //   终点入边只允许「从悬停线格的上一格往下走一步」（见 VerticalEntryOnly；线格 +3 时即 chest+4）；
        //   下降段线格改用规划器自己的严格判据（freeCell = 碰撞+轮廓+流体全空，与 GridPathPlanner
        //   同源）提前验掉，免得规划器白烧两轮 2 万节点才跳过。
        //   悬停区 chest+1..+悬停线格 仍用宽松掉落判据（passableForDrop：幽匿脉络等"无碰撞但占位"不算挡，
        //   用户 2026-10-03 规则原样保留）。
        //
        // ★2.6.43 修问题5（实跑证据 2026-10-11 19:09:06「箱子 -522482,-50 箱列 y=-42 不满足
        //   规划器严格判据 → 结构上进不去直接跳过」、19:49:30 同型；该房间从 chest+1 到 chest+7
        //   全是空的、只因**老流程 chest+悬停列高(8) 的尾巴**被整箱冤杀）：旧逻辑把
        //   chest+4 … chest+悬停列高 整段都按严格判据预验 —— 那是「从顶上顺着箱列一路降下来」
        //   的老假设。新流程只要求「悬停线格的上一格（chest+4）能站住当入边」：VerticalEntryOnly
        //   只把「水平方向进入终点格」判死，目标箱列又整体豁免走廊 → 规划器可以**精确进入**
        //   （侧向到位到入边格 chest+4、再竖直一步落进悬停格）。现在只验入边格这一格：
        //   入边格本身被堵才仍然结构性跳过（没有入边 = 从天而降物理上不存在）；
        //   入边格所在区块未加载 → 报 hoverUnloaded 等靠近重试，**绝不再记成结构性失败**（修错账）。
        GridPathPlanner.Cell entryCell = new GridPathPlanner.Cell(c.getX(), c.getY() + OPEN_HOVER_CELL + 1, c.getZ());
        if (!space.loaded(entryCell)) {
            hoverUnloaded = true;
            hoverBlockReason = "入边格 " + fmtCell(entryCell) + " 所在区块尚未加载";
            System.out.println(logTag + " 箱子 " + fmt(c) + " 的入边格 " + fmtCell(entryCell)
                + " 尚未加载 → 靠近后重试（不判死、不记账）");
            return null;
        }
        if (!space.freeCell(entryCell.x(), entryCell.y(), entryCell.z())) {
            hoverBlockReason = "入边格 y+" + (entryCell.y() - c.getY()) + " 处 不满足规划判据（碰撞/轮廓）";
            System.out.println(logTag + " 箱子 " + fmt(c) + " 的入边格 y=" + entryCell.y()
                + " 不满足规划器严格判据 → 没有竖直入边（终点只许从正上方竖直进入），直接跳过");
            return null;
        }
        return hover;
    }

    private static String fmt(BlockPos p) {
        return p.getX() + "," + p.getY() + "," + p.getZ();
    }

    /**
     * 某个箱子用的"悬停高度"：默认取设置项「悬停高度」；★2.3.1 起，空中进入的入口箱用
     * {@link #AIR_ENTRY_DROP_HEIGHT}（3）—— 这样 ALIGN 会降到"差 3 格"，DROP 就从那里竖直掉。
     */
    private int hoverHeightOf(BlockPos c) {
        if (hoverHeightOverride > 0 && c != null && c.equals(airEntryChest)) return hoverHeightOverride;
        return hoverHeight.get();
    }

    /** 纯垂直下坠前的安全校验：箱列从箱顶上一格到<b>趴下正中间</b>那一格，必须整段真空。 */
    private boolean descentColumnClear() {
        WorldSpace space = new WorldSpace(mc, BODY_HEIGHT);
        int from = chest.getY() + 1;
        int to = MathHelper.floor(centerY());
        for (int y = from; y <= to; y++) {
            GridPathPlanner.Cell c = new GridPathPlanner.Cell(chest.getX(), y, chest.getZ());
            if (!space.clear(c)) {
                // ★2.6.35 3（用户裁定原话："12-B不改，其他改了。改完编译。"）：**判挡要说出是谁挡的** ——
                //   打出被挡格坐标 + 方块名（纯只读日志）。clear() 含"脚下 floorFits(y-1)"与"本格起
                //   bodyHeight=3 格净空"两部分，所以把 y-1..y+2 全列出来，挡在哪一目了然。
                StringBuilder who = new StringBuilder();
                for (int dy = -1; dy < BODY_HEIGHT; dy++) {
                    BlockPos bp = new BlockPos(chest.getX(), y + dy, chest.getZ());
                    var st = mc.world.getBlockState(bp);
                    if (!st.isAir()) {
                        if (who.length() > 0) who.append("、");
                        who.append("(").append(chest.getX()).append(",").append(y + dy).append(",")
                            .append(chest.getZ()).append("=")
                            .append(st.getBlock().getName().getString()).append(")");
                    }
                }
                System.out.println(logTag + " [判挡] 掉落通道被挡：格(" + chest.getX() + "," + y + ","
                    + chest.getZ() + ") 挡点：" + (who.length() == 0 ? "无非空气方块(疑似净空判定/流体)" : who));
                return false;
            }
        }
        return true;
    }

    /**
     * 掉落区域净空：只验<b>箱列本身</b>（1×1），从箱顶上一格一直空到玩家当前高度。
     *
     * <p><b>教训（2.0.231 实跑）</b>：这里一度改成"箱子周围 ±1 的 3×3 列全空"，结果古城里
     * 8 次到箱列上方有 **6 次**直接判"掉落通道被挡"跳过 —— 1×1 箱列规划时就验过了，旁边 8 列
     * 整整 7 格高不可能都空。落点偏出去的那点误差现在由"落地后贴地走到箱子中心"（{@link #doWalk}）解决，
     * 不需要把整片 3×3 都清空。落点半径由设置「落点容差」（默认 0.5）约束。
     */
    private boolean descentAreaClear() {
        return descentColumnClear();
    }

    /**
     * 找一个可用的起点格：头格必须可通行；被卡在方块里时向上/向下找最近的空位。
     *
     * <p>★2.3.51（用户："起点问题…就按照你说的来"）：**起点除「人能待在这一格」外，还要校验走廊截面**。
     * 诊断实证（2026-09-26 13:37 那城，日志 {@code 2026-09-26-5.log.gz}）：4 个目标共用同一个起点
     * `-464086,-37,-136533`，而它的东西/南北向截面被"正中上方 2 格 滴水石锥"挡住 ——
     * 人站在那儿不动，每个目标都从这同一格开始规划、都以完全相同的理由判死（一个坏起点废掉后半城）。
     * 现在：附近 {@link #START_RELOCATE_DIST} 格内优先挑**三向截面都合格**的格子；
     * 实在没有才退回"只看体积"的旧行为，并且**把这件事写进日志**（不再默默失败）。
     *
     * <p>为什么半径卡这么小：规划出来后那套"起点过时"检查（{@link #STALE_START_DIST}）
     * 会因为起点离人太远而立刻丢弃这条路 —— 换起点只能在人身边换。
     */
    private GridPathPlanner.Cell resolveStart() {
        WorldSpace space = new WorldSpace(mc, LINE_BODY);
        GridPathPlanner.Cell base = startCell();
        if (plannerStartMustBeExact) {
            plannerStartMustBeExact = false;
            System.out.println(logTag + " 服务端校正重规划：强制使用权威身体格 " + fmtCell(base)
                + "（本次跳过起点自愈，禁止回到旧井内坐标）");
            return base;
        }
        GridPathPlanner.Cell firstClear = null;
        GridPathPlanner.Cell valid = null;
        for (GridPathPlanner.Cell c : startCandidates(base)) {
            if (!space.loaded(c) || !space.clear(c)) continue;
            if (firstClear == null) firstClear = c;
            if (valid == null && c.distance(base) <= START_RELOCATE_DIST && sectionsFree(c, waiver(c))) valid = c;
        }
        if (valid != null) {
            if (!valid.equals(base)) {
                System.out.println(logTag + " 起点自愈：原起点 " + fmtCell(base) + " 截面不合格（"
                    + sectionReport(base, waiver(base)) + "）→ 改用 " + fmtCell(valid)
                    + "（" + sectionReport(valid, waiver(valid)) + "）");
            }
            return valid;
        }
        if (firstClear != null) {
            System.out.println(logTag + " 起点自愈：附近 " + START_RELOCATE_DIST + " 格内找不到三向截面都合格的格子 → 仍用 "
                + fmtCell(firstClear) + "（只看体积，规划可能因此失败）：" + sectionReport(firstClear, waiver(firstClear)));
            return firstClear;
        }
        return base;
    }

    /**
     * 起点候选格：原格 → 同柱竖直 ±1..±3（保持旧行为）→ 同层水平 ±1..±2，
     * 整体按"离原格由近到远"排序（同距离时先竖直、再同层），于是 {@code firstClear}
     * 的挑选顺序与旧代码（先上后下、由近到远）完全一致。
     */
    private static List<GridPathPlanner.Cell> startCandidates(GridPathPlanner.Cell base) {
        List<int[]> offs = new ArrayList<>();
        for (int dy = -3; dy <= 3; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    if (Math.sqrt(dx * dx + dy * dy + dz * dz) > 3.0) continue;
                    offs.add(new int[]{dx, dy, dz});
                }
            }
        }
        offs.sort(Comparator
            .comparingDouble((int[] o) -> Math.sqrt(o[0] * o[0] + o[1] * o[1] + o[2] * o[2]))
            .thenComparingInt(o -> (o[0] == 0 && o[2] == 0) ? 0 : 1)   // 先同柱竖直
            .thenComparingInt(o -> o[1] == 0 ? 0 : 1)                  // 再同层水平
            .thenComparingInt(o -> o[1])
            .thenComparingInt(o -> o[0])
            .thenComparingInt(o -> o[2]));
        List<GridPathPlanner.Cell> out = new ArrayList<>(offs.size());
        for (int[] o : offs) out.add(base.add(o[0], o[1], o[2]));
        return out;
    }

    /** 该格三向走廊截面是否都合格（按给定的豁免区判 —— 与规划时用的豁免必须是同一份）。 */
    private boolean sectionsFree(GridPathPlanner.Cell c, FlightCorridor.Waiver w) {
        WorldSpace s = new WorldSpace(mc, plannerCorridor == null ? corridor() : plannerCorridor, w);
        for (FlightCorridor.Axis axis : FlightCorridor.Axis.values()) {
            if (s.corridorBlockedReason(c, axis) != null) return false;
        }
        return true;
    }

    /** 该格三向截面的一行描述（诊断/日志用）。 */
    private String sectionReport(GridPathPlanner.Cell c, FlightCorridor.Waiver w) {
        WorldSpace s = new WorldSpace(mc, plannerCorridor == null ? corridor() : plannerCorridor, w);
        return s.corridorReport(c);
    }

    /**
     * ★2.3.51（用户："起点问题…就按照你说的来"）：**起点自愈** —— 同一格连续
     * {@link #START_RELOCATE_MIN_FAILS} 次规划失败，就换一个「体积合格 + 三向截面合格」的附近格重新规划一次。
     *
     * <p>为什么要"同一格连败两次"才换：单个目标失败常常是**这个目标**的问题（悬停列被挡 / 只能侧向接近），
     * 一失败就换起点会白换。而同一个起点连着废掉多个目标，那才是起点的问题 —— 诊断实证里那 4 个目标
     * 就是被同一个坏起点连着废掉的。
     *
     * @return true = 已换起点并重新开始规划（调用方**不要**跳过目标）
     */
    private boolean tryRelocateStart(String why) {
        if (plannerStart == null || chest == null || exitFlight) return false;
        if (plannerStart.equals(lastFailedStart)) sameStartFails++;
        else {
            lastFailedStart = plannerStart;
            sameStartFails = 1;
        }
        if (sameStartFails < START_RELOCATE_MIN_FAILS) return false;
        // ★注意：候选要按**人所在格**（startCell）量距离，不能只按上一次的 plannerStart 量 ——
        //   否则"上一次起点已经偏了 2 格、这次再偏 2 格"会合出 4 格 > STALE_START_DIST=2.5，
        //   路刚规划出来就被"起点过时"丢掉（白烧一轮，还计一次 staleReplans）。
        GridPathPlanner.Cell now = startCell();
        for (GridPathPlanner.Cell c : startCandidates(now)) {
            if (c.equals(plannerStart)) continue;
            if (c.distance(now) > START_RELOCATE_DIST) continue;   // 列表按距离排序；用 continue 免依赖排序细节
            WorldSpace vol = new WorldSpace(mc, LINE_BODY);
            if (!vol.loaded(c) || !vol.clear(c)) continue;
            FlightCorridor.Waiver w = waiver(c);
            if (!sectionsFree(c, w)) continue;
            GridPathPlanner.Cell from = plannerStart;
            plannerStart = c;
            plannerWaiver = w;
            planner = null;
            plannerResult = null;
            planTicks = 0;
            planLimitRounds = 0;
            lastFailedStart = null;
            sameStartFails = 0;
            System.out.println(logTag + " " + why + " → 起点自愈：" + fmtCell(from) + " 连败 "
                + START_RELOCATE_MIN_FAILS + " 次，改从 " + fmtCell(c) + String.format("（离人 %.1f 格）", c.distance(now))
                + " 重新规划（" + sectionReport(c, w) + "）");
            buildPlanner(exitFlight || entryLanding ? EXIT_PLAN_MAX_NODES : PLAN_MAX_NODES);
            return true;
        }
        System.out.println(logTag + " " + why + " → 起点自愈：附近 " + START_RELOCATE_DIST
            + " 格内找不到「体积 + 三向截面」都合格的格子，不再换起点");
        lastFailedStart = null;
        sameStartFails = 0;
        return false;
    }

    /**
     * ★2.6.120（用户 2026-10-23）：竖井 A* 撞上限后的"线段接力"。
     *
     * <p>把玩家起点和竖井目标连成一条 3D 线段，在当前已经可达的格子里挑
     * **沿线最远**的那一格（容差 {@link #SHAFT_LINE_MAX_PERP}），沿父链取出路径，
     * 先飞到那里；到点后 {@link #beginShaftFallbackReplan(ClientPlayerEntity)}
     * 会保持鞘翅悬停，从新位置重新规划。这样即使一次 50 万节点搜不到井，
     * 也会朝井方向一段段推进，而不是当场收飞/白飞。
     *
     * <p>只对入城落地 / 出城飞行这两种"目标是竖井"的会话生效；开箱的严格
     * VerticalEntryOnly 规则一个字不动。
     *
     * @return true = 已切到线段接力路径（调用方不要再判失败）
     */
    private boolean tryShaftLineFallback(String why) {
        if (!(exitFlight || entryLanding)) return false;
        if (planner == null || hoverGoal == null || plannerStart == null) return false;
        // ★2.6.155（用户 2026-10-25："加诊断"）：**兜底触发时也打一次终点六邻诊断**。
        //   20:34:27 那次 500k 没走完就被兜底打断，`★终点诊断` 一行都没打，事后没法判断
        //   到底是"邻居是石头""走廊不合格"还是"没加载"。以后一进兜底就能看到。
        if (!goalDiagLogged) {
            goalDiagLogged = true;
            long secs = exitPlanStartMs > 0 ? (System.currentTimeMillis() - exitPlanStartMs) / 1000 : -1;
            logCorridorDiagnosis("竖井线段接力触发（" + why + "）：已探 "
                + (plannerResult == null ? "?" : String.valueOf(plannerResult.expanded())) + " 格，用时约 " + secs + " 秒");
            logGoalNeighbourVerdicts(hoverGoal);
        }
        if (shaftFallbackHops >= SHAFT_FALLBACK_MAX_HOPS) {
            System.out.println(logTag + " 竖井线段接力已达上限 " + SHAFT_FALLBACK_MAX_HOPS
                + " 次，仍未能到井 → 按原规则收尾");
            return false;
        }
        GridPathPlanner.Result partial =
            planner.farthestReachableOnSegment(hoverGoal, SHAFT_LINE_MAX_PERP, 3);
        if (partial == null || partial.path().size() < 3) return false;
        GridPathPlanner.Cell end = partial.path().getLast();
        if (end.equals(plannerStart) || end.distance(plannerStart) < 2.0) return false;

        shaftFallbackHops++;
        shaftFallbackPoint = new BlockPos(end.x(), end.y(), end.z());
        System.out.println(logTag + " 竖井规划撞限（" + why + "）→ 线段接力第 "
            + shaftFallbackHops + "/" + SHAFT_FALLBACK_MAX_HOPS + " 跳：选沿线最远可达交点 "
            + fmtCell(end) + "（路径 " + partial.path().size() + " 格，离网格起点 "
            + String.format("%.1f", end.distance(plannerStart)) + " 格）"
            + " → 先飞到这里，到了悬停再规划到竖井 " + fmtCell(hoverGoal));
        // 复用 onPlanFound 的路径/拐点/起飞全链，但用 partial=true 打专属日志、跳过预规划队列。
        onPlanFound(partial.path(), false, true);
        if (!shaftPartialLeg) {
            // onPlanFound 因"起点过时"丢弃了这条路 → 这一跳不算数，下一 tick 从新位置再选。
            // 但onPlanFound 已经把 planner 清掉并要求重算，所以这里仍要 return true，
            // 不能让外层继续走 tryRelocateStart / 判失败。
            shaftFallbackHops--;
            shaftFallbackPoint = null;
            return true;
        }
        return true;
    }

    /**
     * ★2.6.120：线段接力到点 —— 保持鞘翅悬停（不是关鞘/下飞/落地），清掉旧路径后
     * 从当前位置重新规划到竖井。PLAN 相位本身每 tick 真悬停（见 doPlan）。
     */
    private void beginShaftFallbackReplan(ClientPlayerEntity p) {
        if (waypoints == null || waypoints.isEmpty()) return;
        Vec3d point = waypoints.get(waypoints.size() - 1);
        System.out.println(String.format(logTag
            + " 已到竖井线段交点 %.2f,%.2f,%.2f（第 %d/%d 跳）→ 保持鞘翅悬停，"
            + "从这一格重新规划到竖井", point.x, point.y, point.z,
            shaftFallbackHops, SHAFT_FALLBACK_MAX_HOPS));
        shaftPartialLeg = false;
        shaftFallbackPoint = null;
        releaseDropState();
        engine.dirFly = false;
        engine.hoverFreeze = true;
        releaseKeys();
        zeroHorizontalVelocity();
        if (p != null) p.setPitch(0.0f);
        phase = Phase.PLAN;
    }

    /** ★2.6.123：终点六邻诊断只打一次（每次 startPlan 复位）。 */
    private boolean goalDiagLogged = false;

    /**
     * ★2.6.123（用户 2026-10-23 原话："大段空间空着怎么进不去？"）：
     * 把**终点格 + 六个邻格**的每条判据逐项打出来，一眼看清"最后一步"被哪条否掉：
     * 加载 / 体积是否空 / 单轴边 / 走廊（豁免后是否放行）。
     * 只打日志，**不改任何判定**。
     */
    private void logGoalNeighbourVerdicts(GridPathPlanner.Cell goal) {
        if (goal == null || mc.world == null) return;
        GridPathPlanner.Space sp = new WorldSpace(mc, plannerCorridor, plannerWaiver);
        System.out.println(logTag + " ★终点诊断 " + fmtCell(goal) + "：加载=" + sp.loaded(goal)
            + "  体积空=" + sp.clear(goal)
            + "  （走到这里说明：从起点能到的所有格都探完了，终点仍没进）");
        GridPathPlanner.Cell[] nb = {goal.add(1, 0, 0), goal.add(-1, 0, 0), goal.add(0, 1, 0),
            goal.add(0, -1, 0), goal.add(0, 0, 1), goal.add(0, 0, -1)};
        String[] nm = {"+X", "-X", "+Y", "-Y", "+Z", "-Z"};
        for (int i = 0; i < nb.length; i++) {
            GridPathPlanner.Cell n = nb[i];
            boolean loaded = sp.loaded(n);
            boolean clear = loaded && sp.clear(n);
            boolean edge = clear && sp.edgeClear(n, goal);
            boolean corridor = edge && sp.corridorClear(n, goal);
            System.out.println(logTag + "   " + nm[i] + " 邻格 " + fmtCell(n)
                + "：加载=" + loaded + " 体积空=" + clear + " 单轴边=" + edge
                + " 走廊(含豁免)=" + corridor + (corridor ? "  ✅这一步合法" : "  ❌这一步被否"));
        }
    }

    private void startPlan() {
        GridPathPlanner.turnPenalty = turnPenalty.get();   // 「若无必要尽量少拐弯」：拐弯代价可调
        GridPathPlanner.heuristicWeight = heuristicWeight.get();   // ★朝终点冲的强度（长航段靠它才快）
        GridPathPlanner.Cell start = resolveStart();
        plannerStart = start;
        goalDiagLogged = false;   // ★2.6.123：新一次规划 = 允许再打一次终点六邻诊断
        // ★2.6.122（用户 2026-10-23）：出城最后一段、人已在井边（≤20 格）→ **不规划**，
        //   直接一条直线飞到列心，再由"停稳 → 竖直下降"接手（18:47 那局 8 格的路白烧 30 万节点）。
        if (exitFlight && exitDirectApproach && exitShaftGoalCell != null) {
            waypoints = new ArrayList<>();
            waypoints.add(new Vec3d(exitShaftGoalCell.x() + 0.5,
                exitShaftGoalCell.y() + 0.5, exitShaftGoalCell.z() + 0.5));
            wpIdx = 0;
            hoverGoal = exitShaftGoalCell;
            exitGoal = exitShaftGoalCell;
            planner = null;
            plannerResult = null;
            double d = mc.player == null ? -1 : Math.hypot(mc.player.getX() - (exitShaftGoalCell.x() + 0.5),
                mc.player.getZ() - (exitShaftGoalCell.z() + 0.5));
            System.out.println(logTag + " 出城：离竖井列 " + String.format("%.1f", d)
                + " 格 → **最后一段不规划**，直线飞过去（到了再停稳竖直下降）");
            beginTakeoff("出城最后一段：直线飞向竖井");
            return;
        }
        // ★2.6.120：新起一轮搜索 = 新路径，旧“线段接力段”标记作废（接力成功/撞限后会重新置位）。
        shaftPartialLeg = false;
        shaftFallbackPoint = null;
        GridPathPlanner.Cell hover;
        // ★2.6.131：入城落地段已改用「直线平飞 + 竖直下降」，不再进规划器。
        if (entryLanding) {
            if (exitGoal == null) {
                System.out.println(logTag + " 入城落地段：没有目标格 → 放弃飞行，交回「古城飞行」");
                finishExitFlight(0, 0);
                return;
            }
            hoverGoal = exitGoal;
            planner = null;
            plannerResult = null;
            // ★2.6.135（实跑 16:57:15「飞行路径为空 → 重规划 6 次」：这一步只置了 phase=FLY、
            //   没给 waypoints，doFly 第一句判空就把人钉死在原地）：给一个**单点路径**当"航路标记"，
            //   真正的飞行由 doFly 顶部的 doEntryLandingDirect 接管（它不读 waypoints）。
            waypoints = new ArrayList<>();
            waypoints.add(new Vec3d(exitGoal.x() + 0.5, exitGoal.y() + 0.5, exitGoal.z() + 0.5));
            wpIdx = 0;
            legPath = null;
            phase = Phase.FLY;
            System.out.println(logTag + " 入城落地段：**不规划**，直接直线平飞到竖井列 "
                + exitGoal.x() + "," + exitGoal.z() + " 正上方（y=" + exitGoal.y() + "）再竖直下降");
            return;
        }
        if (exitFlight) {
            // ★2.3.13：出城飞行段 —— 目标格由「古城飞行」挑好（不套箱子那套校验），直接拿来规划
            hover = exitGoal;
            if (hover == null) {
                System.out.println(logTag + " 出城飞行段：没有目标格 → 放弃飞行，就地挖上去");
                finishExitFlight(0, 0);
                return;
            }
        } else {
            hover = hoverCell(chest);
            if (hover == null) {
                if (hoverUnloaded) {
                    // 区块没加载只是"暂时看不到"，靠近后会加载 → 可重试，不算结构性跳过
                    targetFailed("箱列悬停格所在区块尚未加载（靠近后重试）");
                    return;
                }
                skipUnreachable("正上方存在遮挡：" + (hoverBlockReason == null ? "自然掉落通道不完整" : hoverBlockReason));
                return;
            }
        }
        hoverGoal = hover;
        plannerCorridor = corridor();
        plannerWaiver = waiver(start);
        String goalName = entryLanding ? "入城落地目标格 " : (exitFlight ? "出城目标格 " : "悬停格 ");
        System.out.println(logTag + " " + corridorState() + "；终点=" + goalName
            + fmtCell(hover) + (exitFlight || entryLanding ? "" : "（严格从正上方进入）")
            + "；自 " + fmtCell(start) + " 起规划");
        planLimitRounds = 0;                 // 新搜索：把"节点超限再加一轮"的额度重置
        // ★2.3.16：出城飞行段用**小预算**（2 万节点）——它没有"这一箱必须开"的语义，
        //   够不到就该立刻收飞交给「古城飞行」，不能像开箱那样烧 20 万/100 万节点让人干等。
        // ★2.6.111：入城落地段同出城，走放宽后的 10 万起（A* 从巡航高度下到地表，节点比城内一程多）。
        buildPlanner(exitFlight || entryLanding ? EXIT_PLAN_MAX_NODES : PLAN_MAX_NODES);
        plannerResult = null;
        planTicks = 0;
    }

    /**
     * 建/重建搜索器：同一套起点、终点、走廊、豁免与竖直边界，只有节点上限可变。
     *
     * <p>★2026-09-24 抽出来是为了"节点超限再加一轮"：{@code GridPathPlanner} 的节点上限是构造参数，
     * 撞上限后只能重建一个上限更大的继续算（起点/终点/规则完全不变）。
     */
    private void buildPlanner(int maxNodes) {
        int bottom = Math.max(mc.world.getBottomY(), chest.getY() - 48);
        int top = Math.min(mc.world.getTopYInclusive(), chest.getY() + 96);
        if (entryLanding) {
            // ★2.6.111：入城落地是从城外巡航高度（实测 369~500，可能高于世界顶 319）一路下到地表。
            //   ① 竖直边界必须把起点包进来；
            //   ② WorldSpace.loaded() 会把 >319 判成"未加载"，所以下面用 entryLandingSpace()
            //      只按区块加载判断（体积/走廊仍全部走 WorldSpace，判据一个字没改）。
            int startY = plannerStart != null ? plannerStart.y() : (int) Math.floor(headY());
            bottom = Math.max(mc.world.getBottomY(), Math.min(bottom, startY - 16));
            top = Math.max(top, startY + 16);
        }
        if (exitFlight) {
            // ★2.6.113（用户 2026-10-22 原话："竖井这一列有巨大的空腔，上面巨大的四个方向全都是空的，
            //   就不能把上面那么大一列空的加进去吗？下面找不到上面还找不到吗？"）：
            //   出城段**把整根竖井一直到世界顶都算进搜索范围**。原来是 chest.y+96，
            //   井口在地表（这局 133）直接被边界切掉 → A* 永远看不到"从井口那一头下来"这条路，
            //   只能死磕井底那间小屋子；现在上面那一大列空的也纳进来了。
            //   代价：搜索范围变大，同样节点数铺得浅一些（但井列整柱是豁免的，两头都能进）。
            top = mc.world.getTopYInclusive();
        }
        if (exitFlight || entryLanding) {
            // ★2.3.13：出城目标不是箱子 —— 不套 VerticalEntryOnly（"只允许从正上方竖直掉进箱子"是箱子的规则），
            //   其余（体积、走廊净空、单轴步、竖直边界）全部与开箱一模一样。
            // ★2.6.111：入城落地的目标也不是箱子，同一条开阔飞行规则。
            GridPathPlanner.Space base = entryLanding
                ? entryLandingSpace()
                : new WorldSpace(mc, plannerCorridor, plannerWaiver);
            // ★2.6.117：回退重规划时禁用旧路前半段（终点前 6 格除外，否则终点永远进不去）。
            GridPathPlanner.Space space = (rerouteBlocked != null && !rerouteBlocked.isEmpty())
                ? new ForbiddenSpace(base, rerouteBlocked)
                : base;
            rerouteBlocked = null;   // 一次性：只作用于这一次规划
            planner = new GridPathPlanner(
                space,
                plannerStart, List.of(hoverGoal), maxNodes, PLAN_RANGE, bottom, top);
            return;
        }
        // 终点入边只允许竖直（从正上方下来）：只能从侧面接近的箱子直接判不可达 → 跳过。
        planner = new GridPathPlanner(
            new VerticalEntryOnly(new WorldSpace(mc, plannerCorridor, plannerWaiver), hoverGoal),
            plannerStart, List.of(hoverGoal), maxNodes, PLAN_RANGE, bottom, top);
    }

    /**
     * ★2.6.111：入城落地专用的规划空间 —— 只把「世界顶以上也算已加载」这一个判据放开，
     * 体积净空 / 单轴步 / 走廊截面 / 豁免全部原样透传 {@link WorldSpace}。
     *
     * <p>为什么需要：入城巡航高度可到 y=369~500，而 {@code WorldSpace.loaded()} 的
     * {@code cell.y() + bodyHeight > world.getTopYInclusive()} 会把起点直接判成"未加载"，
     * 规划器一格都搜不动。城外上空服务端允许飞，区块本身是加载的，所以这里只看区块加载。
     */
    private GridPathPlanner.Space entryLandingSpace() {
        final WorldSpace raw = new WorldSpace(mc, plannerCorridor, plannerWaiver);
        return new GridPathPlanner.Space() {
            @Override public boolean loaded(GridPathPlanner.Cell cell) {
                if (mc.world == null) return false;
                if (cell.y() < mc.world.getBottomY()) return false;
                return mc.world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4);
            }
            @Override public boolean clear(GridPathPlanner.Cell cell) { return raw.clear(cell); }
            @Override public boolean edgeClear(GridPathPlanner.Cell from, GridPathPlanner.Cell to) {
                return raw.edgeClear(from, to);
            }
            @Override public boolean corridorClear(GridPathPlanner.Cell from, GridPathPlanner.Cell to) {
                return raw.corridorClear(from, to);
            }
        };
    }


    private static String fmtCell(GridPathPlanner.Cell c) {
        return c.x() + "," + c.y() + "," + c.z();
    }

    /**
     * 终点只允许「从正上方竖直进入」的空间包装。
     *
     * <p>用户规则：只能从箱子正上方竖直掉落到箱顶；<b>必须从侧面接近的箱子直接跳过</b>。
     * 所以除终点格以外的一切判定（体积、走廊净空、单轴步）全部透传给底层 {@link WorldSpace}，
     * 唯独把「水平方向进入终点格」的边判死 —— 需要侧向接近的箱子于是拿不到路径，如实跳过。
     */
    private static final class VerticalEntryOnly implements GridPathPlanner.Space {
        private final GridPathPlanner.Space base;
        private final GridPathPlanner.Cell goal;

        VerticalEntryOnly(GridPathPlanner.Space base, GridPathPlanner.Cell goal) {
            this.base = base;
            this.goal = goal;
        }

        @Override public boolean loaded(GridPathPlanner.Cell cell) { return base.loaded(cell); }
        @Override public boolean clear(GridPathPlanner.Cell cell) { return base.clear(cell); }
        @Override public boolean edgeClear(GridPathPlanner.Cell from, GridPathPlanner.Cell to) {
            return base.edgeClear(from, to);
        }
        @Override public boolean corridorClear(GridPathPlanner.Cell from, GridPathPlanner.Cell to) {
            return base.corridorClear(from, to);
        }
        @Override public boolean goalEntryAllowed(GridPathPlanner.Cell entry, GridPathPlanner.Cell from) {
            if (!entry.equals(goal)) return true;
            // 只认「从终点正上方那一格往下走一步」——从侧面、甚至从下面爬进终点都不算「从天而降」。
            return from.x() == goal.x() && from.z() == goal.z() && from.y() == goal.y() + 1;
        }
        // ★2.6.217（用户 2026-10-30）：**启用"不许从箱子正面进入"**，但只认箱子真正的正面 ——
        //   箱子方块状态里的 FACING 就是正面（锁扣）所在的那一面；玩家从那一面走过来时，
        //   这一步的方向 = FACING 的反方向。侧/背进入、正上方竖直进入都不算，允许通行。
        private boolean frontLogged;
        private net.minecraft.util.math.Direction chestFront() {
            try {
                var mc = net.minecraft.client.MinecraftClient.getInstance();
                if (mc.world == null) return null;
                // 悬停格 = 箱顶 +3，所以箱子本身在 goal.y - 3
                var pos = new net.minecraft.util.math.BlockPos(goal.x(), goal.y() - 3, goal.z());
                var st = mc.world.getBlockState(pos);
                // ★2.6.251（用户 2026-11-04）：**把"朝向读没读到"打出来** —— 这条规则以前读不到就
                //   静默放行（return null），实跑里出现过"又从正面开箱"，日志里一点线索都没有。
                boolean hasFacing = st.contains(net.minecraft.state.property.Properties.HORIZONTAL_FACING);
                net.minecraft.util.math.Direction f = hasFacing
                    ? st.get(net.minecraft.state.property.Properties.HORIZONTAL_FACING) : null;
                if (!frontLogged) {
                    frontLogged = true;
                    System.out.println("[正面校验] 箱子格=" + pos.toShortString()
                        + " 读到方块=" + st.getBlock()
                        + " 朝向=" + (f == null ? "**读不到 → 规则静默放行**" : String.valueOf(f))
                        + " 悬停格=" + goal.x() + "," + goal.y() + "," + goal.z());
                }
                return f;
            } catch (Throwable t) { return null; }
        }
        @Override public boolean guardedColumn(GridPathPlanner.Cell cell) {
            return cell.x() == goal.x() && cell.z() == goal.z() && cell.y() >= goal.y();
        }
        @Override public boolean frontEntry(GridPathPlanner.Cell from, GridPathPlanner.Cell to) {
            var f = chestFront();
            int dx = Integer.signum(to.x() - from.x());
            int dz = Integer.signum(to.z() - from.z());
            if (f == null) {
                System.out.println("[正面校验] 朝向读不到 → 这一步**放行**（from="
                    + from.x() + "," + from.y() + "," + from.z()
                    + " → to=" + to.x() + "," + to.y() + "," + to.z()
                    + " 方向 dx=" + dx + " dz=" + dz + "）");
                return false;
            }
            var approach = f.getOpposite();   // 从正面走来时的移动方向
            boolean hit = approach.getOffsetX() == dx && approach.getOffsetZ() == dz;
            System.out.println("[正面校验] 进入受保护列 "
                + from.x() + "," + from.y() + "," + from.z()
                + " → " + to.x() + "," + to.y() + "," + to.z()
                + " 方向 dx=" + dx + " dz=" + dz + " 箱子朝向=" + String.valueOf(f) + " → 正面进入=" + hit);
            return hit;
        }

    }

    /** 规划失败时把「是严格净空没路」还是「真的被封死」讲清楚（含具体方块名）。 */
    private void logCorridorDiagnosis(String why) {
        if (chest == null) return;
        FlightCorridor corridor = plannerCorridor == null ? corridor() : plannerCorridor;
        GridPathPlanner.Cell start = plannerStart == null ? resolveStart() : plannerStart;
        WorldSpace space = new WorldSpace(mc, corridor, waiver(start));
        System.out.println(logTag + " 规划失败诊断（" + why + "）：" + corridorState());
        System.out.println(logTag + "   起点 " + fmtCell(start) + " 三向截面：" + space.corridorReport(start));
        String channel = chestChannelBlocked(chest);
        // ★2.6.39：措辞对齐新终点（箱上悬停线格，★2.6.41 起 = chest.y+3）：这里打印的是**宽松掉落判据**的通道状态
        //   （chestChannelBlocked = chest+1..悬停列高，passableForDrop）；真正的规划路径要走
        //   下降段 chest+悬停线格+1..+悬停列高的**严格判据**（已在 hoverCell 预验，没过的话根本不会走到这里）。
        System.out.println(logTag + "   终点=箱上悬停线格 " + (hoverGoal == null ? "（未取到）" : fmtCell(hoverGoal))
            + "，只允许竖直进入；箱列通道（宽松判据）："
            + (channel == null ? "chest+1~+" + hoverHeight.get() + " 通畅" : channel));
        System.out.println(logTag + "   提示：严格规则要求沿线「侧向±" + corridor.lateral() + "、上" + corridor.up()
            + "、下" + corridor.down() + "」通畅，且终点只能从正上方竖直进入（箱上悬停线格）；"
            + "需要侧向接近或上方被遮挡的箱子一律跳过（可调「航段走廊」净空值）。");
    }

    /**
     * ★2.6.136（用户 2026-10-24 原话："我原本的是告诉你规划有更简单的方式！简单到不需要使用古城内的
     * 平飞系统那样的复杂规划！你给我曲解成不规划直接飞是什么意思？！"）：
     * **入城落地段要"规划"，但用简单规划——直线 + 抬高一层重规划。**
     *
     * <p>2.6.135 我把 A\* 整块删了，改成"横飞 + 临时抬 8 tick"。结果日志证明：横飞到位（偏移 0.01），
     * 关鞘后却**卡死在 y=188 不动**（`vy=-0.078` 卡了 270 tick）——因为没有路径、也没有落地段的状态机。
     *
     * <p>现在恢复规划，但换成一条**简单的直线规划器**（{@link #planEntryStraight}）：
     * <ul>
     *   <li>起点 → 竖井列顶端上方那一格，**一条水平直线**；</li>
     *   <li>这条直线（脚/头两格、每格采样）撞到方块 → **把整条线抬高一格，重新检查**（上限
     *       {@link #ENTRY_CLIMB_MAX} 格）；抬到畅通就是本次的路径；</li>
     *   <li>不用城内那套走廊（侧向±2/上2/下1）、不用竖井豁免表、不搜节点——撞了就抬，抬通就飞。</li>
     * </ul>
     * 飞行仍走本方法的状态机；落地收尾（关鞘 → 静止 8 tick → 踩实地收工）在 {@link #doFly} 的入口分支。
     */
    private void doEntryLandingDirect(ClientPlayerEntity p) {
        if (chest == null) { releaseKeys(); return; }
        // ★2.6.136：关鞘之后 —— 走"静止 8 tick → 自由落体 → 踩实地收工"，**不再回头去起飞**。
        //   2.6.135 这里少了这一段，关鞘后每 tick 都掉进"未滑翔 → takeoff.tick"，而 takeoff 没 arm 只会打
        //   `本 tick 不起飞：armed=false`，人卡在 y=188 不动 270 tick 就是这么来的。
        if (entrySettling && !p.isGliding()) {
            entrySettleTicks++;
            p.setVelocity(0.0, 0.0, 0.0);
            releaseKeys();
            if (entrySettleTicks >= ENTRY_SETTLE_TICKS) {
                entrySettling = false;
                System.out.println(String.format(logTag
                    + " 入城落地段：稳住完毕（%d tick）→ 放开落最后一段（脚 y=%.2f）", entrySettleTicks, p.getY()));
            } else if (entrySettleTicks % 4 == 1) {
                System.out.println(String.format(logTag
                    + " 入城落地段：已关鞘，静止稳住 %d/%d tick（脚 y=%.2f）",
                    entrySettleTicks, ENTRY_SETTLE_TICKS, p.getY()));
            }
            return;
        }
        if (!p.isGliding()) {
            if (p.isOnGround()) { finishEntryLanding(p, "已落到竖井列顶端方块", true); return; }
            // ★2.6.153（用户 2026-10-25："降落的时候，你最后一段切完甲垂直下落的时候，需要放落地水，
            //   现在的版本不知道为什么不放"）：**入城落地段的自由落体也走落地水**。
            //   以前 `descentMlgTick` 只挂在「古城飞行」的下挖流程里（AncientCityFly 那边），
            //   而关鞘以后这段落体归本方法管 —— 于是这一摔从来没人放水（日志 17:12:31 y=126 −5.4）。
            if (ENTRY_MLG.descentMlgTick(mc, p)) {
                releaseKeys();
                return;
            }
            // 落体途中：压住横速，别漂出列心（18:59 那次从 0.01 漂到 8.64 格）
            zeroHorizontalVelocity();
            return;
        }
        // ★2.6.137：没滑翔→起飞；滑翔了→按 A→C→D→B 这条折线飞。
        // ★2.6.148：折线只在"同一座城的同一个竖井列"里有效 —— D 对不上当前目标列就地作废重算
        //   （11:46:57 那次就是拿着上一座城的 D 往西飞了 2.3 km）。
        if (entryRoute != null && (entryRoute.dx() != chest.getX() || entryRoute.dz() != chest.getZ())) {
            System.out.println(String.format(logTag
                + " 入城落地段：折线 D 点 %d,%d 与当前竖井列 %d,%d 不符 → 作废重算（换城了）",
                entryRoute.dx(), entryRoute.dz(), chest.getX(), chest.getZ()));
            entryRoute = null;
            entryDirectTicks = 0;
        }
        if (entryRoute == null && !planEntryRoute(p)) {
            System.out.println(logTag + " 入城落地段：折线规划失败（抬到 y=" + (p.getBlockY() + ENTRY_FLAT_MAX)
                + " 仍被挡）→ 交回「古城飞行」兜底");
            finishExitFlight(999, 999);
            return;
        }
        int cx = entryRoute.cx(), cy = entryRoute.cy(), cz = entryRoute.cz();
        int dxT = entryRoute.dx(), dzT = entryRoute.dz();
        double hv = Math.hypot(p.getVelocity().x, p.getVelocity().z);

        // ② C → D：同高度平飞（CD 同 Y），到 D 列心且停稳 →
        //    ★2.6.137：**不再急着关鞘**。D 正下方到 B 这段是竖井列，直接竖直往下飞（pitch 90），
        //    落到 chest（B 上方那一格）就收工。这样既不会"关鞘卡在半山腰"，也省掉一次落地。
        // ★2.6.138（用户 2026-10-24："飞到那里就卡着了，然后又莫名其妙起飞弹开落地走过去"）：
        //   实跑 21:01:14 证明旧写法是**假收工** —— 到 D 列心（脚还悬在 y=185.4）就 finishEntryLanding，
        //   D→B 那段竖直下降根本没走；随后"未落地"交回 ElytraFlight → 落地水 → 落到 y=152 →
        //   ENTER_DIG 目标在 y=184 → 男中音从 155 往回走 = 用户看到的"起飞弹开落地走过去"。
        //   现在：**必须先把 D→B 走完**（脚 y ≤ chest.y + 1 才算到），收工时 landed 一律 true。
        double tdx = dxT + 0.5 - p.getX(), tdz = dzT + 0.5 - p.getZ();
        double horiz = Math.hypot(tdx, tdz);
        // ★2.6.155（20:31:52 实跑铁证："已到 D 列心且落到 B 上方（脚 y=142.27 / 目标 y=44）→ 收工"，
        //   差 98 格都算到了）：**判据符号写反了** —— B 在脚下时 `chest.getY() - p.getY()` 是负数，
        //   `>0.8` 永远不成立，于是"竖直下降"那段是死代码，人直接被丢在 142 格自由落体（还吃摔伤、
        //   落地水也来不及）。现在改成"玩家比目标高多少"，正数 = 还要下降。
        double dyDown = p.getY() - chest.getY();
        boolean overColumn = horiz <= ENTRY_HOLD_ALIGN;
        boolean nearColumn = horiz <= FINE_APPROACH_DIST;
        // ② D → B：到列心后竖直下降到 chest（= B 上方那一格），**这一步没走完绝不收工**
        if (overColumn && dyDown > 0.8) {
            entryCDStall = 0;
            aimFly(p.getYaw(), 90.0f);
            engine.dirFly = true;
            engine.dirSpeed = 0.45;
            if (entryDirectTicks++ % 20 == 0) {
                System.out.println(String.format(logTag
                    + " 入城落地段（D→B 竖直下降）：脚 y=%.2f → 目标 y=%d，还差 %.0f 格",
                    p.getY(), chest.getY(), dyDown));
            }
            return;
        }
        // ③ 到列心 + 到达高度 → 先关鞘稳住，真正踩地后才收工。不能在空中把“到点”当成“落地”。
        if (overColumn && dyDown <= 0.8) {
            entryCDStall = 0;
            if (p.isOnGround()) {
                finishEntryLanding(p, "已落到竖井列顶端方块", true);
                return;
            }
            System.out.println(String.format(logTag
                + " 入城落地段：已到 D 列心且进入 B 上方安全层（脚 y=%.2f / 目标 y=%d / 水平速度 %.3f）"
                + " → 关鞘稳住，落地后再收工",
                p.getY(), chest.getY(), hv));
            releaseKeys();
            engine.dirFly = false;
            engine.hoverFreeze = false;
            zeroHorizontalVelocity();
            if (p.isGliding()) p.stopGliding();
            entrySettling = true;
            entrySettleTicks = 0;
            return;
        }
        // 近目标时不能再把“水平没有继续缩小”当成撞墙抬升。历史上每次 21 tick 停滞都在这里
        // 把 C 抬到目标上方十几格，随后又下降，形成旋转和上下飞。
        if (nearColumn) {
            entryCDStall = 0;
            entryCDBest = Math.min(entryCDBest, horiz);
            // 对位期间掉到目标层附近时先补回一点安全高度，避免横移过程中擦到井沿。
            if (!entryNearAltitudeRecovering && p.getY() < chest.getY() + 2.5) {
                entryNearAltitudeRecovering = true;
            }
            if (entryNearAltitudeRecovering) {
                if (p.getY() >= chest.getY() + 5.0) {
                    entryNearAltitudeRecovering = false;
                } else {
                    aimFly(p.getYaw(), -90.0f);
                    engine.dirFly = true;
                    engine.dirSpeed = 0.45;
                    if (entryDirectTicks++ % 20 == 0) {
                        System.out.println(String.format(logTag
                            + " 入城落地段（近列保高）：脚 y=%.2f，目标 y=%d，距列心 %.2f 格 → 补到安全高度",
                            p.getY(), chest.getY(), horiz));
                    }
                    return;
                }
            }
            // 近距离按单轴对位：一次只修 X 或 Z，速度不超过剩余误差的一半。
            double adx = Math.abs(tdx), adz = Math.abs(tdz);
            float axisYaw;
            double axisError;
            if (adx >= adz) {
                axisYaw = tdx >= 0.0 ? -90.0f : 90.0f;
                axisError = adx;
            } else {
                axisYaw = tdz >= 0.0 ? 0.0f : 180.0f;
                axisError = adz;
            }
            double speed = Math.min(FINE_APPROACH_SPEED, Math.max(0.04, axisError * 0.5));
            aimFly(axisYaw, 0.0f);
            engine.dirFly = true;
            engine.dirSpeed = speed;
            if (entryDirectTicks++ % 20 == 0) {
                System.out.println(String.format(logTag
                    + " 入城落地段（近列单轴对位）：距 D %.2f 格（dx=%.2f dz=%.2f），脚 y=%.2f，步长 %.2f",
                    horiz, tdx, tdz, p.getY(), speed));
            }
            return;
        }
        // ① A → C：只有离目标列较远时才维护 C 高度。使用 2 格回差，达到一次后不会在阈值上逐拍互翻。
        if (p.getY() >= cy - 0.6) {
            entryClimbedToC = true;
        } else if (entryClimbedToC && p.getY() < cy - 2.0) {
            entryClimbedToC = false;
        }
        if (!entryClimbedToC && p.getY() < cy - 0.6) {
            aimFly(p.getYaw(), -90.0f);
            engine.dirFly = true;
            engine.dirSpeed = 0.5;
            return;
        }
        // ④ 同高度平飞（pitch 0）：近处亚格级，远处全速
        // ★2.6.159（09:17:12–14 实跑：C→D 撞墙卡死 5 秒、偏移一直 4.20、每秒 −2.9 掉血、烧三个图腾，
        //   代码只会继续以 1.20 顶着墙推）：**平飞没进展 20 拍 → 抬高一层重新规划**。
        if (horiz < entryCDBest - 0.05) {
            entryCDBest = horiz;
            entryCDStall = 0;
        } else if (++entryCDStall > 20) {
            entryLiftFloor = Math.max(entryLiftFloor + 1, (cy - p.getBlockY()) + 1);
            System.out.println(String.format(logTag
                + " 入城落地段（C→D 平飞）：离 D 列心 %.1f 格卡了 %d 拍（前方有阻挡）→ **抬高到 y≥%d 重新规划**",
                horiz, entryCDStall, p.getBlockY() + entryLiftFloor));
            entryCDStall = 0;
            entryCDBest = Double.MAX_VALUE;
            entryRoute = null;      // 作废 → 下一拍按更高的层重新算
            entryDirectTicks = 0;
            return;
        }
        float yaw = (float) Math.toDegrees(Math.atan2(-tdx, tdz));
        // ★2.6.138：末段收速 —— 实跑"离 D 列心 1.8 格卡了 8 秒"就是 3 格内还按 0.85~0.92 冲，
        //   一冲就过头、再往回摆。这里 ≤3 格统一压到 0.2，≤1 格 0.15。
        double speed = horiz <= 1.0 ? Math.min(0.15, Math.max(0.06, horiz * 0.5))
            : (horiz <= 3.0 ? 0.2 : Math.min(1.2, Math.max(0.35, horiz * 0.5)));
        aimFly(yaw, 0.0f);
        engine.dirFly = true;
        engine.dirSpeed = speed;
        if (entryDirectTicks++ % 40 == 0) {
            System.out.println(String.format(logTag
                + " 入城落地段（C→D 平飞）：离 D 列心 %.1f 格，脚 y=%.2f，目标层 y=%d，水平速度 %.2f，本拍步长 %.2f",
                horiz, p.getY(), cy, hv, speed));
        }
    }

    /** ★2.6.137：入城落地的三折点（null = 还没规划/需要重规划）。 */
    private EntryRoute entryRoute = null;
    /** ★2.6.137：C→D 平飞时最多找多少层（找不到就交回兜底）。 */
    private static final int ENTRY_FLAT_MAX = 256;
    /** ★2.6.156：已经爬到过 C（A→C 只走一次，防止和 D→B 在 cy-0.6 这条线上每拍对打）。 */
    private boolean entryClimbedToC = false;
    /** 近列保高使用 2.5→5 格回差，避免在阈值上来回切换。 */
    private boolean entryNearAltitudeRecovering = false;
    /** ★2.6.159：C→D 平飞的"最好进度 / 停滞拍数 / 下一次规划的最低抬高"（撞墙就抬高层重规划）。 */
    private double entryCDBest = Double.MAX_VALUE;
    private int entryCDStall = 0;
    private int entryLiftFloor = 0;
    /** ★2.6.165：出城收工时"人不在井列"的重规划次数（最多 3 次，防止来回打转）。 */
    private int exitWrongColumnFinishes = 0;

    /**
     * ★2.6.137（用户 2026-10-24 原话："就三步：A（玩家点）、B（竖井最高格）、C（拐点1，与玩家同 XZ）、
     * D（拐点2，与竖井同 XZ），CD 同 Y，而且中间没有方块遮挡。玩家由 A 到 C，C 到 D，D 下到 B，不就完了？"）
     * —— **入城落地就是 A→C→D→B 这条折线**。
     *
     * <pre>
     *   A = 玩家当前位置
     *   B = 竖井顶端方块（chest = 它正上方那一格，D 就落在这里）
     *   C = (A.x, A.z) 垂直爬到的高度
     *   D = (B.x, B.z, C.y)   ← CD 同 Y
     *   但求：C→D 这条水平线上"脚格 + 头格"全程没有带碰撞的方块
     * </pre>
     */
    private record EntryRoute(int cx, int cy, int cz, int dx, int dy, int dz) {}

    /**
     * ★2.6.137：按 A→C→D→B 算出这条折线：
     * <ol>
     *   <li>先检查**当前高度**的 A→(B.x,B.z) 这条水平线通不通；</li>
     *   <li>不通就把高度一格一格往上抬（上限 {@link #ENTRY_FLAT_MAX}），找到第一条通的；</li>
     *   <li>C = (A.x, A.z, 该高度)、D = (B.x, B.z, 该高度) —— **CD 同 Y**；</li>
     *   <li>检查 D 正下方到 B 这一段有没有遮挡（有就继续抬）。</li>
     * </ol>
     * 不再有"抬高 24 格仍被挡就交回兜底"这种事：找不到才交回。
     */
    private boolean planEntryRoute(ClientPlayerEntity p) {
        if (chest == null || mc.world == null) return false;
        int x0 = p.getBlockX(), z0 = p.getBlockZ();
        int x1 = chest.getX(), z1 = chest.getZ();
        int startY = p.getBlockY();
        double dist = Math.hypot(x1 - x0, z1 - z0);
        int steps = Math.max(1, (int) Math.ceil(dist));
        // ★2.6.159：从 entryLiftFloor 起找（撞墙后下一次规划直接抬到更高层，不会又选回同一层）
        for (int lift = entryLiftFloor; lift <= ENTRY_FLAT_MAX; lift++) {
            int y = startY + lift;
            if (!lineClear(x0, z0, x1, z1, y, steps)) continue;      // C→D 必须全通
            if (!columnClearDown(x1, z1, y, chest.getY())) continue;  // D→B 落下这一列也要通
            entryRoute = new EntryRoute(x0, y, z0, x1, y, z1);
            entryClimbedToC = false;   // ★2.6.156：新折线 → "爬到过 C" 的闩锁清零
            System.out.println(String.format(logTag
                + " 入城落地段：**折线规划**完成 A(%d,%d,%d) → C(%d,%d,%d) → D(%d,%d,%d) → B(%d,%d,%d)"
                + "（CD 同 y=%d，水平 %.0f 格、抬高 %d 格；只查脚/头两格，不用城内走廊）",
                x0, startY, z0, x0, y, z0, x1, y, z1, x1, chest.getY(), z1, y, dist, lift));
            return true;
        }
        return false;
    }

    /** ★2.6.137/2.6.140：一条水平线路上，脚格 + 头格是否全程无碰撞（端点也算）。 */
    /**
     * ★2.6.151/2.6.152：「玩家当前位置 → 当前拐点」这条**就地直线**（画面上那条洋红线）通不通。
     *
     * <p>判据只看**身体两格**（脚、头）有没有碰撞箱 —— 不能用 {@link #lineClear}：那条是给"对准列心"用的，
     * 会连左右邻格一起要求空，而一格宽的走廊里左右就是墙，用它会把正常走廊全判成"挡住"。
     */
    private boolean straightToCornerBlocked(ClientPlayerEntity p, Vec3d corner) {
        if (mc.world == null) return false;
        int px = p.getBlockX(), py = p.getBlockY(), pz = p.getBlockZ();
        int cx = (int) Math.floor(corner.x), cy = (int) Math.floor(corner.y), cz = (int) Math.floor(corner.z);
        if (px == cx && py == cy && pz == cz) return false;
        return !bodyClear(px, py, pz, cx, cy, cz);
    }

    /**
     * ★2.6.152（用户 2026-10-25 原话："路线已经规划好了就不要动，要做的是把玩家重新修正到轨道上去，
     * 发现紫线和规划路线不重合，就让玩家从自己这里按照横平竖直的飞行规则并回规划的路径上"）：
     * **不重规划**，用"横平竖直"的小航段把玩家并回原路径。
     *
     * <p>做法：
     * <ol>
     *   <li>把玩家投影到**当前这一段**（上一个拐点 → 当前拐点）上，夹在两端之间，取格心当"归位点"；</li>
     *   <li>从玩家所在格到归位点，试 6 种轴序（XYZ/XZY/ZXY/ZYX/YXZ/YZX），挑第一种**全程身体两格无碰撞**的；</li>
     *   <li>把这几段的拐点**插到当前拐点前面**，原路径一个点都不改；下一拍起就沿这条小折线飞回去。</li>
     * </ol>
     *
     * @return true = 已经改好 waypoints（调用方直接 return 即可）；false = 六种轴序都不通，交给上层重规划
     */
    private boolean rejoinPlannedPath(ClientPlayerEntity p, Vec3d corner) {
        if (waypoints == null || wpIdx >= waypoints.size()) return false;
        Vec3d mine = new Vec3d(p.getX(), p.getY() + 0.5, p.getZ());
        // 当前这一段的起点：有上一个拐点就用它，没有就用玩家自己（第一段）
        Vec3d segA = wpIdx > 0 ? waypoints.get(wpIdx - 1) : mine;
        Vec3d proj = projectOnSegment(segA, corner, mine);
        int tx = (int) Math.floor(proj.x), ty = (int) Math.floor(proj.y), tz = (int) Math.floor(proj.z);
        int px = p.getBlockX(), py = p.getBlockY(), pz = p.getBlockZ();
        if (tx == px && ty == py && tz == pz) return false;

        int[][] orders = { {0, 1, 2}, {0, 2, 1}, {2, 0, 1}, {2, 1, 0}, {1, 0, 2}, {1, 2, 0} };
        for (int[] ord : orders) {
            int[] cur = { px, py, pz };
            int[] dst = { tx, ty, tz };
            List<Vec3d> add = new ArrayList<>();
            boolean ok = true;
            for (int axis : ord) {
                if (cur[axis] == dst[axis]) continue;
                int[] next = cur.clone();
                next[axis] = dst[axis];
                if (!bodyClear(cur[0], cur[1], cur[2], next[0], next[1], next[2])) { ok = false; break; }
                add.add(new Vec3d(next[0] + 0.5, next[1] + 0.5, next[2] + 0.5));
                cur = next;
            }
            if (!ok || add.isEmpty()) continue;
            List<Vec3d> nw = new ArrayList<>(waypoints);
            nw.addAll(wpIdx, add);
            waypoints = nw;
            resetStuck();
            System.out.println(String.format(logTag
                + " 紫线和规划路径不重合（离当前拐点 %.1f 格，偏 %.1f 格）→ **不重规划**，"
                + "按横平竖直并回轨道：插 %d 段，归位点 %d,%d,%d",
                mine.distanceTo(corner), Math.hypot(p.getX() - proj.x, p.getZ() - proj.z),
                add.size(), tx, ty, tz));
            return true;
        }
        return false;
    }

    /** 把点 {@code q} 投影到线段 {@code a→b} 上并夹在两端之间。 */
    private static Vec3d projectOnSegment(Vec3d a, Vec3d b, Vec3d q) {
        Vec3d ab = b.subtract(a);
        double len2 = ab.lengthSquared();
        if (len2 < 1e-9) return a;
        double t = q.subtract(a).dotProduct(ab) / len2;
        t = Math.max(0.0, Math.min(1.0, t));
        return a.add(ab.multiply(t));
    }

    /** ★2.6.152：一条直线上"脚格 + 头格"是否全程没有碰撞箱（没加载的格按挡住算，不盲飞）。 */
    private boolean bodyClear(int x1, int y1, int z1, int x2, int y2, int z2) {
        if (mc.world == null) return false;
        int dx = x2 - x1, dy = y2 - y1, dz = z2 - z1;
        int steps = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
        if (steps <= 0) return !bodyBlockedAt(x1, y1, z1) && !bodyBlockedAt(x1, y1 + 1, z1);
        for (int i = 0; i <= steps; i++) {
            int x = x1 + (int) Math.round((double) dx * i / steps);
            int y = y1 + (int) Math.round((double) dy * i / steps);
            int z = z1 + (int) Math.round((double) dz * i / steps);
            // ★2.6.156：身高 1.8 → 脚、胸、头三格都要查（原来只查 y、y+1，会漏掉头顶那格）
            if (bodyBlockedAt(x, y, z) || bodyBlockedAt(x, y + 1, z) || bodyBlockedAt(x, y + 2, z)) return false;
        }
        return true;
    }

    private boolean bodyBlockedAt(int x, int y, int z) {
        BlockPos at = new BlockPos(x, y, z);
        if (!mc.world.isChunkLoaded(at.getX() >> 4, at.getZ() >> 4)) return true;
        var st = mc.world.getBlockState(at);
        if (st.isAir()) return false;
        return !st.getCollisionShape(mc.world, at).isEmpty();
    }

    /**
     * 速度字段很大但位置不动时，判断水平速度是否正指向紧邻的实体方块。
     * 这是“被箱列侧壁夹住”而不是“稳定悬停”的直接证据。
     */
    private boolean horizontalContactTowardVelocity(ClientPlayerEntity p, Vec3d velocity) {
        double vx = velocity.x, vz = velocity.z;
        if (Math.max(Math.abs(vx), Math.abs(vz)) < 0.05) return false;
        int sx = Math.abs(vx) >= 0.05 ? (vx > 0 ? 1 : -1) : 0;
        int sz = Math.abs(vz) >= 0.05 ? (vz > 0 ? 1 : -1) : 0;
        int x = p.getBlockX(), y = p.getBlockY(), z = p.getBlockZ();
        for (int dy = 0; dy <= 2; dy++) {
            if (sx != 0 && bodyBlockedAt(x + sx, y + dy, z)) return true;
            if (sz != 0 && bodyBlockedAt(x, y + dy, z + sz)) return true;
        }
        return false;
    }

    private boolean lineClear(int x0, int z0, int x1, int z1, int y, int steps) {
        // ★2.6.140（用户 2026-10-24 原话："第一次中间明明隔着方块！"）：**逐格 Bresenham + 每格查左右各 1 格**。
        //   旧写法按"步数采样 + 四舍五入"，斜线会跨格（比如 Δx=10、Δz=49 时采样点之间隔好几格），
        //   中间那一格有方块根本查不到 → 判"通"，飞过去撞墙。
        int dx = Math.abs(x1 - x0), dz = Math.abs(z1 - z0);
        int sx = x0 < x1 ? 1 : -1, sz = z0 < z1 ? 1 : -1;
        int err = dx - dz;
        int cx = x0, cz = z0;
        int guard = 0;
        while (guard++ < 4096) {
            // 每一格都查：脚/头两格 + 左右各 1 格（人是 0.6 宽，贴着墙走会蹭）
            for (int ox = -1; ox <= 1; ox++) {
                for (int oz = -1; oz <= 1; oz++) {
                    if (ox != 0 && oz != 0) continue;   // 只查十字四邻，斜角不算
                    // ★2.6.156：身体高 1.8，原来只查 y、y+1（21:31:55 脚 y=144.59 连撞三次）。
                    // ★2.6.159（09:17:12 实跑：C→D 线在 y=154，人卡在 y=153.84 的墙上，每秒 −2.9 掉血，
                    //   一直撞到三个图腾）：参考点改成胸口（+1.0）后身体占「线-1 ~ 线+1」三格，
                    //   而 dy 从 0 起只查 154/155/156，**正好漏掉脚下那格 153**。
                    //   现在从 -1 查到 +2（四格，带一格余量），身体可能占的格全部覆盖。
                    for (int dy = -1; dy <= 2; dy++) {
                        BlockPos at = new BlockPos(cx + ox, y + dy, cz + oz);
                        if (!mc.world.isChunkLoaded(at.getX() >> 4, at.getZ() >> 4)) continue;
                        var st = mc.world.getBlockState(at);
                        if (st.isAir() || !st.getFluidState().isEmpty()) continue;
                        if (!st.getCollisionShape(mc.world, at).isEmpty()) return false;
                    }
                }
            }
            if (cx == x1 && cz == z1) break;
            int e2 = err << 1;
            if (e2 > -dz) { err -= dz; cx += sx; }
            if (e2 < dx) { err += dx; cz += sz; }
        }
        return true;
    }

    /** ★2.6.137：D 正下方到目标格这一段是否无碰撞（落下要能过）。 */
    private boolean columnClearDown(int x, int z, int fromY, int toY) {
        for (int y = Math.min(fromY, toY); y <= Math.max(fromY, toY); y++) {
            for (int dy = 0; dy <= 1; dy++) {
                BlockPos at = new BlockPos(x, y + dy, z);
                if (!mc.world.isChunkLoaded(at.getX() >> 4, at.getZ() >> 4)) continue;
                var st = mc.world.getBlockState(at);
                if (st.isAir() || !st.getFluidState().isEmpty()) continue;
                if (!st.getCollisionShape(mc.world, at).isEmpty()) return false;
            }
        }
        return true;
    }

    /** ★2.6.136：入城落地横飞日志的限流计数（旧的"临时抬高"字段已随简单规划一起删掉）。 */
    private int entryDirectTicks = 0;

    /** ★2.6.135：补烟花的计时器（搜索悬停期用，与出城/竖井那边各自独立）。 */
    private final fuyi.modid.ancient.fly.util.Timer fireworkTimer =
        new fuyi.modid.ancient.fly.util.Timer();

    /** ★2.6.135：补烟花冷却（ms）——按「烟花飞行时长」推导，见 AncientCityFly.fireworkCooldownMs。 */
    private static long fireworkCooldownMs() {
        // ★2.6.170：与 AncientCityFly 对齐；原来 750ms（时长 1）被实跑证明太密，规划悬停时
        // 每 15~16 tick 一发。现在至少 2000ms，再叠加 FireworkUse 的全局下限。
        return Math.max(2000L,
            (long) (Math.max(1, Math.min(3, fireworkFlightDurationValue)) * 20 * 50 * 0.75));
    }

    /** ★2.6.135：烟花飞行时长（1..3）的静态副本 —— 给上面的静态方法用。 */
    private static int fireworkFlightDurationValue = 1;

    private void doPlan(boolean preview) {
        // ★2.6.112：竖井列还没算出来 —— 保持悬停（与规划期间同一条真悬停：位置锁 + 清速度），
        //   等「古城飞行」算出竖井列后调用 setEntryLandingTarget() 再开始规划平飞。
        if (entryWaiting) {
            engine.dirFly = false;
            engine.hoverFreeze = true;
            releaseKeys();
            if (mc.player != null) mc.player.setPitch(-90.0f);   // ★2.6.168：规划/等待期间竖直向上
            return;
        }
        if (chest == null) { phase = Phase.DONE; return; }
        // ★2.6.167（用户 2026-10-26 原话："就在竖井边上你规划什么？！一直卡着"）：
        //   **人已经贴着竖井列（水平 ≤1.5 格）就绝不进 A\***，不管现在是不是 PLAN 相位、也不管
        //   手里有没有路线 —— 直接造一条"只到井心这一格"的直线，交给平飞对正 → 交接 → 上升。
        if (exitFlight && exitShaftGoalCell != null && mc.player != null) {
            double dNear = Math.hypot(mc.player.getX() - (exitShaftGoalCell.x() + 0.5),
                mc.player.getZ() - (exitShaftGoalCell.z() + 0.5));
            if (dNear <= 1.5) {
                System.out.println(String.format(logTag
                    + " 出城：人已经贴着竖井列（%.2f 格）→ **不规划**，直接对正上升", dNear));
                exitDirectPreferred = false;
                exitGoal = exitShaftGoalCell;
                onPlanFound(java.util.List.of(new GridPathPlanner.Cell(exitShaftGoalCell.x(),
                    mc.player.getBlockY(), exitShaftGoalCell.z())), false);
                return;
            }
        }
        // ★2.6.155（20:34:27 实跑：33 格直连规划 45 万格 / 20 秒还没出结果）：
        //   直连超过 EXIT_DIRECT_SWITCH_MS 就**立刻换接力链**（接力链一直在手里，不再被"≤96 格"丢掉）。
        // ★2.6.163（用户 2026-10-26 原话："换接力只有在没有规划出来的时候，就那一开始超四秒的时候换，
        //   后面路线确定了就不要换了。如果接力都出不来也没有更好的办法"）：
        //   **只有"还没规划出任何路线"时才允许换**（waypoints 为空）；路线一出来就不再换，
        //   哪怕它飞得不好也不换 —— 换路线才是更大的错。
        if (exitFlight && exitDirectPreferred && exitChain != null && exitPlanStartMs > 0
            && (waypoints == null || waypoints.isEmpty())
            && System.currentTimeMillis() - exitPlanStartMs > EXIT_DIRECT_SWITCH_MS) {
            // ★2.6.162（14:45:56–14:45:59 实跑：人已经在竖井列正上方（偏移 0.11 格、y=-25），
            //   直连规划超 4 秒后**被换去接力**，第 1 段竟是 32 格外、下方 18 格的箱子 -446178,-45,-150144
            //   → 从井口跑走再飞回来）：
            //   **人已经在井心就绝不换接力**，直接把这一段交给竖井上升。
            if (mc.player != null && exitShaftGoalCell != null) {
                double dShaftNow = Math.hypot(mc.player.getX() - (exitShaftGoalCell.x() + 0.5),
                    mc.player.getZ() - (exitShaftGoalCell.z() + 0.5));
                // ★2.6.164（14:58:09 实跑：偏移 0.66 格就直接交接 → 一进井就"偏出井列"、
                //   上升段一路蹭井壁）：
                //   **只有真正对正（≤0.2）才允许直接交接**；0.2~3 格说明"在井口附近但没对正"，
                //   这时不许交接、也不许换接力 —— 造一条"只到井心这一格"的直线路径，
                //   让正常的平飞+对正逻辑把人挪到 0.2 以内，再由交接门槛接走。
                if (dShaftNow <= 0.2) {
                    exitDirectPreferred = false;
                    System.out.println(String.format(logTag
                        + " 出城：人已经对正井心（偏移 %.2f 格）→ 直连规划超时不换接力，**直接交接上升**",
                        dShaftNow));
                    finishExitFlightAirborne(dShaftNow, mc.player.getY() - chest.getY(),
                        "已在井心，直连规划超时");
                    return;
                }
                if (dShaftNow <= 3.0) {
                    exitDirectPreferred = false;
                    exitGoal = exitShaftGoalCell;
                    System.out.println(String.format(logTag
                        + " 出城：在井口附近但**没对正**（偏移 %.2f 格）→ 不交接、不换接力，"
                        + "造一条到井心的直线去对正", dShaftNow));
                    onPlanFound(java.util.List.of(new GridPathPlanner.Cell(exitShaftGoalCell.x(),
                        mc.player.getBlockY(), exitShaftGoalCell.z())), false);
                    return;
                }
            }
            exitDirectPreferred = false;
            exitChainIdx = 0;
            exitGoal = chainCell(0);
            planner = null;
            plannerResult = null;
            waypoints = null;
            wpIdx = 0;
            planTicks = 0;
            planTotalTicks = 0;
            exitPlanStartMs = System.currentTimeMillis();
            System.out.println(logTag + " 出城直连规划超过 " + (EXIT_DIRECT_SWITCH_MS / 1000)
                + " 秒仍未出结果 → **改用接力链**：第 1 段 = " + fmtCell(exitGoal)
                + "（共 " + exitChain.size() + " 个箱子 + 竖井）");
            return;
        }
        // ★2.6.150（同 settleBeforeSkip 的实跑证据）：**规划必须有东西托着人**。
        //   悬停（hoverFreeze）走的是鞘翅律，律在 `!isGliding()` 时直接 return；烟花也只在滑翔态有推力。
        //   所以"人在空中 + 没滑翔 + 还在往下掉"时，先补一次起飞，别一边自由落体一边算路径。
        ClientPlayerEntity preP = mc.player;
        if (preP != null && !preP.isGliding() && !preP.isOnGround()
            && preP.getVelocity().y < -0.35 && !planReglideTried) {
            planReglideTried = true;
            beginTakeoff("规划期间人在空中但没滑翔（再算下去就是自由落体）");
            return;
        }
        if (preview && waypoints != null) return;   // 预览已出结果：保持画面，等「开始搜索」
        // ★2.0.249 规划期间【不再悬停】—— 实测（2026-09-16 22:15:33）滑翔态下悬停会被服务端每 tick
        // ★2.0.251 规划期间【真悬停】（位置锁）：2.0.249 因为"悬停停不住"退化成了低头下潜等落地，
        //   但 2026-09-21 的参考端子日志证明——**悬停是靠"把坐标钉死（发包前回滚）"实现的**，
        //   不是靠写速度（它悬停时坐标 300+ tick 不动、速度却显示 1.70）。引擎那边现在
        //   `HOVER_FREEZE=true`：HEAD 清零速度+关重力、RETURN 位置锁回锚点。
        //   所以这里恢复"真悬停"：plan 起点不再每 tick 变，也就不会再有 `规划期间已漂离起点`。
        //   ④ PLAN 不进 enginePhase（见 onTick）→ 引擎的起飞相位机/穿脱鞘翅循环不会在规划期间乱跑。
        engine.dirFly = false;
        releaseKeys();
        // ★2.6.168（用户 2026-10-26："在寻路的规划阶段，将悬停的玩家姿态调整为竖直向上"）：
        //   规划期间悬停一律**竖直向上**（pitch -90），不再平视 —— 服朝向和接下来要去的方向一致，
        //   也避免平视时服务端按水平方向重算、把悬停算成撞墙。
        if (mc.player != null) mc.player.setPitch(-90.0f);
        planFallTicks = 0;
        if (planner == null) startPlan();
        if (planner == null) return;   // startPlan 内部已转失败处理
        // ★(2.0.247) 起点过时**每 tick** 检查：原来只在 onPlanFound（=搜索结束）里查一次，
        //   而一次搜索最长 200 tick → 一旦人被外力挪走（实测服务端纠偏一次拉 11 格），
        //   就白烧满 200 tick（12 秒）才承认"起点过时"。现在漂离就立刻丢 planner 用新起点重算。
        if (!preview && plannerStart != null && staleReplans < MAX_STALE_REPLANS) {
            GridPathPlanner.Cell nowCell = startCell();
            if (plannerStart.distance(nowCell) > STALE_START_DIST) {
                staleReplans++;
                System.out.println(logTag + " 规划期间已漂离起点 " + fmtCell(plannerStart) + "→" + fmtCell(nowCell)
                    + "，起点过时 → 用当前位置重新规划（第 " + staleReplans + " 次）");
                planner = null;
                plannerResult = null;
                return;
            }
        }
        planTicks++;
        planTotalTicks++;
        // ★2.6.105：出城这一程单独放宽总时长（见 EXIT_PLAN_MAX_NODES 的实测依据）；开箱仍 5 秒。
        int totalCap = exitFlight ? EXIT_PLAN_TOTAL_TIMEOUT : PLAN_TOTAL_TIMEOUT;
        // ★2.6.109（用户 2026-10-22 原话："等待不设上限"）：出城这一程**不设时长上限**，
        //   一直算到出结果 / 节点上限（50 万）/ 结构性失败为止。开箱仍按 PLAN_TOTAL_TIMEOUT 封顶。
        final boolean waitCapped = totalCap > 0;
        if (waitCapped && planTotalTicks > totalCap) {
            // 「起点过时重算」会重置 planTicks，这里用不重置的总时长兜底，避免无限规划
            // ★(2.0.246) 起点全程没漂（staleReplans==0）→ 同一片空间、同一个起点，重试必然是同一场搜索：
            //   按"规则下无合规路径"结构性跳过，不再走可重试分支。实测（2026-09-16 18:53/18:54/18:55）
            //   这种箱子每个要白烧 200 tick × 3 次尝试 ≈ 30 秒，日志还只报"稍后重试"。
            // ★2.3.6：措辞与判定分开 —— 这是**预算超时**，不是"规则判死"。把探到的节点数也打出来，
            //   才能分清"快到终点了"（再加预算就行）与"根本没门"（UNREACHABLE 才是规则判死）。
            int explored = plannerResult == null ? 0 : plannerResult.expanded();
            if (staleReplans == 0) {
                logCorridorDiagnosis("搜索预算用尽（" + totalCap + " tick 内探了约 " + explored
                    + " 格，两轮上限都到顶）—— 这是**预算**问题，不代表规则下无路");
                // ★2.6.120：竖井目标先尝试线段接力（已探区域里沿线最远的可达格），
                //   只有连这个交点都没有时才按原规则收飞。
                if (tryShaftLineFallback("规划时间预算用尽，已探约 " + explored + " 格")) return;
                deferPlanFailure("路径搜索预算用尽（" + totalCap + " tick / 约 " + explored
                    + " 格未出结果，起点未漂）");
            } else {
                targetFailed("规划总时长超限（" + totalCap + " tick，含起点过时重算 " + staleReplans + " 次）");
            }
            return;
        }
        // ★2.6.105：单轮硬超时也跟着放宽（出城不设上限时这条整段跳过）。
        if (waitCapped && planTicks > totalCap) {
            targetFailed("路径规划超时（" + totalCap + " tick）");
            return;
        }
        plannerResult = planner.step(PLAN_NODE_BUDGET, PLAN_NANO_BUDGET);
        // ★2.6.135（用户 2026-10-24："悬停在空中搜索路径过久时，会停放烟花导致滑落"）：
        //   **搜路径的每一拍也补烟花**。悬挂期 `dirFly=false`，引擎不发烟花、只靠律的悬停抵消重力，
        //   服务端一不认（速度校正）就滑落。现在每 tick 走同一条 FireworkUse，冷却按烟花时长推导。
        FireworkUse.tryUseFirework(fireworkTimer, fireworkCooldownMs(), true, true, false);
        // ★2.3.20（用户："长时间不规划路径"）：规划进度每 2 秒一行 —— 让人看见"还在算"，不是卡死。
        if (!preview && planTicks % 40 == 0 && plannerResult.status() == GridPathPlanner.Status.SEARCHING) {
            System.out.println(logTag + " 规划中：已探约 " + plannerResult.expanded() + " 格 / 上限 "
                + (planner != null ? planner.maxNodes() : 0) + "，用时 "
                + planTotalTicks + "/" + (waitCapped ? totalCap + " tick" : "不限") + "（目标 " + fmt(chest) + "）");
        }
        switch (plannerResult.status()) {
            case SEARCHING -> { }
            case FOUND -> {
                onPlanFound(plannerResult.path(), preview);
                // onPlanFound 可能因"起点过时"把 planner 清掉要求重算 → 这里别再往下走
                if (planner == null && waypoints == null) return;
            }
            case FRONTIER -> {
                logCorridorDiagnosis("目标区域尚未加载");
                targetFailed("目标区域尚未加载（需先用「古城飞行」入城/靠近）");
            }
            case UNREACHABLE -> {
                logCorridorDiagnosis("严格走廊无路或只能侧向接近");
                // ★2.3.51（用户："起点问题…就按照你说的来"）：同一格连败两次 → 先换起点重规划一次，再判死。
                if (tryRelocateStart("严格走廊无路")) return;
                deferPlanFailure("找不到「从正上方竖直进入箱列」的路径：需要侧向接近 / 起点被堵 / 沿线净空不足");
            }
            case LIMIT -> {
                // ★★2026-09-24 修「只搜了两个箱子就不动了」：
                //   LIMIT = "探完节点上限还没摸到终点"，**不等于"规则下没有合规路径"**。
                //   实测 latest.log 11:52:55~11:53:05：14~30 格的航段 1 秒出结果，而 49 格 / 60 格的
                //   两程各烧 5 秒返回 LIMIT，旧代码在这里直接 skipTarget → 连着两个远箱子被冤枉判死，
                //   用户看到的就是"只搜了两个箱子就不动了、路线规划也没有"。
                //   日志里那两程的走廊诊断明明全通（起点三向截面=通、终点上方通道 ≥7 格通畅）。
                //   现在：先"再加一轮"（节点上限 ×3）继续算；两轮都不行才认账。
                // ★2.3.16：出城飞行段**不加轮**——它的目标是"城里/城边的一片开阔处"，
                //   够不到就是够不到，再烧 100 万节点只会让人干站十几秒（用户："离开古城不起作用"）；
                //   直接认账 → 收飞交回「古城飞行」就地挖上去。
                // ★2.6.44 修问题5（2026-10-12 实跑 21:42:46–57 取证）：**出城这一段改为也加一轮**。
                //   2.3.16 担心的是"烧 100 万节点干站十几秒"，而现在的总时长已经由
                //   PLAN_TOTAL_TIMEOUT=100 tick（5 秒）硬封顶：第一轮 20000 格 ≈1.5 秒、
                //   第二轮 40000 格 ≈3 秒，加起来正好落在 5 秒里，不会再出现十几秒干站。
                //   而不加轮的代价是实打实的：这次第一轮撞上限后立刻收飞，人被扔在离入城竖井
                //   118.7 格外，下一段照样按"沿竖井列"就地起飞 → 顶着地下顶板干飞、摔回城里。
                // ★2.6.108（用户 2026-10-22："不应该 10 万算不出来就加到 20 万、30 万吗？" /
                //   "将单次节点上限提高到最高 50w"）：**撞上限不再重建重算，而是把上限提上去、
                //   同一个 planner 接着算**（open/closed/g 值全留着）。
                //   出城逐级提：10 万 → 20 万 → 30 万 → 40 万 → 50 万（封顶 EXIT_PLAN_MAX_NODES_EXTENDED）；
                //   开箱仍是 2 万 → 4 万 一档（每程几十格，再多是白等）。总时长仍由 totalCap 封顶。
                int base = (exitFlight || entryLanding) ? EXIT_PLAN_MAX_NODES : PLAN_MAX_NODES;
                // ★2.6.119：换位重试这一轮允许把单箱搜索上限提到 10 万（20k→40k→60k→80k→100k）。
                // 首轮仍是 2 万→4 万，保持“一程飞行内出结果”的时间预算；只有已经换过位置、
                // 且前面所有目标都跑完的箱子才吃这笔更大的预算。
                int ceil = (exitFlight || entryLanding) ? EXIT_PLAN_MAX_NODES_EXTENDED
                    : (retryPass ? 100_000 : PLAN_MAX_NODES_EXTENDED);
                int curCap = (planner != null) ? planner.maxNodes() : base;
                if (curCap < ceil) {
                    int nextCap = Math.min(ceil, curCap + base);
                    System.out.println(logTag + " 搜索节点超限（已探 " + curCap
                        + " 格仍未到终点）→ 不重算，**把上限提到 " + nextCap + " 接着算**（已探部分保留）");
                    // ★2.3.24（用户："到底是为什么？之前好好的路径规划到底是什么版本失效的？！"）：
                    //   出不来结果时**立刻把走廊/起点/终点的诊断打出来**（不等时间预算耗尽），
                    //   不然每次都要干等、诊断行永远看不到。
                    logCorridorDiagnosis("本轮 " + curCap + " 格未出结果（先给诊断，再提上限接着算）");
                    if (planner != null) {
                        planner.raiseLimit(nextCap);   // ← 续算，不重建
                    } else {
                        buildPlanner(nextCap);
                    }
                    plannerResult = null;
                    planTicks = 0;      // 单轮超时重新计（总时长 totalCap 仍封顶）
                    return;
                }
                logCorridorDiagnosis("节点上限已到 " + ceil + " 格仍未到终点（已探部分保留，未重算）");
                // ★2.6.123（用户 2026-10-23 追问："大段空间空着怎么进不去？"）：只打一次**终点六邻诊断**，
                //   把"能不能迈进去"的每条判据（加载 / 体积 / 单轴边 / 走廊豁免）逐项打出来 ——
                //   下次实跑就能看清是"邻居是石头"还是"走廊不合格"还是"没加载"，不用再猜。
                if (!goalDiagLogged) {
                    goalDiagLogged = true;
                    logGoalNeighbourVerdicts(hoverGoal);
                }
                // ★2.6.120（用户 2026-10-23）：竖井目标撞上限不立刻判死 ——
                //   先选「玩家→竖井」线段上已探到的**最远可达交点**，飞过去后悬停再规划。
                //   开箱目标不走这里（严格 VerticalEntryOnly 规则不动）。
                if (tryShaftLineFallback("节点上限 " + ceil + " 格已到顶")) return;
                // ★2.3.51（用户："起点问题…就按照你说的来"）：连败两次 → 先换起点。
                if (tryRelocateStart("节点上限用尽")) return;
                deferPlanFailure("路径搜索到节点上限仍未找到「从正上方竖直进入」的路径");
            }
        }
    }

    private void onPlanFound(List<GridPathPlanner.Cell> path, boolean preview) {
        onPlanFound(path, preview, false);
    }

    /**
     * ★2.6.120：多一个 {@code shaftPartial} 分支 —— 撞上限后只飞到线段交点的那一程。
     * 它和完整规划共用路径/拐点/起飞全链，但不填预规划队列，也不把"到点"当进井。
     */
    private void onPlanFound(List<GridPathPlanner.Cell> path, boolean preview, boolean shaftPartial) {
        // ★2.6.163（用户原话："路线确定了就不要换了"）：**路线一出来就锁死**，出城这一段
        // 再也不允许被"超 4 秒"那个闸门换去接力链（哪怕后面它又重规划、waypoints 短暂为空）。
        if (!preview && exitFlight) exitDirectPreferred = false;
        // 规划期间人可能已经漂离规划起点（起点过时）→ 直接用当前位置重算，避免"第一段永远够不到"卡死
        if (!preview && plannerStart != null && staleReplans < MAX_STALE_REPLANS) {
            GridPathPlanner.Cell now = startCell();
            if (plannerStart.distance(now) > STALE_START_DIST) {
                staleReplans++;
                System.out.println(logTag + " 规划期间已漂离起点 " + fmtCell(plannerStart) + "→" + fmtCell(now)
                    + "，起点过时 → 用当前位置重新规划（第 " + staleReplans + " 次）");
                planner = null;
                plannerResult = null;
                return;   // 下一 tick doPlan 会用新起点重算
            }
        }
        // ★2.6.120：这一程是"线段接力段"还是"到竖井的完整路径"。
        shaftPartialLeg = shaftPartial;
        // ★2.6.117：存下这一程的完整路径（卡住回退重规划时要用它做"禁行段"）
        legPath = path;
        retreating = false;
        retreatWps = null;
        retreatIdx = 0;
        List<GridPathPlanner.Cell> corners = GridPathPlanner.corners(path);
        List<Vec3d> pts = new ArrayList<>();
        for (GridPathPlanner.Cell c : corners) pts.add(new Vec3d(c.x() + 0.5, c.y() + 0.5, c.z() + 0.5));
        waypoints = pts;
        wpIdx = 0;
        // ★2.6.107（用户 2026-10-21："改成门户吧"）：**记录所有门户**（2.6.105 只记第一个）。
        //   每程路径里"还在井列内、下一步就横向离开"的格全部收进来（去重、上限 EXIT_PORTAL_MAX），
        //   出城时由「古城飞行」挑离玩家最近的那个 —— 一座城的竖井可能在不同高度与城体相通。
        if (!exitFlight && !entryLanding && exitShaftColumn != null) {
            java.util.List<GridPathPlanner.Cell> portalCells = shaftExitCells(path);
            if (!portalCells.isEmpty()) {
                for (GridPathPlanner.Cell c : portalCells) {
                    BlockPos bp = new BlockPos(c.x(), c.y(), c.z());
                    if (exitPortals.contains(bp)) continue;
                    if (exitPortals.size() >= EXIT_PORTAL_MAX) break;
                    exitPortals.add(bp);
                    if (entryExitCorner == null) entryExitCorner = bp;   // 兼容旧口径（2.6.60 核对/兜底）
                    System.out.println(logTag + " ★2.6.107 记下门户 " + fmtCell(c)
                        + "（井列 " + exitShaftColumn.getX() + "," + exitShaftColumn.getZ()
                        + " 内、下一步横向离开；本城已记 " + exitPortals.size() + " 个门户"
                        + (preview ? "，预规划" : "") + "）——出城挑最近的门户飞回去");
                }
            } else if (!preview) {
                System.out.println(logTag + " ★2.6.107 本程路径没在井列内横向离开（起点已在井外/本程没经过井列）"
                    + "→ 先不记门户（后续行程与预规划还会试；全程都没有则出城仍按竖井列）");
            }
        }
        // ★新路径（含每次"重规划绕行"成功）：把「本段进入脚高」基准与「贴墙磨」计数一起重置。
        //   旧代码这里只清掉掉高闸门、没清 segNoProgress：重规划成功后计数器还是 61+，
        //   下一 tick 立刻再判"贴墙磨"→ 22:02:51 实测一秒内连发 6 次重规划（白烧掉 MAX_REPLANS）。
        markSegmentStart();
        plannedFlyY = pts.get(pts.size() - 1).y;
        skipPassedWaypoints();   // 开头的（已经在身边/身后的）拐点直接丢掉，别掉头回去够它
        if (preview) {
            System.out.println(logTag + " 预览规划完成：路径 " + path.size() + " 格 / 拐点 " + pts.size()
                + " 个，按「开始搜索」起飞");
            return;
        }
        if (shaftPartialLeg) {
            System.out.println(logTag + " 竖井线段接力路径就绪：路径 " + path.size() + " 格 / 拐点 "
                + pts.size() + " 个，交点 " + (shaftFallbackPoint == null ? "?" : fmt(shaftFallbackPoint))
                + "，悬停高度 y=" + String.format("%.1f", plannedFlyY)
                + " → 先飞过去，到点保持鞘翅悬停再规划到竖井");
        } else {
            System.out.println(logTag + " 规划完成：路径 " + path.size() + " 格 / 拐点 " + pts.size()
                + " 个，悬停高度 y=" + String.format("%.1f", plannedFlyY));
        }
        if (!entryLanding && !shaftPartialLeg) {
            fillPreQueue();    // ★管线：开始飞这一箱的同时，把后面一程也算上（永远保持两条已规划路线）
        }
        beginTakeoff(shaftPartialLeg ? "线段接力路径规划完成，先飞交点" : "规划完成");
    }

    /** 飞行中卡住 → 用当前位置重新规划（真正的动态避障，而非固定后退+横移）。 */
    private void replanOrFail(String reason) {
        if (replans >= MAX_REPLANS) {
            // ★2.0.237：改成**结构性跳过**（不重试）。原因：这是静态世界 + 同一位置，
            //   重试必然得到同一条路 → 日志实证 "稍后重试" 后立刻又卡同一点，无限循环
            //   （用户报的"一直卡在一个箱子上长时间不动，只能关掉功能"）。
            skipTarget(reason + "，重规划 " + replans + " 次仍无法绕开");
            return;
        }
        // ★冷却闸门（2.0.233）：REPLAN_COOLDOWN 原本只在 PLAN 阶段自减、从没被判定过 →
        //   贴墙磨计数一旦没被重置就会每 tick 触发一次（22:02:51 实测一秒内连发 6 次，
        //   把 MAX_REPLANS=6 的白白烧光）。冷却期内的触发直接吞掉，等下一次检查。
        if (replanCooldown > 0) return;
        replans++;
        replanCooldown = REPLAN_COOLDOWN;
        planner = null;
        plannerResult = null;
        System.out.println(logTag + " " + reason + " → 第 " + replans + " 次重新规划绕行");
        // 立刻从当前位置重算，成功后回到 FLY；一次没搜完就交给 PLAN 阶段继续推进。
        startPlan();
        if (planner == null) return;
        plannerResult = planner.step(PLAN_NODE_BUDGET, PLAN_NANO_BUDGET);
        if (plannerResult.status() == GridPathPlanner.Status.FOUND) {
            onPlanFound(plannerResult.path(), false);
            if (waypoints == null) return;   // 起点过时 → 已要求重算，等下一 tick
            phase = Phase.FLY;
            skipPassedWaypoints();
            return;
        }
        // ★2.0.236 根因修复：以前这里**什么都不做**——planner 建好了，可 phase 还留在 FLY，
        //   而推进 planner 的 doPlan() 只在 PLAN 阶段运行 → 这个 planner 再也不会被 step 一次，
        //   等于"重规划"全是空转：日志实证 12:43:23–27 连续 5 次"本段 60 tick 未更接近当前拐点
        //   → 第 N 次重新规划绕行"，每条后面只有一行"自 …起规划"，**一个"规划完成"都没有**，
        //   人一直贴在垛口上磨到 MAX_REPLANS。现在交给 PLAN 阶段（它自带 tick 预算、超时、
        //   起点过时重算与失败判定），规划期间还会 autoHover 停在原地，不再磨墙。
        phase = Phase.PLAN;
        System.out.println(logTag + " 重规划一次没搜完 → 转 PLAN 阶段继续（自动漂浮等待，不再磨墙）");
    }

    // ================= 环节三：飞行 =================

    /**
     * ★2.6.245（A · 航段合并）：把"每格一个拐点"的稠密航点合成"一条直线一个拐点"。
     *
     * <p><b>只做共线合并</b>（可证安全：被删掉的拐点就落在 a→b 这条直线上，路线形状一个字不变）。
     * 反向/直角拐点一律保留 —— 删掉它们等于抄近路，会切进墙里。
     *
     * <p>依据：2026-11-04 16:17:04 同一秒连到 3 个拐点，z = 322.5 → 320.5 → 321.5
     * （往北 2 格、再往南 1 格、然后往下），而速度是 1.05~1.70 格/拍 —— **2 格内掉头物理上不可能**，
     * 所以每次掉头都撞墙（那次 `flyIntoWall -6.5`）。走廊再宽也救不了"两格掉头"。
     */
    private void smoothWaypoints() {
        if (waypoints == null || waypoints.size() < 3) return;
        ArrayList<Vec3d> out = new ArrayList<>();
        out.add(waypoints.get(0));
        for (int i = 1; i < waypoints.size() - 1; i++) {
            Vec3d a = out.get(out.size() - 1);
            Vec3d c = waypoints.get(i);
            Vec3d b = waypoints.get(i + 1);
            Vec3d v1 = c.subtract(a), v2 = b.subtract(c);
            if (v1.lengthSquared() < 1e-9 || v2.lengthSquared() < 1e-9) continue;
            // 共线且同向（叉积为 0、点积 > 0）→ 中间的 c 不是拐点，直接并进这一条直线
            double cross = v1.crossProduct(v2).length();
            if (cross < 1e-4 && v1.dotProduct(v2) > 0) {
                continue;
            }
            out.add(c);
        }
        out.add(waypoints.get(waypoints.size() - 1));
        if (out.size() != waypoints.size()) {
            System.out.println(logTag + " 航段合并：" + waypoints.size() + " → " + out.size()
                + " 个拐点（只合并共线点，路线形状不变）");
            waypoints = out;
            if (wpIdx > 0) wpIdx = Math.min(wpIdx, waypoints.size() - 1);
        }
    }

    private void beginTakeoff(String why) {
        // ★2.6.245（A · 航段合并）：每一段起飞前先把稠密航点合成直段（只合并共线点，形状不变）
        smoothWaypoints();
        releaseKeys();
        zeroHorizontalVelocity();   // 起飞阶段不许带水平惯性（旧日志里起飞时以 0.85 格/tick 漂走）
        resetStuck();
        waitTicks = 0;
        climbTicks = 0;
        // ★2026-09-24：起飞改由 ElytraTakeoff 负责（= fuyi ElytraFlight 那套在本服被接受过的序列：
        //   地面按跳键 → 等服务端确认胸槽是鞘翅 → 只在 vy>0 时发 START）。
        //   甲飞的 engine.tick()（穿脱鞘翅循环 + tryStartFallFlying 假离地）**不再被调用**。
        engine.dirFly = false;
        engine.hoverFreeze = false;
        takeoff.enabled = true;
        takeoff.pitch = fuyi.modid.ElytraFlight.TAKEOFF_PITCH;   // 与竖井起飞判线共用同一常量
        takeoff.maxTicks = 0;                                    // 超时由本类的 140 tick 守卫管
        takeoff.arm();
        phase = Phase.TAKEOFF;
        System.out.println(logTag + " " + why + "，竖直起飞");
    }

    private void doTakeoff() {
        waitTicks++;
        takeoff.tick(mc.player);   // 每 tick 驱动：地面按跳键离地 → 空中等服务端确认 → vy>0 发 START
        if (mc.player.isGliding()) {
            // ★2.3.1 空中进入：没有路径也不需要路径 —— 直接转 ALIGN（它会把人降到"差 3 格"再关鞘掉落）
            if (airEntryPending) {
                releaseKeys();
                resetStuck();
                waitTicks = 0;
                airEntryPending = false;
                // ★2.6.38：ALIGN 对位下降已退役 —— 空中进入同样走规划路径（末拐点 = 箱子上方一格，
                //   到点律悬停开箱）。没有路径就先 PLAN 现算一条（hoverCell 终点校验照常）。
                phase = Phase.PLAN;
                System.out.println(logTag + " 空中进入：已滑翔 → 直接规划到箱上悬停位（不落地、不换甲）");
                return;
            }
            // ★2.0.250 保险：没有路径就别进 FLY —— 否则 doFly 第一句就 `飞行路径为空 → 重规划`，
            //   然后又在"重规划→起飞→空路径"之间打转（2.0.249 实测）。
            if (waypoints == null || waypoints.isEmpty()) {
                releaseKeys();
                resetStuck();
                waitTicks = 0;
                phase = Phase.PLAN;
                System.out.println(logTag + " 已滑翔但还没有路径 → 转 PLAN 先规划");
                return;
            }

            // 服务端刚确认滑翔时，人往往还在 1×1 竖井/箱列顶部。先沿原列竖直离开井口，
            // 不在同一 tick 立刻横转；否则服务端按站立/滑翔碰撞预测会把首段横向位移校正回去。
            if (Double.isNaN(takeoffGuideStartY)) takeoffGuideStartY = mc.player.getY();
            boolean hasAscentRoom = bodyClear(
                mc.player.getBlockX(), mc.player.getBlockY(), mc.player.getBlockZ(),
                mc.player.getBlockX(), mc.player.getBlockY() + 1, mc.player.getBlockZ());
            if (takeoffGuideTicks < TAKEOFF_GUIDE_MAX_TICKS
                    && hasAscentRoom
                    && mc.player.getY() < takeoffGuideStartY + TAKEOFF_MIN_ASCENT) {
                if (takeoffGuideTicks++ == 0) {
                    System.out.println(String.format(logTag
                        + " [起飞离井] 已确认滑翔，先在原列竖直上升 %.1f 格再进入水平航段（y=%.2f）",
                        TAKEOFF_MIN_ASCENT, mc.player.getY()));
                }
                releaseKeys();
                zeroHorizontalVelocity();
                aimFly(mc.player.getYaw(), -90.0f);
                engine.hoverFreeze = false;
                engine.dirFly = true;
                engine.dirSpeed = 0.35;
                return;
            }

            releaseKeys();
            resetStuck();
            waitTicks = 0;
            skipPassedWaypoints();
            // 起飞期间人会先上升再释放跳跃键；第二次裁剪后只做只读连接验证。
            // 验证失败就重新规划，绝不再向现成路径里插入横平竖直中间航点：
            // 那个连接器曾在箱上稳定悬停后把“向上起飞”串成上下闭环。
            Vec3d firstTarget = waypoints.get(Math.min(wpIdx, waypoints.size() - 1));
            boolean directConnectionClear = bodyClear(
                mc.player.getBlockX(), MathHelper.floor(headY()), mc.player.getBlockZ(),
                MathHelper.floor(firstTarget.x), MathHelper.floor(firstTarget.y),
                MathHelper.floor(firstTarget.z));
            if (!directConnectionClear) {
                System.out.println(String.format(logTag
                    + " [起飞交接] 拒绝使用预规划：wpIdx=%d/%d（%s）从当前身体位置连接不通"
                    + " → 放弃旧路径，保持滑翔并从当前位置重规划",
                    wpIdx + 1, waypoints.size(),
                    fmtCell(new GridPathPlanner.Cell(MathHelper.floor(firstTarget.x),
                        MathHelper.floor(firstTarget.y), MathHelper.floor(firstTarget.z)))));
                releaseDropState();
                phase = Phase.PLAN;
                return;
            }
            phase = Phase.FLY;
            System.out.println(logTag + " 已滑翔，开始沿规划路径飞行（拐点 " + (waypoints == null ? 0 : waypoints.size()) + " 个）");
            return;
        }
        if (waitTicks > 140) {
            takeoff.disarm(mc.player);
            // ★2.3.12：出城飞行段起飞失败 → 不记"箱子账"，直接收工交回（古城飞行会就地挖上去）
            if (exitFlight) {
                System.out.println(logTag + " 出城飞行段：起飞失败（140 tick 未滑翔"
                    + (takeoff.failReason().isEmpty() ? "" : "；" + takeoff.failReason()) + "）→ 交回「古城飞行」");
                finishExitFlight(999, 999);
                return;
            }
            targetFailed("无法起飞（140 tick 未进入滑翔"
                + (takeoff.failReason().isEmpty() ? "" : "；" + takeoff.failReason()) + "）");
        }
    }

    /**
     * 丢掉已经飞到身后的开头拐点。
     *
     * <p>★2.6.260：距离近不再等于“已经通过”。一个点必须同时满足：
     * ① 相对当前位置在后续行进方向的后方；② 当前身体到头该点、以及到再下一个点的
     * 横平竖直连接都无碰撞。任一条件不成立就保留该点，宁可多飞一步也不拿旧路径横切。
     */
    private void skipPassedWaypoints() {
        if (waypoints == null || waypoints.isEmpty()) return;
        Vec3d here = mc.player.getPos();
        int i = wpIdx;
        int initial = i;
        Vec3d bodyHere = here.add(0.0, ALIGN_REF_HEIGHT, 0.0);
        while (i < waypoints.size() - 1 && here.distanceTo(waypoints.get(i)) < 4.0) {
            Vec3d candidate = waypoints.get(i);
            Vec3d next = waypoints.get(i + 1);
            Vec3d lead = next.subtract(bodyHere);
            Vec3d toCandidate = candidate.subtract(bodyHere);
            boolean behind = lead.lengthSquared() > 1.0E-8
                && toCandidate.dotProduct(lead) / Math.sqrt(lead.lengthSquared()) <= -0.05;
            boolean connectionClear = bodyClear(mc.player.getBlockX(), MathHelper.floor(headY()), mc.player.getBlockZ(),
                    MathHelper.floor(candidate.x), MathHelper.floor(candidate.y), MathHelper.floor(candidate.z))
                && bodyClear(mc.player.getBlockX(), MathHelper.floor(headY()), mc.player.getBlockZ(),
                    MathHelper.floor(next.x), MathHelper.floor(next.y), MathHelper.floor(next.z));
            boolean linked = behind && connectionClear;
            if (!linked) {
                System.out.println(String.format(logTag
                    + " [航点裁剪] 保留 wp %d/%d：距 %.2f 格，但 behind=%b connectionClear=%b",
                    i + 1, waypoints.size(), here.distanceTo(candidate), behind, connectionClear));
                break;
            }
            System.out.println(String.format(logTag
                + " [航点裁剪] 丢弃 wp %d/%d %s：已在行进方向后方且身体连接无碰撞",
                i + 1, waypoints.size(), fmtCell(new GridPathPlanner.Cell(
                    MathHelper.floor(candidate.x), MathHelper.floor(candidate.y),
                    MathHelper.floor(candidate.z)))));
            i++;
        }
        wpIdx = i;
        if (initial != wpIdx) {
            System.out.println(logTag + " [航点裁剪] wpIdx " + initial + " → " + wpIdx
                + "（只丢弃已验证身后且连接无碰撞的航点）");
        }
        markSegmentStart();
    }

    /**
     * 沿规划路径飞行（拐点严格到点才转）。
     *
     * <p>拐点处理铁律（用户要求）：到拐点必须<b>同一 tick 内</b>切到下一段，并把速度清成
     * 「<b>只有新航向分量 + 维持高度的竖直分量</b>」——上一段的横向/竖直惯性一律清零。
     * 旧实现是「先按旧段瞄准 → 命中拐点后 return」，等于拐点那一 tick 还按旧方向满速飞，
     * 加上 2.2 格提前量，很容易冲出走廊撞墙。现在：先判拐点 → 切段 + 清速度 → 同一 tick
     * 按新段重新瞄准注入，速度里不带任何旧方向残留。
     */
    /**
     * ★2.6.117（用户 2026-10-22 原话）：卡住不要"原地重起"——起点还是卡在那儿，绕法不会变；
     * 也绝不删除已经经过的拐点 —— **按原路飞回上一个拐点**，到那里重规划，
     * 并且新路径**禁止复用旧路前半段**（{@link ForbiddenSpace}）。
     *
     * @param why 卡住的原因（写日志）
     * @return true = 已开始回退（调用方应立即 return，不要再走原来的"跳过该目标"）
     */
    private boolean tryRetreat(String why) {
        if (rerouteTries >= MAX_REROUTES) return false;
        if (waypoints == null || waypoints.isEmpty()) return false;
        int last = (wpIdx > 0) ? Math.min(wpIdx - 1, waypoints.size() - 1)
                               : Math.min(wpIdx, waypoints.size() - 1);
        Vec3d corner = waypoints.get(last);
        retreatWps = new java.util.ArrayList<>();
        retreatWps.add(corner);
        retreatIdx = 0;
        retreating = true;
        rerouteTries++;
        // 禁行段 = 旧路从头到终点前 6 格（终点附近必须留出来，否则目标永远进不去）
        rerouteBlocked = new java.util.HashSet<>();
        if (legPath != null) {
            for (int i = 0; i < legPath.size() - 6; i++) rerouteBlocked.add(legPath.get(i));
        }
        System.out.println(String.format(logTag
            + " 卡住（%s）→ 按原路飞回已经经过的最后一个拐点 (%.1f,%.1f,%.1f)，到那里重新规划"
            + "（新路径禁用旧路 %d 格；第 %d/%d 次）",
            why, corner.x, corner.y, corner.z, rerouteBlocked.size(), rerouteTries, MAX_REROUTES));
        return true;
    }

    /** ★2.6.117：回退飞行 —— 直着飞回上一个拐点；到位后从那一格重新规划（新路径不含旧路）。 */
    private void doRetreat(ClientPlayerEntity p) {
        if (retreatWps == null || retreatIdx >= retreatWps.size()) {
            retreating = false;
            retreatWps = null;
            releaseDropState();
            System.out.println(logTag + " 回退到位 → 从这一格重新规划（新路径不会和刚才那段重合）");
            phase = Phase.PLAN;
            return;
        }
        Vec3d wp = retreatWps.get(retreatIdx);
        double dx = wp.x - p.getX(), dz = wp.z - p.getZ();
        double horiz = Math.hypot(dx, dz);
        if (horiz <= RETREAT_ARRIVE) { retreatIdx++; retreatStuckTicks = 0; retreatVerticalTicks = 0; return; }
        if (!p.isGliding()) { beginTakeoff("回退到上一个拐点"); return; }
        // ★2.6.257（用户 2026-11-05 批准）：**回退也要过净空检查，不许朝墙直推。**
        //   实跑：卡住 → tryRetreat → doRetreat 只算 yaw/pitch 就注入，回退方向正好是那面墙，
        //   于是每拍 Δ 恒定被服务端推回、直到 flyIntoWall 扣血。
        if (straightToCornerBlocked(p, wp)) {
            retreatVerticalTicks++;
            if (retreatVerticalTicks <= 8) {
                // 先竖直脱墙（抬 2 格），脱离后再谈水平归位
                aimFly(p.getYaw(), 90.0f);            // pitch=90 → 正上
                engine.dirFly = true;
                engine.dirSpeed = 0.45;
                syncLookNow(p);                       // ★同步真实视角 = 注入方向
                System.out.println(logTag + " 回退：到拐点 (" + (int) wp.x + "," + (int) wp.y + "," + (int) wp.z
                    + ") 的直线被挡 → 先竖直脱离 " + retreatVerticalTicks + "/8");
                return;
            }
            // 抬不起来：放弃这条回退，直接从当前位置重新规划（旧路禁用）
            retreating = false;
            retreatWps = null;
            retreatVerticalTicks = 0;
            System.out.println(logTag + " 回退：竖直也脱不开 → 放弃回退，从当前位置重新规划");
            phase = Phase.PLAN;
            return;
        }
        retreatVerticalTicks = 0;
        double dy = wp.y - (p.getY() + 0.5);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.max(0.2, horiz)));
        aimFly(yaw, MathHelper.clamp(pitch, -45.0f, 45.0f));
        engine.dirFly = true;
        engine.dirSpeed = Math.min(1.5, Math.max(0.4, horiz * 0.5));
        // ★2.6.257（用户 2026-11-05 批准）：**回退必须走引擎那条"真实视角 = 注入方向"的同步**。
        //   实跑证据：指令 yaw=-90（正西）、服务端校正 Δ 却在 X/Z 上各占一半（≈45° 错位）——
        //   说明服务端用的是另一个视角在重算，客户端每拍预测和服务端不一致 → 每拍校正。
        syncLookNow(p);
    }

    /** ★2.6.257：发一包"当前真实视角"，让服务端重算鞘翅轨迹时用的方向 = 我们注入的方向。 */
    private void syncLookNow(ClientPlayerEntity p) {
        try {
            if (mc.getNetworkHandler() == null) return;
            mc.getNetworkHandler().sendPacket(new net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket
                .LookAndOnGround(p.getYaw(), p.getPitch(), p.isOnGround(), p.horizontalCollision));
        } catch (Throwable ignored) {
        }
    }

    /**
     * ★2.6.147：末段落在 1×1 井沿上时，先在原地走正，**对齐列心之前不容许起飞**。
     *
     * <p>证据（latest.log 10:06:45–10:06:49，目标箱 19/21）：脚 y=-37.3~-38.0、
     * 位置 x/z 恒为 (-425281.42,-138953.83)、水平偏移 0.34 格；每拍都走
     * {@code fineVertical → PURE_VERTICAL}，身体压着井沿竖直下潜 → 被顶回 → {@code onGround}
     * → {@code releaseDropState()+beginLeg()} → 再起飞。循环 4 秒，12 个箱只开到 12/21。
     *
     * <p>这里只处理三个条件同时成立的那一小块：末拐点、箱在下方且还差 ≤6 格、水平偏 >0.2。
     * 用本地朝向 + 前进键做一次小步走正（仅此段，不改 2.3.41 的"落地后交给男中音"那条常规走正），
     * 40 tick 还没对正则原样回退到旧起飞路径，绝不在井沿上耗死。
     *
     * @return true = 本 tick 已用于走正，调用方不要再走"落地→重规划→起飞"
     */
    private boolean alignGroundBeforeChestTakeoff(ClientPlayerEntity p) {
        if (exitFlight || entryLanding || exitDescending || exitAirHandover) return false;
        if (chest == null || waypoints == null || waypoints.isEmpty()) return false;
        if (wpIdx != waypoints.size() - 1) return false;

        Vec3d wp = waypoints.get(wpIdx);
        double horiz = Math.hypot(p.getX() - wp.x, p.getZ() - wp.z);
        double dy = wp.y - (p.getY() + 0.5);
        // 只接管"目标在脚下、且已经到末段井口附近"的落地：目标在上方时仍按原路起飞。
        if (horiz > 1.0 || dy >= 0.0 || dy < -FINE_VERT_DOWN_ZONE) {
            chestGroundAlignIdx = -1;
            chestGroundAlignTicks = 0;
            return false;
        }
        if (horiz <= CornerApproach.FINAL_ALIGN_TOL) {
            if (chestGroundAlignTicks > 0) {
                System.out.println(String.format(logTag
                    + " 落地走正完成：水平偏移 %.2f ≤ %.1f 格 → 允许重新起飞（不再偏着下井）",
                    horiz, CornerApproach.FINAL_ALIGN_TOL));
            }
            chestGroundAlignIdx = -1;
            chestGroundAlignTicks = 0;
            return false;
        }
        if (chestGroundAlignIdx != wpIdx) {
            chestGroundAlignIdx = wpIdx;
            chestGroundAlignTicks = 0;
            PacketDedup.forceLook();
        }
        if (chestGroundAlignTicks >= CHEST_GROUND_ALIGN_MAX_TICKS) {
            System.out.println(String.format(logTag
                + " 落地走正 %d tick 仍未对齐（偏移 %.2f 格）→ 回退旧起飞路径（绝不卡死）",
                chestGroundAlignTicks, horiz));
            chestGroundAlignIdx = -1;
            chestGroundAlignTicks = 0;
            return false;
        }

        double dx = wp.x - p.getX(), dz = wp.z - p.getZ();
        double len = Math.max(1.0e-6, Math.hypot(dx, dz));
        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        p.setYaw(yaw);
        p.setPitch(0.0f);
        releaseKeys();
        mc.options.forwardKey.setPressed(true);
        // 小步补一点速度：只在井沿上这两三拍用，0.22 < 0.34，不会一脚步过列心。
        double step = Math.min(0.22, len);
        p.setVelocity(dx / len * step, p.getVelocity().y, dz / len * step);

        chestGroundAlignTicks++;
        if (chestGroundAlignTicks == 1 || chestGroundAlignTicks % 10 == 0) {
            System.out.println(String.format(logTag
                + " 落地未对齐：水平偏 %.2f 格（目标箱在下方 %.1f 格）→ 先在井沿上走正，%d/%d tick 内不起飞",
                horiz, -dy, chestGroundAlignTicks, CHEST_GROUND_ALIGN_MAX_TICKS));
        }
        return true;
    }

    private void doFly() {
        ClientPlayerEntity p = mc.player;
        // ★2.6.135（实跑 16:57:15：入城落地段"飞行路径为空 → 重规划 6 次 → 收飞"，人全程挂在原地）：
        //   入城落地段**根本不走 A\***，它的飞行由下面的 doEntryLandingDirect 负责，
        //   所以这一段的“路径判空”必须先跳过，否则会被当成开箱那套的空路径错误。
        if (entryLanding) { doEntryLandingDirect(p); return; }
        if (waypoints == null || waypoints.isEmpty()) {
            replanOrFail("飞行路径为空");
            return;
        }
        if (wpIdx >= waypoints.size()) wpIdx = waypoints.size() - 1;
        // ★2.6.117：卡住 → 正在按原路退回上一个拐点（这一段只做"飞回去"，不碰箱子逻辑）。
        if (retreating) { doRetreat(p); return; }
        // ★2.6.120：撞节点上限后先飞"线段最远交点"——到达后**悬停**，从这一点再规划到竖井。
        //   必须排在 entryLanding 落地/exitFlight 下降之前，否则会被当成真正到井而提前关鞘/下飞。
        if (shaftPartialLeg && waypoints != null && !waypoints.isEmpty()
            && p.getPos().add(0.0, ALIGN_REF_HEIGHT, 0.0).distanceTo(waypoints.get(waypoints.size() - 1))
                < SHAFT_FALLBACK_ARRIVE) {
            beginShaftFallbackReplan(p);
            return;
        }
        // ★2.6.111：入城落地段 —— 脚踩到实地就收工；落到旁边（不在目标列心 2.5 格内）
        //   → 原地重新规划到顶端方块（不换目标、不记箱子账、不俯冲）。
        if (entryLanding && p.isOnGround()) {
            double offH = Math.hypot(p.getX() - (chest.getX() + 0.5), p.getZ() - (chest.getZ() + 0.5));
            if (offH <= ENTRY_LAND_RADIUS) {
                finishEntryLanding(p, "已落到竖井列顶端方块", true);
            } else {
                System.out.println(String.format(logTag
                    + " 入城落地段：落在旁边（离目标列心 %.2f 格 > %.1f，y=%.2f）→ 原地重新规划到顶端方块",
                    offH, ENTRY_LAND_RADIUS, p.getY()));
                releaseDropState();
                phase = Phase.PLAN;
            }
            return;
        }
        // ★2.6.131（用户 2026-10-24："鞘翅控制关闭之后完全不动一小会"）：关鞘后先**静止一小会**再落。
        //   零横速 + 清竖直速度，等 ENTRY_SETTLE_TICKS 让它彻底稳住（落地不再带速度 → 不摔伤）。
        if (entryLanding && entrySettling && !p.isGliding()) {
            entrySettleTicks++;
            p.setVelocity(0.0, 0.0, 0.0);
            releaseKeys();
            if (entrySettleTicks % 4 == 1) {
                System.out.println(String.format(logTag
                    + " 入城落地段：已关鞘，静止稳住 %d/%d tick（脚 y=%.2f，速度已清零）",
                    entrySettleTicks, ENTRY_SETTLE_TICKS, p.getY()));
            }
            if (entrySettleTicks >= ENTRY_SETTLE_TICKS) {
                entrySettling = false;
                System.out.println(String.format(logTag
                    + " 入城落地段：稳住完毕（%d tick）→ 放开让它落最后一段（脚 y=%.2f）",
                    entrySettleTicks, p.getY()));
            }
            return;
        }
        // ★2.6.111：入城落地段到点关鞘后，最后约 1 格正在自由落体 —— 不要再注入任何速度，
        //   等下一 tick 的 onGround 分支收工（否则 injectSegmentVelocity 会重新 dirFly=true）。
        if (entryLanding && !p.isGliding()) {
            if (!entrySettling && p.isOnGround()) {
                finishEntryLanding(p, "已落到竖井列顶端方块", true);
            }
            return;
        }
        // ★2.6.63：出城拐点之后的竖直下降段踩到实地 → 立刻收工交回「古城飞行」。
        //   **必须排在下面"飞行中落地 → 先要路径再起飞"之前** —— 那条是开箱用的，
        //   出城下降落地时照样会进它（要路径、重新起飞），那才是 2.6.61 实跑"撒手不管、滑翔出去卡死"。
        if (exitFlight && exitDescending && p.isOnGround()) {
            finishExitDescent(p, "踩到实地");
            return;
        }

        // ★2.6.90（用户 2026-10-20："飞出竖井的过程中在空中上下飞"）：出城竖直下降段**只做一件事** ——
        //   朝井底往下飞，落到实地或超时才收工。这一段里绝不允许：
        //     · "贴墙磨"重规划（16:41:55 实跑：下降到底后被判贴墙磨 → 重新规划回拐点 -34 → 人又飞上去）；
        //     · 卡住脱困（原地抬升几格，同样是上下飞）；
        //     · 落地后"先要路径再起飞"（那是开箱用的，出城下降落地必须直接收工）。
        //   速度注入仍是进城最后一段那一条 PURE_VERTICAL，没有另造下飞手法。
        if (exitFlight && exitDescending) {
            exitDropTicks++;
            CornerApproach.Aim descentAim = injectSegmentVelocity(p);
            if (descentAim == CornerApproach.Aim.PURE_VERTICAL) zeroHorizontalVelocity();
            if (exitDropTicks >= EXIT_DROP_MAX_TICKS) {
                finishExitDescent(p, "下落超时兜底");
                return;
            }
            if (exitDropTicks % 40 == 0) {
                System.out.println(String.format(logTag + " 竖直下降中：第 %d tick，脚 y=%.2f，%s",
                    exitDropTicks, p.getY(), fmt(p.getBlockPos())));
            }
            return;
        }

        // ★★2.6.131（用户 2026-10-24 原话："地表又不是古城那样的密闭空间你搜索个什么？大平原上你给我一直搜索
        //   什么鬼？直接横着飞到竖井上方垂直下去不就好了？又没有复杂阻碍，有阻碍的就升高到没有阻碍的高度"）：
        //   **入城落地段不再搜索**。原来它走城内那套 A\*（侧向±2/上2/下1），平原上白烧 5~10 万节点还常算不出来。
        //   现在只有两件事：
        //     ① 横着飞到竖井列正上方（pitch 0，保持当前高度；前方有方块就**抬高高度**再直着飞）；
        //     ② 到了列心（≤0.2 格、横速≈0）→ 进「竖直下降」：关鞘、静止 8 tick、自由落体落到顶端方块。
        //   一套"直线 + 竖直"的状态机，取代规划器。
        //   （★2.6.135：这段已上移到 doFly 开头，入城落地不再经过任何路径判空/拐点逻辑）

        // ⓪ ★落地/脱困（2.0.237，治"卡在一个箱子上长时间不动"这个致命问题）
        //   ① 落地：人在 FLY 相位却踩到地面（实测是落在垛口墙顶上），此后水平永远被墙挡、引擎也不接管
        //      （引擎只在 isGliding() 的 tick 写速度，地面上更不会飞）→ 原地站着，重规划一百次也没用。
        //      必须**重新竖直起飞**（走引擎的起飞相位机：模拟空格 + 换鞘翅 + START_FALL_FLYING）。
        //   ② 脱困：没落地但连续 stuck 判定（位置一点不动）= 被卡在夹缝/贴墙，先原地竖直抬升 3 格，
        //      打破"同一位置 → 同一条路 → 同样卡住"的死循环，再重规划。
        if (unstickTicks > 0) {
            doUnstick(p);
            return;
        }
        if (p.isOnGround()) {
            // ★2.6.147：末段落在 1×1 井沿上、水平还差 0.2 格以上时，**先走正再起飞**。
            //   旧写法在这里无条件 releaseDropState()+beginLeg()，于是"起飞 → 偏着下落 → 又落在井沿
            //   → 再起飞"循环；先走正把身体移出井沿，下一拍自然掉进井里，正常注入继续接管。
            if (alignGroundBeforeChestTakeoff(p)) return;
            System.out.println(String.format(
                logTag + " 飞行中落地（脚 y=%.2f）→ 先要路径再起飞（地面起点稳定，正好规划）", p.getY()));
            releaseDropState();
            // ★2.0.250 修「起飞→落地→起飞」小循环：旧写法在 releaseDropState() 把 waypoints 清空之后
            //   **无条件** beginTakeoff → TAKEOFF 里 isGliding() 仍为真（鞘翅还在身上）→ 立刻转 FLY
            //   → `飞行路径为空 → 重规划`，白烧一轮还可能再落地。
            //   beginLeg() 内部已经分好：有可用预规划 → 复用它并直接起飞；否则 → 进 PLAN 老老实实规划。
            beginLeg();
            return;
        }

        // ① 拐点：到点即切段 + 清速度（同一 tick 内完成，绝不留惯性冲过去）
        boolean chestTerminalNow = shouldUseChestTerminalControl(p);
        if (!chestTerminalNow && wpIdx < waypoints.size() - 1 && cornerReached(p, wpIdx)) {
            int arrived = wpIdx;
            boolean uniqueTick = lastCornerAdvanceAge != p.age;
            boolean exitClear = segmentConnectionClear(arrived, arrived + 1);
            if (uniqueTick && exitClear) {
                wpIdx++;
                lastCornerAdvanceAge = p.age;
                turnAtCorner(arrived);
                resetStuck();
                blockedCornerIdx = -1;
                blockedCornerLogged = false;
                cornerStallIdx = -1; cornerStallTicks = 0; cornerStallLogged = false;   // ★2.3.39：补高兜底现场复位
            } else if (blockedCornerIdx != arrived || !blockedCornerLogged) {
                blockedCornerIdx = arrived;
                blockedCornerLogged = true;
                System.out.println(String.format(logTag
                    + " [拐点取证] 禁止切段 wp=%d/%d：uniqueTick=%b，到下一拐点身体连接=%b；"
                    + "保持当前段并压速，绝不跨过未验证转向",
                    arrived + 1, waypoints.size(), uniqueTick, exitClear));
            }
        }

        Vec3d from = p.getPos().add(0.0, ALIGN_REF_HEIGHT, 0.0);

        // ★2.6.152（用户 2026-10-25："路线已经规划好了就不要动，要做的是把玩家重新修正到轨道上去，
        //   发现紫线和规划路线不重合，就让玩家从自己这里按照横平竖直的飞行规则并回规划的路径上"）：
        //   偏出路径**不再重规划**（重规划会把整条路线换掉），改成沿"横平竖直"的小航段并回原路径。
        if (++cornerLineCheckTicks % CORNER_LINE_CHECK_TICKS == 0 && wpIdx < waypoints.size()) {
            Vec3d corner = waypoints.get(wpIdx);
            double dCorner = from.distanceTo(corner);
            // ★2.6.161（14:34:10 实跑：刚起飞、拐点还在 10.3 格外，紫线穿过地板被判"挡住"→
            //   **插了一段并回点**，把好好的路线改掉了，这就是"有路线却偏出去直着飞"）：
            //   只有**离拐点 ≤4 格**（已经在这一段里飞）才谈"并回轨道"；远距离的遮挡交给规划器本身，
            //   不要在这里改航点。
            if (dCorner > 1.5 && dCorner <= 4.0 && straightToCornerBlocked(p, corner)) {
                if (!rejoinPlannedPath(p, corner)) {
                    replanOrFail("玩家偏出路径、横平竖直也并不回去（距离 "
                        + String.format("%.1f", dCorner) + " 格）→ 只能重规划");
                }
                return;
            }
        }

        // ② 末拐点 = 箱列正上方（严格 chest.y+悬停高度）→ 交给 ALIGN 对位 → HOLD 驻留 → DROP
        if (wpIdx == waypoints.size() - 1 && from.distanceTo(waypoints.get(wpIdx)) < ALIGN_ENTER) {
            // ★2.6.111（用户原话："平飞到竖井列的顶端方块上落地"）：入城落地段的末拐点 =
            //   竖井列顶端方块正上方 2 格。到点**不俯冲、不放落地水**：停注入 + 关鞘，
            //   让最后约 1 格自己落到顶端方块上；下一 tick 的 onGround 分支收工交回「古城飞行」。
            if (entryLanding) {
                double distGoal = from.distanceTo(waypoints.get(wpIdx));
                if (distGoal < OPEN_ARRIVE_TOL) {
                    // ★2.6.120：3D 到点还不够 —— 垂直差 1 格时水平偏 0.4 也满足 <1.0，
                    //   旧代码这时直接关鞘，人就会滑出井口。现在先保持滑翔，等水平对准列心
                    //   （≤0.2）且水平速度收住（≤0.05）再关鞘；最多 40 tick 兜底。
                    double offH = Math.hypot(p.getX() - (chest.getX() + 0.5),
                        p.getZ() - (chest.getZ() + 0.5));
                    double hv = Math.hypot(p.getVelocity().x, p.getVelocity().z);
                    if (!entryLandingHovering) {
                        entryLandingHovering = true;
                        entryHoldTicks = 0;
                        System.out.println(String.format(logTag
                            + " 入城落地段：已到竖井列顶端上方（距目标格 %.2f 格，脚 y=%.2f）"
                            + " → 先保持鞘翅悬停对准（偏移 %.2f 格 / 水平速度 %.3f），稳定后再关鞘",
                            distGoal, p.getY(), offH, hv));
                    }
                    entryHoldTicks++;
                    if (offH <= ENTRY_HOLD_ALIGN && hv <= ENTRY_HOLD_MAX_HV) {
                        System.out.println(String.format(logTag
                            + " 入城落地段：竖井上方已停稳（偏移 %.2f 格 / 水平速度 %.3f，等待 %d tick）"
                            + " → 关鞘落最后约 1 格（不俯冲、不放落地水）",
                            offH, hv, entryHoldTicks));
                        engine.dirFly = false;
                        engine.hoverFreeze = false;
                        releaseKeys();
                        zeroHorizontalVelocity();
                        if (p.isGliding()) p.stopGliding();
                        entrySettling = true;      // ★2.6.131：关鞘后先静止一小会
                        entrySettleTicks = 0;
                        return;
                    }
                    if (entryHoldTicks >= ENTRY_HOLD_MAX_TICKS) {
                        System.out.println(String.format(logTag
                            + " 入城落地段：竖井上方悬停对准 %d tick 仍未完全停稳"
                            + "（偏移 %.2f 格 / 水平速度 %.3f）→ 兜底关鞘",
                            entryHoldTicks, offH, hv));
                        engine.dirFly = false;
                        engine.hoverFreeze = false;
                        releaseKeys();
                        zeroHorizontalVelocity();
                        if (p.isGliding()) p.stopGliding();
                        entrySettling = true;      // ★2.6.131：兜底关鞘同样先静止
                        entrySettleTicks = 0;
                        return;
                    }
                    if (entryHoldTicks == 1 || entryHoldTicks % 10 == 0) {
                        System.out.println(String.format(logTag
                            + " 入城落地段：竖井上方悬停对准 %d/%d tick（偏移 %.2f 格 / 水平速度 %.3f）",
                            entryHoldTicks, ENTRY_HOLD_MAX_TICKS, offH, hv));
                    }
                    // 还没停稳：继续走下面的 injectSegmentVelocity —— 末拐点会先 LEVEL_ALIGN
                    // 补水平偏移，对准后用 PURE_VERTICAL 把横速钉 0；不另造下飞手法。
                } else {
                    entryLandingHovering = false;
                    entryHoldTicks = 0;
                }
            }
            // ★2.6.61（用户 2026-10-13 原话："这次开箱结束规划到了竖井列，但是它导航到了拐点之后，
            //   直接撒手不管，导致滑翔出去，卡死。导航到达拐点之后，竖直向下飞，落地就停止，
            //   然后像下挖的那样，对齐竖井列的中心走过去，直到对齐，一定要先对齐，不要没有对齐就起飞。
            //   然后抬头起飞。"）：
            //   到拐点**不许撒手不管** —— 关鞘翅 + 每 tick 清水平速度 + 视角压到底，只剩竖直下落，
            //   一路落进竖井、**落地（或超时兜底）才收工交回**。收工后由「古城飞行」先对齐列心
            //   （EXIT_DIG 新硬门），对齐了才允许抬头起飞。
            if (exitFlight) {
                // ★2.6.121（用户 2026-10-23）：**中间接力点到了就别下降** —— 直接规划下一段
                //   （箱子 → 下一个箱子 → 竖井）。只有最后一段（目标是竖井）才走下面的停稳+竖直下降。
                // ★2.6.147（10:07:59 铁证：接力点 dist=1.69 > 旧门槛 1.5，于是继续往下走到
                //   exitAirHandover 分支，用最后一段井口的偏移 16.93 格判"没对正" → 原地上下抖）：
                //   中间段**绝不能进**最后一段的交接/下降逻辑；到点阈值放到 2.0，且没到点时
                //   只沿当前路径平飞（落到下面的 injectSegmentVelocity）。
                if (isExitChainIntermediate()) {
                    double distGoal = from.distanceTo(waypoints.get(wpIdx));
                    if (distGoal < EXIT_CHAIN_ARRIVE_DIST) {
                        advanceExitChain();
                        return;
                    }
                } else if (exitAirHandover) {
                    // ★2.6.130（用户 2026-10-24）：**最后一段飞到井壁段入口就空中交接**。
                    //   这里不执行任何“停稳→往下飞”的动作：保持滑翔、继续用 injectSegmentVelocity
                    //   把水平偏移对到列心；对正后直接交给「古城飞行」的竖井上升。
                    // ★2.6.147：offH 必须按**当前 exitGoal** 算。接力段上面已经排除；到了最后一段
                    //   exitGoal 才是井壁段入口/竖井列，和 chest 同格，但按目标算语义不会再串。
                    GridPathPlanner.Cell handoverCell = exitGoal != null ? exitGoal : exitShaftGoalCell;
                    double offH = handoverCell == null
                        ? Math.hypot(p.getX() - (chest.getX() + 0.5), p.getZ() - (chest.getZ() + 0.5))
                        : Math.hypot(p.getX() - (handoverCell.x() + 0.5),
                            p.getZ() - (handoverCell.z() + 0.5));
                    double hv = Math.hypot(p.getVelocity().x, p.getVelocity().z);
                    double distGoal = from.distanceTo(waypoints.get(wpIdx));
                    exitHoldTicks++;
                    if (distGoal < EXIT_AIR_HANDOVER_DIST && offH <= EXIT_COLUMN_ALIGN
                        && (p.isGliding() || p.isOnGround())) {
                        // ★2.6.158（用户 2026-10-25："当需要竖直上下的时候，你需要改变玩家的姿态变为垂直，
                        //   这也是为什么平飞进入竖井会扣血的原因"）：**交接前先把速度方向转成垂直**。
                        //   原来 offH≤0.2 就立刻交棒，那一刻水平速度还有 0.9 左右 → 斜着扎进 1×1 井口蹭井沿。
                        //   现在先 pitch=-90 + 水平速度清零，稳 3 拍（人真的在井心竖直了）再交。
                        if (exitPoseTicks < EXIT_POSE_TICKS) {
                            exitPoseTicks++;
                            aimFly(p.getYaw(), -90.0f);
                            engine.dirFly = true;
                            engine.dirSpeed = 0.0;
                            zeroHorizontalVelocity();
                            if (exitPoseTicks == 1) {
                                System.out.println(String.format(logTag
                                    + " 出城：已对正井心（偏移 %.2f 格）→ **先转垂直姿态**（pitch -90、水平速度清零）"
                                    + "稳住 %d 拍再交给竖井上升", offH, EXIT_POSE_TICKS));
                            }
                            return;
                        }
                        exitPoseTicks = 0;
                        finishExitFlightAirborne(offH, p.getY() - chest.getY(),
                            "进入井壁段入口");
                        return;
                    }
                    // ★2.6.161（14:28:59–14:29:01 实跑：`已对正井心（偏移 0.13）→ 先转垂直姿态`
                    //   每秒打三行、连打十几秒，人卡在井口不上不下）：**交接条件这一拍不满足时不许清零**
                    //   —— 否则计数 1→0→1→0 永远到不了 3 拍。只在真正偏出去（下面 >0.35 的分支）或新航段才清。
                    // ★2.6.166（18:30:07–18:30:13 实跑：这行日志一秒打三遍、连打 6 秒；上一版把注释写上了
                    //   但**这一句 `exitPoseTicks = 0;` 还留着**，等于白改）：现在真的删掉，
                    //   并且把它做成**闩锁**：一旦开始转姿态就逐拍推进到完成，不再看交接条件是否还成立。
                    if (exitPoseTicks > 0) {
                        exitPoseTicks++;
                        aimFly(p.getYaw(), -90.0f);
                        engine.dirFly = true;
                        engine.dirSpeed = 0.0;
                        zeroHorizontalVelocity();
                        if (exitPoseTicks > EXIT_POSE_TICKS) {
                            exitPoseTicks = 0;
                            finishExitFlightAirborne(offH, p.getY() - chest.getY(), "进入井壁段入口");
                        }
                        return;
                    }
                    if (exitHoldTicks == 1 || exitHoldTicks % 20 == 0) {
                        System.out.println(String.format(logTag
                            + " 出城：已到井壁段入口附近（距 %.2f 格 / 偏移 %.2f 格 / 水平速度 %.2f / y=%.2f）"
                            + " → 保持滑翔对正，*不下降*；对正后直接转竖直上升（★2.6.130）",
                            distGoal, offH, hv, p.getY()));
                    }
                } else {
                    // ★2.6.106：**先停稳再往下飞**（照箱子的 ALIGN 0.2 → HOLD 速度收 0 → DROP）。
                    if (!exitDescending) {
                        double offH = Math.hypot(p.getX() - (chest.getX() + 0.5), p.getZ() - (chest.getZ() + 0.5));
                        double hv = Math.hypot(p.getVelocity().x, p.getVelocity().z);
                        exitHoldTicks++;
                        if (offH <= EXIT_COLUMN_ALIGN && hv <= EXIT_HOLD_MAX_HV) {
                            beginExitVerticalDescent(p);
                        } else if (exitHoldTicks > EXIT_HOLD_MAX_TICKS) {
                            System.out.println(String.format(logTag
                                + " 出城：对准 %d tick 仍未停稳（偏移 %.2f 格 / 水平速度 %.2f）→ 照旧往下飞（★2.6.106 兜底）",
                                exitHoldTicks, offH, hv));
                            beginExitVerticalDescent(p);
                        } else {
                            if (exitHoldTicks == 1 || exitHoldTicks % 20 == 0) {
                                System.out.println(String.format(logTag
                                    + " 出城：已到拐点，先悬停对准 %d tick（偏移 %.2f 格 / 水平速度 %.2f / y=%.2f）"
                                    + " → 对齐且停稳了才往下飞（★2.6.106）",
                                    exitHoldTicks, offH, hv, p.getY()));
                            }
                        }
                    }
                    if (exitDescending) exitDropTicks++;
                    if (p.isOnGround()) {
                        finishExitDescent(p, "踩到实地");
                        return;
                    }
                    if (exitDescending && exitDropTicks >= EXIT_DROP_MAX_TICKS) {
                        finishExitDescent(p, "下落超时兜底");
                        return;
                    }
                    if (exitDescending && exitDropTicks % 40 == 0) {
                        System.out.println(String.format(logTag + " 竖直下降中：第 %d tick，脚 y=%.2f，%s",
                            exitDropTicks, p.getY(), fmt(p.getBlockPos())));
                    }
                }
                // ★2.6.63：**不 return** —— 落到下面 injectSegmentVelocity，走与进城最后一段
                //   同一条竖直下降注入（这才是"古城飞行怎么竖直下降就怎么下降"）。
            }
            // ★2.6.38（用户裁定原话："换一种思路，不要等了，也不要切甲了，直接沿着轨迹垂直向下飞，
            //   悬停在箱子上方一格开箱然后继续飞"）：末拐点 = 箱上悬停线格（chest.y+3，见 OPEN_HOVER_CELL；★2.6.41 由 +2 抬高一格），
            //   到点不再 ALIGN/HOLD/DROP/WALK、不换甲 —— 律悬停开箱，开完 targetFinished → beginLeg
            //   直接规划下一箱（鞘翅任何时刻不离律）。出城飞行段的收飞分支（上方 exitFlight）保持原样。
            // ★2.6.39：开箱没有 ALIGN 二次收敛 —— 先在 2.5 圈内继续俯冲，直到 <OPEN_ARRIVE_TOL 再交棒
            //   （垂直到达：脚 ≤ 线格+0.5 = chest+4.5，滑翔趴下眼高约 0.4 ⇒ 眼 ≤ chest+4.9，
            //     箱顶面 chest+0.875 ⇒ 射线 ≤3.1 < 4.5 交互距离。★2.6.41 线格由 +2 抬到 +3，
            //     按滑翔姿态重算；2.6.39 那句"脚 ≤ chest+3.5 / 射线 ≤4.25"是按站立眼高 1.62 算的保守上界，
            //     而开箱全程人是滑翔趴下的，到不了那个高度。）。
            //
            // ★★2.6.40 刀5（用户裁定"刀1+2+4+5+6"，本刀 = 主刀）：2.6.39 原来这里是一句
            //   **裸 `return`（dist >= OPEN_ARRIVE_TOL 就直接返回）** —— 它是 2.6.39「有些成功大部分失败」的根因。
            //   日志反证（2.6.39 实跑，4 箱成功 / 5 箱失败，分界线正好 = ALIGN_ENTER 2.5，**无一例外**）：
            //     · 末拐点到悬停点 3D dist < 2.5 时一进带就裸 return → 本 tick **完全不注入**，
            //       而 turnAtCorner 刚把速度清成 (0,0,0) ⇒ vy=0 且 dirYaw/dirSpeed 冻在上一段「东」；
            //     · 人因此**悬在拐点高度 10~15 tick 一动不动**（探针 y 恒 -42.93 / -43.82 / -44.81 / -44.82，
            //       vy=0.000），服务端每 tick 发一发位置+速度校正（0→5→10→15→20→25→30），
            //       5 tick 内到箱列正中心的水平偏移 0.30 → 3.33；
            //     · 之后 dist ≥ 2.5 出带才恢复注入，但此时 aim=LEVEL_ALIGN 只管水平，
            //       竖直变自由落体（vy -0.10→-0.34），一路掉到 y=-48.3（比箱子 y=-47 还低 1.3 格）
            //       → 连续 3 次大校正 → 静止同步 → 落地 y=-51 → 重规划复现 → 跳过。
            //   成功箱为什么躲得掉：末拐点离悬停点 3~4 格，**一进就是 dist>2.5，根本走不到这句 return**，
            //     injectSegmentVelocity 从第一个 tick 就在跑，带足向下动量后「穿过」本带只要 1~2 tick。
            //   同箱 A/B 铁证：-521772,-48 拐点 y=-43.5（dist 2.68 出带）→ 开成功；
            //     拐点 y=-44.5（dist 1.31 进带）→ 跳过。同箱同世界，唯一变量就是进没进这条带。
            //   改法：带内**继续往下走**（落到下面的 injectSegmentVelocity，照常瞄准 + altitudeLost /
            //     贴墙磨 / stuck / waitTicks 全链都恢复），只有真的 < OPEN_ARRIVE_TOL 才交棒开箱。
            //   这同时兑现用户设计红线「中途怎么下降避障箱子上面就怎么下降」——末段下降与中途避障
            //   走的是同一套规划路径注入，没有另造下飞手法。
            // ★2.6.71（用户 2026-10-13 原话："为什么寻路到了竖井之后长时间在空中卡死"）：
                //   **出城竖直下降段一律不走"到悬停位就开箱"这条**。
                //   2.6.70 实跑 22:41:39–22:41:45 铁证：
                //     22:41:39「已抵近出城拐点 → 往下飞」（末拐点已换成脚下方格）
                //     22:41:39「**已抵达箱上悬停位**（距末拐点 <1.0 格…）→ 悬停开箱」← 掉进这个分支
                //     22:41:45「**出城飞行段：开箱超时（120 tick 未开屏）** → 收飞」← 在半空干等 6 秒
                //   原因：下降途中人必然经过"距末拐点 <1 格"，而那个末拐点是我换过去的下方格 ——
                //   于是开箱分支被误触发，去开一个根本不会开的箱子。2.6.63 只跳过了上面"末拐点到达"
                //   那个分支，**漏了这个**。
                if (!entryLanding && !exitDescending && !exitAirHandover
                    && from.distanceTo(waypoints.get(wpIdx)) < OPEN_ARRIVE_TOL) {
                // ★2.6.43 修问题6「到位判定收紧」（2.6.42 实跑：19:27:24 交棒瞬间水平速度 0.000、
                //   vy=-1.61 —— 位置到了人还在**往下砸**，一开箱就带着下坠动量，服务端接着校正，
                //   后面就是"已开→被拽→重新进近"的反复，用户说的"停不住"）。位置到了还得停得住：
                //   水平 ≤OPEN_ARRIVE_MAX_H(0.3)（末段 PURE_VERTICAL 每 tick 钉 0，基本白给）、
                //   |vy| ≤OPEN_ARRIVE_MAX_V(0.8)（末段竖直注入 floor=0.45，到位收敛后必然落进来）。
                //   没停住 → 本 tick 继续落到下面 injectSegmentVelocity 收速（同一套下飞手法，不另造）；
                //   圈里累计 OPEN_ARRIVE_GATE_TICKS(40) tick 还没停住就强制开，绝不卡死。
                //   计数只在离带（>ALIGN_ENTER）或拆路（releaseDropState）时清零 —— 带内出圈不清，
                //   兜底按"带内累计"算，防止在圈沿反复横跳把兑底永远刷不齐。
                Vec3d arrVel = p.getVelocity();
                // ★2.6.146（实跑 21:56:04–05 铁证：6 个箱子每个都先"进悬停圈但还没停住" 20~40 tick 才开，
                //   用户看到的就是"在箱子上方疯狂上下动、没悬停住"）：
                //   **"停住"不能只看速度字段**。悬停那几拍我们注入的是 0.08 朝上（刚好扣重力），
                //   但滑翔物理会把它放成 ±0.85~1.2 的读数（21:56:04 `我们写的：速度=(0,0.080,0)`
                //   而 `实测速度=(0,0.850,0)`，同一拍位置却一格没动）；而这里要求 |vy| ≤ 0.8 ——
                //   于是"人明明停住了"被判成"还在动"，白等 40 tick 兜底，期间 0.08 顶 / 0.25 挪交替，
                //   看起来就是上下抽动。
                //   ⇒ 判据改成"速度小"**或**"位置连续 3 拍没动（<0.05 格）"：位置才是真话。
                double hvNow = Math.hypot(arrVel.x, arrVel.z);
                double hoverError = waypoints.get(wpIdx).y - (p.getY() + ALIGN_REF_HEIGHT);
                boolean inHoverBand = Math.abs(hoverError) <= CHEST_HOVER_BAND;
                boolean stillPos = false;
                if (arriveLastPos != null && p.getPos().distanceTo(arriveLastPos) < 0.05) {
                    stillPos = ++arriveStillTicks >= 3;
                } else {
                    arriveStillTicks = 0;
                }
                arriveLastPos = p.getPos();
                boolean wallContact = p.horizontalCollision
                    || horizontalContactTowardVelocity(p, arrVel);
                // “位置不动”只有在水平速度也收住时才可作为辅助判据。
                // 0.853 格/tick 顶着 1×1 箱列侧壁同样会显示 3 拍不动，那不是悬停。
                boolean stillAndFree = inHoverBand && stillPos && hvNow <= 0.45
                    && Math.abs(arrVel.y) <= CHEST_HOLD_REPORTED_MAX_V && !wallContact;
                boolean settled = inHoverBand && ((hvNow <= OPEN_ARRIVE_MAX_H
                    && Math.abs(arrVel.y) <= OPEN_ARRIVE_MAX_V) || stillAndFree);
                arriveGateTicks++;
                boolean forceOpen = inHoverBand && arriveGateTicks >= OPEN_ARRIVE_GATE_TICKS
                    && !(wallContact && hvNow > OPEN_ARRIVE_MAX_H);
                if (settled || forceOpen) {
                    System.out.println(logTag + " 已抵达箱上悬停位（距末拐点 <" + OPEN_ARRIVE_TOL
                        + " 格，水平速度=" + String.format("%.3f", hvNow)
                        + "，vy=" + String.format("%.3f", arrVel.y)
                        + "，高度差=" + String.format("%.2f", hoverError)
                        + (settled ? (stillAndFree ? "，位置稳定且未贴墙=已停住" : "，速度已收住")
                            : "，圈内 2 秒兜底强制开")
                        + "）→ 悬停开箱（鞘翅全程不离律、不换甲、不落地）");
                    arriveGateTicks = 0;
                    arriveLastPos = null;
                    arriveStillTicks = 0;
                    beginOpenOrBreak();
                    return;
                }
                if (arriveGateTicks == 1 || arriveGateTicks % 10 == 0
                        || (wallContact && hvNow > OPEN_ARRIVE_MAX_H && arriveGateTicks >= OPEN_ARRIVE_GATE_TICKS)) {
                    System.out.println(logTag + " 进悬停圈但还没停住（带内累计第 " + arriveGateTicks
                        + "/" + OPEN_ARRIVE_GATE_TICKS + " tick，水平速度="
                        + String.format("%.3f", hvNow) + "，vy=" + String.format("%.3f", arrVel.y)
                        + "，高度差=" + String.format("%.2f", hoverError)
                        + "，horizontalCollision=" + p.horizontalCollision
                        + "，wallContact=" + wallContact + "）→ 继续收速，暂不开箱");
                }
            }
            // ★2.6.40：这里**不再 return** —— 落到下面 injectSegmentVelocity，交棒带内继续注入。
        } else {
            arriveGateTicks = 0;   // ★2.6.43：离带（或还在中途段）才重新计，见上
            arriveLastPos = null;  // ★2.6.146：位置判定也一起复位
            arriveStillTicks = 0;
        }

        // ③ 按当前段注入「干净」速度（水平段 = 航向分量 + 维持高度的竖直分量；垂直段 = 纯竖直）
        CornerApproach.Aim aim = injectSegmentVelocity(p);

        // ★2.3.21（用户："在古城里的飞行：掉高度，跟着飞行也没有按照规划来，导致后面卡墙"）：
        //   **注入无效的早期识别** —— 律已经按 dirSpeed 注入，但本 tick 实际水平速度≈0，
        //   说明撞在墙上（碰撞把速度清零）或服务端把人拉回去了。日志实证（2.3.18 服务器会话
        //   19:18:52~54）：`[FlyLog][FLY] dir(yaw=-90.0 pitch=0.0 spd=0.60) vel(x=0.85…)` 之后
        //   连续三 tick `vel(x=0.00 y=0.00 z=0.00)`，人一步不动，一直顶到 41 tick 才走"卡住脱困"；
        //   同一秒还有 `[纠偏] 位置校正 #59/#62/#63 Δ=(0.00,-1.59/-1.68/-1.75,0.00)`（服务端每 tick
        //   把人往下拉 1.6~1.75 格 = 掉高度），最后 `跳过 …：服务端连续位置校正 3 次 —— 本服 AC
        //   不接受当前鞘翅律注入`。这里提前到 6 tick 就重规划，不再白顶 2 秒。
        boolean wantMove = aim != CornerApproach.Aim.PURE_VERTICAL && engine.dirSpeed > 0.3;
        double curH = Math.hypot(p.getVelocity().x, p.getVelocity().z);
        if (wantMove && curH < 0.05) {
            if (++noMoveTicks >= 6) {
                noMoveTicks = 0;
                replanOrFail("注入无效（想飞但实际水平速度≈0，多半撞墙或被服务端拉回）");
                return;
            }
        } else {
            noMoveTicks = 0;
        }

        // ③a ★垂直段铁律（2.0.235）：pitch=±90 时水平速度逐 tick 钉成 0。
        //     为什么非做不可：引擎只在 isGliding() 的 tick 写速度，而滑翔标志是服务端权威的、会闪断
        //     （日志里 glide=true/false 交替）；闪断的那些 tick 引擎一个字都不写，鞘翅/自由落体残留的
        //     横向动量照旧把玩家推走 → "人对齐了没有"这个判定每 tick 翻一次 → 实测在箱列上方左右横移
        //     （`dir(yaw=89.1… pitch=0)` / `dir(yaw=-90.9… pitch=-90)` 交替、vel x 在 ±1.15 之间翻）。
        //     2.0.234 只把对齐窗口 0.4→0.75 治不了它：横向位移根本不是我们注入的 0.6，是残留动量。
        if (aim == CornerApproach.Aim.PURE_VERTICAL) zeroHorizontalVelocity();

        // ③a2 ★2026-09-24：原来这里有一段"滑翔闪断补写"（applyAimVelocity：人没滑翔时按
        //     engine.dirYaw/dirPitch 自己写一遍注入向量，注释自认"与引擎 applyDirFly 同一套语义"）。
        //     那本身就是甲飞注入的复制品，已随甲飞一起删除。现在**唯一注入者**是鞘翅律
        //     （ElytraControlLaw，只在滑翔态接管）；滑翔标志真的掉了就走"落地/重新起飞"这条路，
        //     不再用第二种注入去糊。滑翔之所以会闪断，根因是旧的"穿脱鞘翅循环"，那条链已经停了。

        // ③b 掉高优先于"贴墙磨"：修正顶不住时立刻重规划，别白磨到 60 tick、白掉 3 格
        //     （2.0.233：掉高基准统一到 segEnterY 后，掉高超 1.5 格就先在这里被抓住）
        if (altitudeLost(p)) return;

        // ③c 贴墙磨检测：位移检测抓不到"缓慢滑动"，但"本段长时间没更接近拐点"能抓到 → 重新规划
        double distToWp = from.distanceTo(waypoints.get(wpIdx));
        if (distToWp < segBestDist - 0.5) {
            segBestDist = distToWp;
            segNoProgress = 0;
        } else if (++segNoProgress > GRIND_TICKS) {
            double lost = segEnterSet ? AltitudeGuard.lost(headY(), segEnterY) : 0.0;
            replanOrFail("本段 " + GRIND_TICKS + " tick 未更接近当前拐点（贴墙磨，距离 "
                + String.format("%.1f", distToWp)
                + (lost > 0.3 ? String.format("，同时已掉高 %.1f 格", lost) : "") + "）");
            return;
        }

        // ④ 卡住 / 超时保护（掉高已在上一步判过）
        if (stuck()) {
            startUnstick("沿规划路径飞行时卡住（连续 " + stuckTicks + " tick 未移动）");
            return;
        }
        waitTicks++;
        if (waitTicks > 600) replanOrFail("沿路径飞行超时（600 tick）");
    }

    /**
     * 卡住脱困（2.0.237）：先原地竖直抬升 {@link #UNSTICK_RISE} 格，再重规划。
     *
     * <p>为什么不能"卡住就重规划"：位置没变、世界是静态的 → A* 每次都给出同一条路
     * （日志实证：13:05:55–13:06:18 连续 6+4 次"重新规划绕行"，起盘点一直是 `-14205,-45,10467`，
     * 路径一直是同一条 20 格），于是永久循环。先把人抬上去，起点一变路径就变。
     * 同一目标最多脱困 {@link #MAX_UNSTICK} 次，超过就**结构性跳过**（不再无限重试同一个箱子）。
     */
    private void startUnstick(String why) {
        if (unstickCount >= MAX_UNSTICK) {
            skipTarget(why + "，脱困 " + unstickCount + " 次仍出不来");
            return;
        }
        unstickCount++;
        unstickFromY = mc.player.getY();
        unstickTicks = UNSTICK_TICKS_MAX;
        System.out.println(logTag + " " + why + " → 第 " + unstickCount + " 次脱困：先原地竖直抬升 "
            + UNSTICK_RISE + " 格再重规划（位置不变就会一直得到同一条路）");
    }

    /** 脱困执行体：纯竖直抬升（水平速度钉 0），抬够或超时就交回 doFly 去重规划。 */
    private void doUnstick(ClientPlayerEntity p) {
        engine.dirFly = true;
        engine.dirYaw = 0.0f;
        engine.dirPitch = -90.0f;   // 引擎约定：pitch<0 = 向上（鞘翅律按同一约定取方向）
        engine.dirSpeed = 1.7;
        p.setYaw(0.0f);
        p.setPitch(-90.0f);
        zeroHorizontalVelocity();
        unstickTicks--;
        double risen = p.getY() - unstickFromY;
        if (risen >= UNSTICK_RISE || unstickTicks <= 0) {
            System.out.println(String.format(logTag + " 脱困抬升结束（+%.1f 格，脚 y=%.2f）→ 重新规划",
                risen, p.getY()));
            unstickTicks = 0;
            replanOrFail("卡住脱困后重规划");
        }
    }

    /**
     * 「水平飞行掉高」守卫。基准 = <b>本段进入的连续头高 {@code segEnterY}</b>
     * （★2026-09-24：由脚基准改成头基准，与 {@link #altitudeHoldVy} / {@link #injectSegmentVelocity}
     * 完全同一个基准），判据与系数都在 {@link AltitudeGuard}（2.0.233 根因修复）。
     * <ul>
     *   <li>旧写法基准是「当前航点层 waypoints[wpIdx].y」，与高度保持的 segEnterY 不是一个东西：
     *       实测本段 -41.5 层进入、一路掉到 -44.6（掉 3.1 格），旧判据只算 1.6 格 &lt; 2.5 → 判不出来，
     *       先被 60 tick 贴墙磨抓走 → 日志只报"卡住"、用户看到"掉高度被方块卡住"；</li>
     *   <li>不再需要"到过本段高度"的闸门：segEnterY 本身就是「进入本段时的实际头高」，
     *       起爬阶段（垂直段）直接不判，所以不会出现 2.0.226 那种一起飞就误判的死循环；</li>
     *   <li>垂直段不判（爬升/下降本来就是段内的正常动作）；已在箱列附近（≤4 格）不判，
     *       那里由 ALIGN/HOLD 的收尾动作负责。</li>
     * </ul>
     */
    private boolean altitudeLost(ClientPlayerEntity p) {
        if (!segEnterSet) return false;
        if (isVerticalSegment(wpIdx)) return false;
        // ★2.6.145：垂直段"补横偏"时按抬升帽爬升（0.35 的速度里只有一半给 vy），
        //   本来就不该按"水平飞行掉高"处理 —— 那是这条段主动在补横偏，不是顶不住。
        if (verticalAlignActive) return false;
        // ★2.0.238：判"掉高"必须用 **本段进入头高 segEnterY**（真的比进来时低了多少），
        //   不能用 holdBaselineHead()（那是"高度保持"的目标，含计划层）—— 否则"计划层在本段上方、
        //   人正在往上爬"会被当成掉高：实测 14:23:04 就这样误触发，人正爬着被拉去重规划一程。
        if (!AltitudeGuard.mustReplan(headY(), segEnterY)) return false;
        double hzToChest = Math.hypot(chest.getX() + 0.5 - p.getX(), chest.getZ() + 0.5 - p.getZ());
        if (hzToChest <= 4.0) return false;
        startUnstick(String.format(
            "水平飞行掉高 %.1f 格（头高 %.1f 比本段进入头高 %.1f 低，抬升上限 %.2f/tick 仍顶不住）",
            AltitudeGuard.lost(headY(), segEnterY), headY(), segEnterY, AltitudeGuard.MAX_HOLD_BIG));
        return true;
    }

    /**
     * 拐点是否已到。转向拐点（进出两段方向不同）必须<b>基本走到拐点格中心</b>或已越过才算到，
     * 不允许 2 格提前转——提前转就是在旧走廊里横着拐，正是"冲出撞墙"的来源。
     * 同向直行的中间点仍用较宽的 {@link #WP_ARRIVE}（早切更顺）。
     *
     * <p>越界判定改用<b>进来方向</b>（本段是朝哪飞过来的），横向漂移不会像原来那样被误判成"越过"。
     */
    private boolean cornerReached(ClientPlayerEntity p, int idx) {
        Vec3d cur = waypoints.get(idx);
        Vec3d body = p.getPos().add(0.0, ALIGN_REF_HEIGHT, 0.0);
        boolean turn = isDirectionChange(idx);
        Vec3d in = incomingDir(idx);
        double dist = (in != null && isVerticalDir(in)) ? body.distanceTo(cur) : Math.hypot(body.x - cur.x, body.z - cur.z);
        if (turn) {
            boolean passedIncoming = in != null && body.subtract(cur).dotProduct(in.normalize()) > 0.30;
            // ★2.6.245（B · 到达判据收紧）：**不再"离拐点 2.2 格就算到了"。**
            //   实跑 2026-11-04 16:17:04：同一秒连到 7/10、8/10、9/10 三个拐点，而它们的 z 只差
            //   2 格和 1 格 —— 说明人是"站在三个拐点中间"就把三个都判成到了（容差 ≈2.2 格 > 拐点间距）。
            //   判到之后 `incomingDir` 指的是"还没飞过的那一段"，于是 turnAtCorner 按错的轴转头，
            //   人朝墙飞、`flyIntoWall -6.5`。容差必须**小于拐点间距**，否则到达判据自欺欺人。
            boolean arrived = dist < Math.min(0.75, CornerApproach.arriveTolerance(true, WP_ARRIVE)) || passedIncoming;
            // ★2.3.39（用户："两条线本来就不在一个高度基准上，为什么要有分别，就是为了诊断什么段掉了高度，
            //   要在这里把他改掉不掉高度啊"）：**竖直段的拐点必须"高度上也到了"才算到**。
            //   原来只看 3D 距离（`arriveTolerance`≈2.2 量级），爬到顶上还差 0.6~0.9 格也算"已到"
            //   → 下一段平飞只能拿 `AltitudeGuard.holdVy` 的 0.15/tick 慢慢补（日志里 `维持高度 vy=0.150`
            //   反复出现就是这个债），表现出来就是"平飞一直在掉、紫线跟红线对不上"。
            //   现在：竖直进来的拐点，高度差 > `VERT_ARRIVE_TOL` 就不算到 —— 继续爬，直到真的到层。
            //   兜底：同一个拐点"横向已到但高度差一直不下来"持续 `VERT_ARRIVE_STALL` tick（被方块顶住等）
            //   → 放行并打日志，绝不在这里卡死。
            if (arrived && in != null && isVerticalDir(in)) {
                double dyErr = Math.abs(body.y - cur.y);
                if (dyErr > VERT_ARRIVE_TOL) {
                    if (cornerStallIdx != idx) { cornerStallIdx = idx; cornerStallTicks = 0; }
                    if (++cornerStallTicks > VERT_ARRIVE_STALL) {
                        if (!cornerStallLogged) {
                            cornerStallLogged = true;
                            System.out.println(logTag + " 拐点 " + (idx + 1) + "/" + waypoints.size()
                                + " 高度差 " + String.format("%.2f", dyErr) + " 格持续 " + VERT_ARRIVE_STALL
                                + " tick 补不上去（多半被方块顶住）→ 放行切段，不再死等");
                        }
                    } else {
                        return false;   // 没到层，继续飞这一段
                    }
                }
            }
            return arrived;
        }
        Vec3d out = segmentDirAt(idx);
        boolean passedOut = out.lengthSquared() > 1e-8 && body.subtract(cur).dotProduct(out.normalize()) > 0.30;
        // ★2.6.245（B）：非转向拐点同样收紧 —— 容差必须小于拐点间距，否则一次会连跳好几段。
        return dist < Math.min(0.75, WP_ARRIVE) || passedOut;
    }

    /** 拐点切段前验证“当前拐点 → 下一拐点”的身体连接；路径规划声称无碰撞，这里在运行时再核一次。 */
    private boolean segmentConnectionClear(int fromIdx, int toIdx) {
        if (waypoints == null || fromIdx < 0 || toIdx <= fromIdx || toIdx >= waypoints.size()) {
            return false;
        }
        Vec3d a = waypoints.get(fromIdx);
        Vec3d b = waypoints.get(toIdx);
        return bodyClear(
            MathHelper.floor(a.x), MathHelper.floor(a.y), MathHelper.floor(a.z),
            MathHelper.floor(b.x), MathHelper.floor(b.y), MathHelper.floor(b.z));
    }

    /** idx 处是不是「要转向」的拐点（进出两段方向不同，含反向）。idx=0（起点）按拐点处理。 */
    private boolean isDirectionChange(int idx) {
        if (idx <= 0) return true;
        return directionCode(segmentDirAt(idx - 1)) != directionCode(segmentDirAt(idx));
    }

    /** 方向编码：0=东 1=西 2=上 3=下 4=南 5=北（按主轴取）。 */
    private static int directionCode(Vec3d d) {
        double ax = Math.abs(d.x), ay = Math.abs(d.y), az = Math.abs(d.z);
        if (ay >= ax && ay >= az) return d.y >= 0 ? 2 : 3;
        if (ax >= az) return d.x >= 0 ? 0 : 1;
        return d.z >= 0 ? 4 : 5;
    }

    private static boolean isVerticalDir(Vec3d d) {
        int code = directionCode(d);
        return code == 2 || code == 3;
    }

    private static String directionName(int code) {
        return switch (code) {
            case 0 -> "东"; case 1 -> "西"; case 2 -> "上";
            case 3 -> "下"; case 4 -> "南"; default -> "北";
        };
    }

    /** 第 idx 段的方向（idx → idx+1）；已是最后一段（无后继）时取上一段方向。 */
    private Vec3d segmentDirAt(int idx) {
        int n = waypoints.size();
        if (idx >= 0 && idx + 1 <= n - 1) return waypoints.get(idx + 1).subtract(waypoints.get(idx));
        if (idx - 1 >= 0) return waypoints.get(idx).subtract(waypoints.get(idx - 1));
        return Vec3d.ZERO;
    }

    /** 拐点 idx 的「进来方向」（idx-1 → idx）；起点（idx=0）返回 null。 */
    private Vec3d incomingDir(int idx) {
        return idx <= 0 ? null : segmentDirAt(idx - 1);
    }

    /**
     * 到拐点：<b>把速度清干净</b>——只保留 ①新航向方向上的速度分量 ②维持高度所需的竖直分量；
     * 上一段的横向分量、反向分量、多余的竖直分量全部清零。
     *
     * <p>注意（2.0.226 实测）：甲飞引擎在 {@code PlayerEntity.travel} 的 HEAD 里用
     * 「瞄准方向 × speed」<b>整向量覆盖</b>速度，所以这里写的速度<b>同一 tick 就会被覆盖</b>。
     * 真正决定速度成分的是 {@link #injectSegmentVelocity} 的瞄准方式 —— 本方法只是
     * 「引擎这一 tick 没写速度」（未滑翔 / 起飞窗）时的兜底，不能当主要手段。
     */
    private void turnAtCorner(int arrivedIdx) {
        ClientPlayerEntity p = mc.player;
        Vec3d before = p.getVelocity();
        Vec3d dir = travelDir();   // 切段后的行进方向（= 刚走过的那一段的出发方向）
        int code = directionCode(dir);
        boolean vertical = isVerticalDir(dir);
        double along;
        double keepY;
        if (vertical) {
            along = 0.0;
            keepY = before.y;   // 垂直段：只留竖直分量，水平分量一律清零
            p.setVelocity(0.0, keepY, 0.0);
        } else {
            double len = Math.hypot(dir.x, dir.z);
            double ux = len > 1e-6 ? dir.x / len : 0.0;
            double uz = len > 1e-6 ? dir.z / len : 0.0;
            // 只有"顺着新航向"的分量留下；横向分量、反向分量（沿<0）一律丢
            along = Math.max(0.0, before.x * ux + before.z * uz);
            keepY = altitudeHoldVy(p);   // 水平段恒 0（脚基准铁律）
            p.setVelocity(ux * along, keepY, uz * along);
        }
        lastTurnAge = p.age;
        lastTurnDir = dir.lengthSquared() > 1.0E-8 ? dir.normalize() : Vec3d.ZERO;
        System.out.println(String.format(
            logTag + " [拐点取证] %d/%d 已到 %s：age=%d，切前速度 (%.2f,%.2f,%.2f) → "
                + "新航向 %s，保速 %.2f、vy=%.3f，下一段连接已验证",
            arrivedIdx + 1, waypoints.size(),
            String.format("%.1f,%.1f,%.1f", waypoints.get(arrivedIdx).x, waypoints.get(arrivedIdx).y, waypoints.get(arrivedIdx).z),
            p.age, before.x, before.y, before.z, directionName(code), along, keepY));
        markSegmentStart();   // 新一段：重置进入高度基准与贴墙磨计数
    }

    /** 切到新的一段（起飞/过拐点/新路径）：记下本段进入<b>头高</b>基准，并重置贴墙磨计数。 */
    private void markSegmentStart() {
        ClientPlayerEntity p = mc.player;
        segEnterY = p == null ? 0 : headY();
        segEnterSet = p != null;
        alignVerticalIdx = -1;   // 新一段：清掉"已纯竖直"滞回状态
        segNoProgress = 0;
        segBestDist = Double.MAX_VALUE;
    }

    /**
     * 现在这一段的行进方向 = 「<b>进来方向</b>」（上一个拐点 → 当前拐点）。
     *
     * <p>铁律：飞向 {@code waypoints[wpIdx]} 时，速度的轴必须按<b>怎么飞过来的</b>那段算，
     * 绝不能按「本拐点出发方向」算。2.0.226 就是把这个搞反了：转向拐点的进/出两段方向不同，
     * 于是"朝拐点飞"的最后一段被当成下一段的轴来飞（水平进来的拐点却按纯竖直去凑）——
     * 结果永远到不了拐点 → 目标点由上方变下方 → 方向反转 → 原地上下弹（日志 setY 在 ±1.7 反复翻）。
     * 起点（无进来方向）才退回用本拐点出发方向。
     */
    private Vec3d travelDir() {
        Vec3d in = incomingDir(wpIdx);
        return in != null ? in : segmentDirAt(wpIdx);
    }

    /**
     * 维持高度不变的竖直分量（拐点清速度时用）：走 {@link AltitudeGuard#holdVy}，
     * 与 {@link #injectSegmentVelocity} 用<b>同一个基准和同一组系数</b>。
     *
     * <p>★2026-09-24：基准从"脚高"改成 <b>{@link #headY()}（头高）</b>——
     * 用户规则「水平规划以头部 y 为基准点」。线格 = 头格，所以本段计划层的头高 = 该格中心 {@code y+0.5}。
     */
    private double altitudeHoldVy(ClientPlayerEntity p) {
        // 垂直段（爬升/下降）不做"水平段高度保持"：它的目标是换层，用高度基准会把爬升抵消。
        if (isVerticalSegment(wpIdx)) return 0.0;
        return AltitudeGuard.holdVy(headY(), holdBaselineHead());
    }

    /**
     * 水平段"维持高度"的基准头高 = <b>max(本段进入头高, 本段计划层的头高)</b>。
     *
     * <p>★2026-09-24：线格由 {@link #headY()} 决定（头所在方块），所以"计划层头高"= 该格中心
     * {@code waypoints[wpIdx].y + 0.5}（旧模型是脚基准，取的是 {@code y - 0.5}）。
     * 取较高者：既保留"同一段内不逐 tick 追层"的不抖铁律，又保证人在计划层下方时一定会往上补。
     */
    private double holdBaselineHead() {
        double planLayerHead = waypoints.get(wpIdx).y + 0.5;
        if (!segEnterSet) return planLayerHead;
        // ★2.6.242（"越飞越高"的根除）：**基准以计划层为准，进入高度不再向上棘轮。**
        //   旧写法是 max(进入头高, 计划层头高)：只要某一段"进得比计划高"（爬升过冲一格就够了），
        //   基准就钉在那个高值上，这一段不降；下一段再记住一次更高的进入高度 → **一段一段往上棘轮**，
        //   最后就变成"远高于规划高度还在水平飞"。
        //   实跑（2026-11-03 21:0x）：`维持高度 vy=0.350` 出现 13 次，全是"低于基准就 +0.35 补"，
        //   可基准本身已经偏高，于是只补不降。
        //   现在以计划层为准：人高了就由 holdVy 给向下的分量，自己降回规划层。
        return planLayerHead;
    }

    /**
     * 按当前段注入速度，两个要点：
     * <ol>
     *   <li><b>瞄准方式按"人到 waypoint 的实际相对位置"选</b>（{@link CornerApproach#aimFor}）：
     *       垂直段但横向还没对齐 → <b>先平飞补齐水平偏移</b>，对齐了才纯竖直 —— 旧写法按段轴写死，
     *       垂直段对着一个横向偏移的拐点纯上下凑，水平偏移永不变 → 原地上下弹死；</li>
     *   <li><b>水平段 pitch 恒 0</b>（脚基准铁律），竖直分量只用于垂直段/补偏移。</li>
     * </ol>
     * 另外接近转向拐点时按 {@link CornerApproach#approachSpeed} 把速度压到引擎下限，
     * 保证"一步 0.6 格"必定落进到达阈值。
     */
    /**
     * 飞行姿态分派器：中途竖向、普通水平航线、箱顶开箱是三个互斥控制器。
     * 进入箱顶范围后不再经过普通航线的拐点/yaw 重算逻辑。
     */
    private CornerApproach.Aim injectSegmentVelocity(ClientPlayerEntity p) {
        if (shouldUseChestTerminalControl(p)) {
            return injectChestTerminalVelocity(p);
        }
        if (!entryLanding && !exitFlight && isVerticalSegment(wpIdx)) {
            return injectRouteVerticalVelocity(p);
        }
        return injectRouteHorizontalVelocity(p);
    }

    private boolean shouldUseChestTerminalControl(ClientPlayerEntity p) {
        if (p == null || chest == null || waypoints == null || waypoints.isEmpty()
                || entryLanding || exitFlight) return false;
        if (chestTerminalControllerActive) return true;
        if (wpIdx != waypoints.size() - 1) return false;
        Vec3d finalWp = waypoints.get(waypoints.size() - 1);
        return p.getPos().distanceTo(finalWp) <= FINE_VERT_DOWN_ZONE;
    }

    /**
     * 箱顶专用控制器：先水平对位，再按旧版“刹车两拍、下降一拍”接近悬停层。
     * 进入 ±{@link #CHEST_HOVER_BAND} 后只给抵消重力的微小上推，绝不继续向下压进箱子。
     */
    private CornerApproach.Aim injectChestTerminalVelocity(ClientPlayerEntity p) {
        Vec3d wp = waypoints.get(waypoints.size() - 1);
        double dx = chest.getX() + 0.5 - p.getX();
        double dz = chest.getZ() + 0.5 - p.getZ();
        double h = Math.hypot(dx, dz);
        double verticalError = wp.y - (p.getY() + ALIGN_REF_HEIGHT);

        if (!chestTerminalControllerActive) {
            chestTerminalControllerActive = true;
            chestTerminalYaw = MathHelper.wrapDegrees(
                (float) Math.toDegrees(Math.atan2(-dx, dz)));
            chestTerminalPitch = verticalError >= 0 ? -90.0f : 90.0f;
            chestTerminalTicks = 0;
            System.out.println(String.format(logTag
                + " [箱顶控制器] 接管 wp=%d/%d：水平偏移 %.2f 格，高度差 %.2f 格",
                wpIdx + 1, waypoints.size(), h, verticalError));
        }

        if (h > 0.20) {
            chestTerminalYaw = MathHelper.wrapDegrees(
                (float) Math.toDegrees(Math.atan2(-dx, dz)));
            double speed = Math.min(0.15, Math.max(0.05, h * 0.45));
            chestTerminalTicks = 0;
            aimFly(chestTerminalYaw, 0.0f);
            engine.hoverFreeze = false;
            engine.dirFly = true;
            engine.dirSpeed = speed;
            engine.law.debugCaller = phase.name() + "/chest-align";
            engine.law.debugWaypointDistance = h;
            return CornerApproach.Aim.LEVEL_ALIGN;
        }

        double speed;
        if (verticalError < -CHEST_HOVER_BAND) {
            // 目标在上方，实际需要下降：沿用旧版节拍，避免连续满速下潜穿过悬停层。
            chestTerminalPitch = 90.0f;
            boolean stepNow = (++chestTerminalTicks % FINE_VERT_BRAKE_TICKS) == 0;
            speed = stepNow ? FINE_VERT_STEP_SPEED : FINE_VERT_BRAKE_V;
        } else if (verticalError > CHEST_HOVER_BAND) {
            chestTerminalPitch = -90.0f;
            chestTerminalTicks = 0;
            speed = MathHelper.clamp(Math.abs(verticalError) * 0.5, FINE_VERT_STEP_SPEED, 0.60);
        } else {
            // 已进入悬停层：只用 0.08 向上抵消重力，位置不动，等待开箱闸门确认停稳。
            chestTerminalPitch = -90.0f;
            chestTerminalTicks = 0;
            speed = OPEN_HOLD_V;
        }

        aimFly(chestTerminalYaw, chestTerminalPitch);
        engine.hoverFreeze = false;
        engine.dirFly = true;
        engine.dirSpeed = speed;
        engine.law.debugCaller = phase.name() + "/chest-vertical";
        engine.law.debugWaypointDistance = h;

        if (chestTerminalTicks == 1 || chestTerminalTicks % 10 == 0) {
            System.out.println(String.format(logTag
                + " [箱顶控制器] 接近：水平 %.2f 格、高度差 %.2f、pitch=%.0f、speed=%.2f、vy=%.3f",
                h, verticalError, chestTerminalPitch, speed, p.getVelocity().y));
        }
        return CornerApproach.Aim.PURE_VERTICAL;
    }

    /** 普通航线竖向控制器：先水平对正，再锁定 yaw 与俯仰符号直到离开本竖向段。 */
    private CornerApproach.Aim injectRouteVerticalVelocity(ClientPlayerEntity p) {
        Vec3d wp = waypoints.get(wpIdx);
        Vec3d from = p.getPos().add(0.0, ALIGN_REF_HEIGHT, 0.0);
        double dx = wp.x - from.x;
        double dz = wp.z - from.z;
        double h = Math.hypot(dx, dz);
        double dy = wp.y - from.y;

        if (h > 0.20) {
            float yaw = MathHelper.wrapDegrees(
                (float) Math.toDegrees(Math.atan2(-dx, dz)));
            double speed = Math.min(0.15, Math.max(0.05, h * 0.45));
            injectDirection(yaw, 0.0f);
            engine.hoverFreeze = false;
            engine.dirFly = true;
            engine.dirSpeed = speed;
            verticalAlignActive = true;
            return CornerApproach.Aim.LEVEL_ALIGN;
        }

        verticalAlignActive = false;
        if (routeVerticalIdx != wpIdx) {
            routeVerticalIdx = wpIdx;
            routeVerticalYaw = p.getYaw();
            routeVerticalPitch = dy >= 0.0 ? -90.0f : 90.0f;
            System.out.println(String.format(logTag
                + " [航线竖向控制器] 接管拐点 %d/%d：高度差 %.2f，俯仰 %.1f",
                wpIdx + 1, waypoints.size(), dy, routeVerticalPitch));
        }
        if (dy > 0.6) routeVerticalPitch = -90.0f;
        else if (dy < -0.6) routeVerticalPitch = 90.0f;

        double speed = MathHelper.clamp(Math.abs(dy) * 0.5, 0.25, 0.60);
        // 非开箱竖向段只改变注入方向，保留玩家当前实际姿态；
        // 实际视角只在箱顶控制器进入悬停/开箱阶段时修改。
        injectDirection(routeVerticalYaw, routeVerticalPitch);
        engine.hoverFreeze = false;
        engine.dirFly = true;
        engine.dirSpeed = speed;
        return CornerApproach.Aim.PURE_VERTICAL;
    }

    private CornerApproach.Aim injectRouteHorizontalVelocity(ClientPlayerEntity p) {
        Vec3d from = p.getPos().add(0.0, ALIGN_REF_HEIGHT, 0.0);
        Vec3d wp = waypoints.get(wpIdx);
        if (p.age - lastTurnAge <= 3 && lastTurnDir.lengthSquared() > 1.0E-8) {
            Vec3d velocity = p.getVelocity();
            double actualH = Math.hypot(velocity.x, velocity.z);
            double desiredH = Math.hypot(lastTurnDir.x, lastTurnDir.z);
            if (actualH > 0.15 && desiredH > 1.0E-6
                    && p.age - lastTurnVelocityMismatchAge >= 10) {
                double dot = (velocity.x * lastTurnDir.x + velocity.z * lastTurnDir.z)
                    / (actualH * desiredH);
                if (dot < 0.25) {
                    lastTurnVelocityMismatchAge = p.age;
                    System.out.println(String.format(logTag
                        + " [拐点取证] 转向后速度未跟上：age=%d，实际 (%.3f,%.3f,%.3f)，"
                        + "新航向点积=%.2f → 本 tick 仍按新段重新注入",
                        p.age, velocity.x, velocity.y, velocity.z, dot));
                }
            }
        }
        boolean turn = isDirectionChange(wpIdx);
        // ★2.6.243：**最小推进步**。0.60 地板删掉后必须由我们自己守住这条地基 ——
        //   "一步 ≥0.25 格"才能保证在到达窗口内真的推进、不会 Zeno 收敛。
        final double MIN_STEP = 0.25;
        double dx = wp.x - from.x, dz = wp.z - from.z;
        double horiz = Math.hypot(dx, dz);
        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        double speed = Math.max(0.45, Math.min(1.7, horiz * 0.6));
        speed = CornerApproach.approachSpeed(speed, from.distanceTo(wp), turn);
        // ★2.0.237：爬升/平飞不能只看"计划里这一段是什么轴"，还得看**实际还差多少高度**。
        //   实测（13:05:52 那次）：计划里这一段是水平的，但人因为起飞没爬到层、又一路下沉，
        //   按"水平"飞就永远贴地飞 → 一头撞进垛口墙、最后落在墙顶上彻底卡死。
        double dyToWp = wp.y - from.y;
        boolean needClimb = Math.abs(dyToWp) > VERT_OFFSET_MIN;
        boolean needClimbBig = Math.abs(dyToWp) > VERT_OFFSET_FORCE;
        boolean vertical = isVerticalSegment(wpIdx) || needClimb;
        // ★2.6.143：**真的要上下**的段 = 计划里就是垂直段，或高度差 > VERT_OFFSET_FORCE 必须先竖直拔/降。
        //   只有这种段才吃"进一格空间前的 0.2 对齐"；水平巡航里顺带 1 格高度修正（needClimb 但不 big）
        //   不算 —— 否则整段巡航都被压成 0.35 的慢速，那不是对齐，那是全程减速。
        boolean verticalMove = isVerticalSegment(wpIdx) || needClimbBig;
        // ★2.0.234：对齐窗口必须和平飞步长配套（窗口 ≥ MIN_ALIGN_TOL=0.75 才能让"一步 0.6"两步内落进去），
        //   并且带滞回（已经纯竖直了，偏移涨到 KEEP_ALIGN_TOL 才退回平飞）——
        //   旧写法用设置里的 0.4 当窗口、平飞一步却有 1.2 格 → 每 tick 跨过窗口、瞄准反向 180°，
        //   实跑表现为"开完箱在箱列上方左右横移 3 秒才继续爬升"。
        // ★2.6.40 刀4（用户裁定"刀1+2+4+5+6"）：**只在末拐点**（= 箱上悬停线格，本段的终点）把对齐
        //   窗口从 effectiveAlignTol(≥0.75) 收到 0.2、平飞补偏移步长从 0.6 收到 0.35；
        //   中途走廊一律走原路（0.75 / 0.6 不动）。理由与数据见 CornerApproach.FINAL_ALIGN_TOL 注释 ——
        //   末段要落到箱列正中心，而实测进末段时偏移只有 0.09~0.84（亚格级），
        //   0.75 的窗等于"偏 0.6 格也算对齐"，放行下去就是偏着下潜。
        //   步长 0.35 是配套的：0.35 < 2×0.2 = 0.4，仍满足本工程"一步 < 2×窗口"的不变式；
        //   而且末段 hz ≤ NEAR_TARGET_DIST=6 → applyApproachPolicy 已把律的 amountFloor 压到 0.05，
        //   所以 dirSpeed=0.35 真能按 0.35 注入（中途 hz>6 时 floor 仍是 0.6，行为完全不变）。
        boolean finalWaypoint = wpIdx == waypoints.size() - 1;
        // ★2.6.143（用户 2026-10-24 原话："我要的是竖直方向的对齐！就是要进一格空间做的准备！
        //   我是说任何上下的部分都要对齐！"）：**只要这一段要上下走，对齐窗口一律用 0.2**，
        //   不再分"末拐点 0.2 / 中段 0.75"。
        //   2.6.40 那刀只给末拐点开了 0.2，中段的垂直段还是 0.75 的宽窗 —— 等于"偏 0.6 格也算对齐"，
        //   然后人带着 0.6 的横偏直接起落，就是**斜着扎进一格空间**（用户说的"没有做进一格空间的准备"）。
        //   只要 vertical（计划是垂直段 / 实际还差高度）就压到 FINAL_ALIGN_TOL=0.2，
        //   补偏移步长配套用 FINAL_ALIGN_STEP=0.35（0.35 < 2×0.2 = 0.4，仍满足"一步 < 2×窗口"）。
        //   滞回也一起去掉：宽窗时代的 KEEP_ALIGN_TOL=1.0 会让"已经竖直"的人带着 0.9 的偏移继续上下，
        //   跟"进一格空间前必须对正"直接冲突 —— 0.2 的窗口每拍重判，宁可多补两下平飞。
        double alignWindow = verticalMove
            ? CornerApproach.FINAL_ALIGN_TOL
            : CornerApproach.effectiveAlignTol(alignTol.get(), finalWaypoint);
        // ★2.6.145（实跑 21:49:27–32 铁证：人卡在 (1647052.59,-39,x) 上下抖、掉高 16.8 格、连续 3 次脱困）：
        //   **对齐没做完之前，一个竖直动作都不许做**；而且对齐时速度必须真能压下去（见下面的 floor 与 pitch 帽）。
        //   2.6.143 只把窗口收成 0.2，瞄准链里 needClimbBig 仍然抢在前面直接给 PURE_VERTICAL ——
        //   于是 "差 7 格 → 纯竖直下降 1.55 下潜 → 差 ≤2.5 → 转 LEVEL_ALIGN 补横偏 → 可 0.35 的速度
        //   配上满幅抬头公式算出 pitch=-90（cos=0，横向分量 0）→ 只往上爬、横偏一点没补 → 又变成差 7 格 …
        //   —— 每拍翻面，位置一格不动。这就是"每一次上升下降都连续卡"的现场。
        //   现在：垂直段只有两种瞄准，二选一，不存在第三种：
        //     horiz ≤ 0.2 → PURE_VERTICAL（真上下）；否则 → LEVEL_ALIGN（只补横偏，绝不起落）。
        //   兜底：同一个拐点补了 V_ALIGN_STALL_TICKS 拍还没进窗（墙角顶住/被方块挡），窗口放宽到 0.6 放行，
        //   绝不在墙角耗死。
        if (vAlignIdx != wpIdx) {
            vAlignIdx = wpIdx;
            vAlignTicks = 0;
            vAlignLoosened = false;
        }
        boolean allowVerticalNow = verticalMove && horiz <= alignWindow;
        if (verticalMove && !allowVerticalNow && ++vAlignTicks > V_ALIGN_STALL_TICKS) {
            allowVerticalNow = horiz <= V_ALIGN_LOOSE_TOL;
            if (allowVerticalNow && !vAlignLoosened) {
                vAlignLoosened = true;
                System.out.println(String.format(logTag
                    + " ★2.6.145 垂直段对齐 %d tick 仍未到 %.1f 格（现在 %.2f 格）→ 放宽到 %.1f 格先行上下（拐点 %d/%d）",
                    vAlignTicks, alignWindow, horiz, V_ALIGN_LOOSE_TOL, wpIdx + 1, waypoints.size()));
            }
        }
        verticalAlignActive = verticalMove && !allowVerticalNow;
        boolean alreadyVertical = vertical && alignVerticalIdx == wpIdx
            && alignWindow > CornerApproach.FINAL_ALIGN_TOL;
        // ★2.6.47（用户裁定原话："下去、停、开箱，上去，就这么简单啊！"）：**到点就是"停"**。
        //   实跑（2.6.46 包，15:04:13.80–14.30 逐帧）：人已经飞到箱上悬停格了，末段竖直那条
        //   「±90 每帧翻一次」还在照旧注入 —— 俯仰角 90 ↔ -90 一帧一变，人在 -43.6 ~ -44.4 之间
        //   上下颠 0.4 格、5 下连着翻（"反复上下颠倒"的现场，逐帧见 behavior_20261013_150259.log）。
        //   根子就一句：速度地板 0.45，差多少都走 0.45，一步必过头、下一帧就翻面。
        // ★2.6.90：出城竖直下降段**不套用**“到点就停”的悬停规则 —— 那套是给开箱用的（把人顶在箱子上方）。
        //   下降段套上去的后果（16:41:52–16:42:00 实跑）：人到井底上方 0.55 格就改成 0.08 速度朝上顶，
        //   vy 恒 +0.85、位置被服务端每拍拉回，永远不 onGround → 收不了工。
        // ★2.6.120：入城落地不套"到点就停"的箱上悬停 —— 它需要先用 LEVEL_ALIGN
        //   把水平偏移补到井列中心 0.2 格内，再由 doFly 的稳定闸门关鞘。
        //   （出城竖直下降同样不套，原判据保留。）
        // ★2.6.142（用户 2026-10-24："这个对齐，在任何需要上下的部分都是有用的"）：把"对齐"拆成两档用。
        //   2.6.135 当年把"停"从 3D<1.0 放宽成"水平 ≤1 格也停"，闯的祸是"停"那一支死写朝上 0.08 ——
        //   人在悬停格上方 5 格也只会往上顶（21:22:19 实跑：偏移 0.20、y=-38.77 vs 悬停格 -44、
        //   dirSpeed=0.08 dirPitch=-90、41 tick 不动 → 脱困 → 跳过，城内 0 箱）。
        //   2.6.141 把放宽整条收回去，近距离又变回"瞄准就冲"（下潜 0.85~0.96 格/拍，1.0 的窗口 1~2 拍穿过），
        //   正对着箱子所在那"一格空间"扎进去就出不来。
        //   ⇒ 2.6.143 起：**任何上下都算**（不再只看末拐点），但"细接近"只吃最后 {@link #VERT_OFFSET_FORCE}=2.5 格：
        //     · holdingAtChest（3D < OPEN_ARRIVE_TOL）= **停**：朝上 0.08 原地悬停等开箱（2.6.47 原样，一字不改）；
        //     · fineVertical（垂直段 + 水平 ≤0.2 格 + 下差 ≤6 格 / 上差 ≤2.5 格）= **细接近**：竖直方向按
        //       {@link #FINE_VERT_BRAKE_TICKS} 节拍"顶住 2 拍、朝目标挪 1 步"，进"一格空间"之前把动量收干净；
        //     · 更远的那一段仍走正常竖直速度（不然长距离爬升/下降会变得极慢），但对齐窗口同样已压到 0.2。
        // ★2.6.145：横偏一律按"玩家中心 → 拐点格中心"算（wp 本身就是格中心坐标，
        //   原来减 0.5 量的是格子角，等于把 0.2 的窗放宽成 0.7，跟窗口判据对不上）。
        double horizNow = Math.hypot(p.getX() - wp.x, p.getZ() - wp.z);
        boolean holdingAtChest = finalWaypoint && !(exitFlight && exitDescending)
            && !entryLanding
            && from.distanceTo(wp) < OPEN_ARRIVE_TOL;
        // ★2.6.144（实跑 21:45:39–47 铁证：中段竖直上升/下降每拍翻面、人卡在原地上下抖）：
        //   这套"顶住 2 拍 + 挪一步"只能在**末拐点**用，中段一律不许用。原因是引擎注入下限：
        //   律的 amountFloor 由 applyApproachPolicy 按"到末点水平距离 hz"决定，hz ≤ NEAR_TARGET_DIST(6)
        //   才压到 0.05；**中段 hz 是几十格 → floor 恒 0.60**，写 dirSpeed=0.08 / 0.25 根本注入不进去，
        //   实际每拍都是 0.60。于是"刹车拍"其实是 0.60 朝上顶、"迈步拍"是 0.60 朝下 —— 两拍等力反向，
        //   人就在 |dy|≈边界上来回越过（>6 走正常支 0.45 下潜、≤6 走刹车支 0.60 上顶），一秒翻好几次，
        //   贴墙磨 60 tick 一次、连规划 5 次都还在原地（日志：y=-39.5~-41.6 抖、x/z 一格没动）。
        //   ⇒ 判据加回 finalWaypoint：末拐点那里 hz ≤ 6、floor 已压到 0.05，0.08/0.25 才是真值。
        //   中段的"进一格空间准备"由对齐窗口负责（0.2 窗口 + 0.35 补偏移，见上面 ★2.6.143）。
        // ★2.6.147（实跑 10:06:45–10:06:49 铁证：目标箱 19/21 水平偏 0.34 格、x/z 一格不动，
        //   却每拍都进 fineVertical → PURE_VERTICAL，身体骑在 1×1 井沿上，反复“落地→重规划→起飞”）：
        //   细接近也必须服从“先水平对齐、再上下”的红线 —— 只有真的进了 FINAL_ALIGN_TOL=0.2
        //   （finalWaypoint 时 alignWindow 就是它）才允许 PURE_VERTICAL；0.34 必须先走上面的
        //   LEVEL_ALIGN 把横偏补进来。否则 0.2 的对齐窗口在 fineVertical 这一支被整段绕过。
        boolean fineVertical = finalWaypoint && !(exitFlight && exitDescending) && !entryLanding
            && !holdingAtChest && horizNow <= alignWindow
            && Math.abs(dyToWp) <= (dyToWp < 0 ? FINE_VERT_DOWN_ZONE : VERT_OFFSET_FORCE);
        // ★2.6.54（用户裁定"出城问题A"）：**出城飞行段的最后下降，必须人在井列正上方才许下降**。
        //   2.6.51 实跑 17:30:08–17:30:13 逐帧（用户原话："它在竖井列旁边的那一格一直往下，但是有方块卡住，
        //   不能往下，本来往下是对着竖井列的，但是由于偏离到不了，所有一直卡住"）：
        //     @(-512799.24,-43.00,-137256.00) LAND footBlock=裂纹深板岩砖
        //   人偏出列心 0.26 格，最后那段直落时**脚下是井外那一格的顶面**（井沿），整个身体骑在井沿上，
        //   掉不进井；接着起飞→直落→再起飞，5 秒在 y=-41.75↔-43 之间反复，x/z 一格没动。
        //   现在：偏出列心 >EXIT_COLUMN_ALIGN 就**不许下降**，改走「平飞补偏移」先把水平对准；
        //   对正了才恢复竖直下降（下面 needClimbBig/holdingAtChest 那条路）。
        // ★2.6.135（用户 2026-10-24："一格空间里平飞太急促，一到井口就飞过头、撞壁、被按回、反复卡"）：
        //   **进"一格空间"前先减速** —— 末点到水平距离 ≤{@link #FINE_APPROACH_DIST} 格时，
        //   把这一段的**速度上限压到 0.15**（0.6 宽的人 + 1 格宽的井，步长必须小于列心容差 0.2 才停得住）。
        //   旧写法 everywhere 都是 0.45 的地板，一步 0.45 格必然冲过列心；实跑 17:00:48
        //   就是"偏移 0.48 格、水平速度 1.084"直接扎进井口，随后被服务端按回、速度归零。
        boolean nextSegmentVertical = wpIdx + 1 < waypoints.size() && isVerticalSegment(wpIdx + 1)
            && from.distanceTo(wp) <= 1.5;
        if (nextSegmentVertical) {
            // 竖向拐点前先把横速降到可连续切换的范围，避免到点后突然清零触发服务端校正。
            speed = Math.min(speed, 0.15);
        }
        boolean fineApproach = finalWaypoint && horizNow <= FINE_APPROACH_DIST;
        if (fineApproach) {
            speed = Math.min(speed, FINE_APPROACH_SPEED);
        }
        // 出城竖直下降段
        // ★2.6.157（用户 2026-10-25："出城最后上升，指进入井壁段之前那一段，本来是为了对齐而慢的，
        //   但它过于慢了，以至于会被声波攻击到，对齐了就快速转出"）：
        //   2.6.154 把进井口那一步收到 0.1 / 0.15，而交接门槛本来就是 0.2 —— 等于多爬一倍时间。
        //   现在**恢复 0.2 窗口 + 0.35 步长**（0.35 < 2×0.2，仍满足"一步<2×窗口"），
        //   一到 0.2 就立刻交给竖井上升（上升段是全速的）。
        boolean exitAlignGate = exitFlight && finalWaypoint && horiz > EXIT_COLUMN_ALIGN;
        // ★2.6.120：入城落地末段同理 —— 只要还偏出井列中心 0.2 格，就只做水平对准，
        //   不被 alreadyVertical 的 1.0 格滞回挡住（否则偏移 0.3~0.9 时会一直纯竖直，
        //   最后在井口外关鞘）。离末点 6 格内才启用，别影响长途平飞。
        boolean entryAlignGate = entryLanding && finalWaypoint
            && from.distanceTo(wp) < NEAR_TARGET_DIST
            && horiz > ENTRY_HOLD_ALIGN;
        CornerApproach.Aim aim = exitAlignGate
            ? CornerApproach.Aim.LEVEL_ALIGN          // 出城：偏出井列 → 只对准，不下降
            : entryAlignGate
                ? CornerApproach.Aim.LEVEL_ALIGN      // 入城：先对准井列，再关鞘
            : (holdingAtChest || fineVertical)
                ? CornerApproach.Aim.PURE_VERTICAL     // 末段/细接近：已在该列正上/正下方
            : verticalMove
                // ★2.6.145：垂直段只有这两种，二选一 —— 没对齐就只补横偏，绝不下潜/上爬。
                ? (allowVerticalNow ? CornerApproach.Aim.PURE_VERTICAL : CornerApproach.Aim.LEVEL_ALIGN)
            : needClimbBig
                ? CornerApproach.Aim.PURE_VERTICAL     // 水平段里差 2.5 格以上：先竖直拔/降到层
                : CornerApproach.aimFor(vertical, horiz, alignWindow, alreadyVertical);
        float pitch = 0.0f;   // 默认平飞（三个分支都会赋值；给初值只是让编译器放心）
        switch (aim) {
            case PURE_VERTICAL -> {
                // 已对齐该列：纯升降，水平分量恒 0
                double dyWp = wp.y - from.y;          // 正 = 还要往上爬
                // ★2.6.46（用户裁定原话："箱子上面的竖直起落和飞行途中的升高降落不就是同一个道理吗？
                //   代码都一样，你非要给他加一堆额外的东西做什么？"）：**末段与中途段共用这一段，不再分叉**。
                //   2.6.44 在这里按 finalWaypoint 拆出过一套"比例收速"，末段俯仰角因此落到 ≈0° ——
                //   而律是整条方向向量一起注入的：pitch=±90 时水平分量 cos(±90°)=0，数学上恒为 0；
                //   pitch≈0 时水平分量≈满速。同一套律、唯一变量就是 pitch，实测结果跟着变：
                //   中途段 pitch=-90（2.6.45 局 13:16:23）水平速度 0.000、本段位置校正 0 次；
                //   末段 pitch≈0（同局 13:16:24–25，实测 6.5°/0.0°）水平速度 1.073、
                //   本段位置校正 22~38 次，2.6.44 / 2.6.45 两局各 0 箱、目标全被服务端拽走跳过。
                //   （横向那 1.073 具体由"后注入"还是"服务端速度校正"造成，未取证 —— 但把 pitch
                //     恢复成 ±90 后水平分量数学上就是 0，这条链路的起点被直接掐断，故不再往下拆。）
                //   现在末段照抄中途段这一条（含 0.45 的速度地板与 approachSpeed），一字不另造。
                speed = Math.min(speed, fineApproach ? FINE_APPROACH_SPEED
                    : Math.max(0.45, Math.min(1.7, Math.abs(dyWp) * 0.6)));
                speed = CornerApproach.approachSpeed(speed, from.distanceTo(wp), turn);
                if (holdingAtChest) {
                    // ★2.6.47「停」：**不再追那 0.45 的地板**。俯仰角恒定朝上、速度只给"下一秒刚好
                    //   被重力抵消"的那 0.08（近箱时 applyApproachPolicy 已把律的 amountFloor 压到
                    //   0.05，所以 dirSpeed=0.08 真能按 0.08 注入）。走的仍是同一条注入通路 ——
                    //   水平分量照样是 cos(±90°)=0、人原地不动、视角不再翻；速度门槛当帧就过 → 立刻开箱。
                    speed = OPEN_HOLD_V;
                    pitch = -90.0f;
                    engine.hoverFreeze = false;   // ★2.6.148：这一拍走注入（0.08 朝上），不要沿用刹车期的冻结
                    fineVertTicks = 0;
                } else if (fineVertical && dyWp < 0) {
                    // ★2.6.154（用户 2026-10-25："进近/悬停贴墙…你改了吗"）：刹车拍**不再取消 travel**。
                    //   18:10:19 现场：`悬停=true 本拍取消travel=true 累计取消=248`，同一时刻
                    //   `位置校正=624 次 / 速度校正=588 次`，紧接着 18:10:20 就是 flyIntoWall −8.9。
                    //   取消 travel = 这一拍客户端不动，但服务端仍按滑翔模拟 → 一直把人拽回，拽回本身
                    //   在服务端按"水平被挡住"结算 = 撞墙伤害。现在刹车拍只给一个近乎零的竖直速度
                    //   （0.02，朝下，朝向不变），移动包是连续的，不制造"突然静止"。
                    boolean stepNow = (++fineVertTicks % FINE_VERT_BRAKE_TICKS) == 0;
                    pitch = 90.0f;                        // 朝下一律不变
                    speed = stepNow ? FINE_VERT_STEP_SPEED : FINE_VERT_BRAKE_V;
                    engine.hoverFreeze = false;
                } else {
                    // 目标在上面（或没进细接近）：照旧按上下方向给俯仰角；进了细接近就把步长压小。
                    if (fineVertical) speed = Math.min(speed, FINE_VERT_STEP_SPEED);
                    // ★2.6.148：0.6 格死区 —— 人在目标高度上下飘时不再逐拍 ±90 翻面（也是"连续转头"）。
                    double dyv = wp.y - from.y;
                    if (dyv > 0.6) lastVertPitch = -90.0f;
                    else if (dyv < -0.6) lastVertPitch = 90.0f;
                    pitch = lastVertPitch;
                    // ★2.6.241（振动根除 · 核心）：**竖直步长永远不超过"剩余误差的一半"。**
                    //   律的注入量是 max(dirSpeed, amountFloor)，中段 amountFloor=0.60；
                    //   人离目标层只差 0.2 格时它照样注入 0.6 → 必然过冲 → 误差符号翻转 → 再注入
                    //   0.6 反向 → 就是"上下振动时间极长"的极限环。
                    //   实跑铁证（2026-11-03 18:1x）：pitch 逐拍 ±90 翻，命令朝上时 vel=-0.33、
                    //   命令朝下时 vel=+0.25 —— 命令和实际反着来，永远收敛不了。
                    //   把步长钉在 half-error 以内，位置单调收敛：没有过冲就没有来回。
                    // ★2.6.243：同样改成"按 2 拍走完剩余高度差"并夹下限 —— 0.5 系数在接近目标层时
                    //   把速度压到 0.05，表现就是"有高度升降的地方极慢"（实跑 12:2x 上升段）。
                    speed = Math.min(speed, MathHelper.clamp(Math.abs(dyv) / 2.0, MIN_STEP, 1.7));
                    engine.hoverFreeze = false;
                    fineVertTicks = 0;
                }
                alignVerticalIdx = wpIdx;
            }
            case LEVEL_ALIGN -> {
                // 垂直段但横向没对齐 → 先平飞补齐：① 速度压到引擎最小步（0.6 < 2×0.75，一步必进窗口）；
                //   ② pitch 恒 0 —— 这里绝不能用"水平段高度保持"的竖直修正：本段的目的是爬上去，
                //      而 segEnterY 是"起飞那一刻的脚高"，用它当基准会注入向下的分量把爬升抵消掉
                //      （2.0.233 实测：起飞后 vel y=-0.16 掉高度、拐点处"维持高度 vy=-0.350"）。
                // ★2.6.40 刀4：末拐点步长收到 0.35（中途走廊仍 0.6），见上方 finalWaypoint 注释。
                // ★2.6.143：**任何垂直段**都按 0.35 补偏移（配合上面 0.2 的对齐窗口，0.35 < 2×0.2）。
                // ★2.6.154：进井口那一步（离终点 ≤2 格）再压到 0.15。
                speed = Math.min(speed, CornerApproach.alignStep(finalWaypoint || verticalMove));
                // ★2.6.157：进井口那一步不再额外压到 0.15（那会把对齐拖成两三秒），保持 0.35 一步到位。
                // ★2.3.39（用户："要在这里把他改掉不掉高度"）：**只向上补高度**。
                //   原来这里 `pitch` 恒 0（注释说怕注入向下分量把爬升抵消，那是 2.0.233 的坑）——
                //   但"恒 0"也让这一段完全不管高度：低于计划层时它照样平飞，只能等下一段慢慢补。
                //   现在：低于基线就带一点**向上**的俯仰角（`holdVy` 取正部分，只用向上权限），
                //   向下分量仍然一分不给 → 老坑不会重演，同时这段也不再掉高度。
                double vyUp = Math.max(0.0, AltitudeGuard.holdVy(headY(), holdBaselineHead()));
                // ★2.6.145（实跑 21:49:29 `dir(yaw=10.9 pitch=-90.0 spd=0.35)` 铁证）：
                //   抬升比例原来夹到 ±1.0 —— 速度只有 0.35、要补的 vy 也是 0.35 时，asin(1)=90°，
                //   **俯仰角被顶到 -90°，横向分量 cos90=0**，于是"补横偏"变成了纯爬升，横偏一点没动。
                //   现在夹到 ±0.5（最多抬头 30°），横向至少留 cos30≈0.87 → 0.35×0.87≈0.30 格/拍，
                //   横偏真的能补进来；这一段本来也免掉"掉高"判定（见 altitudeLost）。
                // ★2.6.244（向量合成，照抄鞘翅控制的设计）：**竖直量加在水平量之上，不从同一个模长里切。**
                //   旧写法 pitch=-asin(vyUp/speed)：水平分量 = speed·cos(pitch) < speed —— 只要需要抬一点
                //   高度，水平就被切走一截（"有高度升降的地方速度极慢"就是这个）。现在水平分量恒 = speed，
                //   竖直按需叠加；竖直量夹在 0.5×speed 内，保证俯仰不超过 30°（不会把平飞变成纯爬升）。
                double vyClamped = MathHelper.clamp(vyUp, 0.0, 0.5 * speed);
                double magL = Math.hypot(speed, vyClamped);
                pitch = (float) -Math.toDegrees(Math.atan2(vyClamped, speed));
                speed = Math.min(1.7, magL);
                alignVerticalIdx = -1;
            }
            case LEVEL_CRUISE -> {
                // 水平段：高度基准 = max(本段进入头高, 本段计划层头高)，见 holdBaselineHead()。
                // 死区内 pitch 恒 0（不抖）；向上最多 +0.15 / 掉得多 +0.35；向下几乎不给权限
                double vy = AltitudeGuard.holdVy(headY(), holdBaselineHead());
                // ★2.6.241（"升高于规划层就变慢"的根除）：**竖直量加在水平量之上，不从同一个模长里切。**
                //   旧写法 pitch=-asin(vy/speed)、模长固定= speed ⇒ 水平分量 = speed·cos(pitch)
                //   = sqrt(speed²-vy²) < speed：竖直修得越多，水平被切得越狠。
                //   人**高于**规划层时需要的向下 vy 最大 → pitch 最大 → 水平最慢，
                //   这就是"超过高度后还能往前走、但明显变慢"。
                //   现在：模长 = hypot(水平速度, vy)、俯仰 = atan2(vy, 水平速度) ⇒ 水平分量恒等于 speed。
                double mag = Math.hypot(speed, vy);
                pitch = (float) -Math.toDegrees(Math.atan2(vy, speed));
                speed = Math.min(1.7, mag);
                alignVerticalIdx = -1;
            }
        }
        // ★2.6.241（回滚）：2.6.239 的「geomLock / ±90 竖直锁」整段已删除 ——
        //   它用单阈值 `dyToWp < -0.6` 在目标层附近**逐拍翻 180°**，正是"上下振动时间极长"的直接来源。
        // ★2.6.241（拐点刹车 · 换对杠杆）：**只压指令速度，不再直接改速度。**
        //   律注入的是 unit(dirYaw,dirPitch) × max(dirSpeed, amountFloor)。中段拐点离箱子几十格，
        //   amountFloor 恒 0.60 → 把 dirSpeed 压到 0.25 会被 max(0.25,0.60)=0.60 抬回去；
        //   旧写法又用 setVelocity 硬改一次（客户端 0.3 / 律 0.6 每拍对打）→ 反而甩得更远。
        //   真正的杠杆是 amountFloor：它已在 applyApproachPolicy 里按"到下一拐点 ≤2 格"降到 0.05，
        //   dirSpeed=0.25 到这一步才真的生效。
        boolean cornerBrake = false;
        double cornerDist = 0.0;
        if (waypoints != null && wpIdx >= 0 && wpIdx < waypoints.size()) {
            var nxtWp = waypoints.get(wpIdx);
            double dWp = Math.hypot(p.getX() - nxtWp.x, p.getZ() - nxtWp.z);
            // ★2.6.242（刹车提前量 · 按速度算）：**窗口 = 当前水平速度 × 3（≥2 格）。**
            //   旧写法写死"距拐点 ≤2 格"。可巡航速度是 1.7 格/拍 —— 2 格 ÷ 1.7 ≈ 1.2 拍，
            //   减速指令还没发出去人已经冲过拐点了。
            //   实跑铁证（2026-11-03 21:00:59）：`水平速度=1.678`、离拐点 3/9 还有 5.6 格时
            //   刹车窗口（2 格）根本没触发 → 直接撞墙 `flyIntoWall -2.5`。
            //   现在 1.7 格/拍 → 5.1 格就开始减速；速度低时窗口自动收到 2 格，不会乱刹。
            double hvNow = Math.hypot(p.getVelocity().x, p.getVelocity().z);
            // ★2.6.246（C）：**提前量下限 4 格。** 2 格在 1.7 格/拍下只有 1.2 拍，来不及建立反向推力；
            //   4 格 ≥ 2.3 拍，配合 2.6.246-B 的烟花抑制（同一窗口一起放大），减速才真的有作用时间去生效。
            double window = Math.max(5.0, hvNow * 3.0);
            if (dWp <= window) {
                cornerBrake = true;
                cornerDist = dWp;
                // ★2.6.243：**按"3 拍走完剩余距离"算，并且给下限。**
                //   2.6.242 的 `dWp * 0.5` 是 Zeno 收敛：速度 ≈ 剩余距离的一半 → 每拍只走近一半、
                //   永远差一点点 → 41 拍未动报警(实跑 164 次)、直线来回、同一点反复重规划、停顿掉高度。
                //   改成"剩余距离 ÷ 3"并夹在 [0.25, 1.7]：既甩不出去，也一定到得了。
                speed = Math.min(speed, MathHelper.clamp(dWp / 3.0, MIN_STEP, 1.7));
            }
        }
        // ★2.6.257（用户 2026-11-05 批准）：**起飞后第一段不许用满速。**
        //   实跑：起飞那一拍就是 `dirSpeed=1.70`，而第一个拐点只有 2.04 格远 —— 一拍冲过拐点，
        //   直接撞进拐点后面的墙（脚格=幽匿脉络、校正 Δ 只在 +X、flyIntoWall 扣血）。
        //   按"到第一个拐点的剩余距离 / 3"给起步速度（下限 0.5），拐点近就慢起步。
        if (wpIdx == 0 && waypoints != null && !waypoints.isEmpty()) {
            Vec3d first = waypoints.get(0);
            double d0 = Math.hypot(p.getX() - first.x, p.getZ() - first.z);
            speed = Math.min(speed, Math.max(0.5, Math.min(1.7, d0 / 3.0)));
        }
        // ★2.6.243（最小推进步 · 收口）：**任何分支算出来的 speed 都不许低于 0.25**，否则"走不到"。
        //   2.6.242 删掉 0.60 地板后，各处"按剩余量成比例"的速度直接跌到 0.02~0.09
        //   （实跑 12:14–12:24：spd 0.06×35、0.05×25、0.02×11），于是卡死 164 次、原地往复、掉高度。
        //   例外：悬停开箱（OPEN_HOLD_V=0.08）与细接近刹车拍（fineVertical）本来就必须慢，豁免。
        if (!holdingAtChest && !fineVertical) {
            speed = Math.max(speed, MIN_STEP);
        }
        // ★2.6.244（起步/换段平滑，照抄 ElytraControl:794-803）：**速度不硬跳。**
        //   旧写法在起飞头几拍是 0.08/0.02、然后一拍跳到 1.70（探针里 spd 0.02↔1.70 硬跳），
        //   位置校正和"卡死探针"大半是这一下造成的。现在新速度与上一拍注入值按 0.35 混合，
        //   加减速都是 3~4 拍的斜坡。悬停/细接近不参与（那里就是要精确的小步）。
        if (!holdingAtChest && !fineVertical) {
            if (lastInjectedSpeed > 0.01) {
                speed = lastInjectedSpeed + (speed - lastInjectedSpeed) * 0.35;
            }
            lastInjectedSpeed = speed;
        } else {
            lastInjectedSpeed = 0.0;
        }
        aimFly(yaw, pitch);
        engine.law.debugCaller = phase.name() + "/wp" + (wpIdx + 1);
        engine.law.debugWaypointDistance = Math.hypot(wp.x - from.x, wp.z - from.z);
        engine.dirFly = true;
        engine.dirSpeed = speed;
        if (cornerBrake && cornerBrakeTicks++ % 10 == 0) {
            System.out.println(logTag + " ★2.6.241 拐点前压速：距 " + String.format("%.2f", cornerDist)
                + " 格，指令速度压到 0.25（amountFloor 同步 0.05，不再直接改速度）");
        }
        // ★2.6.155（用户 2026-10-25："悬停在方块旁边时，玩家似乎朝向方块就会受到伤害，背向方块则不会"）：
        //   **把玩家真实朝向从墙上扭开**（pitch 0、yaw 背对最近的实心邻居）。
        //   引擎注入走的是 dirYaw/dirPitch，不受影响；而服务端是按"真实视角 + 上拍速度"重算鞘翅轨迹的，
        //   朝向方块时它算出来的位移就是往墙里钻 → 水平被挡住 → fly_into_wall
        //   （20:34:22–26 同一格连掉 11 次、vy=0.000 就是这么来的）。
        // ★2.6.244（"转向竖直时朝墙"的根除）：**只在纯竖直时**扭开真实朝向。
        //   PURE_VERTICAL 的水平分量恒为 0，yaw 对竖直向量没有意义 → 扭朝向不影响注入；
        //   而 LEVEL_ALIGN / 平飞有水平分量，一扭真实朝向就变成"注入方向(yaw) ≠ 服务端按真实视角
        //   重算的方向" → 服务端把人往墙那边拽（实跑 2026-11-04 15:5x：`发烟花方向 yaw=90` 与
        //   注入 `dirYaw=-90` 相反，紧接着就是一串同轴位置校正）。
        // 竖向控制器自己锁 yaw；这里再扭真实朝向会与服务端预测分叉。
        return aim;
    }

    /**
     * ★2.6.155：把玩家真实朝向改成"背对最近的实心邻居、pitch 0"。
     * 只改客户端视角（移动包里的朝向），不改引擎注入方向。
     */
    private void faceAwayFromWall(ClientPlayerEntity p) {
        if (mc.world == null || p == null) return;
        int x = p.getBlockX(), y = p.getBlockY(), z = p.getBlockZ();
        Float yawOut = null;
        if (bodyBlockedAt(x + 1, y, z)) yawOut = 90.0f;            // 东有墙 → 朝西
        else if (bodyBlockedAt(x - 1, y, z)) yawOut = -90.0f;      // 西有墙 → 朝东
        else if (bodyBlockedAt(x, y, z + 1)) yawOut = 180.0f;      // 南有墙 → 朝北
        else if (bodyBlockedAt(x, y, z - 1)) yawOut = 0.0f;        // 北有墙 → 朝南
        p.setPitch(0.0f);
        if (yawOut != null) p.setYaw(yawOut);
    }

    /** 当前段是不是垂直段（按进来方向判定，见 {@link #travelDir()}）。 */
    private boolean isVerticalSegment(int idx) {
        return isVerticalDir(idx <= 0 ? segmentDirAt(idx) : incomingDir(idx));
    }

    // ================= 环节三之三：严格对位 → 自然竖直掉落 =================

    /**
     * ★2026-09-25「近距离刹车」策略（声明式，每 tick 刷新一次）。
     *
     * <p><b>靠近箱子把鞘翅律的"防失速下限"从 0.6 降到 0.05</b> —— 不降这一条，
     * doAlign 里把 dirSpeed 设成 0.1 也没用，律照样按 0.6 注入。
     *
     * <p>★2.6.48（用户裁定"删了，停发烟花是为了切甲准备的，现在不需要它了"）：**本方法原先还有一条
     * 「靠近箱子就停发烟花」（{@code autoFirework = !close}），已整条删除**。它是给早期"落地站着切甲"
     * 流程准备的（到达时名下没有火箭在烧 → 不用等烟花烧完 → 缩短对位）。2.6.38 起开箱改成
     * 「悬停在箱子上方一格」不再切甲，这条规则失去存在理由，留下的代价却是两个实跑病：
     * <ol>
     *   <li><b>悬停开箱被人往下拽 2.4 格</b>：律自带一条「悬停时放烟花」（{@code hoverFirework}，
     *       默认开），{@code autoFirework} 一关，这条被一起关掉 —— 客户端于是"完全不动"，
     *       服务端照扣重力，连发 12 下校正把人拽到地板（2.6.46 实跑 15:04:14.40–14.75）。</li>
     *   <li><b>中途掉高度</b>：掉高度开始的那一刻人已在箱子 5.16 格内，6 格线早过了、烟花早关了
     *       （2.6.46 实跑 15:04:25，往后 4.57 → 3.76 格越来越近，人一路沉到 -50 落地）。</li>
     * </ol>
     * 用户手动悬停的做法是「完全松手 + 烟花照常自动放」，站得住 —— 现在自动烟花恢复常开，
     * 与手动一致。
     */
    private void applyApproachPolicy() {
        if (mc.player == null) {
            engine.law.amountFloor = GrimElytraEngine.MIN_DIR_SPEED;
            return;
        }
        double hz = currentApproachHoriz(mc.player);
        if (Double.isInfinite(hz)) {
            engine.law.amountFloor = GrimElytraEngine.MIN_DIR_SPEED;
            return;
        }
        // ★2.6.145：垂直段"补横偏"期间也要用小步（0.35），否则引擎地板 0.6 会把 0.35 抬成 0.6、
        //   一步跨过 0.2 的对齐窗 —— 那正是 21:49 那次"怎么都补不进去"的另一半原因。
        // ★2.6.147（10:07:59 铁证：人在出城接力点、距最后井口 16.93 格，amountFloor 仍是 0.60，
        //   把 0.08/0.15 的悬停/对齐速度抬成 0.60 → 上下抖死）：hz 必须按**当前这一段的目标**算 ——
        //   接力段用接力箱、最后一段才用竖井，不能整段都拿全局 chest。
        // ★2.6.242（根除）：**地板恒为最小步 0.05，不再用 0.60。**
        //   律注入 = unit(dirYaw,dirPitch) × max(dirSpeed, amountFloor)。只要地板是 0.60，
        //   任何"压到 0.25/0.35"的刹车、任何"步长 ≤ 剩余误差一半"的竖直补偿，都会被抬回 0.60
        //   → 必然过冲 → 刹车失效 + 越飞越高（两者是同一个根）。
        //   实跑（2026-11-03 21:0x）：`dirSpeed=0.35 / amountFloor=0.60` 出现 4 次，全被抬成 0.60。
        //   地板本来只是"保证往前走"的兜底，而本项目每一步都显式给 dirSpeed —— 按用户口径
        //   "能不用注入就不用注入"，直接取消这个 0.60 抬升。
        engine.law.amountFloor = NEAR_TARGET_FLOOR;
        // ★2.6.244（烟花门控 · 根除"刹不住 / 悬停被推"）：**收速段与悬停/开箱段一律停发烟花。**
        //   2.6.48 删掉"靠近箱子就停发烟花"之后，"我要停下来"和"烟花在满速推"同时发生：
        //   实跑 2026-11-04 15:50:13 —— 指令 0.25、实际水平速度恒 0.850、探针里 `已发烟花=10`。
        //   现在按阶段关：离下一拐点 ≤2 格（收速）+ 悬停/开箱四段 + HOLD/ALIGN 全停；
        //   巡航/爬升照旧自动放（那里的烟花是有用的推力，不是对抗）。
        // ★2.6.246（B）：**抑制窗口必须随速度放大。** 时速 1.7 时"2 格"只有 1.2 拍 ——
        //   窗口不开大，烟花会在"还没开始刹"的时候先放出去，然后推力把人推过拐点。
        double hvSup = Math.hypot(mc.player.getVelocity().x, mc.player.getVelocity().z);
        double supWindow = Math.max(5.0, hvSup * 3.0);
        boolean nearWp = waypoints != null && wpIdx >= 0 && wpIdx < waypoints.size()
            && Math.hypot(mc.player.getX() - waypoints.get(wpIdx).x,
                          mc.player.getZ() - waypoints.get(wpIdx).z) <= supWindow;
        engine.fireworkSuppressed = nearWp
            || phase == Phase.ALIGN || phase == Phase.HOLD
            || phase == Phase.OPEN || phase == Phase.LOOT
            || phase == Phase.BREAK || phase == Phase.PICKUP;
        engine.law.debugCaller = phase.name() + "/policy";
        engine.law.debugWaypointDistance = waypoints != null && wpIdx >= 0 && wpIdx < waypoints.size()
            ? Math.hypot(mc.player.getX() - waypoints.get(wpIdx).x,
                mc.player.getZ() - waypoints.get(wpIdx).z)
            : -1.0;
    }

    /**
     * ★2.6.147：当前进近目标的水平距离（给 amountFloor 用）。
     * 出城/入城飞行段按 {@link #exitGoal}（接力点或最后井口），开箱段按 {@link #chest}；
     * 两者都没有 = 无穷远（不启用近距离小步）。
     */
    private double currentApproachHoriz(ClientPlayerEntity p) {
        if ((exitFlight || entryLanding) && exitGoal != null) {
            return Math.hypot(p.getX() - (exitGoal.x() + 0.5), p.getZ() - (exitGoal.z() + 0.5));
        }
        if (chest != null) {
            return Math.hypot(p.getX() - (chest.getX() + 0.5), p.getZ() - (chest.getZ() + 0.5));
        }
        return Double.POSITIVE_INFINITY;
    }

    private void beginAlign() {
        releaseKeys();
        resetStuck();
        alignTicks = 0;
        waitTicks = 0;
        rocketWaitTicks = 0;   // ★新一段：清掉"等烟花烧完"的计数
        brakeTicks = 0;        // ★新一段：清掉"掉落前悬停刹车"的计数
        // ★2.3.55：驻留探针按"每一段进近"重新起算（含位置校正基线）
        holdProbeTicks = 0;
        holdProbeLastLog = 0;
        holdProbeSetbackBase = engine.setbackCount;
        holdProbeVelocityBase = engine.velocityCorrectionCount;
        phase = Phase.ALIGN;
        System.out.println(logTag + " 已抵近箱列正上方，转入严格对位（容差 " + alignTol.get()
            + " 格；箱列 y+" + OPEN_HOVER_CELL + "）");
    }

    /**
     * ★2.3.55（用户 2026-09-26："全修"）★2.3.57 扩到整段进近：**进近探针**（只读、只打日志）。
     *
     * <p>要回答的现象（2026-09-26 18:31 / 18:48 实证）：有箱子"到了上方**没切甲**、**在鞘翅上滑翔**、
     * 最后被跳过"（18:31 是 `滑翔中断且未能对齐（偏移 0.74 格）`；18:48:29/18:48:31 是
     * `服务端连续大范围位置校正 3 次（1.4 / 1.9 格）→ 脱困重试一次 → 跳过`），全程没有 DROP、没有落地行。
     * 而**干净的掉落**（同局 6 次）在掉落那一刻是 `刹停=4/4，偏移 0.16~0.26，本段位置校正 0~1 次`。
     * 判别就在"本段位置校正/速度校正次数"这几个数上 —— 所以探针必须覆盖**整段进近**，而不是只在刹停那几 tick。
     *
     * <p>★2.3.57 起由 {@code tickAll()} 每 tick 调一次（内部按 {@link #HOLD_PROBE_TICKS} 节流），
     * 相位是 FLY / ALIGN / HOLD / DROP / WALK 时才打，其余相位不计。
     */
    private void probeApproach() {
        String stage = approachStageLabel();
        if (stage == null) return;                       // 不在进近段：不计数、不打
        holdProbeTicks++;
        if (mc.player == null) return;
        if (holdProbeTicks - holdProbeLastLog < HOLD_PROBE_TICKS) return;
        holdProbeLastLog = holdProbeTicks;
        double hz = chest == null ? -1 : Math.hypot(chest.getX() + 0.5 - mc.player.getX(),
            chest.getZ() + 0.5 - mc.player.getZ());
        Vec3d v = mc.player.getVelocity();
        System.out.println(String.format(
            logTag + "[进近探针] %s：相位=%s，t=%d，偏移=%.2f 格，y=%.2f（悬停格 %s），滑翔=%b，"
                + "水平速度=%.3f，vy=%.3f，本段位置校正=%d 次，本段速度校正=%d 次，放行窗口=%.2f，刹停=%d/%d"
                // ★2.6.40 刀6（附带）：2.6.39 取证时最大的缺口就是**探针不打 x/z** ——
                //   「末段偏移从 0.30 跳到 3.33 到底是我们自己飞偏的、还是服务端把人拽走的」，
                //   因为没有坐标只能靠 3D 距离反推、定不死方向。补上原始坐标（纯日志，不参与任何判定）。
                + "，位置=(%.2f,%.2f,%.2f)",
            stage, phase, holdProbeTicks, hz, mc.player.getY(),
            chest == null ? "-" : String.valueOf(chest.getY() + OPEN_HOVER_CELL),
            mc.player.isGliding(),
            Math.hypot(v.x, v.z), v.y, engine.setbackCount - holdProbeSetbackBase,
            engine.velocityCorrectionCount - holdProbeVelocityBase,
            Math.max(dropTol.get(), MIN_DROP_TOL), BRAKE_TICKS, brakeTicks,
            mc.player.getX(), mc.player.getY(), mc.player.getZ()));
    }

    /** ★2.3.57：当前是不是在"进近一箱"的段里；是就返回一个可读的阶段名，否则 null。 */
    private String approachStageLabel() {
        return switch (phase) {
            case FLY -> "飞行";
            case ALIGN -> brakeTicks > 0 ? "对位(刹停中)" : "对位";
            case HOLD -> "驻留";
            case DROP -> "下坠";
            case WALK -> "走正";
            default -> null;
        };
    }

    /**
     * 严格对位（仍然甲飞，因为掉落段不允许任何水平速度，对位只能在掉落前做完）：
     * <ul>
     *   <li>平飞朝箱列中心把水平偏移压到「对齐容差」以内；</li>
     *   <li><b>掉落闸门（放宽）</b>：已对齐 且 脚在「箱顶上方 ~ 悬停高度 + 落点窗口」内 且 箱列通道通畅
     *       → 直接进 HOLD（在滑翔）或直接 DROP（没滑翔，反正本来就是自由落体），<b>不再要求先精确降到 chest+y</b>；</li>
     *   <li><b>滑翔闪断不再判死</b>：引擎 AUTO_TAKEOFF 会反复重启滑翔（实测 glide 状态约一半 tick 是 false），
     *       所以给 {@link #NO_GLIDE_GRACE} tick 宽限；期间落进掉落窗口就落，真掉到箱顶附近还没对上才跳过。</li>
     * </ul>
     * 引擎 dirFly 有 0.6 格/tick 的防失速下限，所以靠「每 tick 检查容差」捕获对齐时刻：
     * 容差 0.4 > 0.3（半格步长），只要轨迹穿过中心区域必然至少命中一次；命中后由 HOLD 的
     * 空闲悬浮把水平速度<b>立刻</b>写成 0（不再是"带着速度冲过去"）。
     */
    private void doAlign() {
        ClientPlayerEntity p = mc.player;
        if (chest == null) { phase = Phase.DONE; return; }
        if (hoverGoal == null) {
            replanOrFail("悬停终点丢失（对位阶段状态异常）");
            return;
        }
        double cx = chest.getX() + 0.5, cz = chest.getZ() + 0.5;
        double dx = cx - p.getX(), dz = cz - p.getZ();
        double hz = Math.hypot(dx, dz);
        double hoverY = chest.getY() + hoverHeightOf(chest);
        // ★2.0.250：放行窗口取 max(设置值, MIN_DROP_TOL)。对位段最小步长 0.6 格/tick，
        //   而「落点容差」默认 0.5 —— 步长 > 窗口时轨迹会直接跨过箱子正上方，
        //   `hz <= 容差` 永远不成立 → 在空中一直对位就是不掉（用户报的 a）。
        double dropTolEff = Math.max(dropTol.get(), MIN_DROP_TOL);
        boolean aligned = hz <= dropTolEff;
        // ★2026-09-24：高度窗口用 **趴下正中间 centerY()**（用户规则：竖直以趴下玩家正中间为基准）
        boolean inWindow = centerY() > chest.getY() + 1.5 && centerY() <= hoverY + dropWindow.get();
        boolean areaClear = descentAreaClear();

        if (aligned && inWindow && areaClear) {
            // ★★2026-09-24 修「下落段又斜着飞」：掉落前先**等那枚烟花烧完**。
            //   实测 latest.log 12:06:36~39：对齐那一 tick 刚发了一枚方向 yaw=95.6 的烟花
            //   （单位向量 (-0.995,0,-0.098) = -X），随后服务端每 tick 把它的推力当速度推回来
            //   （`速度校正 v=(-0.017~-0.099,-0.17,…)`、`位置校正 Δ=(-0.02~-0.10,0,0)`）；
            //   客户端 tick 头的 zeroHorizontalVelocity() 拦不住（速度包在本 tick 的包处理里到达，
            //   排在清零之后）→ 20 tick 累积 -2.3 格，落点偏移 2.238 格**全是 X**、Z 只偏 0.2，
            //   方向与那枚烟花完全一致。所以：烧完再掉（最多等 ROCKET_WAIT_MAX tick，不能无限等）。
            //   注意只在"还在滑翔"时等 —— 已经掉出滑翔就没什么好等的了。
            // ★2026-09-25（用户选的 1+2 之①）：等待期间**冻住对位** —— 原来这里 return 之前没有停手，
            //   doAlign 下一 tick 又朝柱子重新瞄准注入 → 在柱子两侧左右横跳（`vel(x=-1.27→+1.28→-1.28)`），
            //   等待被拉长时就成了肉眼可见的"来回摇晃"。现在等待期间关掉 dirFly → 律走悬停分支
            //   （注入 0 + 取消 travel），人在原地停住、速度泄掉。
            // ★2.3.53 ②（用户 2026-09-26："1 和 2 改吧"）：判据**不再依赖客户端实体**。
            //   实证：2026-09-26 17:43 那局箱 -465078,-50,-136275 **没有**打下面这行等待日志
            //   （同局另外 10 箱都打了），随后 `自由下坠落地（落高 8.0 格，落点水平偏移 8.262 格）` ——
            //   方向正是刹停前最后测到的 0.79 格/tick（+z），量级也对得上（0.79 × ~13 tick）。
            //   也就是：**服务端那侧的烟花还在推，而客户端已经看不到那枚火箭了**（实体扫描不可靠）。
            //   现在改成"最近 ROCKET_ASSUME_BURN_MS ms 内我们发过烟花 → 一律先静止等够"，
            //   并把"客户端能不能看到实体 / 距上一枚烟花多久 / 阈值"如实打进日志。
            boolean rocketEntitySeen = FireworkUse.hasOwnedFireworkEntity();
            long sinceRocketMs = FireworkUse.msSinceLastLaunch();
            boolean rocketMaybeBurning = rocketEntitySeen || sinceRocketMs < ROCKET_ASSUME_BURN_MS;
            if (p.isGliding() && rocketMaybeBurning && rocketWaitTicks < ROCKET_WAIT_MAX) {
                if (rocketWaitTicks == 0) {
                    System.out.println(logTag + " 已对齐，但烟花可能还在烧 → 等它烧完再掉落"
                        + "（等待期间已冻住对位，避免左右摇晃；最多等 " + ROCKET_WAIT_MAX + " tick）"
                        + "｜客户端看到火箭实体=" + rocketEntitySeen
                        + "；距上一枚烟花=" + (sinceRocketMs == Long.MAX_VALUE ? "本会话还没发过" : sinceRocketMs + " ms")
                        + "（阈值 " + ROCKET_ASSUME_BURN_MS + " ms）");
                    // ★2.3.125-C（用户 2026-09-30 授权："自动吃挂到等烟花烧完这个等待分支"）：
                    //   这一段才是真正的"箱子上方停顿等待"，进这里就开「自动吃」，掉落/开箱前关掉。
                    enableAutoEatForHold();
                }
                rocketWaitTicks++;
                // ★2.3.125-A（用户 2026-09-30："偏移进窗口就立刻掉，不再悬停刹停下沉"）曾删掉
                //   `engine.dirFly = false`、改成"保持律继续飞（维持高度），只每 tick 清水平速度"。
                // ⛔ 2026-10-08 实测这条是错的（用户原话："等烟花 + 驻留 + 刹车 + 压速度这一串没有完成……
                //   而现在由于某些原因整个体系被改崩了，每一个箱子都会失败，玩家会在箱子上方一直旋转下落
                //   或者前进，没有驻留等待"）：zeroHorizontalVelocity() 跑在 TickEvent.Pre(:840)，
                //   **早于 travel**；而 dirFly 仍为 true ⇒ 本 tick 下半段 ElytraControlLaw.onTravel(:195)
                //   又按 unit(dirYaw,dirPitch)×max(dirSpeed, amountFloor=0.6) 把速度重新注入 ⇒ 清了个寂寞。
                //   实测对位探针：9-26（等待分支还带 dirFly=false）水平速度恒 0.000 / vy 0.000、
                //   beginDrop 10~14 次；10-05 与 10-08 两局是 0.949~1.039 / vy -0.35~-0.48，
                //   偏移在 0.5 放行窗口内外横跳（0.44→0.84→0.39→1.42）⇒ :3282-3284 每次出窗把
                //   rocketWait/brake/dropBrake 清零 ⇒ 永远等不满 80 tick ⇒ 那两局"先悬停刹"只 1/0 次、
                //   beginDrop 1/0 次 → 不下坠、不切甲。另：DROP_HSPEED_EPS=0.001(:287) vs 注入下限 0.6，
                //   dirFly=true 时数学上就压不到。
                // ⇒ 甲（用户 2026-10-08 裁定"甲丙"，回滚 2.3.125-A）：恢复关 dirFly，
                //   走律的空闲悬浮（applyHover:975，HOVER_DRIFT=0 ⇒ 硬写 x=z=0）→ 水平真正停住。
                //   注：HOVER_HOLD_Y=false(:99) ⇒ 悬浮不碰 y、竖直交原版物理，是否下沉由丙的诊断行实测。
                engine.dirFly = false;
                zeroHorizontalVelocity();
                waitProbe("等烟花", hz, hoverY);
                return;
            }
            rocketWaitTicks = 0;
            // ★★2026-09-25（同 1+2 之②）：进掉落前先"悬停刹一脚"，把残余水平速度泄掉。
            //   为什么必须刹：自由落体最初那一两 tick 还带着滑翔期的残余推力/速度，实测漂移
            //   +0.17~0.19 格、方向一致；掉落前 0.73 的箱子因此变成落地 0.91 —— **越过"能碰到箱子"
            //   的 0.7375 阈值**（箱子顶 0.875 宽、玩家 0.6 宽：(0.875+0.6)/2=0.7375），就掉到旁边地板了。
            //   刹车 = 关 dirFly 让律悬停 4 tick（注入 0 + 取消 travel + 我们每 tick 清零水平速度）。
            if (p.isGliding() && brakeTicks < BRAKE_TICKS) {
                brakeTicks++;
                // ★甲（2026-10-08 用户裁定"甲丙"，回滚 2.3.125-A）：这里曾被改成"保持 dirFly 维持高度"，
                //   实测会让律每 tick 重新注入 max(dirSpeed,0.6)、远超 DROP_HSPEED_EPS=0.001，
                //   且出窗口时 :3282 会把 brakeTicks 清零 ⇒ 刹车永远攒不满 4 tick
                //   （10-05/10-08 两局"先悬停刹"只出现 1/0 次，9-26 成功局是 12/14 次）。
                //   恢复关 dirFly → applyHover 硬写 x=z=0，真正把横向残速泄掉。
                engine.dirFly = false;
                zeroHorizontalVelocity();
                waitProbe("刹车", hz, hoverY);
                if (brakeTicks == 1) {
                    System.out.println(logTag + " 已到位，先悬停刹 " + BRAKE_TICKS
                        + " tick 泄掉横向残速再掉落（否则自由落体带着残速会飘到箱子旁边）");
                }
                return;
            }
            // ★2.3.41 ②（用户原话："箱子在下坠前确认水平没有速度了就让他自由下坠"）：
            //   掉落前**确认水平速度已经为 0**（|v.x|、|v.z| ≤ DROP_HSPEED_EPS）。没压到就在
            //   引擎悬停（dirFly=false + 每 tick 清零）下继续等，最多 DROP_HSPEED_WAIT_MAX tick；
            //   等不到也照掉（绝不死等），但把实测值如实写进日志 —— 之后若真出现横向漂移，这一行就是证据。
            double hv = Math.hypot(p.getVelocity().x, p.getVelocity().z);
            if (hv > DROP_HSPEED_EPS) {
                if (dropBrakeTicks < DROP_HSPEED_WAIT_MAX) {
                    dropBrakeTicks++;
                    // ★甲（2026-10-08 用户裁定"甲丙"，回滚 2.3.125-A）：同上 —— 压速度期间必须关 dirFly，
                    //   否则律每 tick 注入 max(dirSpeed, 0.6)，而这道闸门的阈值是 0.001（差 600 倍），
                    //   等满 20 tick 也永远压不到，只会走到"压不到 0 → 仍按自由下坠"那条兜底、带着残速硬掉。
                    engine.dirFly = false;
                    zeroHorizontalVelocity();
                    waitProbe("压速度", hz, hoverY);
                    if (dropBrakeTicks == 1) {
                        System.out.println(String.format(
                            logTag + " 掉落前确认水平速度：实测 %.4f 格/tick > 阈值 %.4f → 继续压速度（最多等 %d tick）",
                            hv, DROP_HSPEED_EPS, DROP_HSPEED_WAIT_MAX));
                    }
                    return;
                }
                System.out.println(String.format(
                    logTag + " 掉落前水平速度压不到 0（实测 %.4f 格/tick，已等 %d tick，阈值 %.4f）→ 不再等，"
                        + "仍按自由下坠（如实记录：若随后出现横向漂移，就是这一条没压住）",
                    hv, DROP_HSPEED_WAIT_MAX, DROP_HSPEED_EPS));
            }
            // 刹完再确认一次没被服务端推出窗口；被推出去就回对位重来
            double hzNow = Math.hypot(chest.getX() + 0.5 - p.getX(), chest.getZ() + 0.5 - p.getZ());
            if (hzNow <= dropTolEff) {
                dropBrakeTicks = 0;
                // ★2.6.34 甲（用户本轮裁定"甲乙"，原话：「有数次成功和数次失败，也就是没能成功停顿」；
                //   脚注 2026-10-08 你的原话："等烟花 + 驻留 + 刹车 + 压速度这一串没有完成…没有驻留等待"）：
                //   **仍在滑翔 → 先原地驻留（HOLD），停满再掉落；本来就没在滑翔 → 直接掉落。**
                //   这正是本方法 javadoc(:3156-3157) 一直写着的设计："已对齐 …→ 直接进 HOLD（在滑翔）
                //   或直接 DROP（没滑翔）"，但代码里那条分支丢了 —— `beginHold()` 全工程**零调用**，
                //   现场实测 2.6.33 那轮 `相位=HOLD = 0`、`已到箱列正上方` 0 条、8 箱全走
                //   `已严格对齐…→ 进入自由下坠`（日志里仅有的 2 条"驻留"来自等烟花分支 :3217）。
                //
                //   衔接是现成的，本处**只补一个分支**：`beginHold` 设 Phase.HOLD + 关 dirFly +
                //   `enableAutoEatForHold`；`doHold` 判 `holdTickCount >= holdTicks`（默认 20 tick）
                //   即 `beginDrop(hz)`；`HOLD_TIMEOUT=200` 兜底不会卡死。
                //   ★2.6.35 9（用户裁定"12-B不改，其他改了"）：`holdDone` 去掉 `|| !isGliding()`、
                //   删 `滑翔中断且未对齐` 分支；`beginHold` 的 stopGliding 已于 2.6.36 按实跑
                //   证据撤销（滑翔态是律接管的前提，见 beginHold 处注释）→ 驻留保持滑翔。
                //   对齐窗口两处一致（`doHold` 用 dropTol.get()=0.50，本处用
                //   max(dropTol.get(), MIN_DROP_TOL=0.45)=0.50），不会因为窗口不一致而反复横跳。
                //   **不加任何发包**（驻留靠引擎已实跑验证的空闲悬浮：x=z=0、HOVER_DRIFT=0，零新增包）。
                if (p.isGliding()) {
                    System.out.println(String.format(
                        logTag + " 已对齐（偏移 %.2f 格 / 放行窗口 %.2f，已悬停刹停，水平速度 %.4f）→ 原地驻留",
                        hzNow, dropTolEff, hv));
                    beginHold(hzNow);
                } else {
                    System.out.println(String.format(
                        logTag + " 已对齐（偏移 %.2f 格 / 放行窗口 %.2f，已悬停刹停，水平速度 %.4f）→ 自由下坠"
                            + "（当前不在滑翔，无驻留可做）",
                        hzNow, dropTolEff, hv));
                    beginDrop(hzNow);
                }
                return;
            }
            dropBrakeTicks = 0;
            brakeTicks = 0;
            return;
        }
        brakeTicks = 0;        // 没在窗口里 → 刹车计数清零（下次进窗口重新刹）
        dropBrakeTicks = 0;    // ★2.3.41 ②：压速度计数同理清零
        rocketWaitTicks = 0;
        if (!areaClear) {
            // 落点附近被方块占据 → 不是"跳不跳"的问题，直接判不可达（不硬落，避免卡在方块上）
            skipUnreachable("箱列竖直通道被方块挡住，无法安全落到箱子附近");
            return;
        }
        if (!p.isGliding()) {
            // 滑翔闪断：宽限等待（引擎通常一两 tick 就把它拉回来）。
            // ★2.6.35 2（用户裁定"12-B不改，其他改了"）：删掉 `y <= chest.getY() + 1.5` 的**当场判死** ——
            //   实测服务端把人按低后（y=-47.0 vs chest.y=-47）该条件**瞬时成立**，配合"高度被 1 吃掉"
            //   直接冤杀（箱 5 实证）。现在只按现成的 NO_GLIDE_GRACE=40 tick 宽限判；
            //   宽限期间若落进对齐窗口，上方 `aligned && inWindow` 的放行分支会接手（beginDrop），不会卡死。
            if (++noGlideTicks > NO_GLIDE_GRACE) {
                skipTarget(String.format("滑翔中断且未能对齐（偏移 %.2f 格，y=%.1f）", hz, p.getY()));
            } else if (noGlideTicks >= NO_GLIDE_SWAP_AT && (noGlideTicks - NO_GLIDE_SWAP_AT) % 10 == 0
                    && p.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).getItem() == Items.ELYTRA) {
                // ★2.6.37 修1（用户："既然找出来了，就修吧" —— 开箱流程不换甲入口 1，也是"多次无法换甲
                //   下落"的唯一实锤）：宽限原本只等"滑翔被拉回来"，**没人管"人已经开始往下掉"** ——
                //   2.6.36 实跑 3 例（箱 5/8/10）：滑翔闪断后从悬停层一路自由落体掉到箱顶，而「脱鞘翅」
                //   只挂在 beginDrop 上，这段异常坠落全程穿着鞘翅（进近探针实录 y≈-41 → -48、滑翔=false，
                //   箱 8/10 更是掉到底直接跳过、换装永远没跑）。
                //   根治口径：宽限满 NO_GLIDE_SWAP_AT=5 tick 仍未恢复滑翔（远超"一两 tick 拉回"的正常
                //   闪断）→ 坠落已成事实，甲必须脱。5 tick 恢复窗口保住原"等拉回"设计；此后每 10 tick
                //   （换装铁律节奏）重发一次 QUICK_MOVE 防服务端拒收后永远不脱，胸槽已空则上面的
                //   鞘翅判断直接不发、零噪声；期间滑翔一旦恢复，noGlideTicks 清零、一切照旧。
                System.out.println(String.format(
                    logTag + " 宽限坠落脱甲：滑翔中断 %d tick 仍未恢复（偏移 %.2f 格，y=%.1f）→ 脱鞘翅",
                    noGlideTicks, hz, p.getY()));
                unequipElytra();
            }
            return;
        }
        noGlideTicks = 0;
        if (++alignTicks > ALIGN_TIMEOUT) {
            skipTarget("无法严格对齐箱列正上方（偏移 " + String.format("%.2f", hz) + " 格，超时 " + ALIGN_TIMEOUT + " tick）");
            return;
        }

        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        // ★2026-09-25 刹车式步长：越近越慢。旧写法是 `max(0.6, min(1.0, hz*0.8))` —— 0.6 的下限
        //   比放行窗口（0.45）还大，一步就跨过箱子正上方，越过之后瞄准角立刻翻 180° → 在柱子两侧
        //   来回弹（实测 `vel(x=-1.27→+1.28→-1.28)`）。现在 hz=1.0→0.50、hz=0.5→0.25、hz=0.2→0.10，
        //   步长恒小于剩余距离就不会来回过冲（配合律那边的 amountFloor=0.05 才真生效）。
        double speed = MathHelper.clamp(hz * 0.5, NEAR_TARGET_FLOOR, 1.0);
        // 竖直分量只做"稳稳落到悬停层"的粗调，带死区避免围着离散层微抖（水平段 pitch=0 的铁律只管巡航段）
        // ★2026-09-24：竖直基准改成趴下正中间 centerY()
        double dyHover = hoverY - centerY();
        double vy = Math.abs(dyHover) <= 0.35 ? 0.0 : MathHelper.clamp(dyHover * 0.25, -0.15, 0.15);
        float pitch = (float) -Math.toDegrees(Math.asin(MathHelper.clamp(vy / speed, -1.0, 1.0)));
        aimFly(yaw, pitch);
        engine.dirFly = true;
        engine.dirSpeed = speed;
        waitTicks++;
        if (waitTicks > 1200) skipTarget("对位阶段超时（1200 tick）");
    }

    /**
     * 进入驻留：严格到达箱列正上方后<b>原地停住</b>，停满「驻留时长」（默认 20 tick = 1 秒）再掉落。
     *
     * <p>靠引擎已经实跑验证过的<b>空闲悬浮</b>（{@code autoHover}：每 tick 写 {@code x=z=0}、
     * {@code y=+0.02} 抵消重力）实现真正的「零水平速度驻留」——引擎 {@code HOVER_DRIFT=0}，
     * 所以水平速度被硬写为 0，速度再快也会立刻停住，不会再往前冲。
     */
    private void beginHold(double hz) {
        releaseKeys();
        engine.dirFly = false;
        // ★2.6.35 9 甲-1（原裁定「beginHold 加 stopGliding」）→ **2.6.36 实跑取证后撤销，恢复驻留全程滑翔**：
        //   2.6.35 实跑（21:29-21:30）0/4 箱开箱，驻留 2/2「漂出容差」当场进死胡同。根因在
        //   ElytraControlLaw.onTravel 的滑翔闸门（:175-189，注释自带 2026-09-24 同类尸检：
        //   「律绝不在非滑翔态做任何事——连悬浮冻结也不行；服务端按非滑翔自由落体模拟，每 tick
        //   发位置校正把人往下拉，3 次连续校正守卫把 19 个箱子全跳过（0 箱）」）：
        //   关掉滑翔 → 律整个罢工（不冻结、不取消 travel、不写速度）→ 客户端自由落体
        //   （实测 HOLD 段 y 每 tick 掉 0.06~0.11）+ 服务端按其滑翔模型要求前飘
        //   （实测位置校正带横移，Δz 从 0.01 递增到 0.09）→ 13 tick 漂出 0.5 容差 → 重对位进
        //   非滑翔 ALIGN 死胡同 → 40 tick 宽限后跳过。对照 2.6.34（HOLD 保持滑翔、律接管）：
        //   7/7 驻留完成、偏移 0.16~0.36 纹丝不动、0 次漂出、7 次落地开箱。
        //   y 下沉这一半由 12-A 吞掉 vy 注入压住；位置包拉拽是 12 号根因（12-B 用户裁定不改、12-C 取证）。
        holdTickCount = 0;
        holdStartOffset = hz;
        resetStuck();
        phase = Phase.HOLD;
        // ★2.3.114（用户 2026-09-30："每一个箱子上方不是有停顿的时间吗，在进入停顿的时候开启原版男中音的
        //   自动吃，在打开箱子前关闭。"）：**进入驻留就开自动吃**（驻留这 1 秒是空档，正好吃饭），
        //   到开箱那一刻（doOpenChest / beginDrop 之前）再关掉。只关我们自己开的那一次。
        enableAutoEatForHold();
        System.out.println(String.format(
            logTag + " 已到箱列正上方（偏移 %.2f 格）→ 原地驻留 %d tick（%.1f 秒）再掉落",
            hz, holdTicks.get(), holdTicks.get() / 20.0));
    }

    /**
     * ★2.6.176：城内 HOLD（含漂出容差后的 ALIGN 重试）期间，自动吃由本类负责开/关。
     * 古城飞行的 {@code syncCometModulesByAction()} 每 tick 也会抢着关 AutoEat —— 它只认
     * “下挖/500 以上平飞”，在 LOOTING 相位会把本类刚开的自动吃立刻关掉（进食永远不足 32 tick）。
     * 古城飞行看到本方法为 true 时不要再动 AutoEat，等本类在 beginDrop/doOpenChest 收尾。
     */
    public boolean ownsAutoEatForHold() {
        return false;   // ★2.6.227：按用户规则城内不自动吃，原「悬停开箱时拥有自动吃」整段停用
    }

    /** ★2.6.176：自动吃是否真的在进食（只认我们联动的彗星 AutoEat）。 */
    private boolean autoEatEating() {
        try {
            meteordevelopment.meteorclient.systems.modules.player.AutoEat eat =
                meteordevelopment.meteorclient.systems.modules.Modules.get()
                    .get(meteordevelopment.meteorclient.systems.modules.player.AutoEat.class);
            return eat != null && eat.isActive() && eat.eating;
        } catch (Throwable t) {
            return false;
        }
    }

    /** ★2.3.114：驻留期间替用户开「自动吃」（若本来就是开着的，不动它、也不在开箱时关它）。 */
    private void enableAutoEatForHold() {
        try {
            meteordevelopment.meteorclient.systems.modules.player.AutoEat eat =
                meteordevelopment.meteorclient.systems.modules.Modules.get()
                    .get(meteordevelopment.meteorclient.systems.modules.player.AutoEat.class);
            if (eat == null) return;
            if (eat.isActive()) {
                // ★2.6.176：这里**不能**把 autoEatOpenedByHold 清成 false。
                //   现场路径：HOLD 漂出容差 → beginAlign（不停 AutoEat）→ 再次 beginHold，
                //   此时 AutoEat 还开着；旧代码把它当成“用户本来开的”，于是 beginDrop 不再关它，
                //   开箱/掉落全程继续发食物包（用户：“放下食物之后还一直发食物的包”）。
                //   如果上一轮是我们开的，保留所有权，开箱前仍由我们关。
                return;
            }
            eat.toggle();
            autoEatOpenedByHold = true;
            System.out.println(logTag + " 驻留（箱子正上方停顿）→ 已开启「自动吃」（开箱前会关掉）");
        } catch (Throwable t) {
            autoEatOpenedByHold = false;
        }
    }

    /** ★2.3.114：开箱前关掉"驻留时我们替用户开的"自动吃。 */
    private void disableAutoEatForHold() {
        if (!autoEatOpenedByHold) return;
        autoEatOpenedByHold = false;
        try {
            meteordevelopment.meteorclient.systems.modules.player.AutoEat eat =
                meteordevelopment.meteorclient.systems.modules.Modules.get()
                    .get(meteordevelopment.meteorclient.systems.modules.player.AutoEat.class);
            if (eat != null && eat.isActive()) {
                eat.toggle();
                System.out.println(logTag + " 即将开箱 → 已关闭「自动吃」（驻留时开的）");
            }
        } catch (Throwable ignore) {
        }
    }

    /**
     * 驻留：水平速度恒为 0（引擎空闲悬浮硬写 x=z=0），确认还稳稳停在箱列正上方，
     * 停满设定时长才转 DROP（★2.6.35 9 的 stopGliding 已于 2.6.36 按实跑证据撤销：
     * 滑翔态是律接管的前提，驻留全程**保持滑翔**，见 {@link #beginHold} 处注释）。
     * 驻留期间漂出容差 → 回 ALIGN 重来（最多 3 轮）。
     */
    private void doHold() {
        ClientPlayerEntity p = mc.player;
        engine.dirFly = false;
        if (chest == null) { phase = Phase.DONE; return; }
        double hz = Math.hypot(chest.getX() + 0.5 - p.getX(), chest.getZ() + 0.5 - p.getZ());
        holdTickCount++;
        if (!descentAreaClear()) {
            skipUnreachable("驻留期间箱子周围掉落通道被方块挡住");
            return;
        }
        boolean aligned = hz <= dropTol.get();
        // ★2.6.35 9：原此处有 `!p.isGliding() && !aligned → skipTarget("滑翔中断且未对齐")`。
        //   此分支删除（裁定保留）：漂出容差已有下方 `holdTickCount > 5` 的重对位（最多 3 轮）兜着，
        //   滑翔闪断则由 doAlign 的 NO_GLIDE_GRACE=40 宽限（★2.6.35 2）等引擎拉回滑翔，不再当场跳过。
        if (!aligned && holdTickCount > 5) {
            if (++alignAttempts >= MAX_ALIGN_ATTEMPTS) {
                skipTarget(String.format("驻留期间漂出对齐容差（偏移 %.2f 格，已重试 %d 轮）", hz, alignAttempts));
            } else {
                System.out.println(String.format(logTag + " 驻留期间漂出容差（偏移 %.2f 格）→ 第 %d 轮重新对位",
                    hz, alignAttempts + 1));
                beginAlign();
            }
            return;
        }
        // ★2.6.35 9（用户裁定）：去掉 `|| !p.isGliding()` —— 完成条件只剩"停满设定时长"
        //   （HOLD_TIMEOUT=200 兜底防卡死）。stopGliding 已于 2.6.36 撤销、驻留保持滑翔后，
        //   该项按裁定维持删除：滑翔闪断时靠下方重对位 + doAlign 宽限接手，不再 0 tick 截断驻留。
        // ★2.6.176：驻留默认 20 tick，但 AutoEat 一口要 32 tick。旧代码一到 20 tick 就
        //   beginDrop → disableAutoEatForHold 把 AutoEat 关掉，饭刚嚼到一半就被收走；
        //   下一箱又开又关，表现为“进食时间过短 / 放下食物后还在发包”。
        //   现在：只要 AutoEat 还在 eating，就把驻留延长到这一口吃完（最多再等 5 秒）。
        boolean eating = autoEatEating();
        boolean holdDone = holdTickCount >= holdTicks.get() && !eating;
        if (holdTickCount == holdTicks.get() && eating) {
            System.out.println(logTag + " 驻留已满 " + holdTicks.get()
                + " tick，但自动吃还在进食 → 等它吃完再掉落（最多再等 " + EAT_HOLD_EXTRA_MAX + " tick）");
        }
        if (holdDone && aligned) {
            System.out.println(String.format(logTag + " 驻留完成：%d tick，驻留期间偏移 %.2f→%.2f 格，水平速度 %.4f",
                holdTickCount, holdStartOffset, hz, Math.hypot(p.getVelocity().x, p.getVelocity().z)));
            beginDrop(hz);
            return;
        }
        if (holdTickCount > HOLD_TIMEOUT
                && (!eating || holdTickCount > HOLD_TIMEOUT + EAT_HOLD_EXTRA_MAX)) {
            skipTarget("驻留超时（" + holdTickCount + " tick 仍停不稳"
                + (eating ? "，自动吃仍未结束" : "") + "）");
        }
    }

    /**
     * 开始**自由下坠**：关一次滑翔（{@code stopGliding}）+ 真的脱鞘翅 + 水平速度清零，
     * 之后 y 完全由原版重力接管（掉落期间不再有任何干预，见 {@link #doDrop}）。
     *
     * <p>★2026-09-24：原来这里调 {@code engine.disable()}，那会顺带做"脱鞘翅三步 clickSlot +
     * 补发 Full 包"—— 被服务端纠正的正是这类动作，已改为只关滑翔（鞘翅留身上，模块收尾时统一脱）。
     */
    private void beginDrop(double hz) {
        // ★2.3.125-C：开始掉落 → 关掉"等待时我们替用户开的"自动吃（吃饭会占用手/换槽，掉落要干净）。
        disableAutoEatForHold();
        // ★2.3.41 ②：先把"清零前"的水平速度读下来（日志要如实写进入自由下坠那一刻的实测值）
        Vec3d vBefore = mc.player.getVelocity();
        releaseKeys();
        engine.dirFly = false;
        engine.hoverFreeze = false;
        takeoff.disarm(mc.player);
        if (mc.player.isGliding()) mc.player.stopGliding();
        // ★★2026-09-24 修「下落段斜着飞」：2.2.1 我把这里改成了"只关滑翔、鞘翅留身上"，
        //   结果掉落途中又滑翔起来（鞘翅物理沿朝向飞）→ 实测 latest.log 10:54:22 进入掉落、
        //   10:54:24 报 `落点水平偏移 4.117 格`，中间那行 `[纠偏] … 滑翔=true`。
        //   现在恢复"**真的脱鞘翅**"（用本类自己的 unequipElytra，不是甲飞那套 engine.disable）：
        //   没穿鞘翅就绝不可能再滑翔 → 纯自由落体、竖直掉到箱顶；下一次起飞会重新穿上。
        unequipElytra();
        zeroHorizontalVelocity();
        // ★2.3.41 ②（用户原话："箱子在下坠前确认水平没有速度了就让他自由下坠"）：
        //   2.3.19 在这里把水平坐标钉死（每 tick setPosition 回写）治"掉落飘 5.5 格"，代价是
        //   服务端每 tick 位置校正都被我们抵掉 → 用户实测"下坠总有停顿感"（一次运行 136 次位置校正）。
        //   现在按用户要求改成：**下坠前确认水平速度已经是 0（见 doAlign 的压速度闸门），确认后完全自由落体**
        //   —— 钉坐标整段删除、掉落期间也不再每 tick 强制关鞘（只在下面这一处关一次）。
        //   若去掉钉坐标后重新出现横向漂移 → 由 doDrop 的落点偏移日志 + 掉落前那一行"压不到 0"如实暴露，
        //   绝不在这里偷偷把钉子加回来。
        dropStartY = mc.player.getY();
        dropHealth = mc.player.getHealth();
        dropTicks = 0;
        phase = Phase.DROP;
        System.out.println(String.format(
            logTag + " 已严格对齐箱列正上方（偏移 %.2f 格，y=%.2f，目标 y=%d）→ 进入自由下坠"
                + "（水平速度=%.3f,%.3f，清零前实测；不再每 tick 钉坐标/强制关鞘）",
            hz, dropStartY, chest.getY() + hoverHeightOf(chest), vBefore.x, vBefore.z));
    }

    /**
     * 自由掉落：进入掉落那一刻已经关过一次滑翔 + 脱鞘翅 + 水平速度清零（{@link #beginDrop}），
     * 掉落期间**什么都不干预** —— 不写坐标、不强制关滑翔、不清速度，纯原版重力自由落体；
     * 只判定落地（原判据）与超时兜底，并把落高/落点水平偏移/摔伤打出来。
     *
     * <p>★2.3.41 ②（用户原话："箱子在下坠前确认水平没有速度了就让他自由下坠，不要每 tick 钉坐标"）：
     * 这里原来的三行干预（{@code stopGliding()}、{@code zeroHorizontalVelocity()}、
     * {@code setPosition(dropAnchorX, y, dropAnchorZ)}）已整段删除。
     */
    private void doDrop() {
        ClientPlayerEntity p = mc.player;
        dropTicks++;
        boolean landed = p.isOnGround() || p.getY() <= chest.getY() + 0.9;
        if (landed && dropTicks > 1) {
            double dy = dropStartY - p.getY();
            double off = Math.hypot(chest.getX() + 0.5 - p.getX(), chest.getZ() + 0.5 - p.getZ());
            float dmg = dropHealth - p.getHealth();
            System.out.println(String.format(
                logTag + " 自由下坠落地（落高 %.1f 格，落点水平偏移 %.3f 格%s）",
                dy, off, dmg > 0.01f ? String.format("，摔伤 %.1f 点生命（生命 %.1f）", dmg, p.getHealth()) : ""));
            breakProgress = 0;
            waitTicks = 0;
            if (off > LAND_ALIGN_TOL) {
                // 落点没踩在箱子中心 → 贴地走过去（玩家碰撞箱 0.6 / 箱顶 0.875 → 必须 ≤0.1375 才算踩上）
                beginWalk("落点偏移 " + String.format("%.2f", off) + " 格");
            } else {
                beginOpenOrBreak();
            }
            return;
        }
        if (dropTicks > DROP_TIMEOUT) {
            skipTarget("自由下坠超时（" + DROP_TIMEOUT + " tick 未落地）");
        }
    }

    /**
     * ★2.3.13：出城飞行段收工 —— 停引擎/松键/收起飞组件，把 {@code chest} 清空、相位置 DONE，
     * 于是 {@link #externalFinished()} 立刻为真，「古城飞行」下一 tick 就会察觉并把这一段交回去
     * （接着从**人当前所在的那一列**竖直挖到地表）。
     *
     * <p><b>不</b>走 {@link #selectNextTarget()}（这里没有"下一个箱子"）。收尾动作照 2.2.9 的 `endFlight()`：
     * 关滑翔 + 水平速度清零（否则掉落途中又滑翔起来 → "下落段斜着飞"的老毛病）。
     *
     * <p>★2.6.43 修问题9（2.6.42 实跑 19:14:20 / 19:28:23 两次同秒红字「出城没有鞘翅…已关闭」）：
     * **收尾不再脱鞘翅**。出城飞行段一结束，「古城飞行」紧接着就要顺竖井垂直起飞（需要胸槽还是鞘翅）；
     * 旧代码在这里 QUICK_MOVE 屏幕槽 6 把鞘翅 shift 进背包，紧接着的起飞检查就在同一秒看到
     * 「胸槽=air」→ 起飞失败 → 报警关功能，人留在井底。两次实跑红字前 1~2 秒都有本方法打的
     * 「脱鞘翅：QUICK_MOVE 屏幕槽 6」，因果链完整。鞘翅穿在身上直接交回即可。
     */
    /**
     * ★2.6.111（用户原话："直接平飞到竖井列的顶端方块上落地"）：入城落地段收尾。
     *
     * @param landed true = 已落到竖井列顶端方块（关鞘 + 清水平速度）；
     *               false = 兜底收飞（保持滑翔，交回 {@link ElytraFlight} 原路兜底，不在这里硬关鞘）
     */
    private void finishEntryLanding(ClientPlayerEntity p, String why, boolean landed) {
        if (p == null) {
            entryLanding = false;
            entryLandingSession = false;
            entryWaiting = false;
            exitFlight = false;
            exitGoal = null;
            chest = null;
            // ★2.6.148（实跑 11:46:57 铁证：换城后 "离 D 列心 2271.7 格"、一路往西飞 2.3 km）：
            //   收工必须把 A→C→D→B 折线一起作废，否则下一座城直接沿用上一座城的 D 点。
            entryRoute = null;
            entryDirectTicks = 0;
            phase = Phase.DONE;
            System.out.println(logTag + " 入城落地段完成（" + why + "）：玩家已不存在，直接收尾");
            return;
        }
        releaseKeys();
        engine.dirFly = false;
        engine.hoverFreeze = false;
        takeoff.disarm(p);
        if (landed) {
            if (p.isGliding()) p.stopGliding();
            zeroHorizontalVelocity();
        }
        entryLanding = false;
        entryWaiting = false;
        entryLandingHovering = false;
        entryHoldTicks = 0;
        entrySettling = false;      // ★2.6.131
        entrySettleTicks = 0;
        entryNearAltitudeRecovering = false;
        shaftPartialLeg = false;
        shaftFallbackPoint = null;
        exitDescending = false;
        exitDropTicks = 0;
        exitFlight = false;
        exitGoal = null;
        chest = null;
        // ★2.6.148：折线同样作废（见上面 p==null 分支的说明）。
        entryRoute = null;
        entryDirectTicks = 0;
        phase = Phase.DONE;
        System.out.println(String.format(logTag
            + " 入城落地段完成（%s）：停在 %.1f,%.1f,%.1f，滑翔=%b"
            + " → 交回「古城飞行」开始下挖（全程不俯冲、不放落地水）",
            why, p.getX(), p.getY(), p.getZ(), p.isGliding()));
    }

    /**
     * ★2.6.130：**空中交接** —— 出城最后一段已经把玩家送进井壁段入口，保持滑翔直接收飞，
     * 不关鞘翅、不落地、不清速度。{@link #stopExternal()} 会把引擎/键位收掉，但会重新按住跳键，
     * 让下一 tick「古城飞行」的竖井上升段可以无缝接过。
     */
    private void finishExitFlightAirborne(double horiz, double dy, String why) {
        ClientPlayerEntity p = mc.player;
        if (p == null) {
            finishExitFlight(horiz, dy);
            return;
        }
        engine.dirFly = false;
        engine.hoverFreeze = false;
        exitDescending = false;
        exitDropTicks = 0;
        exitFlight = false;
        exitGoal = null;
        chest = null;
        phase = Phase.DONE;
        System.out.println(String.format(
            logTag + " 出城飞行段完成（%s）：停在 %.1f,%.1f,%.1f（偏移 %.2f 格，y 差 %.1f）"
                + " → **保持滑翔、空中交回「古城飞行」直接竖井上升**（不下降/不落地/不重新起飞）",
            why, p.getX(), p.getY(), p.getZ(), horiz, dy));
    }

    private void finishExitFlight(double horiz, double dy) {
        ClientPlayerEntity p = mc.player;
        // ★2.6.165（用户 2026-10-26 原话："我说了多少次没有上挖！删了多少遍怎么还留着？"；
        //   14:57:51 实跑：停在 -445994.5,-43.0,-149329.5（井列是 -446013,-149335，差了 20 格）
        //   却当成"到了井"→ 交回「古城飞行」从这一列挖到地表）：
        //   **出城只有一条路：飞到井列 → 沿竖井用烟花上升，绝不挖任何方块。**
        //   收工前先核对列心：不在井列上就**不收工**，重新规划回井列（最多 3 次，防止来回打转）。
        if (!entryLanding && exitFlight && p != null && exitShaftGoalCell != null) {
            double dHere = Math.hypot(p.getX() - (exitShaftGoalCell.x() + 0.5),
                p.getZ() - (exitShaftGoalCell.z() + 0.5));
            if (dHere > 2.0 && exitWrongColumnFinishes < 3) {
                exitWrongColumnFinishes++;
                System.out.println(String.format(logTag
                    + " 出城：收工位置离井列还有 %.1f 格（当前 %d,%d，井列 %d,%d）→ **不收工、不挖方块**，"
                    + "重新规划回井列（第 %d/3 次）",
                    dHere, p.getBlockX(), p.getBlockZ(),
                    exitShaftGoalCell.x(), exitShaftGoalCell.z(), exitWrongColumnFinishes));
                waypoints = null;
                planner = null;
                plannerResult = null;
                exitGoal = exitShaftGoalCell;
                phase = Phase.PLAN;     // 回规划阶段重新算到井列的路（不挖方块）
                return;
            }
        }
        // ★2.6.111：入城落地段失败/超时也走这个收口 —— 不能套出城那套"就地挖上去"的文案。
        if (entryLanding) {
            // ★2.6.138：把"未落地 → 交回 ElytraFlight 兜底"这条路也堵上 —— 只要 D→B 走完了（脚到了目标格上方），
        //   就不许再交回去落地水/自由落体（实跑 21:01:14 就是这样掉到 y=152、再被男中音走回去）。
        if (p == null || !p.isOnGround()) {
            ClientPlayerEntity pl = mc.player;
            double targetY = (chest == null || pl == null) ? Double.NaN : chest.getY();
            double hzHere = (pl == null || chest == null) ? 99
                : Math.hypot(pl.getX() - (chest.getX() + 0.5), pl.getZ() - (chest.getZ() + 0.5));
            if (pl != null && hzHere <= ENTRY_LAND_RADIUS && !Double.isNaN(targetY)
                    && pl.getY() - targetY <= 2.0) {
                double dyHere = pl.getY() - targetY;
                releaseKeys();
                engine.dirFly = false;
                engine.hoverFreeze = false;
                takeoff.disarm(pl);
                if (pl.isGliding()) pl.stopGliding();
                zeroHorizontalVelocity();
                entryLanding = false;
                entryLandingSession = false;
                entryWaiting = false;
                entryLandingHovering = false;
                entrySettling = false;
                entryRoute = null;
                exitFlight = false;
                exitGoal = null;
                chest = null;
                phase = Phase.DONE;
                System.out.println(String.format(logTag
                    + " 入城落地段完成（已到竖井列顶端，脚 y=%.2f 目标 y=%.2f，水平偏 %.2f）"
                    + " → **按已落地收尾**，不再交回 ElytraFlight",
                    pl.getY(), targetY, hzHere));
                return;
            }
        }
        finishEntryLanding(p, "未落到竖井顶（兜底收飞）", p != null && p.isOnGround());
            return;
        }
        releaseKeys();
        engine.dirFly = false;
        engine.hoverFreeze = false;
        takeoff.disarm(p);
        if (p.isGliding()) p.stopGliding();
        zeroHorizontalVelocity();
        exitAirHandover = false;   // ★2.6.130：老路收飞（下降/失败）不保持滑翔
        exitFlight = false;
        exitGoal = null;
        // ★2.6.90（实跑取证 16:42:00——以"卡住收飞"结束时没走 finishExitDescent，exitDescending 一直是 true，
        //   下一座城 16:44:50–16:45:01 十四秒里"抵达就开"那条兜底整段被跳过，一箱没开）：
        //   **出城不管从哪条路结束（落地 / 卡住收飞 / 规划失败 / 超时），这里一律把"正在往下飞"清掉。**
        //   finishExitDescent 也走本方法，所以只需在这一个收口点清。
        exitDescending = false;
        exitDropTicks = 0;
        shaftPartialLeg = false;
        shaftFallbackPoint = null;
        chest = null;
        phase = Phase.DONE;
        System.out.println(String.format(
            logTag + " 出城飞行段完成：停在 %.1f,%.1f,%.1f（距目标格 %.1f 格，y 差 %.1f）→ 交回「古城飞行」沿竖井用烟花上升（**不挖任何方块**）",
            p.getX(), p.getY(), p.getZ(), horiz, dy));
    }

    /** 落地后进入开箱（搜箱模式）或破箱。 */
    private void beginOpenOrBreak() {
        // 开箱交接必须是显式的“停止航向注入 + 进入悬停”，不能只改 phase。
        // 否则 OPEN/LOOT 的校正日志仍显示 dirFly=true，且交接先后顺序变化时
        // 上一拍的俯仰/方向会短暂继续参与控制。
        releaseKeys();
        engine.dirFly = false;
        engine.hoverFreeze = true;
        if (mc.player != null) chestHoverAnchorY = mc.player.getY();
        // ★2.6.134（用户 2026-10-24 原话："古城内若是到达开箱的位置，发现箱子的位置是空的，被挖掉的，
        //   直接判定为探索完成立即出城"）：**到位先看一眼箱子还在不在**。
        //   箱子被挖掉 / 换成别的方块 → 本城没有可推进的目标了，直接判"探索完成"收工出城，
        //   不再对它做悬停/开箱/重试那一整套。
        if (chest != null && mc.world != null
                && !mc.world.isChunkLoaded(chest.getX() >> 4, chest.getZ() >> 4) == false) {
            var st = mc.world.getBlockState(chest);
            if (!st.isOf(net.minecraft.block.Blocks.CHEST)
                    && !st.isOf(net.minecraft.block.Blocks.TRAPPED_CHEST)
                    && !st.isOf(net.minecraft.block.Blocks.BARREL)) {
                System.out.println(logTag + " 箱子 " + fmt(chest) + " 位置上已不是箱子（方块="
                    + net.minecraft.registry.Registries.BLOCK.getId(st.getBlock()) + "，被挖掉/被替换）"
                    + " → **直接判定本城探索完成，立即出城**（★2.6.134）");
                chestMissing = true;
                // ★2.6.228（崩溃根因）：EXIT_FLY 把 chest 复用为出城目标格（不是本城登记的箱子），
                //   它不在账本里 → 不能走"箱子被挖掉→判完成"（会 finish → 空指针）。
                if (ledger != null && !ledger.has(chest)) {
                    System.out.println(logTag + " 目标 " + fmt(chest) + " 不在本城账本里（出城目标格复用 chest）→ 不判完成、不开箱");
                    return;
                }
                targetFinished(TargetLedger.State.COLLECTED, 0, 0, "箱子已不存在（被挖掉）→ 判完成");
                return;
            }
        }
        if (mode.get() == ChestMode.SEARCH) {
            openTicks = 0;
            openTimer = 0;
            openSent = false;
            phase = Phase.OPEN;
        } else {
            phase = Phase.BREAK;
        }
    }

    /** ★2.6.134：本次会话是否遇到过"箱子位置是空的"（宿主要据此直接出城）。 */
    private boolean chestMissing = false;

    /** ★2.6.134：给「古城飞行」用 —— 本次会话是否有箱子"位置上已不存在"（→ 应判本城完成、立即出城）。 */
    public boolean chestMissingEncountered() { return chestMissing; }

    private void beginWalk(String why) {
        releaseKeys();
        engine.dirFly = false;
        cancelWalkPathing();        // ★2.3.41 ③：清掉上一次走正残留的男中音目标
        walkTicks = 0;
        walkPathSent = false;
        walkPathResent = false;
        phase = Phase.WALK;
        System.out.println(logTag + " " + why + " → 交给男中音走到箱子正上方（不再每 tick 改视角/按前进键）");
    }

    /**
     * 落地走正：**用男中音（Baritone）寻路**走到"箱子正上方那一格"（= 站在箱子上，目标格 = 箱子同列、
     * 箱顶上一格的可站格），到位（水平偏移 ≤ {@link #LAND_ALIGN_TOL}）或超时（{@link #WALK_TIMEOUT}）
     * 就收工进开箱/破箱。
     *
     * <p>★2.3.41 ③（用户原话："走到箱子上方改用男中音"）：这里原来是每 tick {@code setYaw/setPitch}、
     * 每 4 tick {@code PacketDedup.forceLook()} + 手发视角包、再按 {@code forwardKey/jumpKey} 自己走 ——
     * 用户实测"卡顿、好转视角、被拉回"（日志里还有 `落点偏移 0.98 格 → 微调结束：偏移 0.738 格（超时）`）。
     * 现在整段换成男中音寻路（用法照 {@code AncientCityFly.doExitDig}）：本方法**不再改视角、不再按前进键**，
     * 走路交给男中音自己。
     *
     * <p>三条路都有日志：开始寻路（目标格坐标）/ 到位 / 超时（含"没装男中音、寻路一直不起作用"的说明）。
     */
    private void doWalk() {
        ClientPlayerEntity p = mc.player;
        engine.dirFly = false;
        if (chest == null) { phase = Phase.DONE; return; }
        if (p.isGliding()) p.stopGliding();   // 滑翔态寻路/按键都走不动 → 先脱滑翔
        double cx = chest.getX() + 0.5, cz = chest.getZ() + 0.5;
        double hz = Math.hypot(cx - p.getX(), cz - p.getZ());
        walkTicks++;
        // ★2.3.56（用户 2026-09-26："改吧"）：**收工判据加"已在箱子正上方那一格"**。
        //   原来只有 `hz <= LAND_ALIGN_TOL(0.15)`（亚方块级），而负责走路的是**男中音按方块寻路**到 chest.up()，
        //   它按"格"判定到达 —— 日志实证：`走正：男中音寻路 → 目标格 -466149,-46,-138263（…；玩家 -466149,-46,-138263，水平偏移 0.35 格）`
        //   **玩家和目标格是同一格**，男中音认为已经到了、一步不走 → hz 永远降不到 0.15 → 只能等满
        //   WALK_TIMEOUT(60 tick = 3 秒) → 超时后按现状开箱（而且每次都开成功）。
        //   实测：2026-09-26 18:30 那局 15 箱里 **10 次白等 3 秒**，只有偏移 ≤0.15 的 5 箱是秒开。
        //   现在：脚格 == 箱子正上方那一格（且 onGround）就算到位 → 那 10 次 3 秒等待直接消失，
        //   开箱结果不变（开箱/破箱靠交互射线，0.35 格偏移本来就不影响）。
        // ★2.6.34 乙（用户本轮裁定"甲乙"，原话：「上一轮添加的新的判断，查看开箱慢的原因」；
        //   脚注 :3585 引用你 2026-09-26 原话"改吧"）：**修 ★2.3.56 那条 `inCell` 判据**。
        //   旧写法 `p.getBlockPos().equals(chest.up())` **恒 false** —— 病根是 Y 跨整格边界：
        //   服务端把玩家 y 从箱子顶 -46.0 拉到 **-46.13**，`floor(-46.13) = -47` 而 `chest.up().y = -46`，
        //   只差 0.13 格却差了整整一格 → 判据永远不成立；同时男中音又是"假寻路/算完没动"
        //   （2.6.33 现场 t=70..125 水平速度恒 `0.000`、`vy=-0.078` 卡住不动）→ hz 一格没降
        //   → `hz <= LAND_ALIGN_TOL(0.15)` 也恒 false → **8 箱里 6 箱白等满 WALK_TIMEOUT(60 tick = 3 秒)**
        //   才超时放行（源码 :3589 自认"超时后按现状开箱，而且每次都开成功"）。
        //   改成"**同列 + 高度落在箱子顶 ±1.5 格内**"：2.6.33 那轮 8 条寻路日志里
        //   玩家 XZ 与目标列**完全相同**（只差 Y，例：目标 -521678,-46,-131835 / 玩家 -521678,-47,-131835），
        //   这条一改那 6 次 3 秒等待直接消失。`LAND_ALIGN_TOL`、`WALK_TIMEOUT` 两个常量**不动**。
        boolean inCell = p.getBlockPos().getX() == chest.getX()
            && p.getBlockPos().getZ() == chest.getZ()
            && Math.abs(p.getY() - (chest.getY() + 1.0)) < 1.5;
        boolean centered = p.isOnGround() && (hz <= LAND_ALIGN_TOL || inCell);
        boolean fell = p.getY() < chest.getY() - 0.5;          // 掉下去了（说明走歪/踩空）→ 放弃走正
        boolean timeout = walkTicks > WALK_TIMEOUT;
        if (centered || fell || timeout) {
            cancelWalkPathing();      // 收工：撤掉男中音的目标，否则它会继续接管移动
            releaseKeys();
            String why = hz <= LAND_ALIGN_TOL ? "已站到箱子正上方"
                : inCell ? "已在箱子正上方那一格（按现状开箱，不再等满超时）"
                : (fell ? "走歪掉下去了" : "超时");
            System.out.println(String.format(
                logTag + " 男中音走正结束：偏移 %.3f 格（%s），%s",
                hz, why,
                mode.get() == ChestMode.SEARCH ? "准备开箱" : "准备破箱"));
            beginOpenOrBreak();
            return;
        }
        // ★2.6.43 修问题8（走位段心跳）：走正最长 60 tick（3 秒），中途一行不打 —— 取证时
        //   只看得到"发寻路"和"走正结束"两头，中间为什么一直没站好（偏多远、落没落地、
        //   inCell 判据差在哪）全是空白。每秒补一行现状；只在还在走时打（收工分支已 return）。
        if (walkTicks % 20 == 0) {
            System.out.println(String.format(
                logTag + "[走正心跳] 还没站好（第 %d tick）：偏移 %.2f 格（容差 %.2f），inCell=%b，onGround=%b，"
                    + "y=%.2f（箱 y=%d，inCell 判据 y∈[%.1f,%.1f]），已发寻路=%b，已重发=%b",
                walkTicks, hz, LAND_ALIGN_TOL, inCell, p.isOnGround(), p.getY(), chest.getY(),
                chest.getY() + 1.0 - 1.5, chest.getY() + 1.0 + 1.5, walkPathSent, walkPathResent));
        }
        walkToChestTop();
        resetStuck();   // 走路阶段不动用"飞行卡住"判定（原地起步/贴墙走都属正常）
    }

    /**
     * ★2.3.41 ③：把"走到箱子正上方那一格"交给男中音。
     *
     * <p>用法照 {@code AncientCityFly.doExitDig}：同一目标只发一次；{@code !isPathing} 时最多重发一次
     * （{@link #WALK_REPATH_MAX}）。额外加了 {@code !isBusy} 守卫 —— 男中音"正在算路"时
     * {@code isPathing()} 本来就恒为 false（工程既有教训：算路期间重发会把 CustomGoalProcess 重置、
     * 路径永远算不完），所以算路中绝不重发。
     */
    private void walkToChestTop() {
        ClientPlayerEntity p = mc.player;
        BlockPos goal = chest.up();
        Object b = BaritoneBridge.getPrimary();
        if (b == null) {
            if (!walkPathSent) {
                walkPathSent = true;
                System.out.println(logTag + " 走正：没有可用的男中音（未安装 Baritone）→ 无法寻路，"
                    + "按超时兜底（" + WALK_TIMEOUT + " tick 后按现状开箱/破箱）；本应寻路到的目标格 = " + fmt(goal));
            }
            return;
        }
        if (!walkPathSent) {
            walkPathSent = true;
            System.out.println(logTag + String.format(
                " 走正：男中音寻路 → 目标格 %s（= 箱子 %s 正上方那一格；玩家 %s，水平偏移 %.2f 格）",
                fmt(goal), fmt(chest), fmt(p.getBlockPos()),
                Math.hypot(chest.getX() + 0.5 - p.getX(), chest.getZ() + 0.5 - p.getZ())));
            BaritoneBridge.pathTo(b, goal);
            return;
        }
        if (!BaritoneBridge.isPathing(b) && !BaritoneBridge.isBusy(b)
                && !walkPathResent && WALK_REPATH_MAX > 0) {
            walkPathResent = true;
            BaritoneBridge.pathTo(b, goal);
            System.out.println(logTag + " 走正：男中音不在寻路（假寻路/算完没动）→ 重发一次目标格 " + fmt(goal));
        }
    }

    /** ★2.3.41 ③：走正收工 —— 撤掉男中音的寻路目标，并复位"已发/已重发"标记。 */
    private void cancelWalkPathing() {
        Object b = BaritoneBridge.getPrimary();
        if (b != null) BaritoneBridge.cancel(b);
        walkPathSent = false;
        walkPathResent = false;
    }

    /** 把水平速度钉成 0（保留竖直速度），保证掉落轨迹是纯竖直的。 */
    private void zeroHorizontalVelocity() {
        ClientPlayerEntity p = mc.player;
        if (p == null) return;
        Vec3d v = p.getVelocity();
        if (v.x != 0.0 || v.z != 0.0) p.setVelocity(0.0, v.y, 0.0);
    }

    /**
     * ★丙（用户 2026-10-08 裁定"甲丙"）：对位段三个等待分支（等烟花 / 悬停刹 4 tick / 压水平速度）
     * 每 tick 打一行的诊断探针。<b>纯日志、零行为改动</b> —— 只读状态，不写任何字段。
     *
     * <p>要看清两件事：
     * <ol>
     *   <li>本 tick 到底还有没有人往水平方向注入速度（{@code dirFly / dirSpeed / hv}）；</li>
     *   <li>等待期间竖直有没有在沉（{@code y / centerY / 相对悬停格 / vy}）——
     *       这是甲回滚后遗留的待验证风险点（{@code HOVER_HOLD_Y=false} ⇒ applyHover 不碰 y）。</li>
     * </ol>
     *
     * @param branch  当前在哪个等待分支（等烟花 / 刹车 / 压速度）
     * @param hz      到箱子中心的水平偏移（格）
     * @param hoverY  本箱的悬停层 y
     */
    private void waitProbe(String branch, double hz, double hoverY) {
        ClientPlayerEntity p = mc.player;
        if (p == null) return;
        Vec3d v = p.getVelocity();
        System.out.println(String.format(
            logTag + " [等待探针] %s dirFly=%b dirSpeed=%.3f hv=%.4f vy=%.4f"
                + "｜hz=%.3f y=%.2f centerY=%.2f 悬停格=%.2f 相对悬停格=%+.2f"
                + "｜rocketWait=%d/%d brake=%d/%d dropBrake=%d/%d waitTicks=%d",
            branch, engine.dirFly, engine.dirSpeed, Math.hypot(v.x, v.z), v.y,
            hz, p.getY(), centerY(), hoverY, hoverY - centerY(),
            rocketWaitTicks, ROCKET_WAIT_MAX, brakeTicks, BRAKE_TICKS,
            dropBrakeTicks, DROP_HSPEED_WAIT_MAX, waitTicks));
    }

    private void aimFly(Vec3d from, Vec3d to) {
        float[] rot = FlyRotation.getRotation(from, to);
        aimFly(rot[0], rot[1]);
    }

    /** 只改变速度注入方向，不修改玩家实际 yaw/pitch。 */
    private void injectDirection(float yaw, float pitch) {
        engine.dirYaw = yaw;
        engine.dirPitch = pitch;
    }

    /** 照搬 Follower：先把本地视角 snap 到注入方向，再喂引擎。 */
    private void aimFly(float yaw, float pitch) {
        mc.player.setYaw(yaw);
        mc.player.setPitch(pitch);
        injectDirection(yaw, pitch);
    }

    private void resetStuck() {
        ClientPlayerEntity p = mc.player;
        if (p != null) {
            lastX = p.getX();
            lastY = p.getY();
            lastZ = p.getZ();
        }
        stuckTicks = 0;
    }

    private boolean stuck() {
        ClientPlayerEntity p = mc.player;
        double dx = p.getX() - lastX, dy = p.getY() - lastY, dz = p.getZ() - lastZ;
        lastX = p.getX();
        lastY = p.getY();
        lastZ = p.getZ();
        if (dx * dx + dy * dy + dz * dz < 0.0004) stuckTicks++;
        else stuckTicks = 0;
        stuckProbe(p, dx, dy, dz);
        return stuckTicks > stuckTimeout.get();
    }

    /**
     * ★2.6.87 探针（用户 2026-10-18「在最新版本里加上探针吧」）：<b>位置未动时的逐拍快照</b>。
     *
     * <p><b>要问清的两件事</b>（2026-10-18 那份 12 小时日志留下的两个硬骨头，都还没答案）：
     * <ol>
     *   <li><b>vy=0.850 是哪来的？</b> —— 日志里程序指令一直是 {@code dirSpeed=0.08}，实测 vy 却是 0.850，
     *       差 10 倍。而那批卡死的服务端「位置校正=0 次、速度校正=0 次」。所以要分清：
     *       是服务端发了个速度包把值改成 0.85，还是我们自己的哪一步写进去的。</li>
     *   <li><b>为什么位置一格不动？</b> —— 速度字段非零却不动，能造成这件事的机制只有一个：
     *       这一拍的移动计算压根没执行（travel 被取消 → 原版 {@code move()} 没跑）。
     *       但日志当时没有这个标记，所以无法确认。</li>
     * </ol>
     *
     * <p><b>所以这一行同时打四组数</b>：程序写的速度 / 实测的速度 / 服务端速度包的值+到达时刻 /
     * 本拍有没有取消 travel。只要这三组对不上，问题立刻归到某一侧。
     *
     * <p><b>只打三处，不刷屏</b>：未动的第 1 拍（现场）、每 10 拍（过程）、判定卡死那一拍（终局）。
     * 一次卡死 6 行上下，194 次卡死约 1200 行 —— 12 小时的量级，可以接受。
     *
     * <p><b>纯日志，零行为变更</b>：不动任何判定、不动任何速度，只读现有遥测字段。
     */
    private void stuckProbe(ClientPlayerEntity p, double dx, double dy, double dz) {
        if (stuckTicks <= 0) return;
        boolean first = stuckTicks == 1;
        boolean every10 = stuckTicks % 10 == 0;
        boolean finalShot = stuckTicks == stuckTimeout.get() + 1;
        if (!first && !every10 && !finalShot) return;

        ElytraControlLaw law = engine.law;
        Vec3d real = p.getVelocity();
        long age = p.age;
        long velAge = engine.lastVelocityCorrectionAge;
        System.out.println(String.format(
            logTag + " ★卡死探针%s 未动第 %d/%d 拍 | 本拍位移=(%.3f,%.3f,%.3f) 位置=(%.2f,%.2f,%.2f) 实测速度=(%.3f,%.3f,%.3f)",
            first ? "【起】" : (finalShot ? "【终】" : "    "),
            stuckTicks, stuckTimeout.get() + 1, dx, dy, dz, p.getX(), p.getY(), p.getZ(),
            real.x, real.y, real.z));
        System.out.println(String.format(
            "  | 我们写的：速度=(%.3f,%.3f,%.3f) 悬停=%b 本拍取消travel=%b 累计取消=%d 已发烟花=%d",
            law.lastInjected.x, law.lastInjected.y, law.lastInjected.z,
            law.hovering, law.travelCancelledLastTick, law.travelCancelCount, law.fireworkCount));
        System.out.println(String.format(
            "  | 指令：dirSpeed=%.2f amountFloor=%.2f dirPitch=%.1f dirYaw=%.1f dirFly=%b hoverFreeze=%b",
            engine.dirSpeed, law.amountFloor, engine.dirPitch, engine.dirYaw, engine.dirFly, engine.hoverFreeze));
        System.out.println(String.format(
            "  | 服务端：位置校正=%d次(距今%d拍) 速度校正=%d次 最近速度包=(%.3f,%.3f,%.3f) 到达于第%d拍(距今%d拍) 静止段吞包=%b",
            engine.setbackCount, engine.ticksSinceSetback, engine.velocityCorrectionCount,
            engine.lastVelocityCorrectionX, engine.lastVelocityCorrectionY, engine.lastVelocityCorrectionZ,
            velAge, velAge < 0 ? -1 : (int) (age - velAge), engine.suppressVelocityCorrections));
        System.out.println(String.format(
            "  | 玩家：滑翔=%b 无重力=%b 悬停tick=%d 末段=%s",
            p.isGliding(), p.hasNoGravity(), law.travelCancelCount,
            hoverBlockDesc()));
    }

    /**
     * ★2.6.87 探针的最后一格：<b>人自己占的那两格 + 头顶一格到底是什么方块</b>。
     *
     * <p>为什么必须现场打：2026-10-18 我曾断言"四周紧挨着方块所以卡住"，被你直接否掉了 ——
     * 玩家身体是竖的、中心在格子正中，只要中心那一格是空的，上下移动本来就碰不到旁边的方块。
     * 光看日志永远分不清"上下被夹"和"移动计算没执行"，只有把**头顶那一格**的真实方块打出来才算证据。
     * 空 = 不是被方块挡住（那就只能是 travel 被取消 / 服务端介入）。
     */
    private String hoverBlockDesc() {
        try {
            if (mc.world == null || mc.player == null) return "(世界未加载)";
            net.minecraft.util.math.BlockPos bp = mc.player.getBlockPos();
            StringBuilder sb = new StringBuilder();
            sb.append("脚格=").append(mc.world.getBlockState(bp).getBlock().getName().getString());
            sb.append(" 头顶格(").append(bp.getY() + 1).append(")=")
              .append(mc.world.getBlockState(bp.up()).getBlock().getName().getString());
            return sb.toString();
        } catch (Throwable t) {
            return "(取方块失败:" + t.getClass().getSimpleName() + ")";
        }
    }

    // ================= 环节四：自动收取 =================

    private void doOpenChest() {
        ClientPlayerEntity p = mc.player;
        ScreenHandler h = p.currentScreenHandler;
        // ★2.3.114（用户 2026-09-30："在进入停顿的时候开启原版男中音的自动吃，在打开箱子前关闭。"）：
        //   开箱动作开始前，把"驻留时我们替用户开的自动吃"关掉。
        disableAutoEatForHold();
        if (openSent && h != null && h != p.playerScreenHandler && ContainerSlots.isContainer(h)) {
            lootTicks = 0;
            lootTimer = 0;
            lootTaken = 0;
            lootItems = 0;     // ★2.6.98：本箱物品个数（结算按「个」报，不再按搬动次数报「组」）
            lootApples = 0;    // ★2.6.98：本箱附魔金苹果个数（只给预测核对用）
            transfer = new LootTransfer(64, 64, LOOT_CONFIRM);
            phase = Phase.LOOT;
            System.out.println(logTag + " 箱子 " + chest + " 已打开，开始取白名单战利品（" + lootWhitelistText() + "）");
            // ★2.3.31/2.3.33（用户："附魔金箱还是与实际不符合" + 两趟自查流程）：取物**之前**，把箱子里
            //   **实际开出来的整箱物品**（按 id 聚合）与我们枚举时每个候选种子变体的整箱预测对一遍，
            //   一行日志点出"哪个变体完全一致"。只读，不影响任何决策。
            fuyi.modid.ancient.LootPredictionProbe.report(chest, containerSummary(h), countApplesInOpenContainer(h));
            return;
        }
        if (h != null && h != p.playerScreenHandler && ContainerSlots.isContainer(h)) {
            closeScreenNow();   // 遗留的其它容器界面：先关掉，绝不能误当成这个箱子
            return;
        }
        openTicks++;
        if (openTicks > OPEN_TIMEOUT) {
            // ★2.6.38：原"超时且落点偏移 → 男中音走正再试一次"已随 WALK 相位退役（新流程不再落地）；
            //   悬停位原地重试到超时就如实记失败（用户裁定：不要等了）。
            targetFailed("开箱超时（" + OPEN_TIMEOUT + " tick 未开屏）");
            return;
        }
        // ★2.6.38：原 `if (!p.isOnGround()) { openTimer = 0; return; }` 已删除 —— 开箱改在
        //   「箱子上方一格」的律悬停位进行，落地不再是前提；瞄准/交互包与落地时完全相同
        //   （lookAtPoint(chestTopFace) + BlockHitResult(face, UP, chest)，悬停位到命中点约 2~3 格，
        //   远小于 4.5 格交互距离）。悬停由 hoverFreeze 声明式维持（见 tickWork）。
        openTimer++;
        Vec3d face = chestTopFace();
        if (openTimer <= AIM_LOOK) {
            PacketDedup.forceLook();
            lookAtPoint(face, p);
            return;
        }
        if (openTimer < AIM_LOOK + AIM_WAIT) return;   // 静候旋转被服务端应用（不可与交互同 tick）
        lookAtPoint(face, p);
        int sel = p.getInventory().getSelectedSlot();
        if (PacketDedup.slotChanged(sel)) {
            p.networkHandler.sendPacket(new net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket(sel));
        }
        DV.of(McApi.class).sendBlockInteract(p, Hand.MAIN_HAND, new BlockHitResult(face, Direction.UP, chest, false));
        openSent = true;
        openTimer = 0;
    }

    /** ★2.6.86：这一格是不是「拿取战利品」里勾了的东西（全不勾 = 一个都不取）。 */
    private boolean isWhitelistedLoot(ItemStack s) {
        return lootWhitelisted(s);
    }

    /**
     * ★2.6.68（用户 2026-10-13 原话："我在需要从箱子里拿取的物品里加入的紫水晶，结果呢，
     * 因为丢弃白名单里没有，你就把紫水晶当垃圾丢掉，我希望获取的东西可能是垃圾吗？"）：
     * **同一份判定对外公开** —— 「古城飞行」的丢弃逻辑（{@code keepItem}）直呼本方法，
     * 于是"从箱子里拿"和"不当垃圾丢"永远是同一张表，加了新物品只改一处、两边同时生效。
     *
     * <p>★2.6.86：**按物品本身比**，不再一条条写死。原来写死的六条里「附魔之瓶」那条是错的
     * —— 它判的是 {@code isOf(Items.POTION) && 显示名含中文"附魔之瓶"}，可附魔之瓶的真身是
     * {@code minecraft:experience_bottle}（独立物品，不是 potion），而且这台没中文语言包、
     * 显示名是英文，两个条件不可能同时成立 → 2026-10-15 14:31 那局实际开出的 9 个附魔之瓶一个没拿。
     * 现在勾哪个物品就认哪个物品，不存在这种"名字对不上"的可能。
     */
    public boolean lootWhitelisted(ItemStack s) {
        if (s == null || s.isEmpty()) return false;
        // ★2.6.251（用户 2026-11-04："将腐肉和蜘蛛眼移出白名单，怎么，就因为它可以吃就当成食物不丢弃了吗？"）：
        //   **代码层强制排除**，不管你配置里有没有勾它们 —— 腐肉/蜘蛛眼一律按垃圾处理：
        //   不取、不保留、不装盒（{@link #lootWhitelistItems()} 同样过滤，免得补给装盒时又把它俩捡回来）。
        if (s.isOf(Items.ROTTEN_FLESH) || s.isOf(Items.SPIDER_EYE)) return false;
        for (Item it : takeLoot.get()) {
            if (s.isOf(it)) return true;
        }
        return false;
    }

    /**
     * ★2.6.93：把「拿取战利品」白名单原样交给补给装盒用 —— 装盒的战利品就是这里勾中的东西，
     * 不再另写一份「只装附魔金苹果」的清单。
     */
    public List<Item> lootWhitelistItems() {
        List<Item> out = new ArrayList<>();
        for (Item it : takeLoot.get()) {
            // ★2.6.251：腐肉/蜘蛛眼永远不进"战利品"清单（配置里勾了也不算）
            if (it == Items.ROTTEN_FLESH || it == Items.SPIDER_EYE) continue;
            out.add(it);
        }
        return out;
    }

    /** ★2.6.86：当前勾了哪几样（开每个箱子时打一行，别让用户以为还是只取金苹果）。 */
    private String lootWhitelistText() {
        List<Item> picked = takeLoot.get();
        if (picked.isEmpty()) return "（一个都不勾 = 一个都不取）";
        StringBuilder sb = new StringBuilder();
        for (Item it : picked) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(it.getName().getString());
        }
        return sb.toString();
    }

    /** ★2.6.65：开着的容器界面里附魔金苹果的**个数**（"预测 vs 实开"对照用；只数容器槽，不数玩家背包）。 */
    private static int countApplesInOpenContainer(ScreenHandler h) {
        int n = 0;
        int size = ContainerSlots.containerSize(h);
        for (int i = 0; i < size; i++) {
            ItemStack s = h.getSlot(i).getStack();
            if (!s.isEmpty() && s.isOf(Items.ENCHANTED_GOLDEN_APPLE)) n += s.getCount();
        }
        return n;
    }

    /** ★2.3.33：开着的容器界面里全部物品的摘要（按物品 id 聚合、按 id 排序）—— 用于整箱比对。 */
    private static String containerSummary(ScreenHandler h) {
        int size = ContainerSlots.containerSize(h);
        List<ItemStack> stacks = new ArrayList<>(size);
        for (int i = 0; i < size; i++) stacks.add(h.getSlot(i).getStack());
        return fuyi.modid.ancient.LootPredictionProbe.summarize(stacks);
    }

    private void doLoot() {
        ClientPlayerEntity p = mc.player;
        ScreenHandler h = p.currentScreenHandler;
        if (h == null || h == p.playerScreenHandler || !ContainerSlots.isContainer(h)) {
            finishLoot();
            return;
        }
        lootTicks++;
        if (lootTicks > LOOT_TIMEOUT) {
            closeScreenNow();
            if (lootItems > 0) targetFinished(TargetLedger.State.COLLECTED, lootItems, lootApples,
                "取物超时但已取走 " + lootItems + " 个");
            else targetFailed("取物超时且未取到任何白名单战利品");
            return;
        }
        if (lootTimer > 0) { lootTimer--; return; }
        int size = ContainerSlots.containerSize(h);
        List<Boolean> matches = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            ItemStack s = h.getSlot(i).getStack();
            matches.add(isWhitelistedLoot(s));
        }
        LootTransfer.Decision d = transfer.next(matches);
        switch (d.state()) {
            case MOVING -> {
                // ★2.6.98：搬之前先按**这一格的实际个数**记账（附魔之瓶常是一格 1~3 个，
                //   按「搬了几次」报「组」会把 29 个说成 29 组）。
                ItemStack src = h.getSlot(d.slot()).getStack();
                if (isWhitelistedLoot(src)) {
                    lootItems += src.getCount();
                    lootItemsTotal += src.getCount();
                    if (src.isOf(Items.ENCHANTED_GOLDEN_APPLE)) lootApples += src.getCount();
                    System.out.println(logTag + " 取出「" + net.minecraft.registry.Registries.ITEM.getId(src.getItem()).getPath()
                        + "」×" + src.getCount() + "（本箱累计 " + lootItems + " 个）");
                }
                mc.interactionManager.clickSlot(h.syncId, d.slot(), 0, SlotActionType.QUICK_MOVE, p);
                lootTimer = LOOT_INTERVAL;
            }
            case SETTLING -> lootTimer = LOOT_INTERVAL;   // 等服务端确认容器已空
            case DONE -> {
                closeScreenNow();
                targetFinished(TargetLedger.State.COLLECTED, lootItems, lootApples,
                    "已取走 " + lootItems + " 个");
            }
            case EMPTY -> {
                // 预测有苹果、实际是空箱：如实记为空箱，绝不计入收取成功
                closeScreenNow();
                targetFinished(TargetLedger.State.EMPTY, 0, 0, "预测有苹果但实际为空箱");
            }
            case STUCK -> {
                closeScreenNow();
                if (lootItems > 0) targetFinished(TargetLedger.State.COLLECTED, lootItems, lootApples,
                    "容器内仍有残留，已取走 " + lootItems + " 个");
                else targetFailed("无法搬出白名单战利品（背包可能已满）");
            }
        }
    }

    /** 界面被服务端提前关闭：只有真的搬走过才记成功，否则如实记为失败（可重试）。 */
    private void finishLoot() {
        if (lootItems > 0) {
            System.out.println(logTag + " 箱子 " + chest + " 界面已关闭，共取走 " + lootItems + " 个");
            targetFinished(TargetLedger.State.COLLECTED, lootItems, lootApples, "已取走 " + lootItems + " 个");
        } else {
            targetFailed("容器界面被提前关闭，未取到白名单战利品");
        }
    }

    private Vec3d chestTopFace() {
        // 箱子外形高 0.875，命中点必须在真实表面以内，否则服务端重做射线会判面不一致。
        return new Vec3d(chest.getX() + 0.5, chest.getY() + 0.87, chest.getZ() + 0.5);
    }

    private void closeScreenNow() {
        if (mc.player != null && mc.player.currentScreenHandler != null
            && mc.player.currentScreenHandler != mc.player.playerScreenHandler) {
            mc.player.closeHandledScreen();
        }
        if (mc.currentScreen != null) mc.setScreen(null);
    }

    private void doBreak() {
        equipAxe();
        ClientPlayerEntity p = mc.player;
        lookAtBlock(chest, p);
        mc.options.attackKey.setPressed(true);
        breakProgress++;
        if (breakProgress == 1) {
            System.out.println(logTag + " 破箱开始 手持=" + p.getMainHandStack().getItem());
        }
        if (mc.world.getBlockState(chest).isAir()) {
            airConfirmTicks++;
            if (airConfirmTicks >= 3 && breakProgress > 8) {
                System.out.println(logTag + " 箱子 " + chest + " 已破，等待吸取物品");
                mc.options.attackKey.setPressed(false);
                breakProgress = 0;
                airConfirmTicks = 0;
                waitTicks = 0;
                phase = Phase.PICKUP;
            }
        } else {
            airConfirmTicks = 0;
        }
        if (breakProgress > 150) {
            mc.options.attackKey.setPressed(false);
            breakProgress = 0;
            airConfirmTicks = 0;
            targetFailed("箱子长时间挖不破（可能被保护/挖错方块）");
        }
    }

    private void doPickup() {
        waitTicks++;
        boolean noItemsNear = true;
        for (Entity e : mc.world.getEntities()) {
            if (e instanceof ItemEntity && e.squaredDistanceTo(mc.player) < 64.0) { noItemsNear = false; break; }
        }
        if ((noItemsNear && waitTicks > 8) || waitTicks > 80) {
            waitTicks = 0;
            targetFinished(TargetLedger.State.COLLECTED, 0, 0, "破箱后已吸取掉落物");
        }
    }

    private void doRise() {
        engine.dirFly = false;
        engine.hoverFreeze = false;
        waitTicks++;
        // ★2026-09-24：竖直起飞同样走 ElytraTakeoff（原来靠 engine.keepElytraOn 让甲飞换装循环 START）
        //   注意条件只看"当前没在跑"：arm() 自己会复位 started，所以每一段竖井起飞都能重新起。
        if (!takeoff.isArmed()) {
            takeoff.enabled = true;
            takeoff.pitch = fuyi.modid.ElytraFlight.TAKEOFF_PITCH;
            takeoff.maxTicks = 0;
            takeoff.arm();
        }
        takeoff.tick(mc.player);
        boolean risen = mc.player.isGliding() && !mc.player.isOnGround();
        if (risen) {
            releaseKeys();
            takeoff.disarm(mc.player);
            waitTicks = 0;
            System.out.println(logTag + " 竖直起飞完成，取下一个规划箱");
            if (chest != null) beginLeg();
            return;
        }
        if (waitTicks > 140) {
            releaseKeys();
            takeoff.disarm(mc.player);
            waitTicks = 0;
            System.out.println(logTag + " 竖直起飞超时" + (takeoff.failReason().isEmpty() ? "" : "（" + takeoff.failReason() + "）") + "，回地面重新规划");
            beginLeg();
        }
    }

    // ================= 真实世界核对（不改变目标集） =================

    private void auditRealChests() {
        if (chest == null) return;
        ClientPlayerEntity p = mc.player;
        int r = scanRadius;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                for (int dy = -24; dy <= 8; dy++) {
                    BlockPos pos = new BlockPos(p.getBlockX() + dx, p.getBlockY() + dy, p.getBlockZ() + dz);
                    if (scannedChests.contains(pos)) continue;
                    Block b = mc.world.getBlockState(pos).getBlock();
                    if (b instanceof ChestBlock) {
                        scannedChests.add(pos);
                        if (!ledger.outcomes().containsKey(pos) && auditedUnpredicted.add(pos)) {
                            System.out.println(logTag + "[核对] 扫到不在目标集里的箱子 " + pos
                                + "（可能是冰窖/高塔箱，或预测偏差；已记录但不加入目标）");
                        }
                    }
                }
            }
        }
        scanRadius++;
        if (scanRadius > scanRadiusMax.get()) scanRadius = 1;
    }

    /** 箱子正上方「自然掉落通道」的阻塞原因（含具体方块与类型），用于日志定位。 */
    private String chestChannelBlocked(BlockPos c) {
        WorldSpace space = new WorldSpace(mc, BODY_HEIGHT);
        for (int dy = 1; dy <= hoverHeightOf(c); dy++) {
            GridPathPlanner.Cell cell = new GridPathPlanner.Cell(c.getX(), c.getY() + dy, c.getZ());
            if (!space.passableForDrop(cell)) {
                String why = space.blockedReason(cell);
                return "正上方 y+" + dy + "：" + (why == null ? "未知" : why);
            }
        }
        return null;
    }

    // ================= 渲染 =================

    private static final Color C_CLIMB = new Color(255, 130, 0, 255);
    private static final Color C_FLY = new Color(255, 0, 0, 255);
    private static final Color C_DESCEND = new Color(255, 215, 0, 255);
    private static final Color C_TARGET = new Color(0, 255, 100, 255);
    private static final Color C_ROUTE = new Color(120, 180, 255, 170);
    private static final Color C_DONE = new Color(120, 120, 120, 120);
    private static final Color C_FAIL = new Color(255, 80, 80, 160);
    private static final Color C_CORRIDOR = new Color(0, 220, 220, 120);
    private static final Color C_EXEMPT = new Color(150, 150, 150, 120);
    /** ★2.6.110（用户 2026-10-22："将搜索的过程可视化，搜索的线设置为白色"）：A\* 探索过的格子 = 白色。 */
    private static final Color C_SEARCH = new Color(255, 255, 255, 210);
    /** ★2.6.110：每帧最多画多少个搜索采样点（500 万节点全画会卡死，按步长采样）。 */
    private static final int SEARCH_DRAW_MAX = 1200;

    /**
     * ★2.6.110：把 A\* **探索过的格子**画成白色框。
     * 规划器只保留最近 4096 个扩展格（环形缓冲），这里再按步长采样到 ≤{@link #SEARCH_DRAW_MAX} 个，
     * 用来直观看"它往哪铺、铺了多大、卡在哪一片"。
     */
    private void drawSearchTrail(Renderer3D gr) {
        GridPathPlanner pl = planner;
        if (pl == null) return;
        GridPathPlanner.Cell[] trail = pl.trail();
        int n = pl.trailSize();
        if (n <= 0) return;
        int step = Math.max(1, n / SEARCH_DRAW_MAX);
        for (int i = 0; i < n; i += step) {
            GridPathPlanner.Cell c = trail[i];
            if (c == null) continue;
            gr.blockLines(c.x(), c.y(), c.z(), C_SEARCH, 0);
        }
    }
    /** 「玩家 → 当前拐点」这条<b>就地直线</b>（未避障！）：用洋红，绝不和已规划的红色线混在一起。 */
    private static final Color C_INPLACE = new Color(255, 0, 255, 170);
    /** 预规划队列里的"后续航段"（还没开始飞、已经算好）：青绿，和当前这段红线区分开。 */
    private static final Color C_PRE = new Color(0, 255, 170, 160);

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return;
        // ★2.6.110：搜索过程（白色）独立于「显示路线」开关 —— 只开这一个也能看见搜索往哪铺。
        if (renderSearch.get()) drawSearchTrail(event.depthRenderer);
        if (!renderRoute.get()) return;
        Renderer3D r = event.renderer;
        Renderer3D gr = event.depthRenderer;
        double w = routeWidth.get();

        // 串联路线（访问顺序）：淡蓝粗带连接相邻目标
        for (int i = 0; i + 1 < route.size(); i++) {
            BlockPos a = route.get(i), b = route.get(i + 1);
            rH(gr, a.getX() + 0.5, a.getZ() + 0.5, b.getX() + 0.5, b.getZ() + 0.5,
                Math.max(a.getY(), b.getY()) + 1.5, w, C_ROUTE);
        }
        for (BlockPos c : route) {
            TargetLedger.Outcome o = ledger.outcomes().get(c);
            Color col = c.equals(chest) ? C_TARGET
                : o == null || o.state() == TargetLedger.State.PENDING ? C_ROUTE
                : o.state() == TargetLedger.State.FAILED ? C_FAIL : C_DONE;
            gr.blockLines(c.getX(), c.getY(), c.getZ(), col, 0);
        }

        // 当前这段 A* 路径（真实飞行线）
        if (waypoints != null && waypoints.size() > 1) {
            for (int i = 0; i + 1 < waypoints.size(); i++) {
                Vec3d a = waypoints.get(i), b = waypoints.get(i + 1);
                Color seg = Math.abs(b.y - a.y) < 1e-6 ? C_FLY : (b.y > a.y ? C_CLIMB : C_DESCEND);
                if (Math.abs(b.y - a.y) < 1e-6) rH(r, a.x, a.z, b.x, b.z, a.y, w, seg);
                else rV(r, a.x, a.z, Math.min(a.y, b.y), Math.max(a.y, b.y), w, seg);
            }
            // 下坠段：路径末端 → 箱顶
            Vec3d end = waypoints.get(waypoints.size() - 1);
            if (chest != null && end.y > chest.getY() + 1.5) {
                rV(r, chest.getX() + 0.5, chest.getZ() + 0.5, chest.getY() + 1.5, end.y, w, C_DESCEND);
            }
        }
        // ★2.6.148（用户 2026-10-25："没有把规划路径明确的像古城内横平竖直的那样表示出来，
        //   只有一条从玩家出发的紫色线"）：入城落地段把 A→C→D→B 这三段按城里那套画出来 ——
        //   A→C 橙（爬）、C→D 红（平飞）、D→B 金（竖直下降），终点格绿框。
        //   原来 waypoints 只有一个点，画不出线，只剩下面那条洋红"就地直线"。
        if (entryLanding && entryRoute != null) {
            double ax = entryRoute.cx() + 0.5, az = entryRoute.cz() + 0.5;
            double dxD = entryRoute.dx() + 0.5, dzD = entryRoute.dz() + 0.5;
            double yc = entryRoute.cy() + 0.5;
            rV(r, ax, az, Math.min(p.getY() + 0.1, yc), Math.max(p.getY() + 0.1, yc), w, C_CLIMB);  // A→C
            rH(r, ax, az, dxD, dzD, yc, w, C_FLY);                                                    // C→D
            double yb = (chest != null ? chest.getY() : entryRoute.dy()) + 0.5;
            rV(r, dxD, dzD, Math.min(yb, yc), Math.max(yb, yc), w, C_DESCEND);                         // D→B
            if (chest != null) gr.blockLines(chest.getX(), chest.getY(), chest.getZ(), C_TARGET, 0);
        }
        // 玩家 → 当前拐点：这条是【就地直线、没做过避障】，单独用洋红标出来，
        // 免得被误当成"规划出来的那条红线"（规划线只有红/橙/金三色，都已逐格验过净空）。
        // ★2.6.148：入城落地段不画这条 —— 它有自己的 A→C→D→B 折线，洋红线只会误导。
        if (!entryLanding && waypoints != null && !waypoints.isEmpty()) {
            Vec3d a = p.getPos().add(0.0, ALIGN_REF_HEIGHT, 0.0), b = waypoints.get(Math.min(wpIdx, waypoints.size() - 1));
            rH(r, a.x, a.z, b.x, b.z, a.y, w, C_INPLACE);
        }

        // ★2.0.238/239：预规划队列（当前一程之后、已经算好的后续航段）用青绿画出来 ——
        //   这样"是不是一直有后面几程备好"在画面上直接可见（用户就是靠看线判断的）。
        for (PreEntry e : preQueue) {
            if (e.waypoints == null) continue;      // 还在算的没线可画
            for (int i = 0; i + 1 < e.waypoints.size(); i++) {
                Vec3d a = e.waypoints.get(i), b = e.waypoints.get(i + 1);
                if (Math.abs(b.y - a.y) < 1e-6) rH(gr, a.x, a.z, b.x, b.z, a.y, w, C_PRE);
                else rV(gr, a.x, a.z, Math.min(a.y, b.y), Math.max(a.y, b.y), w, C_PRE);
            }
            if (e.chest != null) gr.blockLines(e.chest.getX(), e.chest.getY(), e.chest.getZ(), C_PRE, 0);
        }

        // 航段走廊：每个拐点的垂直截面净空框（青=走廊要求，灰=豁免区）
        if (renderCorridor.get()) drawCorridor(gr);
    }

    /**
     * 画走廊：在每个拐点按该段行进轴画出「垂直截面」净空框。
     * 青框 = 该截面上的格子必须离任何方块至少 侧向/上方/下方 这么多格；
     * 灰框 = 落在豁免区（目标箱正上方开箱、起飞列）里，无约束。
     */
    private void drawCorridor(Renderer3D gr) {
        if (waypoints == null || waypoints.size() < 2 || plannerCorridor == null) return;
        if (waypoints.size() > 64) return;   // 拐点太多就不画了，避免线框爆量
        FlightCorridor corridor = plannerCorridor;
        FlightCorridor.Waiver waiver = plannerWaiver;
        int n = waypoints.size();
        for (int i = 0; i < n; i++) {
            Vec3d w = waypoints.get(i);
            FlightCorridor.Axis axis = i + 1 < n ? segmentAxis(w, waypoints.get(i + 1))
                : segmentAxis(waypoints.get(i - 1), w);
            if (axis == null) continue;
            int cx = (int) Math.floor(w.x), cy = (int) Math.floor(w.y), cz = (int) Math.floor(w.z);
            boolean exempt = waiver.waived(cx, cy, cz);
            int lat = exempt ? 0 : corridor.lateral();
            int up = exempt ? 0 : corridor.up();
            int down = exempt ? 0 : corridor.down();
            double x1 = cx, x2 = cx + 1, y1 = cy - down, y2 = cy + up + 1, z1 = cz, z2 = cz + 1;
            switch (axis) {
                case X -> { z1 = cz - lat; z2 = cz + lat + 1; }
                case Z -> { x1 = cx - lat; x2 = cx + lat + 1; }
                case Y -> {
                    x1 = cx - lat; x2 = cx + lat + 1;
                    z1 = cz - lat; z2 = cz + lat + 1;
                    y1 = cy; y2 = cy + 1;
                }
            }
            gr.boxLines(x1, y1, z1, x2, y2, z2, exempt ? C_EXEMPT : C_CORRIDOR, 0);
        }
    }

    /** 两个拐点之间那段的行进轴（只可能是东西/南北/上下）。 */
    private static FlightCorridor.Axis segmentAxis(Vec3d a, Vec3d b) {
        double dx = Math.abs(b.x - a.x), dy = Math.abs(b.y - a.y), dz = Math.abs(b.z - a.z);
        if (dy > 1e-6 && dy >= dx && dy >= dz) return FlightCorridor.Axis.Y;
        if (dx > 1e-6 && dx >= dz) return FlightCorridor.Axis.X;
        if (dz > 1e-6) return FlightCorridor.Axis.Z;
        return null;
    }

    private void rH(Renderer3D r, double x1, double z1, double x2, double z2, double y, double w, Color c) {
        double dx = x2 - x1, dz = z2 - z1;
        double len = Math.hypot(dx, dz);
        if (len < 1e-4) return;
        double nx = dz / len * w / 2, nz = -dx / len * w / 2;
        r.quad(x1 + nx, y, z1 + nz, x2 + nx, y, z2 + nz, x2 - nx, y, z2 - nz, x1 - nx, y, z1 - nz, c);
    }

    private void rV(Renderer3D r, double x, double z, double y1, double y2, double w, Color c) {
        if (Math.abs(y2 - y1) < 1e-4) return;
        r.quadVertical(x - w / 2, y1, z, x + w / 2, y2, z, c);
        r.quadVertical(x, y1, z - w / 2, x, y2, z + w / 2, c);
    }

    @Override
    public String getInfoString() {
        String pfx = flying ? "飞行" : "预览";
        if (chest == null) return pfx + " " + phase.name();
        return String.format("%s %d/%d %s", pfx, routeIdx + 1, Math.max(1, route.size()), phase.name());
    }

    // ================= 垃圾丢弃 / 工具 =================

    private void doTrash() {
        if (mc.player == null) return;
        if (++trashTimer < 60) return;
        trashTimer = 0;
        if (trashCooldown > 0) { trashCooldown--; return; }
        ClientPlayerEntity p = mc.player;
        if (p.currentScreenHandler != p.playerScreenHandler) return;   // 开屏期间绝不点槽位
        int dropped = 0;
        for (int i = 0; i <= 35 && dropped < 12; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isEmpty() || keepItem(s)) continue;
            mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, SlotUtil.screenSlot(i), 1, SlotActionType.THROW, p);
            dropped++;
        }
        if (dropped > 0) trashCooldown = 1;
    }

    private boolean keepItem(ItemStack s) {
        if (AutoVaultRunner.isKeepItem(s)) return true;
        // ★2.6.43 修问题2：同样认「古城补给·保留物品白名单」（CitySupplyPack 的 CITY_KEEP）——
        //   用户在设置里勾了保留、却在城内被开箱测试当垃圾扔掉（1.21 实跑：白名单设置还被
        //   「y0 自动补给」开关藏起来，见 AncientCityFly.y0SupplyKeep 已改常显）。
        if (fuyi.modid.testfly.CitySupplyPack.isCityProtectedPublic(s)) return true;
        // ★2.6.78（用户 2026-10-14 原话："2 依旧丢弃紫水晶。"）：
        //   **这一处就是真凶** —— 城内会话期间跑的是**本类**的 `doTrash()`（每 3 秒一轮），
        //   而它的 `keepItem` **从来没认「拿取物品白名单」**。
        //   2.6.68 我只把 `lootWhitelisted` 加进了「古城飞行」那份 `keepItem`（那边只在城外/补给段跑），
        //   城内这段压根不经过它 —— 所以紫水晶碎片从箱子里取出来，几秒后被**这里**当垃圾丢掉，
        //   连着好几个会话一点没变。
        //   现在加上：「从箱子里拿的」与「不当垃圾丢」永远是同一张表
        //   （金苹果 / 附魔金苹果 / 附魔之瓶 / 紫水晶碎片 / 金胡萝卜 / 烤马铃薯）。
        if (lootWhitelisted(s)) return true;
        // ★2.0.243（用户要求）：食物一律不丢 —— 古城里长时间作业、被幽匿/监守者追，食物是保命的；
        //   判定走项目统一的 FoodDetector（1.21.5+ 用 DataComponentTypes.FOOD）。
        if (DV.of(fuyi.modid.FoodDetector.class).isFood(s)) return true;
        if (s.isIn(ItemTags.AXES)) return true;
        return s.isIn(ItemTags.HEAD_ARMOR) || s.isIn(ItemTags.CHEST_ARMOR)
            || s.isIn(ItemTags.LEG_ARMOR) || s.isIn(ItemTags.FOOT_ARMOR);
    }

    private void equipAxe() {
        if (mc.player.getInventory().getStack(mc.player.getInventory().getSelectedSlot()).isIn(ItemTags.AXES)) return;
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getStack(i).isIn(ItemTags.AXES)) {
                mc.player.getInventory().setSelectedSlot(i);
                FlyInventory.sendPacket(new net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket(i));
                return;
            }
        }
        for (int i = 9; i < 45; i++) {
            if (mc.player.getInventory().getStack(i).isIn(ItemTags.AXES)) {
                FlyInventory.inventorySwap(i, mc.player.getInventory().getSelectedSlot());
                return;
            }
        }
        System.out.println(logTag + " 警告：背包无斧子，将空手破箱（极慢）");
    }

    private void lookAtBlock(BlockPos pos, ClientPlayerEntity p) {
        lookAtPoint(Vec3d.ofCenter(pos), p);
    }

    private void lookAtPoint(Vec3d target, ClientPlayerEntity p) {
        Vec3d eye = p.getEyePos();
        double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        float pitch = MathHelper.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
        p.setYaw(yaw);
        p.setPitch(pitch);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), yaw, pitch, p.isOnGround());
    }

    private void releaseKeys() {
        mc.options.forwardKey.setPressed(false);
        mc.options.backKey.setPressed(false);
        mc.options.leftKey.setPressed(false);
        mc.options.rightKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
        mc.options.sneakKey.setPressed(false);
        mc.options.attackKey.setPressed(false);
    }

    private void unequipElytra() {
        ClientPlayerEntity p = mc.player;
        if (p == null) return;
        if (mc.getNetworkHandler() == null) {
            p.stopGliding();
            return;
        }
        // ★2026-09-24：换装前必须确保"当前屏幕就是玩家物品栏" —— 否则 clickSlot 用的是
        //   playerScreenHandler 的 syncId、而服务端此时在另一个容器（箱子）里，包会被丢弃、
        //   鞘翅换不下来（表现出来就是"明明调了脱鞘翅，人还在滑翔/斜着飘"）。
        closeScreenNow();
        // ★2026-10-09（用户裁定"123"）：**无条件先 QUICK_MOVE 屏幕槽 6，把胸槽里那件 shift 进背包**。
        //
        //   为什么删掉原来那个"先在背包里找胸甲 → swapChestFrom(i) 把胸甲 shift 进胸槽"的分支：
        //   1.21.8 实证 `PlayerScreenHandler.quickMove` 的装备分支是 `if (!armorSlot.hasStack())`
        //   ⇒ 胸槽**已被鞘翅占据**时那一发必被服务端跳过，什么都不会发生 ⇒ 鞘翅原地不动。
        //   而对 armor 槽(5..8) 自己发 QUICK_MOVE 走的是 `insertItem(stack, 9, 45, true)`
        //   ⇒ 真的把鞘翅挪进背包。两条路方向相反，旧代码走的是必败的那条。
        //
        //   实证（latest.log 2026-10-09 15:26:18）：`t=100 isGliding=false 胸甲=minecraft:elytra`、
        //   `[胸槽]换甲 0 条`、`[脱鞘翅] 0 条` —— 客户端 stopGliding 了、鞘翅还穿在身上，服务端
        //   继续按鞘翅物理喂速度（vy 被钉死在 -0.128、水平速度 0→0.402、7.3 格飘了 110 tick、
        //   落点偏 12.78 格 → 交给男中音走正 → 收取 0 箱）。
        //
        //   下面原来那段 `for (i = 0..35) if (是胸甲) swapChestFrom(i, ...)` 已按此删除；
        //   `swapChestFrom` 方法本体保留（不再被本方法调用）。
        //   `beginDrop` 要的只是"脱下鞘翅" —— 没穿鞘翅就绝不可能再滑翔，纯自由落体；胸甲下次起飞再穿。
        if (p.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).getItem() == Items.ELYTRA) {
            if (p.playerScreenHandler.getCursorStack().isEmpty()) {
                mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, 6, 0, SlotActionType.QUICK_MOVE, p);
                System.out.println(logTag + " 脱鞘翅：QUICK_MOVE 屏幕槽 6（把胸槽那件 shift 进背包）");
            } else {
                System.out.println(logTag + " 脱鞘翅：光标上有残留物品 → 本轮不发（先把光标清空）");
            }
        }
        p.stopGliding();
    }

    /**
     * ★2026-10-08（用户原话：「不是手持鞘翅右键一点就换甲了吗？后台使用不也是同理？」，授权"1-5"）：
     * 换甲一律走**单包** —— 背包内 `QUICK_MOVE`（= 背包里 shift 一下），由
     * {@link fuyi.modid.ElytraFlight#quickMoveToPreferredSlot} 发；
     * `PlayerScreenHandler.quickMove` 会把装备送进它自己的首选槽（`getPreferredEquipmentSlot` = CHEST）。
     *
     * <p>旧写法是"拿起→放进胸槽→旧件归位"的**三连 PICKUP**：经过光标，且本方法是**一次性调用**
     * （onDeactivate / 收尾路径各调一次，之后没有 tick 驱动）⇒ 只发完第①步没人接，
     * 鞘翅被永久钉在光标上（2.6.23 项3/4 记录的用户现象）。
     */
    private void swapChestFrom(int invSlot, ClientPlayerEntity p) {
        if (mc.getNetworkHandler() == null) return;
        if (!p.playerScreenHandler.getCursorStack().isEmpty()) {
            System.out.println(logTag + " 脱鞘翅换甲：光标上有残留物品 → 本轮不发（先把光标清空）");
            return;
        }
        try {
            fuyi.modid.ElytraFlight.quickMoveToPreferredSlot(mc, invSlot);
        } catch (NullPointerException npe) {
            System.out.println(logTag + " 换槽发包被取消（已断线）：" + npe.getMessage());
        }
    }
}
