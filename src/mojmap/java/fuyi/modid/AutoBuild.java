package fuyi.modid;

import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacementManager;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement.RequiredEnabled;
import fi.dy.masa.litematica.selection.Box;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import fuyi.modid.dynamic.DV;
import fuyi.modid.interaction.BlockBreaker;
import fuyi.modid.supply.SlotUtil;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BlockSetting;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.orbit.EventHandler;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「自动建造」：按已放置的 Litematica 投影逐层建造。
 *
 * <p>开启时会检查是否存在已放置的投影，没有则自动关闭。之后从最下层开始，一层内所有投影方块
 * 都与世界一致后才进入下一层；每 tick 只放一个方块；不允许空中放置，悬空方块用脚手架（默认玻璃）
 * 搭桥过去、放完原路拆除；漏斗先在朝向处放一块玻璃、对着玻璃放置后再把玻璃敲掉；
 * 层内暂时放不了的位置交给 Baritone 走过去（只寻路、不挖矿、不破坏符合投影的方块）。
 * 比较时忽略流体/含水、容器内容物与红石元件状态。</p>
 *
 * <p><b>日志</b>：写入 {@code <游戏目录>/fuyi/autobuild_&lt;时间戳&gt;.log}，同时在聊天栏提示路径，
 * 用于事后定位问题（每一层的进度、每个失败的方块及其原因都会记录）。</p>
 *
 * <p><b>依赖</b>：Litematica（必需，编译期 compileOnly）、Baritone（可选，经 {@link BaritoneBridge} 收口）。</p>
 */
public class AutoBuild extends Module {

    /** 同一个位置连续失败这么多次后本轮先跳过，避免一个放不上去的方块把整层卡死。 */
    private static final int MAX_FAILURES = 8;

    /** 单次导航的最长等待 tick 数；超过才允许换目标（防止在两个点之间来回跳）。 */
    private static final int NAV_TIMEOUT_TICKS = 240;

    /** 落脚点候选：玩家连续这么多 tick 原地不动，就认定该点走不到、换下一个。 */
    private static final int NAV_STUCK_TICKS = 30;

    /** 同一个基准面连续让位这么多次仍未达成，就放弃导航、直接尝试放置。 */
    private static final int MAX_FACE_NAV_ATTEMPTS = 2;

    /**
     * 「自己占着待放格」最多尝试让开多久（tick），超时就跳过这一格。
     *
     * <p>实测玩家本来就常站在目标层的地面上作业，让位是常态且常常徒劳；
     * 没有这个上限就会每 tick 重选同一目标 → 一次包都发不出去（真实故障）。</p>
     */
    private static final int MAX_OCCUPY_ESCAPE_TICKS = 30;
    /**
     * 一个目标因「够不着」而连续让位多少 tick 后，就不再让位、强制发包。
     *
     * <p>没有这个上限时：点击的基准方块常在下一层（目标 y=-60、点的却是 y=-61 的地面），
     * 玩家够不着 → 每 tick 要求寻路 → 寻路不达成 → 静默返回，包一次都发不出去，
     * 层里就留下「一大片方块缺一两个」的空洞。</p>
     */
    private static final int MAX_NAV_BLOCKED_TICKS = 60;

    /**
     * 为「换个面去点」最多尝试多少 tick；超过就不再折腾，交给脚手架/强制发包。
     *
     * <p>对应「看不见基准面 → 先找周围别的可放置面 → 还不行就用辅助方块搭过去」这条顺序。</p>
     */
    private static final int MAX_APPROACH_TICKS = 40;

    /** 「站不到目标旁边也放不出去」连续这么多 tick 就跳过该格，避免空转（放两个漏斗就卡死）。 */
    private static final int MAX_ADJACENT_FAIL_TICKS = 60;

    /**
     * 本层连续这么多 tick「一个方块都推不动、玩家也没移动」，就把本层没建好的格子
     * 记入欠账单、先进下一层。
     *
     * <p>D：层完成判定原先要求「这一层全部建完」，走不到的格子会让模块永远停在第一层
     * （真实故障：9/19 日志 836 格平地，可达 9→0、不可达 820，跑到被手动停用）。
     * 600 tick = 30 秒，比单目标寻路超时（240 tick）宽，且只在玩家<b>原地不动</b>时计数
     * ——正在被 Baritone 带着走就不算卡。</p>
     */
    private static final int STALL_TICKS_LIMIT = 600;

    /** 沿漏斗链找「现在能建的那一格」时最多走多少格，防止投影数据成环时死循环。 */
    private static final int MAX_HOPPER_CHAIN_WALK = 64;

    /** 发出放置包后，等这么多 tick 再回读世界判定是否真的放下。 */
    private static final int VERIFY_DELAY = 3;
    /** 换手（SWAP/选槽）是网络事务，等主手真的拿上目标物品最多等这么多 tick。 */
    private static final int HAND_SYNC_WAIT = 6;

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgPlace = settings.createGroup("放置");
    private final SettingGroup sgScaffold = settings.createGroup("脚手架");

    // ==================== 通用 ====================

    private final Setting<Integer> layerOffset = sgGeneral.add(new IntSetting.Builder()
        .name("层数调整")
        .description("起始建造层的 Y 偏移。0 = 从投影最低层开始。")
        .defaultValue(0).range(-64, 320).sliderRange(-32, 32)
        .build());

    private final Setting<Integer> scanInterval = sgGeneral.add(new IntSetting.Builder()
        .name("扫描间隔")
        .description("每隔多少 tick 重新扫描当前层。越小反应越快、越吃性能。")
        .defaultValue(4).min(1).sliderRange(1, 40)
        .build());

