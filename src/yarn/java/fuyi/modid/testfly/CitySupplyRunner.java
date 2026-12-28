package fuyi.modid.testfly;

import fuyi.modid.AutoVaultLogFile;
import fuyi.modid.AutoVaultRunner;
import fuyi.modid.BaritoneBridge;
import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import fuyi.modid.supply.ContainerAccess;
import fuyi.modid.supply.SlotUtil;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.World;

import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ★2.3.36「古城飞行 · y0 自动补给」的**编排层**（自成一体的新组件，自动宝库那套一个字没改）。
 *
 * <p><b>用户原话</b>（逐字依据，不做扩展）："在古城飞行中，增加相同的自动补给，但是它的开启时机在 y0。
 * 其他的部分和自动宝库的流程一样，照搬即可。但是流程有些不一样，挖掘出 3×3×2 的空间，然后一样在中间
 * 放置末影箱。先是将附魔金苹果装入战利品盒，由于战利品只要金苹果，空盒和金苹果盒都可以装入。装入后
 * 放回去，然后是依次补给图腾到 gui 上的图腾数，烟花依旧补给到三组，然后修补装备，不补给食物。"
 *
 * <p><b>本类做什么</b>：
 * <ol>
 *   <li><b>触发</b>：由「古城飞行」在 {@code Phase.EXIT_DIG}（出城上挖那条路）里，当玩家脚底
 *       {@code y >= }{@link #TRIGGER_Y}（=0）时调用 {@link #tryStart}；不能补给时**只打日志、返回 false**，
 *       上挖照常继续（绝不静默、绝不卡死）。</li>
 *   <li><b>从竖井侧壁掏一间房</b>（{@link Phase#DIG_SPACE}）：★2.3.41 ①（用户原话："那就从侧壁里掏一间房"）
 *       以触发那一刻的竖井格为基准，沿 4 个水平方向偏移 2~4 格取候选，把「水平 3×3、高 2 格」的空间挖空
 *       （房间完全落在实心岩里 → 底面 3×3 才可能 9/9 完整；偏移 3/4 格时再挖一条 1×2 连接走廊）。
 *       挖掘方式：{@link #ensureDigTool} 按方块选工具 + 视线包 + ★2.3.60 起改为**显式**
 *       {@code interactionManager.updateBlockBreakingProgress}（与男中音/本项目清障同一套；
 *       2.3.58 现场实证"长按左键"这条路整段 41 秒 0 条服务端动作回执，故废弃），**没有新造挖掘系统**。
 *       <br>★2.3.40 ①（用户：底面九个必须完整，不然盒子放到下面去了取不出来）：挖前验证 + 挖完复核
 *       {@link #checkFloorNine}，不合格换下一个侧壁候选/放弃并打日志。★2.3.40 ②：按目标方块选工具（锹/斧/镐）。
 *       <br>★2.3.41 ① 还加了「够不着就先挪进已挖开的空间」（{@link #DIG_REACH}），否则偏移 3~4 格时
 *       远的格子会白等超时被丢掉、房间挖不全。</li>
 *   <li><b>正中间放末影箱</b>（{@link Phase#PLACE_EC}）：★2.3.41 ① 房间是侧壁掏的 → 先把人从竖井
 *       走**进房间里的一格**（复用既有的 RELOCATE 相位 + 男中音寻路），再照搬自动宝库
 *       {@code doSupplyPlaceEc} —— {@code ContainerAccess.begin(..., placeOnly=true, fixedSupport=房间正中地板)}，
 *       只放置、不打开、不回收。</li>
 *   <li><b>装盒 / 取物 / 修补 / 收尾</b>：全部交给 {@link CitySupplyPack}（{@code SupplyPack} 的独立副本，
 *       差异只有「战利品只要金苹果」「不补食物」「图腾在烟花之前」三处）。</li>
 *   <li><b>物品栏快照 → 逐槽复原</b>：照搬自动宝库那套（{@code takeSupplyInvSnapshot} /
 *       {@code restoreSupplyInvAfterSupply}），补给开始前拍快照、收尾（成功或失败退出）一律按快照复原。</li>
 * </ol>
 *
 * <p><b>失败/超时策略（用户要求）</b>：找不到空间、挖不出来、没有末影箱、没有精准采集镐、整轮超时……
 * 一律「打日志说明原因 → 收尾复原 → 把控制权交回出城上挖」，绝不停在那不动。
 */
public final class CitySupplyRunner {

    /** 触发高度：玩家脚底 y 越过（低于）这个值时才触发 y0 补给（原来是写死的 0，即「y0」）。
     *  ★2026-10-27（用户："将古城飞行的补给高度从固定y0改为可调"）：去掉 final，由「古城飞行」
     *    设置项「y0 补给·触发高度」经 {@link #setTriggerY(int)} 动态写入，改动即时生效。 */
    public static int TRIGGER_Y = 0;

    /** ★2026-10-27（用户）：把「y0 补给·触发高度」设置项的值同步进来（设置项 onChanged 调用）。 */
    public static void setTriggerY(int y) { TRIGGER_Y = y; }

    // ---- 自挖空间尺寸（用户要求：挖掘出 3×3×2 的空间）----
    private static final int SPACE_RADIUS = 1;   // 水平半径 1 → 3×3
    private static final int SPACE_HEIGHT = 2;   // 高 2 格

    // ====================================================================
    // ★2.3.40 ①（用户原话："你的3×3×2的空间，判定不严，它的底面九个必须是完整的，不能有空缺，
    //   不然盒子就放到下面去了，取不出来。"）
    //   ——「底面 9 格完整性」判据的常量（判据本身写在 checkFloorNine 里，并逐格打进日志）
    // ====================================================================
    /** 顶面高度容差（格）：9 格碰撞箱顶面必须都到「格顶(1.0)」且互相同高，差超过它即判不合格。 */
    private static final double FLOOR_TOP_EPS = 1.0E-4;
    /** 底面复核失败后最多「换点」重挖次数（用户允许"换点或放弃"；用完即放弃并继续上挖，绝不卡死）。 */
    private static final int FLOOR_RELOCATE_MAX = 1;

    // ====================================================================
    // ★2.3.41 ①（用户原话："那就从侧壁里掏一间房"）
    //   —— 候选不再取"触发格水平 ±1"（2.3.40 的 ORIGIN_SEARCH_RADIUS=1）：玩家在自己挖的
    //   1 格竖井里，脚下那格就是空气 → 9 个候选的底面 3×3 全都包含那根空竖井列 → 必然全部不合格
    //   （2.3.40 实测日志：`① 底面 9 格完整性：候选 9 个基准点全都不合格 → 本次不补给，继续上挖`）。
    //   现在改成：从竖井**侧壁往实心岩里掏一间房** —— 沿 4 个水平方向偏移 2~4 格取候选，
    //   这样房间的底面 3×3 完全落在天然岩石里（不含竖井那一列），才可能 9/9 完整。
    // ====================================================================
    /**
     * 我定的：侧壁候选的**偏移距离集合**（格），按此顺序试；d=2 时房间近边紧贴竖井列
     * （挖通即走得到、最能保证连通），d=3/4 要再挖一条 1×2 的连接走廊（走廊也逐格校验"可挖 + 脚下实心"）。
     * 用户给的范围是「2~4 格，具体由你定并写进日志」，这里取全集 d=2,3,4 并逐候选打日志。
     */
    private static final int[] SIDE_OFFSETS = { 2, 3, 4 };
    /** 我定的：侧壁方向的固定尝试顺序（4 个水平方向；顺序固定 → 日志可复现）。 */
    private static final Direction[] SIDE_DIRS = {
        Direction.EAST, Direction.WEST, Direction.SOUTH, Direction.NORTH
    };
    /**
     * 我定的：从竖井里能够到的挖掘距离（格，从眼睛算到方块中心）。原版客户端在 4.5 格内才能破坏方块，
     * 这里取 4.0 留余量；够不着的待挖格会"白等 60 tick 然后被丢掉"，所以超过它就先把人挪进已经挖开的空间。
     */
    private static final double DIG_REACH = 4.0;
    /** 我定的：挪进已挖开空间的硬超时（6 秒）——超时就不再挪，落回原挖掘逻辑（绝不卡死）。 */
    private static final int DIG_WALK_TIMEOUT = 120;

    // ====================================================================
    // ★2.3.40 ②（用户原话："你不要死板的用镐子，你的泥土也是用镐子挖的，明明身上有铲子。"）
    //   ——挖掘按「目标方块」选工具的判定（工具本身复用工程既有的 SlotUtil，不另造换槽系统）
    // ====================================================================
    /** 工具种类：土/沙→锹、木→斧、石/矿→镐；FALLBACK = 没有合适工具时退回空手/镐。 */
    private enum DigTool { PICKAXE, SHOVEL, AXE, FALLBACK }

    // ---- 超时兜底（我定的数值，理由：挖掘/开箱都是网络事务，必须给硬上限，超时就交回上挖）----
    private static final int DIG_MAX_TICKS = 20 * 120;        // 挖 3×3×2 整段硬超时 2 分钟
    private static final int DIG_BLOCK_TIMEOUT = 60;          // 单块挖不动（3 秒）→ 换目标/判失败
    /** ★2.3.60 B：DIG_SPACE 段的现场诊断行间隔（1 秒一行，回答"为什么包发不出去/目标为什么跳"）。 */
    private static final int DIG_DIAG_TICKS = 20;
    private static final int RELOCATE_TIMEOUT = 240;          // 前往就位超时（照搬 AutoVault 的 240 tick）
    private static final int STASH_MAX_TICKS = 20 * 90;       // 收尾（还盒 + 挖回末影箱）硬超时 90 秒
    private static final int RESTORE_MAX_TICKS = 200;         // 物品栏复原硬超时 10 秒
    private static final int SUPPLY_TOTAL_TICKS = 20 * 60 * 10; // 整轮补给硬超时 10 分钟
    private static final int SCREEN_NO_PROGRESS_TICKS = 100;  // 容器界面 5s 无任何物品变动 → 强关（照搬自动宝库）

    /** 本组件的状态：IDLE=还没跑过（可触发）/ RUNNING=正在跑 / FINISHED=本轮已结束（成功或放弃）。 */
    public enum State { IDLE, RUNNING, FINISHED }

    private enum Phase {
        DIG_SPACE, DIG_TRASH, TRASH_WALK, TRASH_DROP, TRASH_BACK, RELOCATE, PLACE_EC, PACK, DROP, AWAY, DISCARD, RETURN, OFFHAND, STASH, RESTORE, DONE
    }

    /** 引擎层：SupplyPack 的独立副本（战利品只要金苹果 / 不补食物 / 图腾在烟花之前）。 */
    private final CitySupplyPack pack = new CitySupplyPack();

    private State state = State.IDLE;
    private Phase phase = Phase.DIG_SPACE;
    private int phaseTimer = 0;      // 当前相位计时
    private int totalTimer = 0;      // 整轮补给计时（硬超时用）
    /** 收尾时打印的原因 */
    private String lastReason = "";

    /** ★2.6.177：本轮补给失败的具体原因（宿主据此区分「真没物资」与「地形被炸/流程中断」）。 */
    public String lastReason() {
        return lastReason == null ? "" : lastReason;
    }

    /**
     * ★2.6.21（用户 2026-10-03 原话："**补给失败，关闭功能。就这么简单。**"）：
     * 本轮补给是否成功（`finish(ok)` 记下）；宿主（「古城飞行」）读完它决定：失败就**关闭模块**，
     * 绝不再往下挖（缺镐/鞘翅/烟花/胸甲时继续下挖就是送死）。
     */
    private boolean lastRoundOk = true;
    /** ★2.6.21：本轮补给是不是失败了（宿主用）。 */
    public boolean lastRoundFailed() {
        return !lastRoundOk;
    }

    /**
     * ★2.6.249（用户 2026-11-04："补给时没有补足烟花还继续行动了"）：
     * **本轮补给虽然"跑完了"，但有物资没补到目标**（烟花爆竹/图腾/钥匙等）—— 供宿主决定是否关功能。
     * 依据：实跑 19:37 那一轮，烟花目标 4 组(256)、身上只有 149，而引擎把"fetch 结束但没自报失败"
     * 当成正常收工，宿主因此照常继续飞。现在这种"缺项"与"真没物资"同等级处理。
     */
    public boolean isIncomplete() {
        return pack != null && pack.isIncomplete();
    }

    /** ★2.6.256：末影箱里**确实缺少**该物资（真缺货）→ 宿主才关功能。 */
    public boolean isStockShort() {
        return pack != null && pack.isStockShort();
    }

    /** ★2.6.256：本轮出现过取物**操作失败**（放置/开盒/搬运）→ **不是缺货，不许关功能**。 */
    public boolean isOpFailure() {
        return pack != null && pack.isOpFailure();
    }

    /** 本次补给无法补足的物资明细，供 HUD 和中断提示使用。 */
    public String missingSummary() {
        return pack == null ? "" : pack.missingSummary();
    }

    /** 只有关键物资缺货才允许触发整轮中断。 */
    public String criticalMissingSummary() {
        return pack == null ? "" : pack.criticalMissingSummary();
    }

    /**
     * ★2.6.89（用户 2026-10-20 原话："下挖当然要先走回竖井，不然我反馈给你做什么？"）：
     * 补给触发那一刻定下的**竖井列**（= 日志里的「竖井格」{@link #baseOrigin}）。
     *
     * <p>用途：补给房间是开在竖井**侧壁**里的（房间近边紧贴竖井列、挖通即连通），补给结束时人在房间里、
     * 不在竖井列上 —— 宿主（「古城飞行」）用这一列把人先走回竖井，再恢复下挖。
     * 没开始过补给 / 已换城复位时返回 null。
     */
    public BlockPos shaftColumn() {
        return baseOrigin != null ? baseOrigin : digOrigin;
    }

    private boolean aborting = false; // true = 走的是「中止支线」（收尾完直接复原，不再补副手图腾）

    // ---- 自挖空间 ----
    private BlockPos digOrigin = null;                 // 触发那一刻的玩家脚底格（空间基准）
    private BlockPos baseOrigin = null;                // ★①触发那一刻的原始脚底格（换点候选取它的 ±1 环）
    private final List<BlockPos> digTargets = new ArrayList<>();  // 待挖空的格（房间 18 格 + 连接走廊）
    private final Set<BlockPos> digGivenUp = new HashSet<>();     // 挖不动而放弃的格（诊断用）
    private final List<BlockPos> originTried = new ArrayList<>(); // ★① 已经试过底面校验的候选基准点
    private boolean needOriginValidate = true;         // ★① 下一 tick 要先做「挖前底面 9 格验证」
    // ★2.3.102（用户 2026-09-30："我给了这么一大段范围，0到-51之间，整整51格，你找不出三格可以补给点地方吗？
    //   还是根本就没有找？"）：原实现只在**触发那一层**（y=0 附近）试 4 方向 × 3 偏移 = 12 个候选，
    //   那一层若整层都不合适就直接放弃 —— 等于"根本没找"。现在改为**沿竖井逐层探测**：
    //   `probeAt()` 每层静默校验一遍（不挖、不打日志），`probeTriedY` 记录已探过的层。
    private boolean probeQuiet = false;                          // 探测时静默（不打逐格日志）
    private final Set<Integer> probeTriedY = new HashSet<>();    // 已经探测过的 y 层
    private int digRelocations = 0;                    // ★① 挖完复核失败后已经「换点重挖」的次数
    private BlockPos digCur = null;
    private int digCurTicks = 0;
    private String lastDigToolLog = "";                // ★② 工具选择日志去重（同一句话不重复刷屏）
    /** ★2.3.60 B：本秒内调用 updateBlockBreakingProgress 的次数 / 最近一次的返回值（诊断用）。 */
    private int digBreakCalls = 0;
    private boolean digBreakLastOk = false;
    private boolean digBreakEverCalled = false;
    /** ★2.3.41 ①：当前候选房间的侧壁方向与偏移距离（日志用；也用于"房间在哪个方向"的说明）。 */
    private Direction digDir = null;
    private int digOffset = 0;
    /** ★2.3.41 ①：连接走廊的列（竖井 → 房间那段，d≥3 才有；每列 2 格高，脚下实心）。 */
    private final List<BlockPos> digConnectorBases = new ArrayList<>();
    /** ★2.3.41 ①：挖到够不着的格子时，"先挪进已挖开空间"的临时目标（避免白等超时把格子丢掉）。 */
    private BlockPos digWalkGoal = null;
    private int digWalkTicks = 0;
    /** ★2.3.41 ①：本次候选已经放弃"挪进去再挖"（挪动超时一次就不再反复试，落回原挖掘逻辑）。 */
    private boolean digWalkGivenUp = false;

    // ---- 补给区域 ----
    private BlockPos ecSupport = null;    // 末影箱的**支撑块**（末影箱落在 ecSupport.up()）
    private BlockPos relocate = null;     // 让开时的站位格
    // ★2.3.129：`away`/`awayStage`/`awayForceFallback`/`clearPos`/`clearTries`/`CLEAR_MAX` 六个字段
    //   随「找远离点 + 清障挖一圈」一起删除（用户原话："直接丢"、"还老喜欢挖一圈额外的"）。
    private BlockPos standSpot = null;    // 玩家站位（末影箱正中的邻格）

    // ---- ★2.6.67 垃圾通道（用户 2026-10-13 原话）----
    //   "在挖掘侧壁房间之后，房间的一侧是竖井，在房间与竖井相对的那一面墙壁上，挖掘一个长度为三格的，
    //    宽一个，高两格的通道，将垃圾丢在通道尽头。丢完垃圾走出来完成补给。"
    //
    //   为什么要它（2.6.66 实跑 21:43:29–21:43:37 / 21:46:49–21:46:58 取证）：
    //   ① 补给前快照 41 槽里 39~41 个非空 → 背包本来就是满的；
    //   ② 「未发现关键补给物资…跳过装盒打包，战利品留在背包」→ 战利品全堆在背包里，
    //      丢完废弃物**照样取不出**潜影盒：「背包无空位，无法取出「totem_of_undying」」连打 6 次；
    //   ③ 潜影盒只能丢在房间里：「⚠ 第 1 格现在不是镐（现在=shulker_box）」→ 镐被顶走 →
    //      末影箱也收不回（"背包中没有任何镐"）。
    //   垃圾有地方丢 = 房间不再被垃圾塞满、潜影盒不再被顶走。
    /** ★2.6.67：垃圾通道要挖的格（3 列 × 2 高 = 6 格；从房间远墙往外排）。 */
    private final List<BlockPos> trashTunnelTargets = new ArrayList<>();
    /** ★2.6.67：通道尽头（垃圾丢这里）；null = 通道没挖成/没地方踩，改成原地丢。 */
    private BlockPos trashTunnelEnd = null;
    /** ★2.6.67：挖不动而放弃的通道格（跳过，不牵连补给）。 */
    private final Set<BlockPos> trashTunnelGivenUp = new HashSet<>();
    /** ★2.6.67：通道当前正在挖的格 / 已盯多少 tick。 */
    private BlockPos trashTunnelCur = null;
    private int trashTunnelCurTicks = 0;
    /** ★2.6.67：够不着时"先走进已挖开的通道再继续挖"的临时目标。 */
    private BlockPos trashTunnelWalkGoal = null;
    private int trashTunnelWalkTicks = 0;
    /** ★2.6.67：单格挖不动 3 秒就跳过这一格。 */
    private static final int TRASH_BLOCK_TIMEOUT = 60;
    /** ★2.6.67：整条通道的硬超时（1 分钟）。 */
    private static final int TRASH_DIG_MAX_TICKS = 20 * 60;
    /** ★2.6.67：走进通道等它挖开的超时（6 秒）。 */
    private static final int TRASH_WALK_TIMEOUT = 120;

    private ContainerAccess placeEc = null;
    private ContainerAccess ecRecover = null;     // 我们自己放的末影箱，收尾时挖回
    private BlockPos ecPlacedByUs = null;
    private boolean ecRecoveryGivenUp = false;

    // ---- 容器界面守卫（照搬自动宝库那套：界面开着且毫无变化才强关）----
    private int screenOpenTicks = 0;
    private int screenProgressHash = 0;

    // ---- 物品栏快照 / 复原（照搬自动宝库 2026-09-23 那套）----
    private static final int INV_SLOT_COUNT = 41;   // 36 主背包 + 4 盔甲 + 1 副手
    /** ★2.3.129：胸甲槽在背包里的下标（36 脚 / 37 腿 / **38 胸** / 39 头 / 40 副手）—— 复原时跳过它。 */
    private static final int CHEST_INV_SLOT = 38;
    /** ★2.3.129：本次复原跳过了胸甲槽几次（只用于日志说明）。 */
    private int chestSlotKept = 0;
    private final ItemStack[] invSnapshot = new ItemStack[INV_SLOT_COUNT];
    private boolean invSnapshotTaken = false;
    private int snapshotSelected = -1;
    private final Set<Item> baselineItems = new HashSet<>();

    private static Writer logFile = null;

    // ====================================================================
    // 对外接口（由「古城飞行」的 EXIT_DIG 调用）
    // ====================================================================

    /** 本轮（这座城）是否还没跑过补给 —— 宿主用它决定「要不要尝试触发」。 */
    public boolean canTrigger() {
        return state == State.IDLE;
    }

    /**
     * 前置自检没过：打一行日志说明原因，并把本轮标记为「不再尝试」。
     * （**必须**这么做：宿主每 tick 都会问一次，不置位就会每 tick 刷一行日志。）
     */
    private void refuse(String reason) {
        chat("§e[古城飞行][y0补给] 不能补给：" + reason);
        state = State.FINISHED;
        phase = Phase.DONE;
    }

    public boolean isRunning() {
        return state == State.RUNNING;
    }

    /** ★2.6.98：HUD 用（只读）—— 补给当前环节的中文名。不改任何判定。 */
    public String hudPhaseLabel() {
        return switch (phase) {
            case DIG_SPACE, RELOCATE -> "挖补给房间";
            case DIG_TRASH, TRASH_WALK, TRASH_DROP, TRASH_BACK -> "丢垃圾";
            case PLACE_EC -> "放末影箱";
            case PACK, DROP, AWAY, DISCARD, RETURN, OFFHAND, STASH, RESTORE -> pack.hudStepLabel();
            case DONE -> "补给完成";
        };
    }

    /** 宿主在「新的一座城 / 开模块」时调用：允许下一轮触发。 */
    public void reset() {
        state = State.IDLE;
        phase = Phase.DIG_SPACE;
        phaseTimer = 0;
        totalTimer = 0;
        lastReason = "";
        aborting = false;
        lastRoundOk = true;              // ★2.6.21：新一轮/新城重新算成败
        probeQuiet = false;              // ★2.3.102：探测安静模式复位
        probeTriedY.clear();             // ★2.3.102：探测过的层（每城重新开始）
        offhandSwapSent = false;
        slot0NotPickaxeWarned = false;
        lastWorkSlotLogged = -1;
        invSnapshotTaken = false;
        snapshotSelected = -1;
        baselineItems.clear();
        digOrigin = null;
        baseOrigin = null;
        digTargets.clear();
        digGivenUp.clear();
        originTried.clear();
        needOriginValidate = true;
        digRelocations = 0;
        digCur = null;
        digCurTicks = 0;
        lastDigToolLog = "";
        digBreakCalls = 0;
        digBreakLastOk = false;
        digBreakEverCalled = false;
        digDir = null;
        digOffset = 0;
        digConnectorBases.clear();
        digWalkGoal = null;
        digWalkTicks = 0;
        digWalkGivenUp = false;
        ecSupport = null;
        relocate = null;
        standSpot = null;
        placeEc = null;
        ecRecover = null;
        ecPlacedByUs = null;
        ecRecoveryGivenUp = false;
        screenOpenTicks = 0;
        screenProgressHash = 0;
        pack.reset();
    }

    /**
     * 尝试开始补给。返回 true = 已接管（宿主本 tick 必须 return，把后续 tick 交给 {@link #tick}）。
     *
     * <p>不能补给时**只打日志、返回 false**：调用方继续原本的上挖（用户要求：不许静默、不许卡死）。
     */
    public boolean tryStart(MinecraftClient client, String why) {
        if (state != State.IDLE) {
            return false;
        }
        ClientPlayerEntity p = client.player;
        if (p == null || client.world == null) {
            refuse(why + " 但玩家/世界未就绪 → 本次不补给，继续上挖");
            return false;
        }
        // ① 末影箱：没有它整个流程无从谈起（照搬自动宝库的必备件之一）。
        if (p.getInventory().count(Items.ENDER_CHEST) <= 0) {
            refuse(why + " 但背包里没有末影箱 → 本次不补给，继续上挖（请把末影箱放进背包）");
            return false;
        }
        // ② 精准采集镐：末影箱只有精准采集破坏才掉本体，ContainerAccess 自己也会拒放；
        //    这里提前说清楚原因（否则日志只会看到「末影箱放置失败」）。
        if (!ContainerAccess.hasSilkTouchPickaxe(client, p)) {
            refuse(why + " 但背包里没有精准采集镐（放下就收不回末影箱）→ 本次不补给，继续上挖");
            return false;
        }
        // ③ 潜影盒：用户把「没有潜影盒」也列为不能补给的理由之一。随身盒数这里能查；末影箱里的盒
        //    必须开箱才知道，故这里只做提示（真没有时引擎层会明确打「末影箱内既无指定战利品盒、也无空潜影盒」）。
        int shulkers = countShulkers(p);
        // ④ 起步：撤男中音 + 松键 + 拍快照 + ★2.3.42 把镐锁进第 1 格（镐位；快照之后做，收尾照旧按快照复原）。
        BaritoneBridge.cancel(BaritoneBridge.getPrimary());
        releaseMoveKeys(client);
        takeInvSnapshot(client);
        lockPickaxeToSlot0(client, p);
        pack.setBaseline(baselineItems);
        pack.reset();
        state = State.RUNNING;
        phase = Phase.DIG_SPACE;
        phaseTimer = 0;
        totalTimer = 0;
        lastReason = "";
        digOrigin = p.getBlockPos();
        baseOrigin = digOrigin.toImmutable();
        digTargets.clear();
        digGivenUp.clear();
        originTried.clear();
        needOriginValidate = true;
        digRelocations = 0;
        digCur = null;
        digCurTicks = 0;
        lastDigToolLog = "";
        digBreakCalls = 0;
        digBreakLastOk = false;
        digBreakEverCalled = false;
        digDir = null;
        digOffset = 0;
        digConnectorBases.clear();
        digWalkGoal = null;
        digWalkTicks = 0;
        digWalkGivenUp = false;
        // 空盒和金苹果盒都可以拿来用 —— 这里报一下随身盒数，便于事后对照。
        chat("§a[古城飞行][y0补给] 开始：" + why + " → 从竖井侧壁掏一间 3×3×2 房间（偏移 2~4 格）、正中放末影箱 → 「拿取战利品」白名单里的东西分类装盒"
                + "（末影箱里已有的专用盒装对应物品，没有专用盒的进战利品盒）→ 图腾补到 " + AutoVaultRunner.TOTEM_TARGET
                + " → 烟花补到 " + CitySupplyPack.CITY_FIREWORK_STACKS + " 组"
                + " → 修补装备（按古城流程：不补食物）。随身潜影盒 " + shulkers + " 个。");
        log("[古城飞行][y0补给] 开始：竖井格=" + fmt(digOrigin) + "（脚底 y=" + p.getBlockY()
                + "）；房间将从这一格的四条侧壁里挑（偏移 " + SIDE_OFFSETS[0] + "~"
                + SIDE_OFFSETS[SIDE_OFFSETS.length - 1] + " 格）；随身潜影盒 "
                + shulkers + " 个；末影箱=" + p.getInventory().count(Items.ENDER_CHEST)
                + "；精准采集镐=有；图腾目标=" + AutoVaultRunner.TOTEM_TARGET
                + "；烟花目标=" + CitySupplyPack.CITY_FIREWORK_STACKS + " 组");
        return true;
    }

    /** 每 tick 推进（宿主在 EXIT_DIG 里调用；返回时 state 可能已变成 FINISHED → 宿主继续上挖）。 */
    public void tick(MinecraftClient client) {
        if (state != State.RUNNING) {
            return;
        }
        ClientPlayerEntity p = client.player;
        if (p == null || client.world == null) {
            finish(client, false, "玩家/世界丢失");
            return;
        }
        totalTimer++;
        if (totalTimer > SUPPLY_TOTAL_TICKS) {
            chat("§c[古城飞行][y0补给] 整轮补给超时（" + (SUPPLY_TOTAL_TICKS / 20) + " 秒）→ 中止并复原，继续上挖到地表。");
            abort(client, "整轮补给超时");
            return;
        }
        // ★2.3.42 诊断（只打日志）：第 1 格是不是还是镐。不是 → 打一次现场证据（用户要的就是这条链的实证）。
        checkSlot0Invariant(client);
        // ★2.6.89 探针（用户 2026-10-20："加副手探针"）：每 tick 盯一眼副手，**一变就记**（相位 + 已跑秒数）——
        //   给「副手的不死图腾变成了镐子」取证：到底是哪个相位、哪一步把它换成了什么，一行看清。只在变化时打。
        watchOffhand(p);
        switch (phase) {
            case DIG_SPACE -> doDigSpace(client);
            case DIG_TRASH -> doDigTrashTunnel(client);
            case TRASH_WALK -> doTrashWalk(client);
            case TRASH_DROP -> doTrashDrop(client);
            case TRASH_BACK -> doTrashBack(client);
            case RELOCATE -> doRelocate(client);
            case PLACE_EC -> doPlaceEc(client);
            case PACK -> doPack(client);
            case DROP -> {
                phase = Phase.AWAY;
                phaseTimer = 0;
            }
            case AWAY -> doAway(client);
            case DISCARD -> doDiscard(client);
            case RETURN -> doReturn(client);
            case OFFHAND -> doOffhand(client);
            case STASH -> doStash(client);
            case RESTORE -> doRestore(client);
            case DONE -> finish(client, !aborting, lastReason);
        }
    }

    /** 宿主关模块时调用：中止补给、尽力复原（末影箱能不能收回只能尽力）。 */
    public void cancel(MinecraftClient client) {
        if (state != State.RUNNING) {
            return;
        }
        chat("§c[古城飞行][y0补给] 模块被关闭 → 中止补给，先复原物品栏（若末影箱已放下请手动收回）。");
        releaseAttack(client);
        releaseMoveKeys(client);
        cancelPathing();
        closeScreen(client);
        restoreInvSnapshot(client);
        state = State.FINISHED;
        phase = Phase.DONE;
    }

    // ====================================================================
    // ★2.3.42「第 1 格（快捷栏 index 0）= 镐位」硬要求的三件工具件
    //
    // 用户原话："自动补给的时候，会出现将镐子换到背包里的情况，任何要使用的物品、要放置的物品，
    //   都换到除了第一格之外的格子防止干扰镐子，而且补给完要恢复移走的物品，附魔金除外。"
    //
    // 代码事实（本次新查清，见报告）：把镐子挤进背包的**唯一机制**是
    //   `SlotUtil.ensureHolding`（SlotUtil.java:48-85）——它把物品 SWAP 到**当前选中槽 `sel`**；
    //   而补给链前面的挖掘（`ensureDigTool` → `SlotUtil.ensureShovelSlot1/ensurePickaxeSlot1`）
    //   会把选中槽留在**第 1 格**（SlotUtil.java:185-187 / 218-220，两者都把工具换进 index 0）。
    //   于是随后 `ContainerAccess.doHold()`（ContainerAccess.java:336，换末影箱）
    //   与 `CitySupplyPack.throwBottle()`（换附魔之瓶）在 `sel==0` 时发 SWAP(物品槽, 0)
    //   → **第 1 格的镐子被换进该物品原来的背包槽**。
    //
    // 本层对策：① 开局把镐锁进第 1 格（后面所有 ensurePickaxeSlot1 都退化成"只选中第 1 格"）；
    //   ② 每次要「换手持物品」之前，先保证选中槽不在第 1 格（{@link #ensureWorkSlotSelected}）；
    //   ③ 挖掘不再用会把工具塞进第 1 格的 ensureShovelSlot1（见 ensureDigTool）。
    // ====================================================================

    /**
     * ★2.3.42（用户要求 1）：把镐锁进**快捷栏第 1 格（index 0）**——本次补给期间的镐位。
     *
     * <p>用既有的 {@link SlotUtil#ensurePickaxeSlot1}（它优先精准采集镐；若第 1 格已经是它认的最佳镐，
     * 就**只选中**、一个槽都不动）。做这一步的理由（不是加料，是消除后面必然发生的顶槽）：
     * {@code ContainerAccess.doBreak()}（ContainerAccess.java:712，收回末影箱前）**一定会**再调
     * {@code ensurePickaxeSlot1}；若那一刻第 1 格不是"最佳镐"，它就会把第 1 格里的东西 SWAP 进背包。
     * 开局先就位，后面整段补给的该调用全部退化成"只选中第 1 格"，第 1 格的内容自此不再变动。
     *
     * <p>被换走的原第 1 格物品**不会丢**（只是换到背包里、它原来待的那个槽），并且收尾时
     * {@link #restoreInvSnapshot} 会按开局快照把它放回第 1 格。日志会把"换到哪个槽"打清楚。
     */
    private void lockPickaxeToSlot0(MinecraftClient client, ClientPlayerEntity p) {
        if (p == null) {
            return;
        }
        var inv = p.getInventory();
        ItemStack before = inv.getStack(0);
        String beforeName = before.isEmpty() ? "空" : Registries.ITEM.getId(before.getItem()).getPath();
        boolean ok = SlotUtil.ensurePickaxeSlot1(client, p);
        if (!ok) {
            log("[古城飞行][y0补给] ① 镐位就位失败：背包里没有任何镐（正常不会发生——tryStart 已要求有精准采集镐）");
            return;
        }
        ItemStack after = inv.getStack(0);
        if (after == before) {
            log("[古城飞行][y0补给] ① 镐位：第 1 格已经是镐（" + beforeName
                    + "）→ 保持不动；本次补给期间第 1 格只许是它（任何「要用的/要放的」物品一律换到 1~8 格或背包）");
            return;
        }
        String afterName = after.isEmpty() ? "空" : Registries.ITEM.getId(after.getItem()).getPath();
        int movedTo = -1;
        if (!before.isEmpty()) {
            for (int i = 1; i < inv.size(); i++) {
                if (inv.getStack(i) == before) {
                    movedTo = i;
                    break;
                }
            }
        }
        String movedDesc = before.isEmpty() ? "（原第 1 格本来就是空的，没有东西被换走）"
                : "（原第 1 格的 " + beforeName + " 换到背包槽 " + (movedTo < 0 ? "?" : movedTo) + "，没丢；收尾按快照复原）";
        chat("§e[古城飞行][y0补给] ① 镐位就位：把 " + afterName + " 换进快捷栏第 1 格" + movedDesc + "。");
        log("[古城飞行][y0补给] ① 镐位就位：第 1 格 " + beforeName + " → " + afterName + "；"
                + (before.isEmpty() ? "无物品被换走" : ("被换走的 " + beforeName + " 现在在背包槽 " + (movedTo < 0 ? "?" : movedTo)))
                + "（SlotUtil.ensurePickaxeSlot1：优先精准采集镐锁第 1 格）");
    }

    /**
     * ★2.3.42（用户要求 1/2）：保证**当前选中槽不是快捷栏第 1 格**——这是「换手持物品」前的强制前置。
     *
     * <p>为什么必须：容器物品（末影箱/潜影盒）的换手是 {@code ContainerAccess.doHold()} 里的
     * {@code SlotUtil.ensureHolding}（ContainerAccess.java:336），附魔之瓶是
     * {@code CitySupplyPack.throwBottle()} 里的同一方法（CitySupplyPack.java:933）；
     * 它们都把物品 SWAP 到**当前选中槽**。选中槽=第 1 格时，第 1 格的镐子就被顶进背包。
     *
     * <p><b>调用时机约束</b>：只在「这就要换手持物品」之前调用（HOLD 阶段开工前 / 换瓶子前 / 换副手图腾前）。
     * 绝不在 PLACE/AIM（主手物品就是即将放下的那个容器）之后调用——那会把主手换成别的东西、放错物品。
     */
    private void ensureWorkSlotSelected(MinecraftClient client, ClientPlayerEntity p) {
        if (p == null) {
            return;
        }
        var inv = p.getInventory();
        if (DV.of(McApi.class).getSelectedSlot(inv) != 0) {
            return;   // 已经不在第 1 格，什么都不做（避免无谓的选槽包）
        }
        SlotUtil.selectWorkSlotNot0(client, p);
        int now = DV.of(McApi.class).getSelectedSlot(inv);
        if (now != lastWorkSlotLogged) {
            lastWorkSlotLogged = now;
            log("[古城飞行][y0补给] ① 选中槽原本是第 1 格（镐位）→ 先切到快捷栏第 " + (now + 1)
                    + " 格（工作槽），再换手持物品；第 1 格绝不当换手/SWAP 的目标（防止镐子被顶进背包）");
        }
    }

    /**
     * ★2.3.42 诊断（**只打日志、不改任何行为**）：第 1 格现在是不是镐。
     * 是 → 静默并复位告警；不是 → 打一次告警（含相位与第 1 格现在是什么），作为「镐位被顶走」的现场证据。
     * 复原阶段（RESTORE）按快照改槽、属正常，不检查。
     */
    private void checkSlot0Invariant(MinecraftClient client) {
        if (phase == Phase.RESTORE || phase == Phase.DONE) {
            return;
        }
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return;
        }
        ItemStack s0 = p.getInventory().getStack(0);
        if (s0.isIn(ItemTags.PICKAXES)) {
            slot0NotPickaxeWarned = false;
            return;
        }
        if (slot0NotPickaxeWarned) {
            return;
        }
        slot0NotPickaxeWarned = true;
        log("[古城飞行][y0补给] ⚠ 第 1 格现在不是镐（现在=" + (s0.isEmpty() ? "空" : Registries.ITEM.getId(s0.getItem()).getPath())
                + "，相位=" + phase + "，已跑 " + totalTimer + " tick）—— 这就是「镐子被顶走」的现场；"
                + "请把这一行附近的日志发我定位是哪一步换的");
    }

    // ====================================================================
    // ① 挖 3×3×2 空间（用户要求 a）
    // ====================================================================

    /**
     * 以触发那一刻的玩家脚底格为基准，把「水平 3×3、高 2 格」的空间挖空。
     * 玩家自己占的两格（脚/头）本来就是空气，所以实际要挖的是剩下 16 格。
     *
     * <p><b>★2.3.40 ①（用户要求）</b>：挖之前先验证候选 3×3 的**底面 9 格**都是完整实心方块，
     * 挖完再复核一次；不满足就换点（{@link #FLOOR_RELOCATE_MAX} 次）或放弃并打日志
     * （放弃照旧继续上挖，绝不卡死）。判据与逐格结论见 {@link #checkFloorNine}。
     *
     * <p><b>★2.3.40 ②（用户要求）</b>：挖掘按**目标方块**选工具（{@link #toolFor}），不再死板用镐；
     * 换槽全部复用工程既有的 {@link SlotUtil}。挖完不必强行换回（补给链结束有整体复原）。
     */
    private void doDigSpace(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (digOrigin == null) {
            digOrigin = p.getBlockPos();
            if (baseOrigin == null) {
                baseOrigin = digOrigin.toImmutable();
            }
        }
        phaseTimer++;
        // ★2.3.60 B（用户选定 A+B）：DIG_SPACE 段每秒一行现场诊断 —— 直接回答"包为什么发不出去"。
        if (phaseTimer % DIG_DIAG_TICKS == 0) {
            logDigDiag(client, p);
        }
        if (phaseTimer > DIG_MAX_TICKS) {
            log("[古城飞行][y0补给] 挖 3×3×2 空间超时（" + (DIG_MAX_TICKS / 20) + " 秒，还剩 "
                    + digTargets.size() + " 格）→ 本次不补给，继续上挖");
            abort(client, "挖 3×3×2 空间超时");
            return;
        }
        // ★① 挖之前：验证候选 3×3 的底面 9 格（不合格 → 换点；全不合格 → 放弃并继续上挖）
        if (needOriginValidate) {
            needOriginValidate = false;
            BlockPos ok = nextIntactOrigin(client);
            if (ok == null) {
                log("[古城飞行][y0补给] ① 侧壁候选全都不合格：已试 " + originTried.size()
                        + " 个候选（方向×偏移；每个候选底面哪一格不合格/空间为什么挖不了，已在上面逐个点名）"
                        + " → 本次不补给，继续上挖");
                abort(client, "侧壁找不到「底面 9 格完整 + 3×3×2 可挖」的房间（挖前验证）");
                return;
            }
            if (!ok.equals(digOrigin)) {
                chat("§e[古城飞行][y0补给] ① 侧壁房间候选已选定：方向 " + dirName(digDir) + "、偏移 " + digOffset
                        + " 格、房间正中 " + fmt(ok) + "（底面 9 格完整、空间可挖）。");
                log("[古城飞行][y0补给] ① 侧壁房间：方向=" + dirName(digDir) + " 偏移=" + digOffset
                        + " 格 房间正中=" + fmt(ok) + "（竖井格=" + fmt(baseOrigin) + "，第 "
                        + originTried.size() + " 个候选）");
                digOrigin = ok;
            }
            digTargets.clear();
            digCur = null;
            digCurTicks = 0;
            digBreakCalls = 0;
            digBreakLastOk = false;
            digWalkGoal = null;
            digWalkTicks = 0;
            digWalkGivenUp = false;
        }
        if (digTargets.isEmpty()) {
            buildDigTargets(client);
            if (digTargets.isEmpty()) {
                // 一个方块都不用挖（已经是一间 3×3×2 的空屋）→ 直接进下一步
            }
        }
        // 已挖空的格从目标表里剔掉
        digTargets.removeIf(pos -> isOpen(client, pos));
        if (digTargets.isEmpty()) {
            releaseAttack(client);
            // ★① 用户要求「挖完再复核一次」：底面 9 格不完整 → 换点或放弃并打日志
            if (!checkFloorNine(client, digOrigin, "挖完复核")) {
                BlockPos next = (digRelocations < FLOOR_RELOCATE_MAX) ? nextIntactOrigin(client) : null;
                if (next != null) {
                    digRelocations++;
                    chat("§e[古城飞行][y0补给] ① 挖完复核：底面 9 格不完整 → 换下一个侧壁候选重挖（第 "
                            + digRelocations + " 次），新房间正中 " + fmt(next)
                            + "（方向 " + dirName(digDir) + "、偏移 " + digOffset + " 格）。");
                    log("[古城飞行][y0补给] ① 挖完复核不通过 → 换点重挖：新基准=" + fmt(next)
                            + "（方向 " + dirName(digDir) + " 偏移 " + digOffset + " 格；旧基准=" + fmt(digOrigin) + "）");
                    digOrigin = next;
                    digTargets.clear();
                    digCur = null;
                    digCurTicks = 0;
                    digWalkGoal = null;
                    digWalkTicks = 0;
                    digWalkGivenUp = false;
                    if (baseOrigin == null) {
                        baseOrigin = next.toImmutable();
                    }
                    phaseTimer = 0;   // 换点后重新计时（整轮仍有 SUPPLY_TOTAL_TICKS 硬超时兜底）
                    return;
                }
                log("[古城飞行][y0补给] ① 挖完复核：底面 9 格不完整，且换点次数已用尽（" + digRelocations + "/"
                        + FLOOR_RELOCATE_MAX + "）或没有别的合格侧壁候选 → 本次不补给，继续上挖");
                abort(client, "挖完复核：底面 9 格不完整");
                return;
            }
            if (!chooseEcSupport(client)) {
                log("[古城飞行][y0补给] 3×3×2 空间挖好了，但正中的支撑块/落点不合格（完整实心 + 上方为空）→ 本次不补给，继续上挖");
                abort(client, "3×3 地板没有可用落点");
                return;
            }
            chat("§a[古城飞行][y0补给] 3×3×2 空间已挖好；末影箱将放在正中支撑块 " + fmt(ecSupport) + " 的上方（"
                    + fmt(ecSupport.up()) + "）。");
            log("[古城飞行][y0补给] 空间完成：基准=" + fmt(digOrigin) + "，支撑=" + fmt(ecSupport)
                    + "，放弃过 " + digGivenUp.size() + " 格（挖不动）；换点 " + digRelocations + " 次；用时 "
                    + phaseTimer + " tick");
            // ★2.6.78（用户 2026-10-14 原话："1，补给阶段完全不挖通道，末影箱不放在房间中心。"）：
            //   **2.6.72 我把这里的 `startTrashTunnel` 换成了 `startTrashDiscardSequence` —— 换错了。**
            //   后果：通道的**开挖**整段没被调用过，`trashTunnelEnd` 永远是 null，
            //   于是 `startTrashDiscardSequence` 每次都走「没有可踩的垃圾通道尽头 → 原地丢」。
            //   2.6.77 实跑 10:07:47 的现场：
            //     「3×3×2 空间已挖好；末影箱将放在正中支撑块 -472250,-4,-142480 的上方」
            //     「★2.6.72 没有可踩的垃圾通道尽头 → 原地丢一次，然后照旧补给」
            //   —— 一条「垃圾通道：方向=…，待挖 6 格」的日志都没有，通道压根没开挖。
            //   现在**改回先开挖通道**：挖完（doDigTrashTunnel）才轮到丢垃圾 → 走回房间 → 放末影箱。
            startTrashTunnel(client);
            return;
        }
        // 选当前目标（离玩家最近的一格；挖掉后自动换下一个）
        BlockPos target = nearestDigTarget(client, p);
        if (target == null) {
            return;
        }
        // ★2.3.41 ①（我定的补件）：房间/连接走廊是从竖井侧壁掏出来的，偏移 3~4 格时**远的格子够不着**
        //   （原版客户端 4.5 格内才能破坏方块）—— 照旧会"白等 60 tick 然后把这格丢掉"，房间就挖不全。
        //   所以够不着时先把人挪进已经挖开的房间/走廊里再继续挖（男中音寻路，与其余走动同一套）。
        if (!withinDigReach(p, target)) {
            BlockPos step = digWalkGivenUp ? null : nearestOpenStandCellInWork(client, p);
            if (step != null && !step.equals(p.getBlockPos())) {
                releaseAttack(client);
                releaseMoveKeys(client);
                if (!step.equals(digWalkGoal)) {
                    digWalkGoal = step;
                    digWalkTicks = 0;
                    cancelPathing();
                    log("[古城飞行][y0补给] ① 待挖格 " + fmt(target) + " 超出可挖距离（" + DIG_REACH
                            + " 格，实测 " + String.format("%.2f", eyeDistance(p, target))
                            + "）→ 先走进已挖开的空间 " + fmt(step) + " 再继续挖");
                }
                ensurePathTo(client, step);
                if (++digWalkTicks > DIG_WALK_TIMEOUT) {
                    log("[古城飞行][y0补给] ① 走进已挖开的空间超时（" + (DIG_WALK_TIMEOUT / 20) + " 秒，目标 "
                            + fmt(step) + "）→ 不再尝试挪动，落回原挖掘逻辑（够不着的格子会按原逻辑超时后如实记账）");
                    digWalkGivenUp = true;
                    digWalkGoal = null;
                    digWalkTicks = 0;
                }
                return;   // 本 tick 先走路，不挖
            }
            // 没有可挪的格 / 已经放弃挪动 → 落回原挖掘逻辑（超时后如实记账，绝不卡死）
            digWalkGoal = null;
            digWalkTicks = 0;
        } else {
            digWalkGoal = null;
            digWalkTicks = 0;
            digWalkGivenUp = false;   // 又出现够得着的目标 → 以后允许再尝试挪动
        }
        if (!target.equals(digCur)) {
            digCur = target;
            digCurTicks = 0;
        }
        digCurTicks++;
        // ★2.6.172：超时不再写死 60 tick —— 按「方块硬度 + 当前实际手持物」算：
        //   max(60, 预计×3+20)。木/土方块在没对应工具时会超过 60 拍（空手木板正好 60），
        //   写死 60 会让它永远差最后一拍被丢掉。硬度 < 0（原版不可破）直接放弃。
        int digLimit = fuyi.modid.interaction.BlockBreaker.timeoutTicks(client, p, digCur);
        if (digLimit < 0) {
            log("[古城飞行][y0补给] 方块 " + fmt(digCur) + " 硬度<0（原版不可破坏）→ 放弃这一格，换下一格");
            digGivenUp.add(digCur);
            digTargets.remove(digCur);
            digCur = null;
            digCurTicks = 0;
            if (digTargets.isEmpty()) {
                log("[古城飞行][y0补给] 3×3×2 空间里所有还没挖开的方块都挖不动 → 本次不补给，继续上挖");
                abort(client, "3×3×2 挖不出来");
            }
            return;
        }
        if (digCurTicks > digLimit) {
            // 这一格挖不动（保护/够不着/太硬）：放弃它换下一格；全放弃就判失败（绝不卡死）
            log("[古城飞行][y0补给] 方块 " + fmt(digCur) + " 挖不动（超过 " + digLimit + " tick，手持="
                    + p.getMainHandStack().getItem() + "）→ 放弃这一格，换下一格");
            digGivenUp.add(digCur);
            digTargets.remove(digCur);
            digCur = null;
            digCurTicks = 0;
            if (digTargets.isEmpty()) {
                log("[古城飞行][y0补给] 3×3×2 空间里所有还没挖开的方块都挖不动 → 本次不补给，继续上挖");
                abort(client, "3×3×2 挖不出来");
            }
            return;
        }
        // ★2.3.60 A（用户选定 A+B）：**不再靠"长按左键"**。
        //   2.3.58 现场实证：补给这 41 秒里，服务端动作回执（class_4463）一条都没有（整局 1204 条，
        //   最后一条是补给开始前一秒的 sequence=1256）——说明客户端**根本没发出任何破坏方块的动作包**，
        //   所以 11 格全部"超过 60 tick 挖不动"、一块没掉。长按左键这条路依赖"准心正好落在目标上 +
        //   没有界面 + 相机就是玩家"，这三个条件任缺一个就一条包都不发（原版界面打开时完全不挖）。
        //   改为与男中音（Baritone）/本项目清障（tryClearAroundForDiscard）同一套：**显式**调用
        //   interactionManager.updateBlockBreakingProgress（自带 START/STOP_DESTROY 序列号动作包）。
        //   挖前先松开左键，避免残留的"假长按"状态与显式调用打架。
        if (!ensureDigTool(client, p, digCur)) return;   // ★2.6.90：工具没到手 → 这一拍不挖
        releaseMoveKeys(client);      // 站定再挖
        releaseAttack(client);        // 不留"假长按"（改用显式发包后，左键状态与挖掘无关）
        lookAt(p, Vec3d.ofCenter(digCur));
        Direction digFace = fuyi.modid.interaction.InteractionUtil.faceTowardPlayer(p, digCur);
        digBreakCalls++;
        digBreakEverCalled = true;
        digBreakLastOk = client.interactionManager.updateBlockBreakingProgress(digCur, digFace);
        p.swingHand(Hand.MAIN_HAND);  // 与 Baritone 一致：挥手（客户端动画 + 正常玩家行为）
    }

    /**
     * ★2.3.60 B（用户选定 A+B）：DIG_SPACE 段每秒一行的现场诊断 —— 把 2.3.58 那次
     * "41 秒 0 条服务端动作回执" 的原因钉死。判据全在行里：
     * <ul>
     *   <li><b>界面</b>：原版开着任何界面时长按左键完全不挖（一条包都不发）；</li>
     *   <li><b>相机</b>：自由视角（Freecam）开着时准心取自相机，玩家够不到 → 同样不发包；</li>
     *   <li><b>准心</b>：是不是真落在当前目标上（=当前目标 / ≠当前目标 / miss）；</li>
     *   <li><b>显式发包</b>：本秒 updateBlockBreakingProgress 调了几次、最近一次返回值（2.3.60 A 走的就是它）；</li>
     *   <li><b>最近/次近</b>：两者距离几乎相等时，玩家位置一动"最近格"就在两格之间跳
     *       （2.3.58 日志里 stone↔deepslate 交替、digCurTicks 被反复清零就是这个）。</li>
     * </ul>
     */
    private void logDigDiag(MinecraftClient client, ClientPlayerEntity p) {
        String screen = client.currentScreen == null ? "无" : client.currentScreen.getClass().getSimpleName();
        boolean camIsPlayer = client.getCameraEntity() == p;
        String cross;
        if (client.crosshairTarget instanceof BlockHitResult bhr) {
            cross = fmt(bhr.getBlockPos()) + "[" + bhr.getSide() + "]"
                    + String.format("%.2f", p.getEyePos().distanceTo(bhr.getPos()))
                    + (digCur != null && bhr.getBlockPos().equals(digCur) ? "（=当前目标）" : "（≠当前目标）");
        } else {
            cross = client.crosshairTarget == null ? "null" : client.crosshairTarget.getType().name();
        }
        BlockPos n1 = null, n2 = null;
        double d1 = Double.MAX_VALUE, d2 = Double.MAX_VALUE;
        for (BlockPos pos : digTargets) {
            double d = p.squaredDistanceTo(pos.toCenterPos());
            if (d < d1) {
                d2 = d1;
                n2 = n1;
                d1 = d;
                n1 = pos;
            } else if (d < d2) {
                d2 = d;
                n2 = pos;
            }
        }
        log("[古城飞行][y0补给][挖诊断] t=" + phaseTimer
                + "｜当前目标=" + fmt(digCur) + "（已盯 " + digCurTicks + " tick，眼距="
                + (digCur == null ? "-" : String.format("%.2f", eyeDistance(p, digCur))) + "）"
                + "｜最近=" + fmt(n1) + "(" + distStr(d1) + ") 次近=" + fmt(n2) + "(" + distStr(d2)
                + ")，待挖 " + digTargets.size() + " 格"
                + "｜准心=" + cross + "｜界面=" + screen
                + "｜相机=" + (camIsPlayer ? "玩家自己" : "不是玩家")
                + "｜左键=" + (client.options.attackKey.isPressed() ? "按着" : "松")
                + "｜显式发包 本秒=" + digBreakCalls + " 次，最近返回="
                + (digBreakEverCalled ? String.valueOf(digBreakLastOk) : "从没调过")
                + "｜玩家=(" + f3(p.getX()) + "," + f3(p.getY()) + "," + f3(p.getZ()) + ")"
                + "｜手持=" + Registries.ITEM.getId(p.getMainHandStack().getItem()).getPath());
        digBreakCalls = 0;
    }

    private static String distStr(double squared) {
        return squared == Double.MAX_VALUE ? "-" : String.format("%.2f", Math.sqrt(squared));
    }

    private static String f3(double v) {
        return String.format("%.3f", v);
    }

    /** 需要挖空的格：房间 3×3×2（18 格）+ ★2.3.41 ① 竖井→房间的 1×2 连接走廊（偏移 3~4 格时才有）。 */
    private void buildDigTargets(MinecraftClient client) {
        digTargets.clear();
        for (int dx = -SPACE_RADIUS; dx <= SPACE_RADIUS; dx++) {
            for (int dz = -SPACE_RADIUS; dz <= SPACE_RADIUS; dz++) {
                for (int dy = 0; dy < SPACE_HEIGHT; dy++) {
                    BlockPos pos = digOrigin.add(dx, dy, dz);
                    if (!digGivenUp.contains(pos) && !isOpen(client, pos)) {
                        digTargets.add(pos);
                    }
                }
            }
        }
        // ★2.3.41 ①：连接走廊（竖井列 → 房间近边）—— 每列 2 格高，挖通了才走得到房间里
        for (BlockPos col : digConnectorBases) {
            for (int dy = 0; dy < SPACE_HEIGHT; dy++) {
                BlockPos pos = col.up(dy);
                if (!digGivenUp.contains(pos) && !isOpen(client, pos)) {
                    digTargets.add(pos);
                }
            }
        }
    }

    /** 眼睛到方块中心的距离（判断"这一格够不够得着"，原版客户端 4.5 格内才能破坏）。 */
    private static double eyeDistance(ClientPlayerEntity p, BlockPos pos) {
        return p.getEyePos().distanceTo(Vec3d.ofCenter(pos));
    }

    private boolean withinDigReach(ClientPlayerEntity p, BlockPos pos) {
        return eyeDistance(p, pos) <= DIG_REACH;
    }

    /**
     * ★2.3.41 ①：当前工作空间（房间 3×3 + 连接走廊）里**已经挖开、且站着有实心地板**的一格里，
     * 离玩家最近的那一格 —— 够不着远格时先把人挪过去。找不到返回 null（照旧让原逻辑超时记账）。
     */
    private BlockPos nearestOpenStandCellInWork(MinecraftClient client, ClientPlayerEntity p) {
        World w = client.world;
        if (w == null || digOrigin == null) {
            return null;
        }
        List<BlockPos> cands = new ArrayList<>();
        for (int dx = -SPACE_RADIUS; dx <= SPACE_RADIUS; dx++) {
            for (int dz = -SPACE_RADIUS; dz <= SPACE_RADIUS; dz++) {
                cands.add(digOrigin.add(dx, 0, dz));
            }
        }
        for (BlockPos col : digConnectorBases) {
            cands.add(col);
        }
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos c : cands) {
            if (!isOpen(client, c) || !isOpen(client, c.up()) || !flatSupport(w, c.down())) {
                continue;   // 还没挖开 / 头那一格被占 / 脚下不是完整实心（站不住）
            }
            double d = c.getSquaredDistance(p.getBlockPos());
            if (d < bestD) {
                bestD = d;
                best = c.toImmutable();
            }
        }
        return best;
    }

    /** 离玩家最近的一个待挖格（斜向优先度低：先挖正交邻格，视线更好）。 */
    private BlockPos nearestDigTarget(MinecraftClient client, ClientPlayerEntity p) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos pos : digTargets) {
            double d = p.squaredDistanceTo(pos.toCenterPos());
            if (d < bestD) {
                bestD = d;
                best = pos;
            }
        }
        return best;
    }

    // ====================================================================
    // ★2.3.40 ① 底面 9 格完整性（用户：盒子放下去取不出来就是这里判不严）
    // ====================================================================

    /**
     * 检查以 {@code origin} 为基准的 3×3×2 空间的**底面 9 格**是否「完整」。
     *
     * <p><b>用户原话</b>："你的3×3×2的空间，判定不严，它的底面九个必须是完整的，不能有空缺，不然盒子就
     * 放到下面去了，取不出来。" → 底面 = {@code origin.down()} 那一层的 3×3（九格），判据全部写进日志：
     * <ol>
     *   <li>不是空气（{@code isAir()}）；</li>
     *   <li>没有流体（{@code getFluidState().isEmpty()}）；</li>
     *   <li>碰撞箱非空（{@code getCollisionShape} 不为空，否则东西会漏下去）；</li>
     *   <li>碰撞箱顶面到格顶（{@code getMax(Y) >= 1.0 - }{@value #FLOOR_TOP_EPS}：排除半砖/雪层/地毯等不满格）；</li>
     *   <li>九格顶面同高（相互差 ≤ {@value #FLOOR_TOP_EPS}：九格在同一平面上）；</li>
     *   <li>{@code isSolidBlock && isFullCube}（完整实心：排除台阶/栅栏/玻璃/活板门等不完整方块）。</li>
     * </ol>
     * 不合格时**逐格点名**（格序号 + 坐标 + 方块名 + 原因）；成功也打一行。
     *
     * @param stage 用于日志的阶段名（"挖前验证" / "换点验证" / "挖完复核"）
     * @return true = 9/9 合格
     */
    private boolean checkFloorNine(MinecraftClient client, BlockPos origin, String stage) {
        World w = client.world;
        if (w == null || origin == null) {
            log("[古城飞行][y0补给] ① 底面 9 格完整性（" + stage + "）：世界/基准格缺失 → 判不合格");
            return false;
        }
        BlockPos center = origin.down();
        int bad = 0;
        double refTop = Double.NaN;
        String firstBad = null;
        StringBuilder good = new StringBuilder();
        for (int dx = -SPACE_RADIUS; dx <= SPACE_RADIUS; dx++) {
            for (int dz = -SPACE_RADIUS; dz <= SPACE_RADIUS; dz++) {
                BlockPos f = center.add(dx, 0, dz);
                BlockState st = w.getBlockState(f);
                String name = Registries.BLOCK.getId(st.getBlock()).toString();
                String why = null;
                if (st.isAir()) {
                    why = "空气（空缺）";
                } else if (!st.getFluidState().isEmpty()) {
                    why = "流体";
                } else {
                    VoxelShape cs = st.getCollisionShape(w, f);
                    if (cs.isEmpty()) {
                        why = "碰撞箱为空（会漏下去）";
                    } else {
                        double top = cs.getMax(Direction.Axis.Y);
                        if (!Double.isNaN(refTop) && Math.abs((f.getY() + top) - refTop) > FLOOR_TOP_EPS) {
                            why = "顶面与其它格不同高（顶面 y=" + (f.getY() + top) + "，参照=" + refTop + "）";
                        } else {
                            refTop = f.getY() + top;
                            if (top < 1.0 - FLOOR_TOP_EPS) {
                                why = "顶面不满格（半砖/台阶/雪层/地毯一类：碰撞箱顶面=" + top + "）";
                            } else if (!st.isSolidBlock(w, f) || !st.isFullCube(w, f)) {
                                why = "不是完整实心方块（isSolidBlock=" + st.isSolidBlock(w, f)
                                        + "，isFullCube=" + st.isFullCube(w, f) + "）";
                            }
                        }
                    }
                }
                if (why != null) {
                    bad++;
                    log("[古城飞行][y0补给] ① 底面不合格[" + (dx + SPACE_RADIUS + 1) + "/3,"
                            + (dz + SPACE_RADIUS + 1) + "/3] " + fmt(f) + " 方块=" + name + " 原因=" + why);
                    if (firstBad == null) {
                        firstBad = fmt(f) + " " + name + "（" + why + "）";
                    }
                } else {
                    if (good.length() > 0) {
                        good.append("、");
                    }
                    good.append(name).append("@").append(fmt(f));
                }
            }
        }
        if (bad > 0) {
            log("[古城飞行][y0补给] ① 底面 9 格完整性（" + stage + "，基准=" + fmt(origin) + "，地板层 y="
                    + center.getY() + "）：9 格里 " + bad + " 格不合格（第一处：" + firstBad + "）"
                    + " → 盒子可能掉到下面去，不能在这里放末影箱");
            return false;
        }
        log("[古城飞行][y0补给] ① 底面 9 格完整性（" + stage + "，基准=" + fmt(origin) + "，地板层 y="
                + center.getY() + "）：9/9 合格（判据=非空气/非流体/碰撞箱非空/顶面到格顶/isSolidBlock+isFullCube/"
                + "九格顶面同高；九格顶面 y=" + refTop + "）；方块=" + good);
        return true;
    }

    /**
     * ★2.3.41 ①（用户原话："那就从侧壁里掏一间房"）找下一个**从竖井侧壁掏出来的房间**候选：
     * 以触发那一刻的竖井格 {@link #baseOrigin} 为中心，沿 4 个水平方向（{@link #SIDE_DIRS}）
     * 偏移 {@link #SIDE_OFFSETS}（2、3、4 格）逐个试；每个候选必须**同时**满足三条：
     * <ol>
     *   <li><b>底面 9 格完整</b>：沿用 2.3.40 的 {@link #checkFloorNine}（挖前再验一次；不合格逐格点名）；</li>
     *   <li><b>3×3×2 空间可挖</b>：18 格里没有基岩/屏障/流体（{@link #roomDiggable}）；</li>
     *   <li><b>走得到</b>：d=2 时房间近边紧贴竖井列（挖通即连通），d=3/4 时那条 1×2 连接走廊
     *       必须"可挖 + 每列脚下实心"（{@link #connectorOk}）。</li>
     * </ol>
     * 试过的候选记进 {@link #originTried}，绝不重复试；**每个候选为什么不合格都逐条打进日志**
     * （方向 + 偏移 + 具体哪一格/哪一列不合格），全部不合格返回 null。
     *
     * @return 合格的房间正中格（已加入 originTried）；全都不合格返回 null
     */
    private BlockPos nextIntactOrigin(MinecraftClient client) {
        BlockPos base = baseOrigin != null ? baseOrigin : digOrigin;
        if (base == null) {
            return null;
        }
        for (int d : SIDE_OFFSETS) {
            for (Direction dir : SIDE_DIRS) {
                BlockPos c = base.offset(dir, d).toImmutable();
                if (originTried.contains(c)) {
                    continue;
                }
                originTried.add(c);
                String stage = "侧壁候选 #" + originTried.size() + "（方向 " + dirName(dir) + "，偏移 " + d
                        + " 格，房间正中 " + fmt(c) + "）";
                // ① 挖前再验一次底面 9 格完整性（2.3.40 判据；逐格点名）
                if (!checkFloorNine(client, c, stage)) {
                    continue;
                }
                // ② 房间 3×3×2 空间可挖
                if (!roomDiggable(client, c, stage)) {
                    continue;
                }
                // ③ 连接走廊（竖井 → 房间）可挖 + 脚下实心
                if (!connectorOk(client, base, dir, d, stage)) {
                    continue;
                }
                // ④ ★2.3.96（用户 2026-09-28："这个空间它必须是密闭的，也就是它的所有墙壁都是完整的实体方块，
                //    除了竖井没有其他的开口，不和任何洞穴相连接，防止怪物。"）：房间（含连接走廊）的**六个面**
                //    必须都是完整实心方块；唯一允许的开口是竖井那一列本身。
                if (!roomSealed(client, c, dir, d, stage)) {
                    continue;
                }
                // ⑤ ★2.6.112（用户 2026-10-22："如果发现预计挖掘的侧壁房间和垃圾通道的顶部为沙砾、
                //    沙子，取消挖掘，继续在竖井内下挖，重新选择 y 更加低的位置挖掘侧壁房间。"）：
                //    房间 / 连接走廊 / 垃圾通道的**天花板块**是沙子/沙砾 → 挖空下面会塌，换更低一层。
                if (!ceilingSafe(client, c, dir, d, stage)) {
                    continue;
                }
                digDir = dir;
                digOffset = d;
                return c;
            }
        }
        return null;
    }

    /**
     * ★2.3.102（用户 2026-09-30："我给了这么一大段范围，0到-51之间，整整51格，你找不出三格可以补给点地方吗？
     * 还是根本就没有找？"）：**静默探测** {@code base} 这一层有没有"底面 9 格完整 + 3×3×2 可挖 + 走廊可走
     * + 六面密闭"的房间。只读、不挖、不打日志；同一层只探一次（{@link #probeTriedY}）。
     *
     * <p>调用方（古城飞行·下挖途中的补给触发）在 y=0 → -51 这 51 层里逐层调它，命中立刻
     * {@link #tryStart} 真开一轮补给 —— 把"只在触发那一层试 12 个候选"变成"51 层 × 12 候选"。
     * 探测不改变任何运行状态：临时借用 {@code baseOrigin/originTried} 校验完再原样还原，
     * 真正的基准/方向/偏移由 {@code tryStart} 自己重新算一遍。
     *
     * @return true = 这一层存在合格房间（调用方应马上 tryStart）
     */
    public boolean probeAt(MinecraftClient client, BlockPos base) {
        if (client == null || client.world == null || base == null) return false;
        if (isRunning()) return false;
        if (probeTriedY.contains(base.getY())) return false;   // 这一层已经探过
        probeTriedY.add(base.getY());
        BlockPos savedBase = baseOrigin;
        BlockPos savedDig = digOrigin;
        List<BlockPos> savedTried = new ArrayList<>(originTried);
        Direction savedDir = digDir;
        int savedOff = digOffset;
        boolean savedQuiet = probeQuiet;
        probeQuiet = true;
        baseOrigin = base.toImmutable();
        digOrigin = baseOrigin;
        originTried.clear();
        BlockPos found;
        try {
            found = nextIntactOrigin(client);
        } finally {
            probeQuiet = savedQuiet;
            baseOrigin = savedBase;
            digOrigin = savedDig;
            originTried.clear();
            originTried.addAll(savedTried);
            digDir = savedDir;
            digOffset = savedOff;
        }
        return found != null;
    }

    /** 方向的中文名（日志用）。 */
    private static String dirName(Direction dir) {
        if (dir == null) {
            return "?";
        }
        return switch (dir) {
            case EAST -> "+X(东)";
            case WEST -> "-X(西)";
            case SOUTH -> "+Z(南)";
            case NORTH -> "-Z(北)";
            default -> String.valueOf(dir);
        };
    }

    /**
     * ★2.3.41 ①：{@code origin} 这个 3×3×2 空间**能不能挖**（用户要求"房间 3×3×2 空间可挖"）。
     * 判据逐格给出：基岩/屏障（挖不动）、流体（挖开会灌进来）→ 不合格；其余（空气＝已经通了、石头/深板岩/
     * 矿物/泥土…）都算可挖（工具的按方块选择见 {@link #ensureDigTool}）。不合格时逐格点名。
     */
    private boolean roomDiggable(MinecraftClient client, BlockPos origin, String stage) {
        World w = client.world;
        if (w == null) {
            log("[古城飞行][y0补给] ① " + stage + "：世界缺失 → 判不合格");
            return false;
        }
        int bad = 0;
        String firstBad = null;
        int cells = 0;
        for (int dx = -SPACE_RADIUS; dx <= SPACE_RADIUS; dx++) {
            for (int dz = -SPACE_RADIUS; dz <= SPACE_RADIUS; dz++) {
                for (int dy = 0; dy < SPACE_HEIGHT; dy++) {
                    BlockPos pos = origin.add(dx, dy, dz);
                    cells++;
                    String why = notDiggableReason(w, pos);
                    if (why != null) {
                        bad++;
                        log("[古城飞行][y0补给] ① 空间不可挖 " + fmt(pos) + " 方块="
                                + Registries.BLOCK.getId(w.getBlockState(pos).getBlock()) + " 原因=" + why
                                + "（候选：" + stage + "）");
                        if (firstBad == null) {
                            firstBad = fmt(pos) + "（" + why + "）";
                        }
                    }
                }
            }
        }
        if (bad > 0) {
            log("[古城飞行][y0补给] ① " + stage + "：3×3×2 空间 " + cells + " 格里有 " + bad
                    + " 格不可挖（第一处：" + firstBad + "）→ 这个候选不合格");
            return false;
        }
        log("[古城飞行][y0补给] ① " + stage + "：3×3×2 空间 " + cells + " 格全部可挖");
        return true;
    }

    /** 这一格"挖不了"的原因；能挖（含本来就空）返回 null。 */
    private static String notDiggableReason(World w, BlockPos pos) {
        BlockState st = w.getBlockState(pos);
        if (st.isAir()) {
            return null;                     // 已经通了，不算障碍
        }
        if (st.isOf(Blocks.BEDROCK) || st.isOf(Blocks.BARRIER)
                || st.isOf(Blocks.REINFORCED_DEEPSLATE)) {   // ★2.3.100：强化深板岩（古城方块）同样是"挖不动"
            return "基岩/屏障/强化深板岩（破坏不了）";
        }
        if (!st.getFluidState().isEmpty()) {
            return "流体（挖开会灌进房间；水源/流动水都算）";
        }
        return null;
    }

    // ====================================================================
    // ★2.3.96（用户 2026-09-28）：房间必须**密闭**
    // ====================================================================

    /**
     * 房间（3×3×2）**连同连接走廊**的六个面是否都是"完整实体方块"——唯一允许的开口是**竖井那一列**。
     *
     * <p><b>用户原话</b>："这个空间它必须是密闭的，也就是它的所有墙壁都是完整的实体方块，除了竖井没有其他的
     * 开口，不和任何洞穴相连接，防止怪物。" 判据（对"要挖空/已经空"的每一格取它的 6 个邻格）：
     * <ol>
     *   <li>邻格 (x,z) == 竖井列 (x,z) → **放行**（那就是唯一允许的开口）；</li>
     *   <li>邻格本身也在"要挖空"的集合里（房间 / 走廊）→ 放行（房间内部）；</li>
     *   <li>其余邻格必须是：非空气、无流体、碰撞箱非空、{@code isSolidBlock && isFullCube}
     *       （排除半砖/台阶/雪层/地毯/幽匿脉络这类"能钻过去"的方块）；</li>
     * </ol>
     * 不合格时**逐格点名**（坐标 + 方块名 + 原因），最后给一行汇总 —— 与 ① 底面 9 格完整性同一套口径。
     */
    private boolean roomSealed(MinecraftClient client, BlockPos origin, Direction dir, int offset, String stage) {
        World w = client.world;
        BlockPos base = (baseOrigin != null) ? baseOrigin : digOrigin;
        if (w == null || origin == null || base == null) {
            log("[古城飞行][y0补给] ④ 密闭性（" + stage + "）：世界/基准格缺失 → 判不合格");
            return false;
        }
        // "要挖空/已经空"的格：房间 3×3×2 + 连接走廊（竖井 → 房间近边的 1×2×N）+ 竖井列那两格
        java.util.Set<BlockPos> open = new java.util.HashSet<>();
        for (int dx = -SPACE_RADIUS; dx <= SPACE_RADIUS; dx++) {
            for (int dz = -SPACE_RADIUS; dz <= SPACE_RADIUS; dz++) {
                for (int dy = 0; dy < SPACE_HEIGHT; dy++) {
                    open.add(origin.add(dx, dy, dz));
                }
            }
        }
        int corridor = Math.max(0, offset - (SPACE_RADIUS + 1));
        for (int i = 1; i <= corridor; i++) {
            for (int dy = 0; dy < SPACE_HEIGHT; dy++) {
                open.add(base.offset(dir, i).up(dy));
            }
        }
        // ★2.6.134（用户 2026-10-24 原话："垃圾通道前面挖空了直接卡死，把垃圾通道也视为房间的一部分，
        //   必须要完全实心的，规划要挖的地方若不满足就换一个高度挖"）：
        //   **垃圾通道也纳入房间的密闭判据**。之前 open 集合里没有它，通道外壁是空气/洞穴时
        //   判据看不见 → 通道挖到洞穴里，丢垃圾那段就卡死。现在把它按同一套"必须完全实心"检查。
        for (int d = 2; d <= 4; d++) {
            for (int dy = 0; dy < SPACE_HEIGHT; dy++) {
                open.add(origin.offset(dir, d).up(dy));
            }
        }
        open.add(base);
        open.add(base.up());
        int bad = 0;
        int checked = 0;
        String firstBad = null;
        for (BlockPos o : open) {
            for (Direction nd : Direction.values()) {
                BlockPos pos = o.offset(nd);
                if (pos.getX() == base.getX() && pos.getZ() == base.getZ()) continue;   // ★ 竖井列 = 唯一开口
                if (open.contains(pos)) continue;                                       // 房间/走廊内部
                checked++;
                BlockState st = w.getBlockState(pos);
                String why = null;
                String name = Registries.BLOCK.getId(st.getBlock()).toString();
                if (st.isAir()) {
                    why = "空气（有开口：会连通洞穴/进怪）";
                } else if (!st.getFluidState().isEmpty()) {
                    why = "流体（不是完整实心）";
                } else if (st.getCollisionShape(w, pos).isEmpty()) {
                    why = "碰撞箱为空（能穿过去：幽匿脉络/藤蔓一类）";
                } else if (!st.isSolidBlock(w, pos) || !st.isFullCube(w, pos)) {
                    why = "不是完整实心方块（半砖/台阶/雪层/地毯/玻璃一类）";
                }
                if (why != null) {
                    bad++;
                    log("[古城飞行][y0补给] ④ 不密闭 " + fmt(pos) + " 方块=" + name + " 原因=" + why
                            + "（相邻格 " + fmt(o) + " 是房间/走廊）");
                    if (firstBad == null) {
                        firstBad = fmt(pos) + " " + name + "（" + why + "）";
                    }
                }
            }
        }
        if (bad > 0) {
            log("[古城飞行][y0补给] ④ 密闭性（" + stage + "，房间正中=" + fmt(origin) + "，开口方向="
                    + dirName(dir) + " 偏移 " + offset + "）：检查 " + checked + " 个邻格里 " + bad
                    + " 格不合格（第一处：" + firstBad + "）→ 这个候选不合格（会和洞穴相连/进怪）");
            return false;
        }
        log("[古城飞行][y0补给] ④ 密闭性（" + stage + "）：检查 " + checked
                + " 个邻格全部是完整实心方块；唯一开口 = 竖井列 X=" + base.getX() + " Z=" + base.getZ());
        return true;
    }

    /**
     * ★2.6.112（用户 2026-10-22 原话）："挖掘侧壁房间时，如果发现预计挖掘的侧壁房间和垃圾通道的
     * 顶部为沙砾，沙子，取消挖掘，继续在竖井内下挖，重新选择 y 更加低的位置挖掘侧壁房间。"
     *
     * <p>检查的是**房间 3×3、连接走廊、垃圾通道 3 列正上方那一层**（{@code y + SPACE_HEIGHT}）：
     * 这些位置挖空后，如果顶上是沙子/沙砾，会直接塌进房间/通道。发现 1 格就判本候选不合格；
     * 所有方向都不合格时，{@link #probeAt} 返回 false，宿主继续下挖到更低 y 再选。
     */
    private boolean ceilingSafe(MinecraftClient client, BlockPos origin, Direction dir, int offset, String stage) {
        World w = client.world;
        BlockPos base = (baseOrigin != null) ? baseOrigin : digOrigin;
        if (w == null || origin == null || base == null) {
            log("[古城飞行][y0补给] ⑤ 顶部坍塌风险（" + stage + "）：世界/基准格缺失 → 判不合格");
            return false;
        }
        java.util.Set<BlockPos> tops = new java.util.LinkedHashSet<>();
        // 房间 3×3 的天花板层
        for (int dx = -SPACE_RADIUS; dx <= SPACE_RADIUS; dx++) {
            for (int dz = -SPACE_RADIUS; dz <= SPACE_RADIUS; dz++) {
                tops.add(origin.add(dx, SPACE_HEIGHT, dz));
            }
        }
        // 竖井 → 房间的连接走廊
        int gap = Math.max(0, offset - (SPACE_RADIUS + 1));
        for (int k = 1; k <= gap; k++) {
            tops.add(base.offset(dir, k).up(SPACE_HEIGHT));
        }
        // 垃圾通道（房间背对竖井那面，往外 3 格 × 2 高）
        for (int d = 2; d <= 4; d++) {
            tops.add(origin.offset(dir, d).up(SPACE_HEIGHT));
        }
        int bad = 0;
        String firstBad = null;
        for (BlockPos pos : tops) {
            BlockState st = w.getBlockState(pos);
            if (st.isOf(Blocks.SAND) || st.isOf(Blocks.GRAVEL)) {
                bad++;
                String name = Registries.BLOCK.getId(st.getBlock()).toString();
                log("[古城飞行][y0补给] ⑤ 顶部坍塌风险 " + fmt(pos) + " 方块=" + name
                        + "（房间/走廊/垃圾通道上方；挖空后会塌）");
                if (firstBad == null) {
                    firstBad = fmt(pos) + " " + name;
                }
            }
        }
        if (bad > 0) {
            log("[古城飞行][y0补给] ⑤ 顶部坍塌风险（" + stage + "）：检查 " + tops.size() + " 格里有 "
                    + bad + " 格是沙子/沙砾（第一处：" + firstBad + "）→ 这个候选不合格，继续下挖选更低 y");
            return false;
        }
        log("[古城飞行][y0补给] ⑤ 顶部检查（" + stage + "）：房间/连接走廊/垃圾通道上方 "
                + tops.size() + " 格没有沙子/沙砾");
        return true;
    }

    /**
     * ★2.3.41 ①：竖井列 → 房间近边那段**连接走廊**是否可行。
     *
     * <p>几何：房间以 {@code base + dir*d} 为正中，近边在 {@code dir*(d-1)} → 缺口列是
     * {@code dir*1 .. dir*(d-2)}（d=2 时没有缺口，房间近边紧贴竖井列，挖通即连通）。
     * 每列要求：① 两格高都能挖；② **脚下是完整实心**（否则走不过去/会掉下去）→ 任何一条不满足就判不合格。
     * 走廊列记进 {@link #digConnectorBases}（{@link #buildDigTargets} 会把它一起挖）。
     */
    private boolean connectorOk(MinecraftClient client, BlockPos base, Direction dir, int d, String stage) {
        World w = client.world;
        if (w == null) {
            return false;
        }
        int gap = d - 2;
        List<BlockPos> cols = new ArrayList<>();
        for (int k = 1; k <= gap; k++) {
            BlockPos col = base.offset(dir, k).toImmutable();
            if (!flatSupport(w, col.down())) {
                log("[古城飞行][y0补给] ① " + stage + "：连接走廊第 " + k + " 列 " + fmt(col) + " 的脚下 "
                        + fmt(col.down()) + " 不是完整实心（走过去会掉）→ 这个候选不合格");
                return false;
            }
            for (int dy = 0; dy < SPACE_HEIGHT; dy++) {
                BlockPos pos = col.up(dy);
                String why = notDiggableReason(w, pos);
                if (why != null) {
                    log("[古城飞行][y0补给] ① " + stage + "：连接走廊第 " + k + " 列 " + fmt(pos)
                            + " 不可挖（" + why + "）→ 这个候选不合格");
                    return false;
                }
            }
            cols.add(col);
        }
        if (gap > 0) {
            log("[古城飞行][y0补给] ① " + stage + "：竖井 → 房间的连接走廊 " + gap + " 列"
                    + "（" + fmt(base.offset(dir, 1)) + " … " + fmt(base.offset(dir, gap))
                    + "）可挖且脚下实心");
        } else {
            log("[古城飞行][y0补给] ① " + stage + "：偏移 " + d + " 格 → 房间近边紧贴竖井列，挖通即连通（无需连接走廊）");
        }
        digConnectorBases.clear();
        digConnectorBases.addAll(cols);
        return true;
    }

    /**
     * 选末影箱的**支撑块**：★① 底面 9 格已由 {@link #checkFloorNine} 验证为完整实心 → **固定取正方格**
     * （= 基准格脚下那一块），末影箱落在它上方。
     *
     * <p>（2.3.40 之前这里是「3×3 里第一块完整实心的格，中心优先」的兜底扫描；现在底面 9 格必须全部合格，
     * 兜底扫描已无意义 —— 中心不合格就说明底面不合格，那时应当换点/放弃而不是把末影箱挪到角落。）
     *
     * <p>★2.6.79（用户 2026-10-14 原话："谁让你改放四个角的！"）：
     * **2.6.78 那版把末影箱挪到「离竖井最远的角」是我自己编的，用户只说了"不放在房间中心"，
     * 没说放哪 —— 撤掉，恢复原样取正中。用户已要求另说怎么做，等他给位置再改。**
     */
    private boolean chooseEcSupport(MinecraftClient client) {
        World w = client.world;
        if (w == null || digOrigin == null) {
            return false;
        }
        BlockPos center = digOrigin.down();      // 3×3 地板的正中（= 触发那一刻玩家脚下那一块）
        if (!flatSupport(w, center)) {
            log("[古城飞行][y0补给] 正中地板 " + fmt(center) + " 不是完整实心方块（isSolidBlock/isFullCube）→ 本次不补给，继续上挖");
            return false;
        }
        if (!isOpen(client, center.up())) {
            log("[古城飞行][y0补给] 末影箱目标格 " + fmt(center.up()) + " 不是空的（放不下末影箱）→ 本次不补给，继续上挖");
            return false;
        }
        ecSupport = center.toImmutable();
        return true;
    }

    // ====================================================================
    // ★2.3.40 ② 按目标方块选工具（用户：不许死板用镐）
    // ====================================================================

    /**
     * ★② 工具选择表（判据＝原版「哪种工具挖这个方块」的方块标签，顺序即用户给的顺序）：
     * <ul>
     *   <li>{@code BlockTags.SHOVEL_MINEABLE}（土/草/沙/砂砾/黏土/雪…）→ 锹 {@link SlotUtil#ensureShovelSlot1}；</li>
     *   <li>{@code BlockTags.AXE_MINEABLE}（原木/木板/木制方块…）→ 斧（用同一套 {@link SlotUtil#ensureHolding} 换到主手）；</li>
     *   <li>{@code BlockTags.PICKAXE_MINEABLE}（石头/深板岩/矿物…）→ 镐 {@link SlotUtil#ensurePickaxeSlot1}；</li>
     *   <li>都不匹配 → {@link DigTool#FALLBACK}（退回空手/镐，并在日志里说明）。</li>
     * </ul>
     */
    private static DigTool toolFor(BlockState st) {
        if (st.isIn(BlockTags.SHOVEL_MINEABLE)) return DigTool.SHOVEL;
        if (st.isIn(BlockTags.AXE_MINEABLE))   return DigTool.AXE;
        if (st.isIn(BlockTags.PICKAXE_MINEABLE)) return DigTool.PICKAXE;
        return DigTool.FALLBACK;
    }

    /** ★② 主手当前拿着的工具种类（用于「已经拿对了就别再换槽」）。 */
    private static DigTool heldTool(ClientPlayerEntity p) {
        ItemStack m = p.getMainHandStack();
        if (m.isEmpty()) return DigTool.FALLBACK;
        if (m.isIn(ItemTags.SHOVELS)) return DigTool.SHOVEL;
        if (m.isIn(ItemTags.AXES))    return DigTool.AXE;
        if (m.isIn(ItemTags.PICKAXES)) return DigTool.PICKAXE;
        return DigTool.FALLBACK;
    }

    /** ★② 背包里有没有该种类的工具（只用于「没有合适工具」那条日志的准确性）。 */
    private static boolean hasToolItem(ClientPlayerEntity p, DigTool kind) {
        var inv = p.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack s = inv.getStack(i);
            if (s.isEmpty()) continue;
            if (kind == DigTool.SHOVEL && s.isIn(ItemTags.SHOVELS)) return true;
            if (kind == DigTool.AXE && s.isIn(ItemTags.AXES)) return true;
            if (kind == DigTool.PICKAXE && s.isIn(ItemTags.PICKAXES)) return true;
        }
        return false;
    }

    /**
     * ★②/★2.3.42 按工具标签把工具换到主手：**扫描时跳过快捷栏第 1 格**（那是镐位），
     * 换手走同一套 {@link SlotUtil#ensureHolding}（不另造换槽系统），但换手前先用
     * {@link #ensureWorkSlotSelected} 把选中槽挪离第 1 格 —— 于是物品只会落到 1~8 格或背包槽。
     *
     * <p>（原来斧走本方法、铲走 {@link SlotUtil#ensureShovelSlot1}；★2.3.42 起**铲也走本方法**，
     * 因为 ensureShovelSlot1 语义是"把铲锁进第 1 格"（SlotUtil.java:218-220），
     * 会直接把第 1 格的镐子 SWAP 进背包 —— 正是用户报的"镐子被换到背包里"。）
     */
    private boolean holdToolByTag(MinecraftClient client, ClientPlayerEntity p, net.minecraft.registry.tag.TagKey<Item> tag) {
        var inv = p.getInventory();
        for (int i = 1; i < inv.size(); i++) {   // ★2.3.42：从 1 开始，跳过第 1 格（镐位）
            ItemStack s = inv.getStack(i);
            if (!s.isEmpty() && s.isIn(tag)) {
                ensureWorkSlotSelected(client, p);
                return SlotUtil.ensureHolding(client, p, s.getItem());
            }
        }
        ItemStack s0 = inv.getStack(0);
        if (!s0.isEmpty() && s0.isIn(tag)) {
            // 退化：这种工具只在第 1 格里有（正常不会——第 1 格是镐）。此时 ensureHolding 只会
            // 「选中」第 1 格，不会 SWAP 任何槽，所以第 1 格不被顶掉。
            return SlotUtil.ensureHolding(client, p, s0.getItem());
        }
        return false;
    }

    /**
     * ★② 给「当前正在挖的这一格」准备好最优工具（挖完不必强行换回；补给链结束有整体复原）。
     * 已经拿着合适的工具时什么都不发（避免每 tick 重复换槽包）。
     * 没有任何合适工具时才退回镐/空手，并打日志说明（同一句话不重复刷屏）。
     *
     * <p><b>★2.3.42（用户要求 1/2）</b>：挖掘换手一律**避开快捷栏第 1 格**——
     *   <ul>
     *     <li>铲/斧 → {@link #holdToolByTag}（不再用 {@code ensureShovelSlot1}：那是"把铲锁进第 1 格"）；</li>
     *     <li>镐 → 第 1 格已经是镐时用 {@code ensurePickaxeSlot1}（它只"选中"第 1 格、一个槽都不动）；
     *         第 1 格不是镐时**改用** {@link #holdToolByTag}，绝不把第 1 格里的东西顶进背包。</li>
     *   </ul>
     */
    /**
     * ★② 给「当前正在挖的这一格」准备好最优工具（挖完不必强行换回；补给链结束有整体复原）。
     *
     * <p><b>★2.6.90（用户 2026-10-20："挖泥土的时候发的是铲子的包，但物品栏内选中的是盔甲，挖不了"）</b>：
     * 本方法现在返回「**现在能不能挖**」。换手是网络事务，旧写法发出去就当成功、调用方照挖 ——
     * 界面开着那一刻点击会被客户端整段丢掉（本局实跑 76 次 "Ignoring click in mismatching container"），
     * 于是手里还是原来那件（盔甲），挖掘却照常进行：包一直在发、方块一直不掉。
     * 现在：手上真拿到这类工具才返回 true；换手在等确认 / 界面开着 → 返回 false，调用方这一拍不挖。
     * 背包里根本没有这类工具时才按原样退回镐/空手（那是有意的兜底，不是"没换上"）。
     */
    private boolean ensureDigTool(MinecraftClient client, ClientPlayerEntity p, BlockPos target) {
        World w = client.world;
        if (w == null || target == null) {
            return true;
        }
        BlockState st = w.getBlockState(target);
        String block = Registries.BLOCK.getId(st.getBlock()).toString();
        DigTool want = toolFor(st);
        if (want != DigTool.FALLBACK && heldTool(p) == want) {
            digToolWait = 0;
            logDigToolOnce("[古城飞行][y0补给] ② 挖掘工具：" + block + " → " + want + "（手里已经是它，不换槽）");
            return true;
        }
        if (want == DigTool.FALLBACK) {
            logDigToolOnce("[古城飞行][y0补给] ② 挖掘工具：" + block
                    + " → 该方块没有对应的最优工具表项 → 用现有的继续挖");
            return true;
        }
        if (!hasToolItem(p, want)) {
            boolean pick = holdPickaxeAvoidingSlot0(client, p);
            logDigToolOnce("[古城飞行][y0补给] ② 挖掘工具：" + block + " → 需要 " + want
                    + "，但背包里没有这种工具 → 退回" + (pick ? "镐" : "空手") + "继续挖（按方块选工具退化为兜底）");
            return true;
        }
        // ★2.6.90：界面开着时换手包会被客户端丢弃（点击的界面编号和当前打开的界面对不上）。
        //   反正原版开着界面也挖不动，这里就一拍不挖，等界面关掉。
        if (p.currentScreenHandler != p.playerScreenHandler) {
            digToolWait = 0;
            logDigToolOnce("[古城飞行][y0补给] ② 挖掘工具：" + block + " → 需要 " + want
                    + "，但界面还开着（" + p.currentScreenHandler.getClass().getSimpleName()
                    + "）→ 换手包会被丢，先不挖，等界面关掉");
            return false;
        }
        if (digToolWait > 0) {
            digToolWait--;
            return false;
        }
        boolean ok;
        switch (want) {
            case SHOVEL -> ok = holdToolByTag(client, p, ItemTags.SHOVELS);
            case AXE -> ok = holdToolByTag(client, p, ItemTags.AXES);
            case PICKAXE -> ok = holdPickaxeAvoidingSlot0(client, p);
            default -> ok = false;
        }
        if (!ok) {
            // 工具明明在背包里却没换成功（常见：正在进食，切换被让位）→ 先不挖，下一拍再试。
            logDigToolOnce("[古城飞行][y0补给] ② 挖掘工具：" + block + " → 需要 " + want
                    + "，换槽未生效（可能在进食中）→ 先不挖，下一拍再试");
            digToolWait = 5;
            return false;
        }
        logDigToolOnce("[古城飞行][y0补给] ② 挖掘工具：" + block + " → " + want
                + (want == DigTool.PICKAXE ? "（镐锁在第 1 格，只选中它）" : "（换到 1~8 格的主手，不碰第 1 格）"));
        if (heldTool(p) == want) {
            digToolWait = 0;
            return true;
        }
        // 交换发出去了，手上这一刻还是旧物品 → 等 5 拍让服务端确认；这 5 拍不挖，
        // 也不要同一拍再发第二次交换（两次交换 = 把刚换过去的又换回来）。
        digToolWait = 5;
        return false;
    }

    /** ★2.6.90：换手后"等服务端确认"的拍数（见 ensureDigTool）。 */
    private int digToolWait = 0;

    /**
     * ★2.3.42：把镐换到主手，**绝不顶掉快捷栏第 1 格**。
     * 第 1 格已经是镐 → 走既有 {@link SlotUtil#ensurePickaxeSlot1}（best==0：只选中第 1 格，无任何 SWAP）；
     * 否则 → 避开第 1 格换手（{@link #holdToolByTag}）。
     */
    private boolean holdPickaxeAvoidingSlot0(MinecraftClient client, ClientPlayerEntity p) {
        if (p.getInventory().getStack(0).isIn(ItemTags.PICKAXES)) {
            return SlotUtil.ensurePickaxeSlot1(client, p);
        }
        return holdToolByTag(client, p, ItemTags.PICKAXES);
    }

    /** ★② 工具选择日志去重：同一句话（同方块同工具）只打一次，避免每 tick 刷屏（铁律 4 仍满足：判据有日志）。 */
    private void logDigToolOnce(String msg) {
        if (msg.equals(lastDigToolLog)) {
            return;
        }
        lastDigToolLog = msg;
        log(msg);
    }

    /** 完整实心、非流体（末影箱放它上面不会歪）。 */
    private boolean flatSupport(World w, BlockPos b) {
        BlockState st = w.getBlockState(b);
        if (st.isAir() || !st.getFluidState().isEmpty()) {
            return false;
        }
        return st.isSolidBlock(w, b) && st.isFullCube(w, b);
    }

    /** 该格是否已经「空到能放东西/能站人」（空气、无流体、无碰撞箱）。 */
    private boolean isOpen(MinecraftClient client, BlockPos pos) {
        World w = client.world;
        if (w == null) {
            return false;
        }
        BlockState st = w.getBlockState(pos);
        if (st.isAir() || !st.getFluidState().isEmpty()) {
            return true;
        }
        return st.getCollisionShape(w, pos).isEmpty();
    }

    /**
     * 空间挖好后 → 放置前的就位。
     *
     * <p>★2.3.41 ①：房间是从**侧壁**掏出来的，所以挖完时玩家一定还在竖井里（房间近边离竖井 ≥1 格），
     * 因此这里先让男中音把人**走进房间里的一格**（沿用既有的 RELOCATE 相位 + {@link #ensurePathTo}），
     * 再让 ContainerAccess 在房间正中放末影箱。玩家已经在房间内可站格上时跳过（沿用原「让开 → 精确就位」语义）。
     */
    private void startPlaceSequence(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (ecSupport == null) {
            abort(client, "补给区域中心丢失");
            return;
        }
        if (isRoomStandCell(p.getBlockPos())) {
            standSpot = p.getBlockPos();
            log("[古城飞行][y0补给] 玩家已在房间内可站格 " + fmt(standSpot) + " → 直接在房间正中放末影箱");
            phase = Phase.PLACE_EC;
            phaseTimer = 0;
            return;
        }
        BlockPos st = nearestRoomStandCell(client, p);
        if (st == null) {
            log("[古城飞行][y0补给] 房间 3×3 里没有一格「脚下实心 + 身体两格空」的站位 → 本次不补给，继续上挖");
            abort(client, "房间 3×3 里没有可站的一格");
            return;
        }
        relocate = st;
        standSpot = st;
        cancelPathing();
        releaseMoveKeys(client);
        pathTo(client, relocate);
        phase = Phase.RELOCATE;
        phaseTimer = 0;
        chat("§e[古城飞行][y0补给] 房间在侧壁 " + dirName(digDir) + " 偏移 " + digOffset + " 格（正中 "
                + fmt(digOrigin) + "）→ 先从竖井 " + fmt(p.getBlockPos()) + " 走进房间内 " + fmt(st) + " 再放置末影箱。");
        log("[古城飞行][y0补给] 房间挖好：方向=" + dirName(digDir) + " 偏移=" + digOffset + " 格，房间正中="
                + fmt(digOrigin) + "；玩家在竖井 " + fmt(p.getBlockPos()) + " → 男中音寻路走进房间内 "
                + fmt(st) + " 后放置");
    }

    /** ★2.3.41 ①：这一格是不是「房间里可站的一格」（房间 3×3 的 8 个环格之一；正中那格是末影箱目标格，不算）。 */
    private boolean isRoomStandCell(BlockPos pos) {
        if (digOrigin == null || pos == null) {
            return false;
        }
        if (pos.getY() != digOrigin.getY()) {
            return false;
        }
        int dx = pos.getX() - digOrigin.getX();
        int dz = pos.getZ() - digOrigin.getZ();
        if (Math.abs(dx) > SPACE_RADIUS || Math.abs(dz) > SPACE_RADIUS) {
            return false;
        }
        return dx != 0 || dz != 0;
    }

    /** ★2.3.41 ①：房间 3×3 的 8 个环格里「能站人」且离玩家最近的一格；找不到返回 null。 */
    private BlockPos nearestRoomStandCell(MinecraftClient client, ClientPlayerEntity p) {
        if (digOrigin == null) {
            return null;
        }
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -SPACE_RADIUS; dx <= SPACE_RADIUS; dx++) {
            for (int dz = -SPACE_RADIUS; dz <= SPACE_RADIUS; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                BlockPos c = digOrigin.add(dx, 0, dz);
                if (!canStandAt(client, c)) {
                    continue;
                }
                double d = c.getSquaredDistance(p.getBlockPos());
                if (d < bestD) {
                    bestD = d;
                    best = c.toImmutable();
                }
            }
        }
        return best;
    }

    /** 在支撑块周围的 8 格里，选玩家可站、且离玩家最近的一格；找不到返回 null。 */
    private BlockPos findStandPosNearCenter(MinecraftClient client, ClientPlayerEntity p, BlockPos center) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                BlockPos stand = center.add(dx, 0, dz).up();
                if (canStandAt(client, stand)) {
                    double d = stand.getSquaredDistance(p.getBlockPos());
                    if (d < bestD) {
                        bestD = d;
                        best = stand;
                    }
                }
            }
        }
        return best == null ? null : best.toImmutable();
    }

    /** 该点能否站人：脚下实心、身体所占两格不是实心方块（照搬 AutoVault 的 canStandAt）。 */
    private boolean canStandAt(MinecraftClient client, BlockPos pos) {
        World w = client.world;
        if (w == null) {
            return false;
        }
        return !w.getBlockState(pos).isSolidBlock(w, pos)
                && !w.getBlockState(pos.up()).isSolidBlock(w, pos.up())
                && w.getBlockState(pos.down()).isSolidBlock(w, pos.down());
    }

    // ====================================================================
    // 前往就位 / 放置末影箱（用户要求 b）
    // ====================================================================

    private void doRelocate(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (relocate == null) {
            phase = Phase.PLACE_EC;
            phaseTimer = 0;
            return;
        }
        if (p.getBlockPos().equals(relocate)) {
            relocate = null;
            cancelPathing();
            releaseMoveKeys(client);
            phase = Phase.PLACE_EC;
            phaseTimer = 0;
            log("[古城飞行][y0补给] 已就位（" + fmt(p.getBlockPos()) + "，在房间内），开始放末影箱");
            return;
        }
        phaseTimer++;
        if (phaseTimer > RELOCATE_TIMEOUT && !isBaritoneBusy()) {
            log("[古城飞行][y0补给] 走进房间就位超时（" + (RELOCATE_TIMEOUT / 20) + " 秒）→ 本次不补给，继续上挖");
            abort(client, "走进房间就位超时");
            return;
        }
        ensurePathTo(client, relocate);
    }

    /** 照搬自动宝库 {@code doSupplyPlaceEc}：只放置（placeOnly），末影箱落在中心支撑块上方。 */
    private void doPlaceEc(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (ecSupport == null) {
            abort(client, "补给区域中心丢失");
            return;
        }
        // ★2.3.42（用户要求 1/2）：换手持末影箱之前，先保证选中槽不是第 1 格 ——
        //   ContainerAccess.doHold() 用的是 SlotUtil.ensureHolding，它把末影箱 SWAP 到**当前选中槽**；
        //   选中槽若还是第 1 格，第 1 格的镐子就被顶进背包（用户实测现象）。
        //   只在 HOLD 阶段动手：一旦进入 PLACE/AIM，主手物品就是即将放下的末影箱，绝不能再切槽。
        if (placeEc == null || placeEc.phase() == ContainerAccess.Phase.HOLD) {
            ensureWorkSlotSelected(client, p);
        }
        if (placeEc == null) {
            // 占位保护：目标格 = ecSupport.up()；玩家还站在上面就先让开（极少见，正常已在 RELOCATE 处理）。
            if (p.getBlockPos().equals(ecSupport.up())) {
                BlockPos st = findStandPosNearCenter(client, p, ecSupport);
                if (st == null) {
                    abort(client, "末影箱目标格周围无空位可让开");
                    return;
                }
                relocate = st;
                standSpot = st;
                cancelPathing();
                releaseMoveKeys(client);
                pathTo(client, relocate);
                phase = Phase.RELOCATE;
                phaseTimer = 0;
                return;
            }
            placeEc = new ContainerAccess(client);
            placeEc.begin(
                    (java.util.function.Predicate<ItemStack>) s -> s.isOf(Items.ENDER_CHEST),
                    (ContainerAccess.Operator) (handler, cur) -> true, "末影箱", true, false, ecSupport);
        }
        placeEc.tick();
        if (placeEc.isFail()) {
            log("[古城飞行][y0补给] 末影箱放置失败：" + placeEc.failMessage() + " → 本次不补给，继续上挖");
            placeEc = null;
            abort(client, "末影箱放置失败");
            return;
        }
        if (placeEc.isDone()) {
            ecPlacedByUs = placeEc.placedPos() != null ? placeEc.placedPos() : ecSupport.up();
            placeEc = null;
            chat("§a[古城飞行][y0补给] 末影箱已放在 3×3 空间正中 " + fmt(ecPlacedByUs) + "，开始装盒 / 取物 / 修补。");
            log("[古城飞行][y0补给] 末影箱就位=" + fmt(ecPlacedByUs) + " → 交给 CitySupplyPack（步骤 PACK→DROP→KEY→图腾→烟花→修补）");
            phase = Phase.PACK;
            phaseTimer = 0;
        }
    }

    // ====================================================================
    // 装盒 / 丢弃 / 补给（引擎层 CitySupplyPack）
    // ====================================================================

    private void doPack(MinecraftClient client) {
        // 引擎层进入「跑远丢弃」步骤 → 本层编排移动（照搬自动宝库的 SUPPLY_PACK → SUPPLY_DROP 切换）
        if (pack.isDropping()) {
            phase = Phase.DROP;
            phaseTimer = 0;
            return;
        }
        CitySupplyPack.Status s = pack.tick(client);
        if (s == CitySupplyPack.Status.BUSY) {
            // 界面开着且长时间毫无物品变动 → 强关（照搬自动宝库的 5s 判定；正常搬运时不打断）
            if (client.currentScreen != null) {
                int h = screenProgressHash(client);
                if (h != screenProgressHash) {
                    screenProgressHash = h;
                    screenOpenTicks = 0;
                } else if (++screenOpenTicks > SCREEN_NO_PROGRESS_TICKS) {
                    screenOpenTicks = 0;
                    screenProgressHash = 0;
                    chat("§c[古城飞行][y0补给] 容器界面 5s 内无任何物品变动（疑似卡死），强制关闭界面继续。");
                    closeScreen(client);
                }
            } else {
                screenOpenTicks = 0;
                screenProgressHash = 0;
            }
            return;
        }
        screenOpenTicks = 0;
        screenProgressHash = 0;
        if (s == CitySupplyPack.Status.STOP) {
            String why = pack.lastFailMessage();
            String missing = pack.missingSummary();
            HudStatus.fail(missing.isEmpty() ? "补给停止：" + (why == null || why.isEmpty() ? "未知" : why)
                : "补给停止，未补足：" + missing);
            chat("§c[古城飞行][y0补给] 补给/打包触发停止条件：" + (why == null || why.isEmpty() ? "未知" : why)
                    + " → 收回末影箱/归还盒子后继续后续环节（软跳过，不硬停）。");
            lastReason = "引擎层软跳过：" + (why == null ? "未知" : why);
            phase = Phase.STASH;
            phaseTimer = 0;
            return;
        }
        // DONE：装盒 + 取物 + 修补全部跑完（引擎层 FINISH 已还盒并挖回它认识的末影箱）
        declutterInventory(client);
        if (pack.isIncomplete()) {
            String missing = pack.missingSummary();
            HudStatus.fail(missing.isEmpty() ? "补给未补足（详见日志）" : "未补足：" + missing);
            chat("§c[古城飞行][y0补给] 本轮补给存在无法补足的物资：" + missing + "（其余环节已完成）。");
        }
        // ★顺序照搬自动宝库：PACK 完成 → SUPPLY_STASH（还盒/收回末影箱的双保险）→ SUPPLY_OFFHAND（副手图腾）→ 复原
        phase = Phase.STASH;
        phaseTimer = 0;
    }

    /**
     * ★2.3.129（用户 2026-09-30 原话："不要什么 找不到 ≥8/≥4 格丢弃点了，可能找到吗？有点脑子行不行，
     * **直接丢**。"）：删掉整段「找远离点 → 找不到就清障挖洞」—— 在自挖石室里根本不存在"远离点"
     * （四周都是实心岩），原来那套"≥8 → ≥4 → 清障挖一圈"必然走到挖墙那一档，把石室的密闭性挖坏。
     *
     * <p>★2.6.67（用户 2026-10-13："在房间与竖井相对的那一面墙壁上，挖掘一个长度为三格的，宽一个，
     * 高两格的通道，将垃圾丢在通道尽头。丢完垃圾走出来完成补给。"）：
     * 现在**先走到通道尽头再丢**（{@code trashTunnelEnd} 有值时）；通道没挖成才退回"就地直接丢"。
     */
    private void doAway(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        cancelPathing();
        releaseMoveKeys(client);
        if (trashTunnelEnd == null || p == null) {
            log("[古城飞行][y0补给] 就地直接丢弃废弃物（没有可踩的垃圾通道尽头）");
            phase = Phase.DISCARD;
            phaseTimer = 0;
            return;
        }
        phaseTimer++;
        if (phaseTimer > 2 && p.getBlockPos().equals(trashTunnelEnd)) {
            cancelPathing();
            releaseMoveKeys(client);
            faceTrashTunnelEnd(client);   // ★2.6.73：到位先面朝通道尽头
            log("[古城飞行][y0补给] ★2.6.67 已走到垃圾通道尽头 " + fmt(trashTunnelEnd)
                    + "（已面朝通道尽头）→ 开始丢弃");
            phase = Phase.DISCARD;
            phaseTimer = 0;
            return;
        }
        if (phaseTimer > TRASH_WALK_TIMEOUT) {
            log("[古城飞行][y0补给] ★2.6.67 走不到垃圾通道尽头 " + fmt(trashTunnelEnd) + "（"
                    + (TRASH_WALK_TIMEOUT / 20) + " 秒）→ 就地丢，继续补给");
            phase = Phase.DISCARD;
            phaseTimer = 0;
            return;
        }
        ensurePathTo(client, trashTunnelEnd);
    }

    /**
     * ★2.6.67（用户 2026-10-13 原话）：房间挖好后，在**房间与竖井相对的那面墙**上挖一条
     * **长 3 格、宽 1 格、高 2 格**的通道，垃圾丢在通道尽头。
 *
 * <p>朝向：房间正中的外侧（{@code digOrigin.offset(digDir, 2/3/4)}），也就是**背对竖井**那一面。
 * 宽度取房间正中那一列（不进深也不挪位），高度沿用房间的两格。
 */
    private void startTrashTunnel(MinecraftClient client) {
        trashTunnelTargets.clear();
        trashTunnelGivenUp.clear();
        trashTunnelCur = null;
        trashTunnelCurTicks = 0;
        trashTunnelWalkGoal = null;
        trashTunnelWalkTicks = 0;
        trashTunnelEnd = null;
        if (digDir != null) {
            // 从远墙（第 2 格）往外 3 格；每格先脚下那层、再上面那层。
            for (int d = 2; d <= 4; d++) {
                BlockPos base = digOrigin.offset(digDir, d);
                for (int dy = 0; dy < SPACE_HEIGHT; dy++) {
                    BlockPos pos = base.up(dy);
                    if (!isOpen(client, pos)) trashTunnelTargets.add(pos);
                }
            }
        }
        if (digDir == null) {
            log("[古城飞行][y0补给] ★2.6.251 垃圾通道：没有方向（异常）→ 只能就地丢（唯一兜底）");
            phase = Phase.DISCARD;
            phaseTimer = 0;
            return;
        }
        if (trashTunnelTargets.isEmpty()) {
            // ★2.6.251（用户 2026-11-04）：**通道已经通了也必须走到尽头再丢，不许在房间里丢。**
            //   房间里丢下的垃圾会被后续取物反复吸回、占格，这正是"背包满 → 取盒失败 → 缺项"的源头。
            trashTunnelEnd = deepestSolidFloorCell(client);
            if (trashTunnelEnd == null) {
                log("[古城飞行][y0补给] ★2.6.251 通道已通但算不出可站尽头格 → 退回就地丢（无法走到尽头）");
                startTrashDiscardSequence(client);
                return;
            }
            chat("§e[古城飞行][y0补给] ★2.6.251 垃圾通道已通（无需挖）→ 先走到尽头 " + fmt(trashTunnelEnd)
                    + " 再一次性丢完，房间里不留垃圾");
            phase = Phase.TRASH_WALK;
            phaseTimer = 0;
            return;
        }
        chat("§e[古城飞行][y0补给] ★2.6.67 在房间背对竖井的 " + dirName(digDir) + " 面墙上挖垃圾通道：长 3 格 × 宽 1 格 × 高 "
                + SPACE_HEIGHT + " 格（待挖 " + trashTunnelTargets.size() + " 格）→ 垃圾丢在通道尽头。");
        log("[古城飞行][y0补给] ★2.6.67 垃圾通道：方向=" + dirName(digDir) + "，从 " + fmt(digOrigin.offset(digDir, 2))
                + " 往外 3 格，待挖 " + trashTunnelTargets.size() + " 格");
        phase = Phase.DIG_TRASH;
        phaseTimer = 0;
    }

    /**
     * ★2.6.72（用户 2026-10-13 原话："为什么垃圾通道拉回严重，为什么没有挖完丢完就放置末影箱？
     *   我说的很清楚吧，**先挖通道丢垃圾，再走出来补给**，为什么不听我的指令？"）：
     * 通道一挖完**立刻**走到尽头丢垃圾 → 走回房间 → 这时才放末影箱、才进补给。
     *
     * <p>2.6.71 实跑 22:39:34–22:39:47 的问题正是顺序错了：
     * <pre>22:39:34 垃圾通道：待挖 6 格
     * 22:39:38 垃圾通道挖好，垃圾丢点 = -470776,-1,-141217
     * 22:39:40 末影箱已放在 3×3 空间正中 -470780,-1,-141217   ← 末影箱先放了
     * 22:39:47 ★2.6.67 走不到垃圾通道尽头 -470776,-1,-141217（6 秒）→ 就地丢</pre>
     * 末影箱放在房间正中，正好挡在房间与通道之间，1 格宽的通道又拉回严重，6 秒走不到 → 退回原地丢。
     * 现在**垃圾先丢、末影箱后放**：丢垃圾时通道里没有任何箱子挡路。
     */
    private void startTrashDiscardSequence(MinecraftClient client) {
        if (trashTunnelEnd == null) {
            log("[古城飞行][y0补给] ★2.6.72 没有可踩的垃圾通道尽头 → 原地丢一次，然后照旧补给");
            phase = Phase.AWAY;      // 复用原来的"就地丢"路径（AWAY 会在 trashTunnelEnd==null 时直接进 DISCARD）
            phaseTimer = 0;
            return;
        }
        chat("§e[古城飞行][y0补给] ★2.6.72 先走到垃圾通道尽头 " + fmt(trashTunnelEnd) + " 丢垃圾，"
                + "丢完走回房间**再**放末影箱补给（这一版起末影箱不再挡在通道前面）。");
        phase = Phase.TRASH_WALK;
        phaseTimer = 0;
    }

    /** ★2.6.72：走到垃圾通道尽头。 */
    private void doTrashWalk(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || trashTunnelEnd == null) {
            phase = Phase.PACK;
            phaseTimer = 0;
            return;
        }
        // ★2.6.72：走回房间要用的站位格这时还没算（startPlaceSequence 才算）→ 这里先算一次。
        if (standSpot == null) {
            standSpot = isRoomStandCell(p.getBlockPos()) ? p.getBlockPos()
                    : nearestRoomStandCell(client, p);
        }
        phaseTimer++;
        if (phaseTimer > 2 && p.getBlockPos().equals(trashTunnelEnd)) {
            cancelPathing();
            releaseMoveKeys(client);
            faceTrashTunnelEnd(client);   // ★2.6.73：到位先面朝通道尽头
            log("[古城飞行][y0补给] ★2.6.72 已走到垃圾通道尽头 " + fmt(trashTunnelEnd)
                    + "（已面朝通道尽头）→ 开始丢弃");
            phase = Phase.TRASH_DROP;
            phaseTimer = 0;
            return;
        }
        if (phaseTimer > TRASH_WALK_TIMEOUT) {
            log("[古城飞行][y0补给] ★2.6.72 走不到垃圾通道尽头 " + fmt(trashTunnelEnd) + "（"
                    + (TRASH_WALK_TIMEOUT / 20) + " 秒）→ 就地丢，继续补给");
            phase = Phase.AWAY;
            phaseTimer = 0;
            return;
        }
        ensurePathTo(client, trashTunnelEnd);
    }

    /**
     * ★2.6.73（用户 2026-10-13 原话："我要你**面朝通道尽头丢弃**。"）：
     * 站在通道尽头丢之前/丢的过程中，**把视角摆成面朝通道深处**（沿通道轴、朝里、低头）。
     *
     * <p>原先只在到位那一刻把朝向留在"走过来时的样子"，人可能背对通道或侧对着丢。
     * 这里每 tick 摆一次（`lookAt` 内部会同时把旋转包发给服务端），整段丢弃期间都保持面朝尽头。
     * 摆不出来（没有方向/没站在通道里）就原样不动，绝不乱转视角。
     */
    private void faceTrashTunnelEnd(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || digDir == null || digOrigin == null) return;
        BlockPos deep = digOrigin.offset(digDir, 4);
        double dx = (deep.getX() + 0.5) - p.getX();
        double dz = (deep.getZ() + 0.5) - p.getZ();
        if (Math.abs(dx) < 1.0E-4 && Math.abs(dz) < 1.0E-4) {
            lookAt(p, Vec3d.ofCenter(deep));     // 正站在尽头正上方：直接朝下看那一格
            return;
        }
        lookAt(p, Vec3d.ofCenter(deep));
    }

    /** ★2.6.72：在通道尽头把垃圾丢完（照旧用 `pack.discardTick` 分批丢）。 */
    private void doTrashDrop(MinecraftClient client) {
        // ★2.6.73：丢弃全程面朝通道尽头。
        faceTrashTunnelEnd(client);
        CitySupplyPack.Status s = pack.discardTick(client);
        if (s == CitySupplyPack.Status.BUSY) {
            return;
        }
        if (s == CitySupplyPack.Status.STOP) {
            chat("§c[古城飞行][y0补给] 丢弃废弃物品时出错：" + pack.lastFailMessage() + "（继续补给）。");
        } else {
            chat("§e[古城飞行][y0补给] 垃圾已在通道尽头丢完 → 走回房间，再放末影箱补给。");
            // ★2.6.112：只有**确认丢完**才告诉 CitySupplyPack 跳过它自己的 DROP；
            //   出错时留给它重试，避免垃圾没丢净却直接装盒。
            pack.advanceToPack();
        }
        phase = Phase.TRASH_BACK;
        phaseTimer = 0;
    }

    /** ★2.6.72：从通道尽头走回房间（末影箱还没放，通道里没有箱子挡路）。 */
    private void doTrashBack(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || standSpot == null) {
            startPlaceSequence(client);
            return;
        }
        phaseTimer++;
        if (phaseTimer > 2 && p.getBlockPos().equals(standSpot)) {
            cancelPathing();
            releaseMoveKeys(client);
            startPlaceSequence(client);
            return;
        }
        if (phaseTimer > TRASH_WALK_TIMEOUT) {
            log("[古城飞行][y0补给] ★2.6.72 走回房间超时（" + (TRASH_WALK_TIMEOUT / 20)
                    + " 秒，目标 " + fmt(standSpot) + "）→ 不再等，直接放末影箱");
            cancelPathing();
            releaseMoveKeys(client);
            startPlaceSequence(client);
            return;
        }
        ensurePathTo(client, standSpot);
    }

    /**
     * ★2.6.67：垃圾通道的挖掘段 —— 与挖房间**同一套**显式发包挖掘（{@code ensureDigTool} +
     * {@code releaseAttack} + {@code lookAt} + {@code updateBlockBreakingProgress}），
     * 不新造挖法。挖完/挖不动/超时就一律交给放末影箱，绝不卡住补给。
     */
    private void doDigTrashTunnel(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            startPlaceSequence(client);
            return;
        }
        phaseTimer++;
        if (phaseTimer > TRASH_DIG_MAX_TICKS) {
            log("[古城飞行][y0补给] ★2.6.67 垃圾通道挖了 " + (TRASH_DIG_MAX_TICKS / 20) + " 秒还没挖完（还剩 "
                    + trashTunnelTargets.size() + " 格）→ 不再挖");
            trashTunnelTargets.clear();
            // ★2.6.251（用户 2026-11-04）：超时也**不许在房间里丢** —— 能算出尽头格就走到尽头再丢。
            trashTunnelEnd = deepestSolidFloorCell(client);
            if (trashTunnelEnd == null) {
                log("[古城飞行][y0补给] ★2.6.251 超时且算不出可站尽头格 → 退回就地丢（无法走到尽头）");
            } else {
                chat("§e[古城飞行][y0补给] ★2.6.251 通道没挖完（超时）→ 仍先走到已有尽头 " + fmt(trashTunnelEnd)
                        + " 再丢，房间里不留垃圾");
            }
            startTrashDiscardSequence(client);
            return;
        }
        trashTunnelTargets.removeIf(pos -> isOpen(client, pos));
        if (trashTunnelTargets.isEmpty()) {
            releaseAttack(client);
            // 通道尽头 = 最深那一格；脚下必须实心（不然人会掉进洞里），不实心就往浅处退。
            trashTunnelEnd = deepestSolidFloorCell(client);
            chat("§a[古城飞行][y0补给] ★2.6.67 垃圾通道挖好，垃圾丢点 = " + fmt(trashTunnelEnd)
                    + "（先在这里把垃圾丢完，走回房间再放末影箱）。");
            log("[古城飞行][y0补给] ★2.6.67 垃圾通道完成，丢点=" + fmt(trashTunnelEnd)
                    + "，放弃过 " + trashTunnelGivenUp.size() + " 格，用时 " + phaseTimer + " tick");
            startTrashDiscardSequence(client);
            return;
        }
        BlockPos target = nearestTrashTunnelTarget(p);
        if (target == null) {
            return;
        }
        // 够不着 → 先走进已经挖开的那一格再继续（与挖房间时同一招）
        if (!withinDigReach(p, target)) {
            BlockPos step = deepestOpenTunnelCell(client);
            if (step != null && !step.equals(p.getBlockPos())) {
                releaseAttack(client);
                releaseMoveKeys(client);
                if (!step.equals(trashTunnelWalkGoal)) {
                    trashTunnelWalkGoal = step;
                    trashTunnelWalkTicks = 0;
                    cancelPathing();
                    log("[古城飞行][y0补给] ★2.6.67 待挖格 " + fmt(target) + " 超出可挖距离 → 先走进已挖开的通道 "
                            + fmt(step) + " 再继续挖");
                }
                ensurePathTo(client, step);
                if (++trashTunnelWalkTicks > TRASH_WALK_TIMEOUT) {
                    log("[古城飞行][y0补给] ★2.6.67 走进通道超时（" + (TRASH_WALK_TIMEOUT / 20)
                            + " 秒）→ 放弃挪动，落回逐格挖（够不着的会按超时记账跳过）");
                    trashTunnelWalkGoal = null;
                    trashTunnelWalkTicks = 0;
                }
                return;
            }
            trashTunnelWalkGoal = null;
            trashTunnelWalkTicks = 0;
        } else {
            trashTunnelWalkGoal = null;
            trashTunnelWalkTicks = 0;
        }
        if (!target.equals(trashTunnelCur)) {
            trashTunnelCur = target;
            trashTunnelCurTicks = 0;
        }
        trashTunnelCurTicks++;
        if (trashTunnelCurTicks > TRASH_BLOCK_TIMEOUT) {
            log("[古城飞行][y0补给] ★2.6.67 通道格 " + fmt(trashTunnelCur) + " 挖不动（超过 "
                    + (TRASH_BLOCK_TIMEOUT / 20) + " 秒）→ 跳过这一格");
            trashTunnelGivenUp.add(trashTunnelCur);
            trashTunnelTargets.remove(trashTunnelCur);
            trashTunnelCur = null;
            trashTunnelCurTicks = 0;
            return;
        }
        if (!ensureDigTool(client, p, trashTunnelCur)) return;   // ★2.6.90：工具没到手 → 这一拍不挖
        releaseMoveKeys(client);      // 站定再挖
        releaseAttack(client);
        lookAt(p, Vec3d.ofCenter(trashTunnelCur));
        Direction face = fuyi.modid.interaction.InteractionUtil.faceTowardPlayer(p, trashTunnelCur);
        client.interactionManager.updateBlockBreakingProgress(trashTunnelCur, face);
        p.swingHand(Hand.MAIN_HAND);
    }

    /** ★2.6.67：通道里离玩家最近、还没挖开的一格。 */
    private BlockPos nearestTrashTunnelTarget(ClientPlayerEntity p) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos pos : trashTunnelTargets) {
            double d = p.squaredDistanceTo(pos.toCenterPos());
            if (d < bestD) {
                bestD = d;
                best = pos;
            }
        }
        return best;
    }

    /** ★2.6.67：通道里已经挖开、且离竖井最远的一格（往里走的目标）。 */
    private BlockPos deepestOpenTunnelCell(MinecraftClient client) {
        if (digDir == null) return null;
        for (int d = 4; d >= 2; d--) {
            BlockPos base = digOrigin.offset(digDir, d);
            BlockPos cell = base;
            if (isOpen(client, cell) && isOpen(client, cell.up())) return cell;
        }
        return null;
    }

    /** ★2.6.67：通道尽头里**脚下实心**的那一格（最深优先；都不实心就 null → 原地丢）。 */
    private BlockPos deepestSolidFloorCell(MinecraftClient client) {
        if (digDir == null) return null;
        for (int d = 4; d >= 2; d--) {
            BlockPos base = digOrigin.offset(digDir, d);
            if (!isOpen(client, base) || !isOpen(client, base.up())) continue;
            if (isSolidTop(client, base.down())) return base;
        }
        return null;
    }

    /** ★2.6.67：脚下那一格能不能站人（要有碰撞顶面、且**不能**是流体）。 */
    private static boolean isSolidTop(MinecraftClient client, BlockPos below) {
        if (below == null || client.world == null) return false;
        var st = client.world.getBlockState(below);
        // ★2.6.68 修正：原来写的是 `&& !st.getFluidState().isEmpty()`（要求**有**流体），
        //   等于普通实地全被判成"不是实地" → deepestSolidFloorCell 永远返回 null
        //   → 2.6.67 实跑 22:14:19「垃圾通道挖好，垃圾丢点 = ?」→ 22:14:22「就地直接丢弃废弃物」，
        //   垃圾全丢在末影箱旁边，通道白挖（用户原话："垃圾不扔在通道尽头…导致完全无用"）。
        return !st.getCollisionShape(client.world, below).isEmpty()
                && st.getFluidState().isEmpty();
    }

    /** 分批次丢弃废弃物（照搬 AutoVault 的 doSupplyDiscard）。 */
    private void doDiscard(MinecraftClient client) {
        CitySupplyPack.Status s = pack.discardTick(client);
        if (s == CitySupplyPack.Status.BUSY) {
            return;
        }
        if (s == CitySupplyPack.Status.STOP) {
            chat("§c[古城飞行][y0补给] 丢弃废弃物品时出错：" + pack.lastFailMessage() + "（继续补给）。");
        } else {
            chat("§e[古城飞行][y0补给] 废弃物品已丢弃，已确认身上仅剩白名单物品，返回装盒打包。");
            // ★2.6.112：确认丢完才跳过 CitySupplyPack 自己的 DROP；出错时留它重试。
            pack.advanceToPack();
        }
        phase = Phase.RETURN;
        phaseTimer = 0;
    }

    /** 丢弃完毕后回到站位格，继续装盒取物。 */
    private void doReturn(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || standSpot == null) {
            phase = Phase.PACK;
            phaseTimer = 0;
            return;
        }
        phaseTimer++;
        if (phaseTimer <= 2) {
            return;   // 让 Baritone 先开始寻路
        }
        if (p.getBlockPos().equals(standSpot)) {
            cancelPathing();
            releaseMoveKeys(client);
            phase = Phase.PACK;
            phaseTimer = 0;
            return;
        }
        ensurePathTo(client, standSpot);
    }

    /** 收尾：把不死图腾换入副手（照搬 AutoVault 的 SUPPLY_OFFHAND）。完成后 → 复原物品栏 → 交回上挖。 */
    private void doOffhand(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            finish(client, true, lastReason);
            return;
        }
        if (p.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING)) {
            offhandSwapSent = false;
            finish(client, true, lastReason);
            return;
        }
        if (p.getInventory().count(Items.TOTEM_OF_UNDYING) == 0) {
            chat("§e[古城飞行][y0补给] 背包无不死图腾，跳过副手图腾（其余补给已完成）。");
            finish(client, true, lastReason);
            return;
        }
        if (client.currentScreen != null) {
            closeScreen(client);
            return;
        }
        // ★2.3.42（用户要求 1/2）：图腾换副手前先把选中槽挪离第 1 格 —— ensureOffHand 内部先
        //   ensureHolding（把图腾换到**当前选中槽**）再与副手 SWAP；选中槽=第 1 格时会把镐子顶进背包、
        //   并把副手原来的东西塞进第 1 格。现在图腾只会落到 1~8 格，副手旧物也只落到 1~8 格。
        ensureWorkSlotSelected(client, p);
        // 照搬 2.1.00 防抖：只发一次 SWAP，随后等本地同步判定
        if (!offhandSwapSent) {
            probeOffhand("补图腾：发包前（ensureOffHand 内部是「先换到选中槽、再与副手 SWAP」）", p);
            SlotUtil.ensureOffHand(client, p, Items.TOTEM_OF_UNDYING);
            probeOffhand("补图腾：发包后（同一 tick 内，服务端确认还没回来）", p);
            offhandSwapSent = true;
        }
        if (++phaseTimer > 40) {
            if (!p.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING)) {
                ensureWorkSlotSelected(client, p);
                SlotUtil.ensureOffHand(client, p, Items.TOTEM_OF_UNDYING);
                probeOffhand("补图腾：超时重发后", p);
                chat("§e[古城飞行][y0补给] 副手图腾换装超时，放行（请手动确认副手图腾）。");
            }
            offhandSwapSent = false;
            finish(client, true, lastReason);
        }
    }

    private boolean offhandSwapSent = false;

    /** ★2.6.89 探针：上一 tick 见到的副手内容（人话描述）。一变就打一行（见 {@link #watchOffhand}）。 */
    private String lastOffhandSeen = null;

    /** ★2.6.89 探针：副手内容的人话描述（物品 id×数量；空 = 空）。 */
    static String offhandDesc(ClientPlayerEntity p) {
        ItemStack s = (p == null) ? null : p.getOffHandStack();
        if (s == null || s.isEmpty()) {
            return "空";
        }
        return Registries.ITEM.getId(s.getItem()).getPath() + "×" + s.getCount();
    }

    /** ★2.6.89 探针：每 tick 盯副手，一变就记一行（相位 + 已跑秒数）。只在变化时打，不刷屏。 */
    private void watchOffhand(ClientPlayerEntity p) {
        String now = offhandDesc(p);
        if (lastOffhandSeen != null && !now.equals(lastOffhandSeen)) {
            log("[古城飞行][y0补给][副手探针] 副手变化：" + lastOffhandSeen + " → " + now
                    + "（相位=" + phase + "，已跑 " + (totalTimer / 20) + " 秒）");
        }
        lastOffhandSeen = now;
    }

    /**
     * ★2.6.89 探针（用户 2026-10-20："加副手探针"）：把「此刻副手/主手装了什么」写进日志文件 + 聊天栏。
     * 补给各步前后都会打一行（快照时 / 记下修补前的副手 / 修补还原副手前后 / 补图腾前后），
     * 用于坐实「副手的不死图腾到底被哪一步换成了镐子」。
     */
    public static void probeOffhand(String tag, ClientPlayerEntity p) {
        if (p == null) {
            return;
        }
        ItemStack main = p.getMainHandStack();
        String msg = "[古城飞行][y0补给][副手探针] " + tag
                + "：副手=" + offhandDesc(p)
                + "，主手=" + ((main == null || main.isEmpty())
                    ? "空" : Registries.ITEM.getId(main.getItem()).getPath() + "×" + main.getCount())
                + "，选中快捷栏=" + DV.of(McApi.class).getSelectedSlot(p.getInventory())
                + "，背包图腾=" + p.getInventory().count(Items.TOTEM_OF_UNDYING);
        System.out.println("[fuyi][" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "] " + msg);
        AutoVaultLogFile.log(msg);
        logFileLine(msg);
        // ★2.6.98（用户要求）：不再发聊天栏，只写日志文件（当前环节在右上角 HUD）。
    }

    // ====================================================================
    // ★2.3.42（用户："自动补给的时候，会出现将镐子换到背包里的情况，任何要使用的物品、要放置的物品，
    //   都换到除了第一格之外的格子防止干扰镐子"）
    //   —— 本层为「第 1 格（快捷栏 index 0）= 镐位」这条硬要求服务的三个状态量：
    //   ① {@link #slot0NotPickaxeWarned}：诊断告警去重（第 1 格不是镐时打一次，恢复成镐后复位）；
    //   ② {@link #lastWorkSlotLogged}：换工作槽的日志去重（同一目标槽不刷屏）。
    // ====================================================================
    /** ★2.3.42 诊断：已经打过「第 1 格现在不是镐」的告警（只在状态变化时打一次）。 */
    private boolean slot0NotPickaxeWarned = false;
    /** ★2.3.42：上一次「换到的工作槽」序号（同一句话不重复打）。 */
    private int lastWorkSlotLogged = -1;

    /** 收尾：还盒 + 收回末影箱（引擎层做，自己放的箱也要确保挖回）。完成后照搬自动宝库进「副手图腾」。 */
    private void doStash(MinecraftClient client) {
        phaseTimer++;
        if (phaseTimer > STASH_MAX_TICKS) {
            log("[古城飞行][y0补给] 收尾超时（" + (STASH_MAX_TICKS / 20) + " 秒）→ 结束收尾（遗留盒/末影箱请手动处理）。");
            finish(client, false, lastReason.isEmpty() ? "收尾超时" : lastReason + "；收尾超时");
            return;
        }
        if (pack.hasPlacedEnderChest()) {
            CitySupplyPack.Status s = pack.stashRemainingShulkers(client);
            if (s == CitySupplyPack.Status.BUSY) {
                return;
            }
            if (s == CitySupplyPack.Status.STOP) {
                chat("§e[古城飞行][y0补给] 收尾入库潜影盒失败（"
                        + (pack.lastFailMessage() == null || pack.lastFailMessage().isEmpty() ? "无末影箱可取用" : pack.lastFailMessage())
                        + "），继续后续流程（遗留盒请手动处理）。");
            }
            // 引擎层收尾里已经把「它认识的」末影箱挖回了 → 我方引用同步清掉
            ecPlacedByUs = null;
        }
        // 我方放置的末影箱若还在地上（引擎层没接管/提前退出）→ 自己挖回
        if (ecPlacedByUs != null && !ecRecoveryGivenUp) {
            if (client.world == null || client.world.getBlockState(ecPlacedByUs).isAir()) {
                ecPlacedByUs = null;   // 已经不在世上了
            } else {
                if (ecRecover == null) {
                    ecRecover = new ContainerAccess(client);
                    ecRecover.beginBreakAt(ecPlacedByUs, true, 12);
                    log("[古城飞行][y0补给] 自行收回我方放置的末影箱 " + fmt(ecPlacedByUs));
                }
                ecRecover.tick();
                if (ecRecover.isFail()) {
                    log("[古城飞行][y0补给] 末影箱收回失败：" + ecRecover.failMessage() + "（可能遗留，请手动拾取）");
                    ecRecover = null;
                    ecPlacedByUs = null;
                    ecRecoveryGivenUp = true;
                } else if (ecRecover.isDone()) {
                    ecRecover = null;
                    ecPlacedByUs = null;
                } else {
                    return;   // BUSY：继续等
                }
            }
        }
        if (aborting) {
            finish(client, false, lastReason);   // 中止支线：不再补副手图腾，直接复原交回上挖
            return;
        }
        offhandSwapSent = false;                 // 照搬自动宝库：进 OFFHAND 前复位防抖标记
        phase = Phase.OFFHAND;
        phaseTimer = 0;
    }

    /** 结束：复原物品栏（成功/失败都要）→ 交回上挖。 */
    private void finish(MinecraftClient client, boolean ok, String reason) {
        releaseAttack(client);
        releaseMoveKeys(client);
        cancelPathing();
        closeScreen(client);
        lastRoundOk = ok;                      // ★2.6.21：记下本轮成败（宿主据此决定"失败就关功能"）
        if (ok) {
            chat("§a[古城飞行][y0补给] 补给结束" + (reason == null || reason.isEmpty() ? "" : "（" + reason + "）")
                    + "，按快照复原物品栏后交回调用方（下挖段触发的就继续下挖）。");
        } else {
            chat("§c[古城飞行][y0补给] 补给未能完成" + (reason == null || reason.isEmpty() ? "" : "：" + reason)
                    + " → 按快照复原物品栏后交回调用方；**按用户口径：补给失败 = 关闭「古城飞行」**。");
        }
        phase = Phase.RESTORE;
        phaseTimer = 0;
    }

    /** 失败/超时统一出口：打日志 → 收尾（还盒 + 收回末影箱）→ 复原。 */
    private void abort(MinecraftClient client, String reason) {
        lastReason = reason;
        aborting = true;
        chat("§c[古城飞行][y0补给] 中止：" + reason + " → 收尾归还盒子并复原物品栏，然后继续上挖到地表。");
        log("[古城飞行][y0补给] 中止原因：" + reason + "（相位=" + phase + "，已跑 " + totalTimer + " tick）");
        releaseAttack(client);
        releaseMoveKeys(client);
        cancelPathing();
        closeScreen(client);
        phase = Phase.STASH;
        phaseTimer = 0;
    }

    /** 复原阶段：按快照逐槽复原（有容器界面就先关屏、下 tick 继续）。 */
    private void doRestore(MinecraftClient client) {
        if (client.currentScreen != null) {
            closeScreen(client);
        }
        restoreInvSnapshot(client);
        if (!invSnapshotTaken) {
            state = State.FINISHED;
            phase = Phase.DONE;
            log("[古城飞行][y0补给] 本轮补给结束（相位机停机）→ 交回出城上挖");
            return;
        }
        if (++phaseTimer > RESTORE_MAX_TICKS) {
            log("[古城飞行][y0补给] 物品栏复原超时（可能有容器界面残留）→ 放弃复原，交回上挖");
            invSnapshotTaken = false;
            state = State.FINISHED;
            phase = Phase.DONE;
        }
    }

    // ====================================================================
    // 物品栏快照 / 复原（★照搬自动宝库 2026-09-23 那套，逐槽 PICKUP 交换、绝不丢弃）
    // ====================================================================

    private void takeInvSnapshot(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return;
        }
        baselineItems.clear();
        var inv = p.getInventory();
        for (int i = 0; i < INV_SLOT_COUNT; i++) {
            ItemStack s = (i < inv.size()) ? inv.getStack(i) : ItemStack.EMPTY;
            invSnapshot[i] = (s == null || s.isEmpty()) ? ItemStack.EMPTY : s.copy();
            if (s != null && !s.isEmpty()) {
                baselineItems.add(s.getItem());
            }
        }
        snapshotSelected = DV.of(McApi.class).getSelectedSlot(inv);
        invSnapshotTaken = true;
        probeOffhand("补给前快照（这一刻的副手就是「原样」，快照里不含副手）", p);
        int n = 0;
        for (int i = 0; i < INV_SLOT_COUNT; i++) {
            if (!invSnapshot[i].isEmpty()) {
                n++;
            }
        }
        chat("§b[古城飞行][y0补给] 补给前物品栏快照：41 槽中 " + n + " 槽非空（选中快捷栏=" + snapshotSelected
                + "）→ 补给完成后逐槽复原到一模一样。");
        AutoVaultLogFile.log("[古城补给-快照] 41 槽中 " + n + " 槽非空，选中=" + snapshotSelected);
    }

    private static boolean slotMatchesSnapshot(ItemStack cur, ItemStack want) {
        return cur != null && !cur.isEmpty() && cur.getItem() == want.getItem() && cur.getCount() >= want.getCount();
    }

    private static int findSnapshotItemSlot(net.minecraft.entity.player.PlayerInventory inv, ItemStack want, int avoidSlot) {
        int any = -1;
        int lim = Math.min(INV_SLOT_COUNT, inv.size());
        for (int j = 0; j < lim; j++) {
            if (j == avoidSlot) {
                continue;
            }
            ItemStack s = inv.getStack(j);
            if (s.isEmpty() || s.getItem() != want.getItem()) {
                continue;
            }
            if (s.getCount() == want.getCount()) {
                return j;
            }
            if (any < 0) {
                any = j;
            }
        }
        return any;
    }

    private void restoreInvSnapshot(MinecraftClient client) {
        if (!invSnapshotTaken) {
            return;
        }
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return;   // 玩家不在：保留快照，等下次收尾再复原
        }
        if (client.currentScreen != null) {
            closeScreen(client);
            return;   // 绝不在别人的 syncId 上点槽位
        }
        invSnapshotTaken = false;
        var inv = p.getInventory();
        int moves = 0;
        int egaSkipped = 0;
        StringBuilder egaSlots = new StringBuilder();
        for (int pass = 0; pass < 4; pass++) {
            boolean changed = false;
            for (int i = 0; i < INV_SLOT_COUNT; i++) {
                ItemStack want = invSnapshot[i];
                if (want == null || want.isEmpty()) {
                    continue;
                }
                // ★2.3.129（用户 2026-09-30："为什么又是空着胸甲槽？"）：**胸甲槽（背包下标 38）不参与复原**。
                //   现场（`latest.log` 1192）`38:netherite_chestplate×1 未能复原` → 下一个探针 `胸甲=minecraft:air`：
                //   修补阶段刚把鞘翅换进胸甲槽，复原又按快照去塞回胸甲、塞不上就留下空槽。
                //   现在这一槽一律跳过（保留补给期间换甲的结果），只记一行说明。
                if (i == CHEST_INV_SLOT) {
                    chestSlotKept++;
                    continue;
                }
                if (isEnchantedGoldenApple(want)) {
                    // ★2.3.42（用户要求 3）：附魔金苹果**不搬回** —— 它已经被装进战利品盒里了，
                    //   搬回等于把刚装好的盒子拆开。用户口径 = "附魔金除外，因为它已经被放进盒子里了"。
                    continue;
                }
                if (slotMatchesSnapshot(inv.getStack(i), want)) {
                    continue;
                }
                int src = findSnapshotItemSlot(inv, want, i);
                if (src < 0) {
                    continue;
                }
                InvUtils.move().from(src).to(i);
                changed = true;
                moves++;
            }
            if (!changed) {
                break;
            }
        }
        int ok = 0;
        int missing = 0;
        StringBuilder bad = new StringBuilder();
        for (int i = 0; i < INV_SLOT_COUNT; i++) {
            ItemStack want = invSnapshot[i];
            if (want == null || want.isEmpty()) {
                continue;
            }
            if (isEnchantedGoldenApple(want)) {
                // ★2.3.42：附魔金苹果既**不搬回**、也**不计入「缺失/未复原」**（用户口径：它已经进盒子了）。
                egaSkipped++;
                if (egaSlots.length() > 0) {
                    egaSlots.append("、");
                }
                egaSlots.append(i).append(":").append(Registries.ITEM.getId(want.getItem()).getPath())
                        .append("×").append(want.getCount());
                continue;
            }
            if (slotMatchesSnapshot(inv.getStack(i), want)) {
                ok++;
            } else {
                missing++;
                bad.append(" ").append(i).append(":")
                   .append(Registries.ITEM.getId(want.getItem()).getPath()).append("×").append(want.getCount());
            }
        }
        if (snapshotSelected >= 0 && snapshotSelected <= 8) {
            DV.of(McApi.class).setSelectedSlot(inv, snapshotSelected);
        }
        if (egaSkipped > 0) {
            log("[古城飞行][y0补给] ③ 复原排除附魔金苹果 " + egaSkipped + " 槽（" + egaSlots
                    + "）：已装进战利品盒 → 按你的要求不搬回、也不算「缺失」（EGA_SKIP）");
        }
        if (missing == 0) {
            chat("§a[古城飞行][y0补给] 补给后物品栏已复原：" + ok + " 槽全部回到补给前的位置与种类（"
                    + moves + " 次移动，选中快捷栏=" + snapshotSelected + "）"
                    + (egaSkipped > 0 ? "；另附魔金苹果 " + egaSkipped + " 槽按你的要求排除（已装盒，不搬回、不算缺失）。" : "。")
                    + (chestSlotKept > 0 ? "（★2.3.129：胸甲槽不参与复原，保留补给期间的换甲结果，避免胸甲槽被清空。）" : ""));
        } else {
            chat("§e[古城飞行][y0补给] 补给后物品栏复原：" + ok + " 槽已复原、" + missing
                    + " 槽未能复原（物品已被消耗/丢弃或背包已满）：" + bad
                    + (egaSkipped > 0 ? "；附魔金苹果 " + egaSkipped + " 槽已按你的要求排除（装盒了，不搬回、不算缺失）。" : "")
                    + (chestSlotKept > 0 ? "（★2.3.129：胸甲槽不参与复原，保留补给期间的换甲结果。）" : ""));
        }
        AutoVaultLogFile.log("[古城补给-复原] 复原 " + ok + " 槽、缺 " + missing + " 槽、排除附魔金苹果 " + egaSkipped
                + " 槽（移动 " + moves + " 次）" + (missing > 0 ? "，缺：" + bad : "")
                + (egaSkipped > 0 ? "，EGA排除：" + egaSlots : ""));
    }

    /** ★2.3.42：是不是附魔金苹果（复原时要排除的唯一物品 —— 它已被装进战利品盒）。 */
    private static boolean isEnchantedGoldenApple(ItemStack s) {
        return s != null && !s.isEmpty() && s.isOf(Items.ENCHANTED_GOLDEN_APPLE);
    }

    // ====================================================================
    // 杂件（照搬自动宝库/测试补给的同名件）
    // ====================================================================

    /** 容器界面「有进展」指纹（照搬自动宝库 screenProgressHash）。 */
    private int screenProgressHash(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return 0;
        }
        int h = 1;
        var inv = p.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            h = h * 31 + st.getItem().hashCode();
            h = h * 31 + st.getCount();
        }
        ItemStack cur = p.currentScreenHandler.getCursorStack();
        h = h * 31 + cur.getItem().hashCode();
        h = h * 31 + cur.getCount();
        return h;
    }

    private void closeScreen(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p != null && p.currentScreenHandler != null && p.currentScreenHandler != p.playerScreenHandler) {
            p.closeHandledScreen();
        }
        if (client.currentScreen != null) {
            client.setScreen(null);
        }
    }

    /** 背包整理（照搬测试补给/自动宝库那份：只丢「非白名单且非开局自带」的废弃物）。 */
    private void declutterInventory(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || isPathing()) {
            return;
        }
        releaseMoveKeys(client);
        if ((p.getVelocity().x * p.getVelocity().x + p.getVelocity().z * p.getVelocity().z) > 0.003) {
            return;
        }
        var inv = p.getInventory();
        int dropped = 0;
        for (int i = 0; i <= 35 && dropped < 12; i++) {
            ItemStack s = inv.getStack(i);
            if (s.isEmpty()) {
                continue;
            }
            if (AutoVaultRunner.isKeepItem(s)) {
                continue;   // 复用自动宝库的白名单判定（public static）
            }
            if (baselineItems.contains(s.getItem())) {
                continue;   // 开局自带的也保留
            }
            client.interactionManager.clickSlot(p.playerScreenHandler.syncId,
                    SlotUtil.screenSlot(i), 1, SlotActionType.THROW, p);
            dropped++;
        }
        if (dropped > 0) {
            log("[古城飞行][y0补给] 背包整理：丢弃 " + dropped + " 组非白名单废弃物");
        }
    }

    /** 从 from 出发找水平距离 ≥ minDist（最远 minDist+4）、玩家能站的「离开位置」（照搬 AutoVault）。 */
    /**
     * ★2.3.129（用户 2026-09-30 原话："挖完这个空间之后还老喜欢挖一圈额外的"）：这里原来还有
     * `chooseAwayPoint`（找 ≥8/≥4 格远离点）—— 与 {@code tryClearAroundForDiscard} 一起**整段删除**，
     * 丢弃改为 {@link #doAway} 的就地直接丢。
     */

    private int countShulkers(ClientPlayerEntity p) {
        int n = 0;
        var inv = p.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            if (DV.of(McApi.class).isShulkerBox(inv.getStack(i))) {
                n++;
            }
        }
        return n;
    }

    /** 视线转向目标点（照搬 AutoVault：本地 setYaw/Pitch + 真发一发视角包）。 */
    private void lookAt(ClientPlayerEntity p, Vec3d target) {
        Vec3d eye = p.getEyePos();
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        float pitch = MathHelper.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
        p.setYaw(yaw);
        p.setPitch(pitch);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), yaw, pitch, p.isOnGround());
    }

    private void pathTo(MinecraftClient client, BlockPos goal) {
        Object b = BaritoneBridge.getPrimary();
        if (b == null) {
            return;
        }
        this.pathGoal = goal;
        this.pathGoalSent = true;
        this.pathRepathTicks = 0;
        BaritoneBridge.pathTo(b, goal);
    }

    private BlockPos pathGoal = null;

    private boolean pathGoalSent = false;

    /** 同目标只发一次；被打断或超时（40 tick）才重发（照搬自动宝库的 ensurePathTo 语义）。 */
    private void ensurePathTo(MinecraftClient client, BlockPos goal) {
        if (goal == null) {
            return;
        }
        if (!goal.equals(pathGoal)) {
            pathGoal = goal;
            pathGoalSent = false;
            pathRepathTicks = 0;
        }
        if (isBaritoneBusy()) {
            pathRepathTicks = 0;
            pathGoalSent = true;
            return;
        }
        if (!pathGoalSent || ++pathRepathTicks > 40) {
            pathGoalSent = true;
            pathRepathTicks = 0;
            Object b = BaritoneBridge.getPrimary();
            if (b != null) {
                BaritoneBridge.pathTo(b, goal);
            }
        }
    }

    private int pathRepathTicks = 0;

    private boolean isPathing() {
        Object b = BaritoneBridge.getPrimary();
        return BaritoneBridge.isPathing(b);
    }

    private boolean isBaritoneBusy() {
        return BaritoneBridge.isBusy(BaritoneBridge.getPrimary());
    }

    private void cancelPathing() {
        Object b = BaritoneBridge.getPrimary();
        if (b != null) {
            BaritoneBridge.cancel(b);
        }
        pathGoal = null;
        pathGoalSent = false;
        pathRepathTicks = 0;
    }

    private void releaseMoveKeys(MinecraftClient client) {
        setKey(client.options.forwardKey, false);
        setKey(client.options.jumpKey, false);
    }

    /** 松开「长按左键」（我们的挖掘动作），任何退出路径都必须调用。 */
    private void releaseAttack(MinecraftClient client) {
        setKey(client.options.attackKey, false);
    }

    private void setKey(KeyBinding kb, boolean pressed) {
        if (kb != null) {
            kb.setPressed(pressed);
        }
    }

    private static String fmt(BlockPos pos) {
        return pos == null ? "?" : pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    // ---- 日志（聊天栏 + latest.log + 独立日志文件） ----

    private void chat(String msg) {
        // ★2.6.98（用户要求）：补给进度不再发聊天栏，只写日志文件；当前环节在右上角 HUD。
        log(msg);
    }

    private void log(String msg) {
        if (probeQuiet) {
            return;                      // ★2.3.102：探测阶段只做校验、不打日志（不然 51 层 × 12 候选会刷爆）
        }
        System.out.println("[fuyi][" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "] " + msg);
        AutoVaultLogFile.log(msg);
        logFileLine(msg);
    }

    private static void ensureLogFile() {
        if (logFile != null) {
            return;
        }
        try {
            Path dir = Path.of(System.getProperty("user.home"), ".fuyi");
            Files.createDirectories(dir);
            String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            logFile = Files.newBufferedWriter(dir.resolve("citysupply_" + ts + ".log"), StandardCharsets.UTF_8);
        } catch (Exception e) {
            logFile = new java.io.StringWriter();   // 兜底：写不了就丢弃，绝不让日志异常打断补给
        }
    }

    private static void logFileLine(String msg) {
        try {
            ensureLogFile();
            if (logFile != null) {
                logFile.write("[" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "] " + msg + "\n");
                logFile.flush();
            }
        } catch (Exception ignored) {
        }
    }
}