    private final Setting<Boolean> navEnabled = sgGeneral.add(new BoolSetting.Builder()
        .name("启用寻路")
        .description("层内无可放置方块时，用 Baritone 前往层内其它待放置位置。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> debug = sgGeneral.add(new BoolSetting.Builder()
        .name("调试日志")
        .description("把每次放置尝试、每个候选项与失败原因也写进日志文件（更详细、略耗性能）。")
        .defaultValue(true)
        .build());

    // ==================== 放置 ====================

    private final Setting<Double> buildRadius = sgPlace.add(new meteordevelopment.meteorclient.settings.DoubleSetting.Builder()
        .name("建造半径")
        .description("只处理玩家周围该水平半径内的方块。0 = 不限制（按投影范围）。")
        .defaultValue(0.0).min(0.0).sliderRange(0.0, 128.0)
        .build());

    private final Setting<Double> placeReach = sgPlace.add(new meteordevelopment.meteorclient.settings.DoubleSetting.Builder()
        .name("交互距离")
        .description("超过该距离的目标先走过去再放置。实测玩家 90% 的放置都在水平 1.5 格以内、"
            + "3D 2 格以内，所以默认取 2.5（原版可及距离 4.5 太远，会出现隔着方块硬放的情况）。")
        .defaultValue(3.0).range(1.0, 4.5).sliderRange(2.0, 4.5)
        .build());

    private final Setting<Boolean> respectLayerRange = sgPlace.add(new BoolSetting.Builder()
        .name("遵守投影层限制")
        .description("不超过 Litematica 渲染层范围的上边界。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> circuitLast = sgPlace.add(new BoolSetting.Builder()
        .name("电路方块最后放")
        .description("同一层里先建结构方块，红石粉/中继器/比较器/红石块/红石火把/拉杆等电路方块放到最后，"
            + "避免电路把还没盖好的结构提前激活（B：建造顺序）。本层只剩电路方块时会照常放置。")
        .defaultValue(true)
        .build());

    // ==================== 可视化 ====================

    /**
     * 用黄色线框标出「接下来要放置的那一格」。
     *
     * <p>做法照搬 Baritone 的选区框：只画 AABB 的 <b>12 条棱</b>（{@code IRenderer.emitAABB}），
     * 外扩量与它一致（{@code SELECTION_BOX_EXPANSION = 0.005}）。不画面，所以格子里的
     * 方块与朝向都能看清。</p>
     */
    private final Setting<Boolean> renderTarget = sgGeneral.add(new BoolSetting.Builder()
        .name("显示目标线框")
        .description("用黄色线框标出接下来要放置的下一格（空心框，不挡住格子里的方块）。")
        .defaultValue(true)
        .build());

    private final Setting<SettingColor> renderTargetColor = sgGeneral.add(new ColorSetting.Builder()
        .name("目标线框颜色")
        .description("目标格的线框颜色。")
        .defaultValue(new SettingColor(255, 210, 60, 255))
        .visible(renderTarget::get)
        .build());

    /**
     * 线框粗细（世界单位，1 格 = 1.0）。
     *
     * <p>Baritone 的粗细是靠它自建 RenderType + 自定义 shader 读 {@code shaderLineWidth} 实现的；
     * Meteor 的管线不传这个 uniform，所以它的 {@code boxLines} 无论传什么都是 1px。
     * 这里改成用 quad 把每条棱拼成方管，才能真正控制粗细。</p>
     *
     * <p>0.03 约等于屏幕上的 3px 观感（Baritone 的 {@code goalRenderLineWidthPixels} 默认 3F）。</p>
     */
    private final Setting<Double> renderLineWidth = sgGeneral.add(new meteordevelopment.meteorclient.settings.DoubleSetting.Builder()
        .name("线框粗细")
        .description("线框的粗细。Baritone 的目标高亮默认 3px，对应这里约 0.03。")
        .defaultValue(0.03).min(0.005).max(0.2).sliderRange(0.005, 0.1)
        .visible(renderTarget::get)
        .build());

    private final Setting<Boolean> allowAirPlace = sgPlace.add(new BoolSetting.Builder()
        .name("允许空中放置")
        .description("允许直接悬空放置、不搭脚手架桥。一般保持关闭。")
        .defaultValue(false)
        .build());

    private final Setting<Boolean> sneakForContainers = sgPlace.add(new BoolSetting.Builder()
        .name("容器潜行放置")
        .description("放置容器（漏斗/箱子/熔炉等）时自动潜行，避免右键变成「打开/交互」而放不下去。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> alwaysSneak = sgPlace.add(new BoolSetting.Builder()
        .name("放置时始终潜行")
        .description("每一次放置都先潜行再点。行为记录显示实测 317/323 次放置都在潜行状态下完成，"
            + "可避免误开容器、误触发交互，也避免放置瞬间被推离边缘。")
        .defaultValue(true)
        .build());

    // ==================== 脚手架 ====================

    private final Setting<Block> scaffoldBlock = sgScaffold.add(new BlockSetting.Builder()
        .name("脚手架方块")
        .description("搭桥与辅助朝向用的临时方块，用完会被敲掉。")
        .defaultValue(Blocks.GLASS)
        .build());

    private final Setting<Integer> maxBridge = sgScaffold.add(new IntSetting.Builder()
        .name("最大搭桥长度")
        .description("单次搭桥允许铺设的脚手架数量上限，超出则放弃该方块。")
        .defaultValue(8).range(1, 32).sliderRange(1, 16)
        .build());

    private final Setting<Boolean> breakScaffold = sgScaffold.add(new BoolSetting.Builder()
        .name("拆除脚手架")
        .description("放置完成后敲掉临时脚手架。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> hopperFirst = sgScaffold.add(new BoolSetting.Builder()
        .name("漏斗先搭玻璃")
        .description("漏斗朝向侧没有支撑时，先在那儿放一块脚手架当基准，放完再敲掉。")
        .defaultValue(true)
        .build());

    /** 放下去之前需要潜行的「容器/可交互」方块：右键会先触发交互，必须潜行才算放置。 */
    private static final Set<Block> CONTAINERS = Set.of(
        Blocks.HOPPER, Blocks.DROPPER, Blocks.DISPENSER,
        Blocks.CHEST, Blocks.TRAPPED_CHEST, Blocks.ENDER_CHEST, Blocks.BARREL,
        Blocks.FURNACE, Blocks.BLAST_FURNACE, Blocks.SMOKER,
        Blocks.WHITE_SHULKER_BOX, Blocks.ORANGE_SHULKER_BOX, Blocks.MAGENTA_SHULKER_BOX,
        Blocks.LIGHT_BLUE_SHULKER_BOX, Blocks.YELLOW_SHULKER_BOX, Blocks.LIME_SHULKER_BOX,
        Blocks.PINK_SHULKER_BOX, Blocks.GRAY_SHULKER_BOX, Blocks.LIGHT_GRAY_SHULKER_BOX,
        Blocks.CYAN_SHULKER_BOX, Blocks.PURPLE_SHULKER_BOX, Blocks.BLUE_SHULKER_BOX,
        Blocks.BROWN_SHULKER_BOX, Blocks.GREEN_SHULKER_BOX, Blocks.RED_SHULKER_BOX,
        Blocks.BLACK_SHULKER_BOX,
        Blocks.BREWING_STAND, Blocks.CRAFTER, Blocks.DECORATED_POT,
        Blocks.LEVER, Blocks.NOTE_BLOCK, Blocks.JUKEBOX
    );

    /**
     * 电路方块（B：建造顺序）——同一层里先建结构、最后再放它们。
     *
     * <p>游戏层面的理由：这些方块一落地就可能给周围供电（红石块/红石火把恒定供电，
     * 中继器/比较器接上就有输出），而此时结构可能还没盖完，活塞会被提前推走、
     * 电路会自己动起来。结构先成型，最后再接电路，最接近人的做法。</p>
     *
     * <p>注意这里只管<b>顺序</b>，不管对错：红石校验与层级是隔离开的，不在本模块做。</p>
     */
    private static final Set<Block> CIRCUIT_BLOCKS = Set.of(
        Blocks.REDSTONE_WIRE, Blocks.REDSTONE_BLOCK, Blocks.REDSTONE_TORCH,
        Blocks.REDSTONE_WALL_TORCH, Blocks.REPEATER, Blocks.COMPARATOR,
        Blocks.DAYLIGHT_DETECTOR, Blocks.LEVER
    );

    private boolean isCircuit(BlockState s) {
        return s != null && CIRCUIT_BLOCKS.contains(s.getBlock());
    }

    // ==================== 运行时状态 ====================

    private final Minecraft client = Minecraft.getInstance();
    private final BlockBreaker breaker = new BlockBreaker();

    /** 投影子区域（归一化成整数边界）。 */
    private final List<Bounds> regions = new ArrayList<>();
    private int minBuildY = Integer.MAX_VALUE;
    private int maxBuildY = Integer.MIN_VALUE;
    private String placementName = "?";

    /** 当前层与扫描节流。 */
    private int currentY = Integer.MIN_VALUE;
    private long tickCounter = 0L;
    private long lastScanTick = Long.MIN_VALUE;
    private boolean scanValid = false;

    /** 层内可达/不可达目标，以及本 tick 选中的目标。 */
    private BlockPos nextTarget = null;
    private BlockState nextState = null;

    /**
     * 「在途目标」：上一次成功选中的<b>当前层</b>格子。
     *
     * <p>存在的理由是逐层纪律：粘性源 {@code navTarget} 存的常常是<b>站位格</b>，
     * 而站位格永远比目标高一层（{@code isAdjacentSpot} 要求 dy≥1），跨层一律不采用。
     * 但不采用它就把「正在走过去的那一格」也丢了——每轮重挑最近的格子会来回跳
     * （与粘性当初要解决的旧故障同源）。所以本层的目标另外记一份，用来续上。</p>
     */
    private BlockPos keepTask = null;
    private final Map<BlockPos, BlockState> reachable = new HashMap<>();
    private final Map<BlockPos, BlockState> unreachable = new HashMap<>();

    /** 延迟动作（等主手同步 / 等放置结果验证）。 */
    private BlockPos pendingPos = null;
    private BlockState pendingState = null;
    private BlockPos pendingClicked = null;
    private Direction pendingClickFace = null;
    private boolean pendingIsScaffold = false;

    /** 非 null 时强制这个玩家朝向（箱子类方块的朝向由 yaw 决定）。 */
    private Float pendingYaw = null;

    /** 非 null 时强制这个玩家俯仰（朝上/朝下的方块由 pitch 决定，由试摆给出）。 */
    private Float pendingPitch = null;
    private int pendingSentTick = -1;
    private int pendingTries = 0;
    private int handWaitStart = -1;
    private Item handWaitItem = null;

    /** 脚手架桥。 */
    private BlockPos[] bridge = new BlockPos[0];
    private int bridgeIndex = 0;
    private BlockPos bridgeTarget = null;
    private BlockState bridgeState = null;
    private final List<BlockPos> breakQueue = new ArrayList<>();

    /** 寻路。 */
    private Object baritone = null;
    private BlockPos navTarget = null;
    private int navTicks = 0;

    /** 「为看清基准面」的寻路状态，独立于上面那套，避免被 clearNav() 反复清掉。 */
    private BlockPos faceNavTarget = null;
    private Direction faceNavFace = null;
    private int faceNavTicks = 0;

    /** 当前正在尝试的落脚点，以及它在候选列表中的下标（走不到就换下一个）。 */
    private BlockPos navSpot = null;
    private int faceNavSpotIndex = 0;

    /** 上一 tick 玩家所在格，用来判断「卡住不动」。 */
    private BlockPos lastPos = null;

    /** 玩家最后一次移动（所在格变化）的 tick；用于判断「原地不动」。 */
    private long lastMoveTick = 0L;

    /** 连续「因为看不见基准面而让位」的次数；用于给导航加硬上限，避免死循环。 */
    private int faceNavMissStreak = 0;

    /** 是否正在执行「为了干活而离开投影格」的寻路，避免每 tick 重复下发。 */
    private boolean escapingProjection = false;

    private final Map<BlockPos, Integer> failCount = new HashMap<>();

    // ==================== D：欠账单 / A：试摆 ====================

    /**
     * 欠账单：暂时推不动、这一轮没建好的格子。
     *
     * <p>D：不再「这层没建完就不许进下一层」死等——先记账、进下一层，
     * 全部层走完后回来补建一遍（{@link #buildPass} = 1），仍建不成的报清单停机。</p>
     */
    private final Set<BlockPos> skipped = new LinkedHashSet<>();

    /** 本层「推不动」已连续累计多少 tick；到 {@link #STALL_TICKS_LIMIT} 就记账、进下一层。 */
    private int stallTicks = 0;

    /** 0 = 正常自下而上建；1 = 补建（只做欠账单里的格子）。 */
    private int buildPass = 0;

    /** 最近一次扫描的统计，用于「推不动」时把原因说清楚。 */
    private int lastScanTotal = 0;
    private int lastScanMissing = 0;
    private int lastScanOutRadius = 0;

    /** 已经报过「试摆失败 / 放不下去」原因的格子（每格每层只报一次，避免刷屏）。 */
    private final Set<BlockPos> dryRunWarned = new HashSet<>();

    /** 「为看清某个基准面而寻路」的失败次数，避免反复徒劳寻路。 */
    private final Map<BlockPos, Integer> faceNavFails = new HashMap<>();

    /**
     * 本轮扫描内「主动让位」的位置：不参与目标挑选，也<b>不计入失败次数</b>。
     * <p>典型场景是双箱子的搭档还没建好——那不是失败，只是时机未到；
     * 若用 failCount 计数，几轮就会被误判为"连续失败"而永久跳过。</p>
     */
    private final Set<BlockPos> deferredThisScan = new HashSet<>();

    /** 正在挖掉的「占据了投影位置的错误方块」；挖完清空并重新扫描以放上正确方块。 */
    private BlockPos mineTarget = null;
    private BlockState mineWant = null;
    private final Set<BlockPos> triedLayer = new HashSet<>();
    private boolean warnedNoScaffold = false;

    /**
     * 上一次成功放置所在的那一「列」（x/z 相同的竖直一串）。
     * <p>行为记录显示：实测 143 次同列续建里有 139 次是<b>紧接着上一次放置</b>完成的
     * （序号间隔中位数 = 1），也就是「走到哪一列，就把这一列一口气从下往上长到位，再换下一列」。
     * 用它实现同样的连续性。</p>
     */
    private BlockPos lastPlacedColumn = null;

    /** 「自己占着待放格」的让位计时：同一个目标连续让开多少 tick，超时就跳过这一格。 */
    private BlockPos occupyEscapeTarget = null;
    private int occupyEscapeTicks = 0;

    /** 目标因「够不着」而让位的累计 tick；超过上限就强制发包，避免永远只寻路不放包。 */
    private final Map<BlockPos, Integer> navBlockedTicks = new HashMap<>();

    /** 目标因「看不见该面、正在换别的面」而累计的 tick；超过上限就交给脚手架/强制发包。 */
    private final Map<BlockPos, Integer> approachBlockedTicks = new HashMap<>();

    /**
     * 寻路失败次数的记账：某个格反复寻路超时就记一笔，之后不再挑它。
     *
     * <p>用途：卡在到不了的目标上时，必须真的换目标——否则每 tick 重挑同一格、
     * 重发同一条路线，屏幕上是两个框来回跳、人一步不动（用户反复报告的现象）。</p>
     */
    private final Map<BlockPos, Integer> navFailed = new HashMap<>();

    /**
     * 最近一次「放置流程」是否下发过导航（或正打算放置）。
     *
     * <p>用途：把兜底导航 {@code navigate()} 彻底挡在门外。
     *
     * <p>为什么需要它：{@code nextTarget != null} 这个守卫不可靠——{@code place()} 内部会
     * 走 {@code markFailed / beginMineWrongBlock / clearPending} 等路径把它清成 null，
     * 于是同一 tick 末尾的 {@code navigate()} 又会挑一个 unreachable 目标、下发路线，
     * 把放置流程刚建立的导航覆盖掉。日志里就是
     * 「放弃当前寻路目标 X（已到达）→ 寻路 → Y」，每 6 tick 一轮，屏幕两个框交替。
     *
     * <p>用「最近是否发生过放置动作」来判断比用 {@code nextTarget} 稳：它不会被内部清理影响。</p>
     */
    private boolean placeNavActive = false;

    /**
     * 「放置流程」当前正在走的落脚点（由 navigateAdjacent / navigateToFace 设置）。
     *
     * <p>这是与兜底导航的<b>硬边界</b>：只要它非空，兜底 {@code navTo()} 一律不许取消/接管，
     * 哪怕 {@code navTarget} 是别的值。</p>
     *
     * <p>为什么必须这样：放置导航与兜底导航共用 {@code navTarget}，而兜底那套是按
     * 「谁离玩家近」挑目标的，经常挑到与放置落脚点不同的点，于是 cancel + clearAllNav，
     * 把放置流程的路线清掉。用户看到的「两个框交替、然后都不动」就是它。
     * {@code nextTarget}/{@code placeNavActive} 都靠不住——它们可能还没被置位。</p>
     */
    private BlockPos placeNavSpot = null;

    /**
     * 已经为哪些「被点方块」尝试过换位置。
     *
     * <p>用途：确保「因为客户端预判看不见而换位置」这件事<b>每个面最多发生一次</b>，
     * 之后一律直接发包。没有它就会反复换位置、永不放包（真实故障：放两个漏斗就卡死）。</p>
     */
    private final Set<BlockPos> approachTried = new HashSet<>();

    /**
     * 已经排过队、但最终没建成的漏斗起点。
     *
     * <p>用来防止「每次重排都从最近的那一格重来」——那一格如果一直建不掉，
     * 队列里就永远只有它 1 步，同一层的其它待建格永远轮不到（真实故障）。</p>
     */
    private final Set<BlockPos> chainStartsFailed = new HashSet<>();

    /** 本次队列是从哪一格开始排的；队列耗尽后据此判断这条链是否建成。 */
    private BlockPos lastChainStart = null;

    /**
     * 「站到目标旁边」时正在走的那一格落脚点。
     *
     * <p>要记住它：每 tick 重算候选会挑到不同格子，玩家就会在两个点之间来回走——
     * 这正是「一条漏斗链在头尾之间跳变」的成因。</p>
     */
    private BlockPos adjacentSpot = null;

    /** 与该落脚点配对的目标格；目标一换就重新选落脚点。 */
    private BlockPos adjacentTarget = null;

    /**
     * 站位候选的<b>记忆</b>：{@link #findStanceSpot} 的可见性扫描要跑 81 格、每格一次 raycast，
     * 每 tick 都重跑会拖垮 tick。按 (目标格, 被点格) 记一小段时间，到点或换目标才重扫。
     */
    private BlockPos stanceMemoSpot = null;
    private BlockPos stanceMemoTarget = null;
    private BlockPos stanceMemoClick = null;
    private long stanceMemoTick = 0L;
    private boolean stanceMemoLevel = false;

    /**
     * 本层<b>已经放好</b>的投影方块数（每轮 {@link #scanLayer} 重算）。
     *
     * <p>方案 A（用户裁定）用：只有「本层一格都还没放好」且周围无任何可踩方块时，
     * 才允许退回同层/低一层的老放法；本层已经起过头，就一律要 {@code dy=+1}。</p>
     */
    private int layerBuiltCount = 0;

    /**
     * 漏斗链队头连续「让位 → 出队排尾」的次数。
     *
     * <p>每转满一整条链仍未建出一格就报一次警，避免无声空转。</p>
     */
    private int chainDeferStreak = 0;

    /** 上一次没找到站位的原因（只用于日志：不能把「唯一候选在被点方块顶上」说成「附近没落脚点」）。 */
    private String stanceSkipWhy = null;

    /** 已经打印过的站位原因（同一条原因不重复刷屏）。 */
    private String stanceWhyLogged = null;

    /**
     * 站位原因只在「换了新说法」时打一次。
     *
     * <p>日志里必须能看到<b>为什么</b>没有站位：「目标上方那一层没有站得住的格子」
     * 和「唯一的落脚点就在被点方块顶上」是完全不同的两种故障，前者等垫块、后者要换站位。</p>
     */
    private void logStanceSkip() {
        if (this.stanceSkipWhy != null && !this.stanceSkipWhy.equals(this.stanceWhyLogged)) {
            this.stanceWhyLogged = this.stanceSkipWhy;
            log("站位：" + this.stanceSkipWhy);
        }
    }

    /**
     * 走位期间是否<b>由本模块按住潜行</b>（用于幂等释放，别去动用户自己按着的 shift）。
     *
     * @see #updateWalkSneak()
     */
    private boolean walkSneakHeld = false;

    /** 按住潜行却原地不动时的<b>冷静期</b>：先松开 40 tick 让 Baritone 下落/挪过去，再重新按。 */
    private long walkSneakPauseUntil = 0L;

    /**
     * 走位贴边潜行——用户原话：
     * 「要潜行沿着边沿放置的前提是，这个方块的边沿是完整的，比如漏斗，漏斗是空心的，
     *  但是边沿是完整的，所以可以放置，但要注意的是，<b>行走过这类方块，
     *  必须潜行沿着边沿行走</b>，因为中间是空的，同样的还有堆肥桶」。
     *
     * <p><b>怎么按</b>：不发额外的 {@code PlayerInput} 包，只翻 {@code sneakKey}——
     * 它是原版唯一的潜行输入源，下一个 tick 的 {@code KeyboardInput.tick()} 自己会
     * 比对 {@code lastPlayerInput} 补发那一发包，和 Baritone 的输入流不打架；而 {@code setPressed}
     * 只在状态<b>变化</b>时才影响发包，每 tick 幂等重申不会刷包。</p>
     *
     * <p><b>只在「走站位」时按</b>（{@code adjacentSpot != null} = 正在朝落脚点走），
     * 且<b>脚不比落脚点低</b>——往下走时按住潜行会让玩家卡在边沿下不去，
     * Baritone 的下落动作会被自己的潜行顶住（这是这套里唯一的真实风险，故明确排除）。</p>
     *
     * <p>放置时的潜行另有 {@link #sendPlacePacket} 里「低头就潜行」那条，两者互不覆盖：
     * 这里按着的时候，发包末尾不再把潜行关掉（否则移动途中被关一 tick，Grim 会看到
     * 「实际速度=潜行、上报状态=没潜行」的速度对不上）。</p>
     */
    private void updateWalkSneak() {
        if (this.client.player == null || this.client.options == null) {
            return;
        }

        BlockPos goal = this.adjacentSpot;
        BlockPos feet = this.client.player.blockPosition();
        boolean want = goal != null
            && feet.getY() >= goal.getY()
            && this.tickCounter >= this.walkSneakPauseUntil
            && isHollowRim(this.client.level.getBlockState(feet.below()));

        // 安全阀：按着潜行却 40 tick 一步没挪，多半是卡在边沿（Baritone 想下落被自己的潜行顶住）。
        // 先松开 40 tick 让它过去，到点再按回来；真出问题时日志里也看得见这个来回。
        if (want && this.walkSneakHeld && this.tickCounter - this.lastMoveTick > 40L) {
            this.walkSneakPauseUntil = this.tickCounter + 40L;
            want = false;
        }

        if (want) {
            // 每 tick 幂等重申：原版可能因为物理按键把它松开，松了就按回去。
            this.walkSneakHeld = true;
            this.client.options.keyShift.setDown(true);
        } else if (this.walkSneakHeld) {
            this.walkSneakHeld = false;
            this.client.options.keyShift.setDown(false);
        }
    }

    /** 模块收尾时把按住的潜行还给玩家，别留一个卡着的 shift。 */
    private void releaseWalkSneak() {
        if (this.walkSneakHeld && this.client.options != null) {
            this.walkSneakHeld = false;
            this.client.options.keyShift.setDown(false);
        }
    }

    /** 「附近没有落脚点、正在让 Baritone 靠近目标」的目标；避免每 tick 重复下发。 */
    private BlockPos navNearTarget = null;
    private boolean navNearTargetIssued = false;

    /**
     * 漏斗链的<b>任务队列</b>：按顺序执行的待放置格。
     *
     * <p>队列里是一条链从头到尾的顺序；若某一步的基准还需要别的方块（例如链头正对熔炉），
     * 会把那个方块推到队首，放完继续原来的链。</p>
     */
    private final java.util.ArrayDeque<ChainPick> chainTasks = new java.util.ArrayDeque<>();

    /**
     * 连续多少 tick「站不到目标旁边、也放不出去」。
     *
     * <p>用于打破「选中 → 站不了 → 回去重试」的空转（表现为「放两个漏斗就卡死」）。
     * 到上限就明确记录并跳过这一格，不再原地打转。</p>
     */
    private int adjacentFailTicks = 0;

    /** 日志。 */
    private final List<String> logBuffer = new ArrayList<>();
    private Path logPath = null;
    private long lastLogFlush = 0L;
    private int lastLoggedLayer = Integer.MIN_VALUE;

    public AutoBuild() {
        super(Addon.CATEGORY, "自动建造",
            "按投影逐层自动建造：不空中放置，悬空方块用玻璃搭桥、放完拆桥，漏斗先在朝向处放玻璃定位朝向。需要安装 Litematica。");
    }

    // ==================== 生命周期 ====================

    @Override
    public void onActivate() {
        resetState();
        openLog();
        this.baritone = BaritoneBridge.getPrimary();

        log("激活：baritone=" + (this.baritone != null ? "OK" : "无"));

        // 让 Baritone 能穿过挡路的方块（默认 allowBreak=false，会被已放好的漏斗卡死）
        BaritoneBridge.enablePathBreakingForBuilding(scaffoldBlock.get());
        log("已请求 Baritone 允许破方块开路（容器与已建内容列入禁止破坏，脚手架例外）");

        if (SchematicWorldHandler.getSchematicWorld() == null) {
            reason("未检测到投影世界（SchematicWorldHandler 返回 null）→ 自动关闭");
            info("未检测到已放置的投影，自动建造已关闭。");
            toggle();
            return;
        }

        SchematicPlacement placement = findPlacement();
        if (placement == null) {
            reason("没有已选中的、处于启用状态的投影 → 自动关闭");
            info("未检测到已放置的投影，自动建造已关闭。");
            toggle();
            return;
        }

        this.placementName = safeName(placement);

        if (!collectRegions()) {
            reason("投影没有可用的子区域（getSubRegionBoxes 为空）→ 自动关闭");
            info("投影没有可用的子区域，自动建造已关闭。");
            toggle();
            return;
        }

        this.currentY = this.minBuildY + layerOffset.get();

        if (this.currentY > this.maxBuildY) {
            reason("起始层 " + this.currentY + " 高于投影最高层 " + this.maxBuildY + " → 自动关闭");
            info("起始层高于投影最高层，自动建造已关闭。");
            toggle();
            return;
        }

        log("投影=" + this.placementName + " 子区域=" + this.regions.size()
            + " Y范围=" + this.minBuildY + "~" + this.maxBuildY + " 起始层Y=" + this.currentY);
        log("脚手架方块=" + scaffoldBlock.get().getName().getString()
            + " 交互距离=" + placeReach.get() + " 建造半径=" + buildRadius.get()
            + " 层限制=" + respectLayerRange.get() + " 允许空中=" + allowAirPlace.get());

        // 检查一次关键材料，早点告诉玩家
        logInventoryCheck();

        info("自动建造已启动：Y %d ~ %d，起始层 Y=%d。日志：%s",
            this.minBuildY, this.maxBuildY, this.currentY, this.logPath == null ? "(未写入)" : this.logPath);
    }

    @Override
    public void onDeactivate() {
        log("停用：已建到 Y=" + this.currentY + " 待放置(可达)=" + this.reachable.size()
            + " 待放置(不可达)=" + this.unreachable.size() + " 待拆脚手架=" + this.breakQueue.size()
            + " 欠账(未建成)=" + this.skipped.size() + (this.buildPass > 0 ? "（已补建过）" : ""));
        flushLog(true);
        BaritoneBridge.cancel(this.baritone);
        this.breaker.reset();
        resetState();
    }

    private void resetState() {
        this.regions.clear();
        this.minBuildY = Integer.MAX_VALUE;
        this.maxBuildY = Integer.MIN_VALUE;
        this.currentY = Integer.MIN_VALUE;
        this.scanValid = false;
        this.lastScanTick = Long.MIN_VALUE;
        this.nextTarget = null;
        this.nextState = null;
        this.keepTask = null;
        this.reachable.clear();
        this.unreachable.clear();
        clearPending();
        this.bridge = new BlockPos[0];
        this.bridgeIndex = 0;
        this.bridgeTarget = null;
        this.bridgeState = null;
        this.breakQueue.clear();
        this.navTarget = null;
        this.navTicks = 0;
        this.failCount.clear();
        this.faceNavFails.clear();
        this.mineTarget = null;
        this.mineWant = null;
        this.triedLayer.clear();
        this.warnedNoScaffold = false;
        this.lastPlacedColumn = null;
        this.occupyEscapeTarget = null;
        this.occupyEscapeTicks = 0;
        this.adjacentSpot = null;
        this.adjacentTarget = null;
        this.adjacentFailTicks = 0;
        releaseWalkSneak();
        this.walkSneakPauseUntil = 0L;
        this.navNearTarget = null;
        this.navNearTargetIssued = false;
        this.navBlockedTicks.clear();
        this.approachBlockedTicks.clear();
        this.approachTried.clear();
        this.navFailed.clear();
        this.chainStartsFailed.clear();
        this.lastChainStart = null;
        this.chainTasks.clear();
        this.lastLoggedLayer = Integer.MIN_VALUE;
        this.breaker.reset();
        // D / A 的新状态
        this.skipped.clear();
        this.stallTicks = 0;
        this.buildPass = 0;
        this.lastScanTotal = 0;
        this.lastScanMissing = 0;
        this.lastScanOutRadius = 0;
        this.dryRunWarned.clear();
    }

    // ==================== 主循环 ====================

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!isActive() || this.client.player == null || this.client.level == null) {
            return;
        }

        this.tickCounter++;

        // 走位贴边潜行（漏斗/堆肥桶这类「边沿完整、中间空」的方块）——放在最前面：
        // 它只翻 sneakKey，下一个 tick 由原版输入自己补发 PlayerInput，与本 tick 的放置互不干扰。
        updateWalkSneak();

        // 放置流程是否还在进行：有等待中的放置、或有正在进行的「为放置而走位」。
        // 只有两者都没有时，才允许兜底 navigate() 接手 Baritone。
        if (this.pendingPos == null && this.navBlockedTicks.isEmpty()) {
            this.placeNavActive = false;
        }

        // 记录玩家位置变化：用于判断「寻路时原地不动 = 这个落脚点到不了」
        BlockPos posNow = this.client.player.blockPosition();
        if (this.lastPos == null || !this.lastPos.equals(posNow)) {
            this.lastPos = posNow;
            this.lastMoveTick = this.tickCounter;
        }

        // 0) 有未完成的动作（等换手 / 等放置结果）
        if (pumpPending()) {
            return;
        }

        // 0.5) 正在挖掉占据投影位置的错误方块（含朝向不对的）
        if (this.mineTarget != null) {
            pumpMining();
            return;
        }

        if (findPlacement() == null || SchematicWorldHandler.getSchematicWorld() == null) {
            reason("投影在中途失效（被取消选中/删除）→ 自动关闭");
            toggle();
            return;
        }

        // 1) 占位限制只针对「即将放置的那一格」，在 place() 里检查；其它格子不限制

        // 2) 先拆脚手架
        if (pumpBreaking()) {
            return;
        }

        // 3) 正在搭桥
        if (this.bridge.length > 0) {
            pumpBridge();
            return;
        }

        // 4) 按间隔重扫当前层
        if (!this.scanValid || this.tickCounter - this.lastScanTick >= scanInterval.get()) {
            scanLayer();
        }

        // 5) 有可达目标就放一个
        //    ★ 这里绝不能清寻路状态：place() 会在本次调用里建立导航锁，
        //      下一个 tick 又走到这儿把它清掉 → 玩家刚要出发就被重置，
        //      表现为「目标只差一格却永远卡死」。锁自带超时释放，无需外部清理。
        if (this.nextTarget != null) {
            this.stallTicks = 0; // 这一 tick 有活干 →「推不动」计时重新开始
            place(this.nextTarget, this.nextState);
            return;
        }

        // 6) 层内无可放置方块，判定本层是否真的完成
        if (layerDone()) {
            this.stallTicks = 0;
            if (nextLayer()) {
                this.scanValid = false;
                clearPending();
            }
            return;
        }

        // 6.5) D：本层推不动（走不到 / 缺材料 / 放不下）持续过久 →
        //      把本层没建好的格子记入欠账单、先进下一层，不再死等。
        //      只在玩家「原地不动」时计数——正在被 Baritone 带着走就不算卡。
        if (this.lastMoveTick == this.tickCounter) {
            this.stallTicks = 0;
        } else if (++this.stallTicks >= STALL_TICKS_LIMIT) {
            this.stallTicks = 0;
            parkLayer();
            return;
        }

        // 7) 层未完成但暂时放不了：交给 Baritone 走到层内其它待放置位置
        if (navEnabled.get()) {
            navigate();
        }
    }

    /**
     * 用黄色线框标出「接下来要放置的下一格」。
     *
     * <p>棱的走法照搬 Baritone 的 {@code IRenderer.emitAABB}：AABB 的底 4 条、顶 4 条、
     * 竖直 4 条；外扩量用它的 {@code SELECTION_BOX_EXPANSION = 0.005}。</p>
     *
     * <p>粗细是这里唯一没法直接照搬的地方：Baritone 靠自建 RenderType + 自定义 shader 读
     * {@code shaderLineWidth} 拿到粗线，而 Meteor 的渲染管线不传这个 uniform，
     * 它的 {@code boxLines} 无论传什么参数都只有 1px（之前在最后一个参数上改粗细完全无效）。
     * 所以改用 quad 把每条棱拼成一个细方管，这样粗细才真正可控。</p>
     */
    @EventHandler
    private void onRender3D(Render3DEvent event) {
        if (!isActive() || !renderTarget.get()) {
            return;
        }

        BlockPos pos = this.pendingPos != null ? this.pendingPos : this.nextTarget;

        if (pos == null || this.client.level == null) {
            return;
        }

        Color c = renderTargetColor.get();
        double w = renderLineWidth.get() / 2.0; // 半宽

        // 与 Baritone 的 SELECTION_BOX_EXPANSION 一致
        double e = 0.005;

        double x1 = pos.getX() - e;
        double y1 = pos.getY() - e;
        double z1 = pos.getZ() - e;
        double x2 = pos.getX() + 1 + e;
        double y2 = pos.getY() + 1 + e;
        double z2 = pos.getZ() + 1 + e;

        // 底 4 条
        thickLine(event, x1, y1, z1, x2, y1, z1, w, c);
        thickLine(event, x2, y1, z1, x2, y1, z2, w, c);
        thickLine(event, x2, y1, z2, x1, y1, z2, w, c);
        thickLine(event, x1, y1, z2, x1, y1, z1, w, c);
        // 顶 4 条
        thickLine(event, x1, y2, z1, x2, y2, z1, w, c);
        thickLine(event, x2, y2, z1, x2, y2, z2, w, c);
        thickLine(event, x2, y2, z2, x1, y2, z2, w, c);
        thickLine(event, x1, y2, z2, x1, y2, z1, w, c);
        // 竖直 4 条
        thickLine(event, x1, y1, z1, x1, y2, z1, w, c);
        thickLine(event, x2, y1, z1, x2, y2, z1, w, c);
        thickLine(event, x2, y1, z2, x2, y2, z2, w, c);
        thickLine(event, x1, y1, z2, x1, y2, z2, w, c);
    }

    /**
     * 画一条有粗细的线段：把线段当成细方管的轴心，用两个互相垂直的面拼出四棱柱。
     *
     * <p>这是为了绕开「Meteor 线段固定 1px」的限制——方管用世界单位，因此远近一致地粗。</p>
     */
    private static void thickLine(Render3DEvent event, double ax, double ay, double az,
                                  double bx, double by, double bz, double w, Color c) {
        double dx = bx - ax;
        double dy = by - ay;
        double dz = bz - az;

        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);

        if (len < 1.0E-9) {
            return;
        }

        dx /= len;
        dy /= len;
        dz /= len;

        // 找一个和轴不平行的参考向量，算出两个垂直方向
        double rx = 0.0;
        double ry = 0.0;
        double rz = 1.0;

        if (Math.abs(dz) > 0.9) {
            rx = 1.0;
            rz = 0.0;
        }

        // u = axis × ref
        double ux = dy * rz - dz * ry;
        double uy = dz * rx - dx * rz;
        double uz = dx * ry - dy * rx;

        double ul = Math.sqrt(ux * ux + uy * uy + uz * uz);

        if (ul < 1.0E-9) {
            return;
        }

        ux /= ul;
        uy /= ul;
        uz /= ul;

        // v = axis × u
        double vx = dy * uz - dz * uy;
        double vy = dz * ux - dx * uz;
        double vz = dx * uy - dy * ux;

        // 两面片拼成方管（各覆盖两个侧面，合起来是四棱柱的外壳）
        event.renderer.quad(
            ax + ux * w, ay + uy * w, az + uz * w,
            bx + ux * w, by + uy * w, bz + uz * w,
            bx - ux * w, by - uy * w, bz - uz * w,
            ax - ux * w, ay - uy * w, az - uz * w,
            c);

        event.renderer.quad(
            ax + vx * w, ay + vy * w, az + vz * w,
            bx + vx * w, by + vy * w, bz + vz * w,
            bx - vx * w, by - vy * w, bz - vz * w,
            ax - vx * w, ay - vy * w, az - vz * w,
            c);
    }

    /** @return 是否消耗了本 tick（等待中或刚处理完一个延迟动作） */
    private boolean pumpPending() {
        if (this.pendingPos == null) {
            return false;
        }

        // (a) 等主手同步
        if (this.handWaitItem != null) {
            if (this.client.player.getMainHandItem().is(this.handWaitItem)) {
                this.handWaitStart = -1;
                this.handWaitItem = null;
            } else if (this.tickCounter - this.handWaitStart > HAND_SYNC_WAIT) {
                warn("换手超时：主手未能拿到 " + this.handWaitItem
                    + "（pos=" + this.pendingPos.toShortString() + "）→ 放弃本次放置");
                abandonPending();
                return true;
            } else {
                return true;
            }
        }

        // (b) 还没发包 → 现在发
        if (this.pendingSentTick < 0) {
            if (sendPlacePacket(this.pendingPos, this.pendingClicked, this.pendingClickFace, this.pendingIsScaffold)) {
                this.pendingSentTick = (int) this.tickCounter;
                log("已发包 place " + name(this.pendingState, this.pendingIsScaffold)
                    + " @ " + this.pendingPos.toShortString()
                    + (this.pendingClicked == null
                        ? "（自动选面）"
                        : " 点击 " + this.pendingClicked.toShortString() + " 的面 " + this.pendingClickFace)
                    + " try=" + this.pendingTries);
            } else {
                abandonPending();
            }
            return true;
        }

        // (c) 等一会儿回读世界验证
        if (this.tickCounter - this.pendingSentTick < VERIFY_DELAY) {
            return true;
        }

        boolean ok = this.pendingIsScaffold
            ? isScaffold(this.pendingPos)
            : realPlaced(this.pendingPos, this.pendingState);

        if (ok) {
            log("放置成功 " + name(this.pendingState, this.pendingIsScaffold)
                + " @ " + this.pendingPos.toShortString());

            // 这次放置是不是「以辅助玻璃为基准面」？是的话立刻把玻璃拆掉
            BlockPos usedGlass = pendingScaffoldBase();

            onPlaced(this.pendingPos, this.pendingIsScaffold);
            BlockPos done = this.pendingPos;
            clearPending();
            this.failCount.remove(done);
            this.scanValid = false;

            if (usedGlass != null) {
                removeScaffoldNow(usedGlass);
            }
            return true;
        }

        // 没放上：重试有限次
        this.pendingTries++;
        this.pendingSentTick = -1;
        this.handWaitItem = null;

        if (this.pendingTries >= 4) {
            warn("放置失败 " + name(this.pendingState, this.pendingIsScaffold)
                + " @ " + this.pendingPos.toShortString()
                + "（已重试 " + this.pendingTries + " 次）：世界方块仍是 "
                + this.client.level.getBlockState(this.pendingPos).getBlock().getName().getString()
                + "，原因可能是距离/朝向/被阻挡/服务器拒绝");
            BlockPos fail = this.pendingPos;
            clearPending();
            markFailed(fail);
            this.scanValid = false;
            return true;
        }

        log("未放上，重试 " + this.pendingTries + " @ " + this.pendingPos.toShortString());
        return true;
    }

    private void abandonPending() {
        if (this.pendingPos != null) {
            BlockPos p = this.pendingPos;
            clearPending();
            markFailed(p);
            this.scanValid = false;
        }
    }

    /**
     * 本次放置若是「以辅助玻璃为基准面」，返回那块玻璃的位置；否则 null。
     * <p>放完就该立刻把它敲掉，避免辅助玻璃一直留在建筑里。</p>
     */
    private BlockPos pendingScaffoldBase() {
        if (this.pendingClicked == null || this.pendingIsScaffold) {
            return null;
        }
        return isScaffold(this.pendingClicked) ? this.pendingClicked : null;
    }

    /** 立刻拆除一块辅助玻璃（插到队首，只拆这一块，不连带动到搭桥队列）。 */
    private void removeScaffoldNow(BlockPos glass) {
        if (!breakScaffold.get()) {
            return;
        }

        if (!isScaffold(glass)) {
            return; // 已经被别的动作弄掉了
        }

        // 拆掉之前先清掉指向它的寻路/待拆记录，避免重复处理
        this.breakQueue.remove(glass);
        if (this.navTarget != null && this.navTarget.equals(glass)) {
            clearNav();
        }
        if (this.faceNavTarget != null && this.faceNavTarget.equals(glass)) {
            clearFaceNav();
        }

        log("基准面玻璃用完了 → 立刻拆除 " + glass.toShortString());
        enqueueBreak(glass);
    }

    private void clearPending() {
        this.pendingPos = null;
        this.pendingState = null;
        this.pendingClicked = null;
        this.pendingClickFace = null;
        this.pendingIsScaffold = false;
        this.pendingYaw = null;
        this.pendingPitch = null;
        this.pendingSentTick = -1;
        this.pendingTries = 0;
        this.handWaitStart = -1;
        this.handWaitItem = null;
        // 放置流程结束 → 释放「放置导航占用」，兜底导航此后可以正常接管
        this.placeNavSpot = null;
        this.placeNavActive = false;
    }

    /** 放置成功后：搭桥的真实方块落地了就安排拆桥。 */
    private void onPlaced(BlockPos pos, boolean wasScaffold) {
        if (wasScaffold) {
            return;
        }
        this.faceNavMissStreak = 0; // 有方块落地 → 导航不顺计数归零
        // 记下这一列：下一刀优先把同一列继续往上长完（实测 139/143 次就是紧接着同列续建）。
        this.lastPlacedColumn = new BlockPos(pos.getX(), 0, pos.getZ());

        // ★ 这里绝对不能 clearAllNav()。
        //   pumpPending()（处理上一格的放置结果）先于本 tick 的 place() 执行，
        //   而 place() 会为「下一格」建立放置导航。若在这里清导航，清掉的正是
        //   刚为下一格建好的 navTarget —— 玩家失去路线、不再移动，屏幕上的
        //   寻路目标与黄框一起消失（用户报告：「正常很多次放置，突然停住、两个框都消失」）。
        //   下一格往往就在附近，沿用现有导航即可；真需要换点时 navTicks 超时会自然切换。

        if (this.bridgeTarget != null && this.bridgeTarget.equals(pos)) {
            queueBridgeTeardown();
        }
    }

    /** 把桥上的脚手架排队拆除（从目标端往回拆，避免中途失去支撑）。 */
    private void queueBridgeTeardown() {
        if (breakScaffold.get()) {
            int queued = 0;
            for (int i = this.bridge.length - 1; i >= 0; i--) {
                BlockPos p = this.bridge[i];
                if (isScaffold(p) && !this.breakQueue.contains(p)) {
                    this.breakQueue.add(p);
                    queued++;
                }
            }
            log("排队拆除脚手架 " + queued + " 格");
        }
        giveUpBridge();
    }

    private String name(BlockState state, boolean isScaffold) {
        if (isScaffold) {
            return scaffoldBlock.get().getName().getString();
        }
        return state == null ? "?" : state.getBlock().getName().getString();
    }

    private boolean realPlaced(BlockPos pos, BlockState want) {
        if (want == null) {
            return !this.client.level.getBlockState(pos).canBeReplaced();
        }
        return this.client.level.getBlockState(pos).getBlock() == want.getBlock();
    }

    /** 取当前选中的投影；没选中则退回第一个启用中的投影。 */
    private SchematicPlacement findPlacement() {
        SchematicPlacementManager mgr = DataManager.getSchematicPlacementManager();
        if (mgr == null) {
            return null;
        }
        SchematicPlacement p = mgr.getSelectedSchematicPlacement();
        if (p == null) {
            List<SchematicPlacement> all = mgr.getAllSchematicsPlacements();
            if (all != null) {
                for (SchematicPlacement c : all) {
                    if (c != null && c.isEnabled()) {
                        p = c;
                        break;
                    }
                }
            }
        }
        return (p == null || !p.isEnabled()) ? null : p;
    }

    private String safeName(SchematicPlacement p) {
        try {
            return p.getName();
        } catch (Throwable t) {
            return "?";
        }
    }

    // ==================== 层范围 / 扫描 ====================

    private boolean collectRegions() {
        SchematicPlacement placement = findPlacement();
        if (placement == null) {
            return false;
        }

        for (Box box : placement.getSubRegionBoxes(RequiredEnabled.PLACEMENT_ENABLED).values()) {
            Bounds b = Bounds.of(box);
            if (b == null) {
                continue;
            }
            this.regions.add(b);
            this.minBuildY = Math.min(this.minBuildY, b.minY);
            this.maxBuildY = Math.max(this.maxBuildY, b.maxY);
        }

        if (this.regions.isEmpty()) {
            return false;
        }

        this.maxBuildY = Math.min(this.maxBuildY, this.client.level.getMaxY() - 1);

        if (respectLayerRange.get()) {
            int layerMax = DataManager.getRenderLayerRange().getLayerMax();
            log("Litematica 渲染层上界=" + layerMax);
            this.maxBuildY = Math.min(this.maxBuildY, layerMax);
        }

        return true;
    }

    private void scanLayer() {
        this.lastScanTick = this.tickCounter;
        this.deferredThisScan.clear();
        this.reachable.clear();
        this.unreachable.clear();
        this.nextTarget = null;
        this.nextState = null;
        this.layerBuiltCount = 0;

        WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) {
            this.scanValid = true;
            return;
        }

        LocalPlayer p = this.client.player;
        BlockPos pp = p.blockPosition();
        double reach = placeReach.get();
        double radius = buildRadius.get();
        double radiusSq = radius * radius;
        boolean limitRadius = radius > 0.0;

        int total = 0;
        int missingItem = 0;
        int outRadius = 0;
        this.triedLayer.clear();

        for (Bounds b : this.regions) {
            if (this.currentY < b.minY || this.currentY > b.maxY) {
                continue;
            }

            for (int x = b.minX; x <= b.maxX; x++) {
                for (int z = b.minZ; z <= b.maxZ; z++) {
                    BlockPos pos = new BlockPos(x, this.currentY, z);

                    BlockState want = schematic.getBlockState(pos);
                    if (!isBuildTarget(want)) {
                        continue;
                    }
                    if (matches(pos, want)) {
                        // 补建：这格已经建好了 → 从欠账单划掉
                        if (this.buildPass == 1) {
                            this.skipped.remove(pos);
                        }
                        this.layerBuiltCount++;
                        continue;
                    }
                    // 补建（第 2 遍）只处理欠账单里的格子，别的格子不重复扫
                    if (this.buildPass == 1 && !this.skipped.contains(pos)) {
                        continue;
                    }

                    total++;

                    if (limitRadius && pos.distSqr(pp) > radiusSq) {
                        outRadius++;
                        continue;
                    }

                    if (!hasItem(blockItem(want))) {
                        missingItem++;
                        if (debug.get() && !triedLayer.contains(pos)) {
                            log("缺材料：" + want.getBlock().getName().getString() + " @ " + pos.toShortString());
                        }
                        continue;
                    }

                    // ★ 可达判据必须和「实际放置」用的一致：以「已就位」为准，距离只作补充。
                    //   （放置那边现在还多要求一条「乙站位」——站不到目标上一格就先走过去；
                    //   走位由 place() 内部的 navigateAdjacent 负责，这里不必再抬高可达门槛，
                    //   否则「人还在路上」的格子会掉进 unreachable、被兜底导航抢着重排。）
                    //   原来这里只看「眼睛到落点 ≤ 2.5」，而铺地板时脚在 y=-59、目标在 y=-60，
                    //   眼位算出来约 2.7 > 2.5，于是几乎整层被判「需寻路」——
                    //   可达=1 / 需寻路=1023，每 tick 重新下发寻路、位置又不变，
                    //   形成「放弃当前寻路目标（已到达）→ 再寻路」的空转，一个方块都放不出。
                    //   实际放置那边早已改成 inPlace 优先，这里不同步就等于两套标准打架。
                    boolean reachableNow = isAdjacentTo(pos)
                        || p.getEyePosition().distanceTo(Vec3.atCenterOf(pos)) <= reach;

                    if (reachableNow) {
                        this.reachable.put(pos, want);
                    } else {
                        this.unreachable.put(pos, want);
                    }
                }
            }
        }

        this.scanValid = true;
        this.lastScanTotal = total;
        this.lastScanMissing = missingItem;
        this.lastScanOutRadius = outRadius;

        if (this.currentY != this.lastLoggedLayer) {
            this.lastLoggedLayer = this.currentY;
            log("扫描层 Y=" + this.currentY + " 待建=" + total
                + " 可达=" + this.reachable.size() + " 需寻路=" + this.unreachable.size()
                + " 缺材料=" + missingItem + " 超半径=" + outRadius);
        } else if (debug.get()) {
            logTrace("扫描层 Y=" + this.currentY + " 待建=" + total
                + " 可达=" + this.reachable.size() + " 需寻路=" + this.unreachable.size()
                + " 缺材料=" + missingItem);
        }

        // 队列空了、当前层还有漏斗待建 → 重排一条链（一次只排一条，做完再排下一条）
        if (this.chainTasks.isEmpty()) {
            // ★ 上一轮排的那条链建成了没有？没建成 → 把它的起点记下来，
            //   下次重排跳过它，否则会永远从同一格重来，同层其它格永远轮不到。
            if (this.lastChainStart != null) {
                BlockState w = schemStateOrNull(this.lastChainStart);
                BlockPos headDone = this.lastChainStart;

                if (w != null && !matches(headDone, w)) {
                    if (this.chainStartsFailed.add(headDone)) {
                        warn("漏斗链起点 " + headDone.toShortString()
                            + " 这一轮没建成 → 下次重排跳过它，先去做别的漏斗");
                    }
                } else {
                    this.chainStartsFailed.remove(headDone);
                }

                this.lastChainStart = null;
            }

            for (Bounds b : this.regions) {
                if (this.currentY < b.minY || this.currentY > b.maxY) {
                    continue;
                }
                refillChainTasks(b);
                break;
            }
        }

        pickTarget();

        if (this.nextTarget != null && debug.get()) {
            logTrace("选中目标 " + this.nextTarget.toShortString() + " → "
                + this.nextState.getBlock().getName().getString());
        }
    }

    /**
     * 取「同一列」的下一个待建格：从该列<b>最下面</b>往上找第一个还没建对的格子。
     *
     * <p>行为记录里 55 个多格列<b>全部</b>是严格自下而上建造（0 个自上而下），
     * 所以列内顺序必须是「先下后上」，不能从上往下补。</p>
     *
     * @return 该列最靠下的待建格；列已建完返回 null
     */
    private BlockPos lowestMissingInColumn(int x, int z) {
        WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
        if (sw == null) {
            return null;
        }

        BlockPos best = null;
        int bestY = Integer.MAX_VALUE;

        for (Bounds b : this.regions) {
            if (x < b.minX || x > b.maxX || z < b.minZ || z > b.maxZ) {
                continue;
            }

            for (int y = b.minY; y <= b.maxY; y++) {
                BlockPos pos = new BlockPos(x, y, z);

                BlockState want = sw.getBlockState(pos);
                if (!isBuildTarget(want) || matches(pos, want)) {
                    continue;
                }
                if (y < bestY) {
                    bestY = y;
                    best = pos;
                }
            }
        }

        return best;
    }

    /**
     * 该列的锚点是否<b>现在真的存在</b>——即「接着这一列往上长」时，正下方那块已经落地。
     *
     * <p>这是实测里 323 次放置<b>无一例外</b>满足的条件：基准方块要么本来就是实地
     * （66 次起头，点在 y=-61 的地面或 y=-60 的旧方块上），要么是本列自己上一格刚放好的
     * （257 次续建）。从来没有出现过悬空放置。</p>
     */
    private boolean columnAnchorExists(BlockPos pos) {
        BlockState below = this.client.level.getBlockState(pos.below());
        return !below.isAir() && !below.canBeReplaced();
    }

    /** 玩家身体（脚或头）是否占着该格。选目标时用它把「自己站着的格子」直接排除掉。 */
    private boolean playerOccupies(BlockPos pos) {
        if (pos == null || this.client.player == null) {
            return false;
        }
        return occupies(this.client.player, pos);
    }

    /**
     * 该格的水平四邻是否已有可依附的真实方块。
     *
     * <p>实测最新记录里 <b>64.6%</b> 的放置是横向延伸（点侧面），而竖向叠放只有 33.7%；
     * 环形管道这类结构本来就是横着连起来的。所以「水平有邻居」应当和「下方有支撑」
     * 一样算作合格基准。</p>
     */
    private boolean horizontalNeighborExists(BlockPos pos) {
        for (Direction d : Direction.values()) {
            if (!d.getAxis().isHorizontal()) {
                continue;
            }
            BlockState s = this.client.level.getBlockState(pos.relative(d));
            if (!s.isAir() && !s.canBeReplaced()) {
                return true;
            }
        }
        return false;
    }

    private void pickTarget() {
        this.nextTarget = null;
        this.nextState = null;

        BlockPos pp = this.client.player.blockPosition();
        BlockPos best = null;
        BlockState bestState = null;
        double bestDist = Double.MAX_VALUE;

        // B：同层还有「非电路」方块可以做时，先不选电路方块（结构先成型、电路最后放）。
        //   只在「现在够得着」的格子里判断——非电路的都走不到时，电路也照放，别自己卡自己。
        boolean deferCircuit = false;
        if (circuitLast.get()) {
            for (Map.Entry<BlockPos, BlockState> e : this.reachable.entrySet()) {
                BlockPos cp = e.getKey();
                if (this.deferredThisScan.contains(cp)
                    || this.failCount.getOrDefault(cp, 0) >= MAX_FAILURES) {
                    continue;
                }
                if (!isCircuit(e.getValue())) {
                    deferCircuit = true;
                    break;
                }
            }
        }

        // ★ 粘性：正在前往某格时，只要它还有效就继续选它。
        //   否则每 tick 都会重算「离玩家最近」的目标，而玩家一动「最近」就变了，
        //   于是目标在两个相隔很远的链段之间来回跳（真实故障：
        //   -52,-59,151 与 -53,-59,160 相隔 9 格，两者反复互相抢，玩家来回走却都不放）。
        // ★ 层纪律（B1）：粘性源 navTarget 存的常常是「站位格」——navigateAdjacent
        //   会把 navTarget 设成 findAdjacentSpot 的结果，而站位格永远比目标高一层
        //   （isAdjacentSpot 硬性要求 dy>=1）。拿它当建造目标，就会在最下层还没建完时
        //   去建上一层（真实故障：Y=-60 还剩 49 格没建，熔炉被放到 -59）。
        //   所以粘性只认「当前层」的格子；被忽略掉的那格由 keepTask 接着做，不丢活。
        if (this.navTarget != null && this.navTarget.getY() != this.currentY && debug.get()) {
            logTrace("[逐层] 导航目标 " + this.navTarget.toShortString() + " 属于 Y="
                + this.navTarget.getY() + " ≠ 当前层 Y=" + this.currentY + " → 不当建造目标");
        }

        BlockPos navSticky = this.navTarget != null && this.navTarget.getY() == this.currentY
            ? this.navTarget : null;
        BlockPos sticky = this.pendingPos != null ? this.pendingPos : navSticky;

        if (sticky != null
            && sticky.getY() == this.currentY
            && !this.deferredThisScan.contains(sticky)
            && !playerOccupies(sticky)
            && this.failCount.getOrDefault(sticky, 0) < MAX_FAILURES) {
            BlockState sw = this.reachable.get(sticky);

            if (sw == null) {
                sw = schemStateOrNull(sticky); // 链上可建格可能不在 reachable 里
            }

            if (sw != null && isBuildTarget(sw) && !matches(sticky, sw)
                && hopperReadyToPlace(sticky, sw)
                && !(deferCircuit && isCircuit(sw))) {
                if (selectTarget(sticky, sw) && debug.get()) {
                    logTrace("沿用当前目标 " + sticky.toShortString() + "（保持粘性，避免来回跳）");
                }
                return;
            }
        }

        // ★ 漏斗链：按「任务队列」执行，一次只做一条链，从头做到尾。
        //
        //   实测 285 次建造里，连续两刀漏斗的水平间距 173/188 = 92% 都在 1 格以内，
        //   跳远（>3 格）只有 3 次——也就是说人**一次只沿着一条链一格接一格地建**，
        //   绝不会建一半跑去建另一条链。
        //
        //   之前每 tick 都按「离玩家最近」重挑目标，玩家一动「最近」就变，
        //   于是目标在相隔 9 格的两个链段之间反复跳（真实故障）。改成队列后，
        //   选定一条链就一路做下去，中途需要别的方块（例如链头对着熔炉）就插到队首，
        //   做完继续原来的链。
        if (!this.chainTasks.isEmpty()) {
            ChainPick task = this.chainTasks.peek();

            // 这一格已经建好 / 已经不可建 → 出队
            BlockState taskWorld = this.client.level.getBlockState(task.pos);

            if (!taskWorld.isAir() && !taskWorld.canBeReplaced()) {
                this.chainTasks.poll();
                pickTarget();
                return;
            }

            // ★ 失败次数已满 / 被玩家占着：**不许再无声把格子丢出队列**。
            //   真实故障（autobuild_20261007_182651 尾部 t1914–t1943）：24、25 就是被这里
            //   悄悄踢掉的，后面 23 拿 24 当地基、24 已经不在队列里 → 7 步原地不动到超时；
            //   而 markDeferred 的「让位转队尾」只管让位，管不到这三处丢弃。
            //   现在改成：先转到队尾，让同链后面的格子（基准已经建好的）有机会上；
            //   转满一整圈还是它 → 点名移出队列，不再无声。
            if (this.failCount.getOrDefault(task.pos, 0) >= MAX_FAILURES
                || playerOccupies(task.pos)) {
                this.chainDeferStreak++;

                if (this.chainDeferStreak > this.chainTasks.size()) {
                    warn("漏斗链队头 " + task.pos.toShortString() + "（失败 "
                        + this.failCount.getOrDefault(task.pos, 0) + " 次"
                        + (playerOccupies(task.pos) ? "／被玩家占着" : "")
                        + "）转过一整圈仍建不掉 → 移出队列，还剩 "
                        + (this.chainTasks.size() - 1) + " 步");
                    this.chainTasks.poll();
                    this.chainDeferStreak = 0;
                } else {
                    ChainPick moved = this.chainTasks.poll();
                    this.chainTasks.addLast(moved);
                    log("漏斗链队头 " + task.pos.toShortString() + " 失败次数已满／被占用 → 出队挪到队尾"
                        + "（剩 " + this.chainTasks.size() + " 步），本轮接着挑链上基准已建好的下一格");
                }

                pickTarget();
                return;
            }

            // 层纪律（B3）：链里混进了别的层的格子 → 出队，它的层轮到时自会重排。
            if (task.pos.getY() != this.currentY) {
                log("[逐层] 漏斗链队列 " + task.pos.toShortString() + " 属于 Y=" + task.pos.getY()
                    + " ≠ 当前层 Y=" + this.currentY + " → 出队，先做本层");
                this.chainTasks.poll();
                pickTarget();
                return;
            }

            // 漏斗的前置：它朝向处那一格若投影要放「非漏斗」且还没建，就先把它建了
            if (isHopper(task.want)) {
                Direction facing = hopperFacing(task.want);
                BlockPos at = facing == null ? null : task.pos.relative(facing);
                BlockState atWorld = at == null ? null : this.client.level.getBlockState(at);

                if (at != null && (atWorld.isAir() || atWorld.canBeReplaced())
                    && !isScheduledHopperAt(at) && isScheduledAt(at)) {
                    BlockState atWant = schemStateOrNull(at);

                    if (atWant != null && isBuildTarget(atWant)) {
                        if (at.getY() != this.currentY) {
                            // 层纪律（B3）：基准在别的层，本层不接管（那一轮到时自会建）
                            log("[逐层] 漏斗 " + task.pos.toShortString() + " 的基准 "
                                + at.toShortString() + " 属于 Y=" + at.getY()
                                + " ≠ 当前层 Y=" + this.currentY + " → 本层不接管");
                        } else {
                            log("漏斗 " + task.pos.toShortString() + " 的基准 " + at.toShortString()
                                + " 投影要放 " + atWant.getBlock().getName().getString()
                                + " → 插到队首，先把它放了再回来接这条链");
                            this.chainTasks.push(new ChainPick(at, atWant));

                            if (selectTarget(at, atWant)) {
                                return;
                            }
                        }
                    }
                }
            }

            if (selectTarget(task.pos, task.want)) {
                if (debug.get()) {
                    logTrace("按队列执行 " + task.pos.toShortString()
                        + "（剩余 " + this.chainTasks.size() + " 步）");
                }
                return;
            }
        }

        // ★ 在途目标（B2）：粘性源因跨层被忽略后，别把「正在做的那一格」也丢了——
        //   否则每轮重挑最近的格子，在途目标会来回跳（与粘性当初要解决的旧故障同源）。
        //   位置刻意放在「漏斗链队列」之后：链的优先级不能被它抢走。
        if (this.keepTask != null
            && this.keepTask.getY() == this.currentY
            && !this.deferredThisScan.contains(this.keepTask)
            && !playerOccupies(this.keepTask)
            && this.failCount.getOrDefault(this.keepTask, 0) < MAX_FAILURES) {
            BlockState kw = this.reachable.get(this.keepTask);

            if (kw == null) {
                kw = schemStateOrNull(this.keepTask);
            }

            if (kw != null && isBuildTarget(kw) && !matches(this.keepTask, kw)
                && hopperReadyToPlace(this.keepTask, kw)
                && hasReadySupport(this.keepTask, kw)
                && !(deferCircuit && isCircuit(kw))
                && selectTarget(this.keepTask, kw)) {
                if (debug.get()) {
                    logTrace("继续在途目标 " + this.keepTask.toShortString()
                        + "（本层 Y=" + this.currentY + "）");
                }
                return;
            }
        }

        // ★ 建造单位是「列」，不是「层」：
        //   实测同一列两次放置的序号间隔中位数 = 1（143 次里 139 次是紧接着完成的），
        //   说明操作者的习惯是「走到某列旁边 → 把这一列从下往上长到位 → 再换下一列」。
        //   所以第 0 优先级是：如果上一刀刚放完的那一列还没建完，继续把这一列做掉。
        if (this.lastPlacedColumn != null) {
            BlockPos next = lowestMissingInColumn(this.lastPlacedColumn.getX(), this.lastPlacedColumn.getZ());

            if (next != null && this.reachable.containsKey(next)
                && !this.deferredThisScan.contains(next)
                && !playerOccupies(next)
                && !(deferCircuit && isCircuit(this.reachable.get(next)))
                && this.failCount.getOrDefault(next, 0) < MAX_FAILURES) {
                if (selectTarget(next, this.reachable.get(next))) {
                    return;
                }
            }
        }

        // ★ 从「最外圈」开始建造：
        //   环形层级 ring = 该格到本层外接矩形边界的最小距离（外圈=0，往里递增）。
        //   优先挑当前能到的、ring 最小的那些格子——即先把本层外沿围一圈，再往里填。
        //   这样玩家始终在被建区域的外侧作业，不会一上来就被自己刚建的方块围在中间。
        int ringLimit = this.reachable.isEmpty()
            ? 0
            : this.reachable.keySet().stream().mapToInt(this::ringOf).min().orElse(0);

        // 只在「下方基准已落地」的候选里挑，保证每一刀踩的都是真实存在的面（实测 323/323）。
        for (int pass = 0; pass < 3 && best == null; pass++) {
            for (Map.Entry<BlockPos, BlockState> e : this.reachable.entrySet()) {
                BlockPos pos = e.getKey();

                if (this.deferredThisScan.contains(pos)
                    || this.failCount.getOrDefault(pos, 0) >= MAX_FAILURES) {
                    continue;
                }

                // B：结构还没建完时先不放电路方块
                if (deferCircuit && isCircuit(e.getValue())) {
                    continue;
                }

                // ★ 玩家正占着的格子直接跳过，而不是「选中它再想办法让开」。
                //   实测玩家就是站在目标层的地面上作业的，所以「占着待放格」是常态；
                //   若选中后才让开，让不开就会每 tick 重选同一个目标 → 死循环（最后一份
                //   自动建造日志里 29 tick 一次包都没发出去，就是卡在这里）。
                if (playerOccupies(pos)) {
                    continue;
                }

                // 第一遍：最外圈 + 基准已落地（最贴近实测习惯）
                if (pass == 0 && (ringOf(pos) > ringLimit || !columnAnchorExists(pos))) {
                    continue;
                }
                // 第二遍：任意圈 + 基准已落地 + 水平有邻居（水平延伸优先，实测 64.6% 是横向）
                if (pass == 1 && !(columnAnchorExists(pos) || horizontalNeighborExists(pos))) {
                    continue;
                }
                // 第三遍：放宽到全部（悬空目标交给搭桥逻辑处理）

                double d = pos.distSqr(pp);
                if (d < bestDist) {
                    bestDist = d;
                    best = pos;
                    bestState = e.getValue();
                }
            }
        }

        if (best != null && debug.get()) {
            logTrace("选中目标 " + best.toShortString() + "（第 " + ringOf(best)
                + " 圈，距玩家 " + (int) Math.sqrt(bestDist) + " 格）");
        }

        // 大箱子防死锁：若最近目标是「搭档半（坐标较大者）」且主箱半仍在待建，
        // 优先改选主箱半先建。
        if (best != null && isChest(bestState)) {
            Direction cd = findScheduledChestNeighborDir(best);
            if (cd != null) {
                BlockPos partner = best.relative(cd);
                BlockPos primary = best.compareTo(partner) < 0 ? best : partner;
                if (!best.equals(primary) && !isChest(this.client.level.getBlockState(primary))) {
                    WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
                    BlockState ps = sw == null ? null : sw.getBlockState(primary);
                    if (ps != null && isBuildTarget(ps)) {
                        best = primary;
                        bestState = ps;
                    }
                }
            }
        }

        // 若最近的目标「所需的依附方块还没建好」（典型：漏斗连成一排），
        // 优先挑一个附件已经存在的目标，让整条链从有依托的一端逐个收敛，
        // 而不是一直在同一格上空等。
        if (best != null && !hasReadySupport(best, bestState)) {
            for (Map.Entry<BlockPos, BlockState> e : this.reachable.entrySet()) {
                BlockPos pos = e.getKey();

                if (this.deferredThisScan.contains(pos)
                    || this.failCount.getOrDefault(pos, 0) >= MAX_FAILURES) {
                    continue;
                }
                if (deferCircuit && isCircuit(e.getValue())) {
                    continue;
                }
                if (!hasReadySupport(pos, e.getValue())) {
                    continue;
                }

                double d = pos.distSqr(pp);
                if (d < bestDist * 4.0) { // 别为了"有依托"跑到太远的地方
                    best = pos;
                    bestState = e.getValue();
                    bestDist = d;
                    break;
                }
            }
        }

        if (best != null) {
            selectTarget(best, bestState);
            return;
        }

        if (!this.reachable.isEmpty() && this.tickCounter % 200 == 0) {
            warn("层 Y=" + this.currentY + "：可达目标 " + this.reachable.size()
                + " 个但全部连续失败 " + MAX_FAILURES + " 次，已跳过。请检查材料/位置是否被阻挡。");
        }
    }

    /**
     * 统一的「选中目标」入口：<b>只允许选当前层的格子</b>，并顺手记下在途目标。
     *
     * <p>逐层纪律（B 组改动的总闸）。扫描本身只扫 {@link #currentY}，但通往目标的路径上有
     * 三处天生可能跑到别的层去：粘性源 {@code navTarget}（存的是<b>站位格</b>，恒在
     * currentY+1）、漏斗朝向处那一格（facing 朝下时是 currentY-1）、漏斗链沿朝向上溯。
     * 任一处直接赋给 {@link #nextTarget}，表现就是「最下层还没建完就开始建第二层」。</p>
     *
     * @return 是否成功选中（false = 这一格不属于当前层，调用方继续往下挑）
     */
    private boolean selectTarget(BlockPos pos, BlockState want) {
        if (pos == null || want == null) {
            return false;
        }

        if (pos.getY() != this.currentY) {
            if (debug.get()) {
                logTrace("[逐层] 跳过 " + pos.toShortString() + "（Y=" + pos.getY()
                    + " ≠ 当前层 Y=" + this.currentY + "）");
            }
            return false;
        }

        this.nextTarget = pos;
        this.nextState = want;
        this.keepTask = pos;
        return true;
    }

    /**
     * 该格在本层中的「环形层级」：到本层外接矩形边界的最小距离。
     * <p>外圈 = 0，往里递增。建造顺序就是先 0 圈（外沿）再逐圈向内。</p>
     */
    private int ringOf(BlockPos pos) {
        int ring = Integer.MAX_VALUE;

        for (Bounds b : this.regions) {
            if (this.currentY < b.minY || this.currentY > b.maxY) {
                continue;
            }
            if (pos.getX() < b.minX || pos.getX() > b.maxX
                || pos.getZ() < b.minZ || pos.getZ() > b.maxZ) {
                continue;
            }

            int r = Math.min(
                Math.min(pos.getX() - b.minX, b.maxX - pos.getX()),
                Math.min(pos.getZ() - b.minZ, b.maxZ - pos.getZ()));
            ring = Math.min(ring, r);
        }

        return ring == Integer.MAX_VALUE ? 0 : ring;
    }

    /** 该目标现在是否已有一个「真的存在」的依附方块可用（漏斗看朝向处，其它看任意邻居）。 */
    private boolean hasReadySupport(BlockPos pos, BlockState want) {
        if (isHopper(want)) {
            Direction facing = hopperFacing(want);
            if (facing == null) {
                return false;
            }
            BlockState s = this.client.level.getBlockState(pos.relative(facing));
            return !s.isAir() && !s.canBeReplaced();
        }

        for (Direction d : Direction.values()) {
            BlockState s = this.client.level.getBlockState(pos.relative(d));
            if (!s.isAir() && !s.canBeReplaced()) {
                return true;
            }
        }
        return false;
    }

    private boolean layerDone() {
        if (this.nextTarget != null || !this.reachable.isEmpty() || !this.unreachable.isEmpty()) {
            return false;
        }

        WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) {
            return false;
        }

        for (Bounds b : this.regions) {
            if (this.currentY < b.minY || this.currentY > b.maxY) {
                continue;
            }
            for (int x = b.minX; x <= b.maxX; x++) {
                for (int z = b.minZ; z <= b.maxZ; z++) {
                    BlockPos pos = new BlockPos(x, this.currentY, z);
                    BlockState want = schematic.getBlockState(pos);
                    if (isBuildTarget(want) && !matches(pos, want)) {
                        // 补建（第 2 遍）只看欠账单里的格子：别的格子不再阻断推进
                        if (this.buildPass == 1 && !this.skipped.contains(pos)) {
                            continue;
                        }
                        if (debug.get()) {
                            logTrace("层未完成：" + pos.toShortString() + " 需要 "
                                + want.getBlock().getName().getString() + "，实际 "
                                + this.client.level.getBlockState(pos).getBlock().getName().getString());
                        }
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private boolean nextLayer() {
        if (this.currentY >= this.maxBuildY) {
            // D：顶层走完但还欠着账 → 进入补建（第 2 遍，只做欠账单里的格子）
            if (!this.skipped.isEmpty() && this.buildPass == 0) {
                int owed = this.skipped.size();
                this.buildPass = 1;
                this.currentY = this.minBuildY + layerOffset.get();
                this.failCount.clear();
                this.faceNavFails.clear();
                this.lastPlacedColumn = null;
                this.chainTasks.clear();
                this.chainStartsFailed.clear();
                this.lastChainStart = null;
                this.stallTicks = 0;
                this.dryRunWarned.clear();
                this.lastLoggedLayer = Integer.MIN_VALUE;
                log("顶层 Y=" + this.maxBuildY + " 走完 → 还欠 " + owed + " 格，进入补建："
                    + "回 Y=" + this.currentY + " 只处理欠账单里的 " + this.skipped.size() + " 格");
                return true;
            }

            if (!this.skipped.isEmpty()) {
                reportSkipped();
                flushLog(true);
                toggle();
                return false;
            }

            log("全部完成：最高层 Y=" + this.maxBuildY);
            flushLog(true);
            info("自动建造完成，投影已全部建好。");
            toggle();
            return false;
        }
        int done = this.currentY;
        this.currentY++;
        this.failCount.clear();
        this.faceNavFails.clear();
        this.lastPlacedColumn = null; // 换层 → 列连续性重新开始
        this.chainTasks.clear();      // 漏斗链任务队列按层重建
        this.chainDeferStreak = 0;
        this.chainStartsFailed.clear();
        this.lastChainStart = null;
        this.stallTicks = 0;
        this.dryRunWarned.clear();    // 新的一层，允许把「放不下去的原因」重新报一遍
        log("第 " + done + " 层完成 → 进入 Y=" + this.currentY);
        return true;
    }

    /**
     * D：本层推不动 → 把这层还没建好的格子全部记入欠账单、取消寻路、进下一层。
     *
     * <p>这是「不再死等」的关键：层完成是硬门槛时，走不到的格子会让模块永远停在第一层
     * （真实故障：9/19 日志可达 9→0、不可达 820，跑到被手动停用）。</p>
     */
    private void parkLayer() {
        WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
        int added = 0;

        if (schematic != null) {
            for (Bounds b : this.regions) {
                if (this.currentY < b.minY || this.currentY > b.maxY) {
                    continue;
                }
                for (int x = b.minX; x <= b.maxX; x++) {
                    for (int z = b.minZ; z <= b.maxZ; z++) {
                        BlockPos pos = new BlockPos(x, this.currentY, z);
                        BlockState want = schematic.getBlockState(pos);
                        if (isBuildTarget(want) && !matches(pos, want) && this.skipped.add(pos)) {
                            added++;
                        }
                    }
                }
            }
        }

        warn("层 Y=" + this.currentY + " 推不动（连续 " + STALL_TICKS_LIMIT
            + " tick 玩家原地不动、无任何进展）→ 记入欠账 " + added + " 格，先进下一层。"
            + "本层待建=" + this.lastScanTotal + " 可达=" + this.reachable.size()
            + " 需寻路=" + this.unreachable.size() + " 缺材料=" + this.lastScanMissing
            + " 超半径=" + this.lastScanOutRadius + "；欠账合计=" + this.skipped.size());

        BaritoneBridge.cancel(this.baritone);
        clearAllNav();

        if (nextLayer()) {
            this.scanValid = false;
            clearPending();
        }
    }

    /** D：补建后仍没建完 → 把欠账清单报出来并停机，不再空转。 */
    private void reportSkipped() {
        int total = this.skipped.size();
        StringBuilder head = new StringBuilder();
        int shown = 0;

        for (BlockPos p : this.skipped) {
            if (shown >= 20) break;
            if (shown > 0) head.append(", ");
            head.append(p.toShortString());
            shown++;
        }

        warn("补建后仍欠 " + total + " 格没有建成 → 停止自动建造。前 "
            + shown + " 格：" + head + (total > shown ? " …（完整清单见日志）" : ""));

        for (BlockPos p : this.skipped) {
            BlockState w = schemStateOrNull(p);
            log("  欠账 " + p.toShortString() + " 需要 "
                + (w == null ? "?" : w.getBlock().getName().getString())
                + "，现在是 " + this.client.level.getBlockState(p).getBlock().getName().getString());
        }

        info("自动建造停止：还有 %d 格没能建成，清单已写入日志。", total);
    }

    // ==================== 方块比较 ====================

    private boolean isBuildTarget(BlockState want) {
        return want != null && !want.isAir() && want.getBlock().asItem() != Items.AIR;
    }

    /** 只比较「方块本体 + 朝向类属性」，因此流体/含水、容器内容物、红石状态天然被忽略。 */
    private boolean matches(BlockPos pos, BlockState want) {
        BlockState cur = this.client.level.getBlockState(pos);
        if (cur.getBlock() != want.getBlock()) {
            return false;
        }
        for (Property<?> prop : want.getProperties()) {
            if (!isComparedProperty(want, prop)) {
                continue;
            }
            if (!cur.hasProperty(prop)) {
                return false;
            }
            if (!sameValue(want, cur, prop)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 该属性是否参与「是否已一致」的比较。
     * <p>除了普通方向类属性，箱子的朝向存在 {@code ROTATION}（0-15）里，
     * 不单独比较就永远发现不了「箱子朝向不对」，也就永远不会纠正。</p>
     */
    private boolean isComparedProperty(BlockState want, Property<?> prop) {
        if (isOrientationProperty(prop)) {
            return true;
        }
        return isChest(want) && prop == net.minecraft.world.level.block.state.properties.BlockStateProperties.ROTATION_16;
    }

    /** 朝向不一致时给出可读原因，便于排查「方块放上去了但朝向不对」。 */
    private String mismatchReason(BlockPos pos, BlockState want) {
        BlockState cur = this.client.level.getBlockState(pos);
        if (cur.getBlock() != want.getBlock()) {
            return "方块不同（需要 " + want.getBlock().getName().getString()
                + "，实际 " + cur.getBlock().getName().getString() + "）";
        }
        for (Property<?> prop : want.getProperties()) {
            if (!isComparedProperty(want, prop)) {
                continue;
            }
            if (!cur.hasProperty(prop) || !sameValue(want, cur, prop)) {
                return "朝向不一致 " + prop.getName()
                    + "（需要 " + (want.hasProperty(prop) ? want.getValue(prop) : "?")
                    + "，实际 " + (cur.hasProperty(prop) ? cur.getValue(prop) : "?") + "）";
            }
        }
        return "未知";
    }

    private boolean isOrientationProperty(Property<?> prop) {
        if (prop instanceof EnumProperty<?> ep) {
            Class<?> t = ep.getValueClass();
            return t == Direction.class || t == SlabType.class || t == Half.class;
        }
        return false;
    }

    private <T extends Comparable<T>> boolean sameValue(BlockState a, BlockState b, Property<T> prop) {
        return a.getValue(prop).equals(b.getValue(prop));
    }

    private boolean hasSupport(BlockPos pos) {
        BlockState below = this.client.level.getBlockState(pos.below());
        return !below.isAir() && !below.canBeReplaced();
    }

    // ==================== A：试摆（用原版放置规则预演） ====================

    /**
     * 试摆结果：一组「点哪个方块的哪个面、玩家面朝 yaw、俯仰 pitch」，
     * 按它发放置包，方块正好落出投影要的状态。
     *
     * @param supported 是否至少找到一个可点击的支撑面（false = 六个邻居里没东西可点）
     */
    private record PlacePlan(BlockPos clickPos, Direction clickFace, Float yaw, Float pitch,
                             boolean supported, String why) {
        boolean ok() {
            return clickPos != null;
        }
    }

    /**
     * 试摆：用<b>原版自己的放置规则</b>推算「点 clickPos 的哪个面、玩家面朝 yaw、俯仰 pitch」时，
     * want 这个方块落地后到底是什么状态，据此挑出能落出投影朝向的那一组。
     *
     * <p>游戏层面的动机：方块朝向有三种决定方式——
     * ① 看你点的那个面（漏斗）；② 看你站着时脸朝哪（中继器/比较器/楼梯只看水平朝向，
     * 发射器/投掷器/观察者还要看俯仰）；③ 由邻居自己连出来（红石粉、栅栏、铁轨）。
     * 之前只有箱子/容器强制视角，其余全靠「点朝向侧的邻居」去撞，撞错了就是
     * 「放错朝向 → 挖掉重放 → 再放错」。这里不硬编码任何方块规则，
     * 而是直接问原版：这样放会落出什么朝向。</p>
     *
     * <p>只有「试摆成功」才会真的放；试摆失败只给出可读原因，绝不盲放。</p>
     */
    private PlacePlan dryRunPlace(BlockPos pos, BlockState want, Direction preferred) {
        Direction facing = orientationSide(want);

        // 候选顺序：先试「期望朝向那一侧」的邻居，再试其余方向（与 tryPlaceWithSupport 一致）
        List<Direction> faces = new ArrayList<>(6);
        if (preferred != null) {
            faces.add(preferred);
        }
        for (Direction d : Direction.values()) {
            if (d != preferred) {
                faces.add(d);
            }
        }

        boolean anyFace = false;

        for (Direction face : faces) {
            BlockPos nb = pos.relative(face);
            BlockState nbState = this.client.level.getBlockState(nb);

            // 准入与 tryNeighbor 一致：非空气、无流体、不可替换 = 真的点得到
            if (nbState.isAir() || !nbState.getFluidState().isEmpty() || nbState.canBeReplaced()) {
                continue;
            }
            anyFace = true;

            Direction clickFace = face.getOpposite();
            Vec3 fp = Vec3.atCenterOf(nb)
                .add(offX(clickFace) * 0.5, offY(clickFace) * 0.5, offZ(clickFace) * 0.5);

            // 试摆时的潜行状态必须与真正发包时一致，否则容器/按钮这类会试错
            boolean chestContext = isChest(nbState) || findChestNeighborDir(pos) != null;
            boolean sneak = alwaysSneak.get()
                || (sneakForContainers.get() && (CONTAINERS.contains(nbState.getBlock()) || chestContext));

            for (float yaw : yawCandidates(want, fp)) {
                for (float pitch : pitchCandidates(want, fp)) {
                    BlockState got = simulatePlacement(nb, clickFace, fp, yaw, pitch, sneak, want);

                    if (!stateMatches(want, got)) {
                        continue;
                    }
                    if (!want.canSurvive(this.client.level, pos)) {
                        continue;
                    }

                    // 有朝向的方块：把试出来的 yaw/pitch 带过去强制执行；
                    // 无朝向的方块：不强制，交给 aimLook 按落点自然算（与原行为一致）。
                    return new PlacePlan(nb, clickFace,
                        facing == null ? null : yaw,
                        facing == null ? null : pitch,
                        true, null);
                }
            }
        }

        if (!anyFace) {
            return new PlacePlan(null, null, null, null, false, "六个邻居里没有可点的支撑面");
        }
        return new PlacePlan(null, null, null, null, true, dryRunWhy(pos, want));
    }

    /** 试摆的 yaw 候选：有朝向的方块把 4 个水平方向都试一遍（不预设原版的正反约定）。 */
    private float[] yawCandidates(BlockState want, Vec3 fp) {
        Direction facing = orientationSide(want);
        if (facing == null) {
            return new float[]{ aimYaw(fp) };
        }
        float first = yawForFacing(facing);
        return new float[]{ first, (first + 90f) % 360f, (first + 180f) % 360f, (first + 270f) % 360f };
    }

    /** 试摆的 pitch 候选：先按落点自然俯仰；朝上/朝下的方块还要试平视与竖直。 */
    private float[] pitchCandidates(BlockState want, Vec3 fp) {
        Direction facing = orientationSide(want);
        if (facing == null) {
            return new float[]{ aimPitch(fp) };
        }
        return new float[]{ aimPitch(fp), 0f, -90f, 90f };
    }

    /**
     * 真正问一次原版：按这个点击面 + 视角，want 落地后是什么状态。
     * <p>期间临时改玩家 yaw/pitch/潜行，用完立即还原（同 tick 内、不发包，无副作用）。</p>
     */
    private BlockState simulatePlacement(BlockPos clickPos, Direction clickFace, Vec3 fp,
                                         float yaw, float pitch, boolean sneak, BlockState want) {
        LocalPlayer p = this.client.player;
        float oldYaw = p.getYRot();
        float oldPitch = p.getXRot();
        boolean oldSneak = p.isShiftKeyDown();

        try {
            p.setYRot(yaw);
            p.setXRot(pitch);
            p.setShiftKeyDown(sneak);

            Item it = blockItem(want);
            ItemStack stack = it instanceof BlockItem bi ? bi.getDefaultInstance() : ItemStack.EMPTY;
            BlockHitResult hit = new BlockHitResult(fp, clickFace, clickPos, false);
            BlockPlaceContext ctx = new BlockPlaceContext(
                p, InteractionHand.MAIN_HAND, stack, hit);

            return want.getBlock().getStateForPlacement(ctx);
        } catch (Throwable t) {
            if (debug.get()) {
                logTrace("试摆异常 @ " + clickPos.toShortString() + "：" + t);
            }
            return null;
        } finally {
            p.setYRot(oldYaw);
            p.setXRot(oldPitch);
            p.setShiftKeyDown(oldSneak);
        }
    }

    /** 试摆状态与投影状态是否一致（与 {@link #matches} 同一套「参与比较的属性」规则）。 */
    private boolean stateMatches(BlockState want, BlockState got) {
        if (got == null || got.getBlock() != want.getBlock()) {
            return false;
        }
        for (Property<?> prop : want.getProperties()) {
            if (!isComparedProperty(want, prop)) {
                continue;
            }
            if (!got.hasProperty(prop)) {
                return false;
            }
            if (!sameValue(want, got, prop)) {
                return false;
            }
        }
        return true;
    }

    /** 试摆失败时，把「为什么」说清楚——这是 A 的主要产出：把「放不了」变成「为什么放不了」。 */
    private String dryRunWhy(BlockPos pos, BlockState want) {
        if (!want.canSurvive(this.client.level, pos)) {
            return "放置前提不满足（" + want.getBlock().getName().getString()
                + " 依附的方块还没到位，例如脚下不是完整实心面）";
        }
        Direction facing = orientationSide(want);
        if (facing != null) {
            return "试摆不出朝向：需要朝" + dirCn(facing)
                + "，点遍六个支撑面、试过 4 个水平朝向与俯仰都落不出这个朝向";
        }
        return "试摆结果与投影不一致（朝向类属性对不上）";
    }

    /** 同一格的原因每层只完整报一次，避免每 tick 刷屏。 */
    private void warnDryRunOnce(BlockPos pos, String why) {
        if (!this.dryRunWarned.add(pos)) {
            return;
        }
        String line = why + " @ " + pos.toShortString();
        if (this.dryRunWarned.size() <= 10) {
            warn(line);
        } else {
            log(line); // 仍写文件，只是不在聊天栏刷屏
        }
    }

    // ==================== 放置 ====================

    private boolean hasPending() {
        return this.pendingPos != null;
    }

    /**
     * 放置一个方块。
     *
     * <p>核心是「找支撑」：任何方块都必须贴着一个已存在的方块的面放下，所以先在
     * <b>pos 的六个邻居</b>里找可点击的面（优先匹配朝向），找不到才用脚手架临时造一个支撑。</p>
     */
    private void place(BlockPos pos, BlockState want) {
        if (want == null || matches(pos, want)) {
            return;
        }

        // 标记「放置流程正在进行」→ 兜底导航 navigate() 全程不会去抢 Baritone。
        // 跨 tick 有效（等放置结果那几个 tick 也属于放置流程），
        // 由 beginPlace 置位、放置成功/放弃时清除。
        this.placeNavActive = true;

        // 占位限制：只针对「这一格」——玩家自己不能站在马上要放的位置里。
        // 其它投影格子（无论建好没建好）都不限制玩家站位。
        if (ensureNotOnTarget(pos)) {
            return;
        }

        if (!this.client.level.getBlockState(pos).canBeReplaced()) {
            BlockState cur = this.client.level.getBlockState(pos);

            // 占据了投影位置的是「完全不同的方块」→ 先挖掉它，再放正确的
            if (cur.getBlock() != want.getBlock()) {
                beginMineWrongBlock(pos, want);
                return;
            }

            // 方块类型对、只是朝向不对 → 也挖掉重放（当前层由本模块负责纠正）
            //
            // ★ 必须记失败次数：这条路径原本不计入 failCount，于是
            //   「挖掉 → 重放 → 还是错 → 再挖」会无限循环，连 D 的「推不动」计时都抓不到
            //   （它一直在有目标地干活）。记上 8 次后由 pickTarget 跳过、再由 D 记入欠账。
            log("投影位置 " + pos.toShortString() + " 方块正确但朝向不对："
                + mismatchReason(pos, want) + " → 挖掉重放");
            markFailed(pos);
            beginMineWrongBlock(pos, want);
            return;
        }

        boolean hopper = isHopper(want);

        // 漏斗有专门的朝向处理路径（朝向不可妥协，必须点它朝向那一侧的支撑）
        if (hopper) {
            placeHopper(pos, want);
            return;
        }

        // 箱子/陷阱箱：朝向由玩家 yaw 决定，且大箱子必须以上一个箱子的面为基准面
        if (isChest(want)) {
            placeChest(pos, want);
            return;
        }

        // ★ A：先「试摆」——用原版自己的放置规则推算「点哪个面、面朝哪」才会落出投影要的朝向。
        //   漏斗/箱子这两条路行为已被实测验证，保持不动；其余方块一律先试摆。
        PlacePlan plan = dryRunPlace(pos, want, orientationSide(want));

        if (plan != null && plan.ok()) {
            if (debug.get()) {
                logTrace("试摆成功 " + want.getBlock().getName().getString() + " @ "
                    + pos.toShortString() + " → 点 " + plan.clickPos().toShortString()
                    + " 的 " + plan.clickFace() + " 面，yaw=" + plan.yaw() + " pitch=" + plan.pitch());
            }
            beginPlace(pos, want, plan.clickPos(), plan.clickFace(), false, plan.yaw(), plan.pitch());
            return;
        }

        if (plan != null && plan.supported()) {
            // B：本格自己的放置前提没满足（典型：中继器/比较器脚下不是完整实心面）
            //   → 这不是「失败」，是「它依附的方块还没建好」：让位等支撑，别烧失败次数。
            if (!want.canSurvive(this.client.level, pos)) {
                warnDryRunOnce(pos, "放不下去：" + dryRunWhy(pos, want) + " → 等它依附的方块先建好");
                markDeferred(pos);
                return;
            }

            // 有可点支撑、前提也满足，但试摆推不出投影要的朝向：
            // 绝不能盲放——盲放就是「放错朝向 → 挖掉重放 → 再放错」的死循环。
            warnDryRunOnce(pos, dryRunWhy(pos, want) + " → 跳过本格（盲放只会放错朝向反复拆）");
            markFailed(pos);
            return;
        }

        // 没有可点的支撑面 → 走原有的「补脚手架 / 搭桥」流程

        // 其它容器（漏斗已单独处理）：朝向同样由玩家 yaw 决定，
        // 放置前必须面朝正确方向（与箱子一致——「必须有面朝的要求」）。
        if (isContainer(want)) {
            placeContainer(pos, want);
            return;
        }

        // 其它朝向方块：朝向 = 点击面的反方向，所以「期望的支撑方向」就是它的朝向本身，
        // 但允许退回其它方向（楼梯/活板门等朝向还受玩家朝向影响，无法完全锁定）。
        placeGeneral(pos, want, orientationSide(want));
    }

    /**
     * 在 pos 的六个邻居里找一个可点击的面来放 want。
     *
     * @param preferred 期望的支撑方向（= 方块的朝向）；非 null 时优先用它
     * @param useScaffold true 时允许为「面可替换」的邻居临时加一块脚手架做支撑
     * @return 是否已经发起放置（或已排队补支撑脚手架）
     */
    private boolean tryPlaceWithSupport(BlockPos pos, BlockState want, Direction preferred, boolean useScaffold) {
        return tryPlaceWithSupport(pos, want, preferred, useScaffold, null);
    }

    /**
     * 在 pos 的六个邻居里找一个可点击的面来放 want。
     *
     * @param preferred  期望的支撑方向（= 方块的朝向）；非 null 时优先用它
     * @param useScaffold true 时允许为「面可替换」的邻居临时加一块脚手架做支撑
     * @param forceYaw   非 null 时随放置包强制玩家朝向（箱子类/容器方块朝向由 yaw 决定，非它不可）
     */
    private boolean tryPlaceWithSupport(BlockPos pos, BlockState want, Direction preferred,
                                         boolean useScaffold, Float forceYaw) {
        // 优先：朝向正好对上的邻居
        if (preferred != null && tryNeighbor(pos, want, preferred, useScaffold, forceYaw)) {
            return true;
        }

        // 其次：任意可点且看得见的邻居（朝向不重要的方块走这里）
        for (Direction d : Direction.values()) {
            if (d == preferred) {
                continue;
            }
            if (tryNeighbor(pos, want, d, useScaffold, forceYaw)) {
                return true;
            }
        }

        return false;
    }

    private boolean tryNeighbor(BlockPos pos, BlockState want, Direction face, boolean useScaffold) {
        return tryNeighbor(pos, want, face, useScaffold, null);
    }

    private boolean tryNeighbor(BlockPos pos, BlockState want, Direction face, boolean useScaffold, Float forceYaw) {
        BlockPos neighbor = pos.relative(face);
        BlockState state = this.client.level.getBlockState(neighbor);

        if (state.isAir() || !state.getFluidState().isEmpty()) {
            return false;
        }

        if (!state.canBeReplaced()) {
            // 不做客户端「能否看见该面」的预筛：紧密相邻（如漏斗连成一排）时这种自研光线检测
            // 会误判合法面为不可见，反而把所有候选都拒掉。可达性与视线交给服务端交互包判断，
            // 失败会由放置后的回读校验（VERIFY_DELAY 后仍未变化）兜住并重试/记日志。
            if (debug.get()) {
                logTrace("支撑 " + pos.toShortString() + " ← 点击 " + neighbor.toShortString()
                    + " 的 " + face.getOpposite() + " 面（" + state.getBlock().getName().getString() + "）");
            }
            beginPlace(pos, want, neighbor, face.getOpposite(), false, forceYaw);
            return true;
        }

        // 邻居本身可替换（如草/雪）：先在那儿补一块脚手架当支撑，下一 tick 再放目标
        if (!useScaffold || !hasGlassScaffold()) {
            return false;
        }

        if (debug.get()) {
            logTrace("支撑不足：先在 " + neighbor.toShortString() + " 补脚手架（"
                + state.getBlock().getName().getString() + "），用于放 "
                + want.getBlock().getName().getString() + " @ " + pos.toShortString());
        }
        beginPlace(neighbor, null, neighbor, face, true);
        return true;
    }

    /** 朝向方块：由投影状态推导其朝向。 */
    private Direction orientationSide(BlockState want) {
        if (want.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
            return want.getValue(BlockStateProperties.HORIZONTAL_FACING);
        }
        if (want.hasProperty(BlockStateProperties.FACING)) {
            return want.getValue(BlockStateProperties.FACING);
        }
        return null;
    }

    /** 投影要求该方块朝 {@code facing} 时，玩家应当面朝的 yaw（朝相反方向）。 */
    private float yawForFacing(Direction facing) {
        return facing.getOpposite().toYRot();
    }

    private boolean isHopper(BlockState want) {
        return want.getBlock() instanceof HopperBlock || want.hasProperty(BlockStateProperties.FACING_HOPPER);
    }

    /**
     * 是否是「朝向由玩家 yaw 决定」的箱子类方块。
     * <p>1.21.8 的 {@code ChestBlock.getPlacementState}：
     * 朝向 = {@code getHorizontalPlayerFacing().getOpposite()}，
     * 大箱子的 CHEST_TYPE 还要求 {@code shouldCancelInteraction()}（即潜行）且相邻已有箱子。</p>
     */
    private boolean isChest(BlockState state) {
        return state != null && state.getBlock() instanceof ChestBlock;
    }

    /** 是否「朝向由玩家 yaw 决定」的容器（漏斗/箱子已单独处理，这里指其余容器）。 */
    private boolean isContainer(BlockState state) {
        return state != null && CONTAINERS.contains(state.getBlock());
    }

    /** 投影要求该箱子朝 {@code facing} 时，玩家应当面朝的 yaw。 */
    private float chestYawFor(Direction facing) {
        Direction yawDir = facing.getOpposite();
        return yawDir.toYRot();
    }

    private Direction yawDirOf(float yaw) {
        return Direction.fromYRot(yaw);
    }

    private String dirCn(Direction d) {
        return switch (d) {
            case NORTH -> "北";
            case SOUTH -> "南";
            case EAST -> "东";
            case WEST -> "西";
            case UP -> "上";
            case DOWN -> "下";
        };
    }

    private Direction findChestNeighborDir(BlockPos pos) {
        for (Direction d : Direction.values()) {
            if (d.getAxis().isHorizontal() && isChest(this.client.level.getBlockState(pos.relative(d)))) {
                return d;
            }
        }
        return null;
    }

    private Direction findScheduledChestNeighborDir(BlockPos pos) {
        WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
        if (sw == null) {
            return null;
        }
        for (Direction d : Direction.values()) {
            if (d.getAxis().isHorizontal() && isChest(sw.getBlockState(pos.relative(d)))) {
                return d;
            }
        }
        return null;
    }

    /**
     * 箱子的放置路径。
     *
     * <p>箱子朝向<b>只由玩家 yaw 决定</b>（原版 {@code ChestBlock.getPlacementState} 用
     * {@code getHorizontalPlayerFacing().getOpposite()}，即「玩家视线朝向」与「箱子朝向」相反），
     * 与点击面无关；但<b>新方块落在哪个格子</b>由点击面决定，大箱子要合并必须两半箱紧贴且朝向一致。</p>
     *
     * <p>规则（与约定一致）：
     * ① 先看投影里本格水平相邻是否有另一个箱子 → 是大箱子则第二个贴着第一个放，否则为单箱子；
     * ② 单箱子 / 大箱子的「第一个」：以<b>地面（下方方块）为基准面</b>放置，并强制玩家 yaw
     *    使视线朝向与箱子朝向相反；
     * ③ 大箱子的「第二个」（相邻那个）：以<b>第一个箱子为基准面</b>放置，两箱朝向都取投影要求的
     *    方向（一致才能合并），玩家 yaw 同样强制相反。</p>
     */
    private void placeChest(BlockPos pos, BlockState want) {
        Direction scheduled = want.hasProperty(ChestBlock.FACING) ? want.getValue(ChestBlock.FACING) : Direction.NORTH;

        // ① 大箱子判定：投影里本格水平相邻是否有另一个箱子
        Direction partnerDir = findScheduledChestNeighborDir(pos);

        if (partnerDir == null) {
            // ② 单箱子：以地面为基准面
            placeChestSingle(pos, want, scheduled);
            return;
        }

        // ③ 大箱子：坐标较小的那一格作为「第一个」（主），先以地面基准放自己；
        //    另一个作为「第二个」（从），等主箱建好后以主箱为基准面贴着放。
        BlockPos partner = pos.relative(partnerDir);
        boolean iAmPrimary = pos.compareTo(partner) < 0;

        if (iAmPrimary) {
            placeChestSingle(pos, want, scheduled);
            return;
        }

        BlockState partnerState = this.client.level.getBlockState(partner);
        if (isChest(partnerState)) {
            // 主箱已建好 → 以它为基准面（点击它朝向 pos 的那一面）
            Direction clickFace = partnerDir.getOpposite();
            BlockPos clicked = partner;

            log("大箱子从箱 " + pos.toShortString() + " 以主箱 " + clicked.toShortString()
                + "（邻居在" + dirCn(partnerDir) + "侧）为基准面 → 朝向取" + dirCn(scheduled));

            float wantYaw = chestYawFor(scheduled);
            beginPlace(pos, want, clicked, clickFace, false, wantYaw);
        } else {
            // 主箱尚未建好 → 本 tick 直接先建主箱（递归走 iAmPrimary 分支以地面为基准放自己），
            // 不再 markDeferred 跳过（否则从箱每 tick 占坑、主箱永远轮不到 = 死锁）。
            WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
            BlockState partnerWant = sw == null ? null : sw.getBlockState(partner);
            if (partnerWant != null && isChest(partnerWant)) {
                log("大箱子从箱 " + pos.toShortString() + " 主箱 " + partner.toShortString()
                    + " 尚未建好 → 本 tick 先建主箱（以地面为基准）");
                placeChest(partner, partnerWant);
            } else {
                markDeferred(pos);
                log("大箱子从箱 " + pos.toShortString() + " 主箱 " + partner.toShortString()
                    + " 尚未建好且投影异常 → 本轮跳过");
            }
        }
    }

    /** 单箱子 / 大箱子第一个：以地面（下方方块）为基准面放置，强制 yaw 与箱子朝向相反。 */
    private void placeChestSingle(BlockPos pos, BlockState want, Direction facing) {
        // 基准面优先取下方（地面）；下方是空气/可替换才退回其它可依附面
        BlockPos clickTarget = null;
        Direction clickFace = null;

        BlockState down = this.client.level.getBlockState(pos.below());
        if (!down.isAir() && !down.canBeReplaced()) {
            clickTarget = pos.below();
            clickFace = Direction.UP;
        } else {
            for (Direction d : Direction.values()) {
                BlockState s = this.client.level.getBlockState(pos.relative(d));
                if (!s.isAir() && !s.canBeReplaced()) {
                    clickTarget = pos.relative(d);
                    clickFace = d.getOpposite();
                    break;
                }
            }
        }

        if (clickTarget == null) {
            if (!hasSupport(pos) && !allowAirPlace.get() && planBridge(pos)) {
                log("单箱子 " + pos.toShortString() + " 悬空且无可依附面，开始搭桥");
                return;
            }
            warn("单箱子 " + pos.toShortString() + " 周围没有可依附的面，放不上去");
            markFailed(pos);
            return;
        }

        log("单箱子 " + pos.toShortString() + " 以地面为基准面（点击 " + clickTarget.toShortString()
            + " 的 " + clickFace + " 面）→ 朝向" + dirCn(facing) + "（由玩家朝向决定）");

        // 注：不再在放置前用导航去校正 yaw——sendPlacePacket 会在发包瞬间用 sendLook
        // 真实校正玩家 yaw（箱子朝向只由 yaw 决定），导航既多余又会因 Baritone 不控
        // 朝向而陷入「走到却仍偏 → 再走」的死循环/摇摆。
        float wantYaw = chestYawFor(facing);
        beginPlace(pos, want, clickTarget, clickFace, false, wantYaw);
    }

    /**
     * 一般容器的放置（漏斗/箱子已单独处理）：朝向同样由玩家 yaw 决定，
     * 所以放置前必须面朝正确方向（与箱子一致——「必须有面朝的要求」）。
     * 点击哪个支撑面只决定新方块落在哪一格、不影响朝向，故用「任意可依附面」即可。
     */
    private void placeContainer(BlockPos pos, BlockState want) {
        Direction facing = containerFacing(want);
        Float yaw = facing == null ? null : yawForFacing(facing);

        if (yaw != null) {
            log("容器 " + pos.toShortString() + " 需要朝向=" + dirCn(facing)
                + " → 强制玩家面朝 yaw=" + yaw + "（与箱子一致：必须有面朝要求）");
        } else if (debug.get()) {
            logTrace("容器 " + pos.toShortString() + " 无朝向属性，不强制 yaw");
        }

        // 朝向由 yaw 决定，支撑面任取：优先点「朝向那一侧」的邻居，没有再退回任意面
        if (tryPlaceWithSupport(pos, want, null, false, yaw)) {
            return;
        }
        if (tryPlaceWithSupport(pos, want, null, true, yaw)) {
            return;
        }
        if (!hasSupport(pos) && !allowAirPlace.get() && planBridge(pos)) {
            log("容器 " + pos.toShortString() + " 悬空且无相邻可依附面，开始搭桥");
            return;
        }
        warn("无法放置 " + want.getBlock().getName().getString() + " @ " + pos.toShortString()
            + "：六个邻居里都没有可依附的面，且找不到搭桥锚点");
        markFailed(pos);
    }

    /** 容器要求的朝向（来自 FACING / HORIZONTAL_FACING 属性）；无则 null。 */
    private Direction containerFacing(BlockState want) {
        if (want.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
            return want.getValue(BlockStateProperties.HORIZONTAL_FACING);
        }
        if (want.hasProperty(BlockStateProperties.FACING)) {
            return want.getValue(BlockStateProperties.FACING);
        }
        return null;
    }

    /** 漏斗的真实朝向（可能是竖直的）；没有该属性则返回 null。 */
    private Direction hopperFacing(BlockState want) {
        return want.hasProperty(BlockStateProperties.FACING_HOPPER) ? want.getValue(BlockStateProperties.FACING_HOPPER) : null;
    }

    /**
     * 漏斗专用放置。
     *
     * <p><b>朝向不可妥协，且只用「朝向处」当基准</b>：漏斗的输出朝向 = 点击面的反方向，
     * 所以永远只点 {@code pos.offset(facing)} 这个位置的 {@code facing.getOpposite()} 面，
     * <b>绝不</b>改点其它面（改点其它面就会以地面为基准朝上）。</p>
     *
     * <p>该位置：① 已经有方块（已放好的漏斗/其它投影方块，或世界原有方块）→ 直接对着它放；
     * ② 是空的，但<b>投影在那里也是漏斗</b> → 必须先把它建好再回来放本格（漏斗链从上游往下游推）；
     * ③ 是空的、且投影那里不是漏斗（链条的尽头）→ 才允许放一块玻璃当辅助，放完敲掉。</p>
     *
     * <p>规则来自用户：<b>连接着前一个漏斗的漏斗，必须确保它的前一个漏斗已经放置</b>；
     * 一路往前推到「不再连着其他漏斗」的那个头，从它开始建。这样绝不会出现
     * 「明明有依附面却去垫玻璃、还把玻璃敲掉」的绕路行为。</p>
     */
    private void placeHopper(BlockPos pos, BlockState want) {
        boolean retry = !this.triedLayer.add(pos);
        Direction facing = hopperFacing(want);
        Direction clickFace = facing == null ? null : facing.getOpposite();

        log("漏斗 " + pos.toShortString() + " 需要朝向=" + facing + (retry ? " (重试)" : ""));

        if (facing == null || clickFace == null || !hopperFirst.get()) {
            if (debug.get()) {
                logTrace("漏斗无朝向属性或未启用玻璃辅助，走一般搜索");
            }
            placeGeneral(pos, want, null);
            return;
        }

        BlockPos at = pos.relative(facing);
        BlockState atState = this.client.level.getBlockState(at);
        boolean present = !atState.isAir() && !atState.canBeReplaced();

        // ① 朝向处「现在真的有方块」→ 就对着它放（点击面固定为 clickFace）
        //    注意：不能用「投影要求有方块」代替「现在有方块」——投影要求 ≠ 已经放好，
        //    否则会对着空气点击（相邻漏斗尚未建好时就是这样）。
        if (present) {
            // 链条前置检查：这个作为基准的漏斗，本身是不是还有未建好的前驱？
            // 若有，规则要求先把上游建好，否则会破坏「从链头往下推」的顺序。
            if (isHopper(atState)
                && !isHopperChainReady(at, new HashSet<>(), 0)) {
                markDeferred(pos);
                log("漏斗 " + pos.toShortString() + " 的基准 " + at.toShortString()
                    + " 虽然已放好，但它自己的上游还没建好 → 本轮让位，先去补链头");
                return;
            }
            log("漏斗朝向处 " + at.toShortString() + " 已有方块（"
                + atState.getBlock().getName().getString() + "）→ 点击其 " + clickFace + " 面");
            beginPlace(pos, want, at, clickFace, false);
            return;
        }

        // ② 朝向处是空的 —— 如果投影那里是漏斗，就必须先建它（漏斗链从上游往下游推）
        if (isScheduledHopperAt(at)) {
            // ★ 关键：这里绝对不能递归去建上游！
            //   placeHopper(pos) → buildHopperAt(at) → placeHopper(at) → buildHopperAt(at-1) → …
            //   会在同一个 tick 内沿整条链无限递归下去，表现为「放两个漏斗就卡死」（真实故障，
            //   日志里能看到同一 tick 连续打印 -50 → -51 → -52 → -53 一路推进）。
            //   正确做法：只把本格记为「让位」，由 pickTarget 去挑一个「基准已存在」的链上漏斗来建；
            //   那一格建好后，本格下一轮自然就能建了。
            markDeferred(pos);
            BlockState atWant = schemStateOrNull(at);

            if (debug.get() && atWant != null) {
                logTrace("漏斗 " + pos.toShortString() + " 的基准 " + at.toShortString()
                    + "（" + atWant.getBlock().getName().getString()
                    + "）还没建好 → 让位，交给 pickTarget 挑链上可建的那一格");
            }
            return;
        }

        // ③ 朝向处是空的、投影要的又不是漏斗（例如链头正对一堵熔炉墙）——
        //    ★ 就按那个方块的自身要求去把它放了，而不是垫玻璃！
        //    用户的原话：「发现漏斗链的头对着一个熔炉投影，不知道怎么办了，
        //    那就先按照熔炉的要求寻路到投影正面放置熔炉呗」。
        //    垫玻璃会变成「放了拆、拆了放」的左右互博，而且熔炉本来就该被建出来。
        if (isScheduledAt(at)) {
            BlockState atWant = schemStateOrNull(at);

            markDeferred(pos);

            if (atWant != null && isBuildTarget(atWant) && at.getY() == this.currentY) {
                // 把「朝向处那个方块」直接定为下一个目标：由主循环按它自己的类型去放
                // （熔炉/箱子等走容器路径，会寻路到能正对它的位置）。
                this.nextTarget = at;
                this.nextState = atWant;

                log("漏斗 " + pos.toShortString() + " 的链头正对投影的 "
                    + atWant.getBlock().getName().getString() + " @ " + at.toShortString()
                    + " → 先按它自己的要求把它放了（不垫玻璃）");
            } else if (atWant != null && isBuildTarget(atWant)) {
                // 层纪律（B4）：朝向处那一格在别的层 → 本层只让位，不接管目标
                log("[逐层] 漏斗 " + pos.toShortString() + " 的链头正对的 "
                    + atWant.getBlock().getName().getString() + " @ " + at.toShortString()
                    + " 属于 Y=" + at.getY() + " ≠ 当前层 Y=" + this.currentY
                    + " → 本层只让位，不接管");
            }
            return;
        }

        // 到这里说明：朝向处是空的、投影也没要求在那儿放任何方块 →
        // 这是「链条真正的尽头外面」，只能靠辅助方块把基准面造出来。
        if (!hasGlassScaffold()) {
            warnNoScaffold();
            warn("漏斗 " + pos.toShortString() + " 朝向处 " + at.toShortString()
                + " 是空的，需要玻璃辅助，但背包里没有 → 本轮跳过");
            markFailed(pos);
            return;
        }

        Direction glassFace = pickInteractiveSide(at);

        if (glassFace != null) {
            log("漏斗朝向处 " + at.toShortString() + " 是空的（"
                + atState.getBlock().getName().getString() + "）→ 先放玻璃，点击 "
                + at.relative(glassFace).toShortString() + " 的 " + glassFace.getOpposite() + " 面");
            beginPlace(at, null, at.relative(glassFace), glassFace.getOpposite(), true);
            return;
        }

        // ④ 玻璃也没处可依附：搭桥过去把那个位置造出来
        if (planBridge(at)) {
            log("漏斗朝向处 " + at.toShortString() + " 无法直接放玻璃，改为搭桥过去");
            return;
        }

        warn("漏斗 " + pos.toShortString() + " 放不上：朝向处 " + at.toShortString()
            + " 为空且无法放玻璃/搭桥（朝向无法凑出 " + facing + "）");
        markFailed(pos);
    }

    /** 投影在 {@code pos} 是否要求放漏斗。 */
    private boolean isScheduledHopperAt(BlockPos pos) {
        WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
        return sw != null && isHopper(sw.getBlockState(pos));
    }

    /**
     * 该格现在是否「真的放得下去」。
     *
     * <p>非漏斗一律为真（走通用路径）。漏斗则必须已经具备基准——它朝向处那一格
     * 要么是真实方块，要么投影在那里根本没要求东西（链头，可用玻璃起头）。</p>
     */
    private boolean hopperReadyToPlace(BlockPos pos, BlockState want) {
        if (!isHopper(want)) {
            return true;
        }

        Direction facing = hopperFacing(want);

        if (facing == null) {
            return true;
        }

        BlockPos at = pos.relative(facing);
        BlockState atWorld = this.client.level.getBlockState(at);

        if (!atWorld.isAir() && !atWorld.canBeReplaced()) {
            return true; // 基准已存在
        }

        // 基准为空：若投影在那里要求漏斗，就必须先建上游 → 本格还不可建
        return !isScheduledHopperAt(at);
    }

    /** 取投影在该位置的方块状态；投影世界不存在时返回 null。 */
    private BlockState schemStateOrNull(BlockPos pos) {
        WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
        return sw == null ? null : sw.getBlockState(pos);
    }

    /**
     * 建一个漏斗格。
     *
     * <p>与 {@link #placeHopper} 的区别：这里不走「先建上游」那套递归判断，
     * 直接对着现有基准放；因为调用方（链头推进）已经保证这是链上最靠前的一格。</p>
     */
    private void buildHopperAt(BlockPos pos, BlockState want) {
        Direction facing = hopperFacing(want);
        Direction clickFace = facing == null ? null : facing.getOpposite();

        if (facing == null || clickFace == null) {
            placeGeneral(pos, want, null);
            return;
        }

        BlockPos at = pos.relative(facing);
        BlockState atState = this.client.level.getBlockState(at);

        if (!atState.isAir() && !atState.canBeReplaced()) {
            log("建链头 " + pos.toShortString() + "：朝向处 " + at.toShortString()
                + " 已有基准（" + atState.getBlock().getName().getString() + "）→ 点击其 " + clickFace + " 面");
            beginPlace(pos, want, at, clickFace, false);
            return;
        }

        // ★ 绝不能再回调 placeHopper：那会形成
        //   placeHopper → buildHopperAt → placeHopper → … 的同 tick 无限递归（真实故障）。
        //   这里只把结论交回主循环：这一格现在建不了，让 pickTarget 去挑链上「基准已存在」的那一格。
        markDeferred(pos);
        log("建链头 " + pos.toShortString() + "：朝向处 " + at.toShortString()
            + " 也是空的 → 本格暂不可建，让位给链上基准已就绪的格子");
    }

    /**
     * 沿漏斗链搜索「现在真的能建」的那一格。
     *
     * <p>用户要求：漏斗链在另一端时，就老老实实寻路过去建那一端。
     * 链条是有方向的——只有当某个漏斗的<b>朝向处已经是真实方块</b>时，它才放得下去。
     * 所以这里顺着链两头找：哪一格已经具备基准，就建哪一格。</p>
     *
     * @return 可建的格与它的期望状态；找不到返回 null
     */
    private ChainPick findBuildableHopperInChain(BlockPos pos) {
        // 沿「朝向」方向一路往上游走到链头，同时记下沿途第一个「基准已存在」的未建格。
        //
        // 为什么必须走到链头：漏斗必须对着它朝向处那一格放。链条上只有两类格子能建——
        //   ① 某个未建格，它的朝向处已经是真实方块；
        //   ② 链头（朝向处根本不是漏斗），可以在那里垫玻璃起头。
        // 之前只走一两步就 return null，导致「找不到可建格」→ 主循环干脆不放置任何方块
        // （真实故障：完全不放置、非得玩家自己动手才继续）。
        BlockPos c = pos;
        Direction facing = hopperFacing(schemStateOrNull(c));
        BlockPos head = c;
        int guard = 0;

        while (facing != null && guard++ < MAX_HOPPER_CHAIN_WALK) {
            BlockPos next = c.relative(facing);
            BlockState nextWant = schemStateOrNull(next);

            if (!isHopper(nextWant)) {
                break; // 朝向处不是漏斗 → 当前这一格就是链头
            }

            BlockState nextWorld = this.client.level.getBlockState(next);

            if (!nextWorld.isAir() && !nextWorld.canBeReplaced()) {
                // 上游这一格已经放好了 → 本格（c）现在就有基准，就是可建格
                BlockState cWorld = this.client.level.getBlockState(c);
                BlockState cWant = schemStateOrNull(c);

                if (isHopper(cWant) && (cWorld.isAir() || cWorld.canBeReplaced())) {
                    return new ChainPick(c, cWant);
                }
                break;
            }

            // 上游还没放 → 继续往上游走
            head = next;
            c = next;
            facing = hopperFacing(nextWant);
        }

        // 走到链头：链头这一格现在建得成吗？
        BlockState headWorld = this.client.level.getBlockState(head);
        BlockState headWant = schemStateOrNull(head);

        if (isHopper(headWant) && (headWorld.isAir() || headWorld.canBeReplaced())) {
            return new ChainPick(head, headWant); // 链头可建（基准非漏斗，可用玻璃起头）
        }

        // 链头已经建好了 → 从链头往下游找第一个还没建的
        BlockPos d = head;
        Direction df = hopperFacing(headWant);
        int g2 = 0;

        while (df != null && g2++ < MAX_HOPPER_CHAIN_WALK) {
            BlockPos down = d.relative(df);
            BlockState downWant = schemStateOrNull(down);

            if (!isHopper(downWant)) {
                break;
            }

            BlockState downWorld = this.client.level.getBlockState(down);

            if (downWorld.isAir() || downWorld.canBeReplaced()) {
                return new ChainPick(down, downWant); // 下游第一个未建格 = 可建
            }

            d = down;
            df = hopperFacing(downWant);
        }

        return null;
    }

    /**
     * 漏斗链递归检查：{@code pos} 这个漏斗的上游（它的 {@code 朝向处}）是否都已经放置好。
     *
     * <p>沿「朝向 → 朝向处也是漏斗」一路往前推，遇到空气（链条尽头）即算就绪；
     * 遇到「投影是漏斗但世界还没放」则返回 false，调用方应先让位去建它。</p>
     *
     * @param visited 防环（投影数据异常时可能互相指）
     * @param depth   递归深度上限，避免超长链条爆栈
     */
    private boolean isHopperChainReady(BlockPos pos, Set<BlockPos> visited, int depth) {
        if (depth > 32 || !visited.add(pos)) {
            return true; // 超深或成环：按就绪处理，避免死循环
        }

        WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
        if (sw == null) {
            return true;
        }

        BlockState want = sw.getBlockState(pos);
        if (!isHopper(want)) {
            return true; // 上游不是漏斗 → 链条到此为止
        }

        Direction facing = hopperFacing(want);
        if (facing == null) {
            return true;
        }

        BlockPos up = pos.relative(facing);
        BlockState worldUp = this.client.level.getBlockState(up);

        // 上游现在真的有方块 → 继续往上检查它自己
        if (!worldUp.isAir() && !worldUp.canBeReplaced()) {
            return isHopperChainReady(up, visited, depth + 1);
        }

        // 上游是空的：若投影要求放漏斗 → 未就绪；否则（尽头）→ 就绪
        return !isScheduledHopperAt(up);
    }

    /**
     * 投影在该位置是否要求有方块（忽略空气与无物品方块）。不限层级、不看建没建好。
     *
     * <p>用于「漏斗链上游是不是还缺一个漏斗」这类判断——那里问的是<b>计划</b>，
     * 而不是「现在有没有」。若要问「还差没建」，用 {@link #isPendingBuildAt}。</p>
     */
    private boolean isScheduledAt(BlockPos pos) {
        WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
        return sw != null && isBuildTarget(sw.getBlockState(pos));
    }

    /**
     * 一般方块的放置：preferred 非空时优先点那一侧的支撑（保证朝向），
     * 但允许退回其它方向（因为朝向由玩家朝向决定、无法完全控制）。
     */
    private void placeGeneral(BlockPos pos, BlockState want, Direction preferred) {
        // 1) 复用已存在的支撑（优先匹配朝向）
        if (tryPlaceWithSupport(pos, want, preferred, false)) {
            return;
        }

        // 2) 没有合适的支撑：用脚手架临时造一个
        if (tryPlaceWithSupport(pos, want, preferred, true)) {
            return;
        }

        // 3) 悬空就搭桥，否则说清原因
        if (!hasSupport(pos) && !allowAirPlace.get()) {
            if (planBridge(pos)) {
                log("目标悬空且无相邻可依附面，开始搭桥到 " + pos.toShortString());
                return;
            }
            warn("无法放置 " + want.getBlock().getName().getString() + " @ " + pos.toShortString()
                + "：六个邻居里都没有可依附的面，且找不到搭桥锚点");
            markFailed(pos);
            return;
        }

        if (debug.get()) {
            logTrace("本轮没有可用支撑 " + want.getBlock().getName().getString() + " @ " + pos.toShortString());
        }
        markFailed(pos);
    }

    /**
     * 开始一次放置：先确保主手拿到物品（必要时等同步），再发包。
     *
     * @param target       新方块将要占据的格子
     * @param want         期望状态（放脚手架时为 null）
     * @param clicked      被点击的方块；null 表示由世界自动挑一个可依附的面
     * @param clickFace    点击面（被点击方块的哪一个面）；clicked 为 null 时忽略
     * @param scaffold     是否放脚手架
     */
    private void beginPlace(BlockPos target, BlockState want, BlockPos clicked, Direction clickFace, boolean scaffold) {
        beginPlace(target, want, clicked, clickFace, scaffold, null, null);
    }

    private void beginPlace(BlockPos target, BlockState want, BlockPos clicked, Direction clickFace,
                            boolean scaffold, Float forceYaw) {
        beginPlace(target, want, clicked, clickFace, scaffold, forceYaw, null);
    }

    /**
     * 开始一次放置：先确保主手拿到物品（必要时等同步），再发包。
     *
     * @param target       新方块将要占据的格子
     * @param want         期望状态（放脚手架时为 null）
     * @param clicked      被点击的方块；null 表示由世界自动挑一个可依附的面
     * @param clickFace    点击面（被点击方块的哪一个面）；clicked 为 null 时忽略
     * @param scaffold     是否放脚手架
     * @param forceYaw     非 null 时强制这个玩家朝向（A：试摆算出来的水平朝向）
     * @param forcePitch   非 null 时强制这个玩家俯仰（A：试摆算出来的俯仰，朝上/朝下用）
     */
    private void beginPlace(BlockPos target, BlockState want, BlockPos clicked, Direction clickFace,
                            boolean scaffold, Float forceYaw, Float forcePitch) {
        Item item = scaffold ? scaffoldItem() : (want == null ? null : blockItem(want));

        if (item == null || item == Items.AIR) {
            warn("方块没有对应物品，无法放置：" + (want == null ? "脚手架" : want.getBlock().getName().getString()));
            markFailed(target);
            return;
        }

        clearPending();
        this.pendingPos = target;
        this.pendingState = want;
        this.pendingClicked = clicked;
        this.pendingClickFace = clickFace;
        this.pendingIsScaffold = scaffold;
        this.pendingYaw = forceYaw;
        this.pendingPitch = forcePitch;

        if (!ensureMaterialInHand(item)) {
            warn("背包里没有 " + new ItemStack(item).getHoverName().getString() + "，无法放置 " + target.toShortString());
            markFailed(target);
            clearPending();
            return;
        }

        if (!this.client.player.getMainHandItem().is(item)) {
            // 物品从主背包 SWAP 过来：等主手同步后再发包
            this.handWaitStart = (int) this.tickCounter;
            this.handWaitItem = item;
            logTrace("等待换手同步：" + new ItemStack(item).getHoverName().getString() + " @ " + target.toShortString());
            return;
        }

        if (debug.get()) {
            logTrace("准备放置 " + (scaffold ? "脚手架" : want.getBlock().getName().getString())
                + " @ " + target.toShortString()
                + (clicked == null ? "（自动选面）" : " 点击 " + clicked.toShortString() + " 的面 " + clickFace));
        }
    }

    /**
     * 真正发一次放置包。
     *
     * <p>语义：{@code target} 是即将被放上新方块的格子；{@code clicked} + {@code clickFace}
     * 是玩家右键点击的方块与其面（新方块会落在 {@code clicked.offset(clickFace)}，
     * 因此调用方必须保证 {@code clicked.offset(clickFace) == target}）。</p>
     */
    private boolean sendPlacePacket(BlockPos target, BlockPos clicked, Direction clickFace, boolean scaffold) {
        Item item = scaffold ? scaffoldItem()
            : (this.pendingState == null ? null : blockItem(this.pendingState));

        if (item == null || !this.client.player.getMainHandItem().is(item)) {
            warn("发包前主手不是 " + (item == null ? "?" : new ItemStack(item).getHoverName().getString())
                + "，取消本次放置（实际主手="
                + this.client.player.getMainHandItem().getHoverName().getString() + "）");
            return false;
        }

        BlockPos clickPos;
        Direction face;
        Look look = null;   // 发包前的朝向自检结果（2.6.27 / D2），在下面的走位闸门里算出来

        if (clicked != null && clickFace != null) {
            clickPos = clicked;
            face = clickFace;
        } else {
            // 自动挑一个相邻的非空气方块
            Direction auto = pickInteractiveSide(target);
            if (auto == null) {
                warn("找不到可点击的相邻面：" + target.toShortString() + "，周围 6 面都没有可依附的方块");
                return false;
            }
            clickPos = target;
            face = auto;
        }

        // ★ 第一步：必须先站到目标格「旁边」。
        //   实测 285 次放置里，眼睛到落点水平 0~1.5 格占 90.5%、3D 0~2 格占 94.4%，
        //   脚位与落点同层或差 1 格占 284/285 —— 人永远贴着那一格放，
        //   绝不会隔着老远伸手，更不会隔着别的方块去放（实心方块挡着根本放不了）。
        if (clicked != null && clickFace != null) {
            double reach = placeReach.get();

            // ★ 距离必须按「要放的那一格」(target) 算，不能按「被点的基准方块」(clickPos) 算！
            //   实测提取的就是「眼睛到落点」的距离（水平 0~1.5 格占 90.5%、3D 0~2 格占 94.4%）。
            //   之前按 clickPos 算，于是目标格离玩家还有 5 格多、只因基准方块恰好近一点，
            //   就被判成「够得着」直接硬放——真实故障：
            //   「它发现熔炉要放置，不愿意走到熔炉前面去放置，就直接放过去了」。
            double distToTarget = this.client.player.getEyePosition().distanceTo(Vec3.atCenterOf(target));

            boolean inReach = distToTarget <= reach;
            // 站位模式按「本次要放什么」分流：六向方块要水平朝向 → 与底面平齐（C1）；
            // 其余 → 乙位（脚比落点高一层，见 findStanceSpot）。
            boolean inPlace = inStance(target);

            // ★ 普适放法（乙）：人得先站到「目标格上方那一层」的邻格上——
            //   也就是踩在前一个方块的顶上、贴边潜行、低头点它的侧面（用户实测的主砌法）。
            //   找得到这样的站位就必须站过去再发包；目标四周没有已放好的邻格、压根站不上去时
            //   才退回「同层隔着点」的老放法（= 用户所说的特殊红石方块情形）。
            //   短路写法：已经站好了就不必再算候选（每 tick 最多一次、18 个候选各查 3 次方块）。
            BlockPos stance = inPlace ? null : findStanceSpot(target, clickPos, face);

            // ★ 2.6.27 / D1 方案 A（用户裁定）：
            //   原话——「第一层的漏斗链全都是和它站在同一水平面放置的，而非高于它们潜行放置。」
            //   以前的写法是「找不到站位」就当作「不需要站位」，于是直接原地同层硬放。
            //   现在只有**本层一格都还没放好**且**周围确实无任何可踩方块**时，才允许退回
            //   同层/低一层的老放法，而且必须满足①水平隔 ≥1 格、身体不与落点相交；
            //   本层已经起过头，就一律要 dy=+1（走位 → 走不到就垫落脚点）。
            boolean fallbackOk = !inPlace && stance == null
                && this.layerBuiltCount == 0
                && bodyClearOf(target);
            boolean needGo = !inPlace && !fallbackOk;

            // ★ 2.6.27 / D2：发包前的朝向自检——视线打不中被点的那个面，服务端一定拒绝。
            //   只在「不必先走位」时才值得算（要跑 0~3 发服务端同款射线）。
            look = needGo ? null : lookNow(clickPos, face);

            // 站位拿不到时必须说清「为什么」——同一句只打一次，避免每 tick 刷屏。
            if (!inPlace && stance == null) {
                logStanceSkip();
            }

            // 诊断：把「够不够得着 / 站没站到位 / 玩家相对目标的精确偏移」逐次打出来。
            //   只打「真/假」看不出是哪一步判错的，必须看到 dx/dy/dz。
            if (debug.get()) {
                BlockPos feetNow = this.client.player.blockPosition();
                logTrace("判定 target=" + target.toShortString()
                    + " 距落点=" + String.format("%.2f", distToTarget)
                    + " 阈值=" + String.format("%.2f", reach)
                    + " 够得着=" + inReach
                    + " 已就位=" + inPlace
                    + " 站位=" + (stance == null ? "无" : stance.toShortString())
                    + " 同层放行=" + fallbackOk
                    + " 朝向自检=" + (look == null ? "打不中" : "OK")
                    + " 本层已建=" + this.layerBuiltCount
                    + " 脚=" + feetNow.toShortString()
                    + " 偏移=(" + (feetNow.getX() - target.getX())
                    + "," + (feetNow.getY() - target.getY())
                    + "," + (feetNow.getZ() - target.getZ()) + ")"
                    + " 被点=" + clickPos.toShortString() + " 面=" + face);
            }

            // 「够不着」或「还没站到乙位」或「按要求的朝向打不中基准面」都要先走过去/
            // 垫落脚点，站好了、也确认那一发真能打中面了才发包。
            //
            //   · 都满足  → 直接发包（视线自检已过，服务端不会再因「指向不对」拒收）
            //   · 不满足  → 先尝试走过去；走不了就垫落脚点；都失败才跳过该格
            if (!inReach || needGo || look == null) {
                if (navigateAdjacent(target, clickPos, face)) {
                    this.navBlockedTicks.merge(target, 1, Integer::sum);
                    return false;
                }

                if (!hasPending() && placeScaffoldForFooting(target)) {
                    this.navBlockedTicks.merge(target, 1, Integer::sum);
                    return false;
                }

                this.adjacentFailTicks++;

                if (this.adjacentFailTicks >= MAX_ADJACENT_FAIL_TICKS) {
                    warn("目标 " + target.toShortString() + " 走不到也够不着（已尝试 "
                        + this.adjacentFailTicks + " tick，距落点 "
                        + String.format("%.2f", distToTarget)
                        + (look == null ? "，朝向自检打不中基准面" : "") + "）→ 先跳过这一格继续建别的");
                    markFailed(target);
                    this.adjacentFailTicks = 0;
                    return false;
                }

                if (debug.get()) {
                    logTrace("没站到乙位/够不着/朝向打不中 → 本轮不发包（距落点 "
                        + String.format("%.2f", distToTarget)
                        + "，需乙位=" + needGo
                        + "，朝向=" + (look == null ? "打不中" : "OK")
                        + "，第 " + this.adjacentFailTicks + " tick）");
                }
                return false;
            }

            // 距离够 + 乙位站好（或这一格根本没有乙位可站）→ 直接放。只在「看不到这个基准面」时才额外处理。
            this.adjacentFailTicks = 0;
            this.navBlockedTicks.remove(target);

            if (!faceVisible(clickPos, face)) {
                // ★ faceVisible 是客户端自己的射线，它说「看不见」未必真看不见
                //   （日志里玩家已经在它指定的落脚点上、它还说看不见）。
                //   服务端才是裁决者，所以这里**最多只尝试换一次位置**，之后就直接发包，
                //   绝不允许「因为客户端预判看不见」而无限期不发放置包。
                //
                //   之前写成「approachTicks >= 40 才放行」，但每次重选目标都会重置计数，
                //   于是上限永远轮不到 → 放完两个漏斗就永久卡死（真实故障）。
                BlockPos triedKey = clickPos;

                if (!this.approachTried.contains(triedKey)) {
                    if (findVisibleApproach(target)) {
                        this.approachTried.add(triedKey);
                        return false; // 换一次位置，本轮不发包
                    }
                } else if (debug.get()) {
                    logTrace("目标 " + target.toShortString() + " 已为 " + clickPos.toShortString()
                        + " 的 " + face + " 面换过一次位置 → 直接发包");
                }
            }
        }

        // 一致性自检：新方块必须正好落在 target
        BlockPos landPos = clickPos.relative(face);
        if (!landPos.equals(target)) {
            warn("放置几何不一致：点击 " + clickPos.toShortString() + " 的面 " + face
                + " 会落在 " + landPos.toShortString() + "，但目标是 " + target.toShortString() + " → 取消");
            return false;
        }

        BlockState clickState = this.client.level.getBlockState(clickPos);
        if (clickState.isAir() || !clickState.getFluidState().isEmpty()) {
            warn("要点击的方块是空气/流体：" + clickPos.toShortString()
                + "（目标 " + target.toShortString() + "，点击面 " + face + "）→ 取消");
            return false;
        }

        Vec3 fp = Vec3.atCenterOf(clickPos)
            .add(offX(face) * 0.5, offY(face) * 0.5, offZ(face) * 0.5);

        // ★ 2.6.27（D2）最后一道：算不出「能命中这个面」的视角就绝不出手。
        //   （走位闸门里已经算过一次；这里是自动挑面那条没走闸门的兜底。）
        if (look == null) {
            look = lookNow(clickPos, face);
        }

        if (look == null) {
            warn("按要求的朝向从这里解不出能命中 " + clickPos.toShortString() + " 的 "
                + face + " 面的视角（自然瞄向 " + String.format("%.1f,%.1f,%.1f", fp.x, fp.y, fp.z)
                + "）→ 取消本次发包");
            return false;
        }

        // 潜行时机（两种情况都要）：
        //   ① 正在放置的方块本身是容器 —— 不潜行会变成"打开/交互"，方块放不下去；
        //   ② 作为基准面/被点击的方块是容器 —— 同理，右键会去开那个容器而不是放置。
        // 潜行只在「被点击的基准面是容器」（右键会去开它而非放置）或
        // 「大箱子合并」（getPlacementState 要求 shouldCancelInteraction()）时才需要。
        // 放置的方块本身是容器、但基准面是普通方块（如地面）时，右键非交互面会正常放置，
        // 不必潜行——否则放任何容器都会无谓切潜行（导致站立/移动异常）。
        boolean clickingContainer = CONTAINERS.contains(clickState.getBlock());
        boolean chestContext = isChest(clickState)
            || findChestNeighborDir(target) != null;

        // ★ 2.6.26：「在任何时候需要低头放置的时候，都要潜行」（用户原话）。
        //   低头 = 这一发真正要发出去的 pitch 是俯角（MC 里 pitch > 0 就是往下看）。
        //   贴着边沿低头去点基准面时不潜行，会从边沿掉下去、这次放置也就作废；
        //   条件取「俯角」而不是「脚下是漏斗/堆肥桶」，因为需要低头的场合远不止那两种方块。
        // ★ 2.6.27（D2）：这一发真正要发出去的 pitch 已经按「能不能打中那个面」校正过。
        float effPitch = look.pitch();

        boolean sneak = alwaysSneak.get()
            || (sneakForContainers.get() && (clickingContainer || chestContext))
            || effPitch > 0f;

        // 一发视角包搞定：朝向自检（lookFor）已经解好了「必须落在强制朝向的 90° 扇区内、
        // 且那发视线真能命中被点的面」的 yaw/pitch，这里只发这一发
        // （与「每 tick 只发一发视角包」一致）。
        aimLook(look.hit(), look.yaw(), look.pitch());

        if ((this.pendingYaw != null || this.pendingPitch != null) && debug.get()) {
            boolean movedYaw = this.pendingYaw != null
                && Math.abs(look.yaw() - this.pendingYaw) > 0.01F;
            boolean movedPitch = this.pendingPitch != null
                && Math.abs(look.pitch() - this.pendingPitch) > 0.01F;

            logTrace("强制朝向 yaw=" + this.pendingYaw + " pitch=" + this.pendingPitch
                + "（面向" + dirCn(yawDirOf(this.pendingYaw == null ? 0f : this.pendingYaw))
                + "）以决定方块朝向 → 实发 yaw=" + look.yaw() + " pitch=" + look.pitch()
                + (movedYaw || movedPitch
                    ? "（在该朝向扇区内改瞄，方块朝向不变；原朝向打不中基准面）"
                    : ""));
        }

        if (sneak) {
            DV.of(McApi.class).sendSneak(this.client.player, true);
        }

        DV.of(McApi.class).sendBlockInteract(this.client.player, InteractionHand.MAIN_HAND,
            new BlockHitResult(look.hit(), face, clickPos, false));
        this.client.player.swing(InteractionHand.MAIN_HAND);

        if (sneak && !this.walkSneakHeld) {
            // 走位贴边潜行还按着时不要关：移动途中被关一 tick，Grim 会看到
            // 「实际速度按潜行算、上报状态却是没潜行」的速度对不上。
            DV.of(McApi.class).sendSneak(this.client.player, false);
        }

        if (debug.get()) {
            logTrace("发包 target=" + target.toShortString() + " 点击=" + clickPos.toShortString()
                + " 面=" + face + "（新方块落在 " + landPos.toShortString() + "）"
                + (this.pendingYaw != null ? " [yaw=" + this.pendingYaw + "]" : "")
                + (this.pendingPitch != null ? " [pitch=" + this.pendingPitch + "]" : "")
                + " 实发(yaw=" + String.format("%.1f", look.yaw())
                + ",pitch=" + String.format("%.1f", look.pitch())
                + ",打中=" + String.format("%.2f,%.2f,%.2f", look.hit().x, look.hit().y, look.hit().z) + ")"
                + (sneak ? " [潜行:" + (effPitch > 0f ? "低头放置"
                    : (clickingContainer ? "基准面是容器"
                        : (alwaysSneak.get() ? "常潜行" : "箱子合并"))) + "]" : "")
                + " 点击方块=" + clickState.getBlock().getName().getString());
        }
        return true;
    }

    /** 找一个「相邻有非空气方块、且朝向玩家」的可交互面。返回的是 pos 相对被点方块的方向。 */
    private Direction pickInteractiveSide(BlockPos pos) {
        Direction best = null;
        double bestScore = -Double.MAX_VALUE;
        Vec3 eye = this.client.player.getEyePosition();
        Vec3 center = Vec3.atCenterOf(pos);

        for (Direction d : Direction.values()) {
            BlockState n = this.client.level.getBlockState(pos.relative(d));
            if (n.isAir() || !n.getFluidState().isEmpty()) {
                continue;
            }
            Vec3 face = center.add(offX(d) * 0.5, offY(d) * 0.5, offZ(d) * 0.5);
            double score = -eye.distanceToSqr(face);
            if (score > bestScore) {
                bestScore = score;
                best = d;
            }
        }
        return best;
    }

    /**
     * 标记某个位置「本轮主动让位」：从可达队列里摘掉（本轮不再被挑中），
     * 并触发重新扫描，让别的目标有机会被处理。不计入失败次数。
     *
     * <p><b>2.6.27（D3）</b>：原话——「二层…放置顺序混乱，试图先放置没有基准面存在的漏斗」。
     * 让位除了把自己从可达队列摘掉，还必须让<b>漏斗链队头真的出队</b>并挪到队尾；
     * 否则队头永远是那一格，每 tick 都是同一句「基准还没建好 → 让位」+「按队列执行 N 步」，
     * N 一动不动（实测尾部连刷 10 tick、目标一格没换）。</p>
     */
    private void markDeferred(BlockPos pos) {
        this.deferredThisScan.add(pos);
        this.reachable.remove(pos);
        this.scanValid = false;

        if (this.chainTasks.isEmpty() || !pos.equals(this.chainTasks.peek().pos)) {
            return;
        }

        ChainPick t = this.chainTasks.poll();
        this.chainTasks.addLast(t);
        this.chainDeferStreak++;

        log("漏斗链队头 " + pos.toShortString() + " 让位 → 出队挪到队尾"
            + "（剩 " + this.chainTasks.size() + " 步），本轮接着挑链上基准已建好的下一格");

        // 转满一整条链还没建出一格 → 说明这条链此刻整体不可建，报一次警而不是无声空转
        if (this.chainDeferStreak > this.chainTasks.size()) {
            warn("漏斗链已让位转过一整圈仍没有可建的格子（共 " + this.chainTasks.size()
                + " 步）→ 这条链的基准可能全在别的层/没投影，继续按队列轮询");
            this.chainDeferStreak = 0;
        }
    }

    /**
     * 轻微重试计数：用于「本轮主动让位给别的目标」的场合（例如双箱子的搭档还没建好），
     * 不会像 {@link #markFailed} 那样把位置推向失败上限。
     */
    private void markFailedRetry(BlockPos pos) {
        this.failCount.merge(pos, 1, Integer::sum);
    }

    private void markFailed(BlockPos pos) {
        int n = this.failCount.merge(pos, 1, Integer::sum);
        if (n >= MAX_FAILURES && n % MAX_FAILURES == 0) {
            warn("放弃本轮 " + pos.toShortString() + "（连续失败 " + n + " 次）");
        }
    }

    // ==================== 搭桥 ====================

    private boolean planBridge(BlockPos target) {
        BlockPos anchor = null;
        for (Direction d : Direction.values()) {
            BlockPos c = target.relative(d);
            if (isStableSupport(c)) {
                anchor = c;
                break;
            }
        }
        if (anchor == null) {
            return false;
        }

        BlockPos cur = anchor;
        List<BlockPos> path = new ArrayList<>();
        int dx = Integer.signum(target.getX() - cur.getX());
        int dz = Integer.signum(target.getZ() - cur.getZ());
        int dy = Integer.signum(target.getY() - cur.getY());

        while (cur.getX() != target.getX()) {
            cur = cur.offset(dx, 0, 0);
            path.add(cur);
        }
        while (cur.getZ() != target.getZ()) {
            cur = cur.offset(0, 0, dz);
            path.add(cur);
        }
        while (cur.getY() != target.getY()) {
            cur = cur.offset(0, dy, 0);
            path.add(cur);
        }

        if (!path.isEmpty() && path.get(path.size() - 1).equals(target)) {
            path.remove(path.size() - 1);
        }

        if (path.isEmpty() || path.size() > maxBridge.get()) {
            log("搭桥长度 " + path.size() + " 超出上限 " + maxBridge.get() + "："
                + target.toShortString() + " 锚点 " + anchor.toShortString());
            return false;
        }

        for (BlockPos step : path) {
            if (!this.client.level.getBlockState(step).canBeReplaced()) {
                log("搭桥路径被占用 " + step.toShortString()
                    + "：" + this.client.level.getBlockState(step).getBlock().getName().getString());
                return false;
            }
        }

        this.bridge = path.toArray(new BlockPos[0]);
        this.bridgeIndex = 0;
        this.bridgeTarget = target;
        this.bridgeState = this.reachable.get(target);
        log("搭桥规划：锚点 " + anchor.toShortString() + " → " + target.toShortString()
            + "，共 " + this.bridge.length + " 格脚手架");
        return true;
    }

    private void pumpBridge() {
        if (this.bridgeIndex < this.bridge.length) {
            BlockPos step = this.bridge[this.bridgeIndex];

            if (!hasGlassScaffold()) {
                warn("搭桥需要 " + scaffoldBlock.get().getName().getString() + "，背包里没有，放弃本次搭桥");
                warnNoScaffold();
                giveUpBridge();
                return;
            }

            // 脚手架：点击相邻方块朝向本格的那一面，新方块正好落在本格
            Direction side = pickInteractiveSide(step);
            if (side == null) {
                if (navEnabled.get()) {
                    navTo(step);
                } else {
                    warn("搭桥时找不到可依附的面 " + step.toShortString() + "，放弃搭桥");
                    giveUpBridge();
                }
                return;
            }

            beginPlace(step, null, step.relative(side), side.getOpposite(), true);
            return;
        }

        // 脚手架铺满 → 放真实方块（成功后由 onPlaced 触发拆桥）
        if (this.bridgeTarget != null) {
            BlockState st = this.bridgeState;
            if (st == null) {
                WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
                st = sw == null ? null : sw.getBlockState(this.bridgeTarget);
            }
            log("脚手架就位，放置目标方块 " + this.bridgeTarget.toShortString());
            clearPending();
            place(this.bridgeTarget, st);
            // place() 没起 pending（例如目标已一致/被占用）时不会回调 onPlaced，这里兜底拆桥
            if (!hasPending()) {
                queueBridgeTeardown();
            }
            return;
        }
        giveUpBridge();
    }

    private void giveUpBridge() {
        this.bridge = new BlockPos[0];
        this.bridgeIndex = 0;
        this.bridgeTarget = null;
        this.bridgeState = null;
        this.scanValid = false;
    }

    private boolean isStableSupport(BlockPos pos) {
        BlockState s = this.client.level.getBlockState(pos);
        if (s.isAir() || s.canBeReplaced()) {
            return false;
        }
        if (glassLike(s.getBlock())) {
            return false;
        }
        return !this.client.level.getBlockState(pos.below()).canBeReplaced();
    }

    // ==================== 拆脚手架 ====================

    private void enqueueBreak(BlockPos pos) {
        if (!this.breakQueue.contains(pos)) {
            this.breakQueue.add(pos);
        }
    }

    private boolean pumpBreaking() {
        if (this.breakQueue.isEmpty()) {
            return false;
        }
        if (!breakScaffold.get()) {
            this.breakQueue.clear();
            return false;
        }

        BlockPos pos = this.breakQueue.remove(this.breakQueue.size() - 1);
        if (!isScaffold(pos)) {
            return true;
        }

        boolean done = this.breaker.mine(this.client, this.client.player, pos);
        if (!done) {
            this.breakQueue.add(pos);
        } else {
            logTrace("已拆除脚手架 " + pos.toShortString());
        }
        return true;
    }

    // ==================== 挖掉占据投影位置的错误方块 ====================

    private boolean hasPendingMine() {
        return this.mineTarget != null;
    }

    private void beginMineWrongBlock(BlockPos pos, BlockState want) {
        this.mineTarget = pos;
        this.mineWant = want;

        // 挖之前先把工具换对（否则用错工具会极慢甚至挖不动）
        if (needsPickaxe(pos, this.client.level.getBlockState(pos))) {
            ensureHand(Items.NETHERITE_PICKAXE);
            ensureHand(Items.DIAMOND_PICKAXE);
            ensureHand(Items.IRON_PICKAXE);
            ensureHand(Items.STONE_PICKAXE);
            ensureHand(Items.WOODEN_PICKAXE);
        }

        log("投影位置 " + pos.toShortString() + " 被「"
            + this.client.level.getBlockState(pos).getBlock().getName().getString()
            + "」占据（应为 " + want.getBlock().getName().getString() + "）→ 先挖掉它");
    }

    /**
     * 推进「挖掉错误方块」，挖完后落回可达队列，下一轮就会自动放上正确方块。
     *
     * @return 是否消耗了本 tick
     */
    private boolean pumpMining() {
        if (this.mineTarget == null) {
            return false;
        }

        BlockPos pos = this.mineTarget;
        boolean done = this.breaker.mine(this.client, this.client.player, pos);

        if (done) {
            log("已挖掉错误方块 " + pos.toShortString() + " → 稍后放上正确的");
            this.mineTarget = null;
            this.mineWant = null;
            this.breaker.reset();
            this.scanValid = false;
            return true;
        }

        // 超时兜底：避免卡在挖不动的方块上（例如工具太差/被保护）
        if (this.breaker.ticks() > 200) {
            warn("挖 " + pos.toShortString() + " 超过 200 tick 仍未挖掉（工具不足或被保护）→ 放弃该位置");
            BlockPos fail = pos;
            this.mineTarget = null;
            this.mineWant = null;
            this.breaker.reset();
            markFailed(fail);
            this.scanValid = false;
        }

        return true;
    }

    /** 手上工具等级是否明显不足以挖这个方块（只做保守判断：未持镐而方块需要镐）。 */
    private boolean needsPickaxe(BlockPos pos, BlockState state) {
        if (state.isAir() || state.getDestroySpeed(this.client.level, pos) < 0.0F) {
            return false;
        }

        boolean requiresPickaxe = state.is(net.minecraft.tags.BlockTags.NEEDS_STONE_TOOL)
            || state.is(net.minecraft.tags.BlockTags.NEEDS_IRON_TOOL)
            || state.is(net.minecraft.tags.BlockTags.NEEDS_DIAMOND_TOOL);

        if (!requiresPickaxe) {
            return false;
        }

        return !this.client.player.getMainHandItem().is(net.minecraft.tags.ItemTags.PICKAXES);
    }

    // ==================== 视线与站位 ====================

    /**
     * 「现在能不能直接点到 clicked 的这个面」。
     *
     * <p>原来的实现只做了一次射线、且只判断「没打中任何东西」，这既漏了<b>玩家朝向</b>
     * 也漏了<b>被点方块自己</b>，导致大量误判「看不见」→ 每次都要求走位 → 走位又不达成
     * → 目标一路漂走（实测 31 次建锁 0 次达成，玩家 30~39 tick 原地不动）。</p>
     *
     * <p>现在按服务端真正会校验的三件事来判断：</p>
     * <ol>
     *   <li><b>距离</b>：眼睛到该面中心不超过触及距离；</li>
     *   <li><b>朝向</b>：视线方向与该面的法线夹角不能太偏（超过约 80° 就点不到）；</li>
     *   <li><b>遮挡</b>：眼睛到面中心之间没有被别的方块挡住（允许起点落在被点方块自身内部）。</li>
     * </ol>
     */
    private boolean faceVisible(BlockPos clicked, Direction face) {
        Vec3 eye = this.client.player.getEyePosition();
        Vec3 target = Vec3.atCenterOf(clicked).add(offX(face) * 0.5, offY(face) * 0.5, offZ(face) * 0.5);

        // ① 距离
        double dist = eye.distanceTo(target);

        if (dist > placeReach.get()) {
            return false;
        }

        // ② 朝向：视线与「由面指向眼睛」的方向不能背对
        Vec3 toEye = eye.subtract(target);

        if (toEye.lengthSqr() > 1.0E-6) {
            Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
            double cos = toEye.normalize().dot(normal);

            // cos <= 0 表示眼睛在面的背面；这里放宽到 cos >= -0.17（约 100°），
            // 因为服务端判定比理想几何宽松，过于严格会不断误判。
            if (cos < -0.17) {
                return false;
            }
        }

        // ③ 遮挡：从眼睛射向面中心，只要打中的是「被点的这一格自己」就不算遮挡
        var hit = this.client.level.clip(new net.minecraft.world.level.ClipContext(
            eye, target,
            net.minecraft.world.level.ClipContext.Block.COLLIDER,
            net.minecraft.world.level.ClipContext.Fluid.NONE,
            this.client.player));

        if (hit == null || hit.getType() == net.minecraft.world.phys.HitResult.Type.MISS) {
            return true;
        }

        // 打中了自己 → 说明中间没有别的东西挡住
        return hit.getBlockPos().equals(clicked);
    }

    /**
     * 视线被挡住时，找一个「能正对该基准面」的落脚点并交给 Baritone。
     *
     * @return 是否已经下发寻路（true 表示本轮不要发包）
     */
    private boolean navigateToFace(BlockPos clicked, Direction face) {
        if (!navEnabled.get() || this.baritone == null) {
            return false;
        }

        // ★ 硬上限：同一个基准面连续让位这么多次仍未达成，就直接放行、不再导航。
        //   理由：faceVisible 是客户端自行射线判断，基准面明明能点也可能误判「看不见」，
        //   于是它一路只建导航锁、永不发放置包（实测同一格刷几百条、一个都放不上）。
        //   超过上限就交给服务端裁决，不再被客户端预判卡死。
        if (this.faceNavMissStreak >= MAX_FACE_NAV_ATTEMPTS) {
            if (debug.get()) {
                logTrace("基准面 " + clicked.toShortString() + " 连续让位 "
                    + this.faceNavMissStreak + " 次仍未达成 → 放弃导航，直接尝试放置");
            }
            return false;
        }

        // 同一个面反复尝试过还站不到 → 不再死循环，交给调用方兜底
        int tries = this.faceNavFails.getOrDefault(clicked, 0);
        if (tries >= 3) {
            return false;
        }

        // 收集全部可用落脚点（按距玩家由近及远）。
        // 关键：孤立一个候选点可能落在 Baritone 到不了的封闭区域里，
        // 必须准备「下一个候选」以便走不到就换——而不是死等它。
        List<BlockPos> spots = findVisibleStandSpots(clicked, face);
        if (spots.isEmpty()) {
            this.faceNavFails.put(clicked, tries + 1);
            return false;
        }

        // 已经在为这个基准面寻路 → 只累计耗时，不重发路线
        if (this.navTarget != null && this.navTarget.equals(clicked)) {
            this.navTicks++;

            boolean reached = faceVisible(clicked, face);
            long stillTicks = this.tickCounter - this.lastMoveTick;

            if (reached) {
                log("导航锁达成 " + clicked.toShortString() + "：已能看见 " + face + " 面");
                this.faceNavMissStreak = 0; // 有进展 → 重置
                BaritoneBridge.cancel(this.baritone);
                clearAllNav();
                return true;
            }

            // 换落脚点：① 玩家长时间原地不动 ② 这个点用太久
            if (stillTicks >= NAV_STUCK_TICKS) {
                this.faceNavSpotIndex++;
                log("落脚点 " + (this.navSpot == null ? "?" : this.navSpot.toShortString())
                    + " 走不到（玩家已 " + stillTicks + " tick 未移动）→ 换下一个候选（第 "
                    + (this.faceNavSpotIndex + 1) + "/" + spots.size() + " 个）");
                this.lastMoveTick = this.tickCounter; // 换点后重新计时
            } else if (this.navTicks > NAV_TIMEOUT_TICKS) {
                this.faceNavSpotIndex++;
                log("落脚点 " + (this.navSpot == null ? "?" : this.navSpot.toShortString())
                    + " 超时 " + this.navTicks + " tick → 换下一个候选（第 "
                    + (this.faceNavSpotIndex + 1) + "/" + spots.size() + " 个）");
            } else {
                return true; // 还在路上，什么都不做
            }

            if (this.faceNavSpotIndex >= spots.size()) {
                log("全部 " + spots.size() + " 个落脚点都到不了 " + clicked.toShortString()
                    + " → 记为不可达，换目标");
                this.faceNavFails.merge(clicked, 1, Integer::sum);
                BaritoneBridge.cancel(this.baritone);
                clearAllNav();
                return true;
            }

            // 换到下一个候选点，重发路线
            this.navTicks = 0;
            BlockPos next = spots.get(this.faceNavSpotIndex);
            this.navSpot = next;
            log("换落脚点 → " + next.toShortString() + "（第 "
                + (this.faceNavSpotIndex + 1) + "/" + spots.size() + " 个，距玩家 "
                + (int) Math.sqrt(next.distSqr(this.client.player.blockPosition())) + " 格）");
            pathNear(next, 2);
            return true;
        }

        // 正在去「别的」目标 → 让它走完，不抢
        if (this.navTarget != null) {
            this.navTicks++;

            boolean reached = this.faceNavTarget != null && this.faceNavFace != null
                ? faceVisible(this.navTarget, this.faceNavFace)
                : arrivedNear(this.navTarget);

            if (!reached && this.navTicks <= NAV_TIMEOUT_TICKS) {
                return true;
            }

            log("释放导航锁 " + this.navTarget.toShortString()
                + (reached ? "（已达成）" : "（超时 " + this.navTicks + " tick）")
                + "，让位给 " + clicked.toShortString());

            if (!reached) {
                this.faceNavFails.merge(this.navTarget, 1, Integer::sum);
                this.faceNavMissStreak++;
            } else {
                this.faceNavMissStreak = 0;
            }

            BaritoneBridge.cancel(this.baritone);
            clearAllNav();
            return true; // 下一 tick 再规划，避免连锁切换
        }

        // 当前空闲 → 建立新锁，从最近的落脚点开始试
        this.faceNavMissStreak++;
        this.faceNavTarget = clicked;
        this.faceNavFace = face;
        this.faceNavTicks = 0;
        this.navTarget = clicked;
        this.navTicks = 0;
        this.faceNavSpotIndex = 0;
        this.navSpot = spots.get(0);

        log("建立导航锁 " + clicked.toShortString() + "（需面对 " + face.getOpposite()
            + "），共 " + spots.size() + " 个候选落脚点，先试最近的 "
            + this.navSpot.toShortString());

        // 允许 Baritone 在途中穿过投影（只约束「最终落脚点」不站在当前层投影方块上）。
        // 用 pathNear 而不是 GoalBlock：让 Baritone 自己挑一个站得住的落脚点，
        // 我们猜的那一格进不去也不会卡死。
        pathNear(this.navSpot, 2);
        return true;
    }

    /** 清掉「为看基准面」的寻路状态（不影响"离开投影格"那套）。 */
    private void clearFaceNav() {
        this.faceNavTarget = null;
        this.faceNavFace = null;
        this.faceNavTicks = 0;
        this.navSpot = null;
        this.faceNavSpotIndex = 0;
    }

    /** 两套寻路状态一起清（切层 / 停用 / 空闲时用）。 */
    private void clearAllNav() {
        // 诊断：锁定中的目标若被清掉，把调用栈写进日志，便于定位「谁在清锁」
        if (this.logPath != null && this.navTarget != null) {
            StackTraceElement[] st = Thread.currentThread().getStackTrace();
            StringBuilder sb = new StringBuilder("清锁诊断：navTarget=")
                .append(this.navTarget.toShortString())
                .append(" faceNav=")
                .append(this.faceNavTarget == null ? "null" : this.faceNavTarget.toShortString())
                .append(" tick=").append(this.navTicks)
                .append(" 调用栈=");

            for (int i = 1; i < Math.min(st.length, 6); i++) {
                sb.append(st[i].getMethodName()).append(" < ");
            }
            append("DEBUG", sb.toString(), false);
        }

        clearFaceNav();
        clearNav();
    }

    /**
     * 收集所有「能看见 {@code clicked} 的 {@code face} 面」的落脚点，按<b>距玩家由近及远</b>排序。
     *
     * <p>为什么返回列表而不是单个点：孤立的一个候选点可能落在一个 Baritone 根本到不了的
     * 封闭区域里（例如被漏斗排围住的那一侧），死等它只会永远卡住。按玩家距离排序后逐个尝试，
     * 走到不了就换下一个——通常下一个就在「空出来的那一面」，可以直接跳上/绕过去。</p>
     */
    private List<BlockPos> findVisibleStandSpots(BlockPos clicked, Direction face) {
        Set<BlockPos> seen = new HashSet<>();
        List<BlockPos> out = new ArrayList<>();
        BlockPos playerPos = this.client.player.blockPosition();

        // 法向由近及远，逐格扫周围的 3x3（同高与低一格）
        for (int d = 1; d <= 3; d++) {
            BlockPos base = clicked.relative(face, d);

            for (int dy = 1; dy >= -1; dy--) {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        BlockPos c = base.offset(dx, dy, dz);

                        if (!seen.add(c)) {
                            continue;
                        }
                        if (!safeStanding(c)) {
                            continue;
                        }
                        if (!eyeToFaceClear(c, clicked, face)) {
                            continue;
                        }
                        // ★ 2.6.27（D2）：从这一格还得「按本次要求的朝向」真能打到那个面，
                        //   否则走过去也是白走——发包时那发视线照样打不中、服务端照样拒绝。
                        if (!lookOkFrom(c, clicked, face)) {
                            continue;
                        }
                        out.add(c);
                    }
                }
            }
        }

        // 排序优先级：
        //   ① 同距玩家先试近的；
        //   ② 同距离时，优先「不比目标低」的落脚点 —— 已经建好的那层方块是可以踩上去的，
        //      不该为了到目标而往下挖。低位候选排到最后，只有当上层实在没有落脚点时才用。
        out.sort((a, b) -> {
            int c = Double.compare(a.distSqr(playerPos), b.distSqr(playerPos));
            if (c != 0) {
                return c;
            }
            boolean aBelow = a.getY() < clicked.getY();
            boolean bBelow = b.getY() < clicked.getY();
            if (aBelow != bBelow) {
                return aBelow ? 1 : -1; // 不低的排前面
            }
            return Integer.compare(b.getY(), a.getY()); // 都同侧时，高的优先
        });
        return out;
    }

    /**
     * 看不见基准面时：先看这个方块的<b>周围有没有别的可放置面</b>，找一个「能看见那个面」的落脚点走过去。
     *
     * <p>这是用户要求的顺序：看不见就换个面 → 换不了再用辅助方块搭过去（后者由
     * {@code tryPlaceWithSupport(..., useScaffold=true)} 负责）。</p>
     *
     * <p>典型场景：目标在 y=-60，唯一理想的基准是 y=-61 的地面，但玩家站在正上方、
     * 视线被自己脚下的目标格挡住。此时从侧面贴着一个已放置的邻近方块去点，就能正常放置。</p>
     *
     * @return 是否已下发寻路（true 表示本轮不要发包）
     */
    private boolean findVisibleApproach(BlockPos target) {
        if (!navEnabled.get() || this.baritone == null || this.client.player == null) {
            return false;
        }

        if (this.approachBlockedTicks.getOrDefault(target, 0) > MAX_APPROACH_TICKS) {
            return false; // 试够了，交给调用方强制发包
        }

        // 每次「看不见」都计数（不只是找到落脚点时），否则上限永远不会触发
        this.approachBlockedTicks.merge(target, 1, Integer::sum);

        // 已经有别的导航锁在走 → 别抢，让它走完（与 navigateToFace 的既有约定一致）
        if (this.navTarget != null) {
            this.navTicks++;

            if (this.navTicks <= NAV_TIMEOUT_TICKS) {
                return true; // 还在路上，本 tick 不发包
            }

            log("换面导航超时 " + this.navTicks + " tick，释放导航锁 " + this.navTarget.toShortString());
            BaritoneBridge.cancel(this.baritone);
            clearAllNav();
            return true;
        }

        BlockPos pp = this.client.player.blockPosition();

        // 按「离玩家近」优先试六个方向；优先水平方向（更容易站住、也不容易挡住自己）
        List<Direction> dirs = new ArrayList<>(List.of(Direction.values()));
        dirs.sort((a, b) -> {
            boolean ah = a.getAxis().isHorizontal();
            boolean bh = b.getAxis().isHorizontal();

            if (ah != bh) {
                return ah ? -1 : 1;
            }

            BlockPos na = target.relative(a);
            BlockPos nb = target.relative(b);
            return Integer.compare(manhattan(na, pp), manhattan(nb, pp));
        });

        for (Direction d : dirs) {
            BlockPos ref = target.relative(d);
            BlockState refState = this.client.level.getBlockState(ref);

            // 这个面得有「真实存在」的基准方块才能点
            if (refState.isAir() || refState.canBeReplaced()) {
                continue;
            }

            Direction face = d.getOpposite();

            // 已经能看见这个面 → 不必再找位置（交给调用方照常发包）
            if (faceVisible(ref, face)) {
                return false;
            }

            BlockPos spot = findVisibleStandSpot(ref, face);

            if (spot == null) {
                continue;
            }

            // 建立导航锁，让「等待/超时」都走同一套逻辑，不会和其它目标互相抢
            this.faceNavTarget = ref;
            this.faceNavFace = face;
            this.faceNavTicks = 0;
            this.navTarget = ref;
            this.navTicks = 0;
            this.navSpot = spot;
            this.faceNavSpotIndex = 0;

            log("目标 " + target.toShortString() + " 的 " + d + " 方向有基准 "
                + ref.toShortString() + "，但看不见其 " + face + " 面"
                + " → 走到 " + spot.toShortString() + " 正对该面");
            pathNear(spot, 1);
            return true;
        }

        return false;
    }

    /** 两个方块位置的曼哈顿距离，用于「哪一面离玩家近」。 */
    private static int manhattan(BlockPos a, BlockPos b) {
        return Math.abs(a.getX() - b.getX())
            + Math.abs(a.getY() - b.getY())
            + Math.abs(a.getZ() - b.getZ());
    }

    /**
     * 走到目标格<b>旁边</b>再放——这是实测里唯一的放置方式。
     *
     * <p>行为记录统计（285 次放置）：眼睛到落点的水平距离 0~1.5 格占 <b>90.5%</b>、
     * 3D 距离 0~2 格占 <b>94.4%</b>、脚位与落点同层或差 1 格占 <b>284/285</b>。
     * 也就是说人永远贴着那一格放，从不会隔着老远伸手。</p>
     *
     * <p>落脚点候选只取目标格的水平四邻（地面够得着的话再退到上方一格），
     * 全部不合格就返回 false——那种情况该由调用方改用脚手架，而不是硬伸过去放。</p>
     *
     * <p>选中的落脚点会记在 {@link #adjacentSpot}，只要还没到位就一直走同一格，
     * 避免每 tick 重算候选导致来回跳变。</p>
     *
     * @return 是否已经在下发/维持寻路（true 表示本轮不要发包）
     */
    private boolean navigateAdjacent(BlockPos target, BlockPos clickPos, Direction clickFace) {
        if (!navEnabled.get() || this.baritone == null || this.client.player == null) {
            return false;
        }

        if (this.adjacentTarget == null || !this.adjacentTarget.equals(target)) {
            this.adjacentTarget = target;
            this.adjacentSpot = null;
        }

        // 站位失效就重算：站位现在是每次放置的必经之路，缓存的站位一旦不成立
        // （脚下方块被挖掉/被占），继续朝那一格走会让每一格都耗到超时才 markFailed。
        // ★ 还要排除「站在被点方块自己的正上方」——原话：站在箱子上以箱子的面为基准放不了。
        boolean level = levelStanceMode();

        if (this.adjacentSpot != null
            && !validStance(this.adjacentSpot, target, level, clickPos)) {
            this.adjacentSpot = null;
        }

        // ★ 2.6.27（D2）：缓存的站位本身按要求的朝向打不中基准面 → 连记忆体一起作废，
        //   否则会朝一格「走到了也发不出合法包」的落脚点反复走。
        if (this.adjacentSpot != null && !lookOkFrom(this.adjacentSpot, clickPos, clickFace)) {
            this.adjacentSpot = null;
            this.stanceMemoTarget = null;
            this.stanceMemoSpot = null;
        }

        // 已经站好了 → 不再下发，交给调用方发包
        if (inStance(target)) {
            this.adjacentSpot = null;
            this.placeNavSpot = null; // 已到位，释放导航占用

            // ★ 2.6.27（D2）：站是站到了，可按要求的朝向这一发打不中那个基准面
            //   → 作废站位与记忆体、改挑一个「从那里真能打到面」的落脚点，
            //   不能站在原地反复发一发服务端必然拒绝的右键。
            if (clickPos != null && clickFace != null
                && lookNow(clickPos, clickFace) == null) {
                this.stanceMemoTarget = null;
                this.stanceMemoSpot = null;
                this.stanceSkipWhy = "已经站到位，但按要求的朝向从这里打不中 "
                    + clickPos.toShortString() + " 的 " + clickFace
                    + " 面 → 换一个落脚点（2.6.27 朝向自检）";
                logStanceSkip();
                return false;
            }

            return false;
        }

        if (this.adjacentSpot == null) {
            this.adjacentSpot = findStanceSpot(target, clickPos, clickFace);

            if (this.adjacentSpot == null) {
                // ★ 目标附近没有能站的格子（太远、或被待建格占满）。
                //   这时必须**先寻路靠近目标**，不能就这么返回 false——
                //   否则玩家原地不动、每 tick 重复「够不着」直到超时（真实故障：
                //   目标在 7.95 格外，日志反复打印「够不着」，玩家一步没走）。
                if (!this.navNearTargetIssued || !target.equals(this.navNearTarget)) {
                    this.navNearTarget = target;
                    this.navNearTargetIssued = true;
                    log("目标 " + target.toShortString() + " 附近没有落脚点 → 先让 Baritone 靠近它"
                        + "（原因见上面「站位：」那一行）");
                    pathNear(target, 2);

                    // 诊断：把目标四邻的状态逐格打出来，便于看清是什么占了落脚点
                    if (debug.get()) {
                        StringBuilder sb = new StringBuilder("  目标四邻诊断：");

                        for (Direction d : Direction.values()) {
                            if (!d.getAxis().isHorizontal()) {
                                continue;
                            }

                            BlockPos c = target.relative(d);
                            BlockState cw = this.client.level.getBlockState(c);
                            sb.append("\n    ").append(d).append(' ').append(c.toShortString())
                                .append(" 世界=").append(cw.isAir() ? "空气" : cw.getBlock().getName().getString())
                                .append(" 待建=").append(isPendingBuildAt(c) ? "是" : "否")
                                .append(" 可站=").append(safeStanding(c) ? "是" : "否");
                        }

                        log(sb.toString());
                    }
                } else if (manhattan(this.client.player.blockPosition(), target) <= 2) {
                    // ★ 2.6.27（D1）：已经贴上来了却仍然没有落脚点 → 交回给调用方垫玻璃。
                    //   这里若继续 return true，pathNear 每 tick 都「已经下发过了」，
                    //   placeScaffoldForFooting 永远轮不到，就会一直耗到超时（真实风险）。
                    return false;
                }

                this.navTarget = target;
                this.navTicks++;
                return true; // 正在靠近，本轮不发包
            }

            this.navNearTargetIssued = false;
            this.navNearTarget = null;

            log("站到 " + target.toShortString() + " 旁边：走到 " + this.adjacentSpot.toShortString()
                + "（实测放置几乎都贴着目标格，不再从远处伸手）");
        }

        // 维持同一条路线；已经在走就不重复下发
        if (this.navTarget != null && this.navTarget.equals(this.adjacentSpot)) {
            this.navTicks++;
            return true;
        }

        if (this.navTarget != null) {
            BaritoneBridge.cancel(this.baritone);
            clearAllNav();
        }

        this.navTarget = this.adjacentSpot;
        this.navTicks = 0;
        this.placeNavSpot = this.adjacentSpot; // 放置流程占用导航
        pathNear(this.adjacentSpot, 1);
        return true;
    }

    /** 玩家是否已经贴着目标格站好（脚在目标格的水平四邻、或就在目标格正上方一格）。 */
    private boolean isAdjacentTo(BlockPos target) {
        BlockPos feet = this.client.player.blockPosition();
        return isAdjacentSpot(feet, target);
    }

    /**
     * 目标格四周没有现成落脚点时，垫一块辅助方块给自己创造落脚点。
     *
     * <p>典型场景：漏斗管里侧那一圈，目标格的四个水平邻格全是待建的投影格，
     * 一个能站的都没有。这时必须垫一块玻璃踩上去、把目标方块放了，再敲掉玻璃——
     * 也就是用户说的「看不见基准面就创造基准面」。</p>
     *
     * <p>垫的位置必须满足两个条件：① 站在那里与目标格相邻（够得着）；
     * ② 那一格的世界方块是空气、可放脚手架（不破坏任何已有内容）。</p>
     *
     * @return 是否已经发起「垫落脚点」的放置
     */
    private boolean placeScaffoldForFooting(BlockPos target) {
        if (!hasGlassScaffold()) {
            warnNoScaffold();
            return false;
        }

        BlockPos feet = this.client.player.blockPosition();
        BlockPos best = null;
        Direction bestFace = null;

        // 候选 = 目标格的水平四邻；按「离玩家近」优先
        List<BlockPos> cands = new ArrayList<>();

        for (Direction d : Direction.values()) {
            if (d.getAxis().isHorizontal()) {
                cands.add(target.relative(d));
            }
        }

        cands.sort((a, b) -> Integer.compare(manhattan(a, feet), manhattan(b, feet)));

        for (BlockPos c : cands) {
            // 那一格现在是空气才能垫（不覆盖任何已有内容）
            if (!this.client.level.getBlockState(c).isAir()) {
                continue;
            }

            // 优先用「正下方」那块作基准：点它的 up 面，完全不碰建筑本体。
            // 脚手架本身必须有点击面，且几何要满足 clicked.offset(face) == c。
            BlockPos below = c.below();

            if (!this.client.level.getBlockState(below).isAir()
                && !this.client.level.getBlockState(below).canBeReplaced()) {
                best = c;
                bestFace = Direction.UP;
                break;
            }

            // 下方没有依托 → 退而求其次，找个已有方块做侧向基准
            for (Direction d : Direction.values()) {
                BlockPos ref = c.relative(d);
                BlockState s = this.client.level.getBlockState(ref);

                if (!s.isAir() && !s.canBeReplaced()) {
                    best = c;
                    bestFace = d.getOpposite();
                    break;
                }
            }

            if (best != null) {
                break;
            }
        }

        if (best == null) {
            return false;
        }

        BlockPos ref = best.relative(bestFace);
        log("目标 " + target.toShortString() + " 四周没有落脚点 → 先垫一块辅助方块在 "
            + best.toShortString() + " 站上去（放完目标后敲掉）");

        beginPlace(best, null, ref, bestFace, true);
        return true;
    }

    /** 落在 target 旁边、且和某个待建投影格不冲突的落脚点。 */
    private BlockPos findAdjacentSpot(BlockPos target) {
        BlockPos feet = this.client.player.blockPosition();

        // ★ 依据录像的精确分布（200 刀）：
        //     dy=1 dx=0 dz=0  122 次（站在落点正上方一格）
        //     dy=1 dx=0 dz=1   38 次
        //     dy=1 dx=1 dz=0   28 次
        //   即 188/200 都是「脚比落点高一层」。同层（dy=0）会与身体碰撞、
        //   被服务端拒绝（实测 26 次），所以落脚点只取「目标格上方那一层」的格子。
        List<BlockPos> cands = new ArrayList<>();

        // ① 目标格正上方（实测最常见，122 次）
        cands.add(target.above());

        // ② 目标格上方那一层的水平邻格（实测 66 次）
        for (Direction d : Direction.values()) {
            if (d.getAxis().isHorizontal()) {
                cands.add(target.above().relative(d));
            }
        }

        cands.sort((a, b) -> Integer.compare(manhattan(a, feet), manhattan(b, feet)));

        for (BlockPos c : cands) {
            if (c.equals(target)) {
                continue; // 绝不把落脚点选成目标格本身
            }

            if (isAdjacentSpot(c, target) && safeStanding(c)) {
                return c;
            }
        }

        return null;
    }

    /**
     * 站位是否正好落在<b>被点的那个基准方块自己那一列</b>（= 站在它上面）。
     *
     * <p>几何上：站在一个方块顶上看它的<b>侧面</b>，射线会先撞上它自己的顶边，
     * 侧面根本露不出来。用户原话：
     * 「放了箱子然后站上去…但是接下来没有潜行和移动到边缘。
     *   没有移动到边沿就无法看到箱子的侧面，也就是没有对着基准面放置，
     *   而这样的放置是不合法的」。
     * 所以这类站位一律不用——要么换到旁边那一格（= 走到边沿），要么垫玻璃另起基准。</p>
     */
    private boolean standingOnClicked(BlockPos spot, BlockPos clickPos) {
        return clickPos != null && spot != null && spot.below().equals(clickPos);
    }

    /**
     * 找一个「站得住 + 看得见基准面 + 不站在被点方块上」的落脚点。
     *
     * <p>有基准面时优先取 {@link #findVisibleStandSpots}——它逐格做过
     * 「眼睛到面中心无遮挡」的筛选，也就是用户要的<b>走到那一面看得见的边沿</b>；
     * 再叠加乙站位 {@link #isAdjacentSpot}。拿不到才退回只按距离挑的 {@link #findAdjacentSpot}。</p>
     *
     * <p>结果按 (目标格, 被点格) 记忆 40 tick；世界变了（放上方块/挖掉）到点会重扫。</p>
     */
    private BlockPos findStanceSpot(BlockPos target, BlockPos clickPos, Direction clickFace) {
        boolean level = levelStanceMode();

        boolean memoHit = target.equals(this.stanceMemoTarget)
            && (clickPos == null ? this.stanceMemoClick == null : clickPos.equals(this.stanceMemoClick))
            && this.stanceMemoLevel == level
            && this.tickCounter - this.stanceMemoTick < 40L;

        if (memoHit) {
            BlockPos m = this.stanceMemoSpot;

            if (m == null) {
                return null;
            }

            if (validStance(m, target, level, clickPos)) {
                return m;
            }
        }

        BlockPos found = null;
        this.stanceSkipWhy = null;

        // ★ C1：六向方块 + 投影要水平朝向 → 乙站位（脚比落点高一层）只能放朝上的，
        //   必须改用「与底面平齐」的同层站位。原话见 findLevelSpot 的注释。
        if (level) {
            found = findLevelSpot(target, clickPos, clickFace);

            if (found == null) {
                this.stanceSkipWhy = "六向方块要求水平朝向 → 必须与它的底面平齐"
                    + "（同层、水平隔 1.5~3 格），附近找不到这样的落脚点";
            }
        } else if (clickPos != null && clickFace != null) {
            for (BlockPos c : findVisibleStandSpots(clickPos, clickFace)) {
                if (!isAdjacentSpot(c, target)) {
                    continue;
                }

                if (standingOnClicked(c, clickPos)) {
                    continue;
                }

                found = c;   // findVisibleStandSpots 已按「离玩家近」排序
                break;
            }
        }

        if (found == null && !level) {
            BlockPos c = findAdjacentSpot(target);

            if (c == null) {
                this.stanceSkipWhy = "目标上方那一层没有站得住的格子（要踩的方块还没建好）";
            } else if (standingOnClicked(c, clickPos)) {
                // 唯一候选正好在被点方块顶上 —— 站上去看不到它的侧面，宁可另起落脚点
                this.stanceSkipWhy = "唯一的落脚点 " + c.toShortString()
                    + " 就在被点方块 " + clickPos.toShortString() + " 的顶上（站上去看不到它的侧面）→ 不用它";
            } else if (!lookOkFrom(c, clickPos, clickFace)) {
                // ★ 2.6.27（D2）：退而求其次挑的这一格，按要求的朝向也打不中那个面 → 也不用它
                this.stanceSkipWhy = "退而求其次的落脚点 " + c.toShortString()
                    + " 按要求的朝向从那里打不中 " + clickPos.toShortString() + " 的 " + clickFace
                    + " 面 → 不用它";
            } else {
                found = c;
            }
        }

        this.stanceMemoTarget = target;
        this.stanceMemoClick = clickPos;
        this.stanceMemoSpot = found;
        this.stanceMemoTick = this.tickCounter;
        this.stanceMemoLevel = level;
        return found;
    }

    /**
     * 站位 {@code c} 在本次模式下是否成立（用于记忆体的复检）。
     *
     * @param level true = 六向水平朝向的同层站位；false = 乙站位（脚比落点高一层）
     */
    private boolean validStance(BlockPos c, BlockPos target, boolean level, BlockPos clickPos) {
        boolean okPos = level ? isLevelSpot(c, target) : isAdjacentSpot(c, target);
        return okPos && safeStanding(c) && !standingOnClicked(c, clickPos);
    }

    /**
     * 本次放置是否要走「六向方块 + 水平朝向」的同层站位。
     *
     * <p>只有带 {@code FACING}（六向）且投影要求水平朝向的方块才算；
     * 只带 {@code HORIZONTAL_FACING} 的方块天生就是水平朝向，不需要这一套；</p>
     *
     * <p>原话：「这个方块他是六向的，比如一个活塞，以上面的普通方式无法放置水平朝向的活塞，
     * 只能放置出朝上的活塞，于是我不得不先移动到与他的底面平齐，才能放置出水平朝向」。</p>
     */
    private boolean levelStanceMode() {
        return isSixWayHorizontal(this.pendingState);
    }

    private boolean isSixWayHorizontal(BlockState want) {
        if (want == null || !want.hasProperty(BlockStateProperties.FACING)) {
            return false;
        }

        Direction d = want.getValue(BlockStateProperties.FACING);
        return d != null && d.getAxis().isHorizontal();
    }

    /** 当前是否已经站到「本次放置」该站的位置（按站位模式分流）。 */
    private boolean inStance(BlockPos target) {
        BlockPos feet = this.client.player.blockPosition();
        return levelStanceMode() ? isLevelSpot(feet, target) : isAdjacentSpot(feet, target);
    }

    /**
     * 「与目标方块<b>底面平齐</b>」的站位判定：同层 + 水平隔 1.5~3 格。
     *
     * <p>1.5 的下限保证不与目标方块的身体碰撞（同层站在旁边必须隔开一点），
     * 同时把俯仰压在 45° 以内（方块中心在脚下 0.62 处）；上限对齐 {@code placeReach} 默认 3.00。</p>
     */
    private boolean isLevelSpot(BlockPos spot, BlockPos target) {
        if (spot.getY() != target.getY()) {
            return false;
        }

        double d2 = spot.distSqr(target);
        return d2 >= 2.25 && d2 <= 9.0;
    }

    /**
     * 六向水平朝向的专用站位：与目标方块<b>底面平齐</b>（脚与落点同层）+ 水平隔 1.5~3 格。
     *
     * <p>原话：「以上面的普通方式无法放置水平朝向的活塞，只能放置出朝上的活塞，
     * 于是我不得不先移动到与他的底面平齐，才能放置出水平朝向」；
     * 实测 162107 活塞 t29 脚 y=-58（高一层）→ {@code facing=up}，
     * t192 脚 y=-59（与底面平齐、潜行、dz=2、pitch=21.3）→ {@code facing=south}。</p>
     *
     * <p>先要「眼睛看得见基准面」的候选，一组都没有再放宽到不看可见性——
     * 放不出水平朝向的根因是<b>角度</b>，看得见是加分项而不是硬条件。</p>
     */
    private BlockPos findLevelSpot(BlockPos target, BlockPos clickPos, Direction clickFace) {
        BlockPos feet = this.client.player.blockPosition();
        List<BlockPos> seen = new ArrayList<>();
        List<BlockPos> clear = new ArrayList<>();

        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                double h = Math.sqrt((double) dx * dx + (double) dz * dz);

                if (h < 1.5 || h > 3.0) {
                    continue;
                }

                BlockPos c = target.offset(dx, 0, dz);

                if (c.equals(target) || !safeStanding(c) || standingOnClicked(c, clickPos)) {
                    continue;
                }

                seen.add(c);

                if (clickPos != null && clickFace != null && eyeToFaceClear(c, clickPos, clickFace)
                    && lookOkFrom(c, clickPos, clickFace)) {
                    clear.add(c);
                }
            }
        }

        List<BlockPos> cands = !clear.isEmpty() ? clear : seen;

        if (cands.isEmpty()) {
            return null;
        }

        cands.sort((a, b) -> Integer.compare(manhattan(a, feet), manhattan(b, feet)));
        return cands.get(0);
    }

    /**
     * {@code spot} 是否算「贴着 {@code target} 站」的合法位置。
     *
     * <p>和 {@code safeStanding} 的区别：这里额外要求它与目标格<b>相邻</b>，
     * 从根上排除「隔了两格还硬伸手」的情况。</p>
     */
    private boolean isAdjacentSpot(BlockPos spot, BlockPos target) {
        int dx = Math.abs(spot.getX() - target.getX());
        int dy = spot.getY() - target.getY();
        int dz = Math.abs(spot.getZ() - target.getZ());

        // ★ 硬要求：脚所在的层必须严格【高于】落点层（dy >= 1）。
        //
        //   依据是用户录像的精确分布（200 刀全部统计）：
        //     dy=1 dx=0 dz=0  122 次   ← 站在落点正上方一格（站着低头放）
        //     dy=1 dx=0 dz=1   38 次
        //     dy=1 dx=1 dz=0   28 次
        //     即 188/200 都是「脚比落点高一层」，其余零星 dy=0 的个例。
        //
        //   反例（实测被服务端拒绝 26 次）：脚与落点同层（dy=0）时，
        //   玩家碰撞箱占「脚格+头格」，纵向正好盖住落点那一层，
        //   方块与身体重叠 → 服务端拒绝。之前把 dy=0 放宽进来是错的。
        if (dy < 1 || dy > 2) {
            return false;
        }

        // 水平最多偏一格
        return dx <= 1 && dz <= 1;
    }

    /**
     * 找一个能看见 {@code clicked} 的 {@code face} 面的落脚点（取距玩家最近的一个）。
     */
    private BlockPos findVisibleStandSpot(BlockPos clicked, Direction face) {
        List<BlockPos> all = findVisibleStandSpots(clicked, face);
        return all.isEmpty() ? null : all.get(0);
    }

    /** 假想把眼睛放在 {@code stand} 时，能否看见 {@code clicked} 的 {@code face} 面。 */
    private boolean eyeToFaceClear(BlockPos stand, BlockPos clicked, Direction face) {
        Vec3 eye = new Vec3(stand.getX() + 0.5, stand.getY() + 1.62, stand.getZ() + 0.5);
        Vec3 target = Vec3.atCenterOf(clicked).add(offX(face) * 0.5, offY(face) * 0.5, offZ(face) * 0.5);

        if (eye.distanceToSqr(target) > this.placeReach.get() * this.placeReach.get()) {
            return false;
        }

        var result = this.client.level.clip(new net.minecraft.world.level.ClipContext(
            eye, target,
            net.minecraft.world.level.ClipContext.Block.COLLIDER,
            net.minecraft.world.level.ClipContext.Fluid.NONE,
            this.client.player));

        return result == null || result.getType() == net.minecraft.world.phys.HitResult.Type.MISS;
    }

    // ==================== 发包前的朝向自检（2.6.27 / D2） ====================

    /** 发包前自检解出来的「这一发真正要发出去的」视角：yaw / pitch / 被点中的那一处。 */
    private record Look(float yaw, float pitch, Vec3 hit) { }

    /**
     * 2.6.27（D2）：原话——「放置的时候没有遵从需要指向放置的面，仅是因为单人档所以没有被拒绝，
     * 若是在服务器内将一个都放置不了。」
     *
     * <p>服务端是拿<b>视线射线</b>打到哪一面来决定「这次交互是放置还是打开」的：
     * 视线打不到 {@code clicked} 的 {@code face} 面，这发右键就一定被拒绝。</p>
     *
     * <p>问题出在「强制 yaw」上：试摆为了决定方块朝向会把 yaw 钉死，
     * 但 {@link #aimLook} 里强制 yaw 直接盖掉「看向面中心」的 yaw，准星就被拽离了那个面。
     * 修法是——<b>只在强制 yaw 所属的 90° 朝向扇区内重挑 yaw</b>（MC 的 {@code Direction.fromYaw}
     * 就是 90° 一档，扇区内朝向完全不变，方块朝向照旧），再按这个 yaw 反解出命中的点和俯仰，
     * 最后拿服务端同款射线确认中间没被别的方块挡住。</p>
     *
     * @param raycast false = 只算几何（给站位筛选用，遮挡另由 {@link #eyeToFaceClear} 把关）
     * @return 能打中那个面时返回要发的视角；打不中返回 {@code null}（调用方一律不发包）
     */
    private Look lookFor(Vec3 eye, BlockPos clicked, Direction face,
                         Float forceYaw, Float forcePitch, boolean raycast) {
        Look out = lookFor0(eye, clicked, face, forceYaw, forcePitch, raycast);

        // 强制俯仰从这个站位打不到那个面（例如试摆算出来的 -90° 正对着面的侧面）
        // → 放弃这个俯仰、按几何解出来的发，至少这发是合法的（原样发出去必然被拒）。
        if (out == null && forcePitch != null) {
            out = lookFor0(eye, clicked, face, forceYaw, null, raycast);
        }

        return out;
    }

    private Look lookFor0(Vec3 eye, BlockPos clicked, Direction face,
                          Float forceYaw, Float forcePitch, boolean raycast) {
        Vec3 aim = Vec3.atCenterOf(clicked).add(offX(face) * 0.5, offY(face) * 0.5, offZ(face) * 0.5);
        double reach = placeReach.get();

        List<Float> yaws = new ArrayList<>(16);

        if (forceYaw == null) {
            yaws.add(aimYaw(aim));
        } else {
            float center = yawSectorCenter(forceYaw);
            float natural = aimYaw(aim);

            // 自然朝向本来就在这个扇区里 → 先用它（正是「看向面中心」的那一发）
            if (yawInSector(natural, center)) {
                yaws.add(natural);
            }

            // 扇区内取样（7.5° 一档共 12 档）：触及距离内一面宽 1 格，
            // 可命中窗口至少十几度，7.5° 的采样不会漏。
            for (int i = 0; i < 12; i++) {
                yaws.add(center - 45f + i * 7.5f);
            }

            yaws.add(center);
        }

        int rays = 0;

        for (float yaw : yaws) {
            Vec3 hit = solveFaceHit(eye, clicked, face, yaw, forcePitch);

            if (hit == null || eye.distanceTo(hit) > reach) {
                continue;
            }

            float pitch = forcePitch != null
                ? forcePitch
                : (float) Math.toDegrees(Math.atan2(-(hit.y - eye.y),
                    Math.hypot(hit.x - eye.x, hit.z - eye.z)));

            if (raycast && rays < 3) {
                rays++;

                if (!clearShot(eye, hit, clicked, face)) {
                    continue;
                }
            }

            return new Look(yaw, pitch, hit);
        }

        return null;
    }

    /** 强制 yaw 属于哪一档 90° 朝向扇区（与 MC 的 {@code Direction.fromYaw} 同一套分档）。 */
    private static float yawSectorCenter(float yaw) {
        return (Mth.floor(yaw * 4.0F / 360.0F + 0.5F) & 3) * 90.0F;
    }

    private static boolean yawInSector(float yaw, float center) {
        float d = Mth.wrapDegrees(yaw - center);
        return d >= -45.0F && d < 45.0F;
    }

    /**
     * 解出「水平朝向 = yaw、俯仰按 forcePitch 钉死（为 null 则自由）」时，视线落在
     * {@code b} 的 {@code face} 面上的哪一点；背对、水平偏离、俯仰对不上都返回 {@code null}。
     */
    private Vec3 solveFaceHit(Vec3 eye, BlockPos b, Direction face, float yaw, Float forcePitch) {
        double dx = -Math.sin(Math.toRadians(yaw));
        double dz = Math.cos(Math.toRadians(yaw));
        double cx = b.getX();
        double cy = b.getY();
        double cz = b.getZ();

        if (face.getAxis().isHorizontal()) {
            // 竖直面：水平射线先到平面，落点的自由坐标必须在面内
            boolean onX = face.getAxis() == Direction.Axis.X;
            double plane = onX ? (face == Direction.EAST ? cx + 1.0 : cx)
                               : (face == Direction.SOUTH ? cz + 1.0 : cz);
            double dirA = onX ? dx : dz;
            double eyeA = onX ? eye.x : eye.z;

            if (Math.abs(dirA) < 1.0E-9) {
                return null;
            }

            double t = (plane - eyeA) / dirA;

            if (t <= 1.0E-6) {
                return null;
            }

            double free = onX ? eye.z + t * dz : eye.x + t * dx;
            double f0 = onX ? cz : cx;

            if (free < f0 - 1.0E-9 || free > f0 + 1.0 + 1.0E-9) {
                return null;
            }

            double yHit;

            if (forcePitch != null) {
                yHit = eye.y - t * Math.tan(Math.toRadians(forcePitch));

                if (yHit < cy - 1.0E-9 || yHit > cy + 1.0 + 1.0E-9) {
                    return null;
                }
            } else {
                yHit = Math.max(cy, Math.min(cy + 1.0, eye.y));
            }

            return onX ? new Vec3(plane, yHit, free) : new Vec3(free, yHit, plane);
        }

        // 水平面：顶面只能从上头点、底面只能从下头点，且水平射线要穿过它的 1x1 投影
        double planeY = face == Direction.UP ? cy + 1.0 : cy;

        if (face == Direction.UP ? eye.y <= planeY : eye.y >= planeY) {
            return null;
        }

        double t;

        if (forcePitch != null) {
            double tan = Math.tan(Math.toRadians(forcePitch));

            if (Math.abs(tan) < 1.0E-9) {
                return null;
            }

            t = (eye.y - planeY) / tan;

            if (t <= 1.0E-6) {
                return null;
            }

            double hx = eye.x + t * dx;
            double hz = eye.z + t * dz;

            if (hx < cx - 1.0E-9 || hx > cx + 1.0 + 1.0E-9
                || hz < cz - 1.0E-9 || hz > cz + 1.0 + 1.0E-9) {
                return null;
            }

            return new Vec3(hx, planeY, hz);
        }

        double t0 = 0.0;
        double t1 = Double.MAX_VALUE;

        for (int axis = 0; axis < 2; axis++) {
            double p = axis == 0 ? eye.x : eye.z;
            double v = axis == 0 ? dx : dz;
            double lo = axis == 0 ? cx : cz;

            if (Math.abs(v) < 1.0E-9) {
                if (p < lo - 1.0E-9 || p > lo + 1.0 + 1.0E-9) {
                    return null;
                }
                continue;
            }

            double ta = (lo - p) / v;
            double tb = (lo + 1.0 - p) / v;

            if (ta > tb) {
                double tmp = ta;
                ta = tb;
                tb = tmp;
            }

            t0 = Math.max(t0, ta);
            t1 = Math.min(t1, tb);
        }

        if (!(t1 > 1.0E-6) || t0 >= t1) {
            return null;
        }

        double best = t0;
        double bestD = Double.MAX_VALUE;

        for (int i = 0; i <= 4; i++) {
            double tt = t0 + (t1 - t0) * i / 4.0;
            double d = Math.hypot(eye.x + tt * dx - (cx + 0.5), eye.z + tt * dz - (cz + 0.5));

            if (d < bestD) {
                bestD = d;
                best = tt;
            }
        }

        t = best;

        if (t <= 1.0E-6) {
            t = (t0 + t1) * 0.5;
        }

        if (t <= 1.0E-6) {
            return null;
        }

        return new Vec3(eye.x + t * dx, planeY, eye.z + t * dz);
    }

    /** 服务端同款射线：这一发视线会不会先撞到别的方块（只有「打中被点的这个面」才算通过）。 */
    private boolean clearShot(Vec3 eye, Vec3 hit, BlockPos clicked, Direction face) {
        double len = eye.distanceTo(hit);

        if (len < 1.0E-6 || len > placeReach.get()) {
            return false;
        }

        Vec3 dir = hit.subtract(eye).normalize().scale(placeReach.get());

        var res = this.client.level.clip(new net.minecraft.world.level.ClipContext(
            eye, eye.add(dir),
            net.minecraft.world.level.ClipContext.Block.COLLIDER,
            net.minecraft.world.level.ClipContext.Fluid.NONE,
            this.client.player));

        if (res == null || res.getType() == net.minecraft.world.phys.HitResult.Type.MISS) {
            return true;
        }

        if (res instanceof BlockHitResult bhr) {
            return clicked.equals(bhr.getBlockPos()) && bhr.getDirection() == face;
        }

        return false;
    }

    /** 站到 {@code stand} 时，按「本次放置要求的朝向」能不能点中那个基准面（只算几何，不发射线）。 */
    private boolean lookOkFrom(BlockPos stand, BlockPos clicked, Direction face) {
        if (clicked == null || face == null) {
            return true;
        }

        Vec3 eye = new Vec3(stand.getX() + 0.5, stand.getY() + 1.62, stand.getZ() + 0.5);
        return lookFor(eye, clicked, face, this.pendingYaw, this.pendingPitch, false) != null;
    }

    /** 当前玩家按「本次放置要求的朝向」能不能点中那个基准面（带服务端同款遮挡射线）。 */
    private Look lookNow(BlockPos clicked, Direction face) {
        if (clicked == null || face == null) {
            return null;
        }

        return lookFor(this.client.player.getEyePosition(), clicked, face,
            this.pendingYaw, this.pendingPitch, true);
    }

    /**
     * 方案 A 的①：与落点<b>水平隔至少 1 格</b>，且身体（碰撞箱）<b>不与落点格相交</b>。
     *
     * <p>原话依据：同层放时若身体正压在落点上，方块会挤到自己身上——用户录像里
     * 那 26 次 dy=0 全被服务端拒绝（见 {@link #isAdjacentSpot} 上的注释）。
     * 「正上/正下方」水平隔 0 格，一律不算隔开。</p>
     */
    private boolean bodyClearOf(BlockPos target) {
        BlockPos feet = this.client.player.blockPosition();

        if (feet.getX() == target.getX() && feet.getZ() == target.getZ()) {
            return false;
        }

        // 用 MC 的碰撞箱逐轴判断：有一点点重叠都不算「隔开」（贴着边界不算重叠）。
        net.minecraft.world.phys.AABB p = this.client.player.getBoundingBox();
        double x0 = target.getX();
        double y0 = target.getY();
        double z0 = target.getZ();

        return p.maxX <= x0 || p.minX >= x0 + 1.0
            || p.maxY <= y0 || p.minY >= y0 + 1.0
            || p.maxZ <= z0 || p.minZ >= z0 + 1.0;
    }

    // ==================== 寻路 ====================

    /**
     * 玩家是否占着「本次即将放置的那一格」。
     *
     * <p>这是唯一的占位限制：只有在准备把方块放到 {@code target} 时，才不允许玩家自己
     * 站在那一格里（否则方块会挤到自己身上、或根本放不下去）。
     * <b>其它任何格都不限制</b>——包括投影里的其它格子，无论建好没建好。</p>
     *
     * @return 本 tick 是否已交给寻路处理（true 表示先别放下，等人让开）
     */
    private boolean ensureNotOnTarget(BlockPos target) {
        if (target == null) {
            return false;
        }

        LocalPlayer p = this.client.player;
        boolean occupied = occupies(p, target);

        if (!occupied) {
            // 已经让开了 → 重置计数，正常放置
            this.occupyEscapeTicks = 0;
            this.occupyEscapeTarget = null;
            return false;
        }

        // 换了目标 → 重新计时
        if (this.occupyEscapeTarget == null || !this.occupyEscapeTarget.equals(target)) {
            this.occupyEscapeTarget = target;
            this.occupyEscapeTicks = 0;
        }

        this.occupyEscapeTicks++;

        // ★ 让不开就不要再声称「没占着」。
        //   原来这里 return false，place() 会当成「玩家没站在目标格里」继续往下走，
        //   结果每 tick 回到同一个死点：黄框一直亮着、包一个都不发（真实故障）。
        //   现在明确返回 true 让本轮作废，并把该格计入失败，交给队列往下走。
        if (this.occupyEscapeTicks > MAX_OCCUPY_ESCAPE_TICKS) {
            warn("目标 " + target.toShortString() + " 让不开（已尝试 "
                + this.occupyEscapeTicks + " tick）→ 跳过这一格，继续建别的");
            markFailed(target);
            this.occupyEscapeTarget = null;
            this.occupyEscapeTicks = 0;
            return true;
        }

        if (this.tickCounter % 20 == 0) {
            warn("自己正站在要放的格子 " + target.toShortString() + " 里 → 先让开再放");
        }

        BlockPos safe = findFreeSpotNear(target);

        if (safe == null) {
            warn("目标 " + target.toShortString() + " 四周都没有能让开的落脚点"
                + "（玩家正站在这一格里）→ 跳过这一格，继续建别的");
            markFailed(target);
            this.occupyEscapeTarget = null;
            this.occupyEscapeTicks = 0;
            return true;
        }

        log("让开待放格 " + target.toShortString() + " → 移到 " + safe.toShortString());
        pathNear(safe, 1);
        return true;
    }

    /** 玩家身体（脚 + 头）是否占据该格。 */
    private boolean occupies(LocalPlayer p, BlockPos pos) {
        BlockPos feet = p.blockPosition();
        return feet.equals(pos) || feet.above().equals(pos);
    }

    /**
     * 在目标周围找一个「不占目标格、能站」的位置。
     *
     * <p>范围扩到水平 3 格、纵向 ±2：漏斗管里侧那圈常常紧邻全是方块，
     * 只看 1~2 格会找不到落脚点，玩家就被困在目标格里出不来（真实故障）。</p>
     */
    private BlockPos findFreeSpotNear(BlockPos target) {
        List<BlockPos> cands = new ArrayList<>();

        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                        continue; // 只看当前这一圈
                    }

                    for (int dy = 0; dy >= -2; dy--) {
                        // 优先同高与更低的位置（不动上层已建内容）
                        if (r == 1 && dy == 0) {
                            for (int up = 1; up <= 1; up++) {
                                cands.add(target.offset(dx, up, dz));
                            }
                        }
                        cands.add(target.offset(dx, dy, dz));
                    }
                }
            }
        }

        BlockPos playerPos = this.client.player.blockPosition();
        cands.sort((a, b) -> Double.compare(a.distSqr(playerPos), b.distSqr(playerPos)));

        for (BlockPos c : cands) {
            if (c.equals(target) || occupies(this.client.player, c)) {
                continue;
            }
            if (safeStanding(c)) {
                return c;
            }
        }
        return null;
    }

    private void navigate() {
        // ★ 放置流程优先：只要本轮有放置动作，兜底导航绝不允许抢 Baritone。
        //
        //   真实故障（用户反复报告）：屏幕上一个「寻路目标」和一个「黄框」交替闪烁，最后都不动。
        //   日志证据：`放弃当前寻路目标 -103,-59,154（已到达）` 调用栈为
        //   `clearAllNav < navTo < navigate < onTick`，紧接着
        //   `寻路 → -102,-60,154（落脚 -103,-59,154）` —— 兜底导航把放置流程正在用的
        //   落脚点当成"别的目标"取消掉，然后又规划回同一个落脚点，每 6 tick 循环一次。
        //
        //   用 placeNavActive 而不是 nextTarget 判断：nextTarget 会被 place() 内部的
        //   markFailed / beginMineWrongBlock / clearPending 等路径置空，守卫会因此失效。
        if (this.placeNavActive) {
            return;
        }

        if (this.nextTarget != null) {
            return;
        }

        BlockPos nearest = null;
        BlockPos pp = this.client.player.blockPosition();
        double best = Double.MAX_VALUE;

        for (BlockPos pos : this.unreachable.keySet()) {
            // ★ 跳过「已经寻路失败过」的目标：否则会反复挑回同一格、
            //   每 tick 重新下发同一条到不了的路线，屏幕上是两个框来回跳、人不动。
            //   跳过之后自然会挑选下一个更远的目标，也就是用户说的「去远一点的地方继续」。
            if (this.navFailed.getOrDefault(pos, 0) > 0) {
                continue;
            }

            double d = pos.distSqr(pp);
            if (d < best) {
                best = d;
                nearest = pos;
            }
        }

        if (nearest == null) {
            return;
        }
        if (this.client.player.getEyePosition().distanceTo(Vec3.atCenterOf(nearest)) <= placeReach.get()) {
            clearNav();
            return;
        }

        navTo(nearest);
    }

    private void navTo(BlockPos target) {
        if (!navEnabled.get() || this.baritone == null) {
            return;
        }

        // ★ 硬边界：只要放置流程有自己的落脚点，兜底导航一律不许取消/接管。
        //   放置导航与兜底导航共用 navTarget，而兜底那套按「谁离玩家近」挑目标，
        //   常挑到与放置落脚点不同的点 → cancel + clearAllNav → 放置路线被清掉。
        //   用户看到的「两个框交替、然后都不动」就是它。
        if (this.placeNavSpot != null) {
            return;
        }

        // ★ 共享导航锁：一次只服务一个目标。
        //   之前这里在目标不同时直接重发路线，而 navigate() 每 tick 都会重挑「最近」目标，
        //   两个等距目标轮流成为最近 → 反复换路线，玩家在两个点之间来回跳，永远到不了下一个。
        //   现在：路线未结束（未到达 / 未超时）前，任何新目标都只记录、不切换。
        if (this.navTarget != null && !this.navTarget.equals(target)) {
            if (++this.navTicks <= NAV_TIMEOUT_TICKS && !arrivedNear(this.navTarget)) {
                return; // 正在去别的点，先走完再说
            }
            log("放弃当前寻路目标 " + this.navTarget.toShortString()
                + (arrivedNear(this.navTarget) ? "（已到达）" : "（超时）"));
            BaritoneBridge.cancel(this.baritone);
            clearAllNav();
        }

        if (this.navTarget != null && this.navTarget.equals(target)) {
            if (++this.navTicks > NAV_TIMEOUT_TICKS) {
                // ★ 同一个目标反复寻路失败 → 记账，之后不再挑它。
                //
                //   原来这里只是 clearAllNav() 就返回，下一 tick 又挑回同一个目标、
                //   再下发同一条路线、再超时 —— 屏幕上就是两个框来回跳、永远不动。
                //   用户的要求是「卡住就寻路到远一点的地方继续」，所以：
                //   把这个目标记进 navFailed，navigate() 就不会再选它，
                //   自然去挑下一个（更远的）目标。
                int fails = this.navFailed.merge(target, 1, Integer::sum);
                warn("目标 " + target.toShortString() + " 寻路超时第 " + fails
                    + " 次 → 记为到不了，换下一个（更远的）目标继续");
                clearAllNav();
                BaritoneBridge.cancel(this.baritone);
                this.scanValid = false;
                return;
            }
            return; // 已在去该点的路上，绝不重发
        }

        this.navTarget = target;
        this.navTicks = 0;

        BlockPos goal = findStandSpot(target);

        if (goal == null) {
            // 找不到「落脚也合规」的位置时，退化为「靠近目标即可」：
            // 途中允许穿过投影，最终落脚点交给 Baritone（它不会主动把自己卡在方块里）
            log("目标 " + target.toShortString() + " 附近没有合规落脚点 → 改为靠近即可（允许途中穿过投影）");
            pathNear(target, Math.max(1, (int) Math.floor(placeReach.get() - 1.5)));
            return;
        }

        log("寻路 → " + target.toShortString() + "（落脚 " + goal.toShortString() + "，允许途中穿过投影）");
        pathNear(goal, 1);
    }

    /** 是否已经走到 {@code target} 的交互距离内。 */
    private boolean arrivedNear(BlockPos target) {
        return this.client.player != null
            && this.client.player.getEyePosition().distanceTo(Vec3.atCenterOf(target)) <= placeReach.get();
    }

    /**
     * 让 Baritone 走到 {@code goal} 附近 {@code range} 格内。
     * <p>用 GoalNear（而不是 GoalBlock）：途中允许穿过投影，最终只要求落在附近，
     * 由 Baritone 自己挑一个站得住的格子，不会因为我们猜的那格进不去而卡死。</p>
     */
    private void pathNear(BlockPos goal, int range) {
        if (this.baritone == null) {
            return;
        }
        try {
            BaritoneBridge.pathNear(this.baritone, goal, Math.max(1, range));
        } catch (Throwable t) {
            if (debug.get()) {
                warn("寻路失败: " + t);
            }
        }
    }

    /**
     * 在 target 附近找一个合法落脚点：站在那儿既能够到目标，又不会站在投影覆盖的方块上。
     * 先看玩家这一侧的相邻格，再扩到半径 2 的球面。
     */
    private BlockPos findStandSpot(BlockPos target) {
        BlockPos pp = this.client.player.blockPosition();
        Direction toward = DV.of(McApi.class).fromVector(
            new net.minecraft.core.Vec3i(pp.getX() - target.getX(), 0, pp.getZ() - target.getZ()),
            Direction.NORTH);

        BlockPos preferred = target.relative(toward);
        if (safeStanding(preferred)) {
            return preferred;
        }

        BlockPos above = target.above();
        if (safeStanding(above)) {
            return above;
        }

        // 以目标为中心，半径 1 → 2 的顺序找最近的合法落脚点
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;

        for (int r = 1; r <= 2; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                        continue; // 只看当前这一圈
                    }
                    for (int dy = -1; dy <= 1; dy++) {
                        BlockPos c = target.offset(dx, dy, dz);

                        if (!safeStanding(c)) {
                            continue;
                        }

                        double d = c.distSqr(pp);
                        if (d < bestDist) {
                            bestDist = d;
                            best = c;
                        }
                    }
                }
            }

            if (best != null) {
                return best;
            }
        }

        return null;
    }

    /**
     * 该位置能否作为「落脚点」：脚/身两格都是空气，下方有实体方块可站。
     *
     * <p>这里不再限制「不能站在投影格上」——占位限制只针对「马上要放的那一格」，
     * 由 {@link #ensureNotOnTarget} 处理。玩家站在投影范围内的其它格子上是被允许的。</p>
     */
    private boolean safeStanding(BlockPos pos) {
        if (!this.client.level.getBlockState(pos).canBeReplaced()) {
            return false;
        }
        if (!this.client.level.getBlockState(pos.above()).canBeReplaced()) {
            return false;
        }

        // ★ 这里**不能**排除「待建的投影格」。
        //   漏斗管里侧能站的地方，恰恰就是那些「已经放好的漏斗」上方或旁边；
        //   一旦把待建格排除掉，落脚点候选就全被否掉，玩家被困在目标格里出不来
        //   （真实故障：黄框一直亮着、包一个都不发，人工走过去也只放得下两个）。
        //   「不能站在马上要放的那一格」由 ensureNotOnTarget 精确处理，不在这里一刀切。
        BlockState below = this.client.level.getBlockState(pos.below());
        return !below.isAir() && !below.canBeReplaced() && edgeFull(pos.below());
    }

    /**
     * 脚下方块的<b>边沿是否完整</b>——用户原话：
     * 「要潜行沿着边沿放置的前提是，这个方块的边沿是完整的，比如漏斗，漏斗是空心的，
     *  但是边沿是完整的，所以可以放置」；
     * 「箱子的实际高度低于普通的方块，这意味着站在箱子上的任意一个边沿潜行尝试
     *  以箱子的面为基准都是无法放置的」。
     *
     * <p>落到几何上是两条（都取碰撞箱的包围盒）：</p>
     * <ul>
     *   <li><b>四边到边</b>：箱子四周内缩 1/16 → 不完整；漏斗/堆肥桶/普通方块都到边 → 完整；</li>
     *   <li><b>顶面满高</b>：这一条同时就是「站上去以后脚的 BlockPos 必须正好是 pos.up()」。
     *       行为记录实测：站漏斗上 feet=-59.00（顶面 = -60+1）、站玻璃上 feet=-59.00、
     *       站箱子上 feet=-<b>59.125</b>（顶面 = -60+14/16）。箱子会让 {@code isAdjacentSpot}
     *       的 dy 永远算成 0（「已就位」判 false 死循环），而且候选格 {@code target.up()}
     *       会变成 Baritone 永远到不了的格子（站在那儿脚的 BlockPos 是下面一格）——
     *       真实故障：161726 日志 t126→t141 原地 16 tick 后「放弃本轮（连续失败 8 次）」。</li>
     * </ul>
     */
    private boolean edgeFull(BlockPos pos) {
        if (this.client.level == null) {
            return false;
        }

        BlockState st = this.client.level.getBlockState(pos);
        if (st.isAir()) {
            return false;
        }

        VoxelShape sh = st.getCollisionShape(this.client.level, pos);
        if (sh.isEmpty()) {
            return false;
        }

        double minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE;
        double minZ = Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;

        // 注意：不能 import net.minecraft.util.math.Box——本文件已 import
        // fi.dy.masa.litematica.selection.Box，同名会冲突，这里用全限定名。
        for (net.minecraft.world.phys.AABB b : sh.toAabbs()) {
            if (b.minY < minY) minY = b.minY;
            if (b.maxY > maxY) maxY = b.maxY;
            if (b.minX < minX) minX = b.minX;
            if (b.maxX > maxX) maxX = b.maxX;
            if (b.minZ < minZ) minZ = b.minZ;
            if (b.maxZ > maxZ) maxZ = b.maxZ;
        }

        final double eps = 1.0E-6;
        return minX <= eps && maxX >= 1.0 - eps
            && minZ <= eps && maxZ >= 1.0 - eps
            && maxY >= 1.0 - eps;
    }

    /**
     * 这个方块是否「边沿完整但中间空」——用户原话：
     * 「行走过这类方块，必须潜行沿着边沿行走，因为中间是空的，同样的还有堆肥桶」。
     *
     * <p>与 {@link #edgeFull} 的区别：这里只管<b>走</b>，不要求顶面满高，
     * 所以漏斗（轮廓空心）、堆肥桶、箱子族都算；普通整块方块不算（走它不需要贴边潜行）。</p>
     */
    private boolean isHollowRim(BlockState st) {
        if (st == null || st.isAir()) {
            return false;
        }
        return st.getBlock() instanceof HopperBlock
            || st.getBlock() instanceof ChestBlock   // 含被锁箱（TrappedChestBlock 继承 ChestBlock）
            || st.getBlock() instanceof net.minecraft.world.level.block.ComposterBlock
            || st.getBlock() instanceof net.minecraft.world.level.block.BarrelBlock;
    }

    /**
     * 该格是否是「投影要求有方块、但世界里现在还没有」的待建格。
     *
     * <p>与 {@code matches} 不同：这里只看投影是否需要方块，不看世界现状，
     * 用于「别站到还没建好的投影格上」这一类站位判断。</p>
     */
    private boolean isPendingBuildAt(BlockPos pos) {
        WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
        if (sw == null) {
            return false;
        }
        BlockState want = sw.getBlockState(pos);
        return isBuildTarget(want) && !matches(pos, want);
    }

    private void clearNav() {
        this.navTarget = null;
        this.navTicks = 0;
        this.faceNavTarget = null;
        this.faceNavTicks = 0;
        this.escapingProjection = false;
        this.stanceMemoTarget = null;
        this.stanceMemoClick = null;
        this.stanceMemoSpot = null;
        this.stanceSkipWhy = null;
        this.stanceWhyLogged = null;
    }

    // ==================== 物品 / 工具 ====================

    /** fuyi 的统一收口：先把物品换到主手（快捷栏直接选中；主背包走 SWAP）。 */
    private boolean ensureHand(Item item) {
        if (item == null || item == Items.AIR) {
            return false;
        }
        return SlotUtil.ensureHolding(this.client, this.client.player, item);
    }

    /** 物品在背包（含快捷栏/主背包/副手）的槽位；没有返回 -1。 */
    private int findItemSlot(Item item) {
        if (item == null || item == Items.AIR) {
            return -1;
        }
        var inv = this.client.player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.getItem() == item) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 材料检测 + 换到物品栏：确保目标物品在主手。
     * 在快捷栏 → 直接选中；在主背包 → 先打日志明示「材料在背包、将换到物品栏」，
     * 再经 {@link SlotUtil#ensureHolding} 发 SWAP 把它换到选中的快捷栏槽（物品栏）。
     */
    private boolean ensureMaterialInHand(Item item) {
        if (item == null || item == Items.AIR) {
            return false;
        }
        int slot = findItemSlot(item);
        if (slot < 0) {
            return false;
        }
        if (slot > 8) {
            // 关键：材料在主背包而非物品栏 → 必须换到物品栏才能手持放置。
            // SlotUtil.ensureHolding 会发 SWAP（按钮=选中快捷栏下标）把它换到选中槽。
            int sel = DV.of(McApi.class).getSelectedSlot(this.client.player.getInventory());
            log("材料检测：" + new ItemStack(item).getHoverName().getString() + " 在背包第 " + slot
                + " 槽 → 换到物品栏（选中槽 " + sel + "）");
        }
        return SlotUtil.ensureHolding(this.client, this.client.player, item);
    }

    /** 物品是否在背包里（任意槽，含主背包与副手）。 */
    private boolean hasItem(Item item) {
        if (item == null || item == Items.AIR) {
            return false;
        }
        var inv = this.client.player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.getItem() == item) {
                return true;
            }
        }
        return false;
    }

    private Item blockItem(BlockState state) {
        return state == null ? Items.AIR : state.getBlock().asItem();
    }

    /** 脚手架方块（默认玻璃）是否「属于这一类」：默认玻璃时同时接受染色玻璃，便于背包里有染色玻璃也能当临时支撑/被识别拆除。 */
    private boolean glassLike(Block b) {
        Block sc = scaffoldBlock.get();
        if (b == sc) return true;
        if (sc == Blocks.GLASS && b instanceof StainedGlassBlock) return true;
        return false;
    }

    /** 背包里是否有可作为脚手架的玻璃（默认玻璃时含任意染色玻璃）。 */
    private boolean hasGlassScaffold() {
        if (hasItem(scaffoldBlock.get().asItem())) return true;
        if (scaffoldBlock.get() == Blocks.GLASS) {
            var inv = this.client.player.getInventory();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack s = inv.getItem(i);
                if (!s.isEmpty() && s.getItem() instanceof BlockItem bi && bi.getBlock() instanceof StainedGlassBlock) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 取实际可用于脚手架的玻璃物品：优先默认玻璃，否则背包里的染色玻璃。 */
    private Item scaffoldItem() {
        Item base = scaffoldBlock.get().asItem();
        if (hasItem(base)) return base;
        if (scaffoldBlock.get() == Blocks.GLASS) {
            var inv = this.client.player.getInventory();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack s = inv.getItem(i);
                if (!s.isEmpty() && s.getItem() instanceof BlockItem bi && bi.getBlock() instanceof StainedGlassBlock) {
                    return s.getItem();
                }
            }
        }
        return base;
    }

    /**
     * 该格是不是「我们临时垫的辅助玻璃」。
     *
     * <p>关键：不能只看方块是不是玻璃！投影本身要玻璃的位置（例如装白色染色玻璃的格子）
     * 也是玻璃，把它当脚手架拆掉就会变成「拆了放、放了拆」的死循环（真实故障）。
     * 所以这里必须再确认<b>投影不需要这一格</b>，才算我们垫的辅助方块。</p>
     */
    private boolean isScaffold(BlockPos pos) {
        if (!glassLike(this.client.level.getBlockState(pos).getBlock())) {
            return false;
        }

        // 投影在这一格要求有方块 → 它是建筑本体，绝不是脚手架
        return !isScheduledAt(pos);
    }

    private void warnNoScaffold() {
        if (!this.warnedNoScaffold) {
            this.warnedNoScaffold = true;
            warn("背包里没有脚手架方块（" + scaffoldBlock.get().getName().getString()
                + "），悬空方块与漏斗将无法建造。");
        }
    }

    /** 朝目标点发旋转包（Grim 校验的是服务端收到的视线）。 */
    /**
     * 看向 facePoint 并<b>只发一发视角包</b>；forceYaw / forcePitch 非 null 时覆盖自然算出的朝向。
     *
     * <p>覆盖的目的：方块朝向由服务端按玩家视角决定，只有真的把视角发过去，
     * 服务端才会落出我们要的朝向（试摆 A 就是先算好该发什么）。</p>
     */
    private void aimLook(Vec3 facePoint, Float forceYaw, Float forcePitch) {
        LocalPlayer p = this.client.player;
        float yaw = aimYaw(facePoint);
        float pitch = aimPitch(facePoint);

        if (forceYaw != null) {
            yaw = forceYaw;
        }
        if (forcePitch != null) {
            pitch = forcePitch;
        }

        p.setYRot(yaw);
        p.setXRot(pitch);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), yaw, pitch, p.onGround());
    }

    /** 玩家「看向 facePoint」时的 yaw（与试摆用的是同一套算法，保证试出来 = 发出去）。 */
    private float aimYaw(Vec3 facePoint) {
        Vec3 eye = this.client.player.getEyePosition();
        double dx = facePoint.x - eye.x;
        double dz = facePoint.z - eye.z;
        return Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
    }

    /** 玩家「看向 facePoint」时的 pitch。 */
    private float aimPitch(Vec3 facePoint) {
        Vec3 eye = this.client.player.getEyePosition();
        double dx = facePoint.x - eye.x;
        double dy = facePoint.y - eye.y;
        double dz = facePoint.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        return Mth.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
    }

    private static double offX(Direction d) {
        return d.getStepX();
    }

    private static double offY(Direction d) {
        return d.getStepY();
    }

    private static double offZ(Direction d) {
        return d.getStepZ();
    }

    // ==================== 日志 ====================

    private void logInventoryCheck() {
        log("材料检查：脚手架可用=" + hasGlassScaffold()
            + " 玻璃=" + countOf(Items.GLASS) + " 染色玻璃=" + countStainedGlass()
            + " 漏斗=" + countOf(Items.HOPPER));
        if (!hasGlassScaffold()) {
            warn("背包里没有 " + scaffoldBlock.get().getName().getString()
                + (scaffoldBlock.get() == Blocks.GLASS ? "（普通玻璃或任意染色玻璃均可）" : "")
                + "，悬空方块与漏斗都无法建造。");
        }
        if (!hasItem(Items.HOPPER)) {
            log("背包里没有漏斗；若投影含漏斗，那些位置会被记录为「缺材料」。");
        }
        reportMaterials();
    }

    /** 材料检测：扫描整个投影建造体积，列出每种所需物品在背包里的位置（物品栏/背包/缺失）。 */
    private void reportMaterials() {
        WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
        if (sw == null || this.regions == null || this.regions.isEmpty()) {
            return;
        }
        Map<Item, Integer> need = new LinkedHashMap<>();
        Set<BlockPos> seen = new HashSet<>();
        for (Bounds b : this.regions) {
            for (int y = b.minY; y <= b.maxY; y++) {
                for (int x = b.minX; x <= b.maxX; x++) {
                    for (int z = b.minZ; z <= b.maxZ; z++) {
                        BlockPos pos = new BlockPos(x, y, z);
                        if (!seen.add(pos)) {
                            continue;
                        }
                        BlockState want = sw.getBlockState(pos);
                        if (!isBuildTarget(want) || matches(pos, want)) {
                            continue;
                        }
                        Item it = blockItem(want);
                        if (it == null || it == Items.AIR) {
                            continue;
                        }
                        need.merge(it, 1, Integer::sum);
                    }
                }
            }
        }
        if (need.isEmpty()) {
            log("【材料检测】投影里没有待建方块（已全部一致或为空）。");
            return;
        }
        log("【材料检测】所需物品及背包位置：");
        for (Map.Entry<Item, Integer> e : need.entrySet()) {
            Item it = e.getKey();
            int slot = findItemSlot(it);
            String loc = slot < 0 ? "背包里没有（缺失）"
                : (slot <= 8 ? "物品栏槽" + slot
                    : "背包第" + slot + "槽（将换到物品栏）");
            log("  - " + new ItemStack(it).getHoverName().getString() + " ×" + e.getValue() + " → " + loc);
        }
    }

    private int countStainedGlass() {
        int n = 0;
        var inv = this.client.player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.getItem() instanceof BlockItem bi && bi.getBlock() instanceof StainedGlassBlock) {
                n += s.getCount();
            }
        }
        return n;
    }

    private int countOf(Item item) {
        int n = 0;
        var inv = this.client.player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.getItem() == item) {
                n += s.getCount();
            }
        }
        return n;
    }

    private void openLog() {
        try {
            Path dir = FabricLoader.getInstance().getGameDir().resolve("fuyi");
            Files.createDirectories(dir);
            String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            this.logPath = dir.resolve("autobuild_" + ts + ".log");
            Files.writeString(this.logPath, "", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            log("===== 自动建造日志开始 " + LocalDateTime.now() + " =====");
        } catch (Throwable t) {
            this.logPath = null;
            System.out.println("[fuyi-autobuild] 无法创建日志文件: " + t);
        }
    }

    private void log(String msg) {
        append("INFO ", msg, true);
    }

    private void logTrace(String msg) {
        if (!debug.get()) {
            return;
        }
        append("DEBUG", msg, false);
    }

    private void warn(String msg) {
        append("WARN ", msg, true);
    }

    private void reason(String msg) {
        append("FATAL", msg, true);
    }

    private void append(String level, String msg, boolean visible) {
        // 每行都带上玩家位置与脚下方块。
        // 排查「站不到旁边/够不着」这类问题时，最关键的就是「玩家当时站在哪」，
        // 之前日志只有目标坐标，反复卡住时根本判断不了是位置问题还是逻辑问题。
        String where = "";

        if (this.client.player != null) {
            LocalPlayer p = this.client.player;
            BlockPos feet = p.blockPosition();
            where = String.format(" @(%.2f,%.2f,%.2f) 脚=(%d,%d,%d)",
                p.getX(), p.getY(), p.getZ(), feet.getX(), feet.getY(), feet.getZ());
        }

        String line = "[" + LocalDateTime.now().format(TS) + "][t" + this.tickCounter
            + "][Y" + (this.currentY == Integer.MIN_VALUE ? "-" : this.currentY) + "][" + level + "] "
            + msg + where;

        this.logBuffer.add(line);

        if (visible || debug.get()) {
            System.out.println("[fuyi-autobuild] " + line);
        }
        if ("WARN ".equals(level) || "FATAL".equals(level)) {
            info(level.trim() + ": " + msg);
        }

        if (this.logPath != null
            && (this.logBuffer.size() >= 16 || System.currentTimeMillis() - this.lastLogFlush > 2000)) {
            flushLog(false);
        }
    }

    private void flushLog(boolean force) {
        if (this.logPath == null || this.logBuffer.isEmpty()) {
            return;
        }
        if (!force && this.logBuffer.size() < 16
            && System.currentTimeMillis() - this.lastLogFlush <= 2000) {
            return;
        }
        try (BufferedWriter w = Files.newBufferedWriter(this.logPath, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            for (String l : this.logBuffer) {
                w.write(l);
                w.newLine();
            }
            this.logBuffer.clear();
            this.lastLogFlush = System.currentTimeMillis();
        } catch (Throwable t) {
            // 日志失败绝不影响建造
            this.logBuffer.clear();
        }
    }

    /** 「沿漏斗链找到的可建格」：位置 + 该格的期望状态。 */
    private static final class ChainPick {
        final BlockPos pos;
        final BlockState want;

        ChainPick(BlockPos pos, BlockState want) {
            this.pos = pos;
            this.want = want;
        }
    }

    /**
     * 重建漏斗链任务队列：挑离玩家最近的一条链，把它从头到尾排进队列。
     *
     * <p>检索分两段：① 先沿朝向走到链头（朝向处不是漏斗的那一格）；② 再从链头顺着链
     * 「谁朝向我」一路走回链尾，拿到**整条链**，按「链头 → 链尾」排队。
     * 只排「世界里还没有」的格子——建好的跳过。一条链排完再轮到下一条。</p>
     */
    private void refillChainTasks(Bounds b) {
        // 用户的规则（照抄实现）：
        //   发现漏斗朝向另一个漏斗，就溯源而上，直到找到「第一个漏斗朝向的、不是漏斗的那一格」；
        //   那里没有方块就放一个（链头的基准）；然后从这个链头开始，逐渐往下游放漏斗。
        //
        //   注意方向（用户裁定原话：「你沿着漏斗链检索的方向是反的。」）：
        //     漏斗的「朝向」= 它指向谁 = 它的基准在那边；基准必须先有，
        //     所以放的顺序是「从链头倒着往回放」。检索也要**从链头出发**顺链走全整条链，
        //     以前从最近的一格出发只走到链头就停，start 背后的链尾一次都进不了队列。
        List<BlockPos> unbuilt = new ArrayList<>();

        for (int x = b.minX; x <= b.maxX; x++) {
            for (int z = b.minZ; z <= b.maxZ; z++) {
                BlockPos pos = new BlockPos(x, this.currentY, z);
                BlockState want = schemStateOrNull(pos);

                if (!isHopper(want) || matches(pos, want) || !hasItem(blockItem(want))) {
                    continue;
                }

                unbuilt.add(pos);
            }
        }

        if (unbuilt.isEmpty()) {
            return;
        }

        BlockPos pp = this.client.player.blockPosition();
        unbuilt.sort((p, q) -> Double.compare(p.distSqr(pp), q.distSqr(pp)));

        // ★ 跳过「已经被认定建不掉」的起点。
        //   否则每次重排都会从最近的那一格重新开始，而它一直建不掉（基准不存在、
        //   或走不过去），队列里永远只有它 1 步 → 永久卡死在同一格，
        //   同一层其它 180 个待建格永远轮不到（真实故障：
        //   「任务队列：链头 -41,-58,164 起共 1 步待建」反复刷屏）。
        BlockPos start = null;

        for (BlockPos p : unbuilt) {
            if (!this.chainStartsFailed.contains(p)) {
                start = p;
                break;
            }
        }

        if (start == null) {
            return; // 这一层所有漏斗起点都建不掉，交给别的方块类型
        }

        // ★ 检索分两段（用户裁定：「你沿着漏斗链检索的方向是反的」→ 必须从链头出发走全链）：
        //
        //   ① 正向：从离玩家最近的那个「还没失败过」的未建漏斗出发，沿朝向走到链头。
        //      链头 = 朝向处不是漏斗的那一格（嘴插在熔炉/箱子上）。这一步只负责「定位链头」。
        //   ② 反向：从链头出发，一路找「谁的朝向指向我」的前驱，走到没有本层前驱为止＝链尾。
        //      这样拿到的是**整条链**，而不是从 start 截断的半截——
        //      以前 start 背后的链尾一次都不进队列（真实故障：队列「起共 1 步待建」反复刷屏、
        //      同层另外半截链永远轮不到）。
        Set<BlockPos> seen = new HashSet<>();
        BlockPos c = start;
        BlockPos head = start;

        for (int guard = 0; guard < MAX_HOPPER_CHAIN_WALK; guard++) {
            if (!seen.add(c)) {
                break; // 成环
            }

            head = c;
            Direction facing = hopperFacing(schemStateOrNull(c));

            if (facing == null) {
                break;
            }

            BlockPos next = c.relative(facing);

            // 层纪律（B5）：链只属于当前层。沿朝向走出了本层就到此为止——
            // 那一层轮到时会按自己的方块重排自己的链，本层不去碰它。
            if (next.getY() != this.currentY) {
                break;
            }

            if (!isHopper(schemStateOrNull(next))) {
                break; // 朝向处不是漏斗 → c 就是链头
            }

            c = next;
        }

        // ② 从链头顺着链往回把整条链走全
        List<BlockPos> up = new ArrayList<>();
        Set<BlockPos> walked = new HashSet<>();
        BlockPos cur = head;

        for (int guard = 0; guard < MAX_HOPPER_CHAIN_WALK; guard++) {
            if (!walked.add(cur)) {
                break; // 成环
            }

            up.add(cur);

            if (cur.getY() != this.currentY) {
                break;
            }

            BlockPos prev = findHopperPredecessor(cur);

            if (prev == null || prev.getY() != this.currentY) {
                break; // 没有本层前驱 → 走到链尾了
            }

            cur = prev;
        }

        if (up.isEmpty()) {
            return;
        }

        // up 现在已经是「链头 → 链尾」的顺序，直接按它排队：
        // 每一格的基准（它朝向处那一格）都排在它前面，绝不会出现「先放没有基准面的那一格」

        List<ChainPick> tasks = new ArrayList<>();

        for (BlockPos p : up) {
            BlockState want = schemStateOrNull(p);

            if (want != null && isHopper(want) && !matches(p, want)) {
                tasks.add(new ChainPick(p, want));
            }
        }

        if (tasks.isEmpty()) {
            return;
        }

        this.chainTasks.clear();
        this.chainDeferStreak = 0;

        // ★ 链头的基准那一格：如果投影要求有方块、而现在还没有，就先把它放了。
        //   这正是「直到找到第一个漏斗朝向的方块，没有方块就放置」那一步。
        //   （head 即第②段的起点，也就是 up.get(0)）
        Direction headFacing = hopperFacing(schemStateOrNull(head));
        BlockPos base = headFacing == null ? null : head.relative(headFacing);

        if (base != null) {
            BlockState baseWorld = this.client.level.getBlockState(base);
            BlockState baseWant = schemStateOrNull(base);

            // 层纪律（B5）：链头的基准在别的层、而且世界里还是空的 → 这条链本层根本开不了工。
            //   硬排出来的后果是链头每轮都「让位」却又不出队，整层原地空转
            //   （问题二的成因之一），所以宁可不排这条链，先做本层别的方块。
            if (base.getY() != this.currentY
                && (baseWorld.isAir() || baseWorld.canBeReplaced())) {
                log("[逐层] 链头 " + head.toShortString() + " 的基准 " + base.toShortString()
                    + " 属于 Y=" + base.getY() + "（当前层 Y=" + this.currentY
                    + "）且世界里是空的 → 这条链本层开不了工，先不排，先做本层别的方块");
                return;
            }

            if ((baseWorld.isAir() || baseWorld.canBeReplaced())
                && baseWant != null && isBuildTarget(baseWant)) {
                this.chainTasks.addLast(new ChainPick(base, baseWant));
                log("链头 " + head.toShortString() + " 朝向处的 " + base.toShortString()
                    + " 还没有方块 → 先放 " + baseWant.getBlock().getName().getString()
                    + "，再从这里开始逐个放漏斗");
            } else if (baseWorld.isAir() || baseWorld.canBeReplaced()) {
                log("链头 " + head.toShortString() + " 朝向处的 " + base.toShortString()
                    + " 是空的且投影也没要求 → 到时会用玻璃临时垫一块作基准");
            }
        }

        for (ChainPick t : tasks) {
            this.chainTasks.addLast(t);
        }

        this.lastChainStart = start;

        log("任务队列：链头 " + head.toShortString() + " 起共 " + tasks.size()
            + " 步待建（先沿朝向定位链头，再从链头顺链走全；链头先放）");
    }

    /**
     * 链上的「前驱」：相邻的某个漏斗，它的朝向正好指向 {@code pos}（也就是 {@code pos} 是它的基准）。
     *
     * <p>用途：从链头顺着链往回把整条链走全（见 {@link #refillChainTasks} 第②段）。
     * 判据与 {@link #isFacedByAnyHopper} 完全一致，只是这里返回那一格本身。</p>
     *
     * <p>链必须是线性的。一个格子有两个前驱＝两条链在这里汇合，按 {@link Direction}
     * 的固定顺序只跟第一个，保证每次重排得到的队列一模一样；debug 下会点名。</p>
     */
    private BlockPos findHopperPredecessor(BlockPos pos) {
        BlockPos found = null;
        int fork = 0;

        for (Direction d : Direction.values()) {
            BlockPos from = pos.relative(d);
            BlockState s = schemStateOrNull(from);

            if (!isHopper(s) || hopperFacing(s) != d.getOpposite()) {
                continue;
            }

            if (found == null) {
                found = from;
            }

            fork++;
        }

        if (fork > 1 && debug.get()) {
            logTrace("漏斗链 " + pos.toShortString() + " 有 " + fork + " 个前驱（两条链汇合）→ 按固定顺序只跟 "
                + found.toShortString());
        }

        return found;
    }

    /**
     * 是否有别的漏斗「流向」{@code pos}——即存在一个相邻漏斗，它的朝向正好指向 {@code pos}。
     *
     * <p>用途：区分两条<b>背对背</b>的漏斗链。两个漏斗挨着、但谁也不朝向谁时，
     * 它们是两条独立的链，各自有自己的链头，不能并成一条。</p>
     */
    private boolean isFacedByAnyHopper(BlockPos pos, Bounds b) {
        for (Direction d : Direction.values()) {
            BlockPos from = pos.relative(d);

            if (from.getX() < b.minX || from.getX() > b.maxX
                || from.getZ() < b.minZ || from.getZ() > b.maxZ
                || from.getY() < b.minY || from.getY() > b.maxY) {
                continue;
            }

            BlockState s = schemStateOrNull(from);

            if (!isHopper(s)) {
                continue;
            }

            // from 朝向 pos（也就是 d 的反方向） → pos 被指向了
            if (hopperFacing(s) == d.getOpposite()) {
                return true;
            }
        }

        return false;
    }

    /** 归一化后的子区域边界（闭区间）。 */
    private static final class Bounds {        final int minX;
        final int minY;
        final int minZ;
        final int maxX;
        final int maxY;
        final int maxZ;

        private Bounds(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
        }

        static Bounds of(Box box) {
            if (box == null) {
                return null;
            }
            BlockPos p1 = box.getPos1();
            BlockPos p2 = box.getPos2();
            if (p1 == null || p2 == null) {
                return null;
            }
            return new Bounds(
                Math.min(p1.getX(), p2.getX()),
                Math.min(p1.getY(), p2.getY()),
                Math.min(p1.getZ(), p2.getZ()),
                Math.max(p1.getX(), p2.getX()),
                Math.max(p1.getY(), p2.getY()),
                Math.max(p1.getZ(), p2.getZ()));
        }
    }
}
