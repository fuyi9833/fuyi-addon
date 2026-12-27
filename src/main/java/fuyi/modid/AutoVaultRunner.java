package fuyi.modid;

import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import fuyi.modid.BaritoneBridge;
import fuyi.modid.combat.KillHelper;
import fuyi.modid.combat.Rotation;
import fuyi.modid.combat.RotationManager;
import fuyi.modid.interaction.InteractionUtil;
import fuyi.modid.interaction.BlockBreaker;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.combat.KillAura;
import meteordevelopment.meteorclient.systems.modules.combat.AutoTotem;
import meteordevelopment.meteorclient.utils.player.SlotUtils;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import fuyi.modid.inventory.ChestOpener;
import fuyi.modid.safety.SpawnerAvoider;
import fuyi.modid.supply.ContainerAccess;
import fuyi.modid.supply.SlotUtil;
import fuyi.modid.supply.SupplyPack;
import fuyi.modid.treasure.TreasureScanner;
import fuyi.modid.treasure.TreasureTarget;
import net.minecraft.block.Blocks;
import net.minecraft.block.LeavesBlock;
import net.minecraft.block.SlabBlock;
import net.minecraft.block.Block;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.block.BlockState;
import net.minecraft.fluid.Fluids;
import net.minecraft.entity.Entity;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.mob.CreeperEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.SpawnGroup;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.Identifier;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.ShulkerBoxScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.Direction;
import net.minecraft.util.Hand;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.world.World;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Direction;
import net.minecraft.world.Heightmap;
import net.minecraft.world.World;

import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.SlotUtils;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.SpawnGroup;
import java.util.function.Predicate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Drives the whole Trial-Chamber expedition on the client.
 *
 * Flow per chamber:
 *   dig up to surface (Baritone) -> take off with elytra+fireworks to y>=500 ->
 *   glide to above the next chamber -> land -> dig down into the chamber ->
 *   run the vault loop (open ominous vaults with the key, mine red candles) ->
 *   SUPPLY_PACK (repair elytra/pickaxe/shovel with exp bottles, top fireworks to a
 *   stack, stash ominous-vault loot into an EMPTY shulker, discard junk) ->
 *   dig back to surface -> repeat for the next chamber.
 *
 * 每次 start 时从「当前位置」就近取最近的 {@link #NEAREST_COUNT} (10) 个密室（自动排除已访问），
 * 逐个清理；每个完成的密室写入持久化记忆，永不重走。记忆只负责去重（已访问密室 / 已开宝库 / 已挖蜡烛），
 * 绝不跨重启飞回远处的旧密室。每次消耗灾厄试炼钥匙时会原地驻足 15 秒。
 */
public class AutoVaultRunner {

    public static final int DEFAULT_RADIUS = 32;          // 探测半径默认值（模块用 setting 覆盖）
    public static int NEAREST_COUNT = 10;
    public static int TARGET_ALTITUDE = 500;               // 滑翔巡航/初次抬升目标高度（GUI 可调）
    public static int SCAN_INTERVAL = 40;                 // ticks between rescans
    public static double ARRIVE_DIST = 3.0;
    public static int PATH_TIMEOUT = 600;                 // ticks before giving up on a candle
    public static int OPEN_WAIT = 8;
    public static int VAULT_OPEN_RETRY_MAX = 8;     // 开启宝库（右键消耗钥匙）失败后的最大重试次数
    public static int CANDLE_CLEAR_R = 4;           // 宝库处理完成时，周边拆除红蜡烛的半径（格）
    public static int STRAY_CANDLE_R = 3;            // 需求6：VAULT_RUN 行进途中「看到蜡烛就挖」的扫描半径（格），每 tick 限一根限速
    public static int MINE_TIMEOUT = 120;
    public static int DIG_TIMEOUT = 900;                  // ticks to dig up / down
    public static int VAULT_PHASE_TIMEOUT = 1800;         // ticks (90s) max per chamber
    public static double LOOT_PICKUP_R = 4.0;             // 开启宝库后走到周边多少格内吸取掉落物
    public static int LOOT_TIMEOUT = 160;                 // 前往宝库周边吸取掉落物的最长尝试 tick
    public static int LOOT_STAY = 160;                    // 到达宝库周边后停留吸取掉落物的时长 tick
    public static double VAULT_OPEN_R = 1.0;              // 仅当玩家处于宝库「一阶毗邻」（曼哈顿距离==1、上下前后左右6个相邻格）时才拿钥匙/发开宝库包。一阶毗邻天然隔不开墙，避免隔着墙把钥匙卡在主手、镐切不回导致挖不动墙、以及用钥匙去挖墙。
    public static int TOTEM_TARGET = 1;                   // 补给时确保背包内不死图腾数量（1-10，UI 可调）
    public static int KEY_TARGET = 27;                    // 补给时确保背包内不详试炼钥匙数量（1-64，UI 可调）
    public static double SUPPLY_SAFE_RADIUS = 12.0;       // 补给前扫描怪物的半径（格），范围内有怪先清场再补给
    /** ★ 2.0.242（用户要求）：补给时机改到「男中音上挖到 y ≥ 本值时」——中断上挖 → 就地补给 → 完成后继续上挖到地表。
     *  UI 可调；默认 0。仅在「挖回地表(DIG_UP)」这条上挖路径上触发（沿竖井甲飞回地表没有上挖动作，仍按原就地补给）。 */
    public static int SUPPLY_AT_Y = 0;
    /** ★ 2.0.322：上挖途中「未露天时」每多少 tick 实扫一次 3×3 补给平台（避免每 tick 扫 33×33 卡顿）。 */
    public static int SUPPLY_SCAN_INTERVAL = 20;
    /** ★ 2.0.322：3×3 补给平台搜索半径（格）——即 33×33 列，单列再按竖向窗口逐层找落脚面。 */
    public static int SUPPLY_SEARCH_R = 16;
    /** ★ 2.0.323：补给平台搜索的**竖向窗口**（以玩家脚底站高为基准）：向上 / 向下各多少格。
     *  实报根因：密室大厅地板、上层平台、洞穴地板都在**别的层**，只扫玩家脚下那一层永远找不到。 */
    public static int SUPPLY_SEARCH_UP = 3;
    public static int SUPPLY_SEARCH_DOWN = 8;
    /** ★ 2.0.323：前往 3×3 补给站位的超时（tick）；超时且 Baritone 已不在工作 → 放弃本次补给。 */
    public static int SUPPLY_RELOCATE_TIMEOUT = 240;
    public static int VAULT_SCAN_MIN = 128;               // scan radius once inside a chamber
    public static double VAULT_CLEAR_R = 16.0;            // 开宝库前清场的检测半径（此范围内有怪则先清掉再开）
    public static int VERIFY_RADIUS = 128;                // 落地后校验密室存在的扫描半径
    public static int VERIFY_TIMEOUT = 100;               // 校验超时 tick
    /** ★ 2.0.306：下挖途中探测红带釉陶瓦的半径。2.0.115 曾为降扫描量从 48 砍到 24，理由写「密室层内够用」，
     *  但该假设是错的——红带釉陶瓦标记散布在**整个密室结构**内，实测同一个密室里有标记距「算出中心点」
     *  32~67 格（(-3137,2512)=32.0、(-3132,2446)=34.2、(-3146,2546)=66.8），只有 4/12 落在 24 格内。
     *  而玩家是**垂直下挖**（XZ 锁死一列）、扫描又是以玩家为圆心的立方体 ⇒ 陶瓦一旦落在 24 格外的方向就
     *  永远扫不到 → shaftTopY 始终 MAX → 判「无密室」→ 一路挖到基岩。故恢复 48。 */
    public static int DESCEND_SCAN_RADIUS = 48;
    /** ★ 2.0.306：下挖扫描间隔 tick。半径 24→48 使单次扫描面积 ×4，故把频率 12→24 tick 抵消，
     *  净开销仍低于 2.0.115 之前（那时是 48 半径 + 12 tick + 全高度扫描）。 */
    public static int DESCEND_SCAN_INTERVAL = 24;
    /** ★ 2.0.307（用户要求「在地面上就检测陶瓦」）：**落地时的那一次全深度扫描**的水平半径。
     *  与下挖阶段的 DESCEND_SCAN_RADIUS(48) 分开取值，因为两者的目标不同：
     *   · 下挖阶段只需「就近找到几个标记层」即可，48 够；
     *   · 落地时要用一次扫描把整个密室结构的标记都捞出来（实测同一密室的标记距落点 32~67 格），
     *     48 会漏掉最远的那批 → 取 96 留足余量（覆盖 67 + 30 余量），仍然只扫已加载区块。 */
    public static int SURFACE_SCAN_RADIUS = 96;
    /** ★ 2.0.306：密室层下界（越界即判该列无密室）。依据：1.21.8 jar 内 structure/trial_chambers.json 的
     *  start_height = uniform{ min_inclusive:-40, max_inclusive:-20 }（absolute）；实测红带釉陶瓦 Y ∈ [-31, +6]。
     *  故「脚底 Y 已 < -40 且从未探到任何陶瓦」即可判该列下方无密室，立即跳过——
     *  不再一路挖到 bottomY+4(=-60)，也不必等 DIG_TIMEOUT*8 = 7200 tick(6 分钟) 才超时。 */
    public static int CHAMBER_MIN_Y = -40;
    public static int DESCEND_STAGE = 24;                  // Baritone 分阶下挖每阶深度（避免一次 pathTo 到过深 y 被中途判达）
    /** ★ 2.0.257（用户要求）：挖掘方式（UI 下拉 AutoVault.DigMode）。
     *  MANUAL=手动纯垂直（默认，2.0.46 起既有行为）；BARITONE=男中音分阶寻路挖穿（下挖目标=第一个红陶瓦、回程上挖=地表）。 */
    public static AutoVault.DigMode DIG_MODE = AutoVault.DigMode.MANUAL;
    public static int SHAFT_CLEAR_AIR = 12;                // 竖井选列：头顶需连续此格数空气才认定「上方无遮挡、可原路畅通返回」
    public static int SHAFT_SEARCH_R = 16;                 // 竖井选列：落点上方被遮挡时，在以此半径内的螺旋搜索无遮挡列
    public static int SHAFT_RELOCATE_DEPTH = 2;
    public static int SHAFT_FLUID_BUFFER = 1;            // 竖井换列：仅在已下挖 ≤ 此格数（几乎还没挖）时才就近换干净列，否则放弃密室
    public static double SHAFT_CENTER_EPS = 0.15;         // 2.0.120 竖井列内居中容差：0.6 宽玩家在 1×1 井内不蹭壁需 |偏离|<0.2，取 0.15 留余量（不取 0：逐 tick 离散步进难命中、易震荡）
    public static int DESCEND_STOP_VDY = 24;              // 下挖途中：蜡烛与玩家垂直差≤此值即停止下挖
    public static int DROP_BATCH = 12;                    // 单次调用最多丢弃的组数（提高吞吐，防止密室杂物填满背包）
    public static int DROP_COOLDOWN = 1;                  // 两次丢弃批次之间的 tick 冷却（≈0.05s，几乎连续丢弃）
    public static int NOPATH_LIMIT  = 120;                // 连续「未寻路」tick 阈值（放宽：Baritone 段间停顿不应误判无路）
    public static int MANUAL_TICKS  = 140;                // 手动挖向蜡烛的兜底时长
    public static int REPLAN_TRIES = 3;                   // 先重规划路径的次数（解决 Baritone 临时无路/停顿）
    public static int UNREACH_RETRIES = 20;               // 单个宝库「无路」重试上限（极大：用户确认所有宝库均可达，绝不轻易跳过）
    public static int EARLY_SCAN_RADIUS = 64;             // 开始检测时就地扫描红蜡烛的半径

    // 刷怪笼规避
    public static int SPAWNER_DANGER = 16;
    public static int SPAWNER_SAFE   = 21;
    public static int DETOUR_CLEAR   = SPAWNER_DANGER + 3; // 绕行切线圆半径（运行时改 DANGER 后需 refreshDerived）
    public static int SPAWNER_SCAN   = 32;                // 刷怪笼探测/提前绕行查询半径（须 ≤ SpawnerAvoider.SCAN_RADIUS）
    public static int SPAWNER_INWAY_PERP = 15;            // 刷怪笼到「玩家→目标」直线垂直距离 < 此值即判为挡路，提前绕行
    public static int HEADROOM = 3;                      // 起飞所需的最小头顶净空（方块数）
    /** ★ 2.0.309（用户要求2）：起飞判线长度（格）。起飞前从玩家眼睛沿「起飞仰角 ElytraFlight.TAKEOFF_PITCH(-45°)
     *  + 目标密室方向」射一条线，线上 TAKEOFF_RAY_LEN 格内没有方块才允许起飞；有方块则就近另寻空旷处起飞。 */
    public static int TAKEOFF_RAY_LEN = 40;
    /** ★ 2.0.309（用户要求2）：起飞判线被挡时，在玩家周围此半径（格）内螺旋搜索「判线同样畅通」的空旷起飞点。 */
    public static int TAKEOFF_SPOT_R = 12;
    /** ★ 2.0.309（用户要求2）：前往空旷起飞点的最长 tick；超时即就地起飞兜底（绝不空耗/卡死）。
     *  ★ 2.0.310：200 → 120（6 秒）；再叠加「连续 40 tick 无位移」闸门，实际最长空等 ≈2 秒。 */
    public static int TAKEOFF_SPOT_TIMEOUT = 120;
    /** ★ 2.0.310（日志实证）：前往空旷起飞点途中「连续多少 tick 无位移」即判该点走不到，立刻放弃转就地疏通。
     *  实测 2.0.309 在这里原地站了 10 秒（目标落在树冠上、Baritone 永远走不到），必须设硬闸门。 */
    public static int TAKEOFF_SPOT_STALL_TICKS = 40;
    /** ★ 2.0.310（日志实证）：判线兜底「就地破块疏通」最多破掉几个阻挡方块（每 tick 一格，Grim 安全）。
     *  森林/树冠上找不到空旷起飞点时，破掉眼前这几格树叶比来回走路快得多（树叶瞬间破）。 */
    public static int TAKEOFF_LINE_BREAK_MAX = 4;
    /** ★ 2.0.314（用户要求）：蜡烛/陶瓦标记/宝库这类「目标物」不能被当成寻路目标时，
     *  退化为 GoalNear(该点, 本半径)，由 Baritone 自己挑一个真正能站过去的相邻格。 */
    public static int CANDLE_GOAL_NEAR_R = 2;
    /** ★ 2.0.322：判定「已经站在不可站立目标（蜡烛/宝库格）旁边、可以动手了」的距离（格）。
     *  取 4.5 = 挖掘触及距离：此距离内看门狗不得再判「卡住」并取消重发寻路。 */
    public static double WORK_REACH_NEAR = 4.5;
    /** ★ 2.1.1：看门狗的「已到位」容差（格）——这个距离内一律视为到位，绝不判卡住。 */
    public static double STALL_ARRIVE_R = 2.5;
    /** ★ 2.1.1：只有比历史最好成绩再近这么多格，才清空重试预算（防止 4.5↔5.7 抖动把预算清零）。 */
    public static double STALL_RETRY_RESET_DIST = 3.0;
    /** ★ 2.1.1：看门狗升级（交给 handleUnreachable 升级链）后的静默期（tick）。 */
    public static int STALL_GIVEUP_QUIET_TICKS = 300;
    // 同会话内重开（chambers 仍在内存）时，若玩家离「当前目标密室」超过此距离，视为离开原作业区，
    // 放弃旧 chambers、从当前位置就近重新选点（绝不飞回远处旧密室）。记忆(已访问/已开宝库/已挖蜡烛)保留不清空。
    public static double RESUME_MAX_DIST = 1500.0;

    // 距刷怪笼≤此半径的蜡烛直接排除
    public static int CANDLE_SPAWNER_EXCLUDE = 14;

    // 不避开刷怪笼模式下的「先杀怪」阶段
    // 关键约束：杀戮阶段只在「已接近目标密室」且「密室附近有敌对生物」时触发（清试炼刷怪笼活体怪）。
    // 绝不为远处矿洞里自然刷出的怪物脱离「去密室」的路线去追猎——那些怪由 tickCombatOverlay
    // 顺路近身补刀即可，杀完路线上的就继续挖掘。
    public static double KILL_CHAMBER_PROXIMITY = 24.0; // 玩家距目标密室中心多近才允许进入杀戮阶段
    public static double KILL_DETECT_RANGE = 18.0;   // 密室中心附近多近的怪算「需要清理」（触发检测）
    public static double KILL_RANGE = 16.0;          // 追怪最大距离（从玩家起算，超出即放弃、继续去密室）
    public static double KILL_RANGE_ATTACK = 3.0;    // 攻击距离：压在 Grim Reach 上限(≈3.13)内；距离无法伪造，只能压到合法范围
    public static double KILL_RANGE_WALLS  = 3.0;    // 穿墙不再延长（Grim 视线 ray 被墙挡→按 HITBOX 判违规）；实际只对 canSeeEntity 目标攻击
    public static int KILL_CLEAR_TICKS = 120;        // 连续无目标这么多 tick 即判定已清空、退出杀戮
    public static int KILL_MAX_TICKS = 600;          // 单次杀戮阶段硬上限（~30s），防止个别怪不可达导致永久卡在杀怪
    public static int KILL_REPATH = 20;              // 追怪时重发 Baritone 目标的间隔 tick
    /** 试炼怪须距某试炼刷怪笼 ≤ 此值才认作「刷怪笼刷出」，否则视为自然生成怪（避免误杀自然怪）。 */
    public static double SPAWNER_MOB_LINK = 14.0;

    // 背包整理/补给保留白名单：写死（用户要求的固定保留项 + 标签匹配 + 指令可追加）。
    // 写死的保留项（用户明确清单）：选中的食物 / 剑 / 铲 / 镐 / 盔甲 / 鞘翅 / 不死图腾 / 附魔之瓶 /
    // 空桶(铁桶) / 水桶 / 烟花火箭 / 潜影盒 / 末影箱 / 附魔金苹果 / 风暴附魔书 / 绿宝石块 / 钻石 / 钻石块 /
    // 沉重核心。另含模组运行必需的「不详试炼钥匙」（开宝库消耗，避免补给阶段被误丢）。
    // 注意：本集合必须覆盖 SupplyPack.LOOT 的全部物品（设计规则 LOOT ⊆ isKeepItem），否则装盒战利品会在
    // 整理/丢弃阶段被误当垃圾丢出。绿宝石(EMERALD)曾因漏在此清单而被当垃圾丢出。
    public static final java.util.Set<Item> HARDCODED_KEEP = java.util.Set.of(
            Items.ELYTRA,                 // 鞘翅
            Items.TOTEM_OF_UNDYING,       // 不死图腾
            Items.EXPERIENCE_BOTTLE,      // 附魔之瓶
            Items.BUCKET,                 // 空桶（铁桶）
            Items.WATER_BUCKET,           // 水桶
            Items.FIREWORK_ROCKET,        // 烟花火箭
            Items.ENDER_CHEST,            // 末影箱
            Items.ENCHANTED_GOLDEN_APPLE, // 附魔金苹果
            Items.ENCHANTED_BOOK,         // 风暴附魔书（所有附魔书均保留）
            Items.EMERALD_BLOCK,          // 绿宝石块
            Items.EMERALD,                // 绿宝石（曾漏在此清单被当垃圾丢出）
            Items.DIAMOND,                // 钻石
            Items.DIAMOND_BLOCK,          // 钻石块
            Items.HEAVY_CORE,             // 沉重核心
            Items.OMINOUS_TRIAL_KEY);     // 不详试炼钥匙（模组运行必需，勿丢）

    // 指令 /fuyi keep <id> 追加的保留项（本次会话有效，不写盘）。
    public static final java.util.Set<Item> userKeepItems = new java.util.HashSet<>();

    /**
     * ★ 2026-09-21（用户要求）：**GUI「保留物品白名单」**——在模块设置里用下拉列表自选（列表列出全部物品）。
     *
     * <p>与其它白名单**互相独立**：命中即永不丢弃（背包整理 / 跑远丢弃 / 补给打包全豁免）。
     * 由 {@link fuyi.modid.AutoVault} 与 {@link fuyi.modid.ChamberClear} 的 ItemListSetting 实时写入，只影响本条。</p>
     *
     * <p>★ 2026-09-23（用户要求「把白名单系统同步」）：本条原先只存在于普通版本（1.21.11）那棵树，
     * 开发者版（1.21.8，密室清图所在的树）一直没有 → 清图 GUI 里根本没有可勾选的物品白名单。此处补齐。</p>
     */
    public static final java.util.Set<Item> guiKeepItems =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /** GUI 下拉列表变化时写入（见 AutoVault / ChamberClear 的「保留物品白名单」设置）。 */
    public static void setGuiKeepItems(java.util.Collection<Item> items) {
        synchronized (guiKeepItems) {
            guiKeepItems.clear();
            if (items != null) {
                for (Item it : items) {
                    if (it != null) guiKeepItems.add(it);
                }
            }
        }
    }

    /** GUI 白名单的只读快照（回显用，避免遍历时被并发修改）。 */
    public static java.util.Set<Item> guiKeepItemsSnapshot() {
        synchronized (guiKeepItems) {
            return new java.util.LinkedHashSet<>(guiKeepItems);
        }
    }

    /**
     * ★ 2.0.315（用户要求）：**背包白名单**——「开启功能时」扫描玩家背包 + 物品栏记录下来的物品类型（本次会话临时有效）。
     *
     * <p>三条白名单**互相独立**，绝不能互相清除（这是用户明确强调的点）：</p>
     * <ol>
     *   <li>{@link #HARDCODED_KEEP}：写死的战利品/必需物白名单（附魔金苹果、鞘翅、图腾、钥匙…）——永久有效；</li>
     *   <li>{@link #userKeepItems}：`/fuyi keep &lt;id&gt;` 指令追加的白名单——本次会话有效、由玩家显式维护；</li>
     *   <li><b>本集合</b>：开局背包快照白名单——<b>开启功能时写入、关闭功能时清空</b>。</li>
     * </ol>
     * <p>因此「开功能时包里带着附魔金苹果 → 关闭功能（本集合被清空）→ 再次开启（新快照里没有附魔金苹果）」时，
     * 附魔金苹果依然由第 ① 条 HARDCODED_KEEP 保护，**绝不会因为本集合被清空而被当垃圾丢掉**。
     * 清空本集合的代码路径只有 {@link #stop(String)} 一处，且只调 {@code clear()}，绝不触碰 ①②。</p>
     *
     * <p>语义：按**物品类型**记录（与 isKeepItem 一致）。若开局包里带着 1 个泥土，那么本次会话中所有泥土都不丢。</p>
     */
    public static final java.util.Set<Item> sessionCarryKeep =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /**
     * ★ 2.0.317（用户要求）背包白名单的**保护粒度**：
     * <ul>
     *   <li>{@link #COUNT}（默认）：只保护「开启功能那一刻背包里就有的**数量**」——之后捡到的同类超出部分照丢。
     *       例：开局带 64 圆石 → 这 64 个保护；本次又捡了 128 个圆石 → 超出的照丢。
     *       这样既满足 2.0.315「自己的东西不丢」，又满足 2.0.317「捡到的垃圾要丢」。</li>
     *   <li>{@link #TYPE}：整类保护（2.0.315 的原始行为，捡到的同类也一律不丢）。</li>
     *   <li>{@link #OFF}：关闭背包白名单（只保留 ①② 写死白名单 / 指令白名单）。</li>
     * </ul>
     * 三条白名单依旧互相独立；切换本模式只影响 ③，绝不动 ①②。
     */
    public enum CarryKeepMode {
        OFF("关闭"), COUNT("按开局数量"), TYPE("整类保护");
        private final String label;
        CarryKeepMode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    public static CarryKeepMode CARRY_KEEP_MODE = CarryKeepMode.COUNT;
    /** ★ 2.0.317：开局时各物品在「可丢区(0..35)」的数量快照，供 COUNT 模式按数量保护。 */
    public static final java.util.Map<Item, Integer> sessionCarryCounts =
            java.util.Collections.synchronizedMap(new java.util.HashMap<>());

    /** ★ 2.0.317：本次周期丢垃圾调用里，某物品还剩多少「受保护额度」。返回 true=这组不能丢。 */
    public static boolean carryKeepCovers(ItemStack s, java.util.Map<Item, Integer> budget) {
        if (CARRY_KEEP_MODE == CarryKeepMode.OFF) return false;
        if (CARRY_KEEP_MODE == CarryKeepMode.TYPE) return sessionCarryKeep.contains(s.getItem());
        Integer left = budget.get(s.getItem());
        if (left == null || left <= 0) return false;
        budget.put(s.getItem(), left - s.getCount());
        return true;
    }

    /** ★ 2.0.317：为「按开局数量」保护建立本批额度（背包 0..35 内各物品总数 vs 开局数量）。
     *  ★ 2.0.321：改为 public static —— 补给阶段的「跑远丢弃」(SupplyPack.buildDropQueue) 与
     *  补给测试(TestSupplyRunner) 也必须走同一套额度，否则会出现「背包白名单里的铁砧在自动补给时被丢掉」。 */
    public static java.util.Map<Item, Integer> buildCarryBudget(PlayerInventory inv) {
        java.util.Map<Item, Integer> budget = new java.util.HashMap<>();
        if (CARRY_KEEP_MODE != CarryKeepMode.COUNT) return budget;
        for (int i = 0; i <= 35; i++) {
            ItemStack s = inv.getStack(i);
            if (s.isEmpty()) continue;
            if (!sessionCarryCounts.containsKey(s.getItem())) continue;
            budget.merge(s.getItem(), s.getCount(), Integer::sum);
        }
        return budget;
    }

    /** ★ 2.0.316：背包白名单首次扫描若为空（客户端背包尚未同步），挂起并在随后若干 tick 内补扫。 */
    private boolean sessionCarryScanPending = false;
    private int sessionCarryScanTicks = 0;

    // GUI 下拉「保留食物」选中的食物：非 null 时该食物在整理/补给阶段都不丢弃。由模块设置实时写入。
    /**
     * ★ 2026-09-23（用户要求）：「保留食物」由**下拉单选**改为**自选列表**（与「保留物品白名单」同一套模式，
     * 可勾选任意多个、列表含全部物品）。
     *
     * <p>语义：</p>
     * <ul>
     *   <li>列表**留空** = 所有食物一律保留（旧行为）；</li>
     *   <li>列表**非空** = 勾中的物品一律保留；其余食物按废弃物处理（旧「选了一种就只留这一种」的语义）；</li>
     *   <li>勾选非食物物品同样生效（一律保留），不影响其它判定。</li>
     * </ul>
     */
    public static final java.util.Set<Item> keepFoodItems =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /** GUI 自选列表变化时写入。 */
    public static void setKeepFoodItems(java.util.Collection<Item> items) {
        synchronized (keepFoodItems) {
            keepFoodItems.clear();
            if (items != null) {
                for (Item it : items) {
                    if (it != null) keepFoodItems.add(it);
                }
            }
        }
    }

    public static boolean keepFoodSelected(Item item) {
        synchronized (keepFoodItems) {
            return keepFoodItems.contains(item);
        }
    }

    public static boolean keepFoodListEmpty() {
        synchronized (keepFoodItems) {
            return keepFoodItems.isEmpty();
        }
    }

    public static java.util.Set<Item> keepFoodSnapshot() {
        synchronized (keepFoodItems) {
            return new java.util.LinkedHashSet<>(keepFoodItems);
        }
    }

    /**
     * ★ 2026-09-23（用户要求）：GUI「保留食物」的自选列表**只列食物**——不能把全部物品都塞进去，
     * 否则要在一千多项里翻食物，太费时间。用系统的食物组件判定（同 isKeepItem 里的食物判定）。
     */
    public static boolean isFoodItem(Item it) {
        if (it == null) return false;
        try {
            return DV.of(fuyi.modid.FoodDetector.class).isFood(new ItemStack(it));
        } catch (Throwable t) {
            return false;
        }
    }

    /** .fuyi keep / /fuyi keep &lt;id&gt;：把形如 minecraft:diamond_axe 的物品加入保留白名单（本次会话有效）。
     *  ★ 2.0.256：兼容「只写路径」（diamond_axe → minecraft:diamond_axe）；回显当前追加白名单，便于确认真的加进去了。 */
    public void addKeepItem(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            sendChat("§c[fuyi] 用法：.fuyi keep <物品ID>，例如 .fuyi keep minecraft:diamond_axe（可只写 diamond_axe）。"
                    + "当前追加白名单：" + userKeepListText());
            return;
        }
        String cleaned = rawId.trim();
        if (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1).trim(); // 防手滑把斜杠带进来
        }
        if (!cleaned.contains(":")) {
            cleaned = "minecraft:" + cleaned; // 省略命名空间时默认 minecraft
        }
        try {
            Identifier ident = Identifier.of(cleaned);
            Item item = Registries.ITEM.get(ident);
            if (item == null || item == Items.AIR) {
                sendChat("§c[fuyi] 未找到物品：" + rawId + "（模组物品需写完整命名空间，如 create:brass_ingot）。");
                return;
            }
            if (HARDCODED_KEEP.contains(item)) {
                sendChat("§e[fuyi] " + ident + " 已在写死的保留白名单中，无需重复添加。");
                return;
            }
            if (userKeepItems.contains(item)) {
                sendChat("§e[fuyi] " + ident + " 已在追加白名单中。当前追加白名单：" + userKeepListText());
                return;
            }
            userKeepItems.add(item);
            sendChat("§a[fuyi] 已将 " + ident + " 加入保留白名单（本次会话有效，整理/补给阶段都不会丢弃）。当前追加白名单："
                    + userKeepListText());
        } catch (Exception e) {
            sendChat("§c[fuyi] 解析物品 ID 失败：" + rawId + "（" + e.getMessage() + "）");
        }
    }

    /** 修改刷怪笼危险/安全半径后重算绕行切线圆半径。模块设置变更时调用。 */
    public static void refreshDerived() {
        DETOUR_CLEAR = SPAWNER_DANGER + 3;
    }

    private enum Phase {
        SELECT, DIG_UP, TAKEOFF, FLY, DESCEND_VERTICAL, VAULT_RUN, KILL,
        CLEAR_SPAWNERS, SUPPLY_SELECT, SUPPLY_AWAY, SUPPLY_DISCARD, SUPPLY_RETURN,
        SUPPLY_PACK, SUPPLY_RELOCATE, SUPPLY_PLACE_EC, SUPPLY_DROP, SUPPLY_CLEAR, SUPPLY_RECOVER_EC, SUPPLY_OFFHAND, SUPPLY_STASH, DONE,
        RISE_SHAFT,
        /** ★ 2.1.0（密室清图）：密室内的「逐个处理试炼刷怪笼」主循环（等价于 VAULT_RUN，但目标是刷怪笼）。 */
        SPAWNER_RUN
    }

    /**
     * ★ 2.1.0：本 runner 的两种工作模式。外层框架（种子找密室 → 起飞 → 下挖 → 室内循环 → 补给 → 上挖/竖井起飞）
     * 完全共用，**只有密室内部流程不同**：
     * <ul>
     *   <li>{@link #VAULT}：自动宝库——密室内找红带釉陶瓦标记/红蜡烛，走过去开不详宝库、挖蜡烛。</li>
     *   <li>{@link #SPAWNER}：密室清图——密室内找**试炼刷怪笼**，依次走过去触发（转化成不详刷怪笼）、
     *       听声音清怪、等开启声匹配后走到刷怪笼顶部吸取战利品，全部处理完再补给/上挖/起飞。</li>
     * </ul>
     */
    public enum Mode {
        VAULT("不详宝库"),
        SPAWNER("密室清图");

        private final String label;
        Mode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }


    private static final AutoVaultRunner INSTANCE = new AutoVaultRunner();

    public static AutoVaultRunner getInstance() {
        return INSTANCE;
    }

    private final TreasureScanner scanner = new TreasureScanner();
    private final fuyi.modid.treasure.TrialSpawnerScanner spawnerScanner = new fuyi.modid.treasure.TrialSpawnerScanner(); // ★ 2.1.0 密室清图
    private final ElytraFlight flight = new ElytraFlight();
    private final SupplyPack supplyPack = new SupplyPack();
    private final Map<BlockPos, TreasureTarget> targets = new LinkedHashMap<>();

    // ================= ★ 2.1.0 「密室清图」状态 =================
    /** 当前工作模式（自动宝库 / 密室清图）。外层框架完全共用，只有室内流程不同。 */
    private Mode mode = Mode.VAULT;
    /** 本密室内已记录、待处理的试炼刷怪笼（按前往顺序）。 */
    private final java.util.List<BlockPos> spawnerTargets = new java.util.ArrayList<>();
    private int spawnerIndex = 0;            // 当前处理第几个刷怪笼
    private BlockPos spawnerCurrent = null;  // 当前刷怪笼坐标
    private int spawnerStage = 0;            // 0=前往并触发转化 1=等声音/清怪 2=到顶部吸取战利品
    private int spawnerStageTimer = 0;       // 当前阶段计时（tick）
    private int spawnerConvertTicks = 0;     // 等待「转化成功」的计时（没有之声也有超时兜底）
    private boolean spawnerOminousOk = false;// 本刷怪笼是否已确认转变为不详
    private boolean spawnerDetectSeen = false; // 本刷怪笼是否听到过充能声
    private int spawnerEjectTick = -1;       // 最近一次「喷出战利品」声音的 tick（-1=没听到）
    private int spawnerLootTicks = 0;        // 顶部吸取已停留 tick
    private int spawnerTimeoutTicks = 0;     // 单个刷怪笼总超时（防死等）
    private boolean spawnerOmenWarned = false; // 缺少不祥之兆的提示只发一次
    // 自动喝不祥之瓶（保证「试炼之兆」→ 刷怪笼转化为不详）的状态机
    private boolean omenDrinking = false;
    private int omenDrinkTimer = 0;
    private int omenDrinkFromScreen = -1;
    private long omenNextDrinkTick = 0;
    /** ★2.6.172：喝不祥之瓶时在 {@code UseKeyLock} 里的持有者标识（静态：同一时刻只会有一瓶在喝）。 */
    private static final Object OMEN_USE_KEY = new Object();

    // 进度记忆（跨 stop/start、跨游戏重开均保留，由 ProgressStore 持久化到磁盘）：
    //  - visited      : 已「完成」的密室地表中心
    //  - openedVaults : 已用钥匙开启过的宝库坐标（恢复后跳过开宝库、直接挖蜡烛）
    //  - doneCandles  : 已挖掉的红色蜡烛坐标（恢复后直接跳过）
    private final Set<BlockPos> visited = new HashSet<>();
    private final Set<BlockPos> openedVaults = new HashSet<>();
    private final Set<BlockPos> doneCandles = new HashSet<>();

    private boolean running = false;
    private boolean paused = false;     // 需求2：暂停热键——暂停期间整个自动宝库流程冻结，手动调试热键不受影响
    private boolean supplyTest = false; // /fuyi test：补给打包完成后直接停止（不进入下一密室探索）
    private Phase phase = Phase.SELECT;
    private Phase supplyOffhandNext = Phase.DONE; // 补给收尾：换副手图腾后接续的阶段（SELECT/TAKEOFF/DIG_UP/RISE_SHAFT）
    private String takeoffReason = "";           // 起飞业务原因：在各「转入 TAKEOFF/RISE_SHAFT」点写入，供入口-A/B 标签打印（区分"探索完密室起飞"与"密室不符条件起飞"）
    private int scanRadius = DEFAULT_RADIUS;

    private boolean avTraceLog = true;       // 执行日志开关：开启自动宝库时把每一条执行轨迹写入游戏目录 fuyi/autovault_*.log
    private long avLogTick = 0;              // 运行期累计 tick 计数（供日志时间戳 t= 使用）

    // 竖井坐标记忆：落地时记录落点 X/Z（用于补给后沿竖井垂直起飞回地表）
    private BlockPos shaftPos = null;
    // 手动「标记完成并下一密室」热键置位：强制先走回竖井底格再起飞（用户要求「回到竖井」而非原地起飞）。
    // 自然完成密室走 RISE_SHAFT 时不置位，沿用原 dx/dz 判定。
    private boolean riseForceReturn = false;
    private int shaftTopY = Integer.MAX_VALUE; // 本次密室最高红陶瓦层 y（垂直下挖目标层）
    private BlockPos descendCol = null; // 本次落地后选定的「下挖列」（最高陶瓦所在列）；非空时先寻路就位再破块
    private int descendRoofY = Integer.MAX_VALUE; // 落地时玩家脚底 Y（密室顶板层）；下挖目标钉在 roofY-2，由 handleLanding 写入
    // ★ 2.0.257（用户要求）：男中音下挖（DIG_MODE=BARITONE）专用状态——目标=「第一个红陶瓦」的位置。
    private BlockPos descendBaritoneGoal = null;  // 本次下挖锁定的第一个红陶瓦（水平距离最近者）
    private BlockPos descendBaritoneSent = null;  // 已下发的分阶目标（同目标不重发，防 A* 重算风暴）
    private int descendStageCd = 0;               // 分阶重发冷却 tick
    // ★ 2.3.91（用户要求）：竖井下挖途中「列偏移」状态。下挖中被击退/爆炸/推挤、或竖井穿过洞穴层被人打出井列后，
    //   置 true = 本 tick 起停挖、交男中音走回竖井列(shaftPos 的 X/Z)；回到井列(X/Z 一致)后自动置回 false 继续纯垂直下挖。
    private boolean shaftDriftReturning = false;
    // 是否经「竖井」挖下来：仅在正常流程（落地→垂直下挖 DESCEND_VERTICAL）置 true。
    // 用于完成密室时决定「走回竖井(RISE_SHAFT)」还是「无竖井则挖到地表(DIG_UP)」。
    // 注意：不能只看 shaftPos != null——热键在空中/未落地按下时会被兜底设成当前位置，
    // 那不是真竖井，必须用本布尔区分，否则又会误判成「有竖井」而走回一个不存在的竖井。
    private boolean cameDownViaShaft = false;
    // ★ 2.0.118：竖井记忆清除闸门。仅当「本密室最后一个宝库已开完(chamberExitReady=true) 且 玩家确从竖井飞出(到达地表)」
    //   才允许清掉持久化竖井记忆；中途关闭功能绝不清（记忆跨 stop/start 保留，重开恢复竖井）。
    //   在密室完成标记(addDoneChamber)处置 true，进入新密室(handleLanding)/boot 复位为 false。
    private boolean chamberExitReady = false;
    // ★ 2.0.125：竖井恢复挂起标记。onActivate 时机 player.getY() 未同步（多为旧/默认地表值）会误判地表→跳过恢复；
    //   故恢复延迟到首 tick（player 真实 Y 已稳定）再执行，见 tick() 入口与 restoreShaftFromDisk()。
    private boolean bootShaftRestorePending = false;

    private long seed = 0;                 // supplied via /fuyi seed (used by fallback lookup)
    private List<BlockPos> chambers = null;
    private int chamberIndex = 0;

    private TreasureTarget active = null;
    private int scanTimer = 0;
    private int pathTimer = 0;
    private int interactTimer = 0;
    private int vaultOpenRetry = 0;     // 开宝库（右键消耗钥匙）失败后的重试计数
    private int candleClearGuard = 0;   // 拆蜡烛阶段保护计时：防止个别蜡烛无法破坏导致永久卡住
    private int mineTimer = 0;
    private boolean vaultTriggered = false;
    private int noPathTicks = 0;        // 连续未寻路 tick：区分「Baritone 段间停顿」与「真正无路」
    private Vec3d pathLastPos = null;   // 蜡烛寻路：上一 tick 玩家位置（卡死检测用）
    private int pathStuck = 0;          // 蜡烛寻路：连续无位移 tick 数（超阈值即清掉挡路蜡烛/转手动挖）
    private boolean manualDigging = false; // 进入「手动挖向蜡烛」兜底：Baritone 真无路时由玩家破块掘进

    // ★ 持久破块目标（2.0.28）：每个蜡烛破块入口各自独立锁定一根红蜡烛，连续破到消失才换。
    //   2.0.27 误把「单一共享 mineCandleTarget」给全部入口——开宝库前(!vaultTriggered)阶段
    //   clearStrayCandleOnWay(每 tick 顶部)、clearCandlesAtFeet、clearNearbyObstacleCandle 同时活跃，
    //   且选目标算法不同(nearest-exclude-target / 脚下-first / 附近-first-exclude-target)，互相覆盖目标
    //   → 跨调用 ABORT(旧)+START(新) → 空挥 + 蜡烛清不掉 + 寻路卡死。故每个入口独立持有，互不干扰。
    private static final class CandleLock { BlockPos target; int ticks; boolean opened; }
    private final CandleLock lockStray = new CandleLock();     // 途经即挖（!vaultTriggered 每 tick 顶部）
    private final CandleLock lockVault = new CandleLock();     // 开宝库后清周边（vaultTriggered 阶段）
    private final CandleLock lockFeet = new CandleLock();      // 脚底/四邻（PATHING 卡死清障）
    private final CandleLock lockObstacle = new CandleLock();  // 附近挡路（PATHING 卡死清障）
    private final BlockBreaker blockBreaker = new BlockBreaker(); // 状态化、合规的方块挖掘驱动（站定破块，修复挖到一半重启/用镐挖泥土挖不掉）
    // 每 tick 破块互斥锁：多个清障入口（checkStuckMineHead / 途经即挖 / 卡死清障 / 开宝库后清蜡烛 / 手动掘进）
    // 会在同一 tick 对不同方块调用 updateBlockBreakingProgress → 互相 ABORT+START → 挖掘进度永远归零（空挖）。
    // 打开物品栏能缓解，是因为开屏时 canAct=false 整段 tick 冻结、关屏时 currentBreakingPos 被重置；但底层冲突会复发。
    // 故这里强制「每 tick 仅第一个破块入口真正发出 START」，其余本 tick 跳过，彻底消除互殴。
    private boolean brokeThisTick = false;
    // 落点闸门（req1）：玩家降落在树上（树叶）或空中时，不直接进入竖井下挖；
    // 先清掉脚下障碍、让其自由下落到「真实地面」，踩到真实地面后才转 DESCEND_VERTICAL 开始下挖。
    private boolean clearingToGround = false;
    // 点1：寻路卡死兜底——「有明确目标但不移动」时挖掘头顶一格方块。
    private int stuckHeadTicks = 0;     // 连续无位移 tick 数（仅在应移动阶段、有 currentGoal 时累计）
    private int stuckHeadRounds = 0;    // ★ 2.0.311：连续多少轮「挖头疏通」都没能让人动起来（达阈值才重发目标）
    private int pathStuckRounds = 0;    // ★ 2.0.311：VAULT_RUN 里同理——连续多少轮清障未果
    private Vec3d stuckHeadLast = null; // 上一 tick 玩家位置（卡死检测用）
    private boolean stuckChatShown = false;     // 卡死疏通提示：仅进入卡住状态时打印一次
    private String spawnerChatState = "";        // 刷怪笼绕行提示：状态变化时才打印（避免每 tick 刷屏）
    private Phase announcedPhase = null;         // 阶段进入打印：仅阶段切换时打印一次
    private boolean riseShaftTakeoffAnnounced = false; // 竖井起飞(B)标签：每轮竖井起飞仅打印一次（对齐阶段重置）
    private boolean takeoffAnnounced = false;          // 地表起飞入口-A 标签：每轮起飞仅打印一次（转入 TAKEOFF 时重置）
    // ★ 2.0.309（用户要求2）：起飞判线被挡后选定的「空旷起飞点」（= 该点的站立格，Y=地表实心块之上那格，
    //   可直接作为 Baritone GoalBlock 目标）。非空表示正在寻路前往该点，到位且判线重新测通才开始起飞。
    private BlockPos takeoffSpot = null;
    private int takeoffSpotTicks = 0;
    private int takeoffSpotStall = 0;                  // ★ 2.0.310：改道途中连续无位移 tick（走不到就立刻换策略）
    private Vec3d takeoffSpotLastPos = null;
    private int takeoffLineBreaks = 0;                 // ★ 2.0.310：判线兜底已破掉的阻挡方块数
    private BlockPos takeoffLineBreakTarget = null;    // ★ 2.0.310：当前正在破的判线阻挡（同一格不重复计数）
    private boolean takeoffRayWarned = false;          // 判线被挡但「空中/找不到空旷点只能原地起飞」的提示去重

    // 每开一个宝库后：原地一次性丢弃背包内所有废弃物（保持背包通畅，便于连续开宝库）。
    private boolean vaultDiscardPending = false;
    private int wasteDiscardCooldown = 0;        // 原地丢弃批次间冷却 tick

    // 周期性背包整理（独立于 VAULT_RUN）：即便长时间处于挖掘/飞行阶段也能定期清理杂物，
    // 不再「只有开完宝库才丢」。仅在玩家静止、不在补给/容器屏幕时触发（declutterInventory 内部再做移动/寻路兜底）。
    private int periodicDeclutterTimer = 0;
    /** ★ 2.0.313（用户要求1）：「每隔三秒就丢出身上的垃圾」——周期丢垃圾间隔（秒）。
     *  旧实现是写死 120 tick(6 秒) 且**把 VAULT_RUN 整个排除在外**，而玩家恰恰是在密室里(VAULT_RUN)
     *  待得最久、垃圾最多 ⇒ 实际几乎从不触发；再加上丢垃圾要求「玩家完全静止且 Baritone 空闲」，
     *  走路/挖掘时全部空转，于是用户看到「垃圾一直没丢」。现改为：默认 3 秒、VAULT_RUN 也算、
     *  走路时照样丢（clickSlot 丢物是独立 GUI 事务，Grim 下安全——沿用本文件既有结论）。 */
    public static int DROP_INTERVAL_SECONDS = 3;

    /* ★ 2.0.316：Baritone 单次 A* 算路可能长达几十秒（实测 20260920_125134.log：12:52:38→12:53:15
     *  整整 37 秒玩家零位移、没有任何 pathTo/破块，用户在屏幕前看到的就是「站着不动、既不挖也不走」）。
     *  2.0.311 为了治「反复重规划」改成「算路中绝不打断」，于是这种病态长算路没有任何上限。
     *  这里加硬闸门：算路中且玩家零位移连续超过 LONG_CALC_TICKS(5 秒) → 取消并重发一次（打断病态搜索、
     *  换起点/顺序重算）；同一目标最多重发 LONG_CALC_MAX_RETRY 次，之后不再插手（交给各自超时逻辑）。 */
    public static int LONG_CALC_TICKS = 100;
    public static int LONG_CALC_MAX_RETRY = 3;
    private int longCalcTicks = 0;
    private int longCalcRetries = 0;
    private Vec3d longCalcLastPos = null;
    private BlockPos longCalcGoal = null;

    /* ★ 2.0.317：「离目标距离」进度闸门（治蠕动式卡死，见 tick 内注释）。 */
    public static int STALL_PROGRESS_TICKS = 80;      // 4 秒没能更接近目标即判卡住
    public static double STALL_PROGRESS_MIN = 0.5;    // 至少接近 0.5 格才算有进展
    public static int STALL_MAX_RETRY = 3;            // 同一目标最多取消重发几次，之后按阶段升级
    private int stallTicks = 0;
    private int stallRetries = 0;
    private double stallBestDist = Double.MAX_VALUE;
    private BlockPos stallGoal = null;
    /** ★ 2.1.1：看门狗升级后的静默截止 tick（avLogTick 口径），期间不再插手，把控制权交给升级链。 */
    private long stallGiveUpUntil = 0;
    /** ★ 2.1.1：当前寻路目标是否是「Y 自由」的 GoalXZ（只要求走到该列、不限高度）——
     *  此时「到位」只能用水平距离衡量，三维距离永远差一截。 */
    private boolean currentGoalAnyY = false;

    private int dropIntervalTicks() {
        return Math.max(10, DROP_INTERVAL_SECONDS * 20);
    }

    // 选点阶段节流：SELECT 每帧都跑 ChamberFinder.findNearest（全存档搜密室）代价很大，极端空转时会拖死帧率。
    // 仅在 chambers 为空（首次/重新检索）或无有效目标时每 20 帧重算一次，其余帧直接复用上次的 chambers。
    private int selectThrottle = 0;
    private static final int SELECT_THROTTLE_INTERVAL = 20;

    // 向上挖回地表（DIG_UP）：卡死检测（与蜡烛/清刷怪笼同类）——Baritone 显示「正在寻路」却长时间无位移时重发 pathTo。
    private int digStuck = 0;
    private Vec3d digLastPos = null;
    private int digReplanCd = 0;         // Baritone 上挖重算冷却（防每 tick A* 重算风暴，2.0.32）
    private int descendStuck = 0;        // Baritone 下挖卡死检测（无位移累计 tick）
    private Vec3d descendLastPos = null;
    // 杀戮阶段（不避开刷怪笼模式）：先击杀试炼怪再继续清宝库
    private int killTimer = 0;
    private int killRepathTimer = 0;
    private Entity killTarget = null;
    private int lastKillLookId = -1;    // 清怪转向去重：已主动转向过的怪物实体 id（同怪只转一次）
    private int killPrevSlot = -1;          // 进入杀戮前选中的槽位（通常是精准采集镐），结束后还原
    private int manualTicks = 0;        // 手动挖兜底计时
    private int unreachTries = 0;       // 当前蜡烛「无路」重试次数（达上限才 SKIP）

    private int phaseTimer = 0;            // generic per-phase tick counter
    private int vaultPhaseTimer = 0;
    private boolean goingToLoot = false;    // 已开宝库、正前往周边吸取掉落物
    private boolean lootStaying = false;    // 已到达宝库周边、正停留吸取掉落物（约 8 秒）后才挖蜡烛
    private BlockPos lootGoal = null;       // 吸取掉落物的站立点（宝库相邻）
    private int lootTimer = 0;              // 前往/停留宝库周边吸取掉落物的计时（前往超时放弃、停留满则挖蜡烛）

    // 宝库开关声音驱动（1.1.15）：open_shutter 起、close_shutter+5秒 内，玩家必须留在宝库周边吸取物品；
    // 此窗口优先级最高——即便此时刷怪笼激活也不离开、不进入 KILL。若开宝库后未收到开启声音，
    // 说明并未真正消耗钥匙解锁，须重新尝试开启。
    private boolean vaultStayActive = false;   // 当前处于「宝库开启窗口」内
    private int vaultStayTimer = 0;             // close 后额外停留倒计时 tick（0 表示尚未收到 close）
    private int landBackpackTicks = 0;          // 降落后开背包脉冲计时：>0 时每 tick 递减，归零关闭背包界面（≈2s=40tick）
    private BlockPos vaultStayPos = null;
    private int vaultStayMaxTimer = 0;          // open 后未收到 close 的硬上限保护
    private int vaultStayBlockTicks = 0;         // stepInteract 内「停留窗口」独立兜底计时（绝不永久卡）
    private boolean awaitingVaultOpenSound = false; // 已右键开启但等待开启声音确认
    private int vaultOpenSoundWait = 0;
    private static final int VAULT_OPEN_SOUND_TIMEOUT = 80;  // 开宝库后等待开启声音的最大 tick（≈4s）
    private static final int VAULT_CLOSE_STAY = 100;         // 关闭声后额外停留 tick（≈5s）
    private static final int VAULT_STAY_MAX = 200;           // 单一开启窗口硬上限 tick（≈10s，缩短：未收关闭声也能快速兜底关窗）
    private static final int VAULT_STAY_BLOCK_MAX = 160;     // stepInteract 内独立停留兜底 tick（≈8s，与窗口兜底双保险，绝不永久卡）

    // 优先级（用户指定）：自动吃 > 杀戮光环 > 挖掘。
    //  - 自动吃最高优先：进食时不动任何冲突模块（见 updateCombatModulePause 的 isEating 早退）。
    //  - 杀戮光环第二优先：挖掘阶段不再暂停 KillAura，由其独立 tick 攻击；
    //    挖掘让位由 shouldYieldMining() 在各挖掘阶段判定（有攻击目标则本 tick 不挖）。
    //  - 挖掘最低优先：shouldYieldMining() 为真时跳过破块/切镐，把主手让给杀戮光环。
    //  AutoTotem 与进食/攻击无直接冲突，仍按原规则在挖掘阶段暂停、离开复原。
    private boolean autoTotemPaused = false;
    private boolean autoTotemWasActive = false;
    private int currentTargetX = 0;
    private int currentTargetZ = 0;
    private boolean retreating = false;   // 是否正在因刷怪笼过近而后撤（后撤时让出控制权，不再执行正常移动）

    // 补给无放置点时：寻路前往附近可放置点重试（而非停止）。
    private BlockPos supplyRelocate = null;
    private int supplyRelocateTries = 0;
    // 补给阶段「选点 → 离开 → 丢弃 → 返回」流程的参考位置：
    //  supplySpot   = 选定的合法放置点（箱子最终放这里）
    //  supplyAway   = 离开到的「清理废弃物品」位置（废弃物落在此处，不干扰放置）
    private BlockPos supplySpot = null;
    // ★ 2.0.105 回流测试补给：3×3 区域中心格（末影箱放置位）+ 预先放置末影箱的 access
    private BlockPos supplyEcCenter = null;
    private ContainerAccess placeEcAccess = null;
    // ★ 2.0.99 单个潜影盒界面关闭超时（5s=100 tick）
    private int supplyScreenOpenTicks = 0;
    // ★ 2.0.256：界面「有进展」指纹（背包+光标的物品/数量哈希）。只要界面内仍在搬运物品，
    //   就视为有进展、重置超时计数——旧逻辑「界面只要开着就计时」会在一项一收的正常长流程里
    //   误判 5s 超时并强制关屏（日志实证：12:48/12:54/12:59 各一次，关屏打断正在进行的取物）。
    private int supplyScreenProgressHash = 0;
    // ★ 2.1.00 副手图腾换装防抖：只发一次 SWAP 后等同步
    private boolean offhandSwapSent = false;
    private BlockPos supplyAway = null;
    private int supplyAwayStage = 0;    // 0=寻路到≥8格远离点；1=降级到4格外；都失败→挖地表重补给
    private BlockPos supplyClearPos = null;   // 丢物前清理周边方块时的当前挖掘目标
    private int supplyClearTries = 0;         // 已尝试清理的方块数（上限 SUPPLY_CLEAR_MAX）
    private static final int SUPPLY_CLEAR_MAX = 16; // 丢物前最多清理的周边方块数（防无限挖）
    // ★ 2.0.256（用户要求）：3×3 候选区域最多尝试 3 个（含被刷怪笼/敌对生物否掉的），用尽即走失败出口。
    //   旧行为是遍历全部候选、日志刷屏且长时间不收敛。
    private static final int SUPPLY_CANDIDATE_TRIES = 3;
    // ★ 2.0.256：末影箱放置失败的「换点重试」上限；超过则降级「走回竖井」（途中再找补给地块），
    //   绝不再 stop() 整个 AutoVault 流程（旧行为：一次放置失败就整轮停止）。
    private static final int SUPPLY_EC_PLACE_MAX = 3;
    // ★ 2.0.256：候选落点周围此半径内存在敌对生物即视为不可用（换下一候选）。
    //   根因：旧选点只查「10 格内有无激活刷怪笼」，不查实际怪物；命中怪堆时到点即被扣血、
    //   末影箱目标格被实体占据/射线被挡 → 放置包重发也无效 → 判失败。故选点阶段就避开怪堆。
    private static final double SUPPLY_HOSTILE_RADIUS = 8.0;
    private static final int SCREEN_WATCHDOG_TICKS = 240; // 全局界面超时看门狗：容器界面连续开启超过此 tick(~12s) 强制关闭
    private int openScreenTicks = 0;                       // 当前容器界面已连续开启的 tick 计数（看门狗用）
    private boolean supplyDisabled = false;   // 补给功能总开关（req2）：任一轮补给出现「物资无法补足」后关闭，本会话内不再自动触发补给
    /** ★ 2.0.242（用户要求）：补给已延后，等「上挖到 y ≥ SUPPLY_AT_Y」时再中断男中音就地补给，完成后续上挖到地表。 */
    private boolean supplyPending = false;
    private boolean supplyReturning = false;   // ★ 2.0.116（需求3）：补给失败→标记走回竖井；RISE_SHAFT 回程途中若发现合适地块则暂停走回、就地补给
    /** ★ 2.0.322：补给搜索节流计数器 + 失败诊断串（见 findSupplyRegion33 / doSupplySelect 日志）。 */
    private int supplyScanTimer = 0;
    private int digSupplyScanTimer = 0;   // ★ 2.0.322：补给失败后「上挖途中复扫 3×3」的节流计数
    private String supplyScanNote = "";
    private Phase supplyResumePhase = null;     // ★ 2.0.117（需求2 修订）：补给中扣血中断时记住被中断的补给阶段，清场后继续
    private float supplyPrevHealth = Float.NaN; // ★ 2.0.117：跟踪补给阶段玩家血量，用于检测扣血触发清场
    // ★ 2.0.256：放置末影箱失败过的 3×3 中心格（重选候选时跳过，避免在同一格反复失败死循环）。
    private final java.util.Set<BlockPos> supplyFailedCenters = new java.util.HashSet<>();
    private int supplyEcPlaceTries = 0; // ★ 2.0.256：本轮「放置末影箱」累计失败次数（达 SUPPLY_EC_PLACE_MAX 降级走回竖井）
    private boolean chamberWorked = false;    // 本次密室是否「真正开过宝库/挖过蜡烛」；仅此为真才做补给/装备修补（杜绝假密室/空密室也触发修补）

    // ★ 2.0.53：补给与 chamberWorked 解耦。当一连串密室的宝库都在 openedVaults 旧记忆里（本次没真开过）
    //   → chamberWorked 恒 false → 原逻辑永远跳过补给 → bot 跑干资源且不补给。改为：每完成 N 个密室或
    //   背包食物低于阈值也强制触发补给，保证周期性/按库存补给，不再因记忆命中就跳过。
    private static final int SUPPLY_EVERY_N = 4;       // 每完成这么多密室（无论是否真正开过）强制补给一次
    private int chambersSinceSupply = 0;               // 距上次补给已完成的密室数
    private Phase killReturnPhase = Phase.VAULT_RUN; // KILL/清场结束后回到的阶段（默认 VAULT_RUN；补给清场则回 SUPPLY_SELECT）
    private int chamberRecheck = 0;           // 离室前「复核本密室所有宝库已开启」的重试计数（防无限重开不可达宝库）
    private static final int CHAMBER_RECHECK_MAX = 6; // ★ 2.0.256（用户要求）：3→6。最多复核 N 次仍有未开启宝库，才放弃剩余、强制标记完成。原值 3 过小，日志里多个密室「复核 3 次仍有宝库未开启」就被判完成，宝库开不完。
    private static final int CHAMBER_VAULT_RADIUS = 64; // 离室复核时，距密室中心超过此距离的宝库视为「相邻密室」，不计入本室复查

    // 密室探索完成后的流程（1.0.6 起，按用户要求）：判完一个密室全部宝库已开后，先清掉离最后一个宝库最近的几个
    // 试炼刷怪笼，再在密室内就近找空地做补给/装盒，最后才挖回地表。刷怪笼规避/绕行仅用于移动安全，不阻止主动破拆。

    // 刷怪笼规避开关：默认开启。关闭后不清掉靠近刷怪笼的蜡烛、也不做地面绕行（用于不想绕路、愿承担触发刷怪风险时）。
    private boolean avoidSpawners = true;
    private boolean killMobs = true;          // 地面阶段常驻自动还手（密室刷怪）

    // 刷怪笼声音驱动的「先清场再开宝库」模式（1.0.11）：
    //  听到试炼刷怪笼充能声 block.trial_spawner.detect_player → 记住当前要开的宝库、转入 KILL 清怪；
    //  对每个发声刷怪笼计数（按声音来源坐标去重），听到对应开启声 block.trial_spawner.open_shutter 计数-1；
    //  所有激活的刷怪笼都开启(集合清空)且安静若干 tick 后，才退出清怪、继续开记忆中的宝库。
    //  这样才是真正的「先清怪再开宝库」——而非路上顺手打怪（那无法避免被骚扰），也不会为杀怪而中断挖掘。
    private boolean soundKill = false;            // 声音驱动的清怪模式是否激活
    private int spawnerSoundBalance = 0;          // 充能声(+1)与开启声(-1)的净计数：归零表示听到的每个充能声都已匹配到开启声
    private int soundDetectTimer = 0;             // 距上次听到刷怪笼声的 tick 数（用于安静退出判定）
    private int soundKillTimer = 0;               // 处于 KILL 阶段清怪的累计 tick（用于最短清杀时长判定）
    private int noHurtTicks = 0;                  // 清怪阶段：距上次受伤的连续 tick 数（无伤满 60s 可跳过清怪继续寻路）
    private BlockPos deferredVaultPos = null;     // 清怪前记住的、待恢复开启的宝库坐标
    private BlockPos lastSpawnerPos = null;       // 最近一次刷怪笼声音来源（无可见目标时前往该处寻怪）
    private static final int SOUND_KILL_SETTLE = 80;   // 声音计数归零后需再安静这么久(~4s)才退出清怪
    private static final int SOUND_KILL_MIN   = 12;   // 至少已在 KILL 阶段清怪这么久才允许退出（防瞬间抖动）
    private static final int NO_HURT_EXIT_TICKS = 1200; // 清怪阶段：玩家连续这么久(~60s)未受到伤害即可跳过清怪继续寻路

    // 密室完成后「清刷怪笼 → 就地补给 → 挖回地表」流程（1.0.6 起，按用户要求）：
    // 密室内除试炼刷怪笼外不会自然刷怪，故判完一个密室全部宝库已开后，先清掉离最后一个宝库最近的几个
    // 刷怪笼（避免补给/打包时被刷怪笼持续骚扰），再在密室内就近找空地做补给/装盒，最后才挖回地表。
    private BlockPos lastVaultPos = null;     // 本密室最后一个被开宝库的所在（用于挑选最近的刷怪笼）
    private java.util.List<BlockPos> clearSpawnerQueue = new java.util.ArrayList<>(); // 待清刷怪笼队列（按离 lastVaultPos 由近到远）
    private int clearSpawnerTimer = 0;        // 单个刷怪笼的破拆超时计时
    private Vec3d clearLastPos = null;         // 清刷怪笼：上一 tick 玩家位置（卡死检测用）
    private int clearStuck = 0;                // 清刷怪笼：连续无位移 tick 数（超阈值即重发寻路）
    public static int CLEAR_SPAWNER_COUNT = 3;   // 每个密室清掉离最后一个宝库「最近的几个」刷怪笼（默认 3）
    public static int CLEAR_SPAWNER_SCAN  = 32;  // 在玩家(≈最后一个宝库)周围多大范围内搜刷怪笼（覆盖整个密室）
    public static int CLEAR_SPAWNER_TIMEOUT = 200; // 单个刷怪笼破拆超时（tick），超时则跳过避免卡死

    // 刷怪笼绕行：进入危险半径后不再沿原直路返回（会「前进-后撤」死循环），
    // 而是借助 Baritone 重新规划一条绕开刷怪笼的切线路线（必要时挖掘），依次经过两个切线路点再回到原目标。
    private final java.util.ArrayDeque<BlockPos> detourPath = new java.util.ArrayDeque<>();
    private BlockPos detourGoal = null;     // 当前正在前往的绕行路点
    private BlockPos currentGoal = null;    // 正在前往的最终目标（蜡烛/密室坐标），用于规划绕行
    private int detourSide = 1;             // 当前绕行切线所在侧（±1）
    private int detourFlips = 0;            // 已换侧次数（防止无限翻面）
    private boolean detourForce = false;    // 两侧都绕不开时，最后一段直接快速通过临界蜡烛

    // ★ 2.0.315：开局背包快照白名单已改为静态的 sessionCarryKeep（三条白名单之一，见其注释），
    //   本类不再单独维护实例副本；isKeepItem 已包含它，所有丢弃路径统一生效。
    private int declutterCooldown = 0;   // 分批次丢弃冷却：>0 时跳过本次丢弃，避免一次性丢太多被服务器限制
    private final java.util.Set<Integer> declutterThrown = new java.util.HashSet<>(); // 已发起 THROW、等服务器确认的槽位（防延迟期内重复丢）
    private long declutterTotalDropped = 0;  // ★ 2.0.316：本次会话累计丢弃组数（状态热键/日志用，用户可见证明确实在丢）
    private int declutterEmptyScans = 0;     // ★ 2.0.316：周期触发但无可丢物料的连续次数（用于日志降噪）

    // ------------------------------------------------------------------ commands
    public void start(int radius) {
        this.mode = Mode.VAULT;   // ★ 2.1.0：自动宝库模式
        startInternal(radius);
    }

    /** ★ 2.1.0（密室清图）：与 {@link #start(int)} 完全同一套框架，仅把室内流程切成「逐个清试炼刷怪笼」。 */
    public void startSpawnerClear(int radius) {
        this.mode = Mode.SPAWNER;
        startInternal(radius);
    }

    public Mode getMode() {
        return mode;
    }

    private void startInternal(int radius) {
        this.scanRadius = Math.max(4, Math.min(96, radius));
        SpawnerAvoider.init();
        this.running = true;
        this.paused = false;   // 每次启动重置暂停标记（需求2）
        // 执行日志：开启自动宝库即在游戏目录 fuyi/ 下生成带时间戳的日志文件，记录每一条执行轨迹
        if (avTraceLog) {
            AutoVaultLogFile.open();
            sendChat("§b[fuyi] 执行日志已开启，文件：" + (AutoVaultLogFile.get() != null ? AutoVaultLogFile.get().getPath() : "（创建失败）"));
        }
        this.supplyTest = false; // 正式 start 清除测试标记
        this.active = null;
        this.vaultStayActive = false; this.vaultStayTimer = 0; this.vaultStayMaxTimer = 0;
        this.awaitingVaultOpenSound = false; this.vaultOpenSoundWait = 0;
        this.autoTotemPaused = false;
        this.targets.clear();
        this.scanTimer = SCAN_INTERVAL;
        this.phaseTimer = 0;
        this.vaultPhaseTimer = 0;
        this.goingToLoot = false;
        this.lootStaying = false;
        this.lootGoal = null;
        this.lootTimer = 0;
        this.retreating = false;
        this.detourGoal = null;
        this.detourPath.clear();
        this.detourSide = 1;
        this.detourFlips = 0;
        this.detourForce = false;
        this.currentGoal = null;
        this.soundKill = false;
        this.spawnerSoundBalance = 0;
        this.noHurtTicks = 0;
        this.soundDetectTimer = 0;
        this.soundKillTimer = 0;
        this.deferredVaultPos = null;
        this.lastSpawnerPos = null;
        this.lastVaultPos = null;
        this.clearSpawnerQueue.clear();
        this.clearSpawnerTimer = 0;
        this.supplyRelocate = null;
        this.supplyRelocateTries = 0;
        this.supplyDisabled = false; // 全新开始，重新启用补给功能（req2）
        this.supplyInvSnapshotTaken = false; // ★ 2026-09-23：全新开始，丢弃上一次的补给快照
        this.supplySnapshotSelected = -1;
        this.killReturnPhase = Phase.VAULT_RUN;
        this.chamberWorked = false;   // 全新开始，复位「是否真正处理过密室」标记
        this.chamberExitReady = false; // 全新开始，复位「密室完成→允许清竖井记忆」闸门
        this.chambersSinceSupply = 0; // 复位补给计数
        // ★ 2.1.0：密室清图状态复位 + 清图模式下关掉 Baritone 的刷怪笼规避（我们的目标就是刷怪笼）
        this.spawnerTargets.clear();
        this.spawnerIndex = 0;
        this.spawnerCurrent = null;
        this.spawnerStage = 0;
        this.spawnerStageTimer = 0;
        this.spawnerConvertTicks = 0;
        this.spawnerOminousOk = false;
        this.spawnerDetectSeen = false;
        this.spawnerEjectTick = -1;
        this.spawnerLootTicks = 0;
        this.spawnerTimeoutTicks = 0;
        this.spawnerOmenWarned = false;
        this.omenDrinking = false;
        this.omenDrinkTimer = 0;
        this.omenDrinkFromScreen = -1;
        this.omenNextDrinkTick = 0;
        if (mode == Mode.SPAWNER) {
            killMobs = true;               // 清图的核心就是清怪：强制开启自动杀怪（忽略模块里关掉它的情况）
            BaritoneBridge.setTrialSpawnerAvoidance(false);
            sendChat("§6[fuyi] 密室清图模式：本次不使用竖井找宝库，改为逐个触发并清理密室内的试炼刷怪笼。");
        } else {
            BaritoneBridge.setTrialSpawnerAvoidance(true);
        }
        // 载入持久化进度（跨会话/重开均保留，不重复已完成的密室/宝库/蜡烛）。
        MinecraftClient bootClient = MinecraftClient.getInstance();
        this.visited.clear();
        this.visited.addAll(ProgressStore.loadVisited(bootClient));
        this.openedVaults.clear();
        // 已开启宝库改为按账号写入 vaults.json（VaultStore），不再存 progress.properties。
        this.openedVaults.addAll(VaultStore.loadOpenedVaults(bootClient));
        this.doneCandles.clear();
        this.doneCandles.addAll(ProgressStore.loadDoneCandles(bootClient));
        // ★ 2.0.125：竖井恢复延迟到首 tick（玩家真实 Y 已同步）再执行，避免 onActivate 坐标 race 误判地表→跳过恢复。
        //   onActivate 时机 bootClient.player.getY() 尚为旧/默认地表值，underground=false 会跳过整段恢复，
        //   导致地下开功能后 shaftPos 保持 null、手动完成时误走 DIG_UP（用户实报 030234）。
        //   此处仅挂起标记，真实恢复逻辑见 restoreShaftFromDisk()（tick 入口调用）。
        this.bootShaftRestorePending = true;
        // 自动载入已记忆的种子（按当前存档/服务器）：若曾输入过，无需重复输入
        if (this.seed == 0) {
            long remembered = SeedStore.getSeed(bootClient);
            if (remembered != 0L) {
                this.seed = remembered;
                sendChat("§e[fuyi] 已自动载入本存档/服务器的种子记忆：" + remembered);
            }
        }
        // ★ 2.0.315（用户要求）「背包白名单」：开启功能时扫描玩家**背包 + 物品栏**（含盔甲/副手槽）里携带的
        //   所有物品，把它们的**物品类型**记入本次会话的临时白名单 sessionCarryKeep，之后一律不当垃圾丢。
        //   只动 ③ 这一条；①②（写死战利品白名单 / 指令白名单）分毫不动 —— 见 sessionCarryKeep 的注释。
        sessionCarryKeep.clear();
        sessionCarryCounts.clear();
        ClientPlayerEntity p0 = bootClient.player;
        if (p0 != null) {
            var inv = p0.getInventory();
            for (int i = 0; i < inv.size(); i++) {
                ItemStack s = inv.getStack(i);
                if (!s.isEmpty()) {
                    sessionCarryKeep.add(s.getItem());
                    if (i <= 35) sessionCarryCounts.merge(s.getItem(), s.getCount(), Integer::sum); // ★ 2.0.317 数量快照
                }
            }
            sendChat("§a[fuyi] 背包白名单已记录 " + sessionCarryKeep.size()
                    + " 种物品（模式=" + CARRY_KEEP_MODE + "，本次会话有效、关闭功能后取消）：" + sessionKeepListText());
            // ★ 2.0.316：刚进世界时客户端背包可能还没同步完（实测出现过「已记录 0 种物品」却明明带着钥匙）。
            //   为空则挂起，前 60 tick 内每 tick 重扫一次，直到扫到东西为止（背包白名单要求「记录携带的所有物品」）。
            sessionCarryScanPending = sessionCarryKeep.isEmpty();
        }
        supplyPack.setBaseline(sessionCarryKeep); // 兼容旧接口：补给侧同样按「开局背包快照」豁免

        // —— 必须携带物品自检：缺失任何一项则拒绝启动，并列出缺什么（含装备槽一并计数）。——
        if (p0 != null) {
            List<RequiredStore.Entry> missing = missingRequiredItems(p0);
            if (!missing.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (RequiredStore.Entry e : missing) {
                    sb.append("\n  - §c").append(Registries.ITEM.getId(e.item)).append(" §cx").append(e.count);
                }
                sendChat("§c[fuyi] 缺少必须携带的物品，已停止运行。请用 /fuyi require 配置、或在背包中补齐：" + sb);
                running = false;
                phase = Phase.DONE;
                System.out.println("[fuyi-mod] start blocked: missing required items.");
                return;
            }
        }

        // —— 就近探索：每次 start 都从「当前位置」检索最近的 10 个密室（自动排除已访问），
        //    记忆只负责「不重复开宝库 / 不重走已完成的密室」；同会话重开若离旧目标太远（RESUME_MAX_DIST）
        //    则不恢复、从当前位置就近重选，绝不飞回远处的旧密室（下方 resumeNear 闸门实现）。 ——
        long useSeed0 = getSeed();
        List<BlockPos> nearestNow = (useSeed0 != 0L && p0 != null)
                ? ChamberFinder.findNearest(bootClient, p0.getBlockPos(), NEAREST_COUNT, visited, useSeed0)
                : List.of();

        // ===== DEBUG (2.0.54) onStart: capture the initial chambers that become the target =====
        {
            StringBuilder dbg = new StringBuilder();
            dbg.append("[fuyi-debug-onStart] ctx=").append(SeedStore.contextKey(bootClient));
            dbg.append(" seed=").append(useSeed0).append(" visited=").append(visited.size());
            dbg.append(" p0=").append(p0 == null ? "null" : (p0.getBlockX() + "," + p0.getBlockZ()));
            dbg.append(" nChambers=").append(nearestNow.size());
            if (!nearestNow.isEmpty()) {
                for (int k = 0; k < nearestNow.size(); k++) {
                    BlockPos c = nearestNow.get(k);
                    int dx = (p0 == null) ? 0 : c.getX() - p0.getBlockX();
                    int dz = (p0 == null) ? 0 : c.getZ() - p0.getBlockZ();
                    int dist = (int) Math.sqrt(dx * dx + dz * dz);
                    dbg.append(" (").append(c.getX()).append(",").append(c.getZ()).append(" d=").append(dist).append(")");
                }
            }
            boolean vHit = false;
            for (BlockPos v : visited) {
                if (Math.abs(v.getX() + 336) <= 128 && Math.abs(v.getZ() - 176) <= 128) { vHit = true; break; }
            }
            boolean inList = false;
            for (BlockPos c : nearestNow) {
                if (c.getX() == -336 && c.getZ() == 176) { inList = true; break; }
            }
            dbg.append(" | -336_176_in_list=").append(inList).append(" visited_near=").append(vHit);
            sendChat(dbg.toString());
        }
        // ===== END DEBUG =====

        // —— 进度恢复：仅当「同会话仍在跑（chambers 在内存）且玩家仍在目标密室附近」才「继续当前这一轮」，
        //    不重新选点、不飞远；已开启的宝库不重复开、已访问不重走。
        //    若玩家已离目标密室「太远」（离开原作业区）：放弃旧 chambers，落到下方「全新开始」
        //    从当前位置就近重选 —— 绝不飞回远处旧密室，且记忆(已访问/已开宝库/已挖蜡烛)保留不清空。 ——
        BlockPos resumeTarget = (p0 != null && chambers != null && chamberIndex < chambers.size())
                ? chambers.get(chamberIndex) : null;
        boolean resumeNear = resumeTarget != null && p0 != null
                && Math.hypot(resumeTarget.getX() - p0.getX(), resumeTarget.getZ() - p0.getZ()) <= RESUME_MAX_DIST
                // 有种子时能就近重算：旧目标须仍是当前位置就近密室之一，否则视为已离开原作业区；
                // 无种子(useSeed0==0)或当前位置附近无密室时，无法就近重算，则仅靠距离闸门放行沿用。
                && (useSeed0 == 0L || nearestNow.isEmpty() || nearestNow.contains(resumeTarget));
        if (resumeNear) {
            BlockPos center = resumeTarget;
            currentTargetX = center.getX();
            currentTargetZ = center.getZ();
            // ★ 2.1.0（密室清图）：恢复逻辑不认「已开宝库/蜡烛」那套，改用试炼刷怪笼重扫后直接进室内循环。
            if (mode == Mode.SPAWNER) {
                List<TreasureTarget> nearSp = scanForMode(EARLY_SCAN_RADIUS);
                if (!nearSp.isEmpty()) {
                    chamberWorked = false;
                    enterSpawnerRun(bootClient, nearSp);
                    sendChat("§a[fuyi] 恢复进度（密室清图）：继续清理密室 #" + (chamberIndex + 1)
                            + " 内的试炼刷怪笼，共 " + spawnerTargets.size() + " 个。");
                    return;
                }
                int surfSp = surfaceYAt(bootClient, currentTargetX, currentTargetZ);
                boolean inChamberSp = p0.getY() < surfSp - 4
                        && Math.hypot(currentTargetX - p0.getX(), currentTargetZ - p0.getZ()) < 80;
                if (inChamberSp) {
                    List<TreasureTarget> nearChSp = scanForMode(VERIFY_RADIUS);
                    if (!nearChSp.isEmpty()) {
                        chamberWorked = false;
                        enterSpawnerRun(bootClient, nearChSp);
                        sendChat("§a[fuyi] 恢复进度（密室清图）：你在密室 #" + (chamberIndex + 1)
                                + " 内部，重扫到 " + spawnerTargets.size() + " 个试炼刷怪笼，继续清理。");
                        return;
                    }
                }
                phase = Phase.DIG_UP;
                phaseTimer = 0;
                sendChat("§e[fuyi] 恢复进度（密室清图）：继续前往密室 #" + (chamberIndex + 1)
                        + "（已访问 " + visited.size() + " 个密室）。");
                return;
            }
            boolean overOcean = ChamberFinder.isPlayerInOcean(bootClient);
            if (!overOcean) {
                List<TreasureTarget> near = scanner.scan(EARLY_SCAN_RADIUS);
                if (!near.isEmpty()) {
                    targets.clear();
                    for (TreasureTarget t : near) {
                        considerCandle(bootClient, t);
                    }
                    active = null;
                    scanTimer = SCAN_INTERVAL;
                    vaultPhaseTimer = 0;
                    currentGoal = null;
                    // ★ 修复(2.0.107)：保底竖井记忆（恢复也尝试按玩家列重建竖井，已恢复的合法竖井不覆盖）。
                    // ★ 2.0.118：竖井坐标已由 boot 统一处理（恢复/真竖井重建，绝不写盘污染记忆），此处不再按当前列伪造。

                    if (phase != Phase.DESCEND_VERTICAL) phase = Phase.VAULT_RUN;
                    chamberWorked = false; // 复位「是否真正处理过密室」标记
                    int pending = countPending();
                    if (pending > 0) {
                        sendChat("§a[fuyi] 恢复进度：继续清理密室 #" + (chamberIndex + 1)
                                + " 的剩余宝库（已探索的不会重复开启），待处理 " + pending + " 个。");
                    } else {
                        // 附近蜡烛都已处理（全在 openedVaults/doneCandles 中）：该密室视为完成，
                        // 进入 VAULT_RUN 后会立即判定完成并前往下一密室（不再重复开/挖）。
                        sendChat("§a[fuyi] 恢复进度：密室 #" + (chamberIndex + 1)
                                + " 已无剩余宝库，将标记完成并前往下一密室。");
                    }
                    return;
                }
                // 附近未扫到蜡烛：若玩家已在当前密室内部（地下且水平接近），直接重新扫描并继续清理，
                // 不返回地表、不重新起飞、也不再做独立的「地下校验」阶段。
                int surfaceY = surfaceYAt(bootClient, currentTargetX, currentTargetZ);
                boolean inChamber = p0.getY() < surfaceY - 4
                        && Math.hypot(currentTargetX - p0.getX(), currentTargetZ - p0.getZ()) < 80;
                if (inChamber) {
                    List<TreasureTarget> nearCh = scanner.scan(VERIFY_RADIUS);
                    targets.clear();
                    for (TreasureTarget t : nearCh) {
                        considerCandle(bootClient, t);
                    }
                    active = null;
                    currentGoal = null;
                    scanTimer = SCAN_INTERVAL;
                    vaultPhaseTimer = 0;
                    // ★ 修复(2.0.107)：保底竖井记忆（密室内部恢复也尝试按玩家列重建竖井，已恢复的合法竖井不覆盖）。
                    // ★ 2.0.118：竖井坐标已由 boot 统一处理（恢复/真竖井重建，绝不写盘污染记忆），此处不再按当前列伪造。

                    if (phase != Phase.DESCEND_VERTICAL) phase = Phase.VAULT_RUN;
                    chamberWorked = false; // 复位「是否真正处理过密室」标记
                    phaseTimer = 0;
                    sendChat("§a[fuyi] 恢复进度：你在密室 #" + (chamberIndex + 1)
                            + " 内部，重新扫描并继续清理宝库（不返回地表）。");
                    return;
                }
            }
            // 否则继续前往当前密室（可能在地表/远处）：从向上挖掘阶段恢复。
            phase = Phase.DIG_UP;
            phaseTimer = 0;
            sendChat("§e[fuyi] 恢复进度：继续前往密室 #" + (chamberIndex + 1)
                    + "（已访问 " + visited.size() + " 个密室）。");
            return;
        }

        // —— 全新开始（首次 / 上一批已耗尽 / 跨重启）：从当前位置就近取最近 10 个密室，
        //    【保留全部记忆】（已访问/已开宝库/已挖蜡烛不清除），就近探索，绝不飞回远处旧密室。 ——
        this.chambers = nearestNow.isEmpty() ? null : new ArrayList<>(nearestNow);
        this.chamberIndex = 0;
        this.phase = Phase.SELECT;
        this.phaseTimer = 0;
        // 全新开始时也支持「就地发现蜡烛直接清理」（首次 start 就站在密室里）。
        if (p0 != null) {
            List<TreasureTarget> near = scanForMode(EARLY_SCAN_RADIUS);
            boolean overOcean = ChamberFinder.isPlayerInOcean(bootClient);
            int startSurfY2 = surfaceYAt(bootClient, p0.getBlockX(), p0.getBlockZ());
            if (!near.isEmpty() && !overOcean && p0.getY() < startSurfY2 - 3) {
                if (mode == Mode.SPAWNER) {
                    // ★ 2.1.0 密室清图：开局就在密室里 → 直接开清。
                    chambers = null;
                    chamberIndex = 0;
                    currentTargetX = p0.getBlockX();
                    currentTargetZ = p0.getBlockZ();
                    chamberWorked = false;
                    enterSpawnerRun(bootClient, near);
                    return;
                }
                targets.clear();
                for (TreasureTarget t : near) {
                    considerCandle(bootClient, t);
                }
                active = null;
                scanTimer = SCAN_INTERVAL;
                vaultPhaseTimer = 0;
                chambers = null;
                chamberIndex = 0;
                currentTargetX = p0.getBlockX();
                currentTargetZ = p0.getBlockZ();
                // ★ 修复(2.0.107)：保底竖井记忆——仅地下才走此捷径；已恢复的合法竖井不覆盖。
                // ★ 2.0.118：竖井坐标已由 boot 统一处理（恢复/真竖井重建，绝不写盘污染记忆），此处不再按当前列伪造。

                if (phase != Phase.DESCEND_VERTICAL) phase = Phase.VAULT_RUN;
                chamberWorked = false; // 复位「是否真正处理过密室」标记
                sendChat("§a[fuyi] 开始检测即在范围内发现 " + near.size()
                        + " 个陶瓦标记，直接寻路处理（不再上到地标）。");
                return;
            }
            // 即便扫描没扫到陶瓦（区块尚未加载到密室深度、或身处无陶瓦的走廊），
            // 只要玩家已明显处于地表以下，就判定「身处/正进入密室」，直接进 VAULT_RUN，
            // 由 stepVaultPhase 周期 rescan 就地找到宝库，绝不再先往上挖到地表再飞回。
            int startSurfY = surfaceYAt(bootClient, p0.getBlockX(), p0.getBlockZ());
            if (!overOcean && p0.getY() < startSurfY - 3) {
                List<TreasureTarget> nearCh = scanForMode(EARLY_SCAN_RADIUS);
                if (mode == Mode.SPAWNER) {
                    // ★ 2.1.0 密室清图：开局就在地表以下 → 直接按刷怪笼开始清图。
                    chambers = null;
                    chamberIndex = 0;
                    currentTargetX = p0.getBlockX();
                    currentTargetZ = p0.getBlockZ();
                    chamberWorked = false;
                    if (!nearCh.isEmpty()) {
                        enterSpawnerRun(bootClient, nearCh);
                        return;
                    }
                    sendChat("§e[fuyi] 开始检测（密室清图）：你已在地表以下（y=" + (int) p0.getY() + " < 地表 "
                            + startSurfY + "），但附近暂未扫到试炼刷怪笼 → 先向上挖回地表，按正常流程找密室。");
                    phase = Phase.DIG_UP;
                    phaseTimer = 0;
                    return;
                }
                targets.clear();
                for (TreasureTarget t : nearCh) {
                    considerCandle(bootClient, t);
                }
                active = null;
                currentGoal = null;
                scanTimer = SCAN_INTERVAL;
                vaultPhaseTimer = 0;
                chambers = null;
                chamberIndex = 0;
                currentTargetX = p0.getBlockX();
                currentTargetZ = p0.getBlockZ();
                // ★ 修复(2.0.107)：保底竖井记忆（同上）。
                // ★ 2.0.118：竖井坐标已由 boot 统一处理（恢复/真竖井重建，绝不写盘污染记忆），此处不再按当前列伪造。

                if (phase != Phase.DESCEND_VERTICAL) phase = Phase.VAULT_RUN;
                chamberWorked = false;
                sendChat("§a[fuyi] 开始检测：你已在地表以下（y=" + (int) p0.getY() + " < 地表 "
                        + startSurfY + "），判定身处密室，直接开始寻路清理宝库（不挖到地表）。");
                return;
            }
            if (!near.isEmpty() && overOcean) {
                sendChat("§e[fuyi] 范围内虽发现 " + near.size() + " 个陶瓦标记，但你位于海洋群系上方，"
                        + "不走直飞捷径（避免落水后飞不走），改走正常流程（海洋密室将被过滤，飞往陆地密室）。");
            }
        }
        sendChat("§a[fuyi] 已开始（就近探索，保留全部记忆）。密室扫描半径=" + vaultScanRadius()
                + "。种子=" + (getSeed() == 0 ? "未设置（可用 /fuyi seed <种子> 校准，会记忆到本存档/服务器）" : getSeed())
                + "  已访问密室=" + visited.size() + "、已开宝库=" + openedVaults.size() + "、已挖蜡烛=" + doneCandles.size());
        System.out.println("[fuyi-mod] started.");
    }

    public void stop() {
        stop(null);
    }

    public void stop(String reason) {
        this.running = false;
        this.phase = Phase.DONE;
        this.clearingToGround = false; // 复位落点闸门（req1）
        resetTakeoffRunwayState();     // ★ 2.0.310：复位整套起飞判线状态（空旷起飞点/无位移计数/疏通预算）
        // ★ 2.0.315（用户要求）「关闭功能后取消背包白名单」：只清 ③ sessionCarryKeep。
        //   ⚠ 绝不触碰 ① HARDCODED_KEEP / ② userKeepItems —— 这样「开功能时包里有附魔金苹果、关掉再开」
        //   附魔金苹果依旧由 ① 保护，绝不会因为本集合被清空而被当垃圾丢掉。
        int carryCount = sessionCarryKeep.size();
        sessionCarryKeep.clear();
        // ★ 2026-09-23：关闭功能时丢弃「补给快照」（不强行复原——用户手动停时以现场为准）。
        supplyInvSnapshotTaken = false;
        supplySnapshotSelected = -1;
        supplyPack.setBaseline(java.util.Set.of());
        this.active = null;
        this.retreating = false;
        this.detourGoal = null;
        this.detourPath.clear();
        this.detourForce = false;
        this.currentGoal = null;
        // 复原被暂停的 AutoTotem，避免退出后一直关着。
        if (autoTotemPaused) { setModulePaused(false); autoTotemPaused = false; }
        // 重置宝库开关声音状态。
        vaultStayActive = false; vaultStayTimer = 0; vaultStayMaxTimer = 0;
        awaitingVaultOpenSound = false; vaultOpenSoundWait = 0;
        // ★ 2.1.0：清图状态复位 + 把 Baritone 的刷怪笼规避恢复成自动宝库的默认值（别把设置留在关闭态）
        spawnerTargets.clear();
        spawnerIndex = 0;
        spawnerCurrent = null;
        spawnerStage = 0;
        spawnerStageTimer = 0;
        spawnerOminousOk = false;
        spawnerDetectSeen = false;
        spawnerTimeoutTicks = 0;
        if (omenDrinking) {
            ClientPlayerEntity op = MinecraftClient.getInstance().player;
            // ★2.6.172：走所有权锁（只放自己那一份），绝不误放别人按着的键
            if (op != null) fuyi.modid.supply.UseKeyLock.release(OMEN_USE_KEY);
            omenDrinking = false;
            omenDrinkFromScreen = -1;
        }
        if (mode == Mode.SPAWNER) BaritoneBridge.setTrialSpawnerAvoidance(true);
        flight.releaseKeys(MinecraftClient.getInstance());
        releaseMoveKeys(MinecraftClient.getInstance());
        cancelPathing();
        sendChat(reason != null ? "§c[fuyi] " + reason + "。" : "§c[fuyi] 已停止。");
        if (carryCount > 0) {
            sendChat("§7[fuyi] 已取消本次会话的背包白名单（" + carryCount
                    + " 种开局携带物品；写死白名单与 /fuyi keep 白名单不受影响）。");
        } else {
            sendChat("§7[fuyi] 已取消本次会话的背包白名单（写死白名单与 /fuyi keep 白名单不受影响）。");
        }
        System.out.println("[fuyi-mod] stopped.");
        AutoVaultLogFile.closeGlobal(); // 关闭执行日志文件并落盘
    }

    /** 玩家死亡：立即停止，且不在复活后自动继续（需手动 /fuyi start 重启）。 */
    private void onPlayerDeath() {
        if (!running) {
            return;
        }
        stop("玩家死亡，已停止（不会自动继续，请用 /fuyi start 手动重启）");
    }

    public void setRadius(int r) {
        this.scanRadius = Math.max(4, Math.min(96, r));
        sendChat("§e[fuyi] 探测半径已设为 " + scanRadius);
    }

    /** 执行日志开关：开启后把每一条执行轨迹写入文件；运行中开启会立即建文件。 */
    public void setAvTraceLog(boolean b) {
        this.avTraceLog = b;
        if (b && running && AutoVaultLogFile.get() == null) {
            AutoVaultLogFile.open();
        }
    }

    /** 开关刷怪笼规避：开启后靠近试炼刷怪笼的蜡烛被排除、地面阶段绕行；关闭后不避开。 */
    public void setAvoidSpawners(boolean b) {
        this.avoidSpawners = b;
        sendChat("§e[fuyi] 刷怪笼规避已" + (b ? "开启" : "关闭") + "（关闭后将清掉所有靠近刷怪笼的蜡烛、地面不再绕行）。");
    }

    public boolean isAvoidingSpawners() {
        return avoidSpawners;
    }

    /** 开关地面阶段自动还手：清理密室时自动攻击靠近的敌对生物。 */
    public void setKillMobs(boolean b) {
        this.killMobs = b;
        sendChat("§e[fuyi] 自动杀怪已" + (b ? "开启" : "关闭"));
    }

    public boolean isKillMobs() {
        return killMobs;
    }

    // ------------------------------------------------------------------ 必须携带物品配置
    /** 校验背包（含装备/副手槽）是否携带全部必带物品且数量足够，返回缺失条目。 */
    public List<RequiredStore.Entry> missingRequiredItems(ClientPlayerEntity p) {
        List<RequiredStore.Entry> missing = new ArrayList<>();
        if (RequiredStore.isEmpty() || p == null) {
            return missing;
        }
        var inv = p.getInventory();
        for (RequiredStore.Entry e : RequiredStore.getItems()) {
            int have = 0;
            for (int i = 0; i < inv.size(); i++) {
                ItemStack s = inv.getStack(i);
                if (!s.isEmpty() && s.getItem() == e.item) {
                    have += s.getCount();
                }
            }
            if (have < e.count) {
                missing.add(e);
            }
        }
        return missing;
    }

    /** 添加一个必须携带的物品（已存在则取较大数量）。 */
    public void addRequiredItem(Item item, int count) {
        RequiredStore.add(item, count);
        sendChat("§e[fuyi] 已添加必须携带物品："
                + Registries.ITEM.getId(item) + " x" + Math.max(1, count));
    }

    /** 移除一个必须携带的物品。 */
    public void removeRequiredItem(Item item) {
        if (RequiredStore.remove(item)) {
            sendChat("§e[fuyi] 已移除必须携带物品：" + Registries.ITEM.getId(item));
        } else {
            sendChat("§7[fuyi] 必须携带物品列表中不存在：" + Registries.ITEM.getId(item));
        }
    }

    /** 清空必须携带物品列表。 */
    public void clearRequiredItems() {
        RequiredStore.clear();
        sendChat("§e[fuyi] 已清空必须携带物品列表。");
    }

    /** 列出当前必须携带物品。 */
    public void listRequiredItems() {
        List<RequiredStore.Entry> list = RequiredStore.getItems();
        if (list.isEmpty()) {
            sendChat("§b[fuyi] 必须携带物品列表为空（start 不校验）。");
            return;
        }
        StringBuilder sb = new StringBuilder("§b[fuyi] 必须携带物品（" + list.size() + " 项）：");
        for (RequiredStore.Entry e : list) {
            sb.append("\n  - ").append(Registries.ITEM.getId(e.item)).append(" x").append(e.count);
        }
        sendChat(sb.toString());
    }

    public void setSeed(long s) {
        this.seed = s;
        // 记忆到当前存档/服务器，下次进入无需重输
        SeedStore.setSeed(MinecraftClient.getInstance(), s);
        sendChat("§e[fuyi] 已记录世界种子 " + s + "（已记忆到当前存档/服务器，下次无需重输）。");
    }

    public long getSeed() {
        // 当前会话若已设置则优先；否则自动读取已记忆的种子
        return seed != 0 ? seed : SeedStore.getSeed(MinecraftClient.getInstance());
    }

    public boolean isRunning() {
        return running;
    }

    /**
     * 玩家当前是否能够正常行动（移动/破坏/交互）。
     * 以下情况视为「不能行动」，应冻结状态机、绝不可误判为「无法到达目标」：
     *  - 任意界面打开（背包/聊天/设置/暂停菜单等）：输入被界面接管，玩家无法行动；
     *  - 游戏暂停（单人暂停菜单，世界冻结）；
     *  - 旁观模式（即「灵魂出窍」：无法破坏/交互，且常因调试或误切模式触发）；
     *  - 睡觉中（无法行动）。
     * 注：死亡由 {@link #tick()} 中专门的死亡检测先行处理，不在此判断。
     */
    private boolean canAct(MinecraftClient client) {
        if (client.currentScreen != null) {
            return false; // 任意界面打开 → 玩家无法行动
        }
        if (client.isPaused()) {
            return false; // 游戏暂停
        }
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return false;
        }
        if (p.isSpectator()) {
            return false; // 旁观模式（灵魂出窍）：无法破坏/交互
        }
        if (p.isSleeping()) {
            return false; // 睡觉中无法行动
        }
        return true;
    }

    public void status() {
        int pending = 0, done = 0, skipped = 0;
        for (TreasureTarget t : targets.values()) {
            switch (t.getState()) {
                case PENDING, PATHING, INTERACTING -> pending++;
                case DONE -> done++;
                case SKIPPED -> skipped++;
            }
        }
        int remaining = chambers == null ? 0 : Math.max(0, chambers.size() - chamberIndex);
        sendChat("§b[fuyi] 阶段=" + phaseName() + " 运行中=" + running
                + " 本批剩余密室=" + remaining + " 已访问=" + visited.size()
                + " 已开宝库=" + openedVaults.size() + " 已挖蜡烛=" + doneCandles.size()
                + " 当前蜡烛待处理=" + pending + " 刷怪笼规避=" + (avoidSpawners ? "开" : "关")
                + " 必须携带=" + (RequiredStore.isEmpty() ? "无" : RequiredStore.getItems().size() + "项")
                + " 种子=" + (getSeed() == 0 ? "未设置" : getSeed())
                + (SeedStore.hasSeed(MinecraftClient.getInstance()) ? "(已记忆)" : ""));
        // ★ 2.0.315 / 2026-09-23：四条白名单分开回显，便于核对（背包白名单只在本次会话有效）
        sendChat("§b[fuyi] 白名单：写死战利品=" + HARDCODED_KEEP.size() + " 种、指令追加="
                + (userKeepItems.isEmpty() ? "0 种（/fuyi keep <id> 可加）" : userKeepItems.size() + " 种")
                + "、本次会话背包快照=" + sessionCarryKeep.size() + " 种"
                + (sessionCarryKeep.isEmpty() ? "（空：未开启功能或已关闭）" : "：" + sessionKeepListText()));
        sendChat("§b[fuyi] 白名单（GUI 自选）：" + guiKeepItems.size() + " 种"
                + (guiKeepItems.isEmpty() ? "（空：未在「保留物品白名单」里勾选任何物品）" : "：" + guiKeepListText()));
        sendChat("§b[fuyi] 保留食物（GUI 自选）：" + keepFoodSnapshot().size() + " 种"
                + (keepFoodListEmpty() ? "（空：所有食物一律保留）" : "：" + itemSetText(keepFoodSnapshot())));
    }

    /** 清空进度记忆（已访问密室/已开宝库/已挖蜡烛）并复位批次，下次 start 重新开始。 */
    public void resetProgress() {
        ProgressStore.clearAll(MinecraftClient.getInstance());
        visited.clear();
        openedVaults.clear();
        doneCandles.clear();
        chambers = null;
        chamberIndex = 0;
        targets.clear();
        active = null;
        supplyRelocate = null;
        supplyRelocateTries = 0;
        sendChat("§e[fuyi] 已清空进度记忆（已探索的密室/宝库/蜡烛）。下次 start 将重新开始。");
    }

    // ------------------------------------------------------------------ tick
    /** 需求2：暂停/继续热键。暂停期间整个自动宝库流程冻结（不推进阶段、不破块/交互/移动），
     *  但玩家的手动调试热键（其它 Meteor 模块）照常执行、互不干扰；再次按下即从原状态无缝继续。 */
    public void togglePause() {
        if (!running) {
            return;
        }
        paused = !paused;
        if (paused) {
            // ★ 真正冻结的关键：releaseMoveKeys 只释放玩家自身的 options 移动键，对 Baritone 无效——
            //   Baritone 用独立输入机制驱动玩家移动，必须 cancel 才能停住被它带着走的玩家。
            //   故在「切换为暂停」的瞬间取消 Baritone 寻路（含挖掘进程）并释放鞘翅按键。
            //   仅在切换瞬间取消一次：暂停期间 runner 不重新下发路径，玩家不会被再次带着走；
            //   且不每 tick 取消，以免干扰用户手动调试（如手动 Baritone/走动）。
            cancelPathing();
            MinecraftClient c = MinecraftClient.getInstance();
            releaseMoveKeys(c);
            if (flight != null) {
                flight.releaseKeys(c);
            }
        }
        sendChat(paused
                ? "§e[fuyi] 自动宝库已暂停（已停止寻路/移动；暂停期间手动调试不受影响，再按一次继续）。"
                : "§a[fuyi] 自动宝库已继续。");
    }

    // ★ 2.0.125：从磁盘恢复竖井状态。延迟到首 tick 调用（onActivate 时 player.getY() 未同步会误判地表）。
    //   逻辑与原 boot 内恢复段一致，仅改用 client.player 当前坐标判 underground；并额外打印 playerY/surfY 便于排查 race。
    private void restoreShaftFromDisk(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) return;
        // 跨会话恢复竖井状态（铁律 2026-08-13）：只要记着竖井底坐标，无一例外竖井起飞。
        BlockPos savedShaft = ProgressStore.loadShaftPos(client);
        int surfY = surfaceYMinAround(client, p.getBlockX(), p.getBlockZ());
        boolean underground = p.getY() < surfY - 1.0;
        if (!underground) {
            // 地表开功能：★ 2.0.118 不再清残留竖井记忆——中途关闭绝不允许清记忆，记忆跨 stop/start 保留；
            //   本次会正常飞去新密室，降落时由 handleLanding 重设 shaftPos（覆盖旧记忆），无需提前清。
            sendChat("§e[fuyi] 地表开启功能（记忆中的竖井将在降落新密室时更新）。playerY=" + p.getBlockY() + " surfY=" + surfY);
        } else if (DIG_MODE == AutoVault.DigMode.BARITONE) {
            // ★ 2.0.320（用户明确「模式不匹配」）：男中音模式不使用竖井——下挖是 Baritone 分阶寻路挖穿，
            //   回程也交给 Baritone 的 DIG_UP 直接挖到地表（不做竖井起飞那套）。故这里不恢复竖井记忆。
            this.shaftPos = null;
            this.cameDownViaShaft = false;
            sendChat("§e[fuyi] 男中音模式：不使用竖井，密室完成后由 Baritone 直接向上挖到地表。");
        } else if (savedShaft != null) {
            this.shaftPos = savedShaft;
            this.cameDownViaShaft = true;
            sendChat("§e[fuyi] 已恢复上次竖井状态（X=" + savedShaft.getX() + " Z=" + savedShaft.getZ()
                    + "），将沿竖井起飞回地表。playerY=" + p.getBlockY() + " surfY=" + surfY);
        } else {
            // ★ 2.0.118：地下开功能但磁盘无竖井记忆。绝不把「玩家当前列」伪造为竖井写盘
            //   （会污染记忆，导致下次重开恢复错列、RISE_SHAFT 沿假竖井爬升卡死）。
            //   仅在玩家所在列及邻列找到「头顶连续空气直抵地表」的真竖井时，本会话走 RISE_SHAFT
            //   （只设会话字段、不写盘；记忆仍只由 handleLanding 维护）；
            //   找不到则 shaftPos 保持 null，由 doRiseShaft 走 DIG_UP 向上挖回地表。
            BlockPos real = findRealShaftColumn(client, p);
            if (real != null) {
                this.shaftPos = new BlockPos(real.getX(), (int) p.getY(), real.getZ());
                this.cameDownViaShaft = true;
                sendChat("§e[fuyi] 未发现竖井记忆，但你在地下且附近有通地表的竖井，将沿其起飞回地表（不写盘）。playerY=" + p.getBlockY() + " surfY=" + surfY);
            } else {
                this.shaftPos = null;
                sendChat("§e[fuyi] 地下开功能但无竖井记忆、附近也无通地表的竖井，将向上挖掘回地表。playerY=" + p.getBlockY() + " surfY=" + surfY);
            }
        }
        this.descendCol = null; // 复位下挖列（每次落地由 handleLanding 重新选定）
        this.descendKnownTargets.clear(); // ★ 2026-09-23：全新开始，清掉上一轮的"已锁定目标"清单
    }

    public void tick() {
        if (!running) {
            return;
        }
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.world == null) {
            return;
        }
        // ★ 2.0.125：首 tick 恢复竖井记忆（此刻 player.getY() 已同步到服务器真实坐标，避免 onActivate 坐标 race 误判地表）。
        if (this.bootShaftRestorePending) {
            restoreShaftFromDisk(client);
            this.bootShaftRestorePending = false;
        }
        // —— 执行日志心跳：每 tick 把当前阶段 + 玩家坐标 + 滑翔/降落/着地状态写入文件，
        //    构成完整执行轨迹（尤其用于排查「降落到 #1 又以 #1 起飞」这类循环）。仅 avTraceLog 时输出。 ——
        avLogTick++;
        if (avTraceLog && AutoVaultLogFile.get() != null && client.player != null) {
            ClientPlayerEntity tp = client.player;
            double hb = Math.hypot(tp.getX() - currentTargetX, tp.getZ() - currentTargetZ);
            boolean gl = DV.of(McApi.class).isGliding(tp);
            boolean lnd = flight != null && flight.isLandingNow();
            AutoVaultLogFile.log(String.format(
                "[tick] phase=%s t=%d pos=(%.1f,%.1f,%.1f) glide=%b landing=%b onGround=%b horiz=%.1f",
                phaseName(), avLogTick, tp.getX(), tp.getY(), tp.getZ(), gl, lnd, tp.isOnGround(), hb));
        }
        // ★ 2.0.316：背包白名单补扫（首次为空说明客户端背包尚未同步；前 60 tick 内每 tick 重试一次）。
        if (sessionCarryScanPending && client.player != null) {
            sessionCarryScanTicks++;
            var inv = client.player.getInventory();
            for (int i = 0; i < inv.size(); i++) {
                ItemStack s = inv.getStack(i);
                if (!s.isEmpty()) {
                    sessionCarryKeep.add(s.getItem());
                }
            }
            if (!sessionCarryKeep.isEmpty()) {
                sessionCarryScanPending = false;
                sendChat("§a[fuyi] 背包白名单补扫完成：" + sessionCarryKeep.size() + " 种物品（"
                        + sessionKeepListText() + "）");
            } else if (sessionCarryScanTicks > 60) {
                sessionCarryScanPending = false;
                sendChat("§e[fuyi] 背包白名单补扫 3 秒仍为空（确认是空背包？）——按空处理。");
            }
        }
        // 死亡检测：玩家死亡（生命值归零）时立即停止，绝不自动继续（复活后需手动 /fuyi start）。
        ClientPlayerEntity pp = client.player;
        if (pp.isDead() || pp.getHealth() <= 0.0f) {
            onPlayerDeath();
            return;
        }
        // —— 风弹防御（最高优先级）：改编自 RustElytraClient 的自动击飞烈焰弹（RSTFireballProtect）。
        //    目标换成风弹（BREEZE_WIND_CHARGE / WIND_CHARGE）；一旦附近有风弹，本 tick 直接 return，
        //    抢占所有相位/战斗/补给/飞行逻辑，确保先击飞风弹再谈其它。见 WindChargeDefense.defend。
        //    注意：必须放在死亡检测之后（死亡无行动意义），但放在看门狗/冻结守卫/所有相位分发之前，
        //    使其成为活着时的最高优先级。
        if (WindChargeDefense.defend(client)) {
            return;
        }
        // —— 暂停热键闸门（需求2）：暂停期间整个自动宝库流程冻结——不推进任何阶段、不破块/交互/移动，
        //    但仍保留风弹防御（上方已处理）。玩家的手动调试热键是独立 Meteor 模块、直接作用于玩家，
        //    不受本 runner 提前 return 的影响，故「调试照常执行且不干扰暂停中的流程」。
        //    同时暂停期间不累积界面看门狗计数，避免恢复/暂停时误关正在使用的容器屏。
        if (paused) {
            // 已暂停：不推进任何阶段、不破块/交互/移动（风弹防御已在上方处理）。
            // Baritone 已在 togglePause 切换瞬间取消，暂停期间 runner 不重新下发路径，玩家不会被再次带着走；
            // 也「不」每 tick 强制释放玩家按键，以免覆盖用户在暂停期间的手动调试输入（走动/其它模块）。
            // 仅重置界面看门狗计数，避免暂停时误关用户正在查看/使用的容器屏。
            openScreenTicks = 0;
            return;
        }
        // —— 全局界面超时看门狗（用户要求：所有界面都加超时关闭）：任何「容器界面」
        //    （末影箱/箱子/潜影盒/桶，即 GenericContainer / ShulkerBox 屏）连续开启超过阈值，
        //    无论由哪个子系统（补给/交易/开箱）打开、当前处于什么阶段，一律 ESC 式强制关屏，
        //    绝不永久卡屏。放在冻结守卫之前，使其即使在「界面打开导致冻结」时也能生效。
        //    背包物品栏(playerScreenHandler)与村民交易屏(Merchant)不在此列——前者是玩家自己的背包、
        //    后者是正常交易流程，强制关闭会误伤；只关会卡死的容器界面。
        ScreenHandler cur = client.player.currentScreenHandler;
        if (cur != null && cur != client.player.playerScreenHandler
                && (cur instanceof GenericContainerScreenHandler || cur instanceof ShulkerBoxScreenHandler)) {
            if (++openScreenTicks > SCREEN_WATCHDOG_TICKS) {
                sendChat("§e[fuyi] 容器界面开启超时（" + SCREEN_WATCHDOG_TICKS
                        + " tick），全局强制关闭以继续。");
                if (client.player.currentScreenHandler != client.player.playerScreenHandler) {
                    client.player.closeHandledScreen();
                }
                if (client.currentScreen != null) {
                    client.setScreen(null);
                }
                openScreenTicks = 0;
            }
        } else {
            openScreenTicks = 0;
        }
        // —— 冻结守卫：玩家暂时无法行动（打开任意界面/暂停/旁观模式/睡觉）时，整个状态机冻结。
        //    否则：界面打开时 Minecraft 把输入交给界面、玩家「不能行动」，但我们的 tick 仍在跑，
        //    Baritone 因玩家无法移动而不再寻路(isPathing=false)，noPathTicks 持续累加 → 60 tick 后误判
        //    「真无路」转手动挖、3 次重试后直接 SKIP 蜡烛 —— 表现为「该去的两支蜡烛被误判无法到达、没处理」。
        //    冻结期间不推进任何计时器、不重发寻路、不破块、绝不误判「无法到达」而跳过蜡烛；
        //    等玩家关闭界面/恢复行动后从原状态无缝继续（Baritone 目标仍保留，恢复后立即续跑）。
        if (!canAct(client) && !(client.currentScreen instanceof InventoryScreen)
                && phase != Phase.SUPPLY_PACK && phase != Phase.SUPPLY_RELOCATE
                && phase != Phase.SUPPLY_PLACE_EC
                && phase != Phase.SUPPLY_DROP && phase != Phase.SUPPLY_AWAY
                && phase != Phase.SUPPLY_DISCARD && phase != Phase.SUPPLY_RETURN
                && phase != Phase.SUPPLY_RECOVER_EC) {
            releaseMoveKeys(client); // 暂停期间松开前进/跳跃键，恢复时各阶段会重新设置
            return;
        }
        // 注：SUPPLY_PACK / SUPPLY_RELOCATE 阶段【不能】被 canAct 冻结——因为本模组自己是靠
        // 打开容器屏幕（末影箱/潜影盒）来补给的，屏幕一旦打开 client.currentScreen 即非 null、
        // canAct 返回 false；若在此冻结，则 doSupplyPack 不再被 tick → ContainerAccess 永远停在被
        // 打开的屏幕（ACTIVE 阶段无法操作也无法关闭）→ 末影箱一直开屏、玩家卡死。故补给阶段允许在
        // 自身容器屏幕打开时继续 tick（由 ContainerAccess 操作槽位并最终关闭屏幕）。
        // 地面阶段常驻「自动还手」：清理密室时自动攻击靠近的敌对生物（风爆怪等）。
        // 不抢占移动、不抢换武器，与刷怪笼规避/挖蜡烛完全共存（Grim 服安全）。
        // 优先级协调（用户指定：自动吃 > 杀戮光环 > 挖掘）：进食时不动冲突模块；挖掘阶段不再暂停 KillAura；
        // 挖掘让位由 shouldYieldMining() 在各挖掘阶段判定（杀戮光环锁定目标时本 tick 不挖）。
        updateCombatModulePause();
        if (killMobs && phase != Phase.TAKEOFF && phase != Phase.FLY && phase != Phase.SUPPLY_CLEAR) {
            tickCombatOverlay(client);
        }
        // 刷怪笼声音驱动的清怪模式：在战斗相关阶段接管（进入/退出 KILL）。必须在 phase switch 之前判断，
        // 这样听到充能声的本 tick 就能从 VAULT_RUN 切入 KILL，而不是等到下 tick。
        updateSoundKill(client);
        // 宝库开关窗口维护 + 开启声音确认超时重试（每 tick 调用）。
        tickVaultSoundWindow();
        // 点1：寻路卡死兜底——「有明确目标但不移动」时挖头顶方块疏通（详见方法注释）。
        brokeThisTick = false; // 每 tick 重置破块互斥锁（见字段注释）
        // ★ 2.0.316：Baritone 长算路硬闸门（治「站着不动几十秒，既不挖也不走」）。
        //   实测：12:52:38→12:53:15 共 37 秒零位移、无任何 pathTo/破块 —— 因为 2.0.311 起「算路中绝不打断」，
        //   而 Baritone 单次 A* 没有时间上限。这里：算路中 + 零位移 连续超过 LONG_CALC_TICKS(5s) → 取消重发；
        //   同一目标最多重发 LONG_CALC_MAX_RETRY 次，之后不再插手（交给各阶段自己的超时逻辑）。
        //   ★ 2.0.322（用户报「都起飞了还在计算可达超时、还在计算路径」）：起飞/滑翔阶段（TAKEOFF/FLY）
        //     玩家在空中、目标在地面，Baritone 必然「不可达」→ 这里每 5 秒取消重发一次，日志狂刷
        //     「寻路计算超过 5 秒仍无结果」而毫无意义。空中阶段直接停用这两条地面看门狗。
        final boolean airbornePhase = (phase == Phase.TAKEOFF || phase == Phase.FLY);
        if (!airbornePhase && currentGoal != null && isBaritoneCalculating()) {
            if (longCalcGoal == null || !longCalcGoal.equals(currentGoal)) {
                longCalcGoal = currentGoal;
                longCalcRetries = 0;
                longCalcTicks = 0;
                longCalcLastPos = null;
            }
            boolean moved = longCalcLastPos == null || pp.getLerpedPos(1.0F).distanceTo(longCalcLastPos) > 0.15;
            longCalcLastPos = pp.getLerpedPos(1.0F);
            longCalcTicks = moved ? 0 : longCalcTicks + 1;
            if (longCalcTicks > LONG_CALC_TICKS && longCalcRetries < LONG_CALC_MAX_RETRY) {
                longCalcTicks = 0;
                longCalcRetries++;
                logDeclutter("算路超过 " + (LONG_CALC_TICKS / 20) + " 秒无结果 → 取消重发（第 "
                        + longCalcRetries + "/" + LONG_CALC_MAX_RETRY + " 次）目标 " + currentGoal.toShortString());
                sendChat("§e[fuyi] 寻路计算超过 " + (LONG_CALC_TICKS / 20) + " 秒仍无结果（目标 "
                        + currentGoal.toShortString() + "）→ 取消重算（第 " + longCalcRetries + " 次）。");
                cancelPathing();
                pathTo(client, currentGoal);
            }
        } else {
            longCalcTicks = 0;
            longCalcLastPos = null;
            if (longCalcGoal != null && (currentGoal == null || !longCalcGoal.equals(currentGoal))) {
                longCalcGoal = null;
                longCalcRetries = 0;
            }
        }
        // ★ 2.0.317（日志实证）：治「蠕动式卡死」——玩家以每 10 秒不到 1 格的速度挪动，
        //   足以让所有「零位移」检测器（checkStuckMineHead 的 0.2 格、pathStuck、长算路闸门）全部失效，
        //   于是原地磨 13 秒甚至更久（125134 日志 12:52:38→12:53:15 就是 37 秒）。
        //   这里改用**「离目标的距离有没有变小」**做判据：STALL_PROGRESS_TICKS 内没能更接近
        //   STALL_PROGRESS_MIN 格 → 判卡住：先取消重发（最多 STALL_MAX_RETRY 次），仍无进展就按阶段升级
        //   （VAULT_RUN 的 PATHING → handleUnreachable 走「重规划→手动挖→跳过」既有升级链；
        //    INTERACTING → 放弃该标记前进），绝不再无限原地等。
        // ★ 2.1.1（autovault_20260921_120104 实测根因修复）：这条看门狗把整轮跑废了 ——
        //   日志里 12 分钟出现 120+ 次「久未接近目标 …（当前 0.5 / 4.5 / 6.5 格）→ 取消重算」，
        //   而每次「取消重发」都让 Baritone 从头算路，**升级链（重规划→手动挖→跳过）永远等不到**
        //   （noPathTicks 被反复清零）⇒ 玩家原地站 12 分钟、只开了 3 个宝库、战利品一个没吸。
        //   三个判据错误，逐条修：
        //   ① 目标「Y 自由」（pathTo 退化成 GoalXZ：只要求走到该列、不限 Y）时，用三维距离永远算不出「到位」——
        //      Baritone 早已判达停下，这里却还在要 0.5 格的三维进展 ⇒ 每 4 秒必误判。⇒ 改用**水平距离**。
        //   ② 玩家已经在目标格/目标旁边（≤ 到位容差）时，三维距离有下限，永远「没有进展」⇒ 直接视为到位。
        //   ③ 重试次数被「距离稍微变小一点」反复清零（4.5↔5.7 来回抖）⇒ 永远到不了「升级链」。
        //      改为**单调计数**：只有换目标、或真正接近（比最好成绩再近 3 格）才清零；
        //      升级后加 15 秒静默期，把控制权彻底让给升级链（重规划→手动挖墙→跳过）。
        if (!airbornePhase && currentGoal != null) {
            if (stallGoal == null || !stallGoal.equals(currentGoal)) {
                stallGoal = currentGoal;
                stallTicks = 0;
                stallRetries = 0;
                stallBestDist = Double.MAX_VALUE;
                stallGiveUpUntil = 0;
            }
            Vec3d ppos = pp.getLerpedPos(1.0F);
            double dist = ppos.distanceTo(Vec3d.ofCenter(currentGoal));
            double horiz = Math.hypot(ppos.x - (currentGoal.getX() + 0.5), ppos.z - (currentGoal.getZ() + 0.5));
            // ① Y 自由目标只看水平距离；② 已到位（含不可站立目标的贴脸情形）直接让位
            double effDist = currentGoalAnyY ? horiz : dist;
            boolean phantomGoal = isForbiddenPathGoal(client, currentGoal) || currentGoalAnyY;
            boolean arrivedNear = effDist <= STALL_ARRIVE_R
                    || (phantomGoal && effDist <= WORK_REACH_NEAR);
            boolean giveUpQuiet = stallGiveUpUntil > 0 && avLogTick < stallGiveUpUntil;
            if (arrivedNear || giveUpQuiet) {
                stallTicks = 0;
                stallBestDist = Math.min(stallBestDist, effDist);
                // 注意：这里**不**清 stallRetries —— 反复「到位→离开→再到位」不应重置重试预算
            } else if (effDist < stallBestDist - STALL_PROGRESS_MIN) {
                // 有进展：只有「实质接近」（比历史最好成绩再近 3 格）才清空重试预算，防止抖动清零
                if (effDist < stallBestDist - STALL_RETRY_RESET_DIST) stallRetries = 0;
                stallBestDist = effDist;
                stallTicks = 0;
            } else {
                stallTicks++;
            }
            if (stallTicks > STALL_PROGRESS_TICKS) {
                stallTicks = 0;
                stallBestDist = effDist; // 重新基准，避免立刻重复触发
                if (stallRetries < STALL_MAX_RETRY) {
                    stallRetries++;
                    logDeclutter("卡住：久未接近目标 " + currentGoal.toShortString() + "（当前 " + String.format("%.1f", effDist)
                            + " 格" + (currentGoalAnyY ? "/水平" : "") + "）→ 取消重发（第 " + stallRetries + "/" + STALL_MAX_RETRY + " 次）");
                    sendChat("§e[fuyi] 久未接近目标 " + currentGoal.toShortString() + "（" + String.format("%.1f", effDist)
                            + " 格）→ 取消重算（第 " + stallRetries + " 次）。");
                    cancelPathing();
                    pathTo(client, currentGoal);
                } else {
                    stallRetries = 0;
                    // ★ 2.1.1 关键：升级之后必须**闭嘴一段时间**，否则每 4 秒又 cancel+重发，
                    //   升级链（handleUnreachable → manualDigging 手动挖墙 → SKIP）永远没机会执行。
                    stallGiveUpUntil = avLogTick + STALL_GIVEUP_QUIET_TICKS;
                    cancelPathing();
                    if (phase == Phase.VAULT_RUN && active != null) {
                        if (active.getState() == TreasureTarget.State.PATHING) {
                            logDeclutter("卡住：多次重发仍无法接近 → 交给升级链（重规划→手动挖→跳过），静默 "
                                    + (STALL_GIVEUP_QUIET_TICKS / 20) + " 秒");
                            handleUnreachable(client, active.getRedCandlePos());
                        } else {
                            sendChat("§e[fuyi] 长时间无法靠近目标 " + currentGoal.toShortString()
                                    + "（可能被宝库/墙隔开且无路）→ 放弃该标记，前往下一个。");
                            logDeclutter("卡住：INTERACTING 也到不了 → 标记 SKIPPED 前进");
                            active.setState(TreasureTarget.State.SKIPPED);
                            active = null;
                        }
                    } else {
                        logDeclutter("卡住：非 VAULT_RUN/无活动目标 → 仅取消寻路，交给本阶段超时逻辑");
                    }
                }
            }
        } else {
            stallGoal = null;
            stallTicks = 0;
            stallRetries = 0;
            stallBestDist = Double.MAX_VALUE;
            stallGiveUpUntil = 0;
        }
        // 降落后背包脉冲：倒计时约 2 秒（40 tick）后关闭背包界面（用户要求：降落时打开背包 UI 两秒再关，而非一直开着）。
        // 蜡烛组开始挖时会把本计时清零，避免其倒计时误关蜡烛组打开的背包。
        if (landBackpackTicks > 0) {
            landBackpackTicks--;
            if (landBackpackTicks == 0 && client.currentScreen instanceof InventoryScreen) {
                closeBackpack(client);
            }
        }
        // 寻路卡死兜底（挖头疏通）：进食最高优先——自动吃时完全跳过本兜底破块，避免与 AutoEat 抢主手（req4）。
        if (!SlotUtil.isEating(pp)) {
            checkStuckMineHead(client, pp);
        }
        // 需求：地面阶段检测到红色釉陶瓦（试炼密室标记）→ 将鞘翅换成胸甲获得防护（Grim 合规发包换装）。
        ensureChestplateOnTerracotta(client);
        // 阶段开始打印：仅在阶段切换时打印一条（避免运行期刷屏）
        if (phase != announcedPhase) {
            announcedPhase = phase;
            sendChat("§a[fuyi] ▶ 进入阶段：" + phaseName());
        }
        // 周期性背包整理（★ 2.0.313 用户要求1：每隔 DROP_INTERVAL_SECONDS(默认 3) 秒丢一次垃圾）。
        // 与旧实现的三点不同：
        //   ① 间隔 120 tick(6s) → 默认 60 tick(3s)（GUI「丢垃圾间隔(秒)」可调）；
        //   ② 不再把 VAULT_RUN 排除在外——密室清理阶段才是垃圾主要来源，排除它等于永远不丢；
        //   ③ 用 requireStill=false 的「强制丢」：旧写法要求玩家完全静止且 Baritone 空闲，
        //      而机器人几乎一直在走/挖 ⇒ 周期整理 100% 空转（用户实测「垃圾一直没丢」的真因）。
        //      仅在「补给/容器界面」阶段或开着容器屏幕时不动手（见 declutterInventory 内部的屏幕闸门）。
        if (phase != Phase.SUPPLY_PACK && phase != Phase.SUPPLY_DROP
                && phase != Phase.SUPPLY_DISCARD && phase != Phase.SUPPLY_RETURN
                && phase != Phase.SUPPLY_AWAY && phase != Phase.SUPPLY_SELECT
                && phase != Phase.SUPPLY_RELOCATE && phase != Phase.SUPPLY_PLACE_EC
                && phase != Phase.SUPPLY_RECOVER_EC) {
            periodicDeclutterTimer++;
            if (periodicDeclutterTimer >= dropIntervalTicks()) {
                periodicDeclutterTimer = 0;
                declutterInventory(client, false);
            }
        } else {
            periodicDeclutterTimer = 0; // 补给/容器阶段清零，避免回到可整理相位瞬间连发
        }
        // ★ 2.0.117（需求2 修订）：补给流程中玩家扣血 → 中断补给进入清场，清理后继续（见方法）。
        maybeInterruptSupplyOnDamage(client);
        // ★ 2.0.309（用户问题1）：趴下（爬行）状态 → 先恢复站立空间，否则任何寻路/起飞都不成立。
        //   根因：Baritone 的寻路按「站立身高 1.8 格」做碰撞体检查，1 格高的空间（树冠里、自己挖出的矮洞、
        //   被上层树叶压住的落点）一律判不可通行 ⇒ isPathing 恒 false、玩家零位移；玩家趴着也无法张鞘翅。
        //   只在「必须走动/挖掘/起飞」的阶段处理；每 tick 最多破一格（ensureStandSpace 内部走 brokeThisTick 互斥锁），
        //   破块那一 tick 直接 return，避免同一 tick 又去破脚下块/起飞。
        if ((phase == Phase.DIG_UP || phase == Phase.TAKEOFF || phase == Phase.FLY
                || phase == Phase.DESCEND_VERTICAL || phase == Phase.VAULT_RUN
                || phase == Phase.SPAWNER_RUN // ★ 2026-09-23 照搬：清图室内循环与 VAULT_RUN 同级，同样要能恢复站立空间
                || phase == Phase.RISE_SHAFT)
                && ensureStandSpace(client, pp)) {
            return;
        }
        // ★ 2026-09-23（用户要求）：进入补给链的第一个 tick 拍物品栏快照（位置+种类+数量+选中槽），
        //   离开补给链时按快照复原（见 restoreSupplyInvAfterSupply，收尾在 doSupplyOffhand / 补给失败出口）。
        //   第二条分支是「延迟补做」：收尾时若还开着容器屏幕（不能在别人家的 syncId 上点槽位），
        //   复原会推迟，等屏幕关掉后由这里补做，绝不把快照丢掉。
        if (!supplyInvSnapshotTaken && isSupplyPhase(phase)) {
            takeSupplyInvSnapshot(client);
        } else if (supplyInvSnapshotTaken && !isSupplyPhase(phase)) {
            restoreSupplyInvAfterSupply(client);
        }
        switch (phase) {
            case SELECT -> doSelect(client);
            case DIG_UP -> { if (!tickSpawnerAvoidance(client) && !shouldYieldForEating(client)) doDigUp(client); }
            case TAKEOFF -> doTakeoff(client);
            case FLY -> doFly(client);
            case DESCEND_VERTICAL -> {
                if (shouldYieldForEating(client)) return;
                // ★ 2.0.257（用户要求）：挖掘方式可选——BARITONE=男中音分阶寻路挖穿（目标=第一个红陶瓦），
                //   MANUAL=2.0.46 起的手动纯垂直下挖（默认）。
                if (DIG_MODE == AutoVault.DigMode.BARITONE) doDescendBaritone(client);
                else doDescendVertical(client);
            } // 落地后下挖至最高红陶瓦层；下挖不再因杀戮光环让位（DESCEND_CHAMBER 死代码已删除，2.0.107）
            case VAULT_RUN -> {
                if (manualDigging) {
                    if (!shouldYieldMining(client)) doVaultRun(client); // 手动挖兜底时不受刷怪笼规避拦截（蜡烛本身已排除在刷怪笼 14 格外）
                } else if (!tickSpawnerAvoidance(client) && !shouldYieldMining(client)) {
                    doVaultRun(client);
                }
            }
            case KILL -> doKill(client);
            // ★ 2.1.0 密室清图：室内主循环（逐个处理试炼刷怪笼）。刷怪笼规避在此阶段必须让路
            //   （我们的目标就是刷怪笼），故不调用 tickSpawnerAvoidance。
            case SPAWNER_RUN -> { if (!shouldYieldMining(client)) doSpawnerRun(client); }
            case SUPPLY_CLEAR -> doKill(client); // 补给前清场：复用杀怪逻辑，清空后由 endKill 回 SUPPLY_SELECT
            // 清刷怪笼阶段：玩家主动走到刷怪笼旁用镐破拆，【不能】启用刷怪笼规避（否则会被推开永远拆不到）。
            // 沿途由 tickCombatOverlay 顺路补刀兜底。挖掘最低优先：杀戮光环锁定目标时让位。
            case CLEAR_SPAWNERS -> { if (!shouldYieldMining(client)) doClearSpawners(client); }
            // 补给打包是「站在支撑块上静止开箱」的定点操作，绝不可被刷怪笼规避劫持移动，
            // 否则 ContainerAccess 不再被 tick → 末影箱卡在开屏、既不操作也无法关闭。故无条件推进。
            case SUPPLY_PACK -> doSupplyPack(client);
            case SUPPLY_DROP -> doSupplyAway(client); // 跑远→丢弃→返回（复用现有 away/discard/return 链，return 完成后回到 SUPPLY_PACK 继续装盒）
            case SUPPLY_RELOCATE -> doSupplyRelocate(client);
            case SUPPLY_PLACE_EC -> doSupplyPlaceEc(client);
            case SUPPLY_SELECT -> doSupplySelect(client);
            case SUPPLY_AWAY -> doSupplyAway(client);
            case SUPPLY_DISCARD -> doSupplyDiscard(client);
            case SUPPLY_RETURN -> doSupplyReturn(client);
            case SUPPLY_RECOVER_EC -> doSupplyRecoverEc(client);
            case SUPPLY_STASH -> doSupplyStash(client);
            case SUPPLY_OFFHAND -> doSupplyOffhand(client);
            case RISE_SHAFT -> doRiseShaft(client); // 补给完成后沿记忆竖井垂直起飞回地表
            default -> { }
        }
    }

    // ------------------------------------------------------------------ 阶段
    // ================= ★ 2.1.0：模式相关的扫描/判定收口 =================
    // 外层框架（地表全深度扫描 → 定下挖目标层 → 男中音下挖 → 到达进入室内循环）全部按
    // 「一组 TreasureTarget + 最近者」工作，故两种模式只差一个扫描器：
    //   VAULT   → 红带釉陶瓦标记（+最近宝库）
    //   SPAWNER → 试炼刷怪笼
    // 这样「密室清图」与「自动宝库」的外层框架是同一份代码，行为天然一致。

    /** 全深度扫描当前模式的目标（站地表即可探到脚下密室的层位）。 */
    private List<TreasureTarget> scanDeepForMode(int radius) {
        return (mode == Mode.SPAWNER) ? spawnerScanner.scanDeep(radius) : scanner.scanDeep(radius);
    }

    /** 近距离扫描当前模式的目标（±40 格窗口）。 */
    private List<TreasureTarget> scanForMode(int radius) {
        return (mode == Mode.SPAWNER) ? spawnerScanner.scan(radius) : scanner.scan(radius);
    }

    /** 半径内区块是否全部已加载（诚实性检查）。 */
    private boolean areaFullyLoadedForMode(int radius) {
        return (mode == Mode.SPAWNER) ? spawnerScanner.isAreaFullyLoaded(radius) : scanner.isAreaFullyLoaded(radius);
    }

    /** 「脚下这一格就是密室目标方块」——清图模式是试炼刷怪笼，宝库模式是红带釉陶瓦。 */
    private boolean isChamberTargetBlock(BlockState st) {
        if (st == null) return false;
        return (mode == Mode.SPAWNER) ? st.isOf(Blocks.TRIAL_SPAWNER) : st.isOf(Blocks.RED_GLAZED_TERRACOTTA);
    }

    /** 玩家附近的地面是否有未处理的试炼刷怪笼（清图模式专用，供日志/兜底）。 */
    private boolean hasNearbySpawnerTarget(MinecraftClient client, ClientPlayerEntity p, int r) {
        if (client.world == null || p == null) return false;
        BlockPos pp = p.getBlockPos();
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -6; dy <= 6; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (client.world.getBlockState(pp.add(dx, dy, dz)).isOf(Blocks.TRIAL_SPAWNER)) return true;
                }
            }
        }
        return false;
    }

    private void doSelect(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return;
        }
        long useSeed = getSeed();
        // ★ 修正(2.0.41)：SELECT 阶段每帧跑 ChamberFinder.findNearest（全存档搜密室）代价很大，
        //   极端空转时会拖死帧率。仅在「chambers 为空（需重新检索）」或「节流到点」时重算，其余帧复用上次结果。
        if (chambers == null || chambers.isEmpty() || selectThrottle >= SELECT_THROTTLE_INTERVAL) {
            chambers = ChamberFinder.findNearest(client, p.getBlockPos(), NEAREST_COUNT, visited, useSeed);
            selectThrottle = 0;
            // ===== DEBUG (2.0.54) =====
            StringBuilder dbg = new StringBuilder();
            dbg.append("[fuyi-debug] near chambers: player=").append(p.getBlockX()).append(",").append(p.getBlockZ());
            dbg.append(" seed=").append(useSeed).append(" visited=").append(visited.size()).append(" count=");
            dbg.append((chambers == null) ? 0 : chambers.size());
            if (chambers != null) {
                for (int k = 0; k < chambers.size(); k++) {
                    BlockPos c = chambers.get(k);
                    int dx = c.getX() - p.getBlockX();
                    int dz = c.getZ() - p.getBlockZ();
                    int dist = (int) Math.sqrt(dx * dx + dz * dz);
                    dbg.append(" (").append(c.getX()).append(",").append(c.getZ()).append(" d=").append(dist).append(")");
                }
            }
            boolean vHit = false;
            for (BlockPos v : visited) {
                if (Math.abs(v.getX() + 336) <= 128 && Math.abs(v.getZ() - 176) <= 128) { vHit = true; break; }
            }
            boolean inList = false;
            if (chambers != null) {
                for (BlockPos c : chambers) {
                    if (c.getX() == -336 && c.getZ() == 176) { inList = true; break; }
                }
            }
            dbg.append(" | -336_176_in_list=").append(inList).append(" visited_near=").append(vHit);
            sendChat(dbg.toString());
            // ===== END DEBUG =====
        } else {
            selectThrottle++;
        }
        if (chambers.isEmpty()) {
            if (useSeed == 0) {
                sendChat("§c[fuyi] 未找到试炼密室：本存档/服务器尚未记录种子，请用 /fuyi seed <世界种子> 设置（单人可用 /seed 查看）。");
            } else {
                sendChat("§a[fuyi] 附近已无更多试炼密室，结束。");
            }
            stop();
            return;
        }
        chamberIndex = 0;
        // ★ 修复(2.0.36 #1)：若玩家此刻已在地下/密室内部，直接进 VAULT_RUN 继续清理/开宝库，
        //   绝不再无条件 DIG_UP（先挖到地表再飞回）——否则「密室没开完、人却在密室里」会被送去一路挖到地表。
        //   仅当玩家确在地表（y ≥ 地表-3）时才走原 DIG_UP→起飞路径前往下一密室。
        int selSurfY = surfaceYAt(client, p.getBlockX(), p.getBlockZ());
        if (p.getY() < selSurfY - 3) {
            // ★★★ 2026-09-23 照搬修正（用户要求「全面照搬」）：本分支原先整段是**宝库语义**
            //   （scanner.scan / considerCandle / 最后 phase = VAULT_RUN），清图模式下走到这里会直接
            //   跑去开宝库、挖红陶瓦（用户明令禁止）。现按 mode 分流 ——
            //   清图：用清图扫描器重扫试炼刷怪笼 → 就地开始清；扫不到 → 回地表按正常流程重新找密室。
            //   写法与 startInternal 里「开局就在地下」的 SPAWNER 分支完全一致。
            if (mode == Mode.SPAWNER) {
                List<TreasureTarget> nearSp = scanForMode(EARLY_SCAN_RADIUS);
                if (!nearSp.isEmpty()) {
                    chambers = null;
                    chamberIndex = 0;
                    currentTargetX = p.getBlockX();
                    currentTargetZ = p.getBlockZ();
                    chamberWorked = false;
                    enterSpawnerRun(client, nearSp);
                    sendChat("§a[fuyi] 选点（密室清图）：你已在地表以下（y=" + (int) p.getY() + " < 地表 "
                            + selSurfY + "），重扫到 " + spawnerTargets.size() + " 个试炼刷怪笼，就地开始清理（不挖到地表）。");
                    return;
                }
                chambers = ChamberFinder.findNearest(client, p.getBlockPos(), NEAREST_COUNT, visited, useSeed);
                if (chambers.isEmpty()) {
                    if (useSeed == 0) {
                        sendChat("§c[fuyi] 未找到试炼密室：本存档/服务器尚未记录种子，请用 /fuyi seed <世界种子> 设置（单人可用 /seed 查看）。");
                    } else {
                        sendChat("§a[fuyi] 附近已无更多试炼密室，结束。");
                    }
                    stop();
                    return;
                }
                chamberIndex = 0;
                phase = ascendPhase(client); // ★ 男中音→DIG_UP；手动+有竖井→RISE_SHAFT（绝不在清图里进 VAULT_RUN）
                phaseTimer = 0;
                sendChat("§e[fuyi] 选点（密室清图）：你已在地表以下但附近未扫到试炼刷怪笼 → 先回地表，按正常流程找密室。");
                return;
            }
            List<TreasureTarget> near = scanner.scan(EARLY_SCAN_RADIUS);
            targets.clear();
            for (TreasureTarget t : near) {
                considerCandle(client, t);
            }
            // ★ 修正(2.0.41)：若当前地下位置「没有任何可处理(PENDING)的蜡烛」（全部被进度记忆标
            //   完成/排除），说明这里实际没活可干——绝不可原地空转（每帧 findNearest+scan+刷日志拖死帧率），
            //   改为走原 DIG_UP→起飞 回地表，由地表重新探测真正有未开宝库的密室。
            boolean anyPending = false;
            for (TreasureTarget t : targets.values()) {
                if (t.getState() == TreasureTarget.State.PENDING) { anyPending = true; break; }
            }
            if (!anyPending) {
                chambers = ChamberFinder.findNearest(client, p.getBlockPos(), NEAREST_COUNT, visited, useSeed);
                if (chambers.isEmpty()) {
                    if (useSeed == 0) {
                        sendChat("§c[fuyi] 未找到试炼密室：本存档尚未记录种子，请用 /fuyi seed <世界种子> 设置。");
                    } else {
                        sendChat("§a[fuyi] 附近已无更多试炼密室，结束。");
                    }
                    stop();
                    return;
                }
                chamberIndex = 0;
                // 经竖井挖下则沿竖井起飞回地表（用户要求「回到竖井起飞」），否则挖到地表。
                phase = (canRiseViaShaft(client)) ? Phase.RISE_SHAFT : Phase.DIG_UP;
                phaseTimer = 0;
                sendChat("§e[fuyi] 选点：你已在地表以下，但当前位置附近陶瓦均已完成/排除（无未处理宝库），"
                        + "改回地表重新探测有未开宝库的密室。");
                return;
            }
            active = null;
            currentGoal = null;
            scanTimer = SCAN_INTERVAL;
            vaultPhaseTimer = 0;
            chambers = null;
            chamberIndex = 0;
            currentTargetX = p.getBlockX();
            currentTargetZ = p.getBlockZ();
            phase = Phase.VAULT_RUN;
            chamberWorked = false;
            sendChat("§a[fuyi] 选点：你已在地表以下（y=" + (int) p.getY() + " < 地表 " + selSurfY
                    + "），判定身处密室，直接开始清理宝库（不挖到地表）。");
            return;
        }
        phase = Phase.DIG_UP;
        phaseTimer = 0;
        sendChat("§e[fuyi] 已记录 " + chambers.size() + " 个密室，开始（累计已访问 " + visited.size() + "）。");
    }

    private void doDigUp(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return;
        }
        // ★ 2.0.242（用户要求）：上挖到 SUPPLY_AT_Y（默认 y=0）→ 中断男中音，就地补给，完成后再继续上挖。
        if (maybeStartDeferredSupply(client)) return;
        // ★ 2.0.322：上挖途中「补给失败后的复扫」——补给失败出口承诺「途中若发现合适地块将暂停补给」。
        //   竖井回程(RISE_SHAFT)本来就有这段（见 doRiseShaft），男中音走的是 DIG_UP，必须在这里补上，
        //   否则该承诺在男中音模式下是空话（用户实报：上挖到地表也没再补一次）。
        //   仅在地面推进时复扫（不打断挖穿动作），每 SUPPLY_SCAN_INTERVAL tick 一次。
        if (supplyReturning && p.isOnGround() && ++digSupplyScanTimer >= SUPPLY_SCAN_INTERVAL) {
            digSupplyScanTimer = 0;
            java.util.List<BlockPos> reg = findSupplyRegion33(client, p);
            if (!reg.isEmpty()) {
                BlockPos c = null;
                for (BlockPos cc : reg) {
                    if (!SpawnerAvoider.isNearSpawner(client, cc.up(), 10)) { c = cc; break; }
                }
                if (c != null) {
                    supplyReturning = false;
                    cancelPathing();
                    releaseMoveKeys(client);
                    sendChat("§a[fuyi] 上挖途中发现合适 3×3 补给地块（中心 " + c.toShortString()
                            + "），暂停上挖、就地补给。");
                    phase = Phase.SUPPLY_SELECT;
                    phaseTimer = 0;
                    return;
                }
            }
        }
        ensureHoldingPickaxe(client); // 上挖用镐，确保主手持镐

        if (chambers != null && chamberIndex < chambers.size()) {
            currentTargetX = chambers.get(chamberIndex).getX();
            currentTargetZ = chambers.get(chamberIndex).getZ();
        }
        int surfaceMin = surfaceYMinAround(client, p.getBlockX(), p.getBlockZ());
        // ★★★ 2026-09-21（用户要求）：**原本的上挖代码已删除，改为套用男中音 `#surface` / `#top` 的同一效果**。
        //   Baritone 源码 baritone/command/defaults/SurfaceCommand 就是下面这段算法：
        //     从玩家脚底格起向上扫，找到「第一个非空气方块」，把目标设成**它上方那一格**（GoalBlock），
        //     交给 Baritone 用 allowBreak 自己挖穿上去；扫到世界顶都没方块 ⇒ 已经露天、无需上挖。
        //   本方法现在只剩三件事：① 地表出口判定；② 把 #surface 目标交给男中音；③ 卡死/超时兜底。
        //   已删除的旧逻辑（它们正是「一直挖够不着的树叶」「目标在空中」「挖一两格就重算」的来源）：
        //   · 头顶逐格破块循环（up 1..HEADROOM+8，无触及距离判定 ⇒ 客户端假破块、永远挖不掉）；
        //   · DIG_UP_WINDOW 分阶目标 / surfaceMin+1 目标计算；
        //   · 手动破头顶兜底（MANUAL 模式那段 up 1..HEADROOM+10）。
        BlockPos surfaceGoal = null;   // null = 正上方到世界顶全空（已露天）
        if (client.world != null) {
            int worldBottom = client.world.getBottomY();
            int worldTop = worldBottom + client.world.getHeight();
            BlockPos feet = p.getBlockPos();
            for (int y = Math.max(feet.getY(), worldBottom); y < worldTop; y++) {
                BlockPos at = new BlockPos(feet.getX(), y, feet.getZ());
                if (!client.world.getBlockState(at).isAir() && y > feet.getY()) {
                    surfaceGoal = at.up();   // ＝#surface：目标 = 第一个非空方块之上那一格
                    break;
                }
            }
        }
        if (hasHeadroom(client, p) && p.getY() >= surfaceMin - 1.0) {
            cancelPathing();
            retreating = false;
            releaseMoveKeys(client);
            digStuck = 0;
            digLastPos = null;
            // 回到地表：补给已在「密室探索完成后于密室内」完成（doVaultRun 的 SUPPLY_SELECT 路径），
            // 此处不再做任何地表补给，直接前往下一密室或重新检索。
            if (chambers == null || chamberIndex >= chambers.size()) {
                // 没有可用密室目标（如「开始检测即就地发现蜡烛」路径清理完后 chambers 为 null）：
                // 回到 SELECT 重新检索附近密室；若仍无则自动结束。绝不再进 TAKEOFF/FLY（会再 NPE）。
                phase = Phase.SELECT;
                sendChat("§e[fuyi] 已回到地表，重新检索附近密室。");
            } else {
                takeoffReason = "降落地表、无待补给 → 前往下一密室";
                clearGroundPathing("进入起飞（上挖到地表）"); // ★ 2.0.322：清地面寻路残留，杜绝空中重算
                phase = Phase.TAKEOFF;
                takeoffAnnounced = false; // 重置起飞入口-A 标签：下次进入 TAKEOFF 重新打印一次
                sendChat("§e[fuyi] 已到地表，目标密室 #" + (chamberIndex + 1)
                        + "  X=" + currentTargetX + "  Z=" + currentTargetZ + "，准备起飞。");
            }
            return;
        }
        phaseTimer++;
        // 卡死检测：已「正在寻路」却长时间无位移（表现为「挖掉末影箱后原地不动、不返回地表」），
        // 强制取消并重发，避免卡死在 Baritone 假寻路状态。
        boolean moving = digLastPos != null && p.getLerpedPos(1.0F).distanceTo(digLastPos) > 0.15;
        if (moving) {
            digStuck = 0;
        } else {
            digStuck++;
        }
        digLastPos = p.getLerpedPos(1.0F);
        // ★ 2026-09-21（用户要求）：把 #surface 目标交给男中音。目标会随玩家上升而变化（第一个非空方块被挖掉后
        //   目标自动上移），所以「首次进入 / Baritone 空闲（到达或取消）/ 长时间无位移」三种情况都重发。
        //   Baritone 自己只会破「够得着」的方块，不会再出现客户端假破块的死循环。
        final int upStuckLimit = 20;
        boolean needReplan = phaseTimer == 1
                || (surfaceGoal != null && !isBaritoneBusy())
                || digStuck > upStuckLimit;
        if (needReplan) {
            if (digStuck > upStuckLimit) {
                cancelPathing();
                digStuck = 0;
                sendChat("§9[fuyi] 上挖卡死→重发 #surface 目标 y=" + (int) p.getBlockY()
                        + " surfaceMin=" + surfaceMin);
            }
            if (surfaceGoal != null) {
                pathTo(client, surfaceGoal);   // ＝男中音 #surface / #top
            }
            digReplanCd = 20;
        } else if (digReplanCd > 0) {
            digReplanCd--;
        }
        // ★ 2026-09-21（用户要求）：**手动破头顶兜底已整段删除** —— 上挖全部交给男中音 #surface。
        // 注意：绝不在未到地表时强制起飞（旧逻辑会因 DIG_TIMEOUT 在地下张开鞘翅）。
        // 若长时间无法挖到地表，则停止并提示，而不是在地下起飞。
        // 服务器内实际挖掘耗时比本地长，延长硬上限（DIG_TIMEOUT * 8 ≈ 12 分钟）避免被过早截断。
        if (phaseTimer > DIG_TIMEOUT * 8) {
            cancelPathing();
            sendChat("§c[fuyi] 向上挖掘超时仍未能到达地表，已停止（避免在地下降落/起飞）。");
            stop();
        }
    }

    private void doTakeoff(MinecraftClient client) {
        ClientPlayerEntity p0 = client.player;
        if (p0 == null) {
            return;
        }
        // ★ 2.0.309（用户问题1）：本阶段也会「落地」——被提前拦截落地(见下)时若落点在树上/空中，
        //   handleLanding 会把 clearingToGround 置位；此处必须先推进清障下落（doFly 有同一入口），
        //   否则 TAKEOFF 阶段没人推进清障 → 玩家钉在树冠上永远下不去（用户实测现象）。
        if (stepClearingToGround(client)) {
            return;
        }
        // 安全护栏：仅在「非真露天」（头顶无净空，仍处竖井/地下）时才退回向上挖掘；
        // 不再因 p.getY()<surfaceY-2 退回（否则会与 DIG_UP 的 hasHeadroom 判定形成互退回死循环，
        // 且露天洼地会被误判未到地表）。HEADROOM=3 确保竖井内 hasHeadroom=false → 不会在地下起飞。
        int surfaceMin = surfaceYMinAround(client, p0.getBlockX(), p0.getBlockZ());
        // 修复(2.0.36 #2/#4)：该护栏只用于「仍在地面、尚未真正起飞」的情形（竖井/地下无法起飞时退回向上挖掘）。
        // 若玩家「已离地滑翔」（ElytraFlight 正带其俯冲接近目标），即便此刻头顶无净空/低于地表，也绝不可踢回向上挖掘——
        // 否则会与「接近目标强制陡角俯冲」形成 起飞↔挖掘 无限振荡（日志实证：滑翔俯冲到 y≈53 即被 hasHeadroom 判否→挖掘→起飞→俯冲…）。
        // 已滑翔时交由下方 flight.tick 继续俯冲/落地，最终 handleLanding 进入下挖，不再被护栏打断。
        // ★★★ 2026-09-23（用户报「起飞↔上挖 83 秒互踢」）：退回上挖的护栏**只看"是否真的还在地表以下"**。
        //   旧条件是「!hasHeadroom || y < 地表-2」，而 doDigUp 的出口条件是「hasHeadroom && y >= 地表-1」——
        //   两者共用 hasHeadroom，于是同一位置会出现「护栏说头顶无净空→回挖」与「上挖出口说已到地表→起飞」
        //   每 0.6 秒互踢上百次（133028 日志 13:35:03→13:36:26 共 133 次）。
        //   现在：只有确实低于地表（y < 地表-2）才退回上挖；已经是地表高度、只是头顶 3 格被单块地形/树挡住时，
        //   不再回挖，直接交给下方 stepTakeoffRunway（它会改道空旷起飞点，或就地破掉阻挡疏通判线）。
        boolean belowSurface = p0.getY() < surfaceMin - 2.0;
        if (!DV.of(McApi.class).isGliding(p0) && belowSurface) {
            sendChat("§c[fuyi] 尚未具备起飞条件（y=" + (int) p0.getY() + "，地表≈" + surfaceMin
                    + "，仍在地表以下），继续向上处理后再起飞。");
            cancelPathing();
            flight.releaseKeys(client);
            releaseMoveKeys(client);
            // 铁律 2026-08-13：有竖井坐标就沿竖井起飞，只有无坐标（地下开功能）才向上挖头顶。
            phase = (canRiseViaShaft(client)) ? Phase.RISE_SHAFT : Phase.DIG_UP;
            phaseTimer = 0;
            return;
        }
        // 移除「近距直接下挖」捷径：完成密室后统一走起飞流程（TAKEOFF→FLY→落地→DESCEND）。
        // 否则玩家从竖井上挖到地表、出口恰在下一密室上方 <16 格时，会被误判「已在目标附近」而跳过起飞、
        // 直接转入 DESCEND_VERTICAL；该列下方无可探测陶瓦标记时即形成「垂直下挖脚下方块」死循环且永不起飞。
        if (!flight.ensureElytraEquipped(client)) {
            sendChat("§c[fuyi] 身上/背包没有鞘翅，无法飞行，已停止。");
            stop();
            return;
        }
        if (!flight.hasFireworks(client)) {
            sendChat("§c[fuyi] 没有烟花火箭，无法起飞（至少需要一些），已停止。");
            stop();
            return;
        }
        retreating = false;
        // ★ 2.0.309（用户要求2）：正在「改道空旷起飞点」途中时不要每 tick 松键——那会把 Baritone 本 tick
        //   按下的移动键当场清掉，玩家原地不动。与 doDescendVertical/doRiseShaft 的回程寻路同一约定：
        //   只 ensurePathTo 下发目标，不逐 tick releaseMoveKeys。
        if (takeoffSpot == null) {
            releaseMoveKeys(client);
        }
        phaseTimer = 1; // 起飞计时从 1 开始，便于超时判断
        // ★ 2.0.309（用户要求2）：起飞判线——以真实起飞仰角(ElytraFlight.TAKEOFF_PITCH=-45°)朝目标射一条线，
        //   线上 TAKEOFF_RAY_LEN 格内有方块就不起飞，先在附近找一处「判线同样畅通」的空旷地走过去再起飞。
        //   返回 true = 本 tick 已由判线/转场接管（正在恢复站立空间 / 正在走向空旷起飞点），必须直接返回。
        if (stepTakeoffRunway(client, p0)) {
            return;
        }
        // 起飞入口-A（地表起飞）：判断=已具备露天起飞条件（头顶有净空 hasHeadroom 且 y≥地表-2，且已装备鞘翅+持有烟花）→ 委托 flight.tick 接力张鞘翅起飞。
        // ★ 降刷屏(2026-08-18)：doTakeoff 每 tick 调用，原每 tick 都 sendChat 刷屏；改为仅本轮首次进入 TAKEOFF 打印一次（takeoffAnnounced 守卫，下方转入 TAKEOFF 处重置）。
        if (!takeoffAnnounced) {
            takeoffAnnounced = true;
            sendChat("§6[fuyi] 起飞入口-A（地表起飞）：业务原因=[" + takeoffReason + "] 判断=已露天(头顶净空且y≥地表-2) 且 已换鞘翅+持烟花 → 进入地表起飞（前往密室 #" + (chamberIndex + 1) + " X=" + currentTargetX + " Z=" + currentTargetZ + "）");
        }
        // 提前拦截落地（与 doFly 一致，修「落地没有挖、直接又起飞」）：若已锁定降落 + 已接近目标上空(horiz≤8) + 已接近地表(vDist≤5)，
        // 直接转入垂直下挖，避免下方 flight.tick 入口-I 在触地瞬间把人弹飞、导致落地判定永远执行不到、runner 永不进下挖（见 232547 日志）。
        {
            double dxT = p0.getX() - currentTargetX;
            double dzT = p0.getZ() - currentTargetZ;
            double horizT = Math.sqrt(dxT * dxT + dzT * dzT);
            // 用真实地面距离门控（同 doFly）：杜绝 getTopY 异常导致高空误撤鞘翅摔死。
            int groundNearT = flight.groundDistBelow(client, p0);
            if (flight.isLandingNow() && horizT <= 8.0 && groundNearT >= 0 && groundNearT <= 5) {
                sendChat("§e[fuyi] 起飞阶段提前拦截落地：降落锁定 + 接近目标(horiz=" + String.format("%.1f", horizT)
                        + ") + 真实地面距离(" + groundNearT + " 格) → 直接转入垂直下挖密室 #" + (chamberIndex + 1) + "，不再弹飞");
                handleLanding(client);
                return;
            }
        }
        // 关键修复（2.0.13）：必须接收 flight.tick 的返回值。
        // 之前忽略返回值，而目标就在脚下(horiz<APPROACH_HORIZ≈28)时，ElytraFlight 会在「起飞阶段内」直接强制俯冲落地（tick 返回 true），
        // 但 doTakeoff 只判 isGliding && y>=巡航高度(295) 才切 FLY，落地时不满足 → 继续保持 TAKEOFF；
        // 下一 tick isGliding 已翻 false → ElytraFlight 入口-I(takeoff()) 早返回又把人张鞘翅弹起 → 无限「降落到#1 又以#1起飞」循环。
        // 现改为：若 flight.tick 返回 true（起飞阶段内即已落地），与 doFly 落地同样处理 → 转入垂直下挖，chamberIndex 才能推进。
        boolean tookOff = flight.tick(client, currentTargetX, currentTargetZ,
                surfaceYAt(client, currentTargetX, currentTargetZ), TARGET_ALTITUDE);
        if (tookOff) {
            sendChat("§e[fuyi] 起飞阶段内即已落地（目标就在脚下/临近，ElytraFlight 直接俯冲触地）→ 直接转入垂直下挖密室 #" + (chamberIndex + 1) + "，不再弹飞。");
            handleLanding(client);
            return;
        }
        ClientPlayerEntity p = client.player;
        if (p != null && DV.of(McApi.class).isGliding(p) && p.getY() >= TARGET_ALTITUDE - 10) {
            clearGroundPathing("进入滑翔"); // ★ 2.0.322：飞行中不得再对地面目标寻路
            phase = Phase.FLY;
            phaseTimer = 0;
            sendChat("§e[fuyi] 已升至 y" + TARGET_ALTITUDE + "，开始滑翔前往密室 #" + (chamberIndex + 1));
        } else if (phaseTimer > 200) {
            sendChat("§c[fuyi] 起飞失败（无法张开鞘翅），已停止。请确认鞘翅已装备且烟花在背包。");
            stop();
        }
    }

    private void doFly(MinecraftClient client) {
        retreating = false;   // 飞行中由 ElytraFlight 控制，清除后撤残留状态
        // —— 落点闸门（req1）：之前已检测到「落地」但落点在树上/空中，正在清障下落到真实地面。
        //    此阶段不跑任何飞行/相位逻辑，只破脚下方块让其下落，直到踩到真实地面才转 DESCEND_VERTICAL。
        //    ★ 2.0.309：抽成 stepClearingToGround（doTakeoff 也要用同一入口，见下）。
        if (stepClearingToGround(client)) {
            return;
        }
        // —— 飞行前复检目标列：即便选点阶段已过滤，也用「当前实时世界」再核一次，
        //    若该密室列确为海洋（选点时的世界可能尚未加载此列、或中心列是沙滩漏网），
        //    直接跳过、飞往下一陆地密室，绝不接近后落水。 ——
        if (ChamberFinder.isOceanColumn(client, currentTargetX, currentTargetZ)) {
            skipOceanChamber(client, "飞行前复检：目标密室 #" + (chamberIndex + 1) + " 所在列为海洋");
            return;
        }
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return;
        }
        int surfaceY = surfaceYAt(client, currentTargetX, currentTargetZ);
        // 预计算水平/垂直偏差，供「提前拦截弹飞」与「独立落地判定」共用
        double dx0 = p.getX() - currentTargetX;
        double dz0 = p.getZ() - currentTargetZ;
        double horiz0 = Math.sqrt(dx0 * dx0 + dz0 * dz0);
        double vDist0 = p.getY() - surfaceY;
        BlockPos feet0 = new BlockPos(p.getBlockX(), (int) Math.floor(p.getY() - 0.1), p.getBlockZ());

        // 执行日志：逐 tick 记录飞行/落地判定的关键输入，便于事后复盘「落地死循环」
        if (avTraceLog && AutoVaultLogFile.get() != null) {
            AutoVaultLogFile.log(String.format(
                "[doFly] target=(%d,%d) surfaceY=%d horiz=%.1f vDist=%.1f glide=%b landing=%b onGround=%b",
                currentTargetX, currentTargetZ, surfaceY, horiz0, vDist0,
                DV.of(McApi.class).isGliding(p), flight.isLandingNow(), p.isOnGround()));
        }

        // —— 提前拦截弹飞（修「降落到#1 又以#1起飞」死循环的关键）——
        // 之前 2.0.9/2.0.10 的独立落地判定依赖 isOnGround，但 MC 落地物理让 isGliding 早于 isOnGround 翻转，
        // 且 ElytraFlight.tick 入口-I(if(!glidingNow){takeoff();return false;}) 在 isGliding 翻 false 的那一 tick
        // 早返回——takeoff() 又把人弹离地面，于是 doFly 读 isOnGround 时已是 false，独立判定永远不命中，
        // landed 恒 false、chamberIndex 永不推进、目标恒#1、下一 tick 入口-I 又弹起 → 无限循环。
        // 这里不等 isOnGround：只要「已锁定降落(landing) + 已接近目标上空(horiz≤8) + 已接近地表(vDist≤5)」，
        // 直接视为落地、跳过 flight.tick（避免入口-I 弹飞），进入 DESCEND_VERTICAL。
        // 下一 tick 走 doDescendVertical 不再调 flight.tick，入口-I 无机会复发。vDist≤5 限制自由落体高度(≤2心)，不摔死。
        // 海洋密室因 landing 已被 ElytraFlight 置 false(oceanHit 分支)，此处自然排除、不会误下挖。
        boolean landed;
        // 提前拦截落地：仅在「已锁定降落 + 接近目标上空(horiz≤8) + 脚下真实地面≤5 格」时拦截，
        // 用 groundDistBelow 真实地面扫描替代 surfaceYAt(getTopY)——目标区块未加载时 getTopY 可能返回异常值，
        // 导致高空误判 vDist≤5 → 误触发 handleLanding（撤鞘翅自由落体）→ 摔死。
        // groundDistBelow 返回 999 表示 256 格内无地面，自然不拦截。
        int groundNear0 = flight.groundDistBelow(client, p);
        if (flight.isLandingNow() && horiz0 <= 8.0 && groundNear0 >= 0 && groundNear0 <= 5) {
            landed = true;
            sendChat("§e[fuyi] 提前拦截落地：降落锁定(landing) + 接近目标(horiz=" + String.format("%.1f", horiz0)
                    + ") + 真实地面距离(" + groundNear0
                    + " 格) → 跳过 flight.tick 入口-I 弹飞，直接转入垂直下挖");
        } else {
            landed = flight.tick(client, currentTargetX, currentTargetZ, surfaceY, TARGET_ALTITUDE);
            if (flight.consumeOceanAbort()) {
                skipOceanChamber(client, "海洋检验触发：密室 #" + (chamberIndex + 1) + " 所在列/脚下为海洋");
                return;
            }
            // 独立落地判定（兜底）：应对被 Grim setback 拉回真落地等「isGliding 未翻但已站地面」的少数情况。
            if (!landed) {
                boolean onSolidGround = p.isOnGround() && !p.isTouchingWater()
                        && client.world != null
                        && !client.world.getBlockState(feet0).isAir()
                        && client.world.getFluidState(feet0).isEmpty();
                if (onSolidGround && horiz0 <= 8.0 && vDist0 <= 3.0) {
                    landed = true;
                    sendChat("§e[fuyi] 独立落地判定：站在实体地面(isOnGround) + horiz=" + String.format("%.1f", horiz0)
                            + " + vDist=" + String.format("%.1f", vDist0)
                            + " → 进入垂直下挖");
                }
            }
        }
        // 真正降落到「该列地表附近」(y <= surfaceY + 3) 才算着陆，进入下挖。
        // 高度闸门防几百米高空误判下挖；海洋落水按海洋处理跳过（不进下挖）。
        if (avTraceLog && AutoVaultLogFile.get() != null) {
            AutoVaultLogFile.log("[doFly] 落地判定结果 landed=" + landed);
        }
        if (landed) {
            if (isOnRealGround(client, p)) {
                handleLanding(client); // 已踩到真实地面：正常转入垂直下挖
            } else {
                // 落点在树上（树叶）/空中：不直接下挖，先清障下落到真实地面（req1）。
                clearingToGround = true;
                sendChat("§e[fuyi] 落点非真实地面（树上/空中），先清障下落到真实地面再开始下挖。");
            }
            return;
        }
    }

    /** 落地统一处理：换胸甲 + 地表陶瓦扫描 + 转入垂直下挖。doFly 与 doTakeoff 共用（修「降落到#1 又以#1起飞」循环）。 */
    private void handleLanding(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return;
        }
        // ★ 2.0.309（用户问题1）：落点必须先是「真实地面」（非树叶/原木/藤蔓/空中）才允许选竖井列。
        //   旧逻辑在 TAKEOFF 阶段被提前拦截落地时直接进本方法：玩家站在树冠上，落点列必含树叶 →
        //   columnHasLeavesOrLogs 恒真 → findCleanShaftColumn(紧邻 1 格) 必失败 → skipOceanChamber
        //   直接把整个密室判为「水域/紫水晶/遮挡/净空不足」放弃 —— 这正是用户看到的
        //   「降落在树上就再也寻路不下去、挖不到密室」。
        //   现改为转入清障下落（clearingToGround，与 doFly 的 req1 闸门同一套），穿树冠落到真实地面后，
        //   由 doFly/doTakeoff 的 stepClearingToGround 再次调用本方法，此时才选竖井列（零偏移就地垂直下挖）。
        if (!isOnRealGround(client, p)) {
            clearingToGround = true;
            resetTakeoffRunwayState();
            sendChat("§e[fuyi] 落点不是真实地面（树上/空中）→ 先清障下落到真实地面，再选竖井列下挖。");
            return;
        }
        resetTakeoffRunwayState(); // ★ 2.0.309：真正进入新密室落地：清掉上一次的「空旷起飞点/判线疏通」记忆
        flight.releaseKeys(client);
        cancelPathing();
        releaseMoveKeys(client);
        // 落地换回胸甲（防护，避免密室里被骷髅等刷出的怪持续骚扰）；起飞时由 ensureElytraEquipped 换回鞘翅。
        flight.ensureChestplateEquipped(client);
        // —— 地表判断（★ 2.0.307 用户要求「在地面上就检测陶瓦」，改为**全深度扫描**）——
        //   1.21 的 chunk 是整列加载的（一个 chunk 覆盖 y -64..320），玩家站在地面读 y=-31 的方块
        //   与读 y=146 的方块成本相同 ⇒ 垂直距离根本不是障碍，落地即可确认密室、定位陶瓦层。
        //   原先这里用 scanner.scan(...)（内部窗口 = player±40）：地表 y≈146、陶瓦 y≈-31，垂直差 150+ 格
        //   ⇒ 地表扫描恒为空，只能播报"区块尚未加载到该深度"、然后盲目下挖——这正是 sp:3c
        //   挖到 Y=-58 全日志零陶瓦命中的真根因（2.0.306 修的扫描半径只是次要因素）。
        List<TreasureTarget> surf = scanDeepForMode(SURFACE_SCAN_RADIUS);
        int surfLowY = Integer.MAX_VALUE;   // 口径与下挖阶段的 shaftTopY 一致：所有标记里「最小 y」
        int surfHighY = Integer.MIN_VALUE;  // 仅用于播报「标记分布在哪几层」
        BlockPos surfFirst = null;          // 距落点水平最近的标记 = BARITONE 模式的「第一个红陶瓦」
        double surfBest = Double.MAX_VALUE;
        for (TreasureTarget t : surf) {
            BlockPos c = t.getRedCandlePos();
            surfLowY = Math.min(surfLowY, c.getY());
            surfHighY = Math.max(surfHighY, c.getY());
            double d = Math.hypot(c.getX() - p.getX(), c.getZ() - p.getZ());
            if (d < surfBest) { surfBest = d; surfFirst = c.toImmutable(); }
        }
        if (!surf.isEmpty()) {
            String what = (mode == Mode.SPAWNER) ? "个试炼刷怪笼" : "个红带釉陶瓦标记";
            sendChat("§a[fuyi] 地表全深度扫描：落点 " + SURFACE_SCAN_RADIUS + " 格内探测到 " + surf.size()
                    + what + "（Y 层 " + surfHighY + "~" + surfLowY + "，最近者 "
                    + surfFirst.toShortString() + " 距落点 " + String.format("%.1f", surfBest)
                    + " 格）→ 确认密室 #" + (chamberIndex + 1) + " 存在，下挖目标层取最近者的 y="
                    + surfFirst.getY() + "。");
        } else {
            // ★ 2.0.307（用户要求「找不到陶瓦直接判定没有」）：扫不到标记 = 判定该处无密室，
            //   立刻标记已访问、直接飞往下一密室——**不再下挖、不再跑寻路**（旧行为是"下挖核实"，
            //   等于白白挖几百格到 y=-40 才认账，正是用户看到的"一直计算寻路"）。
            //   `isAreaFullyLoaded` 只为给这个结论加一道诚实性检查：有未加载区块时空结果可能只是漏检。
            boolean full = areaFullyLoadedForMode(SURFACE_SCAN_RADIUS);
            String what = (mode == Mode.SPAWNER) ? "无试炼刷怪笼" : "无红带釉陶瓦标记";
            sendChat("§c[fuyi] 地表全深度扫描：" + SURFACE_SCAN_RADIUS + " 格内" + what + " → 判定密室 #"
                    + (chamberIndex + 1) + " 不存在，跳过。"
                    + (full ? "" : "（⚠ 有区块未加载，可能漏检；可用 /fuyi reset 重来）"));
            skipNoChamberAtSurface(client);
            return;
        }
        BlockPos landCol = new BlockPos(p.getBlockX(), 0, p.getBlockZ());
        // ★ 2026-09-23：把**整份**地表扫描结果存下来（原先只留了最近的 surfFirst），
        //   供下挖阶段"近距扫描为空"时兜底 —— 已确认存在的密室绝不再被判成"无密室"。
        descendKnownTargets.clear();
        descendKnownTargets.addAll(surf);
        // ★ 用户 2026-08-20 #3/#7：先选一列「下挖路径完全没有紫水晶母岩/水」的干净列作为竖井，
        //   而不是挖到脏方块就放弃整个密室。搜索中心 = 玩家落点列（贴近目标）；floorY = 最高陶瓦层 Y（已知则用之，否则探到 0）。
        int floorY = 0;
        if (surfLowY != Integer.MAX_VALUE) floorY = Math.max(0, surfLowY); // 下挖只到陶瓦层，向下扫到该层即可
        // ★ 2.0.123 竖井锚定落点列（铁律：竖井=落点列，零偏移、零水平跋涉）：
        //   玩家落地即就地正下方下挖，杜绝「为找干净列跋涉 4 格被结构卡边沿」(2026-08-27 实测卡死根因之一)。
        //   落点列自身脏(下挖路径含水/紫水晶母岩 / 头顶被树叶遮挡 / 头顶净空不足)时：先在紧邻 1 格内就近换干净列；仍无则放弃该密室飞向下一批。
        descendCol = landCol;
        descendRoofY = p.getBlockY(); // 记录落地层（密室顶板）Y
        shaftPos = landCol;
        int landHeadY = surfaceYAt(client, landCol.getX(), landCol.getZ()) - 1;
        if (!isShaftColumnClean(client, landCol.getX(), landCol.getZ(), floorY)
                || columnHasLeavesOrLogs(client, landCol.getX(), landCol.getZ(), floorY)
                || !isColumnClearAbove(client, landCol.getX(), landCol.getZ(), landHeadY)) {
            BlockPos alt = findCleanShaftColumn(client, landCol.getX(), landCol.getZ(), floorY, 1); // 紧邻 1 格内找干净列
            if (alt != null) {
                descendCol = alt;
        descendRoofY = p.getBlockY(); // 记录落地层（密室顶板）Y
                shaftPos = alt;
                sendChat("§e[fuyi] 落点列脏(水/紫水晶/树叶/净空不足)，就近 1 格换到干净竖井列 X=" + alt.getX() + " Z=" + alt.getZ() + " 下挖。");
            } else {
                sendChat("§c[fuyi] 落点及紧邻 1 格均为水域/紫水晶/遮挡/净空不足，无干净竖井列，放弃该密室、前往下一批。");
                skipOceanChamber(client, "落点及紧邻列均为水域/紫水晶/遮挡/净空不足，无干净竖井列");
                return;
            }
        } else {
            sendChat("§a[fuyi] 竖井锚定落点列 X=" + landCol.getX() + " Z=" + landCol.getZ() + "（零偏移，就地垂直下挖）。");
        }
        chamberWorked = false; // 进入新密室：复位「是否真正处理过」标记
        chamberExitReady = false; // 进入新密室：复位「密室完成→允许清竖井记忆」闸门
        // 落地改用「垂直下挖」——记录竖井落地点(X/Z)，转入 DESCEND_VERTICAL 从落点正下方垂直挖到最高红陶瓦层。
        // ★ 修正(2.0.40)：下挖前先检查落点列头顶是否畅通（连续 SHAFT_CLEAR_AIR 格空气 = 直抵天空）。
        //   若落点上方被遮挡（树下/岩檐/坑壁/浮岛等），则沿螺旋在 SHAFT_SEARCH_R 内寻找「头顶无遮挡」的列，
        //   改用该列作为竖井——否则下挖后 RISE_SHAFT 原路返回地表会被头顶遮挡卡死。
        // 竖井列 = 上面选定的 cleanCol（或回退 landCol）：纯垂直下挖，RISE_SHAFT 回程沿此列垂直起飞。
        cameDownViaShaft = true; // 正常流程：落地→垂直下挖，标记「经竖井挖下来」
        ProgressStore.saveShaftState(client, shaftPos, cameDownViaShaft); // 持久化，跨会话恢复竖井状态
        // ★ 2.0.307：重置不再清零，而是**把地表全深度扫描的结果带进下挖阶段**——
        //   已定位的最近标记（= 垂直下挖最先遇到的陶瓦）直接作为 BARITONE 模式的「第一个红陶瓦」，
        //   其 y 直接作为下挖目标层 shaftTopY。下挖途中仍会周期复扫刷新（应对后续区块加载/数据修正）。
        //   ⚠️ 目标层取**最近标记的 y**而不是全部标记的 min：SURFACE_SCAN_RADIUS(96) 会跨到相邻密室
        //   （trial_chambers separation=12/spacing=34），取全局 min 可能把目标层压到隔壁密室那一层，
        //   导致挖穿本密室结构。最近标记（通常距落点几格）几乎必然属于本密室，绝不会挖过头。
        shaftTopY = (surfFirst != null) ? surfFirst.getY()
                : ((surfLowY != Integer.MAX_VALUE) ? surfLowY : Integer.MAX_VALUE);
        // ★ 2.0.257：男中音下挖状态复位（本次落地重新锁定「第一个红陶瓦」，卡死/位置基准归零）
        descendBaritoneGoal = surfFirst; // ★ 2.0.307：地表已锁定则直接预填；为 null 时下挖途中再探
        descendBaritoneSent = null;
        descendStageCd = 0;
        descendStuck = 0;
        digLastPos = null;
        shaftDriftReturning = false; // ★ 2.3.91：本次落地重新开始，清除上一轮的「列偏移回列」状态
        phase = Phase.DESCEND_VERTICAL;
        phaseTimer = 0;
        openBackpack(client); // 降落后打开背包一次（1.21.8 开背包不发服务器包，本地开界面即对应动作；蜡烛逻辑会按组再开/关）
        landBackpackTicks = 40; // 降落后背包脉冲：打开约 2 秒后自动关闭（由主循环倒计时触发）
        sendChat("§e[fuyi] 已降落至密室 #" + (chamberIndex + 1) + " 上空，向下挖掘进入。");
    }

    /** 海洋密室处理：标记该密室为已完成（不再复飞），切换/重选到下一个陆地密室。 */
    private void skipOceanChamber(MinecraftClient client, String reason) {
        sendChat("§c[fuyi] " + reason + "，放弃下挖、寻路前往下一密室。");
        cancelPathing();
        flight.releaseKeys(client);
        releaseMoveKeys(client);
        BlockPos bad = new BlockPos(currentTargetX, 0, currentTargetZ);
        visited.add(bad);
        ProgressStore.addDoneChamber(client, bad); // 持久化，避免反复重来
        chamberIndex++;
        if (chambers != null && chamberIndex < chambers.size()) {
            BlockPos next = chambers.get(chamberIndex);
            currentTargetX = next.getX();
            currentTargetZ = next.getZ();
            phase = Phase.FLY; // 继续飞行前往下一个陆地密室（ElytraFlight 已在拉高中）
        clearGroundPathing("换下一密室继续滑翔"); // ★ 2.0.322
            sendChat("§e[fuyi] 已切换至密室 #" + (chamberIndex + 1) + "（剩余本批 "
                    + (chambers.size() - chamberIndex) + " 个）。");
        } else {
            phase = Phase.SELECT; // 本批耗尽，重新记录下一批（已自动过滤海洋）
            sendChat("§e[fuyi] 本批密室已耗尽，重新选点（海洋密室将被过滤）。");
        }
        phaseTimer = 0;
    }

    /**
     * ★ 2.0.307（用户要求「找不到陶瓦直接判定没有」）：在**地面**上判定该处无密室时的处置。
     * 与 skipChamberNoChamber 的区别：那个处理的是「地下挖到底也没找到」，phase 走 RISE_SHAFT
     * （沿记忆竖井爬回地表）；而本方法用于「刚落在地表、还没开挖」——玩家本就在地表，
     * 应直接 TAKEOFF 飞下一密室，绝不能走 RISE_SHAFT（会先"回竖井底"再起飞，白绕一圈）。
     * 竖井记忆也不改写：本密室从未开挖，不该污染 shaftPos / cameDownViaShaft 状态。
     */
    private void skipNoChamberAtSurface(MinecraftClient client) {
        cancelPathing();
        flight.releaseKeys(client);
        releaseMoveKeys(client);
        BlockPos bad = new BlockPos(currentTargetX, 0, currentTargetZ);
        visited.add(bad);
        ProgressStore.addDoneChamber(client, bad); // 持久化：跨会话不再重飞该点（/fuyi reset 可清）
        chamberIndex++;
        if (chambers != null && chamberIndex < chambers.size()) {
            BlockPos next = chambers.get(chamberIndex);
            currentTargetX = next.getX();
            currentTargetZ = next.getZ();
            takeoffReason = (mode == Mode.SPAWNER ? "地表全深度扫描无试炼刷怪笼" : "地表全深度扫描无红带釉陶瓦标记")
                    + " → 判定无密室，直接飞往下一密室";
            takeoffAnnounced = false; // 让 TAKEOFF 入口-A 的日志为本次起飞打印一次
            phase = Phase.TAKEOFF;    // 玩家已在地表 → 直接起飞
        clearGroundPathing("地表起飞（无标记）"); // ★ 2.0.322
            sendChat("§e[fuyi] 已切换至密室 #" + (chamberIndex + 1) + "（剩余本批 "
                    + (chambers.size() - chamberIndex) + " 个）。");
        } else {
            phase = Phase.SELECT;
            sendChat("§e[fuyi] 本批密室已耗尽，重新选点。");
        }
        phaseTimer = 0;
    }

    // ============================================================================================
    // ★ 2026-09-23（用户明确）：「已经发现密室」之后，**绝不允许再把这座密室判成"无密室"**。
    // --------------------------------------------------------------------------------------------
    // 用户原话：「难道我们不是谈论已经发现密室的情况？」——地表全深度扫描已经确认密室存在（扫到标记、
    // 定下目标层）之后，下挖途中遇到的任何局部失败（挖到水、挖到紫水晶母岩、近距重扫为空、卡死超时）
    // **都不构成"这里没有密室"**。旧代码在这些地方调用 skipChamberNoChamber()，它会 visited.add +
    // ProgressStore.addDoneChamber **永久写盘**，把一间已确认存在的密室扔掉（142720 就是这样丢的）。
    //
    // 现在的规矩：
    //   ① 本次落地锁定到的**整份**地表扫描结果保存在 descendKnownTargets（不再只留最近一个）；
    //   ② 下挖途中所有「近距扫描」改用 scanOrKnownTargets()：扫不到就用已知清单，绝不当成"没有"；
    //   ③ skipChamberNoChamber() 开头有守卫：已锁定目标 → 一律不判死（改为按已知清单进室内流程/继续下挖）。
    // ============================================================================================
    /** 本次落地「地表全深度扫描」锁定到的整份目标清单（只增不减，换密室时在 handleLanding 重置）。 */
    private final java.util.List<TreasureTarget> descendKnownTargets = new java.util.ArrayList<>();

    /** 本次落地是否已经「锁定过密室目标」（扫到过标记 / 已有下挖目标层 / 已有男中音下挖目标）。 */
    private boolean hasLockedChamberTarget() {
        return !descendKnownTargets.isEmpty()
                || shaftTopY != Integer.MAX_VALUE
                || descendBaritoneGoal != null;
    }

    /** 近距扫描 + 「已锁定目标」兜底：扫不到就用本次落地的地表扫描结果，绝不让"扫描为空"变成"无密室"。 */
    private List<TreasureTarget> scanOrKnownTargets(int radius) {
        List<TreasureTarget> found = scanForMode(radius);
        if (found.isEmpty() && !descendKnownTargets.isEmpty()) {
            AutoVaultLogFile.log("[descent] 近距扫描为空 → 改用本次落地已锁定的地表扫描结果 "
                    + descendKnownTargets.size() + " 个（绝不判无密室）");
            return new ArrayList<>(descendKnownTargets);
        }
        return found;
    }

    /** 垂直向下挖掘到最高红陶瓦层（避水/不可破方块）→ 然后转 VAULT_RUN 寻路至陶瓦。 */
    private void doDescendVertical(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) return;
        Object b = getBaritone();
        // ★ 用户 2026-08-17：落地后先「寻路到选定的下挖列(descendCol)」，寻路结束后再纯垂直破块——
        //   避免在树上/偏移列直接下挖而挖不到密室。descendCol 为 null（已就位或区块未加载）时跳过此步直接挖。
        if (descendCol != null) {
            // ★ 2.0.132 用户思路：去掉「对齐那一套」，让男中音直接挖竖井。
            //   男中音默认 allowBreak=true，路径上的实心岩会自己挖穿（与挖掘残骸同理），竖井本就该由它挖出。
            //   目标钉在「顶端下方两格」(descendRoofY-2，已是竖井内)：男中音寻路并挖穿顶板直达该格，
            //   玩家一进竖井即取消寻路交回手动纯垂直破块（此刻已在竖井里，后续破块全在竖井内，不再卡顶板边沿对齐）。
            //   红线全程保持、绝不每 tick cancelPathing；ensurePathTo 同目标只发一次，杜绝 2.0.131 的蓝线反复重算。
            //   仅当玩家已进到竖井内两格以下(脚底 Y<=descendRoofY-2)且男中音已停下时才取消，避免中途打断男中音挖穿。
            BlockPos shaftGoal = new BlockPos(descendCol.getX(), descendRoofY - 2, descendCol.getZ());
            if (p.getBlockY() > descendRoofY - 2 || isBaritoneBusy()) { // ★ 2.0.311：算路中同样算「尚未就位」
                ensurePathTo(client, shaftGoal); // 同目标只发一次
                return;
            }
            cancelPathing();
            cameDownViaShaft = true;
            descendCol = null; // 已到位：转入纯垂直下挖
            phaseTimer = 0;    // 复位深挖超时计时，避免就位耗时误触发跳过
        }
        // ★★★ 2.3.91（用户要求）：竖井下挖途中若发生「列偏移」——被伤害击退/爆炸/实体推挤，或竖井穿过洞穴层
        //   被人打出井列——一律**立刻停挖**，交男中音(Baritone)走回竖井列，绝不就着偏移列继续往下挖
        //   （旧行为：本处门控在 descendCol==null 时取「玩家自己当前列」比对 ⇒ 恒等 ⇒ 偏移无人发现、
        //   还会在偏移列继续挖，并由 enterVaultRunWithTargets 把偏移列写进竖井记忆供后面起飞）。
        //   列判据用 shaftPos 的 X/Z：落地(handleLanding)即钉死、且跨会话持久化，是唯一权威竖井列。
        //   回列目标 = 竖井列 + 玩家**当前层**那一格 ⇒ 同层横向挖回井内（男中音 allowBreak 会挖穿途中实心方块）；
        //   该格若已是井内空气，男中音走/落回井内即可。ensurePathTo 自带 40tick 重发去重，不会每 tick 重算 A*。
        if (shaftPos != null
                && (p.getBlockX() != shaftPos.getX() || p.getBlockZ() != shaftPos.getZ())) {
            if (!shaftDriftReturning) {
                shaftDriftReturning = true;
                phaseTimer = 0; // 回列耗时不计入深挖超时（否则回列途中会被 DIG_TIMEOUT*2 判超时跳过本密室）
                sendChat("§e[fuyi] 下挖列偏移：当前列 X=" + p.getBlockX() + " Z=" + p.getBlockZ()
                        + " ≠ 竖井列 X=" + shaftPos.getX() + " Z=" + shaftPos.getZ() + " → 停挖，交男中音走回竖井列。");
                if (AutoVaultLogFile.get() != null) {
                    AutoVaultLogFile.log("[descent] 列偏移：cur=(" + p.getBlockX() + "," + p.getBlockY() + ","
                            + p.getBlockZ() + ") shaft=(" + shaftPos.getX() + "," + shaftPos.getY() + ","
                            + shaftPos.getZ() + ") → 男中音回列");
                }
            }
            releaseMoveKeys(client);
            ensurePathTo(client, new BlockPos(shaftPos.getX(), p.getBlockY(), shaftPos.getZ()));
            return; // 未回到竖井列前绝不破块（下面所有破块/扫描代码一律跳过）
        }
        if (shaftDriftReturning) { // 已回到竖井列：停掉回列寻路，恢复纯垂直下挖
            shaftDriftReturning = false;
            cancelPathing();
            lastPathGoal = null;
            pathRetryTicks = 0;
            sendChat("§a[fuyi] 已回到竖井列 X=" + shaftPos.getX() + " Z=" + shaftPos.getZ() + "，继续垂直下挖。");
            if (AutoVaultLogFile.get() != null) {
                AutoVaultLogFile.log("[descent] 已回到竖井列，继续下挖 Y=" + p.getBlockY());
            }
        }
        // ★ 用户 2026-08-18 #6：绝对就位门控——只有玩家确实站在「竖井顶端方块」正上方、且踩可站立地面（含树叶），
        //   才允许开始垂直破块；否则一律只等待/寻路就位，绝不破块（杜绝偏移列下挖穿 vault/水/紫水晶）。
        //   竖井顶端方块 = descendCol（尚未就位时）或玩家当前所在列（descendCol 已清空=已就位）。
        //   注：用 isStandingForDig 而非 isOnRealGround——站在树冠(树叶)上也视为已就位，避免「站树叶不下挖」卡死。
        {
            BlockPos topCol = (descendCol != null) ? descendCol : new BlockPos(p.getBlockX(), 0, p.getBlockZ());
            if (!isStandingForDig(client, p)
                    || p.getBlockX() != topCol.getX() || p.getBlockZ() != topCol.getZ()) {
                releaseMoveKeys(client);
                return; // 未就位：绝不破块（sub-block 居中不再要求，靠 1 格宽竖井重力自然居中）
            }
        }
        phaseTimer++;
        // 下挖竖井阶段严格纯垂直：不再做任何水平对齐/改选邻近列（用户要求零水平移动）。
        // 竖井列 = 玩家落点列（handleLanding 已设 shaftPos=landCol），下挖与 RISE_SHAFT 回程同列，全程无偏移。
        // 周期扫描：探测本密室最高红陶瓦层 y
        if (phaseTimer == 1 || phaseTimer % DESCEND_SCAN_INTERVAL == 0) { // ★ 2.0.306：半径恢复 48 后频率降到 24 tick（见 DESCEND_SCAN_INTERVAL 注释）
            // ★ 2.0.307：改用全深度扫描（scanDeep）——下挖途中玩家从 y≈146 一路往下，
            //   原窗口 player±40 意味着「挖到哪才看得见哪」，陶瓦在脚下上百格时恒为空。
            //   改全深度后，下挖刚起步就能探到密室层并从地表扫描结果校正目标层。
            List<TreasureTarget> near = scanDeepForMode(DESCEND_SCAN_RADIUS);
            for (TreasureTarget t : near) {
                int cy = t.getRedCandlePos().getY();
                if (cy < shaftTopY) shaftTopY = cy;
            }
            // 脚下已经是密室目标方块（陶瓦标记 / 试炼刷怪笼）→ 直接转入室内循环寻路
            BlockState belowSt = client.world != null ? client.world.getBlockState(p.getBlockPos().down()) : null;
            if (belowSt != null && isChamberTargetBlock(belowSt)) {
                List<TreasureTarget> found = scanOrKnownTargets(VERIFY_RADIUS);
                if (!found.isEmpty()) { enterChamberRun(client, found); return; }
            }
        }
        // 已到达目标层 → 转入室内循环
        if (shaftTopY != Integer.MAX_VALUE && p.getBlockY() <= shaftTopY + 1) {
            cancelPathing();
            List<TreasureTarget> found = scanOrKnownTargets(VERIFY_RADIUS);
            if (!found.isEmpty()) enterChamberRun(client, found);
            else skipChamberNoChamber(client);
            return;
        }
        // ★ 2.0.306 深度闸门（用户要求「挖到 -40 还没陶瓦就不该继续往下挖」）：从未探到任何陶瓦标记，
        //   且脚底已低于密室层下界 → 该列下方确无密室，立即跳过本密室。避免白挖到 bottomY+4(=-60)
        //   以及干等 DIG_TIMEOUT*8 超时（那是 6 分钟）。判据依据见 CHAMBER_MIN_Y 常量注释。
        if (shaftTopY == Integer.MAX_VALUE && p.getBlockY() < CHAMBER_MIN_Y) {
            String what = (mode == Mode.SPAWNER) ? "仍未见试炼刷怪笼" : "仍未见红陶瓦";
            sendChat("§c[fuyi] 竖井下挖至 Y=" + p.getBlockY() + " " + what + "（已低于密室层下界 "
                    + CHAMBER_MIN_Y + "），判定该列无密室，跳过。");
            skipChamberNoChamber(client);
            return;
        }
        // ★ 2.0.46 修正：移除 Baritone 下挖分支——Baritone 的 pathTo 到正下方目标时，会因玩家分位偏移在每段重规划时
        //   小幅横向挪动对齐列中心，且会旋转玩家视角朝移动方向，导致用户观察到的「拐弯」。竖井改为纯手动垂直下挖（见下）。
        // 纯手动垂直下挖（2.0.46 起为唯一路径）：只破脚下方块、视角恒定朝下、无水平输入→严格垂直、零水平移动、零转向。
        cancelPathing();
        releaseMoveKeys(client);
        p.setVelocity(0.0, p.getVelocity().y, 0.0); // 锁定水平速度为零，杜绝任何水平漂移
        BlockPos below = p.getBlockPos().down();
        if (client.world == null) return;
        BlockState st = client.world.getBlockState(below);
        lookAtBlockPacket(p, below); // 视角恒定朝脚下方块（垂直），不随移动旋转
        // ★ 用户 2026-08-18 #2：脚下方块是宝库(VAULT)——绝不直接挖穿！转入 VAULT_RUN 由交互开启。
        if (st.isOf(Blocks.VAULT) && mode == Mode.VAULT) {
            List<TreasureTarget> found = scanOrKnownTargets(VERIFY_RADIUS);
            if (!found.isEmpty()) { enterChamberRun(client, found); return; }
            sendChat("§c[fuyi] 竖井下挖脚下即宝库但无陶瓦标记，终止并跳过本密室。");
            skipChamberNoChamber(client);
            return;
        }
        // ★ 2.1.0：清图模式下挖到试炼刷怪笼同样「绝不挖穿」（刷怪笼硬度 50，挖它要 75 秒）——直接开始清图。
        if (isChamberTargetBlock(st)) {
            if (mode == Mode.SPAWNER) {
                List<TreasureTarget> found = scanOrKnownTargets(VERIFY_RADIUS);
                if (!found.isEmpty()) { enterChamberRun(client, found); return; }
                sendChat("§c[fuyi] 竖井下挖脚下即试炼刷怪笼但半径内未扫到任何刷怪笼，跳过本密室。");
                skipChamberNoChamber(client);
                return;
            }
            List<TreasureTarget> found = scanOrKnownTargets(VERIFY_RADIUS);
            if (!found.isEmpty()) { enterChamberRun(client, found); return; }
        }
        // ★ 用户 2026-08-20 #3：挖到紫水晶母岩不再直接放弃密室——优先换一列干净竖井重挖；
        //   仅当已挖出竖井、无法就近换列时才作为最后手段跳过（避免起飞撞紫水晶簇）。
        if (st.isOf(Blocks.BUDDING_AMETHYST)) {
            if (tryRelocateShaft(client, "紫水晶母岩")) return;
            sendChat("§c[fuyi] 竖井下挖遇紫水晶母岩且半径内无可换的干净列，放弃本密室（避免起飞撞紫水晶簇）。");
            skipChamberNoChamber(client);
            return;
        }
        // ★ 用户 2026-08-20 #7：下挖遇流体(水/熔岩)不再直接放弃密室——优先换一列干净竖井重挖；
        //   仅当已挖出竖井、无法就近换列时才作为最后手段跳过（避免人沉进水里）。
        if (!st.getFluidState().isEmpty()) {
            if (tryRelocateShaft(client, "流体(" + st.getBlock() + ")")) return;
            sendChat("§c[fuyi] 竖井下挖遇流体(" + st.getBlock() + ")且半径内无可换的干净列，放弃本密室。");
            skipChamberNoChamber(client);
            return;
        }
        if (st.isAir()) {
            return; // 自由落体到下个实体面（仅空气可穿过，绝不穿水/熔岩/宝库/紫水晶）
        }
        if (!isBreakableObstacle(client.world, below, st)) {
            // 不可破方块（基岩/黑曜石/屏障）：竖井正常不会遇到；绝不水平绕开（那会拐弯），直接判定无密室跳过。
            sendChat("§c[fuyi] 竖井下挖遇不可破方块(" + st.getBlock() + ")，终止下挖并跳过本密室。");
            skipChamberNoChamber(client);
            return;
        }
        if (!brokeThisTick) {
            equipBestTool(client, p, st);
            client.interactionManager.updateBlockBreakingProgress(below, InteractionUtil.faceTowardPlayer(p, below));
            brokeThisTick = true;
        }
        if (phaseTimer > DIG_TIMEOUT * 2) { // ★ 2.0.306：900*8=7200tick(6分钟) 太久；闸门已兜底，这里收到 2 倍
            skipChamberNoChamber(client); // 深挖到头仍无陶瓦 → 判定无密室，跳过
        }
    }

    /**
     * ★ 2.0.257（用户要求）：男中音下挖——DIG_MODE=BARITONE 时替代手动纯垂直破块。
     *
     * 目标与手动模式一致：**寻路到「第一个红陶瓦」**（扫描到的红带釉陶瓦标记中，水平距离最近的那一个），
     * 手法改为整件事交给 Baritone：
     *   · 分阶 pathTo——每阶最多往下 DESCEND_STAGE 格（避免一次规划到过深 y 被中途判达）；goal 的 XZ 恒为
     *     第一个红陶瓦所在列，Y 逐阶逼近「陶瓦层上方一格」（goal 永不定在陶瓦方块本体上，绝不挖掉标记）；
     *   · 途中实心方块由 Baritone 的 allowBreak 自行挖穿（这就是「男中音下挖」的本体）；
     *   · 男中音走完本阶停下、或卡死超时，即重发下一阶，直到进入目标层。
     * 到达 → cancel 寻路 → 转 VAULT_RUN（与手动模式同一出口 enterVaultRunWithTargets）。
     * 共用：shaftTopY（陶瓦层探测）、cameDownViaShaft、DIG_TIMEOUT 超时跳过、脚下即宝库/流体的处置。
     */
    private void doDescendBaritone(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) return;
        // 换列重挖（tryRelocateShaft 已设 descendCol）：先用男中音走到该列顶端，再继续分阶下挖。
        if (descendCol != null) {
            BlockPos colGoal = new BlockPos(descendCol.getX(), Math.max(descendRoofY - 2, p.getBlockY()), descendCol.getZ());
            if (p.getBlockX() != descendCol.getX() || p.getBlockZ() != descendCol.getZ()) {
                ensurePathTo(client, colGoal);
                return;
            }
            cancelPathing();
            lastPathGoal = null;
            descendCol = null;
            phaseTimer = 0;
        }
        cameDownViaShaft = true; // 男中音挖下来的仍算「竖井」：回程可沿竖井甲飞（RISE_SHAFT）
        phaseTimer++;
        // —— 周期扫描：刷新「第一个红陶瓦」目标 + 记录陶瓦层（与手动模式同逻辑） ——
        if (phaseTimer == 1 || phaseTimer % DESCEND_SCAN_INTERVAL == 0) { // ★ 2.0.306：半径恢复 48 后频率降到 24 tick
            // ★ 2.0.307：全深度扫描——男中音下挖的 goal 是「第一个红陶瓦」，原 ±40 窗口在地表
            //   根本看不到陶瓦 ⇒ goal 恒为 null ⇒ 退化成「先往下挖一阶找标记」的盲目分阶下挖，
            //   用户观察到的「男中音下挖不带方向地往深处挖」即此。改全深度后落地即锁定目标列。
            List<TreasureTarget> near = scanDeepForMode(DESCEND_SCAN_RADIUS);
            BlockPos first = null;
            double best = Double.MAX_VALUE;
            for (TreasureTarget t : near) {
                BlockPos c = t.getRedCandlePos();
                if (c.getY() < shaftTopY) shaftTopY = c.getY();
                double d = Math.hypot(c.getX() - p.getX(), c.getZ() - p.getZ()); // 水平距离最近 = 下挖途中第一个遇到
                if (d < best) { best = d; first = c; }
            }
            if (first != null && !first.equals(descendBaritoneGoal)) {
                descendBaritoneGoal = first.toImmutable();
                cancelPathing();
                descendBaritoneSent = null; // 目标变了：允许立即重发
                String what = (mode == Mode.SPAWNER) ? "第一个试炼刷怪笼" : "第一个红陶瓦";
                sendChat("§e[fuyi] 男中音下挖：锁定" + what + " " + descendBaritoneGoal.toShortString()
                        + "，交由男中音分阶挖下去。");
            }
            // 脚下已经是密室目标方块 → 直接转室内循环（与手动模式同判）
            BlockState belowSt = client.world != null ? client.world.getBlockState(p.getBlockPos().down()) : null;
            if (belowSt != null && isChamberTargetBlock(belowSt)) {
                List<TreasureTarget> found = scanOrKnownTargets(VERIFY_RADIUS);
                if (!found.isEmpty()) { cancelPathing(); lastPathGoal = null; enterChamberRun(client, found); return; }
            }
        }
        // —— 到达目标层（脚底 Y ≤ 目标 Y+1，即已站在第一个目标上方）→ 转室内循环 ——
        int stopY = (descendBaritoneGoal != null) ? descendBaritoneGoal.getY()
                : (shaftTopY != Integer.MAX_VALUE ? shaftTopY : Integer.MAX_VALUE);
        if (stopY != Integer.MAX_VALUE && p.getBlockY() <= stopY + 1) {
            cancelPathing();
            lastPathGoal = null;
            releaseMoveKeys(client);
            List<TreasureTarget> found = scanOrKnownTargets(VERIFY_RADIUS);
            if (!found.isEmpty()) enterChamberRun(client, found);
            else skipChamberNoChamber(client);
            return;
        }
        // ★ 2.0.306 深度闸门（与手动模式同判）：从未探到任何陶瓦标记 + 脚底已低于密室层下界
        //   → 该列下方无密室，取消寻路并跳过。避免一路分阶挖到 bottomY+4(=-60)、以及干等 6 分钟超时。
        if (shaftTopY == Integer.MAX_VALUE && descendBaritoneGoal == null && p.getBlockY() < CHAMBER_MIN_Y) {
            cancelPathing();
            lastPathGoal = null;
            String what2 = (mode == Mode.SPAWNER) ? "仍未见试炼刷怪笼" : "仍未见红陶瓦";
            sendChat("§c[fuyi] 男中音下挖至 Y=" + p.getBlockY() + " " + what2 + "（已低于密室层下界 "
                    + CHAMBER_MIN_Y + "），判定该列无密室，跳过。");
            skipChamberNoChamber(client);
            return;
        }
        // —— 卡死检测：男中音「正在寻路」却长时间无位移（复用 descendStuck / digLastPos） ——
        boolean moving = digLastPos != null && p.getLerpedPos(1.0F).distanceTo(digLastPos) > 0.15;
        descendStuck = moving ? 0 : descendStuck + 1;
        digLastPos = p.getLerpedPos(1.0F);
        // —— 卡死诊断（仅无位移时触发，避免正常横向移动误判）：脚下碰宝库/流体/紫水晶 → 按手动模式同款处置 ——
        if (descendStuck > 20 && client.world != null) {
            BlockState below = client.world.getBlockState(p.getBlockPos().down());
            if (below.isOf(Blocks.VAULT) && mode == Mode.VAULT) { // 绝不挖穿宝库：就地转 VAULT_RUN
                cancelPathing();
                lastPathGoal = null;
                List<TreasureTarget> found = scanOrKnownTargets(VERIFY_RADIUS);
                if (!found.isEmpty()) { enterChamberRun(client, found); return; }
                skipChamberNoChamber(client);
                return;
            }
            if (mode == Mode.SPAWNER && below.isOf(Blocks.TRIAL_SPAWNER)) { // 清图：绝不挖穿刷怪笼，就地开始清图
                cancelPathing();
                lastPathGoal = null;
                List<TreasureTarget> found = scanOrKnownTargets(VERIFY_RADIUS);
                if (!found.isEmpty()) { enterChamberRun(client, found); return; }
                skipChamberNoChamber(client);
                return;
            }
            // ★★★ 2026-09-23（用户明确）：「男中音会自动避开水的，管他下面是什么都可以自动寻路，要什么干净列，
            //   要避开什么？」——男中音模式下**删除了**这里的「遇流体 → 找干净列 → 放弃本密室」与
            //   「遇紫水晶母岩 → 找干净列 → 放弃本密室」两条分支：
            //     · 男中音下挖是 Baritone 分阶 pathTo + allowBreak，水/岩浆/母岩/洞穴都由它自己绕或挖穿；
            //     · 而且 canRiseViaShaft() 对 BARITONE 恒 false（男中音根本没有竖井），"干净竖井列"这套
            //       判断在男中音路径上本来就是死逻辑（那是手动纯垂直模式才需要留 1×1 空柱）。
            //   卡死时唯一该做的事是「重发分阶 pathTo」（见下方 needReplan 分支），绝不放弃密室。
        }
        // —— 分阶下挖：goal = 第一个红陶瓦所在列，Y 每阶最多降 DESCEND_STAGE 格，最深到「陶瓦上方一格」 ——
        // ★★★ 2026-09-23（用户报「下挖每挖一次就重新计算」）：分阶基准必须取**上一次已下发的目标**，
        //   绝不能取玩家当前 Y。旧写法 `p.getBlockY() - DESCEND_STAGE` 会让目标随玩家自己下挖而每格一变
        //   ⇒ `!goal.equals(descendBaritoneSent)` 恒真 ⇒ 每挖掉一格就 cancel+pathTo 重算一次 A*
        //   （211024 日志：21:11:25→21:12:15 共 26 次 DESCEND pathTo，goal 的 y 从 50 一格一格跟到 2）。
        //   现在只有三种情况才重发：① 首次/目标被重置 ② 本阶确实走完（Baritone 空闲且已到本阶附近）
        //   ③ 卡死（且 Baritone 不在算路中）。
        int tx = (descendBaritoneGoal != null) ? descendBaritoneGoal.getX() : p.getBlockX();
        int tz = (descendBaritoneGoal != null) ? descendBaritoneGoal.getZ() : p.getBlockZ();
        int floorY = (client.world != null) ? client.world.getBottomY() + 4 : -60;
        int baseY = (descendBaritoneSent != null) ? descendBaritoneSent.getY() : p.getBlockY();
        int goalY = Math.max(floorY, baseY - DESCEND_STAGE);
        if (descendBaritoneGoal != null) {
            goalY = Math.max(descendBaritoneGoal.getY() + 1, goalY); // 最深只到「目标标记上方一格」
        }
        if (goalY > p.getBlockY()) goalY = p.getBlockY(); // 永不向上寻路（向上是 DIG_UP 的事）
        BlockPos goal = new BlockPos(tx, goalY, tz);
        // 本阶是否已走完：Baritone 已不再为它工作（走完/放弃）且玩家已经下到本阶附近
        boolean stageDone = descendBaritoneSent != null && !isBaritoneBusy()
                && p.getLerpedPos(1.0F).distanceTo(Vec3d.ofCenter(descendBaritoneSent)) <= 3.0;
        boolean stuckNow = descendStuck > 30 && !isBaritoneCalculating(); // 算路中不算卡死（否则会把在算的 A* 打断重来）
        boolean needReplan = phaseTimer == 1
                || descendBaritoneSent == null        // 首次 / 周期扫描把目标重置了（含锁定标记变化）
                || stageDone                          // 本阶走完 → 推进下一阶
                || (stuckNow && descendStageCd <= 0); // 真卡死 → 重发本阶
        if (needReplan) {
            if (stuckNow) {
                cancelPathing();
                sendChat("§9[fuyi] 男中音下挖卡死→重发 goal=(" + tx + "," + goalY + "," + tz + ") y=" + p.getBlockY());
                descendStuck = 0;
            }
            pathTo(client, goal);
            descendBaritoneSent = goal;
            descendStageCd = 15; // 重发冷却：防每 tick 重发 A* 风暴
        } else if (descendStageCd > 0) {
            descendStageCd--;
        }
        if (phaseTimer > DIG_TIMEOUT * 2) { // ★ 2.0.306：7200tick(6分钟) 太久；深度闸门已兜底，收到 2 倍
            cancelPathing();
            lastPathGoal = null;
            // ★ 2026-09-23：文案不再说"判定无密室"——已锁定目标时 skipChamberNoChamber 会拒绝判死并改成
            //   按已知目标继续（见其守卫），这里如实说明。
            sendChat("§c[fuyi] 男中音下挖超时（" + (DIG_TIMEOUT * 2 / 20) + " 秒未到目标层）→ 交回下挖重试"
                    + (hasLockedChamberTarget() ? "（已锁定目标，不判无密室）" : "。"));
            skipChamberNoChamber(client);
        }
    }

    /**
     * 落点闸门（req1）：判断玩家此刻是否踩在「真实地面」上。
     * 仅当脚下一格是实心、非空气、非流体、且不是树叶（树冠）时才算真实地面。
     * 落在树上（树叶）/空中（脚下方块为空气）一律视为「非真实地面」，不应开始下挖。
     */
    private boolean isOnRealGround(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null || p == null) return false;
        BlockPos below = p.getBlockPos().down();
        BlockState st = client.world.getBlockState(below);
        if (st.isAir()) return false;                       // 空中：脚下是空气
        if (!st.getFluidState().isEmpty()) return false;    // 水/流体上不算真地面
        if (st.getBlock() instanceof LeavesBlock) return false; // 树上（树叶）不算真地面（清障落地语义：需穿过树冠到实体地面）
        // ★ 2.0.309（用户问题1）：树干/原木/藤蔓与树叶同理——站在树干顶、树枝上同样不是「真实地面」，
        //   且该落点列必含原木 → 竖井选列必失败 → 旧逻辑会把整个密室当垃圾丢掉。一并转入清障下落。
        if (st.isIn(net.minecraft.registry.tag.BlockTags.LOGS)
                || st.getBlock() == net.minecraft.block.Blocks.VINE) return false;
        if (!st.isSolidBlock(client.world, below)) return false; // 非实心（活板门/地毯等）不算
        return true;
    }

    /** 脚上方第 1 格（站立时＝头部格）是否被方块占据 = 玩家是否被迫趴下（MC 的爬行/游泳姿态）。 */
    private boolean standSpaceBlocked(MinecraftClient client, ClientPlayerEntity p) {
        return standBlockedUp(client, p) != 0;
    }

    /**
     * 站立姿态被哪一格挡住（0 = 站得直）。
     * 判据：站立碰撞箱高 1.8 格，从脚底 y 一直到 y+1.8 都必须空。
     *   · 脚上方第 1 格（头部格）被占 → 趴下（最典型：1 格高的树冠夹缝/矮洞）；
     *   · 站在半砖/台阶/灵魂沙等「顶面高于整格 0.2 格」的方块上时，站立还要占用第 2 格的下半格。
     * 只报第 1 格/第 2 格，绝不去管更高的格——普通 2 格高空间里天花板就在第 2 格上方，那并不妨碍站立。
     */
    private int standBlockedUp(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null || p == null) return 0;
        BlockPos base = p.getBlockPos();
        if (!client.world.getBlockState(base.up(1)).isAir()) return 1;
        double frac = p.getY() - Math.floor(p.getY());
        if (frac > 0.2 && !client.world.getBlockState(base.up(2)).isAir()) return 2;
        return 0;
    }

    /**
     * ★ 2.0.309（用户问题1）：趴下/爬行（1 格高、站不起来）→ 破掉头顶那格，恢复站立空间。
     *
     * <p>为什么必须处理：Baritone 的寻路按「站立身高 1.8 格」做碰撞体检查，1 格高的空间一律判为不可通行
     * （isPathing 恒 false、玩家零位移）——这就是用户看到的「趴着就无法寻路到地面下挖」；玩家趴着也没法张鞘翅起飞。
     * 判据：脚所在格之上第 1 格（头部格）非空气 ⇒ 玩家被迫趴下。
     * 处理：Grim 安全方式（先发旋转包再破块）逐 tick 破掉该格，最多 HEADROOM 格即可恢复站立。
     *
     * @return true = 本 tick 已发出破块（调用方应直接 return，不要同时下发寻路/起飞/破脚下块）
     */
    private boolean ensureStandSpace(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null || p == null) return false;
        if (brokeThisTick) return false;                    // 本 tick 破块额度已被其它入口用掉（全局互斥锁）
        if (DV.of(McApi.class).isGliding(p)) return false;  // 滑翔中身体本来就是趴姿，正常
        if (p.isTouchingWater()) return false;              // 水里趴着是泳姿，正常
        if (!p.isOnGround()) return false;                  // 只在有落脚面时处理（空中下落不破块）
        int blockedUp = standBlockedUp(client, p);
        if (blockedUp == 0) return false;                   // 站得起来：无需处理
        BlockPos head = p.getBlockPos().up(blockedUp);
        BlockState hs = client.world.getBlockState(head);
        if (!isBreakableObstacle(client.world, head, hs)) return false; // 挡住的是不可破物（基岩/屏障/宝库）：交回原逻辑兜底
        equipBestTool(client, p, hs);
        lookAtBlockPacket(p, head);                         // 发包欺骗：破块前先让服务器看到指向该格的旋转（规避 Grim RotationBreak）
        client.interactionManager.updateBlockBreakingProgress(head, InteractionUtil.faceTowardPlayer(p, head));
        brokeThisTick = true;
        return true;
    }

    /**
     * ★ 2.0.309（用户问题1）：落点闸门（req1）的共用推进——「落点不是真实地面」期间只清障垂直下落，
     * 直到踩到真实地面**且站得直**（头部格为空）才交给 {@link #handleLanding} 开始选竖井下挖。
     *
     * <p>必须由 doFly 与 doTakeoff 两处共用：TAKEOFF 阶段被提前拦截落地时同样可能落在树上，
     * 而旧代码只有 doFly 认识 clearingToGround 标志 → TAKEOFF 阶段没人推进清障，玩家永远钉在树冠上。
     *
     * @return true = 本 tick 已由清障下落接管（调用方直接 return）
     */
    private boolean stepClearingToGround(MinecraftClient client) {
        if (!clearingToGround) return false;
        ClientPlayerEntity p = client.player;
        if (p == null) return true;
        clearObstructionBelow(client, p);
        if (isOnRealGround(client, p) && !standSpaceBlocked(client, p)) {
            clearingToGround = false;
            handleLanding(client); // 已到真实地面且能站直：正式开始选竖井下挖
        }
        return true;
    }

    // ------------------------------------------------------------------------
    // ★ 2.0.309（用户要求2）：起飞判线
    //
    // 用户原话：「当玩家起飞时，按照起飞的仰角射出一条判断线，当这条线上没有方块时，起飞，
    //            否则另寻别的空旷处起飞。」
    // 实现：起飞仰角固定取 ElytraFlight.TAKEOFF_PITCH（-45°，与 takeoff() 真实设的仰角同一常量），
    //       朝向取「目标密室方向」（与 ElytraFlight 的 desiredYaw=atan2(-dx,+dz) 同一套公式），
    //       从眼睛沿该方向以 0.25 格分辨率扫 TAKEOFF_RAY_LEN 格：
    //         · 线上无方块 → 放行起飞；顺手把玩家 yaw 摆到这条线上（takeoff() 只设仰角不设 yaw，
    //           初始烟花推力用的是玩家当时 yaw ⇒ 不摆的话「判的线」和「真飞的方向」不是同一条）；
    //         · 线上有方块 → 在 TAKEOFF_SPOT_R 内螺旋找「可站立真实地面 + 同仰角判线同样畅通」的空旷点，
    //           用 Baritone 走过去再从那里起飞；超时/找不到则原地起飞兜底（绝不卡死）。
    // ------------------------------------------------------------------------

    /**
     * ★ 2.0.309（用户要求2）：起飞判线推进。返回 true = 本 tick 已由判线/转场逻辑接管（调用方直接 return，不要调 flight.tick）。
     *
     * <p>★ 2.0.310（2026-09-19 21:25 实跑日志实证）的三处修正：
     * <ol>
     *   <li><b>判线畅通即放行</b>，并把 yaw 摆到判线上。</li>
     *   <li><b>被挡先「另寻空旷起飞点」</b>（用户要求）。但起飞点必须取<b>不含树叶的高度图</b>上的真实地面格——
     *       2.0.309 用 WORLD_SURFACE，站在树林里返回的是<b>树冠顶</b>，于是目标落在树冠上（用户看到的
     *       「男中音寻路目标在空中」），Baritone 又因树叶不可站立永远走不到 → 原地站 10 秒。
     *       现在再加两道硬闸门：连续 {@link #TAKEOFF_SPOT_STALL_TICKS} tick 无位移、或累计超过
     *       {@link #TAKEOFF_SPOT_TIMEOUT} tick 未到位 → 立刻放弃该点。</li>
     *   <li><b>就地疏通兜底</b>：空旷点找不到/走不到时，若阻挡就在手边（≤4.5 格）且可破，直接破掉它
     *       （每 tick 一格、纳入 brokeThisTick 互斥锁），最多 {@link #TAKEOFF_LINE_BREAK_MAX} 格；
     *       树叶瞬间破 —— 树冠上的正确解法是破开而不是在树林里来回找路。</li>
     * </ol>
     * 最后仍无解才「原地起飞兜底」，绝不空耗卡死。
     */
    private boolean stepTakeoffRunway(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null || p == null) return false;
        if (DV.of(McApi.class).isGliding(p)) return false;   // 已滑翔（爬升中）：判线只在「起飞那一刻」决定，不打断爬升
        // ★ 2.0.322（用户报「都起飞了还是在计算可达超时、还在计算路径」）：一旦离地（起跳/烟花拉起来/爬升中），
        //   立刻丢弃「空旷起飞点」——人已经飞了，不可能再走去那个地面点。旧逻辑虽然只在 isOnGround() 时*寻找*
        //   起飞点，但找到后若玩家随即离地，takeoffSpot 会一直留着 ⇒ 下方 takeoffSpot!=null 分支每 tick
        //   ensurePathTo(地面点)，而人在一百多格外的高空 ⇒ Baritone 反复算「不可达」A*、每 5 秒超时重发。
        if (!p.isOnGround() && takeoffSpot != null) {
            takeoffSpot = null;
            takeoffSpotTicks = 0;
            takeoffSpotStall = 0;
            takeoffSpotLastPos = null;
        }
        if (p.isTouchingWater()) return false;               // 水面/水中起飞走 ElytraFlight 的水面分支，判线无意义
        if (flight.isLandingNow()) return false;             // 飞行引擎已锁定降落：交给下方「提前拦截落地」处理，判线不插手

        float yaw = takeoffHeading(p);
        BlockPos hit = firstBlockingOnLine(client, p.getEyePos(),
                takeoffLook(yaw, ElytraFlight.TAKEOFF_PITCH), TAKEOFF_RAY_LEN);

        // ① 判线畅通 → 放行起飞（并把 yaw 摆到判线上）
        if (hit == null) {
            if (takeoffSpot != null) {
                sendChat("§6[fuyi] 改道途中起飞判线已畅通，就地起飞。");
            }
            takeoffSpot = null;
            takeoffSpotTicks = 0;
            takeoffSpotStall = 0;
            takeoffSpotLastPos = null;
            takeoffLineBreaks = 0;
            takeoffLineBreakTarget = null;
            takeoffRayWarned = false;
            aimTakeoffHeading(p, yaw);
            return false;
        }

        // ② 判线被挡 → 先按用户要求「另寻别的空旷处起飞」（仅在地面上时；空中交给 ③/④ 直接起飞）
        if (takeoffSpot == null && p.isOnGround()) {
            BlockPos alt = findOpenTakeoffSpot(client, p);
            if (alt != null) {
                takeoffSpot = alt;
                takeoffSpotTicks = 0;
                takeoffSpotStall = 0;
                takeoffSpotLastPos = p.getLerpedPos(1.0F);
                sendChat("§e[fuyi] 起飞判线被 " + hit.toShortString() + " 挡住（仰角 " + (int) ElytraFlight.TAKEOFF_PITCH
                        + "°、目标方向 " + TAKEOFF_RAY_LEN + " 格内有方块）→ 改道空旷起飞点 X=" + alt.getX()
                        + " Y=" + alt.getY() + " Z=" + alt.getZ() + "（距 " + String.format("%.1f",
                        Math.hypot(alt.getX() + 0.5 - p.getX(), alt.getZ() + 0.5 - p.getZ())) + " 格）。");
            }
        }
        if (takeoffSpot != null) {
            takeoffSpotTicks++;
            boolean moved = takeoffSpotLastPos == null
                    || p.getLerpedPos(1.0F).distanceTo(takeoffSpotLastPos) > 0.35;
            takeoffSpotLastPos = p.getLerpedPos(1.0F);
            takeoffSpotStall = moved ? 0 : takeoffSpotStall + 1;
            boolean atSpot = p.isOnGround()
                    && p.getBlockX() == takeoffSpot.getX() && p.getBlockZ() == takeoffSpot.getZ();
            if (atSpot || takeoffSpotStall > TAKEOFF_SPOT_STALL_TICKS || takeoffSpotTicks > TAKEOFF_SPOT_TIMEOUT) {
                if (atSpot) {
                    // 到了却仍被挡（站位/朝向与搜索时不一致）→ 落到 ③ 就地疏通，不再反复找点
                    sendChat("§e[fuyi] 已到空旷起飞点，但判线仍被 " + hit.toShortString() + " 挡住 → 转入就地疏通。");
                } else if (takeoffSpotStall > TAKEOFF_SPOT_STALL_TICKS) {
                    sendChat("§e[fuyi] 走向空旷起飞点连续 " + TAKEOFF_SPOT_STALL_TICKS
                            + " tick 无位移（该点走不到）→ 放弃改道，转入就地疏通。");
                } else {
                    sendChat("§e[fuyi] 前往空旷起飞点超时（" + TAKEOFF_SPOT_TIMEOUT + " tick）→ 放弃改道，转入就地疏通。");
                }
                takeoffSpot = null;
                takeoffSpotTicks = 0;
                takeoffSpotStall = 0;
                takeoffSpotLastPos = null;
            } else {
                ensurePathTo(client, takeoffSpot); // 目标钉在真实地面「站立格」，Baritone 才走得进去
                return true;
            }
        }

        // ③ 兜底：阻挡就在手边且可破（树叶/草/木/雪…）→ 就地破掉它疏通判线
        BlockState hst = client.world.getBlockState(hit);
        double reach = p.getEyePos().distanceTo(new Vec3d(hit.getX() + 0.5, hit.getY() + 0.5, hit.getZ() + 0.5));
        boolean sameTarget = hit.equals(takeoffLineBreakTarget);
        if (p.isOnGround() && reach <= 4.5 && isBreakableObstacle(client.world, hit, hst)
                && (sameTarget || takeoffLineBreaks < TAKEOFF_LINE_BREAK_MAX)) {
            if (brokeThisTick) return true; // 本 tick 破块额度已被其它入口占用：等下一 tick 再破
            if (!sameTarget) {
                takeoffLineBreakTarget = hit;
                takeoffLineBreaks++;
                if (takeoffLineBreaks == 1) {
                    sendChat("§e[fuyi] 判线被 " + hit.toShortString() + " 挡住且附近无合适空旷起飞点 → 就地破掉阻挡疏通判线（最多 "
                            + TAKEOFF_LINE_BREAK_MAX + " 格）。");
                }
            }
            equipBestTool(client, p, hst);
            lookAtBlockPacket(p, hit); // 发包欺骗：破块前先让服务器看到指向该格的旋转（规避 Grim RotationBreak）
            client.interactionManager.updateBlockBreakingProgress(hit, InteractionUtil.faceTowardPlayer(p, hit));
            brokeThisTick = true;
            return true;
        }

        // ④ 实在无解 → 原地起飞兜底（绝不卡死）
        if (!takeoffRayWarned) {
            takeoffRayWarned = true;
            sendChat("§e[fuyi] 起飞判线被 " + hit.toShortString() + " 挡住，且 " + TAKEOFF_SPOT_R
                    + " 格内没有判线畅通的空旷起飞点、眼前阻挡也无法就近破开 → 原地起飞兜底（可能蹭到方块）。");
        }
        aimTakeoffHeading(p, yaw);
        return false;
    }

    /** 起飞判线朝向：目标密室方向（与 ElytraFlight 的 desiredYaw=atan2(-dx,+dz) 同一套公式）。 */
    private float takeoffHeading(ClientPlayerEntity p) {
        return headingTo(p.getX(), p.getZ());
    }

    /** ★ 2.0.310：清空整套「起飞判线」状态（空旷起飞点 / 无位移计数 / 就地疏通预算）。 */
    private void resetTakeoffRunwayState() {
        takeoffSpot = null;
        takeoffSpotTicks = 0;
        takeoffSpotStall = 0;
        takeoffSpotLastPos = null;
        takeoffLineBreaks = 0;
        takeoffLineBreakTarget = null;
        takeoffRayWarned = false;
    }

    private float headingTo(double x, double z) {
        double dx = currentTargetX - x;
        double dz = currentTargetZ - z;
        return MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
    }

    /** 仰角+朝向 → 单位视线向量（MC 约定：(-sin(yaw)cos(pitch), -sin(pitch), cos(yaw)cos(pitch))）。 */
    private static Vec3d takeoffLook(float yawDeg, float pitchDeg) {
        double yaw = Math.toRadians(yawDeg);
        double pitch = Math.toRadians(pitchDeg);
        double cosP = Math.cos(pitch);
        return new Vec3d(-Math.sin(yaw) * cosP, -Math.sin(pitch), Math.cos(yaw) * cosP);
    }

    /** 把玩家朝向摆到判线方向：ElytraFlight.takeoff() 只设仰角(-45°)、不设 yaw，
     *  而初始烟花推力用的是玩家当时 yaw ⇒ 必须先把 yaw 摆到判线上，否则「判的那条线」与「真飞的方向」不是同一条。 */
    private void aimTakeoffHeading(ClientPlayerEntity p, float yaw) {
        p.setYaw(yaw);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), yaw, p.getPitch(), p.isOnGround());
    }

    /** 沿「起点 + 方向」以 0.25 格分辨率射线扫 len 格，返回第一个「方块」的坐标（无方块返回 null）。
     *  判据与蜡烛射线一致（非空气且非流体）：流体不算「方块」，起飞判线只关心会不会撞到方块。 */
    private BlockPos firstBlockingOnLine(MinecraftClient client, Vec3d from, Vec3d dir, double len) {
        if (client.world == null) return null;
        final double STEP = 0.25;
        for (double t = STEP; t <= len; t += STEP) {
            BlockPos bp = BlockPos.ofFloored(from.x + dir.x * t, from.y + dir.y * t, from.z + dir.z * t);
            BlockState st = client.world.getBlockState(bp);
            if (st.isAir() || !st.getFluidState().isEmpty()) continue;
            return bp;
        }
        return null;
    }

    /**
     * ★ 2.0.309（用户要求2）：起飞判线被挡时，在玩家周围 TAKEOFF_SPOT_R 内螺旋找「空旷起飞点」——
     *   ① 踩得到真实地面（非空气/非流体/非树叶原木）；② 站得直（该格与其上一格都是空气）；
     *   ③ 与玩家高差 ≤6 格（不走悬崖/深坑）；④ 从该点的眼睛、以同仰角朝目标再扫一次判线，必须无方块。
     * 返回该点的「站立格」（Y = 地表实心块之上那格，可直接作为 Baritone GoalBlock 目标）；找不到返回 null。
     *
     * <p>★ 2.0.310（日志实证）关键修正：站立格必须用 {@link Heightmap.Type#MOTION_BLOCKING_NO_LEAVES}
     * （不含树叶的高度图）取，绝不能用 WORLD_SURFACE——后者在树林里返回的是<b>树冠顶</b>，
     * 于是「空旷起飞点」落在树冠上（y=77/79，而地面在 y=72）：既不是真地面、Baritone 也无法站立，
     * 结果就是原地空等 10 秒（用户实测「卡在树上」「寻路目标在空中」的直接原因）。
     * 用不含树叶的高度图后，候选点天然落在真实地面上，树冠列会被下面的 LOGS/地面校验直接排除。
     */
    private BlockPos findOpenTakeoffSpot(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null) return null;
        for (int r = 1; r <= TAKEOFF_SPOT_R; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue; // 仅环上：由近到远
                    int x = p.getBlockX() + dx, z = p.getBlockZ() + dz;
                    // 站立格 = 「不含树叶」高度图给出的真实地面之上那一格（树冠被高度图忽略）
                    int feetY = client.world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x, z);
                    if (Math.abs(feetY - p.getBlockY()) > 6) continue; // 与玩家高差过大（悬崖/深坑/树冠顶）：不走
                    BlockPos feet = new BlockPos(x, feetY, z);
                    BlockState ground = client.world.getBlockState(feet.down());
                    if (ground.isAir() || !ground.getFluidState().isEmpty()) continue;            // 必须踩得到真实地面
                    if (ground.isIn(net.minecraft.registry.tag.BlockTags.LEAVES)
                            || ground.isIn(net.minecraft.registry.tag.BlockTags.LOGS)) continue;  // 树冠/树干列：不是空旷地
                    if (!client.world.getBlockState(feet).isAir()
                            || !client.world.getBlockState(feet.up()).isAir()) continue;          // 站得直（两格净空）
                    Vec3d eye = new Vec3d(x + 0.5, feetY + 1.62, z + 0.5);
                    float yaw = headingTo(x + 0.5, z + 0.5);
                    if (firstBlockingOnLine(client, eye, takeoffLook(yaw, ElytraFlight.TAKEOFF_PITCH),
                            TAKEOFF_RAY_LEN) == null) {
                        return feet; // 该点判线同样畅通 → 就是它
                    }
                }
            }
        }
        return null;
    }

    /** 下挖就位判定：脚下方块实心、非空气、非流体即可（**含树叶**）。
     *  与 isOnRealGround 的唯一区别：不把树叶排除——玩家若恰好站在树冠(树叶)上也应立即开始垂直下挖，
     *  而非被「非真地面」闸门卡死（竖井列可能落在树叶上，且下挖会破掉树叶继续下落，本就能正常处理）。
     *  清障落地(clearObstructionBelow)仍用 isOnRealGround 保持其「穿树冠」语义，二者互不影响。 */
    private boolean isStandingForDig(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null || p == null) return false;
        BlockPos below = p.getBlockPos().down();
        BlockState st = client.world.getBlockState(below);
        if (st.isAir()) return false;                       // 空中：脚下是空气
        if (!st.getFluidState().isEmpty()) return false;    // 水/流体上不算
        if (!st.isSolidBlock(client.world, below)) return false; // 非实心（活板门/地毯等）不算
        return true; // 树叶等实心方块也算可就位下挖
    }

    /**
     * 清障下落到真实地面（req1）：玩家降落在树上/空中时，每 tick 破掉脚下方块（树叶/土壤等可破物），
     * 锁定水平速度为零、视角朝下，让玩家纯垂直下落穿过树冠/空隙，直到 isOnRealGround 成立。
     * 与 doDescendVertical 的破块机制同源（Grim 安全），但只用于「清障落地」、不触发竖井扫描/VAULT 逻辑。
     */
    private void clearObstructionBelow(MinecraftClient client, ClientPlayerEntity p) {
        // 进食最高优先：自动吃时跳过清障破块，避免与 AutoEat 抢主手（req4）。
        if (SlotUtil.isEating(p)) {
            return;
        }
        // ★ 2.0.309（用户问题1）：穿树冠下落时玩家常被上层树叶压成趴姿（1 格高）。趴姿下
        //   ① 无法寻路、② 无法站立起飞、③ 单纯往下挖永远清不到头顶那一格（越挖越低、一直趴着）。
        //   故先破头顶那格把玩家撑起来（本 tick 不再破脚下，一格一 tick，Grim 安全）。
        if (ensureStandSpace(client, p)) {
            return;
        }
        cancelPathing();
        releaseMoveKeys(client);
        p.setVelocity(0.0, p.getVelocity().y, 0.0); // 锁定水平速度为零，杜绝任何水平漂移
        BlockPos below = p.getBlockPos().down();
        if (client.world == null) return;
        BlockState st = client.world.getBlockState(below);
        lookAtBlockPacket(p, below); // 视角恒定朝脚下方块（垂直）
        // ★ 用户 2026-08-18 #2：清障落地下挖也绝不直接挖穿宝库。
        if (st.isOf(Blocks.VAULT)) {
            clearingToGround = false;
            sendChat("§c[fuyi] 清障下落到真地面时遇宝库，放弃下挖本密室。");
            skipChamberNoChamber(client);
            return;
        }
        // ★ 2026-09-23（用户明确）：男中音模式下**遇流体不放弃密室**——水交给男中音自己绕/挖/踩
        //   （Baritone 的 pathTo + allowBreak 会处理），这里只保留手动纯垂直模式的"遇流体放弃"
        //   （手动靠 1×1 竖井下水会被淹，那是另一回事）。
        if (!st.getFluidState().isEmpty()) {
            if (DIG_MODE == AutoVault.DigMode.BARITONE) {
                return; // 男中音：水不阻挡下落，也不必放弃密室；落水后由飞行/落地逻辑接管
            }
            clearingToGround = false;
            sendChat("§c[fuyi] 清障下落到真地面时遇流体(" + st.getBlock() + ")，放弃下挖本密室。");
            skipChamberNoChamber(client);
            return;
        }
        if (st.isAir()) {
            return; // 自由落体到下个实体面（仅空气可穿过，绝不穿水/熔岩/宝库）
        }
        if (!isBreakableObstacle(client.world, below, st)) {
            // 不可破方块（基岩/黑曜石/屏障）：无法清障，放弃本密室
            clearingToGround = false;
            sendChat("§c[fuyi] 清障下落到真地面时遇不可破方块(" + st.getBlock() + ")，放弃下挖本密室。");
            skipChamberNoChamber(client);
            return;
        }
        if (!brokeThisTick) {
            equipBestTool(client, p, st);
            client.interactionManager.updateBlockBreakingProgress(below, InteractionUtil.faceTowardPlayer(p, below));
            brokeThisTick = true;
        }
    }

    /**
     * 判定某列 (x,z) 从 fromY 头顶往上是否「畅通直抵天空」：自 fromY+1 起连续 SHAFT_CLEAR_AIR
     * 格均为空气即认定为无遮挡（树下/岩檐/坑壁/浮岛等会在中途撞到非空气方块而返回 false）。
     * 用于竖井选列：保证下挖后能沿同一空柱原路返回地表。
     */
    private boolean isColumnClearAbove(MinecraftClient client, int x, int z, int fromY) {
        if (client.world == null) return true; // 世界未就绪时保守放行，由后续下挖兜底
        int air = 0;
        for (int y = fromY + 1; y <= 319; y++) {
            if (client.world.getBlockState(new BlockPos(x, y, z)).isAir()) {
                if (++air >= SHAFT_CLEAR_AIR) return true;
            } else {
                return false; // 中途撞到任意非空气方块（含树叶/水/岩）→ 视为遮挡
            }
        }
        return air >= SHAFT_CLEAR_AIR;
    }

    /**
     * 是否应沿竖井垂直起飞回地表。
     * 铁律（用户 2026-08-13）：只要记着竖井底坐标（shaftPos != null），无一例外竖井起飞；
     * 否则（无坐标）只在「玩家在地下里开启功能」这一唯一情况下才向上挖头顶（男中音），
     * 其他任何时候都不会走到 DIG_UP 回地表。
     * 不做任何「头顶是否畅通」推断——密室天花板是实心的，推断恒为 false，反而让本该竖井起飞的
     * 误走 DIG_UP，正是之前反复出问题的根因。坐标已持久化到磁盘，跨会话/重启从磁盘恢复即可。
     *
     * <p>★ 2.0.319（用户明确纠正）：「我调的模式可是男中音，本该什么都不用管直接挖到地表」——
     * <b>男中音(DIG_MODE=BARITONE)模式下永远不走竖井起飞</b>。原因：男中音下挖是「分阶 pathTo + allowBreak」，
     * 会为寻路横向调整 ⇒ 留下的常常是**斜井**，根本不存在一条竖直空柱；此时按旧铁律「有竖井记忆就竖井起飞」，
     * 就会出现在**密室内部对着天花板仰头起飞**（20260920_160109 日志实证：y=-15 在密室里被直接带进 RISE_SHAFT，
     * 16:02:07 打印「起飞入口-B（竖井起飞）」）。
     * 男中音模式的正解是：上挖同样交给 Baritone 的 {@code DIG_UP}（{@link #doDigUp} 在 BARITONE 下用
     * DESCEND_STAGE 分阶窗口、goal 钉在地表），即用户说的「什么都不用管、直接挖到地表」。
     * 只有手动纯垂直(MANUAL)模式才可能真的挖出 1×1 空柱，那才保留原铁律。</p>
     */
    private boolean canRiseViaShaft(MinecraftClient client) {
        if (DIG_MODE == AutoVault.DigMode.BARITONE) {
            return false; // ★ 2.0.319：男中音模式直接挖到地表，绝不用竖井起飞
        }
        return shaftPos != null;
    }

    /** ★ 2.0.319：统一的「回地表」阶段选择——男中音/无竖井 → DIG_UP（Baritone 挖到地表）；手动+有竖井 → RISE_SHAFT。 */
    private Phase ascendPhase(MinecraftClient client) {
        return canRiseViaShaft(client) ? Phase.RISE_SHAFT : Phase.DIG_UP;
    }

    /** 落点 (cx,cz) 头顶被遮挡时，在 SHAFT_SEARCH_R 半径内螺旋搜索第一个「头顶无遮挡」的列。 */
    private BlockPos findClearColumnAbove(MinecraftClient client, int cx, int cz) {
        for (int r = 1; r <= SHAFT_SEARCH_R; r++) {
            // 遍历半径为 r 的方形环（按螺旋顺序，优先近处）
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue; // 仅环上
                    int x = cx + dx, z = cz + dz;
                    ClientPlayerEntity p = client.player;
                    int headY = (p != null) ? p.getBlockY() : 320;
                    if (isColumnClearAbove(client, x, z, headY)) {
                        return new BlockPos(x, 0, z);
                    }
                }
            }
        }
        return null;
    }

    /** 用户 2026-08-20 #3/#7：下挖前先选一列「整条下挖路径无紫水晶母岩/流体」的干净列来挖，
     *  而不是挖到脏方块就放弃整个密室。在 maxRadius 半径内螺旋搜索（优先近处，maxRadius≤SHAFT_SEARCH_R）：
     *   ① 该列从地表下挖起点到 floorY 的每一格都不是 BUDDING_AMETHYST、不是流体、不是 VAULT、不是不可破物；
     *   ② 该列头顶到天空畅通（isColumnClearAbove，保证 RISE_SHAFT 能原路垂直起飞返回）；
     *  返回最佳干净列的 X/Z（Y=0）；找不到返回 null（由调用方回退到最高陶瓦列）。 */
    private BlockPos findCleanShaftColumn(MinecraftClient client, int cx, int cz, int floorY, int maxRadius) {
        if (client.world == null) return null;
        BlockPos best = null;
        int bestDist = Integer.MAX_VALUE;
        int lim = Math.min(maxRadius, SHAFT_SEARCH_R);
        for (int r = 0; r <= lim; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (r > 0 && Math.max(Math.abs(dx), Math.abs(dz)) != r) continue; // 仅环上（r=0 即中心列）
                    int x = cx + dx, z = cz + dz;
                    int dist = dx * dx + dz * dz;
                    if (dist > bestDist) continue; // 已找到更近的干净列，跳过更远列
                    if (!isShaftColumnClean(client, x, z, floorY)) continue;
                    if (columnHasLeavesOrLogs(client, x, z, floorY)) continue; // 该列有树叶/原木/藤蔓：不能作竖井（起飞/就位会被树冠或树干卡死）
                    if (!isColumnClearAbove(client, x, z, surfaceYAt(client, x, z) - 1)) continue;
                    best = new BlockPos(x, 0, z);
                    bestDist = dist;
                    if (r == 0) return best; // 中心列本身干净：直接采用，零水平移动最优
                }
            }
        }
        return best;
    }

    /** 该列从下挖起点(surfaceY-1)到 floorY 的每一格都不是紫水晶母岩、不是流体、不是宝库、不是不可破物；
     *  且整列所在区块已加载（未加载的区块 getBlockState 会返回空气导致误判为干净，必须排除）。 */
    private boolean isShaftColumnClean(MinecraftClient client, int x, int z, int floorY) {
        if (client.world == null) return false;
        if (!client.world.isChunkLoaded(x >> 4, z >> 4)) return false; // 区块未加载：无法核实，视为不干净
        int topY = surfaceYAt(client, x, z) - 1; // 地表站立块下方第一格 = 首个要破的方块
        if (topY < floorY) return false;
        for (int y = topY; y >= floorY; y--) {
            BlockState st = client.world.getBlockState(new BlockPos(x, y, z));
            if (st.isOf(Blocks.BUDDING_AMETHYST)) return false;          // 紫水晶母岩
            if (!st.getFluidState().isEmpty()) return false;             // 水/熔岩
            if (st.isOf(Blocks.VAULT)) return false;                     // 直接挖穿宝库（禁）
            if (st.isOf(Blocks.BEDROCK) || st.isOf(Blocks.BARRIER) || st.isOf(Blocks.OBSIDIAN)) return false; // 不可破物
        }
        for (int dx = -SHAFT_FLUID_BUFFER; dx <= SHAFT_FLUID_BUFFER; dx++) {
            for (int dz = -SHAFT_FLUID_BUFFER; dz <= SHAFT_FLUID_BUFFER; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nx = x + dx, nz = z + dz;
                if (!client.world.isChunkLoaded(nx >> 4, nz >> 4)) return false;
                int nTop = surfaceYAt(client, nx, nz) - 1;
                int hi = Math.max(topY, nTop);
                for (int y = hi; y >= floorY; y--) {
                    if (!client.world.getBlockState(new BlockPos(nx, y, nz)).getFluidState().isEmpty()) return false;
                }
            }
        }
        return true;
    }

    /** 该列从天空(319)到 floorY 是否存在树叶或原木（含树干/树枝）：存在则这一列不能作竖井。
     *  原因：起飞/就位会被树冠或树干卡死（用户 2026-08-26 实测：干净列上方有树叶→男中音寻路到树叶卡住、
     *  RISE_SHAFT 起飞被头顶树叶/树干阻挡）。区块未加载时保守放行，由 isShaftColumnClean 的未加载判定统一拒绝。 */
    private boolean columnHasLeavesOrLogs(MinecraftClient client, int x, int z, int floorY) {
        if (client.world == null) return false;
        if (!client.world.isChunkLoaded(x >> 4, z >> 4)) return false;
        for (int y = 319; y >= floorY; y--) {
            BlockState st = client.world.getBlockState(new BlockPos(x, y, z));
            if (st.isIn(net.minecraft.registry.tag.BlockTags.LEAVES)
                    || st.isIn(net.minecraft.registry.tag.BlockTags.LOGS)
                    || st.getBlock() == net.minecraft.block.Blocks.VINE) {
                return true;
            }
        }
        return false;
    }

    /** 下挖遇脏方块（紫水晶/水）时尝试换一列干净竖井重挖，而非放弃整个密室（用户 2026-08-20 #3/#7）。
     *  仅当玩家尚在竖井顶端附近（距落点地表 ≤ SHAFT_RELOCATE_DEPTH 格，即几乎还没下挖）时才换列——
     *  此时只需水平走到干净列顶端再垂直下挖，安全可行；一旦已挖出竖井（下方已成井、无法水平换列），
     *  返回 false 由调用方作为最后手段跳过。返回 true 表示已发起换列（已设 descendCol/shaftPos 并转入寻路就位）。 */
    private boolean tryRelocateShaft(MinecraftClient client, String reason) {
        ClientPlayerEntity p = client.player;
        if (p == null) return false;
        int standY = surfaceYAt(client, p.getBlockX(), p.getBlockZ());
        int depth = standY - p.getBlockY(); // 已下挖深度（地表站立块 Y - 玩家脚 Y）
        if (depth > SHAFT_RELOCATE_DEPTH) return false; // 已挖出竖井，无法就近水平换列
        int floorY = (shaftTopY != Integer.MAX_VALUE) ? shaftTopY : 0;
        BlockPos clean = findCleanShaftColumn(client, p.getBlockX(), p.getBlockZ(), floorY, SHAFT_SEARCH_R);
        if (clean == null) return false;
        descendCol = clean;
        shaftPos = clean;
        cameDownViaShaft = true;
        ProgressStore.saveShaftState(client, shaftPos, cameDownViaShaft);
        phaseTimer = 0;
        sendChat("§e[fuyi] 下挖遇" + reason + "，顶端附近找到干净竖井列 X=" + clean.getX() + " Z=" + clean.getZ() + "，改道前往该列顶端重挖。");
        return true;
    }

    /** 按方块类型选最佳工具：泥土/沙砾/沙/草等用铲，石/陶瓦/矿石等用镐；进食中不切。 */
    private void equipBestTool(MinecraftClient client, ClientPlayerEntity p, BlockState st) {
        if (SlotUtil.isEating(p)) return;
        boolean shovelBlock = st.isOf(Blocks.DIRT) || st.isOf(Blocks.COARSE_DIRT) || st.isOf(Blocks.ROOTED_DIRT)
                || st.isOf(Blocks.GRASS_BLOCK) || st.isOf(Blocks.PODZOL) || st.isOf(Blocks.MYCELIUM)
                || st.isOf(Blocks.GRAVEL) || st.isOf(Blocks.SAND) || st.isOf(Blocks.RED_SAND)
                || st.isOf(Blocks.SANDSTONE) || st.isOf(Blocks.RED_SANDSTONE) || st.isOf(Blocks.MUD)
                || st.isOf(Blocks.CLAY) || st.isOf(Blocks.SNOW_BLOCK) || st.isOf(Blocks.SOUL_SAND)
                || st.isOf(Blocks.SOUL_SOIL) || st.isOf(Blocks.DIRT_PATH) || st.isOf(Blocks.FARMLAND)
                || st.isOf(Blocks.PACKED_MUD) || st.isOf(Blocks.MUD_BRICKS);
        if (shovelBlock) {
            if (!p.getMainHandStack().isIn(ItemTags.SHOVELS)) SlotUtil.ensureShovelSlot1(client, p);
        } else {
            if (!p.getMainHandStack().isIn(ItemTags.PICKAXES)) SlotUtil.ensurePickaxeSlot1(client, p);
        }
    }

    /**
     * ★ 2.1.0：下挖到密室层后的统一入口 —— 按模式分流到「自动宝库」或「密室清图」的室内循环。
     * 外层框架（记录竖井最底格 → 起飞/补给/回程）两种模式完全一致。
     */
    private void enterChamberRun(MinecraftClient client, List<TreasureTarget> found) {
        if (mode == Mode.SPAWNER) enterSpawnerRun(client, found);
        else enterVaultRunWithTargets(client, found);
    }

    /** 辅助：整合 target 进入 VAULT_RUN */
    private void enterVaultRunWithTargets(MinecraftClient client, List<TreasureTarget> found) {
        // 记录竖井最底格坐标（下挖竖井实际到达的最深格 = 玩家当前位置），供 RISE_SHAFT 回程精准对齐，
        // 并在聊天栏打印（用户要求：下挖完成记录最底格，结束密室探索后寻路到此再起飞）。
        ClientPlayerEntity bottom = client.player;
        if (bottom != null) {
            shaftPos = new BlockPos(bottom.getBlockX(), bottom.getBlockY(), bottom.getBlockZ());
            ProgressStore.saveShaftState(client, shaftPos, cameDownViaShaft); // 更新竖井最底格到磁盘
            sendChat("§6[fuyi] 竖井最底格坐标已记录：X=" + bottom.getBlockX() + " Y=" + bottom.getBlockY()
                    + " Z=" + bottom.getBlockZ() + "（结束密室探索后将沿此列起飞回地表）。");
        }
        cancelPathing();
        flight.releaseKeys(client);
        targets.clear();
        for (TreasureTarget t : found) considerCandle(client, t);
        active = null;
        currentGoal = null;
        scanTimer = SCAN_INTERVAL;
        vaultPhaseTimer = 0;
        chamberWorked = false;
        phase = Phase.VAULT_RUN; // 2.0.124 修复：无条件转入 VAULT_RUN。considerCandle 从不改 phase => 原「if (phase != DESCEND_VERTICAL)」保护在 DESCEND_VERTICAL 时恒 false => phase 卡死在 DESCEND_VERTICAL => 每 tick 重调本函数 => 死循环(真卡死)。
        phaseTimer = 0;
        sendChat("§a[fuyi] 密室 #" + (chamberIndex + 1) + " 发现 " + found.size()
                + " 个陶瓦标记，开始清理（" + chamberBreakdown() + "）。");
    }

    // ============================================================================================
    // ★ 2.1.0「密室清图」室内循环
    // --------------------------------------------------------------------------------------------
    // 用户需求（原话要点）：
    //   · 外层框架与自动宝库**完全一样**（种子找密室 → 起飞 → 下挖 → 室内流程 → 自动补给 → 上挖 → 再起飞）。
    //   · 唯一不同是室内流程：男中音下挖的寻路目标 = 本密室内的**试炼刷怪笼**；进密室后依次前往所有刷怪笼。
    //   · 进入刷怪笼检测范围 → 刷怪笼转化为「不详试炼刷怪笼」；听到「充能」(detect_player) → 进入清怪模式
    //     （男中音寻路到怪物 + 杀戮光环击杀）；听到「开启」(open_shutter) → 男中音走到**不详刷怪笼顶部**
    //     吸取战利品。
    //   · 若听到复数个「充能」，必须等到**同样数量**的「开启」之后，才开始第一个战利品的收集
    //     （由既有的 spawnerSoundBalance 净计数保证）。
    //   · 一个刷怪笼走完 → 下一个（前往时目标是普通刷怪笼；清理完走到顶部时它已是不详刷怪笼）。
    //   · 全部处理完 → 自动补给 → 上挖 → 起飞去下一个密室。
    // ============================================================================================

    /** 走到离刷怪笼多少格内（进入 14 格检测范围并留足余量，保证触发/转化判定成立）。 */
    public static double SPAWNER_APPROACH_R = 4.0;
    /** 走到位后等待「转化成功 / 充能声」的最长 tick（超时则继续推进，绝不干等）。 */
    public static int SPAWNER_CONVERT_TIMEOUT = 140;
    /** 在刷怪笼顶部吸取战利品的停留 tick。 */
    public static int SPAWNER_LOOT_TICKS = 120;
    /** 单个刷怪笼的总超时 tick（兜底：卡住就跳下一个，绝不把整轮卡死）。 */
    public static int SPAWNER_TOTAL_TIMEOUT = 4000;
    /** 走到这个距离内才考虑喝不祥之瓶（保证试炼之兆生效时马上转化）。 */
    public static double SPAWNER_OMEN_R = 14.0;
    /** 清图时是否自动喝不祥之瓶（拿试炼之兆 → 刷怪笼转化为不详）。 */
    public static boolean AUTO_OMEN_DRINK = true;

    /** 进入「密室清图」室内循环：记录竖井最底格 → 记录本密室所有试炼刷怪笼 → 逐个处理。 */
    private void enterSpawnerRun(MinecraftClient client, List<TreasureTarget> found) {
        ClientPlayerEntity bottom = client.player;
        if (bottom != null) {
            shaftPos = new BlockPos(bottom.getBlockX(), bottom.getBlockY(), bottom.getBlockZ());
            ProgressStore.saveShaftState(client, shaftPos, cameDownViaShaft);
            // ★ 2026-09-23 照搬：男中音模式（canRiseViaShaft 恒 false）绝不出现「竖井」字样（用户明令）。
            if (canRiseViaShaft(client)) {
                sendChat("§6[fuyi] 竖井最底格坐标已记录：X=" + bottom.getBlockX() + " Y=" + bottom.getBlockY()
                        + " Z=" + bottom.getBlockZ() + "（清完本密室后将沿此列起飞回地表）。");
            } else {
                sendChat("§6[fuyi] 最底格坐标已记录：X=" + bottom.getBlockX() + " Y=" + bottom.getBlockY()
                        + " Z=" + bottom.getBlockZ() + "（男中音模式：清完本密室后直接向上挖回地表，不使用竖井）。");
            }
        }
        cancelPathing();
        flight.releaseKeys(client);
        releaseMoveKeys(client);
        // ★★★ 2026-09-23 照搬修正：与 enterVaultRunWithTargets 的「跨密室状态复位」逐条对齐。
        //   原先这里只有 cancelPathing()，残留的 currentGoal / detour / loot / retreating 会被主循环的
        //   两条看门狗（长算路闸门、久未接近目标）与 checkStuckMineHead 当成「当前目标」继续动手 ——
        //   表现为刚进密室就被往下挖阶段的旧目标（地表那一格/旧竖井列）拉走、或去挖头顶方块。
        active = null;
        targets.clear();
        currentGoal = null;
        vaultPhaseTimer = 0;
        goingToLoot = false;
        lootStaying = false;
        lootGoal = null;
        detourGoal = null;
        detourPath.clear();
        detourForce = false;
        detourSide = 1;
        detourFlips = 0;
        retreating = false;
        spawnerTargets.clear();
        // 以「离玩家远近」排序：先近后远，减少来回横跳。
        List<BlockPos> raw = new java.util.ArrayList<>();
        for (TreasureTarget t : found) {
            BlockPos c = t.getRedCandlePos();
            if (c != null && !raw.contains(c)) raw.add(c);
        }
        BlockPos pp = (bottom != null) ? bottom.getBlockPos() : BlockPos.ORIGIN;
        raw.sort(java.util.Comparator.comparingDouble(c -> c.getSquaredDistance(pp)));
        spawnerTargets.addAll(raw);
        spawnerIndex = 0;
        spawnerCurrent = null;
        spawnerStage = 0;
        spawnerStageTimer = 0;
        spawnerTimeoutTicks = 0;
        chamberWorked = false;
        scanTimer = SCAN_INTERVAL;
        phase = Phase.SPAWNER_RUN;
        phaseTimer = 0;
        if (spawnerTargets.isEmpty()) {
            sendChat("§c[fuyi] 密室 #" + (chamberIndex + 1) + " 半径内未扫到任何试炼刷怪笼，跳过本密室。");
            finishSpawnerChamber(client);
            return;
        }
        sendChat("§a[fuyi] 密室 #" + (chamberIndex + 1) + " 记录到 " + spawnerTargets.size()
                + " 个试炼刷怪笼，开始逐个清理（触发转化 → 听声清怪 → 顶部收取战利品）。");
    }

    /** 清图室内主循环：单个刷怪笼的三阶段（0=前往并触发转化，1=等清怪结束，2=顶部吸取战利品）。 */
    private void doSpawnerRun(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || client.world == null) return;
        // 进食最高优先：让路（与自动宝库一致）
        if (SlotUtil.isEating(p)) return;
        if (spawnerIndex >= spawnerTargets.size()) {
            finishSpawnerChamber(client);
            return;
        }
        BlockPos sp = spawnerTargets.get(spawnerIndex);
        if (spawnerCurrent == null || !spawnerCurrent.equals(sp)) {
            spawnerCurrent = sp;
            spawnerStage = 0;
            spawnerStageTimer = 0;
            spawnerConvertTicks = 0;
            spawnerOminousOk = false;
            spawnerDetectSeen = false;
            spawnerEjectTick = -1;
            spawnerLootTicks = 0;
            spawnerTimeoutTicks = 0;
            spawnerOmenWarned = false;
            cancelPathing();
            releaseMoveKeys(client);
            sendChat("§e[fuyi] 清图：前往试炼刷怪笼 " + sp.toShortString() + "（第 " + (spawnerIndex + 1)
                    + "/" + spawnerTargets.size() + " 个）。");
        }
        spawnerStageTimer++;
        spawnerTimeoutTicks++;
        BlockState st = client.world.getBlockState(sp);
        // 刷怪笼没了（被破坏/服务器移除）→ 下一个
        if (!fuyi.modid.treasure.TrialSpawnerScanner.isTrialSpawner(st)) {
            sendChat("§e[fuyi] 刷怪笼 " + sp.toShortString() + " 已不存在，跳过。");
            spawnerIndex++;
            spawnerCurrent = null;
            return;
        }
        boolean ominous = fuyi.modid.treasure.TrialSpawnerScanner.isOminous(st);
        if (ominous && !spawnerOminousOk) {
            spawnerOminousOk = true;
            sendChat("§a[fuyi] 刷怪笼 " + sp.toShortString() + " 已转化为不详试炼刷怪笼。");
        }
        double dist = p.getLerpedPos(1.0F).distanceTo(Vec3d.ofCenter(sp));

        // 总超时兜底：无论卡在哪一步，都别把整轮卡死。
        if (spawnerTimeoutTicks > SPAWNER_TOTAL_TIMEOUT) {
            sendChat("§e[fuyi] 刷怪笼 " + sp.toShortString() + " 处理超时（"
                    + (SPAWNER_TOTAL_TIMEOUT / 20) + " 秒），跳到下一个。");
            spawnerIndex++;
            spawnerCurrent = null;
            return;
        }

        switch (spawnerStage) {
            case 0 -> {
                // —— 阶段 0：男中音寻路到普通试炼刷怪笼，进入检测范围触发转化 ——
                if (dist > SPAWNER_APPROACH_R) {
                    // ★ 2026-09-23：试炼刷怪笼那一格站不上去（GoalBlock 不可达 → 卡在 4 格外、看门狗反复重发）。
                    //   改为「走到离刷怪笼 3 格内」，阶段判定用 SPAWNER_APPROACH_R(4) 收口。
                    ensurePathNearTo(client, sp, Math.max(1, (int) SPAWNER_APPROACH_R - 1));
                    spawnerConvertTicks = 0;
                } else {
                    if (isBaritoneBusy()) cancelPathing();
                    releaseMoveKeys(client);
                    spawnerConvertTicks++;
                }
                // 试炼之兆（不祥之瓶）是「转化为不详」的前提：没有就喝。
                ensureTrialOmen(client, p, dist);
                // 转化成功 / 听到充能（说明已被玩家激活并进入波次）→ 交给 KILL 清怪，之后进入阶段 2
                boolean ready = ominous || spawnerDetectSeen || spawnerConvertTicks > SPAWNER_CONVERT_TIMEOUT;
                if (ready && dist <= SPAWNER_APPROACH_R) {
                    spawnerStage = 1;
                    spawnerStageTimer = 0;
                    if (!spawnerDetectSeen && !ominous) {
                        sendChat("§e[fuyi] 刷怪笼 " + sp.toShortString()
                                + " 等待转化/充能超时（玩家可能缺少「试炼之兆」）→ 先按普通刷怪笼流程继续。");
                    }
                    AutoVaultLogFile.log("[清图] 阶段0完成 刷怪笼=" + sp.toShortString() + " 不详=" + ominous
                            + " 充能声=" + spawnerDetectSeen + " 距=" + String.format("%.1f", dist));
                }
            }
            case 1 -> {
                // —— 阶段 1：等清怪结束（充能声数 == 开启声数）。清怪本身由 KILL 阶段接管 ——
                // KILL 由 updateSoundKill 在听到充能声时切入；finishSoundKill 结束时会把我们丢回 SPAWNER_RUN。
                if (dist > SPAWNER_APPROACH_R * 2 && !soundKill) {
                    ensurePathNearTo(client, sp, Math.max(1, (int) SPAWNER_APPROACH_R - 1)); // 怪在外围时保持贴近刷怪笼
                }
                // 没有任何声音也没有不详形态（例如刷怪笼已在冷却/被别的玩家清过）→ 直接进入收取
                if (!soundKill && spawnerStageTimer > 60 && !spawnerDetectSeen) {
                    spawnerStage = 2;
                    spawnerStageTimer = 0;
                }
            }
            case 2 -> {
                // —— 阶段 2：男中音走到不详刷怪笼顶部（正上方）吸取战利品 ——
                BlockPos top = sp.up();
                boolean atTop = p.getBlockPos().equals(top)
                        || (p.isOnGround() && p.getBlockX() == top.getX() && p.getBlockZ() == top.getZ()
                            && Math.abs(p.getBlockY() - top.getY()) <= 1);
                if (!atTop && spawnerLootTicks == 0) {
                    ensurePathTo(client, top);
                } else {
                    if (isBaritoneBusy()) cancelPathing();
                    releaseMoveKeys(client);
                    spawnerLootTicks++;
                }
                // 收取判定：到顶后停留 SPAWNER_LOOT_TICKS；若期间还在喷物品(eject_item)，延后最多一倍。
                boolean ejectRecent = spawnerEjectTick >= 0 && (avLogTick - spawnerEjectTick) < 40;                boolean done = spawnerLootTicks > SPAWNER_LOOT_TICKS && !ejectRecent;
                if (done || spawnerLootTicks > SPAWNER_LOOT_TICKS * 2) {
                    chamberWorked = true; // ★ 2026-09-23 照搬：完整走完一个刷怪笼（含收完战利品）也算「本密室确实处理过」
                    sendChat("§a[fuyi] 刷怪笼 " + sp.toShortString() + " 战利品收取完毕（停留 "
                            + spawnerLootTicks + " tick），前往下一个。");
                    AutoVaultLogFile.log("[清图] 刷怪笼完成 " + sp.toShortString() + " 不详=" + spawnerOminousOk
                            + " 停留=" + spawnerLootTicks);
                    spawnerIndex++;
                    spawnerCurrent = null;
                }
            }
            default -> {
                spawnerStage = 0;
            }
        }
    }

    /** 清图收尾：一个密室的刷怪笼全部处理完 → 丢垃圾 → 自动补给 → 上挖/竖井起飞去下一个密室。 */
    private void finishSpawnerChamber(MinecraftClient client) {
        // 清图模式下不破拆刷怪笼（与自动宝库的 CLEAR_SPAWNERS 阶段不同），直接进补给/回地表流程。
        clearSpawnerQueue.clear();
        // ★★★ 2026-09-23 照搬修正（用户要求「全面照搬」）：以下收尾与自动宝库「密室完成」块
        //   （doVaultRun 的 chamberDone 分支，AutoVaultRunner.java:4033-4105）**逐条对齐**。原先清图只抄了
        //   declutterInventory + 补给判定两句，导致：
        //     ① 不写 visited / 不写 ProgressStore → findNearest 永远把刚清完的密室当最近未访问密室 → 无限飞回同一间；
        //     ② chamberExitReady 恒 false → 沿竖井飞出后旧竖井记忆永不清除；
        //     ③ 跨密室残留状态（currentGoal/detour/loot/retreating）不复位 → 被看门狗继续当目标用。
        BlockPos center = (chambers != null && chamberIndex < chambers.size())
                ? chambers.get(chamberIndex) : new BlockPos(currentTargetX, 0, currentTargetZ);
        visited.add(new BlockPos(center.getX(), 0, center.getZ()));
        ProgressStore.addDoneChamber(client, center); // 持久化，跨会话不再重飞
        chamberExitReady = true;                      // 本密室已清完，允许沿竖井飞出后清竖井记忆
        sendChat("§a[fuyi] 密室 #" + (chamberIndex + 1) + " 清图完成并标记（累计已访问 " + visited.size() + "）。");
        cancelPathing();
        releaseMoveKeys(client);
        active = null;
        targets.clear();
        currentGoal = null;
        goingToLoot = false;
        lootStaying = false;
        lootGoal = null;
        detourGoal = null;
        detourPath.clear();
        detourForce = false;
        detourSide = 1;
        detourFlips = 0;
        retreating = false;
        declutterInventory(client); // 清完一个密室顺手清背包
        chamberIndex++;
        if (chambers != null && chamberIndex >= chambers.size()) {
            sendChat("§a[fuyi] 本批 " + chambers.size() + " 个密室已清完，重新记录下一批。");
        }
        boolean needSupply = chamberWorked || chambersSinceSupply >= SUPPLY_EVERY_N || lowOnSupplies(client);
        if (needSupply) {
            chambersSinceSupply = 0;
            supplyPack.setBaseline(sessionCarryKeep);
            supplyPack.reset();
            deferSupplyAndAscend(client, "密室 #" + chamberIndex + " 清图完成");
        } else {
            chambersSinceSupply++;
            sendChat("§e[fuyi] 本密室未实际处理任何刷怪笼，跳过补给（距下次强制补给剩 "
                    + (SUPPLY_EVERY_N - chambersSinceSupply) + " 个密室）。");
            if (chambers == null || chamberIndex >= chambers.size()) {
                phase = Phase.SELECT;
            } else if (canRiseViaShaft(client)) {
                takeoffReason = "密室清图完成 → 沿竖井回地表";
                phase = Phase.RISE_SHAFT;
            } else {
                takeoffReason = "密室清图完成 → 挖掘回地表";
                phase = Phase.DIG_UP;
            }
        }
        phaseTimer = 0;
    }

    // ------------------------------------------------------------------ 试炼之兆（不祥之瓶）
    /**
     * 确保玩家带有「试炼之兆」：试炼刷怪笼只有被带试炼之兆的玩家靠近时才会转化为「不详」。
     * 有 AutoDrink（试炼模式）在跑时它已经处理；这里自带一份最小实现，避免清图依赖别的模块。
     */
    private void ensureTrialOmen(MinecraftClient client, ClientPlayerEntity p, double distToSpawner) {
        if (!AUTO_OMEN_DRINK) return;
        if (p.hasStatusEffect(StatusEffects.TRIAL_OMEN)) return;      // 已有试炼之兆
        if (p.hasStatusEffect(StatusEffects.BAD_OMEN)) return;        // 有不祥之兆时先别喝（与 AutoDrink 同约定）
        if (omenDrinking) {
            tickOmenDrink(client, p);
            return;
        }
        if (distToSpawner > SPAWNER_OMEN_R) return;                   // 还没走近，先别浪费
        if (client.world != null && client.world.getTime() < omenNextDrinkTick) return;
        int slot = findOminousBottleSlot(p);
        if (slot < 0) {
            if (!spawnerOmenWarned) {
                spawnerOmenWarned = true;
                sendChat("§e[fuyi] 清图：身上没有不祥之瓶，无法获得「试炼之兆」——刷怪笼不会转化为不详试炼刷怪笼。"
                        + "（可先用自动喝药/手动喝一瓶，或把不祥之瓶放进背包）");
            }
            return;
        }
        startOmenDrink(client, p, slot);
    }

    private int findOminousBottleSlot(ClientPlayerEntity p) {
        var inv = p.getInventory();
        for (int i = 0; i <= 40 && i < inv.size(); i++) {
            ItemStack s = inv.getStack(i);
            if (!s.isEmpty() && s.isOf(Items.OMINOUS_BOTTLE)) return i;
        }
        return -1;
    }

    private void startOmenDrink(MinecraftClient client, ClientPlayerEntity p, int localSlot) {
        if (client.interactionManager == null) return;
        // ★2.6.172：界面开着 / 客户端还挂着幽灵容器 → 不动主手（切槽与点击会被丢，且会跟玩家抢物品）
        if (client.currentScreen != null || fuyi.modid.supply.SlotUtil.foreignScreen(p)) return;
        int selLocal = DV.of(McApi.class).getSelectedSlot(p.getInventory());
        int selScreen = fuyi.modid.supply.SlotUtil.screenSlot(selLocal);
        omenDrinkFromScreen = -1;
        if (localSlot != selLocal && selScreen >= 0) {
            int fromScreen = fuyi.modid.supply.SlotUtil.screenSlot(localSlot);
            if (fromScreen >= 0) {
                int sync = p.playerScreenHandler.syncId;
                client.interactionManager.clickSlot(sync, fromScreen, 0, SlotActionType.PICKUP, p);
                client.interactionManager.clickSlot(sync, selScreen, 0, SlotActionType.PICKUP, p);
                client.interactionManager.clickSlot(sync, fromScreen, 0, SlotActionType.PICKUP, p);
                omenDrinkFromScreen = fromScreen;
            }
        }
        fuyi.modid.supply.UseKeyLock.acquire(OMEN_USE_KEY);   // ★2.6.172：引用计数持有，收尾只放自己这一份
        omenDrinking = true;
        omenDrinkTimer = 0;
        sendChat("§b[fuyi] 清图：喝下不祥之瓶以获得「试炼之兆」（刷怪笼转化为不详的前提）。");
    }

    private void tickOmenDrink(MinecraftClient client, ClientPlayerEntity p) {
        omenDrinkTimer++;
        boolean stopped = !p.isUsingItem();
        if ((omenDrinkTimer > 8 && stopped) || omenDrinkTimer > 36) finishOmenDrink(client, p);
    }

    private void finishOmenDrink(MinecraftClient client, ClientPlayerEntity p) {
        fuyi.modid.supply.UseKeyLock.release(OMEN_USE_KEY);   // ★2.6.172：不再直接 setPressed(false)（会打断 AutoEat 进食）
        if (omenDrinkFromScreen >= 0 && client.interactionManager != null) {
            int selScreen = fuyi.modid.supply.SlotUtil.screenSlot(DV.of(McApi.class).getSelectedSlot(p.getInventory()));
            if (selScreen >= 0) {
                int sync = p.playerScreenHandler.syncId;
                client.interactionManager.clickSlot(sync, omenDrinkFromScreen, 0, SlotActionType.PICKUP, p);
                client.interactionManager.clickSlot(sync, selScreen, 0, SlotActionType.PICKUP, p);
                client.interactionManager.clickSlot(sync, omenDrinkFromScreen, 0, SlotActionType.PICKUP, p);
            }
            omenDrinkFromScreen = -1;
        }
        omenDrinking = false;
        omenNextDrinkTick = (client.world != null ? client.world.getTime() : 0) + 40;
    }

    /** 沿记忆竖井垂直起飞回地表：对齐竖井列 → 换鞘翅 → 仰头-90° 爬升 → 到地表转 TAKEOFF。 */
    private void doRiseShaft(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) return;
        // ★ 修复(2026-08-18)：RISE_SHAFT 阶段不调用 ElytraFlight.tick，故装备切换冷却 equipSwapCooldown
        // 不会自然递减；若不在此每 tick 递减，落地换胸甲时设的冷却(=10)将一直卡住，
        // 导致 ensureElytraEquipped 找到鞘翅却永不发换装包 → 竖井起飞换不上鞘翅（服务端拒绝张鞘翅、原地跳死循环）。
        flight.tickEquipCooldown();
        // ★ 修正(2026-08-17)：shaftPos 为 null 时绝不能再伪造为「玩家当前位置」（那会让 dx/dz 恒 0 → 原地起飞）。
        // 先尝试按玩家所在列±2 重建竖井；重建失败则改 DIG_UP 挖掘回地表，安全兜底。
        // 竖井坐标写死：仅 enterVaultRunWithTargets 记录 + boot 从磁盘恢复。运行时不新设竖井。
        // shaftPos 为 null（如重启后磁盘无记录且玩家在密室内部）直接向上挖掘回地表，绝不再 new 一座竖井。
        if (shaftPos == null) {
            sendChat("§e[fuyi] 无竖井记忆（未从磁盘恢复），改向上挖掘回地表。");
            phase = Phase.DIG_UP;
            phaseTimer = 0;
            return;
        }
        // ★ 修正(用户 2026-08-17)：进入竖井回程即自动换鞘翅，不待水平对齐后才换——
        // 对齐阶段若因寻路/位置问题未能立即进入垂直起飞，也确保已穿鞘翅，避免「到了竖井却没换鞘翅、无法起飞」。
        flight.ensureElytraEquipped(client);
        // ★ 2.0.116（需求3）：补给失败走回竖井途中，若发现合适 3×3 补给地块，暂停走回、就地补给。
        //   仅在玩家仍贴地走回（未起飞滑翔、且未离地上升）时检测，避免打断垂直起飞。
        if (supplyReturning && !DV.of(McApi.class).isGliding(p) && p.getVelocity().y <= 0.3) {
            java.util.List<BlockPos> reg = findSupplyRegion33(client, p);
            if (!reg.isEmpty()) {
                BlockPos c = null;
                for (BlockPos cc : reg) {
                    if (!SpawnerAvoider.isNearSpawner(client, cc.up(), 10)) { c = cc; break; }
                }
                if (c != null) {
                    supplyReturning = false;
                    sendChat("§e[fuyi] 走回竖井途中发现合适补给地块，暂停走回、开始补给。");
                    phase = Phase.SUPPLY_SELECT;
                    phaseTimer = 0;
                    return;
                }
            }
        }
        // ★ 手动标记完成热键置位：强制先水平走回竖井底格，再起飞（用户要求「回到竖井」而非原地起飞）。
        // 即使玩家此刻恰好站在竖井列(dx/dz==0)，也发起一次 pathTo(shaftPos) 确认「走回竖井底格」动作发生，
        // 到位后再清标志、进入步骤2 沿竖井垂直起飞。自然完成路径 riseForceReturn=false，不受影响。
        if (riseForceReturn) {
            int fdx = shaftPos.getX() - p.getBlockX();
            int fdz = shaftPos.getZ() - p.getBlockZ();
            boolean atBottom = fdx == 0 && fdz == 0 && p.getBlockY() == shaftPos.getY();
            if (atBottom) {
                // ★ 2.0.124 修复：已回竖井底格（X/Z 对齐且脚底 Y==shaftPos.Y），直接微调居中、取代 re-pathTo 到自身坐标钉死。
                //   Baritone 的 GoalBlock 把玩家送到底格(自身坐标)即判定到达 => isPathing 立刻 false => 每 tick 重发 pathTo(自身) => 钉死不起飞。
                //   故在此分支内直接 cancelPathing + nudge 推入中心，清标志后下一 tick 进入垂直起飞（与落地修复同源）。
                double ox = Math.abs(p.getX() - (shaftPos.getX() + 0.5));
                double oz = Math.abs(p.getZ() - (shaftPos.getZ() + 0.5));
                if (ox < SHAFT_CENTER_EPS && oz < SHAFT_CENTER_EPS) {
                    riseForceReturn = false;
                    sendChat("§6[fuyi] 已走回竖井底格，沿竖井垂直起飞回地表。");
                } else {
                    // ★ 2.0.128：atBottom 已进竖井底格但未居中 → 看向洞心+前进推入列心（不再起跳）。
                    //   竖井底格为实心地面、与列心平齐，forward 走入即居中；jump 会在竖井内原地连跳、反致偏移复位。
                    cancelPathing();
                    lastPathGoal = null; // 手动接管，下次回远分支时立即重发寻路
                    releaseMoveKeys(client);
                    BlockPos center = new BlockPos(shaftPos.getX(), p.getBlockY(), shaftPos.getZ());
                    lookAtBlockPacket(p, center);
                    setKey(client.options.forwardKey, true);
                }
                return;
            }
            // 未回底格：先判是否已贴竖井边（|fdx|<=1 && |fdz|<=1）。
            // ★ 2.0.127 修复：竖井是 1 格宽空气柱，Baritone pathTo 送不进空气柱 → isPathing 每 tick 变 false
            //   → 每 tick 重发 pathTo → 玩家在竖井列与毗邻列间被拉扯往复（"后退"=Baritone 重试前回退）。
            //   已贴边则改手动看向洞心+前进+起跳跨入竖井列，杜绝死循环；仅离竖井列>1 格才保留 pathTo 走回。
            if (Math.abs(fdx) <= 1 && Math.abs(fdz) <= 1) {
                cancelPathing();
                lastPathGoal = null; // 手动接管，下次回远分支时立即重发寻路
                releaseMoveKeys(client);
                BlockPos center = new BlockPos(shaftPos.getX(), p.getBlockY(), shaftPos.getZ());
                lookAtBlockPacket(p, center);
                // ★ 2.0.128：仅前进走入竖井列，不再起跳。竖井与毗邻列在 shaftPos.Y 层平齐，
                //   forward 走到边界即踩空/踩入竖井列，jump 反令玩家在毗邻列地面连跳、落回原列。
                setKey(client.options.forwardKey, true);
                return;
            }
            // 离竖井列 >1 格：正常走回竖井（Baritone 寻路）。2.0.130：改用 ensurePathTo，同目标只发一次，
            // 避免每 tick 重置 Baritone 路径计算导致玩家冻结/零位移（与 doDescendVertical 同源）。
            ensurePathTo(client, new BlockPos(shaftPos.getX(), shaftPos.getY(), shaftPos.getZ()));
            return;
        }
        // 步骤1：水平对齐竖井列（必须严格站进竖井列 dx==0 && dz==0，否则在竖井旁仰头起飞会被井壁挡住、爬不上去）
        int dx = shaftPos.getX() - p.getBlockX();
        int dz = shaftPos.getZ() - p.getBlockZ();
        if (dx != 0 || dz != 0) {
            riseShaftTakeoffAnnounced = false; // 仍在水平对齐竖井列，重置起飞标签，待对齐完成进入垂直起飞时再打印一次
            if (Math.abs(dx) <= 1 && Math.abs(dz) <= 1) {
                // 已紧贴竖井边缘：GoalBlock 对「1 格宽竖井」常停在洞边下不来，改手动看向洞心并前进走入竖井列
                cancelPathing();
                lastPathGoal = null; // 手动接管，下次回远分支时立即重发寻路
                releaseMoveKeys(client);
                BlockPos center = new BlockPos(shaftPos.getX(), p.getBlockY(), shaftPos.getZ());
                lookAtBlockPacket(p, center);
                setKey(client.options.forwardKey, true);
                // ★ 2.0.126：起跳跨越邻列->空柱边界。竖井是 1 格宽空气柱，玩家站在邻列实心块上、水平前进会被
                //   邻列方块侧面挡住、过不去；起跳离地后碰撞箱不再被邻列侧面卡，能越过边界落进竖井列。
                setKey(client.options.jumpKey, p.isOnGround());
            } else {
                // ★ 2.0.130：改用 ensurePathTo，同目标只发一次，避免每 tick 重置 Baritone 路径计算导致冻结/零位移。
                //   寻路目标钉在竖井「最底格」(shaftPos 真实 Y)：竖井是贯通空柱，用玩家当前 Y(悬空柱中段) 下方仍是空气、
                //   无落脚实心块 → Baritone 找不到路径；用 shaftPos.getY() 钉在最底格(下方实心落地块)，玩家走回即对齐起飞。
                ensurePathTo(client, new BlockPos(shaftPos.getX(), shaftPos.getY(), shaftPos.getZ()));
            }
            return;
        }
        // ★ 修正(2.0.92)：水平已对齐竖井列，但必须站在竖井底格上表面正中心才垂直起飞。
        //   未居中则 nudge 微调到列心（见下方 riseCentered 分支，2.0.120 起改用 nudge 替代 re-pathTo 钉死）。
        boolean riseCentered = Math.abs(p.getX() - (shaftPos.getX() + 0.5)) < SHAFT_CENTER_EPS
                && Math.abs(p.getZ() - (shaftPos.getZ() + 0.5)) < SHAFT_CENTER_EPS;
        if (!riseCentered) {
            // ★ 2.0.126：水平已对齐竖井列、脚底未居中 → 看向洞心 + 前进 + 起跳，把玩家直接推入列心并跨入空柱；
            //   弃用 nudgeToColumnCenter：玩家正对竖井轴时 offset 在前向投影≈0、被当成右/左 strafe 推回毗邻列，
            //   与上面的边缘分支互相打架 → 在竖井格与毗邻格之间反复寻路（日志 L134~L921 实证）。
            //   看向中心保证「前进永远指向列心」：即便单 tick 越过中心，下一 tick 仍朝中心拉回 → 稳定收敛、不振荡。
            cancelPathing();
            releaseMoveKeys(client);
            BlockPos center = new BlockPos(shaftPos.getX(), p.getBlockY(), shaftPos.getZ());
            lookAtBlockPacket(p, center);
            setKey(client.options.forwardKey, true);
            setKey(client.options.jumpKey, p.isOnGround());
            return;
        }
        cancelPathing();
        releaseMoveKeys(client);
        if (!flight.ensureElytraEquipped(client)) { sendChat("§c[fuyi] 没有鞘翅，无法竖井起飞"); stop(); return; }
        if (!flight.hasFireworks(client)) { sendChat("§c[fuyi] 没有烟花，无法竖井起飞"); stop(); return; }
        int surfaceMin = surfaceYMinAround(client, p.getBlockX(), p.getBlockZ());
        // 步骤3：已升至地表高度 → 转地表起飞。
        // 重要：RISE_SHAFT 走的是「自己挖下来的竖井」——竖井本身是贯通的空柱，玩家只需对齐竖井列、沿空柱垂直起飞，
        // 既不判 hasHeadroom（那是 DIG_UP 未知地形上挖的概念，套到已知竖井上会误判「未到地表」而卡死），
        // 也绝不向上挖头顶（用户明确要求：回到挖下来的竖井、沿空柱飞上去，不是再挖一条）。
        if (p.getY() >= surfaceMin - 1.0) {
            releaseMoveKeys(client);
            setKey(client.options.jumpKey, false);
            cancelPathing();
            shaftPos = null;
            cameDownViaShaft = false; // 已沿竖井回到地表，复位「经竖井挖下」标记
            // ★ 2.0.118：仅当「本密室最后一个宝库已开完(chamberExitReady) 且 确从竖井飞出」才清持久化竖井记忆；
            //   中途关闭/补给走回/未清完即离场等情况绝不清（记忆跨 stop/start 保留，重开恢复竖井、不伪造坐标）。
            if (chamberExitReady) {
                ProgressStore.clearShaftState(client); // 本密室已清完并飞出，清持久化状态
                chamberExitReady = false;
                sendChat("§e[fuyi] 本密室已清完并沿竖井飞出，已清除竖井记忆。");
            } else {
                sendChat("§e[fuyi] 已沿竖井回地表（中途离场，竖井记忆保留，下次重开会恢复）。");
            }
            if (chambers == null || chamberIndex >= chambers.size()) {
                phase = Phase.SELECT;
                sendChat("§e[fuyi] 已沿竖井回地表，重新检索附近密室。");
            } else {
                currentTargetX = chambers.get(chamberIndex).getX();
                currentTargetZ = chambers.get(chamberIndex).getZ();
                takeoffReason = "沿竖井回地表 → 地表起飞前往下一密室";
                clearGroundPathing("进入起飞（竖井回地表）"); // ★ 2.0.322
                phase = Phase.TAKEOFF;
                takeoffAnnounced = false; // 重置起飞入口-A 标签：下次进入 TAKEOFF 重新打印一次
                sendChat("§e[fuyi] 已沿竖井回地表，准备起飞前往下一密室 #" + (chamberIndex + 1)
                        + "  X=" + currentTargetX + "  Z=" + currentTargetZ + "。");
            }
            phaseTimer = 0;
            return;
        }
        // 步骤2：垂直起飞 -90°，持续补烟花爬升（沿竖直井空柱上升，不挖头顶、不判净空）
        // 起飞入口-B（竖井起飞）：判断=已水平对齐竖井列(dx==dz==0，前段已严格对齐) 且 仍低于地表(y<surfaceMin-1) → 不靠 ElytraFlight，原地仰头-90°+补烟花垂直起飞。
        boolean gliding = DV.of(McApi.class).isGliding(p);
        if (!gliding) {
            if (!riseShaftTakeoffAnnounced) {
                riseShaftTakeoffAnnounced = true;
                sendChat("§6[fuyi] 起飞入口-B（竖井起飞）：业务原因=[" + takeoffReason + "] 判断=已对齐竖井列(|dx|≤1,|dz|≤1) 且 仍低于地表(y=" + (int) p.getY() + "<surfaceMin-1) → 原地仰头-90°垂直起飞（不借ElytraFlight）");
            }
        }
        if (!gliding) {
            p.setPitch(-90f);
            setKey(client.options.jumpKey, p.isOnGround());
            if (p.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)
                    && p.getVelocity().y > 0.0 && client.getNetworkHandler() != null) {
                client.getNetworkHandler().sendPacket(
                        new ClientCommandC2SPacket(p, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
                // 初始烟花推力
                for (int i = 0; i < p.getInventory().size(); i++) {
                    if (p.getInventory().getStack(i).isOf(Items.FIREWORK_ROCKET)) {
                        int sel = DV.of(McApi.class).getSelectedSlot(p.getInventory());
                        client.interactionManager.clickSlot(p.playerScreenHandler.syncId,
                                SlotUtil.screenSlot(i), sel, SlotActionType.SWAP, p);
                        if (p.getMainHandStack().isOf(Items.FIREWORK_ROCKET) && client.interactionManager != null) {
                            client.interactionManager.interactItem(p, Hand.MAIN_HAND);
                        }
                        break;
                    }
                }
            }
            DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), p.getYaw(), -90f, p.isOnGround());
            return;
        }
        setKey(client.options.jumpKey, false);
        p.setPitch(-90f);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), p.getYaw(), -90f, p.isOnGround());
        if (p.getVelocity().y < 0.3) {
            for (int i = 0; i < p.getInventory().size(); i++) {
                if (p.getInventory().getStack(i).isOf(Items.FIREWORK_ROCKET)) {
                    int sel = DV.of(McApi.class).getSelectedSlot(p.getInventory());
                    client.interactionManager.clickSlot(p.playerScreenHandler.syncId,
                            SlotUtil.screenSlot(i), sel, SlotActionType.SWAP, p);
                    if (p.getMainHandStack().isOf(Items.FIREWORK_ROCKET) && client.interactionManager != null) {
                        client.interactionManager.interactItem(p, Hand.MAIN_HAND);
                    }
                    break;
                }
            }
        }
    }

    // DESCEND_CHAMBER 死代码(legacy 男中音直挖到密室入口 y=-20)已删除（2.0.107）；下挖统一走 DESCEND_VERTICAL 纯手动。

    /**
     * 判定「实际无密室」（**从未探到过任何标记**、一路挖到底仍无）时调用：标记该目标已访问
     * （避免反复重飞同一假密室），并直接前往下一密室 / 重新选点——【绝不触发补给/装备修补】。
     *
     * <p>★ 2026-09-23（用户明确）：「难道我们不是谈论已经发现密室的情况？」——本方法**只允许**用于
     * "本次落地从未锁定过任何目标"的情形。一旦地表全深度扫描确认过密室存在（descendKnownTargets /
     * shaftTopY / descendBaritoneGoal 任一非空），就绝不允许把这座密室判成"不存在"并写盘：
     * 那会把下挖遇到的水、紫水晶、近距扫描为空、卡死超时这类**局部失败**升级成**永久结论**
     * （142720 就是这样丢了一间地表扫描已确认 16 个标记的密室）。</p>
     */
    private void skipChamberNoChamber(MinecraftClient client) {
        // ★★★ 守卫：已锁定目标 → 一律不判死，改用「已锁定的地表扫描清单」直接进室内流程；没有清单就继续下挖。
        if (hasLockedChamberTarget()) {
            if (!descendKnownTargets.isEmpty()) {
                List<TreasureTarget> known = new ArrayList<>(descendKnownTargets);
                sendChat("§e[fuyi] 已锁定密室目标（地表扫描到 " + known.size()
                        + " 个标记），不判「无密室」→ 直接按已知标记进入室内流程。");
                AutoVaultLogFile.log("[descent] 拒绝判无密室：改用已锁定目标 " + known.size() + " 个");
                cancelPathing();
                lastPathGoal = null;
                enterChamberRun(client, known);
                return;
            }
            sendChat("§e[fuyi] 已锁定密室目标层（下挖目标 y=" + shaftTopY
                    + "），不判「无密室」；取消寻路、复位计时后继续按已知目标下挖。");
            AutoVaultLogFile.log("[descent] 拒绝判无密室：已锁定目标层 y=" + shaftTopY);
            cancelPathing();
            lastPathGoal = null;
            descendStuck = 0;
            descendStageCd = 0;
            phaseTimer = 0;
            return;
        }
        BlockPos bad = new BlockPos(currentTargetX, 0, currentTargetZ);
        visited.add(bad);
        ProgressStore.addDoneChamber(client, bad); // 持久化，跨会话不再重飞（若确实有误可用 /fuyi reset 重新核对）
        chamberIndex++;
        sendChat("§e[fuyi] 判定坐标 X=" + currentTargetX + " Z=" + currentTargetZ
                + " 实际无密室（种子预测偏差/该结构未生成），已跳过、不再重飞。"
                + "如认为有误可用 /fuyi reset 重新核对。");
        if (chambers == null || chamberIndex >= chambers.size()) {
            phase = Phase.SELECT; // 本批耗尽，重新记录下一批（自动过滤海洋）
        } else {
            takeoffReason = "实际无密室(种子偏差/结构未生成) → 跳过换下一密室";
            phase = ascendPhase(client); // ★ 2.0.319：男中音→DIG_UP（Baritone 挖到地表）；手动+有竖井→RISE_SHAFT
        }
        phaseTimer = 0;
    }

    /**
     * 测试/跳关热键：立即把当前密室标记为完全探索完毕，前往下一个密室。
     * 语义 = 复用自然完成密室的状态复位（cancelPathing / targets.clear / currentGoal=null 等，
     * 避免残留把玩家往上一密室带），但不走「清刷怪笼→补给」后处理，直接去下一密室。
     * 可在任意阶段按下：地下走竖井回地表再飞新目标；空中因已在地表上方、doRiseShaft 末尾(L1459)
     * 会从 chambers.get(chamberIndex) 刷新 currentTargetX/Z，目标坐标不会错。
     */
    /**
     * ★ 2026-09-23 照搬：清图室内循环的状态复位——热键跳关 / 换密室时调用，
     * 避免上一间的刷怪笼队列、阶段机与声音净计数残留到下一间（原先 forceFinishChamber 只复位宝库状态）。
     */
    private void resetSpawnerRunState() {
        spawnerTargets.clear();
        spawnerIndex = 0;
        spawnerCurrent = null;
        spawnerStage = 0;
        spawnerStageTimer = 0;
        spawnerConvertTicks = 0;
        spawnerOminousOk = false;
        spawnerDetectSeen = false;
        spawnerEjectTick = -1;
        spawnerLootTicks = 0;
        spawnerTimeoutTicks = 0;
        spawnerOmenWarned = false;
        soundKill = false;
        spawnerSoundBalance = 0;
        soundDetectTimer = 0;
        lastSpawnerPos = null;
    }

    public void forceFinishChamber(MinecraftClient client) {
        if (!running) {
            sendChat("§e[fuyi] 手动完成：" + ((mode == Mode.SPAWNER) ? "密室清图" : "自动宝库") + "未运行，忽略。");
            return;
        }
        if (chambers == null || chamberIndex >= chambers.size()) {
            sendChat("§e[fuyi] 手动完成：当前无待处理密室，回地表后重新检索下一批。");
            cancelPathing();
            active = null;
            targets.clear();
            currentGoal = null;
            if (mode == Mode.SPAWNER) resetSpawnerRunState(); // ★ 2026-09-23：清图状态一并复位
            flight.releaseKeys(client);
            // ★ 2.0.319：男中音模式走 DIG_UP（Baritone 直接挖到地表），不搞「走回竖井再起飞」
            boolean viaShaft = canRiseViaShaft(client);
            takeoffReason = viaShaft ? "手动标记完成（本批已尽）→ 沿竖井回地表重新检索"
                                     : "手动标记完成（本批已尽）→ 向上挖掘回地表重新检索";
            riseForceReturn = viaShaft; // 仅竖井回程需要「先走回竖井底格」；DIG_UP 不需要
            phase = ascendPhase(client);
            phaseTimer = 0;
            return;
        }
        BlockPos center = chambers.get(chamberIndex);
        visited.add(new BlockPos(center.getX(), 0, center.getZ()));
        ProgressStore.addDoneChamber(client, center); // 持久化，跨会话不再重飞
        sendChat("§a[fuyi] §l手动标记密室 #" + (chamberIndex + 1) + " (X=" + center.getX()
                + " Z=" + center.getZ() + ") 为完全探索完毕，立即前往下一密室。");
        // —— 复用自然完成的跨密室状态复位 ——
        cancelPathing();
        active = null;
        targets.clear();
        currentGoal = null;
        goingToLoot = false;
        lootStaying = false; // ★ 2.0.312：跨密室复位时连「停留吸取」一起清，避免残留停留卡住新密室
        lootGoal = null;
        detourGoal = null;
        detourPath.clear();
        detourForce = false;
        detourSide = 1;
        detourFlips = 0;
        retreating = false;
        // 清掉可能残留的「听刷怪笼声清怪」战斗上下文，避免下一密室被本室的 stale 标记干扰。
        soundKill = false;
        spawnerSoundBalance = 0;
        soundDetectTimer = 0;
        if (mode == Mode.SPAWNER) resetSpawnerRunState(); // ★ 2026-09-23：清图状态一并复位
        chamberIndex++;
        phaseTimer = 0;
        flight.releaseKeys(client); // 清落地锁定等飞行残留状态
        // 统一走竖井回地表分支（空中会因已在地表上方立即转 TAKEOFF 飞新目标）。
        // 竖井坐标写死：仅下挖完成时记录 + boot 从磁盘恢复，运行时不新设。shaftPos 为 null 时
        // canRiseViaShaft 为假 → 下方 else 分支 DIG_UP 挖掘回地表，不会原地起飞也不会新建竖井。
        if (canRiseViaShaft(client)) {
            // 经竖井挖下来：走回竖井、沿竖井垂直起飞回地表（用户要求的「原样走回竖井」）。
            riseForceReturn = true; // 强制先走回竖井底格再起飞，杜绝「原地起飞」
            if (chambers == null || chamberIndex >= chambers.size()) {
                takeoffReason = "本批密室已全部处理完（含手动完成）→ 沿竖井回地表重新检索";
                phase = Phase.RISE_SHAFT; // 沿竖井回地表后再由 doRiseShaft 步骤3 转 SELECT 重新检索（不直接 SELECT 致地下向上挖穿）
                sendChat("§e[fuyi] 本批密室已全部处理完（含手动完成），沿竖井回地表后重新检索下一批。");
            } else {
                takeoffReason = "手动标记完成 → 沿竖井回地表前往下一密室";
                phase = Phase.RISE_SHAFT;
            }
        } else {
            // 非经竖井挖下来（如空中/未落地直接标记、无真实竖井）：挖掘回地表，
            // 由 DIG_UP 在地表再决定 SELECT（重新检索）/ TAKEOFF（前往下一密室）。
            takeoffReason = "手动标记完成 → 挖掘回地表";
            phase = Phase.DIG_UP;
            sendChat("§e[fuyi] 当前非经竖井挖下（无竖井），改挖掘回地表。");
        }
    }

    /** 2.0.53：背包食物是否偏低（按库存触发补给的依据之一）。仅用于「多触发补给」，不会减少补给。 */
    private boolean lowOnSupplies(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return false;
        }
        int food = 0;
        for (net.minecraft.item.ItemStack s : DV.of(McApi.class).getMainStacks(p.getInventory())) {
            if (DV.of(FoodDetector.class).isFood(s)) {
                food += s.getCount();
            }
        }
        return food < 24;
    }

    private void doVaultRun(MinecraftClient client) {
        // 清怪模式(soundKill)激活期间：VAULT_RUN 完全让路——不处理蜡烛、不开宝库、不寻路，
        // 避免「还在打怪却去处理蜡烛、因刷怪笼激活导致无法到达蜡烛而 SKIP 并放弃宝库」。
        // 本 tick 由 updateSoundKill 接管并把 phase 切到 KILL 继续清怪。
        if (soundKill && killMobs) return; // 2.0.34：仅自动杀怪开启（会进 KILL 接管）时才让路；关闭时忽略刷怪笼声继续开宝库
        // 注：原先「密室附近有怪就切入 KILL 顺手清怪」的逻辑已移除——那只是路上顺手打怪，无法避免被骚扰，
        // 且会为杀怪中断挖掘。改为由试炼刷怪笼声音(block.trial_spawner.detect_player)驱动的「先清场再开宝库」
        // 模式（见 onSpawnerSound / updateSoundKill），听到充能声才 deferred 宝库并清怪，听到开启声全部平息才继续开。
        boolean chamberDone = stepVaultPhase(client);
        vaultPhaseTimer++;
        // —— 点3：离室（去地表/下一密室）前，必须复核「本密室所有宝库是否都已开启」才允许标记完成。
        //    关键修正：无论是「自然完成(chamberDone)」还是「超时强制完成候选(vaultPhaseTimer 超限)」
        //    都必须先过本复核——超时绝不能绕过复核，否则会出现「只开了部分宝库就判密室完成」。
        //    复核做法：先 rescan 刷新 targets（把玩家附近可能漏扫的宝库补进来，仅新增不删已有进度），
        //    再逐一对「属于本密室（距密室中心 ≤ CHAMBER_VAULT_RADIUS）且有 vaultPos 但不在
        //    openedVaults（已开启标记）」的宝库，重置为待处理继续前往开启；仅当多次复核仍有
        //    不可达宝库时才放弃剩余、强制完成，避免死循环。 ——
        boolean forceTimeout = vaultPhaseTimer > VAULT_PHASE_TIMEOUT;
        if (chamberDone || forceTimeout) {
            BlockPos cc = (chambers != null && chamberIndex < chambers.size())
                    ? chambers.get(chamberIndex) : new BlockPos(currentTargetX, 0, currentTargetZ);
            rescan(client); // 刷新 targets：把附近可能漏扫的宝库纳入（仅新增，不删已有进度/已开标记）
            java.util.List<TreasureTarget> missing = new java.util.ArrayList<>();
            for (TreasureTarget t : targets.values()) {
                BlockPos vp = t.getVaultPos();
                if (vp == null) continue;
                // 只认本密室的宝库：距密室中心过远（属相邻密室）的不计入，避免误把别室宝库拉来开。
                if (vp.getSquaredDistance(cc) > CHAMBER_VAULT_RADIUS * CHAMBER_VAULT_RADIUS) continue;
                if (!openedVaults.contains(vp)) {
                    missing.add(t);
                }
            }
            if (!missing.isEmpty()) {
                if (++chamberRecheck > CHAMBER_RECHECK_MAX) {
                    sendChat("§c[fuyi] 复核 " + chamberRecheck + " 次仍有 " + missing.size()
                            + " 个宝库未开启（可能确实不可达），放弃剩余，强制标记密室完成。");
                    chamberDone = true; // 强制完成，允许落到下方 completion
                } else {
                    sendChat("§e[fuyi] 复核发现本密室有 " + missing.size()
                            + " 个宝库尚未开启（缺已开启标记），继续前往开启（第 " + chamberRecheck + " 次复核）。");
                    for (TreasureTarget t : missing) {
                        // 重置为待处理并清除「已开启」标记，让 stepVaultPhase 重新寻路、重新开宝库。
                        t.setVaultOpened(false);
                        if (t.getState() != TreasureTarget.State.PENDING) {
                            t.setState(TreasureTarget.State.PENDING);
                        }
                        targets.putIfAbsent(t.getRedCandlePos(), t); // 确保仍在 targets，下一轮会被 pickNext 选中
                    }
                    active = null;
                    chamberDone = false;
                    vaultPhaseTimer = 0; // 重置超时，给足时间重新处理缺失宝库
                    return; // 本 tick 不推进完成逻辑，下 tick 由 stepVaultPhase 重新 pickNext
                }
            } else {
                chamberRecheck = 0; // 复核通过（本密室宝库全部已开启），复位计数
            }
        }
        if (chamberDone || forceTimeout) {
            BlockPos center = (chambers != null && chamberIndex < chambers.size())
                    ? chambers.get(chamberIndex) : new BlockPos(currentTargetX, 0, currentTargetZ);
            visited.add(new BlockPos(center.getX(), 0, center.getZ()));
            ProgressStore.addDoneChamber(MinecraftClient.getInstance(), center); // 持久化，跨会话保留
            chamberExitReady = true; // ★ 2.0.118：本密室最后一个宝库已开完，允许后续「从竖井飞出」后清除竖井记忆
            sendChat("§a[fuyi] 密室 #" + (chamberIndex + 1) + " 完成并标记（累计已访问 " + visited.size() + "）。");
            cancelPathing();
            active = null;
            targets.clear();
            // —— 复位跨密室残留状态：currentGoal 是上一密室蜡烛坐标，若不清空，
            //    下一密室地面阶段的刷怪笼绕行(goalForDetour)会拿它当目标，把玩家往上一密室方向带，
            //    表现为「飞到下一密室却没真正进入」。detour/retreating 同样复位，避免残留绕行。 ——
            currentGoal = null;
            goingToLoot = false;
            lootStaying = false; // ★ 2.0.312：同上，清掉残留的「停留吸取」状态
            lootGoal = null;
            detourGoal = null;
            detourPath.clear();
            detourForce = false;
            detourSide = 1;
            detourFlips = 0;
            retreating = false;
            declutterInventory(client); // 清完一个密室后顺手清理背包，再进入补给/打包
            chamberIndex++;
            if (chambers != null && chamberIndex >= chambers.size()) {
                sendChat("§a[fuyi] 本批 " + chambers.size() + " 个密室已完成，重新记录下一批。");
            }
            // Feature: 密室探索完成后，按「清最近刷怪笼 → 密室内就地补给/装盒 → 挖回地表」顺序。
            // 密室内除试炼刷怪笼外不会自然刷怪，故先清掉离最后一个宝库最近的几个刷怪笼，
            // 再在密室内就近找空地做补给/打包（不先回地表，避免重复上下飞），最后才挖回地表去下一密室。
            // ★ 2.0.53 解耦：补给不再仅依赖 chamberWorked。本次真正开过宝库(chamberWorked)固然补给；
            //   即便全被旧记忆命中(本次没开过)，每 SUPPLY_EVERY_N 个密室或背包食物过低也强制补给，避免跑干不补。
            if (chamberWorked || chambersSinceSupply >= SUPPLY_EVERY_N || lowOnSupplies(client)) {
                chambersSinceSupply = 0; // 进入补给：清零计数（无论因何触发）
                // 收集离最后一个宝库最近的几个刷怪笼（按距离排序，取最近的 CLEAR_SPAWNER_COUNT 个）。
                clearSpawnerQueue.clear();
                BlockPos anchor = (lastVaultPos != null) ? lastVaultPos : client.player.getBlockPos();
                java.util.List<BlockPos> near = SpawnerAvoider.findNearbySpawners(client, CLEAR_SPAWNER_SCAN);
                near.sort((a, b) -> {
                    double da = a.getSquaredDistance(anchor);
                    double db = b.getSquaredDistance(anchor);
                    return Double.compare(da, db);
                });
                int take = Math.min(CLEAR_SPAWNER_COUNT, near.size());
                for (int i = 0; i < take; i++) {
                    clearSpawnerQueue.add(near.get(i));
                }
                supplyPack.setBaseline(sessionCarryKeep); // 确保用最新起点背包快照
                supplyPack.reset();
                if (killMobs && !clearSpawnerQueue.isEmpty()) {
                    clearSpawnerTimer = 0;
                    phase = Phase.CLEAR_SPAWNERS;
                    sendChat("§e[fuyi] 密室 #" + (chamberIndex + 1) + " 完成：先清掉离最后一个宝库最近的 "
                            + clearSpawnerQueue.size() + " 个刷怪笼，然后上挖补给。");
                } else {
                    // ★ 2.0.242（用户要求）：不在密室内补给了 —— 先上挖，等 y ≥ SUPPLY_AT_Y 时中断男中音就地补给。
                    deferSupplyAndAscend(client, "密室 #" + (chamberIndex + 1) + " 完成（附近无刷怪笼）");
                }
            } else {
                chambersSinceSupply++; // 本次没补给：累计，达到阈值后下一密室强制补给
                sendChat("§e[fuyi] 该密室未实际处理任何蜡烛/宝库（实际无密室/全被排除/进度记忆已处理），跳过补给（距下次强制补给剩 " + (SUPPLY_EVERY_N - chambersSinceSupply) + " 个密室）。");
                if (chambers == null || chamberIndex >= chambers.size()) {
                    phase = Phase.SELECT; // 本批耗尽，重新记录下一批
                } else if (canRiseViaShaft(client)) {
                    takeoffReason = "密室已完成(附近无刷怪笼/已清) → 沿竖井回地表";
                    phase = Phase.RISE_SHAFT;  // 沿记忆竖井垂直起飞回地表后飞往下一密室
                } else {
                    takeoffReason = "密室已完成(附近无刷怪笼/已清) → 挖掘回地表";
                    phase = Phase.DIG_UP;      // 非经竖井挖下：挖掘回地表
                }
            }
            phaseTimer = 0;
        }
    }

    // ------------------------------------------------------------------ clear spawners near last vault (in-chamber, before supply)
    /**
     * 密室完成后、补给前：逐个清掉离最后一个宝库最近的几个试炼刷怪笼。
     * 玩家主动走到刷怪笼旁用镐破拆（破拆后停止刷怪）；清完队列再进入 SUPPLY_PACK 就地补给。
     * 本阶段【不】启用刷怪笼规避（我们正是要去拆它们）；沿途由 tickCombatOverlay 顺路补刀兜底。
     */
    private void doClearSpawners(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return;
        }
        if (clearSpawnerQueue.isEmpty()) {
            // 已全部清完（或中途全跳过）→ ★ 2.0.242：上挖到 y ≥ SUPPLY_AT_Y 时再补给。
            supplyPack.setBaseline(sessionCarryKeep);
            supplyPack.reset();
            deferSupplyAndAscend(client, "刷怪笼已清");
            return;
        }
        BlockPos sp = clearSpawnerQueue.get(0);
        ensureHoldingPickaxe(client); // 破拆刷怪笼用镐
        // 已破拆（方块变空气）→ 出队，处理下一个。
        if (client.world.getBlockState(sp).isAir()) {
            clearSpawnerQueue.remove(0);
            clearSpawnerTimer = 0;
            clearStuck = 0;
            clearLastPos = null;
            sendChat("§a[fuyi] 已清掉一个刷怪笼（剩余 " + clearSpawnerQueue.size() + "）。");
            return;
        }
        clearSpawnerTimer++;
        // 走近到可破拆距离（≤4 格）后破拆；否则继续寻路逼近。
        double d = p.getLerpedPos(1.0F).squaredDistanceTo(Vec3d.ofCenter(sp));
        if (d <= 4.0 * 4.0) {
            if (isBaritoneBusy()) cancelPathing(); // 已贴近，停止寻路改为破拆
            InteractionUtil.breakBlock(client, sp);
        } else {
            // 需要逼近：若未寻路、或已寻路却长时间无位移（表现为「锁定目标却原地不动、走一步就恢复寻路」），
            // 强制取消并重发寻路，避免卡死在「isPathing() 为真但实际未移动」的假寻路状态。
            boolean moving = clearLastPos != null && p.getLerpedPos(1.0F).distanceTo(clearLastPos) > 0.15;
            if (moving) {
                clearStuck = 0;
            } else {
                clearStuck++;
            }
            clearLastPos = p.getLerpedPos(1.0F);
            if (!isBaritoneBusy() || clearStuck > 20) { // ★ 2.0.311：算路中不重发
                if (clearStuck > 20) {
                    cancelPathing();
                    clearStuck = 0;
                }
                pathTo(client, sp); // 走到刷怪笼旁（Baritone 会自动贴近实心刷怪笼）
            }
        }
        // 超时仍未清掉：跳过该刷怪笼，避免卡死（可能位置不可达/被挡）。
        if (clearSpawnerTimer > CLEAR_SPAWNER_TIMEOUT) {
            clearSpawnerQueue.remove(0);
            clearSpawnerTimer = 0;
            clearStuck = 0;
            clearLastPos = null;
            sendChat("§e[fuyi] 某个刷怪笼破拆超时，跳过以继续（剩余 " + clearSpawnerQueue.size() + "）。");
        }
    }

    /** /fuyi test：立即跑一次「自检 + 跑远丢弃废弃物品 + 装盒打包 + 取钥匙/烟花 + 修补补给」（不探索密室）。 */
    public void runSupplyTest() {
        MinecraftClient client = MinecraftClient.getInstance();
        ClientPlayerEntity p = client.player;
        if (p == null) {
            sendChat("§c[fuyi] 玩家尚未就绪，无法测试。");
            return;
        }
        // 自检/测试入口：清除任何残留的暂停状态——否则 tick 会在暂停闸门直接 return，
        // 导致「打包自检/ /fuyi test 按了却完全不推进」。pauseKey 与之前测试可能把 paused 卡在 true。
        this.paused = false;
        // 自检必备物品
        List<RequiredStore.Entry> missing = missingRequiredItems(p);
        if (!missing.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (RequiredStore.Entry e : missing) {
                sb.append("\n  - §c").append(Registries.ITEM.getId(e.item)).append(" §cx").append(e.count);
            }
            sendChat("§c[fuyi] 自检未通过，缺少必须携带的物品，已停止：" + sb);
            return;
        }
        sendChat("§a[fuyi] 自检通过。开始测试：跑远丢弃废弃物品 → 装盒打包 → 取钥匙/烟花 → 修补补给。");
        // ★ 2.0.315：自检测试同样重建「背包白名单」（= 本次测试开局携带的物品，测试结束 stop() 时清空）
        sessionCarryKeep.clear();
        var inv = p.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack s = inv.getStack(i);
            if (!s.isEmpty()) {
                sessionCarryKeep.add(s.getItem());
            }
        }
        supplyPack.setBaseline(sessionCarryKeep);
        this.running = true;
        this.supplyTest = true;
        this.phase = Phase.SUPPLY_SELECT;
        this.phaseTimer = 0;
    }

    // ------------------------------------------------------------------ post-chamber supply + packing
    private void doSupplyPack(MinecraftClient client) {
        // 严格按用户要求：第一步是「跑远丢弃」（SupplyPack 进入 DROP 步骤时 isDropping() 为 true）：
        // 切到移动子流程（away→discard→return），让废弃物落在放置点之外、确认身上仅剩白名单物品，
        // 返回后由本方法继续调 SupplyPack.tick() 从「装盒打包」步骤收尾（装盒时才放置末影箱并取物）。
        if (supplyPack.isDropping()) {
            phase = Phase.SUPPLY_DROP;
            phaseTimer = 0;
            return;
        }
        SupplyPack.Status s = supplyPack.tick(client);
        if (s == SupplyPack.Status.BUSY) {
            // ★ 2.0.99 回流：单个潜影盒界面的关闭超时（5s=100 tick）。ContainerAccess 自身 40tick(2s) 强关
            //   正常时不触发；此处仅兜底「界面长时间未关闭」。
            ClientPlayerEntity p = client.player;
            if (client.currentScreen != null) {
                int h = screenProgressHash(client);
                if (h != supplyScreenProgressHash) {
                    // 界面内仍在发生物品变动 → 有进展，不计超时（避免打断「一项一收」的正常长流程）。
                    supplyScreenProgressHash = h;
                    supplyScreenOpenTicks = 0;
                } else {
                    supplyScreenOpenTicks++;
                    if (supplyScreenOpenTicks > 100) {
                        supplyScreenOpenTicks = 0;
                        supplyScreenProgressHash = 0;
                        sendChat("§c[fuyi] 潜影盒界面 5s 内无任何物品变动（疑似卡死），强制关闭界面继续。");
                        if (p != null) {
                            p.closeHandledScreen();
                            client.setScreen(null);
                        }
                    }
                }
            } else {
                supplyScreenOpenTicks = 0;
                supplyScreenProgressHash = 0;
            }
            return;
        }
        supplyScreenOpenTicks = 0;
        supplyScreenProgressHash = 0;
        if (s == SupplyPack.Status.STOP) {
            // 测试模式：补给/打包失败即硬停，便于排查问题。
            String reason = supplyPack.lastFailMessage();
            if (supplyTest) {
                sendChat("§c[fuyi] 补给/打包触发停止条件：" + (reason == null ? "未知" : reason) + "，已停止。");
                stop();
                return;
            }
            // ★ 2.0.105：全新策略不再「改地表补给 / 多次重试」。若已放置末影箱则先收回，再跳过补给继续探索；
            //   否则直接走收尾决策（finishSupplyPostStash 决定下一步）。绝不遗留末影箱、绝不回地表。
            sendChat("§e[fuyi] 密室内部补给触发停止条件：" + (reason == null ? "未知" : reason)
                    + "，收回末影箱后跳过补给继续探索。");
            if (supplyPack.hasPlacedEnderChest()) {
                phase = Phase.SUPPLY_RECOVER_EC;
            } else {
                phase = Phase.SUPPLY_STASH;
            }
            phaseTimer = 0;
            return;
        }
        // 补给/打包完成后再清理一次背包（此时潜影盒已处理完，安全）。
        declutterInventory(client);
        // 需求2：本轮补给若发生过「任意物资无法补足」，其余环节已照常完成，现在关闭补给功能（本会话内不再自动触发）。
        if (supplyPack.isIncomplete()) {
            supplyDisabled = true;
            sendChat("§c[fuyi] 本轮补给存在无法补足的物资，已关闭补给功能（其余环节已完成）。"
                    + " 后续不再自动补给；如需重新启用，请 /fuyi start 重启。");
        }
        // 需求：补给完成后若背包仍有遗留潜影盒，全部放入末影箱（FINISH 之后的双保险，用户明确要求）。
        // 转入 SUPPLY_STASH 阶段单独跑，避免与屏幕/背包操作冲突；该阶段完成后才做后续阶段决策。
        phase = Phase.SUPPLY_STASH;
        phaseTimer = 0;
    }

    /** ★ 2.0.256：界面「有进展」指纹——背包全部槽位 + 光标物品的「物品实例 + 数量」哈希。
     *  用于区分「界面开着但一直在搬运物品」（正常，不该强关）与「界面开着且毫无变化」（真卡死，才强关）。 */
    private int screenProgressHash(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) return 0;
        int h = 1;
        PlayerInventory inv = p.getInventory();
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

    /** 补给收尾双保险：把背包里仍遗留的潜影盒全量放回末影箱，完毕后继续执行「补给后阶段决策」。 */
    private void doSupplyStash(MinecraftClient client) {
        SupplyPack.Status s = supplyPack.stashRemainingShulkers(client);
        if (s == SupplyPack.Status.BUSY) {
            return; // 仍在进行（放置/打开/搬运/收回末影箱）
        }
        if (s == SupplyPack.Status.STOP) {
            String why = supplyPack.lastFailMessage();
            sendChat("§e[fuyi] 补给收尾入库潜影盒失败"
                    + (why == null || why.isEmpty() ? "（无末影箱可取用）" : "：" + why)
                    + "，继续后续流程（遗留盒请手动处理）。");
        }
        finishSupplyPostStash(client);
    }

    /** 补给彻底完成后的收尾决策：复位补给状态、测试模式停止、决定下一阶段（副手图腾之后的去向）。 */
    private void finishSupplyPostStash(MinecraftClient client) {
        supplyRelocateTries = 0;
        supplySpot = null;
        supplyAway = null;
        supplyAwayStage = 0;
        supplyEcCenter = null;
        supplyFailedCenters.clear(); // ★ 2.0.256：补给完成，清空「放置失败过」的候选表
        supplyEcPlaceTries = 0;
        supplyReturning = false; // 防御性：成功补给后清走回标记（正常触发时也已清，双保险）
        // 测试模式：补给打包跑完即停止，不再进入下一密室探索。
        if (supplyTest) {
            supplyTest = false;
            sendChat("§a[fuyi] 测试完成：自检 + 跑远丢弃废弃物品 + 装盒打包 + 取钥匙/烟花 + 修补补给 已全部跑完，已停止。");
            stop();
            return;
        }
        // 副手图腾换装前重置防抖标记（每次进 SUPPLY_OFFHAND 都重新尝试）。
        offhandSwapSent = false;
        // DONE -> 先把不死图腾换入副手（保证探险/飞行中副手常备图腾），完成后再前往下一阶段。
        // ★ 2.0.105：不再有「地表补给完成」分支（已删地表补给），统一按原路继续：
        //   有竖井则沿竖井回地表、否则挖掘回地表；无密室目标则重新检索。
        if (chambers == null || chamberIndex >= chambers.size()) {
            supplyOffhandNext = Phase.SELECT;
        } else if (canRiseViaShaft(client)) {
            takeoffReason = "密室内部补给完成 → 沿竖井回地表";
            supplyOffhandNext = Phase.RISE_SHAFT; // 经竖井挖下：沿记忆竖井垂直起飞回地表再去下一密室
        } else {
            takeoffReason = "密室内部补给完成 → 挖掘回地表";
            supplyOffhandNext = Phase.DIG_UP;     // 非经竖井挖下：挖掘回地表
        }
        phase = Phase.SUPPLY_OFFHAND;
        phaseTimer = 0;
    }

    /** 需求2：补给失败后，先把放置在世界的末影箱挖回背包，再接续原定的重试/挖地表计划。 */
    private void doSupplyRecoverEc(MinecraftClient client) {
        SupplyPack.Status r = supplyPack.recoverPlacedEnderChest(client);
        if (r == SupplyPack.Status.DONE) {
            sendChat("§a[fuyi] 末影箱已收回。");
            finishSupplyPostStash(client); // 收回后统一走收尾决策（决定下一步去向）
            phaseTimer = 0;
        } else if (r == SupplyPack.Status.STOP) {
            // 收回失败（如无法装备精准采集）：不强求，继续原计划（末影箱可能遗留，但至少推进流程）。
            sendChat("§e[fuyi] 末影箱收回失败，继续原计划（末影箱可能遗留，请手动拾取）。");
            finishSupplyPostStash(client);
            phaseTimer = 0;
        }
        // BUSY：继续 tick 等待收回
    }

    /** 补给收尾：把不死图腾换入副手（TOTEM_FETCH 已把图腾补足到背包）。每 tick 推进换副手，收敛后进入 supplyOffhandNext。 */
    // ============================================================================================
    // ★ 2026-09-23（用户要求）：**补给前后物品栏快照 / 复原**
    // --------------------------------------------------------------------------------------------
    // 用户原话：「自动宝库和自动清图都有问题，那就是自动补给后工具不会换回原来的位置，在自动补给之前，
    //   记录物品栏的物品位置种类，要求补给完后复原到一模一样。」
    // 做法：进入补给链的第一个 tick，把物品栏 41 个槽（0-35 主背包/快捷栏、36-39 盔甲、40 副手）逐槽
    //   记录「物品类型 + 数量」，并记录当前选中的快捷栏序号；补给链结束时（副手图腾收尾 / 补给失败退出）
    //   按快照把每一件还存在的物品搬回它原来的槽位（只用 PICKUP 交换，绝不丢弃任何物品）。
    // 为什么整体复原而不是「补几件工具」：补给里被挪动的不只工具——拿钥匙、取烟花/图腾/食物、修补、
    //   装盒、副手换装都会打乱槽位，只有按快照整体搬回才能保证「一模一样」。
    // ============================================================================================
    /** 物品栏槽位总数：36 主背包(含快捷栏) + 4 盔甲 + 1 副手。 */
    private static final int INV_SLOT_COUNT = 41;

    private final ItemStack[] supplyInvSnapshot = new ItemStack[INV_SLOT_COUNT];
    private boolean supplyInvSnapshotTaken = false;
    private int supplySnapshotSelected = -1;

    /** 当前阶段是否属于「自动补给链」（进入即拍快照，离开即按快照复原）。 */
    private static boolean isSupplyPhase(Phase ph) {
        return ph == Phase.SUPPLY_SELECT || ph == Phase.SUPPLY_AWAY || ph == Phase.SUPPLY_DISCARD
                || ph == Phase.SUPPLY_RETURN || ph == Phase.SUPPLY_RELOCATE || ph == Phase.SUPPLY_PLACE_EC
                || ph == Phase.SUPPLY_RECOVER_EC || ph == Phase.SUPPLY_PACK || ph == Phase.SUPPLY_DROP
                || ph == Phase.SUPPLY_STASH || ph == Phase.SUPPLY_OFFHAND || ph == Phase.SUPPLY_CLEAR;
    }

    /** 补给开始前：记录物品栏每个槽的物品类型/数量 + 当前选中的快捷栏槽（写聊天栏与执行日志）。 */
    private void takeSupplyInvSnapshot(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) return;
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < INV_SLOT_COUNT; i++) {
            ItemStack s = (i < inv.size()) ? inv.getStack(i) : ItemStack.EMPTY;
            supplyInvSnapshot[i] = (s == null || s.isEmpty()) ? ItemStack.EMPTY : s.copy();
        }
        supplySnapshotSelected = DV.of(McApi.class).getSelectedSlot(inv);
        supplyInvSnapshotTaken = true;
        int n = 0;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < INV_SLOT_COUNT; i++) {
            if (supplyInvSnapshot[i].isEmpty()) continue;
            n++;
            sb.append("\n  [").append(i).append("] ")
              .append(Registries.ITEM.getId(supplyInvSnapshot[i].getItem()))
              .append(" ×").append(supplyInvSnapshot[i].getCount());
        }
        sendChat("§b[fuyi] 补给前物品栏快照：41 槽中 " + n + " 槽非空（选中快捷栏=" + supplySnapshotSelected
                + "）→ 补给完成后逐槽复原到一模一样。");
        AutoVaultLogFile.log("[supply-snapshot] 快照 " + n + " 槽，选中=" + supplySnapshotSelected + sb);
    }

    /** 槽内容是否满足快照要求（同物品且数量不少于快照）。 */
    private static boolean slotMatchesSnapshot(ItemStack cur, ItemStack want) {
        return cur != null && !cur.isEmpty() && cur.getItem() == want.getItem()
                && cur.getCount() >= want.getCount();
    }

    /** 在物品栏里找一件「与快照同物品」的槽（优先数量恰好相等者），排除 avoidSlot；找不到返回 -1。 */
    private static int findSnapshotItemSlot(PlayerInventory inv, ItemStack want, int avoidSlot) {
        int any = -1;
        int lim = Math.min(INV_SLOT_COUNT, inv.size());
        for (int j = 0; j < lim; j++) {
            if (j == avoidSlot) continue;
            ItemStack s = inv.getStack(j);
            if (s.isEmpty() || s.getItem() != want.getItem()) continue;
            if (s.getCount() == want.getCount()) return j; // 数量也对得上：最佳来源
            if (any < 0) any = j;
        }
        return any;
    }

    /**
     * 补给链结束：按快照把物品搬回原来的槽位（只做 PICKUP 交换，绝不丢弃），并把选中的快捷栏槽复原。
     * 迭代若干轮：一次交换可以同时修好两个槽（A、B 互换的情形），多轮即可收敛。
     */
    private void restoreSupplyInvAfterSupply(MinecraftClient client) {
        if (!supplyInvSnapshotTaken) return;
        ClientPlayerEntity p = client.player;
        if (p == null) return; // 玩家不在（切维度/断线）：保留快照，等下一次收尾再复原
        // 还有容器屏幕开着：绝不在别人的 syncId 上点槽位（会错位/被服务端拒绝）——先关屏，下一 tick 补做。
        if (client.currentScreen != null) {
            p.closeHandledScreen();
            client.setScreen(null);
            return;
        }
        supplyInvSnapshotTaken = false;
        PlayerInventory inv = p.getInventory();
        int moves = 0;
        for (int pass = 0; pass < 4; pass++) {
            boolean changed = false;
            for (int i = 0; i < INV_SLOT_COUNT; i++) {
                ItemStack want = supplyInvSnapshot[i];
                if (want == null || want.isEmpty()) continue;
                if (slotMatchesSnapshot(inv.getStack(i), want)) continue;
                int src = findSnapshotItemSlot(inv, want, i);
                if (src < 0) continue;
                InvUtils.move().from(src).to(i);
                changed = true;
                moves++;
            }
            if (!changed) break;
        }
        int ok = 0, missing = 0;
        StringBuilder bad = new StringBuilder();
        for (int i = 0; i < INV_SLOT_COUNT; i++) {
            ItemStack want = supplyInvSnapshot[i];
            if (want == null || want.isEmpty()) continue;
            if (slotMatchesSnapshot(inv.getStack(i), want)) {
                ok++;
            } else {
                missing++;
                bad.append(" ").append(i).append(":")
                   .append(Registries.ITEM.getId(want.getItem()).getPath())
                   .append("×").append(want.getCount());
            }
        }
        if (supplySnapshotSelected >= 0 && supplySnapshotSelected <= 8) {
            DV.of(McApi.class).setSelectedSlot(inv, supplySnapshotSelected); // 选中槽也复原
        }
        if (missing == 0) {
            sendChat("§a[fuyi] 补给后物品栏已复原：" + ok + " 槽全部回到补给前的位置与种类（"
                    + moves + " 次移动，选中快捷栏=" + supplySnapshotSelected + "）。");
        } else {
            sendChat("§e[fuyi] 补给后物品栏复原：" + ok + " 槽已复原、" + missing
                    + " 槽未能复原（物品已被消耗/丢弃或背包已满）：" + bad);
        }
        AutoVaultLogFile.log("[supply-restore] 复原 " + ok + " 槽、缺 " + missing + " 槽（移动 " + moves + " 次）"
                + (missing > 0 ? "，缺：" + bad : ""));
    }

    /** 补给链正常收尾：先按快照复原物品栏，再进入下一个非补给阶段。 */
    private void finishSupplyAndRestore(MinecraftClient client) {
        restoreSupplyInvAfterSupply(client);
        phase = supplyOffhandNext;
        phaseTimer = 0;
    }

    private void doSupplyOffhand(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            finishSupplyAndRestore(client); // ★ 2026-09-23：收尾统一走「复原物品栏 → 下一阶段」
            return;
        }
        if (p.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING)) {
            offhandSwapSent = false;
            finishSupplyAndRestore(client); // ★ 2026-09-23：补给收尾复原物品栏
            return;
        }
        if (p.getInventory().count(Items.TOTEM_OF_UNDYING) == 0) {
            offhandSwapSent = false;
            sendChat("§e[fuyi] 背包无不死图腾，跳过副手图腾（其余补给已完成）。");
            finishSupplyAndRestore(client); // ★ 2026-09-23：补给收尾复原物品栏
            return;
        }
        // ★ 2.0.101 回流：发 SWAP 前若仍有残留容器界面（食物盒异常未关的下游症状），先关屏等一 tick——
        //   否则 SWAP 打在残留 syncId 上被服务端拒绝，图腾留在主手、误判「副手图腾换装超时，放行」。
        if (client.currentScreen != null) {
            if (p != null) {
                p.closeHandledScreen();
                client.setScreen(null);
            }
            return;
        }
        // ★ 2.1.00 防抖：只发一次 SWAP，随后等本地同步判定（副手变图腾即完成），不再每 tick 重复 SWAP。
        if (!offhandSwapSent) {
            SlotUtil.ensureOffHand(client, p, Items.TOTEM_OF_UNDYING);
            offhandSwapSent = true;
        }
        if (++phaseTimer > 40) {
            if (p.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING)) {
                finishSupplyAndRestore(client); // ★ 2026-09-23：补给收尾复原物品栏
            } else {
                SlotUtil.ensureOffHand(client, p, Items.TOTEM_OF_UNDYING);
                sendChat("§e[fuyi] 副手图腾换装超时，放行（请手动确认副手图腾）。");
                finishSupplyAndRestore(client); // ★ 2026-09-23：补给收尾复原物品栏
            }
            offhandSwapSent = false;
            phaseTimer = 0;
        }
    }

    /**
     * 补给前安全校验：扫描补给点附近 SUPPLY_SAFE_RADIUS 内的敌对生物。
     * 有怪 → 进入 SUPPLY_CLEAR 清场（复用 doKill 的杀怪逻辑，宽半径、不要求步行可达），
     * 清空后由 endKill 回到 SUPPLY_SELECT 真正开始补给；无怪 → 直接进入 SUPPLY_SELECT。
     */
    /**
     * ★ 2.0.242（用户要求）「补给延后到上挖 y=SUPPLY_AT_Y」：本方法取代"密室内就地补给"入口。
     * <ul>
     *   <li>会走「挖回地表(DIG_UP)」的情况：标记 {@code supplyPending}，先上挖；到 y ≥ SUPPLY_AT_Y 时
     *       {@link #doDigUp} 中断男中音 → 就地补给 → 补给收尾自动把 {@code supplyOffhandNext} 设回 DIG_UP
     *       → 继续上挖到地表。</li>
     *   <li>沿竖井甲飞回地表(RISE_SHAFT)没有"上挖"动作，仍按原样就地补给（否则补给永远不会发生）。</li>
     * </ul>
     */
    private void deferSupplyAndAscend(MinecraftClient client, String why) {
        if (supplyDisabled) {
            ascendToSurface(client, why + "（补给已关闭）");
            return;
        }
        if (canRiseViaShaft(client)) {
            sendChat("§e[fuyi] " + why + "：有竖井可甲飞回地表（无上挖动作）→ 就地补给。");
            beginSupplyWithSafetyCheck(client);
            return;
        }
        supplyPending = true;
        sendChat("§e[fuyi] " + why + "：补给延后到「上挖到 y=" + SUPPLY_AT_Y + "」时进行（先上挖）。");
        ascendToSurface(client, why);
    }

    /** 上挖/甲飞回地表：无密室目标则重新检索，否则按有无竖井选择阶段。 */
    private void ascendToSurface(MinecraftClient client, String why) {
        if (chambers == null || chamberIndex >= chambers.size()) {
            phase = Phase.SELECT;
        } else if (canRiseViaShaft(client)) {
            takeoffReason = why + " → 沿竖井回地表";
            phase = Phase.RISE_SHAFT;
        } else {
            takeoffReason = why + " → 挖掘回地表";
            phase = Phase.DIG_UP;
        }
        phaseTimer = 0;
    }

    /**
     * ★ 2.0.242：上挖途中到点触发补给（在 DIG_UP 每 tick 开头调用）。
     *
     * @return true = 本 tick 已经把控制权交给补给流程（调用方应直接 return）
     */
    private boolean maybeStartDeferredSupply(MinecraftClient client) {
        if (!supplyPending) return false;
        ClientPlayerEntity p = client.player;
        if (p == null) return false;
        if (p.getBlockY() < SUPPLY_AT_Y) return false;
        // ★ 2.0.322（用户报「上挖到地表这么大的范围找不到一片 3×3 空地」）根因修复：
        //   旧逻辑只要「脚底 Y ≥ SUPPLY_AT_Y(0)」就立刻中断上挖就地补给。可密室在 y=24~32 一带，
        //   上挖刚起步（甚至 plan 的第一 tick）就满足 y≥0 ⇒ 在**刚挖开的一格竖井里**找 3×3 平台：
        //   四周全是实心岩/深板岩，9 格完整实心 + 上方 2 格空气**根本不可能存在** ⇒ 必然「补给失败」。
        //   现在触发条件改为「真的能补给的地方」：
        //     ① 已真露天（hasHeadroom：头顶净空且上方全空 = 地表，那里必有平地）；或
        //     ② 每 SUPPLY_SCAN_INTERVAL tick 实扫一次 3×3（挖到开阔洞穴/现成平台时就地补给）。
        //   两者都不满足 → 继续上挖，把补给留到地表（DIG_UP 上到地表后 ① 必然成立）。
        boolean openSky = hasHeadroom(client, p);
        if (!openSky) {
            if (++supplyScanTimer < SUPPLY_SCAN_INTERVAL) return false;
            supplyScanTimer = 0;
            java.util.List<BlockPos> probe = findSupplyRegion33(client, p);
            if (probe.isEmpty()) {
                logDeclutter("上挖途中未找到 3×3 补给平台（y=" + p.getBlockY() + "）→ 继续上挖到地表再补给");
                return false;
            }
        }
        supplyScanTimer = 0;
        supplyPending = false;
        cancelPathing();                 // 中断男中音
        releaseMoveKeys(client);
        supplyPack.setBaseline(sessionCarryKeep);
        supplyPack.reset();
        sendChat("§a[fuyi] 已上挖到 y=" + p.getBlockY() + "（≥ " + SUPPLY_AT_Y
                + (openSky ? "，已露天" : "，发现 3×3 平台") + "）→ 中断男中音，就地补给；"
                + "补给完成后继续上挖到地表。");
        beginSupplyWithSafetyCheck(client);
        phaseTimer = 0;
        return true;
    }

    private void beginSupplyWithSafetyCheck(MinecraftClient client) {
        // 补给功能已因「任一轮出现物资无法补足」而关闭（req2）：本会话内不再自动触发补给。
        if (supplyDisabled) {
            return;
        }        // ★ 修复(2026-08-17)：宝库仍处开启窗口(vaultStayActive)时绝不进入补给——必须等宝库真正关完、
        //   战利品结算完毕，否则就是「没开完宝库就打包补给」。窗口关闭后由上层重新触发本方法。
        if (vaultStayActive) {
            sendChat("§e[fuyi] 宝库仍在开启窗口，暂缓补给，待关闭后再进行。");
            return;
        }
        // ★ 2.0.117（需求2 修订）：正常补给不再预检怪物（避免无谓清场打断节奏）。
        //   怪物威胁改为「玩家在补给流程中扣血 → 中断补给清场 → 继续」（见 maybeInterruptSupplyOnDamage）。
        ClientPlayerEntity p = client.player;
        supplyFailedCenters.clear();   // ★ 2.0.256：新的一轮补给，重置「放置失败过」的候选表与尝试计数
        supplyEcPlaceTries = 0;
        phase = Phase.SUPPLY_SELECT;
        phaseTimer = 0;
    }

    /** 进入「补给前清场」：复用 doKill 杀怪，清空后由 killReturnPhase 指定的阶段（SUPPLY_SELECT）继续。 */
    private void enterSupplyClear(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        killPrevSlot = (p != null) ? DV.of(McApi.class).getSelectedSlot(p.getInventory()) : -1;
        killTimer = 0;
        lastKillLookId = -1;    // 新一波清怪：重置转向去重
        killRepathTimer = 0;
        killTarget = null;
        cancelPathing();
        releaseMoveKeys(client);
        // ★ 2.0.117：清场后回到「被补给扣血中断的阶段」继续；无记录则回 SUPPLY_SELECT。
        killReturnPhase = (supplyResumePhase != null) ? supplyResumePhase : Phase.SUPPLY_SELECT;
        phase = Phase.SUPPLY_CLEAR;
        sendChat("§e[fuyi] 补给点附近有怪物，先清场再补给。");
    }

    /** ★ 2.0.117（需求2 修订）：正常补给不做怪物预检；但若玩家在补给流程中扣血，
     *  中断当前补给阶段、进入清场（enterSupplyClear：宽半径、可挖墙逼近杀怪），清理完怪物后
     *  由 killReturnPhase 回到被中断的同一补给阶段「继续补给流程」。收尾 OFFHAND/STASH 极短不中断。 */
    private void maybeInterruptSupplyOnDamage(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) return;
        // 仅补给阶段（不含 SUPPLY_CLEAR 自身，避免清场中反复触发）跟踪血量并检测扣血；
        // 收尾 OFFHAND/STASH 极短，仅记录血量避免退出后误判，不中断。
        boolean inSupply = phase == Phase.SUPPLY_SELECT || phase == Phase.SUPPLY_RELOCATE
                || phase == Phase.SUPPLY_PLACE_EC || phase == Phase.SUPPLY_PACK || phase == Phase.SUPPLY_DROP
                || phase == Phase.SUPPLY_AWAY || phase == Phase.SUPPLY_DISCARD || phase == Phase.SUPPLY_RETURN
                || phase == Phase.SUPPLY_RECOVER_EC;
        if (phase == Phase.SUPPLY_OFFHAND || phase == Phase.SUPPLY_STASH) {
            supplyPrevHealth = p.getHealth();
            return;
        }
        if (!inSupply) {
            supplyPrevHealth = Float.NaN; // 非补给阶段不跟踪
            return;
        }
        float h = p.getHealth();
        if (Float.isNaN(supplyPrevHealth)) {
            supplyPrevHealth = h;
            return;
        }
        if (h < supplyPrevHealth - 0.5f) { // 扣血阈值（过滤浮点/微小再生噪声）
            supplyPrevHealth = h; // 防本 tick 后重复触发
            // 若正打开容器屏（末影箱/潜影盒），强制关屏再清场，避免 ContainerAccess 卡死
            if (client.player.currentScreenHandler != client.player.playerScreenHandler) {
                client.player.closeHandledScreen();
                if (client.currentScreen != null) client.setScreen(null);
            }
            supplyResumePhase = phase; // 记住被中断的补给阶段，清场后继续
            sendChat("§c[fuyi] 补给中玩家扣血，中断补给、清除附近怪物后继续。");
            enterSupplyClear(client);
        } else {
            supplyPrevHealth = h;
        }
    }

    /**
     * 补给阶段第一步：选定一片合法放置点（supplySpot）。
     *  - 当前附近已有合法放置点 → 直接以当前站立处为 supplySpot；
     *  - 当前无合法放置点 → 先「走两步」寻路到附近可放置点（避免无谓挖坏结构），到达后再离开/丢弃/返回；
     *  - 连可走到的放置点都没有 → 仍以当前处为 supplySpot，放置时由 ContainerAccess 用镐子挖开空间兜底。
     * 选定后进入「离开位置」阶段。
     */
    /** ★ 2.0.105 回流测试补给（2.0.95–2.0.104）：补给区域改为「3×3 平滑方块上表面」——
     *   以玩家脚底水平面为基准层、16 半径内找 9 格全部为完整实心方块（排除半砖/楼梯/活板门等非平整面）
     *   且每格上方连续 2 格均为空气的区域，末影箱放正中、盒子放周围 8 格，一项一收，全部完成才挖末影箱。
     *   候选按距离排序；★ 2.0.256（用户要求）最多尝试 3 个候选（跳过「邻近激活刷怪笼 / 附近有敌对生物」者），
     *   用尽即走失败出口（走回竖井，途中若发现合适地块就地补给）。
     *   不再改地表补给（全新策略：地下必有 3×3 实心平台，绝无失败）。 */
    /** ★ 2.0.116（需求3）：补给流程失败（无合适 3×3 区域 / 全邻近刷怪笼 / 无站位）→ 标记走回竖井，
     *  在 RISE_SHAFT 回程途中若发现合适地块就暂停走回、就地补给（见 doRiseShaft 检测段）。 */
    private void failSupplyReturnToShaft(MinecraftClient client, String reason) {
        // ★ 2026-09-23：补给放弃退出前，同样按快照把物品栏复原（用户要求「补给完后复原到一模一样」，
        //   失败退出也算补给结束，绝不能把工具留在补给过程中被挪到的位置上）。
        restoreSupplyInvAfterSupply(client);
        // ★ 2.0.322（用户报「男中音模式下补给失败还是打印竖井补给」）：出口按**实际回地表方式**分模式。
        //   男中音模式(DIG_MODE=BARITONE)根本没有竖井、canRiseViaShaft() 恒 false，回地表走的是
        //   「Baritone 直接向上挖到地表(DIG_UP)」⇒ 打印与行为都必须是上挖，不能再说「走回竖井」。
        //   竖井模式(MANUAL)的原文案与行为保持原样（用户明确要求别动原来正常的竖井打印）。
        boolean viaShaft = canRiseViaShaft(client);
        String note = supplyScanNote.isEmpty() ? "" : "（" + supplyScanNote + "）";
        if (viaShaft) {
            sendChat("§c[fuyi] 补给失败：" + reason + note + " → 进入走回竖井（途中若发现合适地块将暂停补给）。");
        } else {
            sendChat("§c[fuyi] 补给失败：" + reason + note + " → 男中音继续向上挖到地表（途中每 "
                    + (SUPPLY_SCAN_INTERVAL / 20) + " 秒复扫 3×3，发现合适地块即暂停上挖、就地补给）。");
        }
        supplyReturning = true;
        cancelPathing();
        releaseMoveKeys(client);
        phase = viaShaft ? Phase.RISE_SHAFT : Phase.DIG_UP;
        phaseTimer = 0;
    }

    private void doSupplySelect(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) return;
        supplyPack.setBaseline(sessionCarryKeep);
        supplyPack.reset();
        supplySpot = null;
        supplyAway = null;
        supplyAwayStage = 0;
        supplyClearPos = null;
        supplyClearTries = 0;
        supplyRelocateTries = 0;
        supplyEcCenter = null;
        java.util.List<BlockPos> candidates = findSupplyRegion33(client, p);
        if (candidates.isEmpty()) {
            failSupplyReturnToShaft(client, "未找到 3×3 平滑方块补给区域（9 格完整实心 + 上方 2 格空气）");
            return;
        }
        BlockPos center = null;
        // ★ 2.0.256（用户要求）：候选最多尝试 SUPPLY_CANDIDATE_TRIES（3）次——不再遍历全部候选刷屏。
        //   每次尝试都要过两道关（②邻近激活刷怪笼、③附近有敌对生物）；任一不过即算一次尝试、换下一候选。
        //   上一轮「放置末影箱失败过」的中心直接跳过（避免在同一格反复失败）。
        int tried = 0;
        for (BlockPos c : candidates) {
            if (tried >= SUPPLY_CANDIDATE_TRIES) {
                sendChat("§e[fuyi] 3×3 候选区域已尝试 " + tried + " 次，不再继续尝试后续候选。");
                break;
            }
            if (supplyFailedCenters.contains(c)) {
                continue; // 该中心上一轮放置末影箱失败过，直接跳过（不计入 3 次）
            }
            tried++;
            if (SpawnerAvoider.isNearSpawner(client, c.up(), 10)) {
                sendChat("§e[fuyi] 候选区域 " + c.toShortString() + " 邻近激活刷怪笼，尝试下一候选（"
                        + tried + "/" + SUPPLY_CANDIDATE_TRIES + "）。");
                continue;
            }
            if (hasHostileNear(client, c.up(), SUPPLY_HOSTILE_RADIUS)) {
                sendChat("§e[fuyi] 候选区域 " + c.toShortString() + " 附近有敌对生物，尝试下一候选（"
                        + tried + "/" + SUPPLY_CANDIDATE_TRIES + "）。");
                continue;
            }
            center = c;
            break;
        }
        if (center == null) {
            failSupplyReturnToShaft(client, "3×3 候选区域尝试 " + tried + " 次均不可用（邻近激活刷怪笼 / 附近有敌对生物）");
            return;
        }
        // 玩家站位：末影箱占正中（center.up()），玩家站周围 8 格中最近可站格的上表面，避免与末影箱重叠。
        BlockPos stand = findStandPosNearCenter(client, p, center);
        if (stand == null) {
            failSupplyReturnToShaft(client, "3×3 区域周围找不到玩家可站位");
            return;
        }
        supplyEcCenter = center;          // 末影箱将放置在区域正中间方块（center 是支撑块，箱子落 center.up()）
        supplySpot = stand;               // 玩家站位（周围 8 格之一的上表面）
        supplyRelocate = stand;
        cancelPathing();
        releaseMoveKeys(client);
        pathTo(client, supplyRelocate);
        phase = Phase.SUPPLY_RELOCATE;
        phaseTimer = 0;
        sendChat("§a[fuyi] 已找到 3×3 平滑补给区域（中心 " + center.toShortString()
                + "），前往就位：末影箱放正中、盒子放周围，一项一收，全部完成才挖末影箱。");
    }

    /** ★ 2.0.105 回流测试补给：在玩家周围 {@link #SUPPLY_SEARCH_R} 格内找「3×3 平滑方块上表面」补给平台。
     *  判定：9 格全部为完整实心方块（isSolidBlock && isFullCube，排除半砖/楼梯/活板门等非平整面、非流体），
     *  且每格上方连续 2 格均为空气。返回全部候选（按「离玩家脚底高度近→水平距离近」排序），
     *  供上层跳过刷怪笼邻近候选多次尝试。
     *
     *  <p>★ 2.0.323（用户实报「周围全都是洞穴怎么不扫，密室里到处都是平地怎么不扫」）**根因修正**：
     *  旧实现（含 2.0.322 的 3 层版）把基准层钉死在**玩家自己脚底那一层**（origin=脚底方块，±1 格）。
     *  可玩家补给那一刻常常不在「平地那一层」上——日志实证：清刷怪笼时脚底 Y 到 24、上挖时到 27，
     *  而密室大厅地板在 y=24、上层平台在 y=29 等**别的层**；洞穴地板同理。
     *  于是「遍地平地」却一个候选都找不到：**不是没有，是那一层根本没被扫**。
     *
     *  <p>现改为**竖向整窗扫描**：以玩家脚底站高为基准，按「离得最近的高度优先」的顺序
     *  （0, +1, −1, +2, −2, …）逐层往下/往上找该列的「可站落脚面」（脚下完整实心 + 该层与上一层净空），
     *  一旦该层能以它为中心凑出同层 3×3 平整面就收下：窗宽 【−{@link #SUPPLY_SEARCH_DOWN} ~ +{@link #SUPPLY_SEARCH_UP}】格。
     *  这样密室地板、洞穴地板、上层平台——只要在窗口内且真的平整，全部会进候选表。
     *
     *  <p>诊断（失败时经 failSupplyReturnToShaft 打印）：窗口内找到的「可站落脚面」列数、
     *  玩家同层 9 格实心但上方无净空 / 8 格实心（差一格不平）计数 —— 一眼看出是「地面不平」还是「没扫到层」。
     *  未加载区块 getBlockState 返回 VOID_AIR（非实心）⇒ 天然被排除，不会误判成平台。 */
    private java.util.List<BlockPos> findSupplyRegion33(MinecraftClient client, ClientPlayerEntity p) {
        java.util.List<BlockPos> cands = new java.util.ArrayList<>();
        World w = client.world;
        supplyScanNote = "";
        if (w == null || p == null) return cands;
        final int feetY = p.getBlockY();               // 玩家脚底站高（落脚面 = 该层方块之上）
        final int bx = p.getBlockX(), bz = p.getBlockZ();
        int columns = 0, landingColumns = 0, sameSolid9NoAir = 0, sameSolid8 = 0;
        int bestSolid = -1;   // ★ 2.0.323：窗口内「最接近成功」的落脚面（差几格不平），用于失败诊断
        BlockPos bestSolidPos = null;
        final int maxRing = Math.max(SUPPLY_SEARCH_UP, SUPPLY_SEARCH_DOWN);
        for (int cx = -SUPPLY_SEARCH_R; cx <= SUPPLY_SEARCH_R; cx++) {
            for (int cz = -SUPPLY_SEARCH_R; cz <= SUPPLY_SEARCH_R; cz++) {
                columns++;
                final int x = bx + cx, z = bz + cz;
                boolean columnHasLanding = false;
                boolean columnDone = false;
                // 由近到远：0, +1, -1, +2, -2, …（先同层，再上层，再下层）
                for (int ring = 0; ring <= maxRing && !columnDone; ring++) {
                    for (int sgn = 0; sgn < 2 && !columnDone; sgn++) {
                        if (ring == 0 && sgn == 1) continue;
                        int dy = (sgn == 0) ? ring : -ring;
                        if (dy > SUPPLY_SEARCH_UP || -dy > SUPPLY_SEARCH_DOWN) continue;
                        BlockPos center = new BlockPos(x, feetY + dy - 1, z);
                        if (!flatSupport(w, center)
                                || !w.getBlockState(center.up()).isAir()
                                || !w.getBlockState(center.up(2)).isAir()) {
                            continue; // 这一层不是「可站落脚面」
                        }
                        columnHasLanding = true;
                        // 以该落脚面为中心测同层 3×3：任一格缺块即短路（不抛异常，只记失败）
                        int solid = 1;               // 中心格已确认
                        boolean airOk = true;
                        boolean fail = false;
                        for (int dx = -1; dx <= 1 && !fail; dx++) {
                            for (int dz = -1; dz <= 1; dz++) {
                                if (dx == 0 && dz == 0) continue;
                                BlockPos b = center.add(dx, 0, dz);
                                if (!flatSupport(w, b)) {
                                    fail = true;
                                    break;
                                }
                                solid++;
                                if (airOk && (!w.getBlockState(b.up()).isAir()
                                        || !w.getBlockState(b.up(2)).isAir())) {
                                    airOk = false;
                                }
                            }
                        }
                        if (!fail && solid == 9 && airOk) {
                            cands.add(center.toImmutable());
                            columnDone = true;
                            break;
                        }
                        if (dy == 0) {
                            if (solid == 9 && !airOk) sameSolid9NoAir++;
                            else if (solid == 8) sameSolid8++;
                        }
                        if (airOk && solid > bestSolid) { // 差几格不平的最近落点：诊断用（能看出到底缺几格）
                            bestSolid = solid;
                            bestSolidPos = center.toImmutable();
                        }
                    }
                }
                if (columnHasLanding) landingColumns++;
            }
        }
        // 排序：先「高度离玩家脚底最近」，再「水平距离最近」——避免为了补给让人先上下挖/掉好几格。
        final int feetYF = feetY;
        cands.sort(java.util.Comparator
                .comparingInt((BlockPos c) -> Math.abs(c.getY() + 1 - feetYF))
                .thenComparingDouble(c -> {
                    double dx = c.getX() + 0.5 - (bx + 0.5), dz = c.getZ() + 0.5 - (bz + 0.5);
                    return dx * dx + dz * dz;
                }));
        if (cands.isEmpty()) {
            supplyScanNote = "窗口 y=" + (feetY - SUPPLY_SEARCH_DOWN) + "~" + (feetY + SUPPLY_SEARCH_UP)
                    + " 扫 " + columns + " 列：有落脚面 " + landingColumns + " 列；玩家同层 9 格实心但上方无净空 "
                    + sameSolid9NoAir + " 处、8 格实心(差一格不平) " + sameSolid8 + " 处"
                    + (bestSolidPos == null ? "；窗口内没有可站落脚面"
                    : "；最接近：" + bestSolidPos.toShortString() + " 仅 " + bestSolid + "/9 格平整");
            logDeclutter("3×3 补给平台搜索无候选（玩家脚底 y=" + feetY + "）：" + supplyScanNote);
        } else {
            supplyScanNote = "窗口 y=" + (feetY - SUPPLY_SEARCH_DOWN) + "~" + (feetY + SUPPLY_SEARCH_UP)
                    + " 扫 " + columns + " 列得 " + cands.size() + " 个候选（最近 "
                    + cands.get(0).toShortString() + "）";
        }
        return cands;
    }

    /** ★ 2.0.323：该格是否可作为「平整落脚面」——完整实心方块、非流体、非目标物方块（蜡烛/陶瓦/宝库）。 */
    private boolean flatSupport(World w, BlockPos b) {
        BlockState st = w.getBlockState(b);
        if (st.isAir() || !st.getFluidState().isEmpty()) return false;
        if (isTargetBlockForPathing(st)) return false;   // 蜡烛/陶瓦/宝库：不可站/不挖/会引燃，绝不当平台
        return st.isSolidBlock(w, b) && st.isFullCube(w, b);
    }

    /** ★ 2.0.256：pos 周围 r 格内是否存在敌对生物（Monster，排除玩家/爬行者）。
     *  用于补给选点阶段避开怪堆——旧选点只查刷怪笼、不查实际怪物，会选中「到点即被扣血、
     *  末影箱目标格被实体占据 / 射线被挡」的落点，导致放置包重发也无效、最终判失败。 */
    private boolean hasHostileNear(MinecraftClient client, BlockPos pos, double r) {
        // 注意：World 接口无 getEntities()，必须用 client.world（ClientWorld）——与 nearestTrialMob 同源写法。
        if (client.world == null || pos == null) return false;
        double r2 = r * r;
        for (Entity e : client.world.getEntities()) {
            if (!(e instanceof Monster) || !e.isAlive()) continue;
            if (e instanceof PlayerEntity) continue;
            if (e instanceof CreeperEntity) continue; // 爬行者算爆炸风险而非「占据落点」，不在此过滤器内
            if (e.getBlockPos().getSquaredDistance(pos) <= r2) return true;
        }
        return false;
    }

    /** ★ 2.0.105 回流测试补给：在 3×3 区域中心周围的 8 格中，选玩家可站（脚下实心、头顶两格空气）且离玩家最近的一格，
     *  返回该格上表面（玩家站位）。末影箱占中心格上方，玩家不能与它重叠。 */
    private BlockPos findStandPosNearCenter(MinecraftClient client, ClientPlayerEntity p, BlockPos center) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue; // 中心格是末影箱位，玩家不可站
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
        return best;
    }

    /** ★ 2.0.105 回流测试补给：在 center 周围 radius 格（含对角）范围找玩家可站、且不占据 center.up() 的格，返回其上表面。
     *  用于让开时周围 8 格无站位则扩大搜索（避免「无空位可让开」导致末影箱放不出）。 */
    private BlockPos findStandPosWithin(MinecraftClient client, ClientPlayerEntity p, BlockPos center, int radius) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx == 0 && dz == 0) continue; // 中心格是末影箱位，玩家不可站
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
        return best;
    }

    /** ★ 2.0.105 回流测试补给（2.0.95/2.0.98/2.0.103）：把末影箱放置在 3×3 区域正中间方块（placeOnly，只放置不打开不回收）。
     *  随后 SupplyPack 的 PLACE 步会 findPlacedEnderChestNear 复用此末影箱（不再重放），
     *  末影箱全程 keepPlaced 常驻，直到所有流程（含副手图腾）完成才在收尾时挖回。 */
    private void doSupplyPlaceEc(MinecraftClient client) {
        if (supplyEcCenter == null) {
            // ★ 2.0.256：不再是 stop() 整个流程，改为换点重选（重选仍不行则由 doSupplySelect 走失败出口）。
            sendChat("§e[fuyi] 补给区域中心丢失，重新选择 3×3 补给区域（不再停止整个流程）。");
            phase = Phase.SUPPLY_SELECT;
            phaseTimer = 0;
            return;
        }
        if (placeEcAccess == null) {
            // 占位保护：末影箱目标格=中心格上方(supplyEcCenter.up())。若玩家正站在该格上
            // （玩家所在格==目标格），先让玩家寻路到旁边可站格、等玩家离开后再开始放置。
            ClientPlayerEntity p = client.player;
            if (p != null && p.getBlockPos().equals(supplyEcCenter.up())) {
                // 让开复用 SUPPLY_RELOCATE（脚底格==站位格 精确就位门），彻底消除「还差一点点没离开」。
                BlockPos away = findStandPosNearCenter(client, p, supplyEcCenter);
                if (away != null && !away.equals(p.getBlockPos())) {
                    supplyRelocate = away;
                    cancelPathing();
                    releaseMoveKeys(client);
                    pathTo(client, supplyRelocate);
                    phase = Phase.SUPPLY_RELOCATE;
                    phaseTimer = 0;
                    sendChat("§e[fuyi] 玩家正站在末影箱目标格上，先让开再放置。");
                } else {
                    BlockPos away2 = findStandPosWithin(client, p, supplyEcCenter, 2);
                    if (away2 != null) {
                        supplyRelocate = away2;
                        cancelPathing();
                        releaseMoveKeys(client);
                        pathTo(client, supplyRelocate);
                        phase = Phase.SUPPLY_RELOCATE;
                        phaseTimer = 0;
                        sendChat("§e[fuyi] 玩家正站在末影箱目标格上，扩大范围让开再放置。");
                    } else {
                        // ★ 2.0.256：不再 stop()。记为该中心不可用、换下一个 3×3 候选（用尽则走回竖井）。
                        sendChat("§e[fuyi] 末影箱目标格周围无空位可让开，换下一个 3×3 候选区域。");
                        supplyFailedCenters.add(supplyEcCenter);
                        supplyEcCenter = null;
                        placeEcAccess = null;
                        supplyEcPlaceTries++;
                        if (supplyEcPlaceTries >= SUPPLY_EC_PLACE_MAX) {
                            failSupplyReturnToShaft(client, "末影箱连续 " + supplyEcPlaceTries
                                    + " 次无法就位（目标格周围无空位可让开）");
                        } else {
                            phase = Phase.SUPPLY_SELECT;
                            phaseTimer = 0;
                        }
                    }
                }
                return; // 等 RELOCATE 精确就位后回到 PLACE_EC
            }
            placeEcAccess = new ContainerAccess(client);
            // fixedSupport 是「支撑块」，末影箱落在其上方。中心格（supplyEcCenter）是实心方块，
            // 末影箱落在 supplyEcCenter.up() = 区域正中间方块的上表面。
            placeEcAccess.begin(
                    (java.util.function.Predicate<ItemStack>) s -> s.isOf(Items.ENDER_CHEST),
                    (ContainerAccess.Operator) (handler, cur) -> true, "末影箱", true, false, supplyEcCenter);
        }
        placeEcAccess.tick();
        if (placeEcAccess.isFail()) {
            // ★ 2.0.256（用户要求）：放置失败不再 stop() 整个 AutoVault——记下失败中心、换下一个 3×3 候选重试；
            //   连续失败达 SUPPLY_EC_PLACE_MAX 才降级「走回竖井」（途中若发现合适地块会暂停就地补给）。
            String msg = placeEcAccess.failMessage();
            placeEcAccess = null;
            supplyFailedCenters.add(supplyEcCenter); // 该中心本轮不再尝试（防同格反复失败死循环）
            supplyEcCenter = null;
            supplyEcPlaceTries++;
            if (supplyEcPlaceTries >= SUPPLY_EC_PLACE_MAX) {
                failSupplyReturnToShaft(client, "末影箱放置连续失败 " + supplyEcPlaceTries + " 次：" + msg
                        + "（可能被阻挡、位置不合法或视线校验未通过）");
            } else {
                sendChat("§e[fuyi] 末影箱放置失败：" + msg + "，换下一个 3×3 候选区域重试（"
                        + supplyEcPlaceTries + "/" + SUPPLY_EC_PLACE_MAX + "）。");
                phase = Phase.SUPPLY_SELECT;
                phaseTimer = 0;
            }
            return;
        }
        if (placeEcAccess.isDone()) {
            placeEcAccess = null;
            sendChat("§a[fuyi] 末影箱已放置在区域正中，开始补给（跑远丢弃 → 装盒 → 取钥匙/烟花/图腾/食物 → 修补）。");
            phase = Phase.SUPPLY_PACK;
            phaseTimer = 0;
        }
    }

    /**
     * 离开选定的补给位置，走到足够远的点（supplyAway，≥2 格、最远 10 格），以便随后把废弃物品丢在该处、
     * 不干扰末影箱/潜影盒放置，且玩家返回放置点时不会重新踩到掉落物捡回来。
     * 找不到可站立的远离点（被封死）则明确停止并报错——绝不「原地丢弃」（废弃物落在放置点旁会被重新捡回）。
     */
    private void doSupplyAway(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || supplySpot == null) {
            sendChat("§c[fuyi] 无法离开放置点（补给位置丢失），已停止。");
            stop();
            return;
        }
        if (supplyAway == null) {
            // 阶段 0：先找 ≥8 格远离点；找不到/走不到再降级到 4 格外（stage 1）。
            int minDist = (supplyAwayStage == 0) ? 8 : 4;
            supplyAway = chooseAwayPoint(client, p, supplySpot, minDist);
            cancelPathing();
            releaseMoveKeys(client);
            if (supplyAway != null) {
                pathTo(client, supplyAway);
            } else if (supplyAwayStage == 0) {
                // ≥8 格找不到可站立点 → 降级到 4 格外重试（丢弃点更近，但至少能离开放置点避免回捡）。
                sendChat("§e[fuyi] 附近找不到 ≥8 格远离点，改为在 4 格外丢弃废弃物。");
                supplyAwayStage = 1;
                return;
            } else if (tryClearAroundForDiscard(client, p)) {
                // 玩家可能被方块挡住：正在清理周边方块，下 tick 再尝试找 4 格点。
                return;
            } else {
                // ★ 2.0.105：全新策略不再回地表。无法到达丢弃点直接停止（绝不遗留废弃物在放置点旁）。
                sendChat("§c[fuyi] 无法到达任何丢弃点，已停止补给。");
                stop();
                return;
            }
        }
        double d = p.getLerpedPos(1.0F).squaredDistanceTo(
                supplyAway.getX() + 0.5, supplyAway.getY(), supplyAway.getZ() + 0.5);
        // 到达判定：离远离点水平 ≤ 2.5 格（平方 6.25）即视为已走到远处、可以开始丢弃（对 8 格与 4 格点通用）。
        if (d <= 6.25) {
            supplyAway = null;
            cancelPathing();
            releaseMoveKeys(client);
            phase = Phase.SUPPLY_DISCARD;
            phaseTimer = 0;
        } else if (phaseTimer > 120 && !isBaritoneBusy()) { // ★ 2.0.311：算路中不算「寻路中断」
            // 寻路长时间中断/失败：降级或放弃（不再死等）。
            supplyAway = null;
            cancelPathing();
            releaseMoveKeys(client);
            if (supplyAwayStage == 0) {
                // 走不到 ≥8 格点 → 降级到 4 格外。
                sendChat("§e[fuyi] 无法走到 ≥8 格远离点，改为在 4 格外丢弃废弃物。");
                supplyAwayStage = 1;
                phaseTimer = 0;
            } else {
                // ★ 2.0.105：全新策略不再回地表。4 格点也走不到直接停止。
                sendChat("§c[fuyi] 无法走到 4 格外丢弃点，已停止补给。");
                stop();
            }
        } else {
            phaseTimer++;
        }
    }

    /** 在「离开位置」分批次丢弃废弃物品（掉落物落在放置点之外）。 */
    private void doSupplyDiscard(MinecraftClient client) {
        SupplyPack.Status s = supplyPack.discardTick(client);
        if (s == SupplyPack.Status.BUSY) {
            return;
        }
        if (s == SupplyPack.Status.STOP) {
            sendChat("§c[fuyi] 丢弃废弃物品时出错：" + supplyPack.lastFailMessage() + "（继续补给）。");
        } else {
            sendChat("§e[fuyi] 废弃物品已丢弃，已确认身上仅剩白名单物品，返回装盒打包。");
        }
        // 丢弃完成 → 把 SupplyPack 推进到「装盒打包」步骤（下次 SUPPLY_PACK 继续装盒）。
        supplyPack.advanceToPack();
        phase = Phase.SUPPLY_RETURN;
        phaseTimer = 0;
    }

    /** 丢弃完毕后返回选定的补给位置，再开始真正的放置/取物/修补/装盒。 */
    private void doSupplyReturn(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || supplySpot == null) {
            phase = Phase.SUPPLY_PACK;
            phaseTimer = 0;
            return;
        }
        phaseTimer++;
        if (phaseTimer <= 2) {
            return; // 让 Baritone 先开始寻路
        }
        // ★ 2.0.104 回流：回到站位格的到达判定同样改为「玩家脚底格确为站位格」，消除同类边界误判。
        if (p.getBlockPos().equals(supplySpot)) {
            cancelPathing();
            releaseMoveKeys(client);
            phase = Phase.SUPPLY_PACK;
            phaseTimer = 0;
            return;
        }
        ensurePathTo(client, supplySpot);
    }

    /**
     * 玩家被方块挡住、找不到远离丢弃点时，尝试清理周边可挖方块（绝不挖基岩），以腾出可站立的远离点。
     * 持续挖掘同一目标直到破开，再选下一个；返回 true 表示仍在清理/已找到可挖方块，false 表示无可挖方块或已达上限。
     */
    private boolean tryClearAroundForDiscard(MinecraftClient client, ClientPlayerEntity p) {
        // 进食最高优先：自动吃时跳过清障破块，避免与 AutoEat 抢主手（req4）。
        if (SlotUtil.isEating(p)) return false;
        World w = client.world;
        if (w == null) return false;
        // 已有挖掘目标且尚未破：每 tick 调用一次 updateBlockBreakingProgress 推进挖掘进度。
        if (supplyClearPos != null) {
            BlockState bs = w.getBlockState(supplyClearPos);
            if (bs.isAir() || bs.isOf(Blocks.BEDROCK)) {
                supplyClearPos = null; // 已破或异常，下 tick 选新目标
            } else {
                ensureHoldingPickaxe(client);
                releaseMoveKeys(client); // 站定，避免移动导致挖掘 abort
                lookAt(p, Vec3d.ofCenter(supplyClearPos));
                // 朝向玩家的可达面，而非固定 UP（侧面/上方方块用 UP 面会触发 Grim position_break_a）
                client.interactionManager.updateBlockBreakingProgress(supplyClearPos, InteractionUtil.faceTowardPlayer(p, supplyClearPos));
                return true;
            }
        }
        if (supplyClearTries >= SUPPLY_CLEAR_MAX) return false;
        BlockPos me = p.getBlockPos();
        // 由近及远（半径 1→2）找第一个可挖的实心方块（非基岩、非液体、不挖脚下地板 dy=-1）。
        for (int r = 1; r <= 2; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dy = 0; dy <= 2; dy++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.max(Math.max(Math.abs(dx), Math.abs(dy)), Math.abs(dz)) != r) continue;
                        BlockPos b = me.add(dx, dy, dz);
                        BlockState bs = w.getBlockState(b);
                        if (bs.isAir() || bs.isOf(Blocks.BEDROCK) || !bs.isSolidBlock(w, b)) continue;
                        supplyClearPos = b;
                        supplyClearTries++;
                        ensureHoldingPickaxe(client);
                        releaseMoveKeys(client); // 站定，避免移动导致挖掘 abort
                        lookAt(p, Vec3d.ofCenter(b));
                        // 朝向玩家的可达面，而非固定 UP（侧面/上方方块用 UP 面会触发 Grim position_break_a）
                        client.interactionManager.updateBlockBreakingProgress(b, InteractionUtil.faceTowardPlayer(p, b));
                        return true;
                    }
                }
            }
        }
        supplyClearPos = null;
        return false;
    }

    /**
     * 视线转向目标点（与 ContainerAccess.lookAt 一致）：既改本地视角，也用 McApi.sendLook 把携带正确
     * yaw/pitch 的 PlayerMoveC2SPacket 真正发给服务器——Grim 校验的是它收到的包，本地 setYaw 服务器看不见。
     * yaw 取 [-180,180]（wrapDegrees，避免 ±360 跳变触发 AimModulo360），pitch 钳到 [-90,90]（BadPacketsD）。
     */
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

    /**
     * 「走两步」到附近可放置点后的中转：到达后进入「离开位置」阶段，
     * 继续走完「离开 → 丢弃 → 返回」流程，最终在到达的那片放置点补给。
     */
    /** 「走两步」到附近可放置点后的中转：到达后进入「放置末影箱」阶段（SUPPLY_PLACE_EC），无论正常就位还是让开复用都回到该阶段。 */
    private void doSupplyRelocate(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || supplyRelocate == null) {
            supplyRelocate = null;
            phase = Phase.SUPPLY_PACK;
            phaseTimer = 0;
            return;
        }
        // ★ 2.0.104 回流：到达判定改为「玩家脚底格确为所选站位格」，而非「到格心距离<=4.0」。
        //   正交相邻格的格心距 EC 目标格恰好 1.0，旧 d<=4.0 会把「仍站在 EC 目标格」误判为已到达，
        //   导致 PLACE_EC 反复让开→RELOCATE 反复误达的死循环。玩家落定后 getBlockPos()==站位格，一次让开即落定。
        if (p.getBlockPos().equals(supplyRelocate)) {
            supplyRelocate = null;
            cancelPathing();
            releaseMoveKeys(client);
            phase = Phase.SUPPLY_PLACE_EC;
            phaseTimer = 0;
            sendChat("§e[fuyi] 已到达 3×3 补给区域，把末影箱放置在区域正中间方块。");
        } else if (++phaseTimer > SUPPLY_RELOCATE_TIMEOUT && !isBaritoneBusy()) {
            // ★ 2.0.323：候选平台现在可能在不同高度（密室地板/洞穴地板），万一 Baritone 到不了，
            //   这里必须有出口——否则补给会永远卡在「前往就位」（旧的单层搜索不会出现这种情况）。
            sendChat("§e[fuyi] 前往 3×3 补给站位超时（" + (SUPPLY_RELOCATE_TIMEOUT / 20) + " 秒未到位）→ 放弃本次补给。");
            failSupplyReturnToShaft(client, "前往 3×3 补给站位超时");
        } else {
            ensurePathTo(client, supplyRelocate); // 被打断则重发目标（ensurePathTo 超时自动重发）
        }
    }

    /** 从 from 出发，找一个水平距离 ≥ minDist（最远 minDist+4）、玩家能站的点作为「离开位置」。
     *  废弃物必须丢在放置点之外，否则玩家返回放置点时会重新踩到掉落物捡回来。
     *  minDist=8：尽量远离（默认）；minDist=4：降级方案（窄密室里走不到远处时，在 4 格外丢，避免卡死）。 */
    private BlockPos chooseAwayPoint(MinecraftClient client, ClientPlayerEntity p, BlockPos from, int minDist) {
        int[][] dirs = { {1, 0}, { -1, 0}, {0, 1}, {0, -1}, {1, 1}, { -1, -1}, {1, -1}, { -1, 1} };
        for (int dist = minDist; dist <= minDist + 4; dist++) {
            for (int[] dir : dirs) {
                BlockPos cand = from.add(dir[0] * dist, 0, dir[1] * dist);
                if (canStandAt(client, cand)) {
                    return cand;
                }
            }
        }
        return null;
    }

    /** 玩家能否在该点站立：脚下实心，且身体所占格子（自身 + 头顶）不是实心方块（水/空气均可站）。 */
    private boolean canStandAt(MinecraftClient client, BlockPos pos) {
        World w = client.world;
        if (w == null) {
            return false;
        }
        return !w.getBlockState(pos).isSolidBlock(w, pos)
                && !w.getBlockState(pos.up()).isSolidBlock(w, pos.up())
                && w.getBlockState(pos.down()).isSolidBlock(w, pos.down());
    }

    // ------------------------------------------------------------------ kill phase (不避开刷怪笼模式)
    private void enterKill(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        killPrevSlot = (p != null) ? DV.of(McApi.class).getSelectedSlot(p.getInventory()) : -1;
        killTimer = 0;
        lastKillLookId = -1;    // 新一波清怪：重置转向去重，使每只怪都能被主动转向一次
        killRepathTimer = 0;
        killTarget = null;
        cancelPathing();           // 取消奔向蜡烛的寻路，改由杀戮阶段接管移动
        releaseMoveKeys(client);
        killReturnPhase = (mode == Mode.SPAWNER) ? Phase.SPAWNER_RUN : Phase.VAULT_RUN; // ★ 2.1.0：清图清完回 SPAWNER_RUN
        phase = Phase.KILL;
        sendChat("§e[fuyi][诊断] enterKill 执行：phase→KILL（killMobs=" + killMobs + " soundKill=" + soundKill + "）");
        if (!soundKill) {
            sendChat(mode == Mode.SPAWNER
                    ? "§e[fuyi] 检测到刷怪笼活体怪，先击杀再收取战利品。"
                    : "§e[fuyi] 检测到刷怪笼活体怪，先击杀再继续处理宝库。");
        }
    }

    private void doKill(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) return;
        killTimer++;
        // 进食最高优先：自动吃时让路，绝不抢手/攻击/寻路，等吃完再清怪。
        if (SlotUtil.isEating(p)) return;
        // 杀怪前自动切到剑（优先），杀完由 endKill / finishSoundKill 还原进入前的槽位（通常是精准采集镐）。
        if (!KillHelper.ensureSword(client) && killTimer == 1) {
            // 连剑/斧都没有也照常用当前手持物攻击（例如精准采集镐），仅提示一次。
            sendChat("§e[fuyi] 背包无剑/武器，将用当前手持物攻击。");
        }
        // 声音清怪模式下不要求「步行可达」——寻路逐个击杀（含需挖墙/上下层才能去的怪）；
        // 普通 KILL（旧路径，现已不再触发，仅作兜底）才要求步行可达、避免为杀怪而中断挖掘。
        boolean supplyClear = (phase == Phase.SUPPLY_CLEAR);
        double range = (soundKill || supplyClear) ? KILL_CHAMBER_PROXIMITY : KILL_RANGE;
        Entity t = nearestTrialMob(client, p, range, !(soundKill || supplyClear));
        if (t == null) {
            if (!soundKill) {
                // 普通 KILL：范围内无活体试炼怪 → 持续一段时间无目标即判定已清空、退出杀戮继续去密室。
                if (killTimer > KILL_CLEAR_TICKS) {
                    sendChat("§a[fuyi] 密室附近活体怪已清空，继续处理宝库。");
                    endKill(client);
                }
                return;
            }
            // 声音清怪模式：暂时无可见目标，但刷怪笼仍在充能/待开 → 前往最近刷怪笼声源附近寻怪、等待声音平息。
            // （updateSoundKill 负责在「所有刷怪笼开启且安静若干 tick」后退出并恢复开宝库。）
            if (lastSpawnerPos != null && !isBaritoneBusy()) { // ★ 2.0.311：算路中不重发
                killRepathTimer++;
                if (killRepathTimer > KILL_REPATH) {
                    pathTo(client, lastSpawnerPos);
                    killRepathTimer = 0;
                }
            }
            return;
        }
        killTarget = t;
        // 需求2：每走到一个怪物的目标点后，主动转向该怪一次（让视线对准它）。
        // 用怪物实体 id 去重——同一只怪只主动转一次，避免逐 tick 反复转动造成镜头抖动；
        // lookAt 同时把携带正确 yaw/pitch 的旋转包发给服务器，Grim 校验的是它收到的包。
        if (t.getId() != lastKillLookId) {
            lastKillLookId = t.getId();
            lookAt(p, t.getEyePos());
        }
        double d = p.distanceTo(t);
        // 发包欺骗：仅对「真视线可见且距离≤3.0」的目标出手。Grim Reach 上限≈3.13 且要求视线 ray 命中目标盒
        // （RotationManager.register 已先发指向目标的旋转包）；穿墙目标 ray 必被挡→按 HITBOX 判违规，故不可攻击。
        double reach = KILL_RANGE_ATTACK;
        if (d <= reach && PlayerUtils.canSeeEntity(t) && p.getAttackCooldownProgress(0.5f) >= 1.0f) {
            // OnHit 瞬转（移植自 miku 的 RotationManager）：出刀瞬间把视角瞬移到命中点 register，
            // 发攻击包后立即 sync 还原——不再「时刻转向」死盯怪，平时镜头不动，美观且对 grim 友好。
            // 命中点取脚/躯干/眼中离玩家眼睛最近者（miku 的 hitVec 技巧，提高命中率、可稍远距离出手）。
            Vec3d eyes = p.getEyePos();
            Vec3d feet = t.getLerpedPos(1.0F);
            Vec3d torso = feet.add(0.0, t.getHeight() / 2.0, 0.0);
            Vec3d eyeT = t.getEyePos();
            Vec3d hit = Stream.of(feet, torso, eyeT)
                .min(Comparator.comparing(pos -> eyes.squaredDistanceTo(pos)))
                .orElse(eyeT);
            RotationManager.getInstance().register(new Rotation(hit).setPriority(10));
            KillHelper.tryAttack(client, t);
            RotationManager.getInstance().sync();
        } else if (d > reach || !PlayerUtils.canSeeEntity(t)) {
            // 远距离：Baritone 追到怪附近（移动中攻击），不锁旋转。
            // 仅在「当前未寻路」时重发目标：绝不在已寻路状态下重复调用 setGoalAndPath，
            // 否则 Baritone 会拒绝请求并报「请求错误」。到达/路径结束后稍延迟再重发，避免抖动。
            if (!isBaritoneBusy()) { // ★ 2.0.311：算路中不重发（否则追怪路径永远算不完）
                killRepathTimer++;
                if (killRepathTimer > KILL_REPATH) {
                    pathTo(client, BlockPos.ofFloored(t.getX(), t.getY(), t.getZ()));
                    killRepathTimer = 0;
                }
            } else {
                killRepathTimer = 0; // 寻路中：不重发，避免请求冲突
            }
        }
        // 已入距离但冷却未就绪：镜头静止、不攻击、不转向，等下一刀（不再调用 lookAt）。
        // 清怪阶段不再用「计时」结束（用户要求：刷怪笼持续刷怪是正常现象，不应因刷怪太久放弃宝库）；
        // 该阶段的退出由「声音净计数归零 + 无伤兜底」负责（见 updateSoundKill）。普通 KILL（旧路径）才用计时保护。
        if (!soundKill && killTimer > KILL_MAX_TICKS) {
            // ★ 2.0.256：补给清场超时（怪不可达）时绝不再回同一个补给点重来——旧行为 endKill 回 SUPPLY_SELECT
            //   → 又选回同一 3×3 中心 → 到点又被扣血 → 再度清场超时，形成无限循环（日志实证）。
            //   改为直接降级「走回竖井」（途中若发现合适地块会暂停就地补给）。
            boolean wasSupplyClear = (phase == Phase.SUPPLY_CLEAR);
            endKill(client);
            if (wasSupplyClear) {
                failSupplyReturnToShaft(client, "补给点附近怪物不可达，清场超时（约 " + (KILL_MAX_TICKS / 20) + "s）");
            } else {
                sendChat("§e[fuyi] 杀怪超时（目标可能不可达），放弃并继续去密室。");
            }
        }
    }

    private void endKill(MinecraftClient client) {
        cancelPathing();
        releaseMoveKeys(client);
        killTarget = null;
        killTimer = 0;
        killRepathTimer = 0;
        // 还原进入杀戮前选中的槽位（通常是精准采集镐），避免用剑去挖红蜡烛导致掉落错误。
        if (killPrevSlot >= 0 && client.player != null
                && DV.of(McApi.class).getSelectedSlot(client.player.getInventory()) != killPrevSlot) {
            InvUtils.swap(killPrevSlot, false);
        }
        killPrevSlot = -1;
        // 回到进入杀戮前约定的阶段：普通/声音清怪回 VAULT_RUN；补给前清场回 SUPPLY_SELECT。
        phase = killReturnPhase;
        supplyResumePhase = null; // ★ 2.0.117：清场结束，清空被中断的补给阶段记忆
    }

    // ------------------------------------------------------------------ 刷怪笼声音驱动的清怪
    /** 由 SoundListener 转发：试炼刷怪笼声音。id 形如 "minecraft:block.trial_spawner.detect_player"。 */
    public void onSpawnerSound(String id, double x, double y, double z) {
        // 宝库开启窗口内：即便刷怪笼激活也绝不离开/转入清怪（用户要求最高优先级）。
        if (vaultStayActive) return;
        if (id.contains("trial_spawner.detect_player")) {
            // 一致性修复(2.0.34)：自动杀怪关闭时不应进入清场模式——否则与 enterKill 的 killMobs 门控矛盾，
            // 会陷入「VAULT_RUN 因 soundKill 罢工、却无法进 KILL」的僵尸卡死态。直接忽略刷怪笼声、继续开宝库。
            // ★ 2.1.0：密室清图模式下 killMobs 由 startInternal 强制为 true，且「清怪」就是它的本职，不受该设置影响。
            if (!killMobs && mode == Mode.VAULT) {
                sendChat("§e[fuyi][诊断] 自动杀怪已关闭（killMobs=false），忽略刷怪笼声继续开宝库。");
                return;
            }
            // 充能声：净计数 +1（听到几个充能声，就必须接收到几个开启声才能结束清怪）。
            lastSpawnerPos = BlockPos.ofFloored(x, y, z);
            spawnerSoundBalance++;
            soundDetectTimer = 0;
            if (mode == Mode.SPAWNER) {
                spawnerDetectSeen = true;  // ★ 2.1.0：本刷怪笼已激活（阶段0可推进）
                chamberWorked = true;      // ★ 2026-09-23 照搬：本密室确实处理过（对应宝库的「开启声 → chamberWorked=true」，
                                           //   否则 finishSpawnerChamber 的补给判定永远为假、并打印「未实际处理任何刷怪笼」）
            }
            if (!soundKill) {
                soundKill = true;
                soundKillTimer = 0;
                noHurtTicks = 0;
                // 记住当前正要开的宝库（或蜡烛），清完再回来开——实现「先把需要开的宝库放一边」。
                // ★ 2.1.0：清图模式没有「待开的宝库」，deferredVaultPos 保持 null，清完直接回 SPAWNER_RUN 收战利品。
                deferredVaultPos = (mode == Mode.VAULT)
                        ? ((active != null && active.getVaultPos() != null) ? active.getVaultPos()
                           : (active != null ? active.getRedCandlePos() : null))
                        : null;
                sendChat(mode == Mode.SPAWNER
                        ? "§e[fuyi] 听到试炼刷怪笼充能声，进入清怪模式（男中音追怪 + 杀戮光环）。"
                        : "§e[fuyi] 听到试炼刷怪笼充能声，先清场再开宝库。");
            }
        } else if (id.contains("trial_spawner.open_shutter")) {
            // 开启声：净计数 -1（不低于 0，避免漏听的充能声导致负计数误判提前归零）。
            lastSpawnerPos = BlockPos.ofFloored(x, y, z);
            if (spawnerSoundBalance > 0) spawnerSoundBalance--;
            soundDetectTimer = 0;
        } else if (id.contains("trial_spawner.ominous_activate")) {
            // ★ 2.1.0：刷怪笼「变成不详」的确切时刻——清图据此确认转化成功（比读 blockstate 更即时）。
            lastSpawnerPos = BlockPos.ofFloored(x, y, z);
            spawnerDetectSeen = true;
            if (mode == Mode.SPAWNER) {
                spawnerOminousOk = true;
                AutoVaultLogFile.log("[清图] 收到 ominous_activate @" + lastSpawnerPos.toShortString());
            }
        } else if (id.contains("trial_spawner.eject_item")) {
            // ★ 2.1.0：不详刷怪笼喷出战利品——收到它就说明「已开启、正在吐物品」，
            //   收战利品阶段据此把停留时间顺延到不再喷为止。
            if (mode == Mode.SPAWNER) spawnerEjectTick = (int) avLogTick;
        }
    }

    // ------------------------------------------------------------------ 挖掘/打怪时暂停冲突模块（优先自动吃）
    /** 每 tick 调用：按优先级协调模块。优先级（用户指定）：自动吃 > 杀戮光环 > 挖掘。
     *  - 自动吃最高优先：进食时完全不动冲突模块，避免干扰 AutoEat 的暂停设置与进食。
     *  - 杀戮光环第二优先：挖掘阶段不再暂停 KillAura，让其保持攻击；
     *    挖掘是否让位由 shouldYieldMining() 在各挖掘阶段判定（有攻击目标则本 tick 不挖、把主手让给攻击）。
     *  - 挖掘最低优先：见 shouldYieldMining()。
     * AutoTotem 与进食/攻击无直接冲突，仍按原规则在挖掘阶段暂停、离开复原。 */
    private void updateCombatModulePause() {
        // 进食最高优先：自动吃时完全不动冲突模块，避免干扰 AutoEat 的暂停设置与进食。
        ClientPlayerEntity p = MinecraftClient.getInstance().player;
        if (p != null && SlotUtil.isEating(p)) return;
        // 杀戮光环第二优先：挖掘阶段不再暂停 KillAura（见 shouldYieldMining 协调挖掘让位）。
        boolean mining = isMiningOrFighting();
        if (mining && !autoTotemPaused) {
            setModulePaused(true);
            autoTotemPaused = true;
        } else if (!mining && autoTotemPaused) {
            setModulePaused(false);
            autoTotemPaused = false;
        }
    }

    /** 挖掘最低优先：当杀戮光环(KillAura)正锁定攻击目标时返回 true，表示本 tick 应让位
     *  （不切镐、不破块），把主手让给攻击；并主动切到剑（杀戮用剑，而非镐）。
     *  自动吃最高优先：进食时直接返回 false（不让位、不切剑，避免抢手打断自动吃）。 */
    private boolean shouldYieldMining(MinecraftClient client) {
        try {
            ClientPlayerEntity p = client.player;
            if (p != null && SlotUtil.isEating(p)) return true; // 进食最高优先：让位（暂停挖掘，把手让给 AutoEat，避免抢手打断自动吃）
            KillAura ka = Modules.get().get(KillAura.class);
            if (ka != null && ka.isActive() && ka.getTarget() != null) {
                KillHelper.ensureSword(client); // 杀戮优先：确保主手是剑，而非镐
                return true;
            }
        } catch (Exception ignore) {
            // 模块不可用：不yield，正常挖掘
        }
        return false;
    }

    /** 仅进食让位（最高优先）：下挖/上挖阶段用它替代 shouldYieldMining，使杀戮光环(KillAura)不再阻塞挖掘。
     *  用户报告「开启杀戮光环后降落后久久不下挖」——根因是下挖阶段被 shouldYieldMining 的「杀戮让位」拦截。
     *  KillAura 不接管移动、仅攻击（主手用镐也能打，稍慢但挖掘不卡），故下挖优先于杀戮；进食仍最高优先让位。 */
    private boolean shouldYieldForEating(MinecraftClient client) {
        try {
            ClientPlayerEntity p = client.player;
            if (p != null && SlotUtil.isEating(p)) return true; // 进食最高优先：让位（暂停挖掘，把手让给 AutoEat）
        } catch (Exception ignore) {
            // 模块不可用：不yield，正常挖掘
        }
        return false;
    }

    private boolean isMiningOrFighting() {
        return phase == Phase.DIG_UP || phase == Phase.DESCEND_VERTICAL
                || phase == Phase.VAULT_RUN || phase == Phase.KILL || phase == Phase.CLEAR_SPAWNERS
                || phase == Phase.SPAWNER_RUN // ★ 2.1.0 密室清图
                || phase == Phase.SUPPLY_CLEAR;
    }

    /** 暂停/恢复 AutoTotem：仅切换进入挖掘状态时处于激活态的模块，离开时按原状复原。
     *  （杀戮光环不再在此暂停——改为第二优先，由 shouldYieldMining 协调挖掘让位。） */
    private void setModulePaused(boolean pause) {
        try {
            AutoTotem at = Modules.get().get(AutoTotem.class);
            if (pause) {
                autoTotemWasActive = at.isActive();
                if (autoTotemWasActive) at.toggle();
            } else {
                if (autoTotemWasActive && !at.isActive()) at.toggle();
                autoTotemWasActive = false;
            }
        } catch (Exception ignore) {
            // 模块不存在或尚不可用：忽略
        }
    }

    // ------------------------------------------------------------------ 宝库开关/解锁失败声音
    /** 由 SoundListener 转发：宝库开关声音。type: open / close / fail。 */
    public void onVaultSound(String type, double x, double y, double z) {
        BlockPos pos = BlockPos.ofFloored(x, y, z);
        if ("open".equals(type)) {
            // 开启声音确认：此刻才实写「已开启宝库」进度（避免误记并未真正开启的宝库）。
            vaultStayPos = pos;
            vaultStayActive = true;
            vaultStayTimer = 0;
            vaultStayMaxTimer = 0;
            vaultStayBlockTicks = 0;
            awaitingVaultOpenSound = false;
            // ★ 用户 2026-08-18 #8：只要检测到宝库开启声音，立即按声音坐标 pos 写入「已开启宝库」列表，
            //   不再依赖 active.getVaultPos() 是否就绪——确保开启即记录，跨会话不重复开。
            if (!openedVaults.contains(pos)) {
                openedVaults.add(pos);
                chamberWorked = true; // 收到开启声音 → 标记本次密室已处理（补给/修补才会触发）
                // 按账号持久化到 vaults.json（不再挖蜡烛做标记）。
                VaultStore.addOpenedVault(MinecraftClient.getInstance(), pos);
            }
            // 钥匙已确认消耗：立即把 1 号位从「钥匙」切回「镐」，解除钥匙锁定。
            // 否则钥匙（或残留钥匙）一直占着 1 号位，后续挖蜡烛/地形会变成「用钥匙/空手挖掘」。
            // 只有 retryVaultOpen（收到解锁失败声、需重新消耗钥匙）才会再次 ensureHoldingKey 拿回钥匙。
            ensureHoldingPickaxe(MinecraftClient.getInstance());
            sendChat("§a[fuyi] 已用不详试炼钥匙开启宝库，停留宝库周边吸取物品（直到关闭+5秒）。");
        } else if ("close".equals(type)) {
            if (vaultStayActive) {
                vaultStayTimer = VAULT_CLOSE_STAY; // 进入「关闭后额外停留」倒计时
            }
        } else if ("fail".equals(type)) {
            // 解锁失败（insert_item_fail）：立即重新尝试消耗钥匙开启。
            sendChat("§e[fuyi] 收到宝库解锁失败声音，重新尝试消耗不详试炼钥匙开启。");
            retryVaultOpen();
        }
    }

    /** 开宝库未收到开启声音 / 解锁失败 → 撤销本次「已开启」标记并重新尝试开启当前宝库。 */
    private void retryVaultOpen() {
        if (active == null) {
            awaitingVaultOpenSound = false;
            return;
        }
        BlockPos avp = active.getVaultPos();
        // 该宝库已在「已开记录」中（开启声音可能漏收但确实已消耗钥匙）：绝不重开，直接标记完成继续，
        // 杜绝「移除记录→重开→fail→再重开」对同一宝库的死循环（用户实测连续重开已开宝库）。
        if (avp != null && openedVaults.contains(avp)) {
            sendChat("§a[fuyi] 宝库 " + avp + " 已在已开记录中，跳过重开（按已开启处理）。");
            active.setVaultOpened(true);
            active.setState(TreasureTarget.State.DONE);
            awaitingVaultOpenSound = false;
            vaultStayActive = false;
            vaultStayTimer = 0;
            active = null;
            return;
        }
        vaultTriggered = false;
        awaitingVaultOpenSound = false;
        vaultStayActive = false;
        vaultStayTimer = 0;
        // 注：不再把宝库从 openedVaults 移除——openedVaults 只在收到开启声音时才写入，可靠；
        // 移除会导致「声音漏收→误判未开→重开→fail」死循环。未真正开启的宝库本就不在记录中，无需移除。
        active.setVaultOpened(false);
        goingToLoot = false;
        lootStaying = false;
        lootGoal = null;
        lootTimer = 0;
        vaultDiscardPending = false;
        interactTimer = 0;
        // 重新确保手持钥匙，下一 tick 的 stepInteract 会再次尝试开启。
        ChestOpener.ensureHoldingKey(MinecraftClient.getInstance());
    }

    /** 每 tick 维护宝库开启窗口：close 后倒计时、开启声音确认超时则重试开启。 */
    private void tickVaultSoundWindow() {
        if (awaitingVaultOpenSound) {
            vaultOpenSoundWait++;
            if (vaultOpenSoundWait > VAULT_OPEN_SOUND_TIMEOUT) {
                if (active != null && active.getVaultPos() != null && openedVaults.contains(active.getVaultPos())) {
                    // 已在已开记录中：仅漏收声音，按已开启处理，不重试（杜绝重开死循环）。
                    sendChat("§a[fuyi] 开宝库未收到开启声音，但已在已开记录中，判定为已开启（不重开）。");
                    active.setVaultOpened(true);
                    active.setState(TreasureTarget.State.DONE);
                    awaitingVaultOpenSound = false;
                    active = null;
                } else {
                                        retryVaultOpen();
                }
            }
        }
        if (vaultStayActive) {
            if (vaultStayTimer > 0) {
                vaultStayTimer--;
                // 宝库关闭后停留窗口内持续丢垃圾（强制，绕过寻路/移动守卫：此时玩家已转向下一目标在移动，
                // 但 clickSlot 丢物是独立 GUI 事务，Grim 下安全，不应因移动而停摆）。
                declutterInventory(MinecraftClient.getInstance(), false);
                if (vaultStayTimer == 0) {
                    // ★ 窗口结束：独立一次性补丢（绕开冷却），并解除 discardWasteInPlace 的静止门控阻塞，确保前往下一宝库。
                    vaultStayActive = false;
                    declutterCooldown = 0;
                    declutterInventory(MinecraftClient.getInstance(), false);
                    vaultDiscardPending = false; // 关键：解除「丢垃圾阶段」对静止/未寻路的门控，避免卡在丢垃圾不前往下一宝库
                }
            } else {
                // 关闭声漏收：进入「未收到关闭」兜底计时，同样持续强制丢垃圾（避免完全不丢）。
                declutterInventory(MinecraftClient.getInstance(), false);
                vaultStayMaxTimer++;
                if (vaultStayMaxTimer > VAULT_STAY_MAX) {
                    vaultStayActive = false;
                    declutterCooldown = 0;
                    declutterInventory(MinecraftClient.getInstance(), false); // 兜底：超时也强制丢一次
                    vaultDiscardPending = false; // 解除阻塞，前往下一宝库
                }
            }
        }
    }

    /** 每个 tick 调用：维护声音驱动的清怪模式，决定进入/退出 KILL。
     *  退出条件：充能声与开启声净计数归零且安静若干 tick；或清怪阶段玩家连续 60 秒未受伤。 */
    private void updateSoundKill(MinecraftClient client) {
        if (vaultStayActive) return; // 宝库开启窗口内不进入/退出清怪
        if (!soundKill) return;
        // 仅在战斗相关阶段接管；其它阶段（补给/飞行/起飞/上下挖）保留 soundKill 标记，回到 VAULT_RUN 后再处理。
        // ★ 2.1.0：密室清图的室内主循环 SPAWNER_RUN 与 VAULT_RUN 同级，同样要在此接管。
        if (phase != Phase.VAULT_RUN && phase != Phase.KILL && phase != Phase.SPAWNER_RUN) return;
        ClientPlayerEntity p = client.player;
        // 受伤计时：受伤即清零，否则每 tick 累加（用于「连续未受伤可跳过清怪」兜底）。
        if (p != null && p.hurtTime > 0) noHurtTicks = 0;
        else noHurtTicks++;
        soundDetectTimer++;
        if (phase == Phase.KILL) soundKillTimer++;
        // 结束条件 1：听到的充能声已全部匹配到开启声(净计数归零)、且已安静若干 tick、且已实际清杀了一阵。
        if (spawnerSoundBalance == 0 && soundDetectTimer >= SOUND_KILL_SETTLE && soundKillTimer >= SOUND_KILL_MIN) {
            finishSoundKill(client);
            return;
        }
        // 结束条件 2（仅清怪阶段）：玩家连续 60 秒未受到伤害 → 附近已无威胁，跳过清怪继续开宝库。
        if (phase == Phase.KILL && p != null && noHurtTicks >= NO_HURT_EXIT_TICKS) {
            sendChat("§e[fuyi] 清怪阶段连续 60 秒未受到伤害，跳过清怪继续开宝库。");
            finishSoundKill(client);
            return;
        }
        if (killMobs && (phase == Phase.VAULT_RUN || phase == Phase.SPAWNER_RUN)) {
            enterKill(client); // 转入 KILL 清怪（内部取消寻路、记 killPrevSlot、切剑）
        }
    }

    /** 刷怪笼全部开启且安静 → 退出清怪，恢复武器、继续开记忆中的宝库。 */
    private void finishSoundKill(MinecraftClient client) {
        soundKill = false;
        spawnerSoundBalance = 0;
        soundDetectTimer = 0;
        soundKillTimer = 0;
        noHurtTicks = 0;
        // 还原进入清怪前选中的槽位（通常是精准采集镐），避免用剑去挖红蜡烛导致掉落错误。
        if (killPrevSlot >= 0 && client.player != null
                && DV.of(McApi.class).getSelectedSlot(client.player.getInventory()) != killPrevSlot) {
            InvUtils.swap(killPrevSlot, false);
        }
        killPrevSlot = -1;
        cancelPathing();
        releaseMoveKeys(client);
        killTarget = null;
        // ★ 2.1.0 密室清图：清怪结束（充能声已全部匹配到开启声）→ 回到室内循环的「顶部吸取战利品」阶段。
        //   用户要求：若听到复数个充能声，必须等到同样数量的开启声之后才开始收集第一个战利品
        //   —— spawnerSoundBalance == 0 正是这个「数量匹配」的判据（见 updateSoundKill 的结束条件 1）。
        if (mode == Mode.SPAWNER) {
            spawnerStage = 2;
            spawnerStageTimer = 0;
            spawnerLootTicks = 0;
            phase = Phase.SPAWNER_RUN;
            sendChat("§a[fuyi] 刷怪笼已平息（充能声与开启声数量已匹配），前往刷怪笼顶部吸取战利品。");
            return;
        }
        if (deferredVaultPos != null) {
            sendChat("§a[fuyi] 刷怪笼已平息，继续开启记忆中的宝库 " + deferredVaultPos);
            if (active != null) {
                active.setState(TreasureTarget.State.PATHING);
                pathTimer = 0;
                noPathTicks = 0;
                manualDigging = false;
                manualTicks = 0;
                interactTimer = 0;
                mineTimer = 0;
                this.currentGoal = deferredVaultPos;
                phase = Phase.VAULT_RUN;
            } else {
                phase = Phase.VAULT_RUN;
            }
            deferredVaultPos = null;
        } else {
            phase = Phase.VAULT_RUN;
        }
    }

    /**
     * 地面阶段常驻的「自动还手」（借鉴 KillAura 的就近选敌 + 冷却即打，但用本工程已验证的
     * KillHelper.tryAttack：直接发攻击包、不锁旋转、Grim 服安全）。
     * 只打 3 格内最近的敌对生物，用当前手持物攻击（持剑更快），不抢占移动、不抢换武器，
     * 因此与刷怪笼规避、挖蜡烛/开宝库完全共存。飞行阶段不介入。
     */
    private void tickCombatOverlay(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || p.getHealth() <= 0.0f) return;
        // 进食最高优先：自动吃时让路，不切剑、不攻击，避免抢手打断自动吃。
        if (SlotUtil.isEating(p)) return;
        Entity t = nearestHostile(client, p, KILL_RANGE_ATTACK);
        if (t == null) return;
        // 在路上（非地形挖掘阶段、且非补给开箱）顺手杀怪时也切到剑：提升 DPS、与杀戮阶段一致。
        // ① 地形挖掘阶段（下挖/上挖/手动掘进）必须用镐破方块，绝不在此切剑，否则剑↔镐每 tick 互抢会卡死、什么都做不了；
        // ② 补给开箱阶段不动选中的槽位，避免干扰末影箱/铁砧操作；
        //    必须把 SUPPLY_PACK / SUPPLY_STASH 都豁免——stash 阶段虽不主动开屏、但正反复开屏/挖回末影箱，
        //    此时切剑会导致剑卡在主手、endKill 还原路径跑不到，玩家被困时无剑可用。
        // ③ 无目标时不切回（保持当前手持物），避免怪进出 3 格范围时频繁切来切去。
        if (!isTerrainMining() && phase != Phase.SUPPLY_PACK && phase != Phase.SUPPLY_STASH) {
            KillHelper.ensureSword(client);
        }
        KillHelper.tryAttack(client, t);
    }

    /** 是否处于「必须用镐破地形方块」的阶段（下挖/上挖/手动掘进/清刷怪笼）。这些阶段不得切剑，否则与 ensureHoldingPickaxe 互抢。 */
    private boolean isTerrainMining() {
        if (phase == Phase.DIG_UP || phase == Phase.DESCEND_VERTICAL) return true;
        if (phase == Phase.VAULT_RUN && manualDigging) return true; // 手动掘进兜底也是破地形
        if (phase == Phase.CLEAR_SPAWNERS) return true; // 用镐破拆刷怪笼，亦是破地形
        return false;
    }

    /** 最近的敌对生物（用于近身自动还手）：Monster 且存活、非玩家、非苦力怕，按距离取最近。 */
    private Entity nearestHostile(MinecraftClient client, ClientPlayerEntity p, double r) {
        if (client.world == null) return null;
        Entity best = null;
        double bd = r * r;
        for (Entity e : client.world.getEntities()) {
            if (!(e instanceof Monster) || !e.isAlive()) continue;
            if (e instanceof PlayerEntity) continue;   // 绝不打玩家（Grim 服误伤/被封）
            if (e instanceof CreeperEntity) continue;   // 不主动打苦力怕（会自爆）
            double d2 = p.squaredDistanceTo(e.getLerpedPos(1.0F));
            if (d2 > bd) continue;
            bd = d2; best = e;
        }
        return best;
    }

    /**
     * 目标密室中心附近是否有敌对生物（用于进入 KILL 阶段的检测）。
     * 只认「距密室中心 ≤ r」的怪——远处矿洞里自然刷出的怪不在此列，避免脱离去密室的路线去追猎。
     */
    private boolean hasHostileNearChamber(MinecraftClient client, BlockPos center, double r) {
        ClientPlayerEntity p = client.player;
        if (p == null || center == null || client.world == null) return false;
        double r2 = r * r;
        for (Entity e : client.world.getEntities()) {
            if (!(e instanceof Monster) || !e.isAlive()) continue;
            if (e instanceof PlayerEntity) continue;
            if (e instanceof CreeperEntity) continue;
            if (e.getBlockPos().getSquaredDistance(center) > r2) continue; // 只认密室附近的怪
            return true;
        }
        return false;
    }

    /**
     * KILL 阶段追猎用的「最近敌对生物」：取「距玩家 ≤ r」最近的怪并寻路过去（与 Alien 实例一致：直接追怪，不是追刷怪笼）。
     * 清场(soundKill)模式下，刷怪笼声音已经把我们限定在当前密室，所以直接追最近的怪即可，
     * **不再用密室中心半径过滤**——试炼密室结构较大，中心到刷怪笼房间常 >24 格，会把它正在清的怪误过滤掉，
     * 导致返回 null、doKill 回退到 pathTo(lastSpawnerPos)（刷怪笼坐标），表现为「寻路目标一直在刷怪笼上」。
     * 旧的非声音兜底(requireWalkable)才需要密室中心 + 步行可达约束，现已不再触发，仅保留以防回退。
     */
    private Entity nearestTrialMob(MinecraftClient client, ClientPlayerEntity p, double r, boolean requireWalkable) {
        double r2 = r * r;
        // 仅旧的非声音 KILL 兜底才需要密室中心约束（现已不再触发）；清场模式 soundKill 下 center 恒为 null → 不过滤。
        BlockPos center = (!soundKill && requireWalkable
                && chambers != null && chamberIndex < chambers.size()) ? chambers.get(chamberIndex) : null;
        double cham2 = KILL_CHAMBER_PROXIMITY * KILL_CHAMBER_PROXIMITY;
        Entity best = null;
        double bd = r2;
        for (Entity e : client.world.getEntities()) {
            if (!(e instanceof Monster) || !e.isAlive()) continue;
            if (e instanceof PlayerEntity) continue;
            if (e instanceof CreeperEntity) continue;
            double d2 = p.squaredDistanceTo(e.getLerpedPos(1.0F));
            if (d2 > bd) continue;
            // 仅在旧的非声音 KILL 兜底下、才用密室中心半径过滤远处矿洞自然怪；清场模式不过滤。
            if (center != null && e.getBlockPos().getSquaredDistance(center) > cham2) continue;
            // 仅当要求步行可达时才过滤（需挖墙/上下层才能去的怪）：声音清怪模式不过滤，寻路逐个击杀。
            if (requireWalkable && !canWalkTo(client, p, e)) continue;
            bd = d2; best = e;
        }
        return best;
    }

    /**
     * 怪物是否「可直接步行到达（无需挖掘）」：用于决定是否可以进入 KILL 清怪 / 是否值得为杀它而停挖。
     * 条件：① 与玩家大致同层（|ΔY|≤1，否则需上下挖掘）；② 水平距离 ≤ KILL_RANGE；
     *       ③ 玩家到怪物的直线视线（脚部与站立高度两格）无实心方块遮挡（否则需挖墙/绕道挖掘）。
     * 三者皆满足才算「直接可步行到达」；否则视为「需要经过挖掘才能前往」——此时不切剑、继续当前挖掘，
     * 等怪物走入可步行范围（或玩家挖到同层）再清。
     */
    private boolean canWalkTo(MinecraftClient client, ClientPlayerEntity p, Entity mob) {
        World w = client.world;
        if (w == null || mob == null) return false;
        BlockPos pp = p.getBlockPos();
        BlockPos mb = mob.getBlockPos();
        if (Math.abs(mb.getY() - pp.getY()) > 1) return false;       // 不同层，需上下挖掘
        double horiz = Math.hypot(mb.getX() - pp.getX(), mb.getZ() - pp.getZ());
        if (horiz > KILL_RANGE) return false;                         // 太远，需跋涉
        int dx = mb.getX() - pp.getX();
        int dz = mb.getZ() - pp.getZ();
        int steps = Math.max(Math.abs(dx), Math.abs(dz));
        if (steps <= 1) return true;                                 // 已相邻/对角，无需穿墙
        double sx = (double) dx / steps, sz = (double) dz / steps;
        for (int i = 1; i < steps; i++) {
            int x = pp.getX() + (int) Math.round(sx * i);
            int z = pp.getZ() + (int) Math.round(sz * i);
            if (isSolidForWalk(w, new BlockPos(x, pp.getY(), z))
                    || isSolidForWalk(w, new BlockPos(x, pp.getY() + 1, z))) {
                return false; // 视线被墙挡，需挖墙才能过去
            }
        }
        return true;
    }

    /** 该格是否阻挡步行（实心、非空气、非可替换、非液体）。 */
    private static boolean isSolidForWalk(World w, BlockPos pos) {
        var st = w.getBlockState(pos);
        return !st.isAir() && !st.isReplaceable() && w.getFluidState(pos).isEmpty();
    }

    /** 最近的「可步行到达(无需挖掘)」的敌对生物（用于 Vault_RUN / 开宝库前清场的 KILL 触发判定）。 */
    private Entity nearestHostileWalkable(MinecraftClient client, ClientPlayerEntity p, double r) {
        if (client.world == null) return null;
        Entity best = null;
        double bd = r * r;
        for (Entity e : client.world.getEntities()) {
            if (!(e instanceof Monster) || !e.isAlive()) continue;
            if (e instanceof PlayerEntity) continue;
            if (e instanceof CreeperEntity) continue;
            double d2 = p.squaredDistanceTo(e.getLerpedPos(1.0F));
            if (d2 > bd) continue;
            if (!canWalkTo(client, p, e)) continue; // 仅认「可直接步行到达」的怪
            bd = d2; best = e;
        }
        return best;
    }

    /**
     * 目标密室中心附近、且「可直接步行到达(无需挖掘)」的敌对生物（用于进入 KILL 阶段）。
     * 只认步行可达的怪——若最近的怪隔墙/在别的层（需挖掘才能前往），则不进入 KILL，
     * 继续当前挖掘（如下挖/前往蜡烛），等它走入可步行范围再清。
     */
    private Entity nearestHostileNearChamberWalkable(MinecraftClient client, BlockPos center, double r) {
        ClientPlayerEntity p = client.player;
        if (p == null || center == null || client.world == null) return null;
        double r2 = r * r;
        double cham2 = KILL_CHAMBER_PROXIMITY * KILL_CHAMBER_PROXIMITY;
        Entity best = null;
        double bd = r2;
        for (Entity e : client.world.getEntities()) {
            if (!(e instanceof Monster) || !e.isAlive()) continue;
            if (e instanceof PlayerEntity) continue;
            if (e instanceof CreeperEntity) continue;
            if (e.getBlockPos().getSquaredDistance(center) > cham2) continue; // 只认密室附近的怪
            double d2 = p.squaredDistanceTo(e.getLerpedPos(1.0F));
            if (d2 > bd) continue;
            if (!canWalkTo(client, p, e)) continue; // 需挖掘才能前往的怪不算，继续挖掘
            bd = d2; best = e;
        }
        return best;
    }

    // ------------------------------------------------------------------ vault loop (reused)
    /** Runs one tick of the per-chamber vault logic. Returns true when the chamber is cleared. */
    private boolean stepVaultPhase(MinecraftClient client) {
        scanTimer++;
        if (scanTimer >= SCAN_INTERVAL) {
            scanTimer = 0;
            rescan(client);
            declutterInventory(client); // 周期性清理挖掘杂物（安全：地面清蜡烛阶段）
        }
        // 需求6：途经即挖——VAULT_RUN 行进中顺手清掉附近红蜡烛（每 tick 限一根限速，排除当前正在处理的目标蜡烛）。
        // 不限于开完宝库后，玩家经过走廊/其它标记时遇到的蜡烛也一并挖掉，保持通路清爽。
        ClientPlayerEntity sp = client.player;
        if (sp != null) {
            BlockPos strayExclude = (active != null) ? active.getRedCandlePos() : null;
            // 关键(2.0.23)：开宝库后（vaultTriggered=true）进入「清宝库周边蜡烛」阶段，由 clearVaultCandles
            // 独占破块；若此处仍跑「途经即挖」，会因玩家站在蜡烛丛中、每 tick 抢到不同的最近蜡烛而和
            // clearVaultCandles 交替 ABORT+START → 挖掘进度永远归零（空挖；开物品栏能临时缓解）。
            // 故开宝库后暂停途经即挖，把破块目标让给 clearVaultCandles，保证单一目标连续破块。
            // 手动掘进兜底(manualDigging)正在挖墙逼近时，本 tick 让出破块锁给 manualApproachTick，
            // 否则蜡烛密布处 clearStrayCandleOnWay 每 tick 抢到锁、manualApproachTick 永远被跳过→墙挖不掉→空挖。
            if (!vaultTriggered && !manualDigging && !brokeThisTick && clearStrayCandleOnWay(client, sp, strayExclude)) {
                // 本 tick 正在清理挡路蜡烛（含宝库前被卡住的蜡烛），暂停宝库交互/寻路，
                // 避免同时发镐/钥匙/交互包造成 Grim 冲突；下一 tick 无蜡烛再正常交互。
                brokeThisTick = true;
                return false;
            }
        }
        if (active == null) {
            active = pickNext(client.player);
            if (active == null) {
                // 本密室没有任何待处理蜡烛——可能是「全部被刷怪笼排除」或「进度记忆误标已挖」。
                int total = targets.size(), sk = 0, dn = 0;
                for (TreasureTarget t : targets.values()) {
                    if (t.getState() == TreasureTarget.State.SKIPPED) sk++;
                    else if (t.getState() == TreasureTarget.State.DONE) dn++;
                }
                sendChat("§6[fuyi] 密室 #" + (chamberIndex + 1) + " 无可寻路标记："
                        + " 扫描到 " + total + " 个（SKIPPED=" + sk + " DONE=" + dn + "）。"
                        + (total > 0 && sk == total ? " 全部被刷怪笼排除，未真正进入。" : " 可能进度记忆误判已完成。"));
                return true; // nothing left in this chamber
            }
            unreachTries = 0; // 新蜡烛：重置「无路」重试计数
            beginTarget(client, active);
            return false;
        }
        switch (active.getState()) {
            case PATHING -> {
                pathTimer++;
                if (arrived(client, active.getRedCandlePos())
                        || canWorkTargetNow(client, client.player, active)) {
                    active.setState(TreasureTarget.State.INTERACTING);
                    interactTimer = 0;
                    mineTimer = 0;
                    vaultTriggered = false;
                    cancelPathing();
                    releaseMoveKeys(client);
                    noPathTicks = 0;
                    manualDigging = false;
                    manualTicks = 0;
                } else if (manualDigging) {
                    // 手动挖兜底：玩家破块掘进，朝目标逼近；一段时间后再让 Baritone 重新规划
                    // ★ 2.1.1：掘进目标改为 currentGoal（现在是「宝库正上方」这个真正要去的位置），
                    //   原来朝「墙上陶瓦标记」挖，方向对不上、挖穿了也到不了宝库。
                    manualTicks++;
                    manualApproachTick(client, currentGoal != null ? currentGoal : active.getRedCandlePos());
                    if (manualTicks > MANUAL_TICKS) {
                        manualDigging = false;
                        manualTicks = 0;
                        releaseMoveKeys(client);
                        beginTarget(client, active);
                    }
                } else if (!isBaritoneBusy()) {
                    // Baritone 当前没在为目标工作（既无路径、也已停止算路）：区分「段间短暂停顿」与「真无路」。
                    // 仅当连续 NOPATH_LIMIT tick 都未寻路，才判定真无路 → 转手动挖兜底
                    // （不再每 tick 重发目标造成抖动/刷屏）。
                    // ★ 2.0.311 修正：这里原本用 isPathing()，而它在 A* 算路期间恒为 false ⇒ 算路刚开始就被
                    //   判「无路」→ handleUnreachable 取消+重发 → 算路从头开始 → 永远算不完，表现为
                    //   「在密室内走两步就重新规划路线、再也走不动」。改用 isBaritoneBusy()（含算路中）。
                    noPathTicks++;
                    if (noPathTicks > NOPATH_LIMIT) {
                        // 持续尝试抵达：先重规划、再手动挖通，绝不轻易跳过宝库（用户确认所有宝库均可达）。
                        handleUnreachable(client, active.getRedCandlePos());
                    }
                } else {
                    noPathTicks = 0;
                    ClientPlayerEntity p = client.player;
                    // 卡死检测：已寻路却长时间无位移（表现为「锁定蜡烛却原地不动、走一步就恢复寻路」）→
                    // 先尝试直接挖掉玩家附近的蜡烛清出通路，再重发寻路；没有可挖蜡烛才转手动挖兜底。
                    // ★ 2.0.311：Baritone 正在算路时玩家本来就不该动 —— 绝不计入卡死，否则 15 tick 就取消重发，
                    //   同样会把算路打断（这是「走两步就重新规划」的另一半来源）。
                    boolean calculating = isBaritoneCalculating();
                    boolean moving = p != null && pathLastPos != null && p.getLerpedPos(1.0F).distanceTo(pathLastPos) > 0.15;
                    if (moving || calculating) {
                        pathStuck = 0;
                        pathStuckRounds = 0;
                    } else {
                        pathStuck++;
                    }
                    if (p != null) pathLastPos = p.getLerpedPos(1.0F);
                    if (!calculating && pathStuck > 15) {
                        pathStuck = 0;
                        // 0) 脚底及四邻（N/S/E/W）有蜡烛挡路：先挖掉脚下最贴近玩家的障碍清通（需求3）。
                        // 1) 玩家踩在蜡烛上、头被上方方块卡住：先清出头部空间。
                        // 2) 附近红蜡烛挡路：挖掉清通。
                        // ★ 2.0.311 修正：清障之后不再「每轮都 cancelPathing + beginTarget」——那会把 Baritone
                        //   正在执行的路径与正在挖的方块全部重置并重算 A*，实测 15 tick(0.75s) 就来一次，
                        //   正是用户看到的「走两步就重新规划路线」。
                        //   现在：先只清障（清掉挡路方块后 Baritone 会自行继续沿原路走）；只有连续多轮清障
                        //   仍不能让人动起来（真·假寻路：清掉了 4 轮 / 什么都没清到 2 轮）才重发一次目标。
                        boolean cleared = false;
                        if (p != null && !brokeThisTick && clearCandlesAtFeet(client, p)) {
                            cleared = true;
                        } else if (p != null && !brokeThisTick && clearHeadObstacle(client, p, active.getRedCandlePos())) {
                            cleared = true;
                        } else if (p != null && !brokeThisTick && clearNearbyObstacleCandle(client, p, active.getRedCandlePos())) {
                            cleared = true;
                        }
                        if (cleared) {
                            brokeThisTick = true; // 纳入每 tick 破块互斥锁（与 checkStuckMineHead 头格破块二选一）
                        }
                        if (++pathStuckRounds >= (cleared ? 4 : 2)) {
                            pathStuckRounds = 0;
                            cancelPathing();
                            releaseMoveKeys(client);
                            beginTarget(client, active);
                        }
                        if (cleared) {
                            return false;
                        }
                    }
                    if (pathTimer > PATH_TIMEOUT) {
                        // 长时间寻路未完成（卡在某处）：同样走持续尝试逻辑（重规划→手动挖→极高兜底才跳过）
                        handleUnreachable(client, active.getRedCandlePos());
                    }
                }
            }
            case INTERACTING -> stepInteract(client, active);
            default -> active = null;
        }
        return false;
    }

    /**
     * ★ 2.0.314（用户要求）：目标已经「够得着且看得见」→ 直接进入交互阶段，不再为凑 ARRIVE_DIST(3.0) 一直算路。
     * 实测（autovault_20260920_124200.log）：玩家停在离目标 3.4 格、十字准星已经对着蜡烛，
     * 却因为不满足「≤3.0」而始终留在 PATHING、26 秒反复重规划、一步不动。
     */
    private boolean canWorkTargetNow(MinecraftClient client, ClientPlayerEntity p, TreasureTarget t) {
        if (client.world == null || p == null || t == null) return false;
        BlockPos pos = t.getRedCandlePos();
        if (pos == null) return false;
        double d2 = p.getLerpedPos(1.0F).squaredDistanceTo(
                pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        if (d2 > 4.5 * 4.5) return false;              // 够不到：继续靠近
        // ★ 2.0.322（用户报「明明蜡烛可以直接挖，就是卡着」）判据与 clearVaultCandles(2.0.316) 统一为
        //   **准星（眼睛→蜡烛瞄点）射线通畅即为可挖**。旧的 isObstructedBetween 是「脚部+头部两条射线」，
        //   只要脚部那条被地板/台阶边缘蹭到就误判「有遮挡」→ 这里返回 false → 玩家被判「还没到位」→
        //   继续对「蜡烛所在格」寻路（GoalNear 对不可站立格永远差一格、永远不可达）→ 反复取消重算卡死。
        if (lineClearToCandle(client, p.getBlockPos(), pos)) return true;
        return !isObstructedBetween(client, p, pos);   // 准星被挡但身位射线通畅：同样视为可挖
    }

    private void beginTarget(MinecraftClient client, TreasureTarget t) {
        t.setState(TreasureTarget.State.PATHING);
        pathTimer = 0;
        noPathTicks = 0;
        pathStuck = 0;
        pathStuckRounds = 0;    // ★ 2.0.311：新目标重置「连续清障未果」计数
        stuckHeadRounds = 0;
        pathLastPos = null;
        manualDigging = false;
        vaultDiscardPending = false;
        vaultOpenRetry = 0;     // 新目标：重置开宝库重试计数
        candleClearGuard = 0;   // 新目标：重置拆蜡烛保护计时
        manualTicks = 0;
        ClientPlayerEntity p = client.player;
        BlockPos candle = t.getRedCandlePos();
        // ★ 2.0.115 修复问题3：密室内蜡烛在玩家下方 → 用男中音「短下挖」到蜡烛列（目标 Y=蜡烛真实 Y，在密室层内
        //   向下挖隧道），到位后 INTERACTING 开 vault。不再走 DESCEND_VERTICAL 竖井破块（竖井破块收尾必衔接
        //   enterVaultRunWithTargets 大范围扫描 → 即问题2卡顿源，且密室内下挖本该精细）。
        //   与此前「地表启动不男中音下挖」互不冲突——后者指向地表/落地下挖路径，不进 considerCandle 的 beginTarget 下挖分支。
        // ★ 2.1.1（autovault_20260921_120104 根因修复）：寻路目标不能再钉在「墙上的陶瓦标记」上。
        //   实测：标记 (-1229233,-35,-1005576) 周围没有可站相邻格 → pathTo 退化成 GoalXZ（Y 自由）→
        //   Baritone 判达停下、玩家停在 4.5 格外，而看门狗又按三维距离判「没进展」→ 取消重发 120+ 次，
        //   12 分钟一个宝库都没推进。**宝库才是要去的地方**：优先直接寻路到「宝库正上方」这个可站格
        //   （开宝库本来就要求站在宝库顶），标记只是位置提示；拿不到宝库顶才退回标记/可站相邻格。
        BlockPos digGoal = (p != null) ? new BlockPos(candle.getX(), candle.getY(), candle.getZ()) : candle;
        if (t.getVaultPos() != null) {
            BlockPos vTop = vaultApproachGoal(client, t.getVaultPos(), p);
            if (vTop != null) digGoal = vTop;
        } else if (p != null) {
            BlockPos app = findCandleApproach(client, p, candle);
            if (app != null) digGoal = app;
        }
        this.currentGoal = digGoal;
        if (p != null) {
            // ★ 2.0.115 修复问题3：到位判定基于蜡烛真实坐标（含 Y=candle.getY()），下挖到蜡烛层才转 INTERACTING
            double hd = p.getLerpedPos(1.0F).squaredDistanceTo(candle.getX() + 0.5, candle.getY() + 0.5, candle.getZ() + 0.5);
            if (hd <= ARRIVE_DIST * ARRIVE_DIST) {
                t.setState(TreasureTarget.State.INTERACTING);
                interactTimer = 0;
                mineTimer = 0;
                vaultTriggered = false;
                return;
            }
        }
        // ★ 2.0.314（用户要求）：目标若已「够得着且看得见」→ 直接进交互，不必先走到 3 格内
        if (p != null && canWorkTargetNow(client, p, t)) {
            t.setState(TreasureTarget.State.INTERACTING);
            interactTimer = 0;
            mineTimer = 0;
            vaultTriggered = false;
            return;
        }
        Object baritone = getBaritone();
        if (baritone == null) {
            sendChat("§c[fuyi] 未找到 Baritone，无法寻路！");
            t.setState(TreasureTarget.State.SKIPPED);
            return;
        }
        // ★ 2.0.314（用户要求）：digGoal 是「陶瓦标记所在格」——它被方块占着、且 Baritone 被禁止破坏红陶瓦，
        //   直接用 GoalBlock 是死目标（永远走不进去）。pathTo() 内部已按规则把它降级为 GoalNear(2)，
        //   由 Baritone 自己挑一个能站过去的相邻格。
        // ★ 2.1.1：现在 digGoal 优先是「宝库正上方」（可站格，见上），只有拿不到宝库顶时才退回标记。
        pathTo(client, digGoal);
    }

    private void stepInteract(MinecraftClient client, TreasureTarget t) {
        interactTimer++;
        // 注：开宝库前清场逻辑已改为由试炼刷怪笼声音驱动（见 onSpawnerSound / updateSoundKill）：
        // 听到充能声(detect_player)才 deferred 当前宝库并进入 KILL 清怪，听到开启声(open_shutter)全部平息后才
        // 继续开记忆中的宝库——这才是真正的「先清怪再开宝库」，而非路上顺手打怪（无法避免骚扰）。
        if (!vaultTriggered) {
            if (t.getVaultPos() != null && !t.isVaultOpened() && !openedVaults.contains(t.getVaultPos())) {
                // 关键：仅在玩家走到宝库周边 VAULT_OPEN_R 格内才拿钥匙/发开宝库包。
                // 隔着墙时（人还在红蜡烛处、离宝库 >4 格）绝不动用钥匙——否则 ensureHoldingKey 会把钥匙
                // SWAP 进 1 号位并持续发包，钥匙死锁在主手、镐切不回来，导致后续挖穿墙壁的动作无法进行。
                // 四格外：保持主手为镐，让寻路/手动挖墙继续逼近（见 stepVaultPhase 的 PATHING 挖掘兜底）。
                ClientPlayerEntity pp = client.player;
                if (pp == null || t.getVaultPos() == null
                        || !isAdjacentToVault(pp.getBlockPos(), t.getVaultPos())) {
                    // 尚未「贴着」宝库（一阶毗邻，曼哈顿距离==1、天然无墙）：绝不动用钥匙、维持镐，
                    // 由 Baritone 继续挖墙/寻路逼近到宝库相邻格。避免隔着墙就把钥匙卡在主手、
                    // 进而用钥匙去挖墙（钥匙挖不动墙、且隔着墙也开不了宝库）。只有真正站到宝库一阶
                    // 毗邻格（上下前后左右直接相邻、中间没有墙）才拿钥匙并开宝库。
                    BlockPos approach = vaultApproachGoal(client, t.getVaultPos(), pp);
                    if (approach != null) {
                        ensurePathTo(client, approach);
                    }
                    return;
                }
                if (!ChestOpener.ensureHoldingKey(client)) {
                    if (interactTimer > 40) {
                        sendChat("§c[fuyi] 背包中没有「不详试炼钥匙」，跳过该标记。");
                        t.setState(TreasureTarget.State.SKIPPED);
                        active = null;
                    }
                    return;
                }
                // 需求3：直接以玩家右键点击方式消耗钥匙——命中点在面中心、先发包转向与选中槽、静候后再交互
                // （见 ChestOpener.openVaultWithKey 的 AIM 两阶段；旋转/选中槽由该方法自行发包，无需此处再 lookAt）。
                int r = ChestOpener.openVaultWithKey(client, t.getVaultPos());
                if (r == ChestOpener.VAULT_SENT) {
                    t.setVaultOpened(true); // 仅表示「已发送右键交互包」；真正消耗钥匙由开启声音(onVaultSound)确认
                    lastVaultPos = t.getVaultPos(); // 记住最后一个被开宝库，用于挑选最近的刷怪笼清除
                                        // 每开一个宝库：原地丢弃所有废弃物（保持背包通畅，便于连续开宝库）。
                    vaultDiscardPending = true;
                    // ★ 2.0.312（用户要求）「开完宝库必须一直停在宝库正上方」：
                    //   旧逻辑 = lootStandPos 优先取水平四邻（宝库侧面）+ 到位判定用 LOOT_PICKUP_R(4 格) 粗半径
                    //   ⇒ 人一开完就被带离宝库顶、走到「宝库前面/侧面」站着（用户反复改都没治好的根因）。
                    //   现在：拾取点优先取宝库正上方；开完那一刻人本来就在宝库顶（isAdjacentToVault 保证 feet==vault.up()），
                    //   于是直接判「已到位、原地停留」，并取消任何残留寻路，绝不横移。
                    lootGoal = lootStandPos(client, t.getVaultPos());
                    boolean alreadyOnSpot = lootGoal != null && atLootStand(pp, lootGoal);
                    goingToLoot = lootGoal != null && !alreadyOnSpot;
                    lootStaying = alreadyOnSpot;
                    lootTimer = 0;
                    if (goingToLoot) {
                        pathTo(client, lootGoal);
                    } else if (alreadyOnSpot) {
                        cancelPathing();
                        releaseMoveKeys(client);
                    }
                    // 等待开启声音确认是否真正消耗钥匙；超时未收到（或收到解锁失败声）则 retryVaultOpen 重新尝试。
                    awaitingVaultOpenSound = true;
                    vaultOpenSoundWait = 0;
                    vaultOpenRetry = 0; // 成功开启，重置重试计数
                    vaultTriggered = true;
                    interactTimer = 0;
                    return;
                } else if (r == ChestOpener.VAULT_FAIL) {
                    // 无法开（无钥匙等）：有限重试，最多 VAULT_OPEN_RETRY_MAX 次。
                    vaultOpenRetry++;
                    if (vaultOpenRetry <= VAULT_OPEN_RETRY_MAX) {
                                                interactTimer = 0; // 稍后再试（仍留在 !vaultTriggered 分支，保持重试）
                        return;
                    } else {
                        sendChat("§c[fuyi] 开启宝库失败，已达重试上限，跳过 " + t.getVaultPos());
                        t.setState(TreasureTarget.State.SKIPPED);
                        active = null;
                        return;
                    }
                }
                // r == VAULT_AIMING：本 tick 仅瞄准（已发选中槽包+旋转包，静候服务器应用），不推进、不重试
                return;
            } else {
                // 已开启过（进度记忆/已开记录）或附近无宝库：绝不重开，直接标记完成，不再消耗钥匙、不再挖蜡烛。
                BlockPos evp = t.getVaultPos();
                if (evp != null && openedVaults.contains(evp)) {
                    t.setVaultOpened(true);
                }
                sendChat("§7[fuyi] 宝库 " + (evp != null ? evp : "?") + " 已开启过/无宝库，直接跳过，绝不重开。");
                t.setState(TreasureTarget.State.DONE);
                active = null;
            }
            vaultTriggered = true;
            interactTimer = 0;
            return;
        }
        // vaultTriggered 之后：先走到宝库周边吸取掉落物，再挖蜡烛（不再原地静止）。
        if (goingToLoot) {
            ClientPlayerEntity pp = client.player;
            lootTimer++;
            if (lootGoal != null && pp != null
                    && (atLootStand(pp, lootGoal) || nearEnough(pp, lootGoal, LOOT_PICKUP_R))) {
                // 已到达宝库周边：先停留吸取掉落物（约 8 秒），再挖蜡烛 —— 不再一到达就走。
                goingToLoot = false;
                lootStaying = true;
                lootTimer = 0;          // 重置为「停留计时」
                // ★ 2.0.312：必须取消寻路并松键！旧代码不取消，Baritone 会继续执行「走到宝库侧面」的旧目标，
                //   于是人从宝库顶被带到宝库前面站着（用户反馈的位置漂移的直接原因）。
                cancelPathing();
                releaseMoveKeys(client);
            } else if (lootTimer > LOOT_TIMEOUT) {
                // 前往宝库周边受阻（障碍物/无法寻路，表现为原地反复跳跃）：放弃吸取掉落物，直接挖蜡烛，
                // 绝不在此卡住（不再无限重发寻路、也不卡在障碍处上下跳）。
                                goingToLoot = false;
                lootStaying = false;
                lootGoal = null;
                lootTimer = 0;
                interactTimer = 0;
                } else if (lootGoal != null) {
                    ensurePathTo(client, lootGoal);
                }
            return;
        }
        // 每开一个宝库：原地丢弃所有废弃物（优先于任何停留，保持背包通畅，便于连续开宝库）。
        // 关键修复：必须在 vaultStayActive（宝库开启窗口）之前完成——否则会被窗口截留，
        // 导致 lootStaying 死锁、丢垃圾与离开整段到不了（表现为「开完宝库不丢垃圾也不离开」）。
        if (vaultDiscardPending) {
            if (discardWasteInPlace(client)) {
                vaultDiscardPending = false;
                interactTimer = 0; // 丢弃完成 → 重置挖掘前等待计时，进入挖蜡烛
            }
            return;
        }
        // 已到达宝库周边、正处于「停留吸取掉落物」阶段：原地不动，等满 LOOT_STAY(≈8s) 再挖蜡烛。
        if (lootStaying) {
            lootTimer++;
            // ★ 2.0.312（用户要求）：停留期间必须一直待在宝库正上方——被怪/风弹/自己滑走就立刻走回去；
            //   未回到位时不消耗停留时长（但最多给 LOOT_STAY 的时长去回位，超时照旧结束停留，绝不卡死）。
            ClientPlayerEntity lp = client.player;
            if (lootGoal != null && lp != null && !atLootStand(lp, lootGoal) && lootTimer <= LOOT_STAY) {
                ensurePathTo(client, lootGoal);
                return;
            }
            if (lootTimer > LOOT_STAY) { // 独立到期：不再受 vaultStayActive 卡（修复 lootStaying 被窗口死锁）
                lootStaying = false;
                lootTimer = 0;
                interactTimer = 0; // 重置挖掘前的等待计时
            }
            return;
        }
        // 宝库开启窗口内：玩家必须留在宝库周边（最高优先级），绝不挖蜡烛/离开，即便刷怪笼激活也不离开。
        // 废弃物已在上方 vaultDiscardPending 阶段丢弃完毕，窗口结束后再挖蜡烛。
        // ★ 2.0.50 修复「视角锁定但不挖掘 / 不前往下一宝库」：本服未发「关闭声」时 vaultStayTimer 恒 0，
        //   只能靠 VAULT_STAY_MAX(≈10s) 兜底，若运行不足 30s 则表现为永久停留（视角锁定、不挖、不 DONE）。
        //   此处每 tick 独立计 vaultStayBlockTicks，超过 VAULT_STAY_BLOCK_MAX(≈8s) 强制关窗口并解除丢弃阻塞，
        //   确保 bot 无论如何都会继续 loot→挖蜡烛→DONE→前往下一宝库，绝不永久卡在 vault 旁。
        if (vaultStayActive) {
            vaultStayBlockTicks++;
            if (vaultStayBlockTicks > VAULT_STAY_BLOCK_MAX) {
                vaultStayActive = false;
                vaultDiscardPending = false; // 解除「丢垃圾阶段」对静止/未寻路的门控阻塞，避免卡在丢垃圾不前往
                vaultStayBlockTicks = 0;
                sendChat("§e[fuyi] 宝库停留窗口超时（未收到关闭声），强制结束窗口并继续。");
            }
            return;
        }
        if (interactTimer < OPEN_WAIT) {
            return;
        }
        // 需求5：宝库周边蜡烛一律拆除（不再仅挡路才挖）。开启 + 吸取掉落物 + 原地丢弃 全部完成后，
        // 扫描宝库周边（半径 CANDLE_CLEAR_R）所有红蜡烛(RED_CANDLE)，逐个（破块前先发包转向规避 Grim RotationBreak）
        // 破掉；全部清完才标记 DONE。candleClearGuard 兜底：个别蜡烛若始终无法破坏，超时也强制完成，避免卡死。
        candleClearGuard++;
        if (clearVaultCandles(client, t.getVaultPos()) || candleClearGuard > 240) {
            lastVaultPos = (t.getVaultPos() != null) ? t.getVaultPos() : t.getRedCandlePos();
            t.setState(TreasureTarget.State.DONE);
            active = null;
        }
    }

    /**
     * 手动挖兜底：Baritone 真无路时，由玩家破块向蜡烛掘进，逼近后再让 Baritone 重新规划。
     * 蜡烛本身已被排除在刷怪笼 14 格外，故掘进方向不会撞进刷怪笼激活半径。
     *
     * 关键点：必须「站定破块」——若边走边破（旧逻辑），客户端会因玩家移动/超出触及距离自动 abort 本次挖掘、
     * 进度归零、下一 tick 从头再来，表现为「挖到一半重新开始挖、用镐挖泥土也挖不掉」。故正前方/高低差补挖的
     * 方块一律先用 blockBreaker 站定挖掉（期间释放移动键），挖通后才恢复前进。
     */
    private void manualApproachTick(MinecraftClient client, BlockPos candle) {
        ClientPlayerEntity p = client.player;
        if (p == null || client.world == null) {
            return;
        }
        // 每 tick 破块互斥锁：checkStuckMineHead（先于本方法执行）若已用头格破块占锁，本兜底本 tick 不再破块，
        // 避免两个入口对同一 tick 不同方块 ABORT+START（空挖）。
        if (brokeThisTick) {
            return;
        }
        ensureHoldingPickaxe(client); // 手动掘进用镐，确保主手持镐
        Direction f = p.getHorizontalFacing();
        BlockPos front = p.getBlockPos().offset(f);
        // 正前方实体方块：站定挖掉再前进（边走边破会让客户端 abort 挖掘 → 进度重启、永远挖不掉，并触发
        // Grim PositionBreakA/AirLiquidBreak/FastBreak/Timer）。
        if (isBreakableSolid(client, front)) {
            if (blockBreaker.ticks() > 60) { // 超时兜底：不可破/异常，放弃该格，交给上层重规划
                blockBreaker.reset();
            } else if (blockBreaker.mine(client, p, front)) {
                blockBreaker.reset();
                brokeThisTick = true; // 占锁
            }
            return; // 本 tick 站定挖前方，绝不前进
        }
        // 高低差补挖（仅当前方已清空、需要抬升/下降时）
        double dy = (candle.getY() + 0.5) - p.getY();
        if (dy > 1.5) {
            BlockPos up = front.up();
            if (isBreakableSolid(client, up)) {
                if (blockBreaker.ticks() > 60) {
                    blockBreaker.reset();
                } else if (blockBreaker.mine(client, p, up)) {
                    blockBreaker.reset();
                    brokeThisTick = true;
                }
                return;
            }
        } else if (dy < -1.5) {
            BlockPos down = front.down();
            if (isBreakableSolid(client, down)) {
                if (blockBreaker.ticks() > 60) {
                    blockBreaker.reset();
                } else if (blockBreaker.mine(client, p, down)) {
                    blockBreaker.reset();
                    brokeThisTick = true;
                }
                return;
            }
        }
        blockBreaker.reset(); // 前方已通畅：解除挖掘锁，照常朝蜡烛前进
        double dx = (candle.getX() + 0.5) - p.getX();
        double dz = (candle.getZ() + 0.5) - p.getZ();
        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        p.setYaw(yaw); // 朝向蜡烛（本地视角）；移动由按键驱动
        setKey(client.options.forwardKey, true);
        setKey(client.options.jumpKey, p.isOnGround() && Math.abs(dy) > 1.0);
    }

    /** 是否为「可手动破掉的实体方块」（空气/液体/基岩/屏障/黑曜石除外）。 */
    private boolean isBreakableSolid(MinecraftClient client, BlockPos bp) {
        if (client.world == null) {
            return false;
        }
        var st = client.world.getBlockState(bp);
        return !st.isAir() && client.world.getFluidState(bp).isEmpty()
                && !st.isOf(Blocks.BEDROCK) && !st.isOf(Blocks.BARRIER)
                && !st.isOf(Blocks.OBSIDIAN);
    }

    /**
     * 蜡烛寻路卡死时清障：玩家附近（水平 ≤2、竖直 ±1）存在「非当前目标」的红色蜡烛时，直接挖掉清出通路，
     * 并把该蜡烛在 targets 中标记为已完成（避免后续重复处理），随后由调用方重发寻路。
     * 不挖当前目标蜡烛（避免跳过「到达→开宝库→挖蜡烛」流程）。返回是否挖掉了至少一根。
     */
    private boolean clearNearbyObstacleCandle(MinecraftClient client, ClientPlayerEntity p, BlockPos exclude) {
        if (client.world == null || p == null) {
            return false;
        }
        BlockPos pp = p.getBlockPos();
        BlockPos first = null;
        scan:
        for (int dx = -2; dx <= 2; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos c = pp.add(dx, dy, dz);
                    if (c.equals(exclude)) {
                        continue; // 不挖当前目标蜡烛
                    }
                    if (client.world.getBlockState(c).isOf(Blocks.RED_CANDLE)) {
                        first = c;
                        break scan; // 蜡烛挡路 → 作为最后手段挖掉（用户要求：只有挡路才挖）
                    }
                }
            }
        }
        // 若锁定蜡烛已不在玩家周边扫描范围内（玩家移动/新上下文），重置改锁本次第一根。
        if (lockObstacle.target != null) {
            if (Math.abs(lockObstacle.target.getX() - pp.getX()) > 2
                    || Math.abs(lockObstacle.target.getY() - pp.getY()) > 1
                    || Math.abs(lockObstacle.target.getZ() - pp.getZ()) > 2) {
                lockObstacle.target = null;
                lockObstacle.ticks = 0;
            }
        }
        // 持久化(2.0.28)：锁定一根连续破到消失才换，避免多蜡烛时目标反复跳变空挥。各入口独立锁定互不覆盖。
        if (!minePersistCandle(client, p, first, lockObstacle, true)) {
            return false;
        }
        // 标记该蜡烛已完成，避免后续重复寻路/处理（蜡烛不纳入进度）。
        if (lockObstacle.target != null) {
            for (TreasureTarget t : targets.values()) {
                if (t.getRedCandlePos().equals(lockObstacle.target)
                        && t.getState() != TreasureTarget.State.DONE) {
                    t.setState(TreasureTarget.State.DONE);
                }
            }
        }
        return true;
    }

    /**
     * 需求3：玩家有寻路目标且长时间不动时，检测「脚底」（玩家站立所在块）及以脚底为中心的四格毗邻
     * （N/S/E/W 同层）是否存在蜡烛；若有，先发包欺骗（让服务器看到指向该块的旋转，规避 Grim RotationBreak），
     * 再破块清障。返回是否至少挖掉一根蜡烛。
     * 注意：这里清的是真正的红蜡烛（红带釉陶瓦是寻路目标标记，不在此处被破坏）——蜡烛会阻止玩家行动，
     * 挖掉后仍能靠红带釉陶瓦找到宝库。
     */
    private boolean clearCandlesAtFeet(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null || p == null) {
            return false;
        }
        BlockPos feet = p.getBlockPos();
        // 脚底（玩家站立所在块）+ 四邻（东/西/南/北，同层）。
        BlockPos[] around = new BlockPos[]{
                feet,
                feet.add(1, 0, 0),
                feet.add(-1, 0, 0),
                feet.add(0, 0, 1),
                feet.add(0, 0, -1),
        };
        BlockPos first = null;
        for (BlockPos c : around) {
            if (client.world.getBlockState(c).isOf(Blocks.RED_CANDLE)) {
                first = c;
                break; // 只取第一根：避免一次调用连破多根 → 同 call 内 ABORT+START 空挥（2.0.27）
            }
        }
        return minePersistCandle(client, p, first, lockFeet, true);
    }

    /**
     * 蜡烛寻路卡死且「蜡烛本身未挡路」时清出头部空间：玩家踩在蜡烛上导致身体抬高，前进时头部撞上走廊
     * 天花板/上方方块而被卡住。此处破坏「玩家头部所在格（bp.up(1)）」及其「朝目标方向的相邻头部格」中
     * 可破坏的实心方块，使玩家能低头上前通过。不破坏基岩/屏障/黑曜石，也不破坏脚下蜡烛（那由
     * clearNearbyObstacleCandle 处理）。返回是否至少破坏了一格。
     */
    /**
     * 持久化破一根红蜡烛（2.0.28 改为接受独立 CandleLock）：若已锁定 lock.target 且它仍是红蜡烛，连续破它（忽略 candidate）；
     * 否则采纳 candidate（本 tick 新选出的第一根/最近一根）并锁定。返回 true=正在破（未清完），false=无目标可破（已清完）。
     * 关键：lock 由调用方独占（lockStray/lockVault/lockFeet/lockObstacle 各一），杜绝多入口共享同一目标互相覆盖导致的空挥。
     */
    /** 选出「朝向玩家且暴露（相邻格为空气/流体）」的破块面；若蜡烛六面全被实心方块包裹（埋在墙/方块里）返回 null。
     *  修复空挖：faceTowardPlayer 可能返回被挡住的面对（如玩家在蜡烛正下方却返回 DOWN 底面），服务端因该面不可破而忽略。 */
    private Direction pickBreakFace(MinecraftClient client, ClientPlayerEntity p, BlockPos candle) {
        if (client.world == null || p == null) return null;
        Direction best = null;
        double bestScore = -1.0;
        Vec3d toPlayer = new Vec3d(p.getX() - (candle.getX() + 0.5),
                p.getY() - (candle.getY() + 0.5), p.getZ() - (candle.getZ() + 0.5));
        for (Direction d : Direction.values()) {
            BlockPos adj = candle.offset(d);
            BlockState adjSt = client.world.getBlockState(adj);
            // 该面相邻格必须是空气/流体才算暴露（被实心方块挡住的面无法从此破）
            if (!adjSt.isAir() && adjSt.getFluidState().isEmpty()) {
                continue;
            }
            double dot = toPlayer.x * d.getOffsetX() + toPlayer.y * d.getOffsetY() + toPlayer.z * d.getOffsetZ();
            if (dot > bestScore) {
                bestScore = dot;
                best = d;
            }
        }
        return best;
    }

    /**
     * ★ 2.0.313（用户要求2）：为「挖这根蜡烛」挑一个能破到它的站位。
     *
     * <p>★ 2.0.314（用户要求）候选表被改过：**不再包含「蜡烛正上方一格」**——Baritone 的 canWalkOn
     * 只认完整方块，蜡烛的碰撞箱很小 ⇒「脚踩蜡烛」的格永远不可达（实测人站着不动、反复算路）。
     * 现在只挑「同层四邻 / 四邻上方 / 隔一格」这些**支撑是真正方块**的格，
     * 并要求「该格空气 + 落脚支撑可站 + 从该站位到蜡烛瞄点的视线无实心遮挡」。
     * 找不到返回 null（由调用方走原有兜底/放弃逻辑）。
     */
    private BlockPos findCandleApproach(MinecraftClient client, ClientPlayerEntity p, BlockPos candle) {
        if (client.world == null || candle == null) return null;
        BlockPos[] cands = {
                candle.north(), candle.south(), candle.east(), candle.west(),                     // 同层四邻：站蜡烛旁地面上
                candle.north().up(), candle.south().up(), candle.east().up(), candle.west().up(), // 四邻上方（垫高看下去）
                candle.north(2), candle.south(2), candle.east(2), candle.west(2)                  // 隔一格（贴脸被挡时）
        };
        for (BlockPos c : cands) {
            if (!client.world.getBlockState(c).isAir()) continue;                 // 站位格必须空
            if (!walkableSupport(client, c.down())) continue;                     // ★ 落脚必须是真方块（蜡烛/陶瓦不算）
            if (isForbiddenPathGoal(client, c)) continue;                         // ★ 双保险：绝不给被禁目标
            if (lineClearToCandle(client, c, candle)) {
                return c.toImmutable();
            }
        }
        return null;
    }

    /** ★ 2.0.313：从「任意站位 stand」的眼睛向蜡烛瞄点(CANDLE_AIM_Y)做 0.1 格射线，无实心遮挡才算能挖。 */
    private boolean lineClearToCandle(MinecraftClient client, BlockPos stand, BlockPos candle) {
        if (client.world == null) return false;
        Vec3d eye = new Vec3d(stand.getX() + 0.5, stand.getY() + 1.62, stand.getZ() + 0.5);
        Vec3d aim = new Vec3d(candle.getX() + 0.5, candle.getY() + CANDLE_AIM_Y, candle.getZ() + 0.5);
        double dx = aim.x - eye.x, dy = aim.y - eye.y, dz = aim.z - eye.z;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (dist < 0.2) return true;
        int steps = (int) Math.ceil(dist * 10.0);
        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            BlockPos bp = BlockPos.ofFloored(eye.x + dx * t, eye.y + dy * t, eye.z + dz * t);
            if (bp.equals(candle)) break;
            BlockState st = client.world.getBlockState(bp);
            if (st.isAir() || !st.getFluidState().isEmpty()) continue;
            return false; // 中间夹着实体方块：该站位挖不到
        }
        return true;
    }

    /** 体素射线检测：玩家与蜡烛之间是否夹着实心方块。
     *  ★ 重写(2026-08-17)：用户要求「无遮挡」必须是玩家「从头到脚两格方块高度完全是空气」——
     *    不只检查眼睛（上半身）那一条线，而是同时检查脚部高度与头部高度两条射线，
     *    任一条夹到实心方块即判遮挡（典型如半砖挡在脚前，旧逻辑因视线从上方空气穿过而误判无遮挡→空挖）。
     *  有遮挡返回 true（不挖）；仅空气/流体穿过返回 false（无遮挡，可挖）。 */
    private boolean isObstructedBetween(MinecraftClient client, ClientPlayerEntity p, BlockPos target) {
        return firstObstructionBetween(client, p, target) != null;
    }

    /** 沿「玩家脚→头两格高度」两条射线扫向蜡烛，返回首个夹着的实心方块（用于半砖疏通）；无遮挡返回 null。
     *  排除蜡烛本身、玩家占据的格（脚/头）、脚下地板（feet.down，站地板上视线擦过边缘会误判）。 */
    private BlockPos firstObstructionBetween(MinecraftClient client, ClientPlayerEntity p, BlockPos target) {
        if (client.world == null || p == null) return null;
        int feetY = p.getBlockY();
        BlockPos feet = p.getBlockPos();
        BlockPos head = feet.up();
        for (int lvl = 0; lvl < 2; lvl++) { // 0=脚部高度, 1=头部高度
            double yc = (feetY + lvl) + 0.5;
            Vec3d from = new Vec3d(p.getX(), yc, p.getZ());
            Vec3d center = new Vec3d(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5);
            double dx = center.x - from.x, dy = center.y - from.y, dz = center.z - from.z;
            double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (dist < 0.2) continue;
            int steps = (int) Math.ceil(dist * 4.0); // 0.25 格分辨率
            for (int i = 1; i < steps; i++) {
                double t = (double) i / steps;
                BlockPos bp = BlockPos.ofFloored(from.x + dx * t, from.y + dy * t, from.z + dz * t);
                if (bp.equals(target) || bp.equals(feet) || bp.equals(head) || bp.equals(feet.down())) continue;
                BlockState st = client.world.getBlockState(bp);
                if (!st.isAir() && st.getFluidState().isEmpty()) {
                    return bp;
                }
            }
        }
        return null;
    }

    /** ★ 2.0.116（需求4）：从「玩家眼睛」朝蜡烛瞄准点(y=CANDLE_AIM_Y)做细分辨率(0.1格)射线，
     *  命中第一个实心方块——只要是「可破障碍」(isBreakableObstacle 为真：实心、非流体、且非 vault/ominous_vault/
     *  基岩/屏障/黑曜石)就 lookAt+破块疏通，返回 true（即蜡烛隔着墙/实体方块也挖掉，但不详宝库绝不挖）；
     *  若命中不可破物(vault/ominous_vault/基岩等)则绝不挖、返回 false。
     *  消除旧 firstObstructionBetween 只用「脚+头两射线」、与真实挖蜡烛瞄准高度(CANDLE_AIM_Y)对不上导致漏检的死角。
     *  超出破块 reach(4.5格) 时不空挥（沿用 2.0.49 防护），交回主逻辑寻路靠近。 */
    private boolean clearSlabToCandle(MinecraftClient client, ClientPlayerEntity p, BlockPos candle) {
        if (client.world == null || p == null || candle == null) return false;
        Vec3d eye = p.getEyePos();
        Vec3d aim = new Vec3d(candle.getX() + 0.5, candle.getY() + CANDLE_AIM_Y, candle.getZ() + 0.5);
        double dx = aim.x - eye.x, dy = aim.y - eye.y, dz = aim.z - eye.z;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (dist < 0.2) return false;
        final double reachSq = 4.5 * 4.5;
        int steps = (int) Math.ceil(dist * 10.0); // 0.1 格分辨率，确保半砖不漏检
        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            BlockPos bp = BlockPos.ofFloored(eye.x + dx * t, eye.y + dy * t, eye.z + dz * t);
            if (bp.equals(candle)) break;
            BlockState st = client.world.getBlockState(bp);
            if (st.isAir() || !st.getFluidState().isEmpty()) continue;
            // ★ 2.0.116（需求4）：命中实心方块即挖掉疏通——只要是可破障碍(isBreakableObstacle 已排除 vault/ominous_vault/
            //   基岩/屏障/黑曜石/流体)就挖，不再限于半砖。即「蜡烛隔着墙(实体方块)也挖掉，但不详宝库不挖」。
            if (isBreakableObstacle(client.world, bp, st)) {
                double bx = bp.getX() + 0.5 - p.getX();
                double by = bp.getY() + 0.5 - p.getY();
                double bz = bp.getZ() + 0.5 - p.getZ();
                if (bx * bx + by * by + bz * bz > reachSq) return false; // 够不到：不空挥，交回主逻辑靠近
                ensureHoldingPickaxe(client);
                lookAtBlockPacket(p, bp);
                if (!brokeThisTick) {
                    client.interactionManager.updateBlockBreakingProgress(bp, InteractionUtil.faceTowardPlayer(p, bp));
                    brokeThisTick = true;
                }
                lookAtBlockPacket(p, candle);
                return true;
            }
            return false; // 不可破物(vault/ominous_vault/基岩/屏障/黑曜石/流体)：不挖，交回主逻辑(pathTo 或 240t 兜底)
        }
        return false;
    }

    private boolean minePersistCandle(MinecraftClient client, ClientPlayerEntity p, BlockPos candidate, CandleLock lock, boolean useOcclusion) {
        // 可达性门控：玩家距蜡烛中心 ≤ 4.5 格（含余量）才真正破块；超出则只保持锁定、lookAt 等待靠近，
        // 绝不调用 breakBlock —— 杜绝「够不到却原地空挥」反复发破块包被服务端忽略导致进度停滞。
        // 仍保留 240 tick 超时放弃，避免被永久卡在某根够不到的蜡烛上。
        final double reachSq = 4.5 * 4.5;
        if (lock.target != null && client.world != null
                && client.world.getBlockState(lock.target).isOf(Blocks.RED_CANDLE)) {
            lock.ticks++;
            if (lock.ticks > 240) { // 约 12s 仍挖不掉（不可达/够不到）→ 放弃该格放行下一根，避免永久卡死
                lock.target = null;
                lock.ticks = 0;
                if (lock.opened) { // 超时放弃也收尾关闭背包界面，避免残留开启
                    lock.opened = false;
                    closeBackpack(client);
                }
                return false;
            }
            ensureHoldingPickaxe(client);
            if (p != null) lookAtBlockPacket(p, lock.target, CANDLE_AIM_Y);
            if (p != null) {
                double dx = p.getX() - (lock.target.getX() + 0.5);
                double dy = p.getY() - (lock.target.getY() + 0.5);
                double dz = p.getZ() - (lock.target.getZ() + 0.5);
                if (!brokeThisTick) {
                    // ★ 2.0.49 修正空挖（用户：不隔着墙壁挖，只有玩家与蜡烛之间无遮挡才挖）：
                    //   ① pickBreakFace 只返回「朝向玩家且暴露（相邻为空气）」的面——蜡烛被墙/方块包裹则该面为 null → 不挖；
                    //   ② isObstructedBetween 体素射线检测玩家视线到蜡烛之间是否夹着实心方块 → 有遮挡则不挖。
                    //   二者任一不满足即放弃本次破块（只 lookAt 等待靠近/绕到无遮挡侧），杜绝「隔着墙空挥」。
                    // ★ 2.0.94：遮挡若是半砖，先挖半砖疏通（眼睛射线检测更准，且只挖半砖、不挖墙/vault）
                    if (clearSlabToCandle(client, p, lock.target)) {
                        return true; // 已疏通半砖，本 tick 不挖蜡烛，下一 tick 再挖
                    }
                    Direction face = pickBreakFace(client, p, lock.target);
                    boolean occluded = useOcclusion && isObstructedBetween(client, p, lock.target);
                    if (face != null && !occluded
                            && (dx * dx + dy * dy + dz * dz) <= reachSq) {
                        client.interactionManager.updateBlockBreakingProgress(lock.target, face);
                        brokeThisTick = true;
                    } else if (face == null || occluded) {
                        // ★ 2.0.313（用户要求2）：被挡（典型：不详宝库/墙夹在玩家与蜡烛之间）或没有暴露面 →
                        //   不再只是「lookAt 干等」，而是寻路到蜡烛旁边/上方再挖；找不到可挖站位才继续等。
                        BlockPos approach = findCandleApproach(client, p, lock.target);
                        if (approach != null
                                && !(p.getBlockX() == approach.getX() && p.getBlockZ() == approach.getZ() && p.isOnGround())) {
                            ensurePathTo(client, approach);
                        }
                    }
                }
            }
            return true;
        }
        lock.ticks = 0;
        if (candidate != null && client.world != null
                && client.world.getBlockState(candidate).isOf(Blocks.RED_CANDLE)) {
            // 本组（连续蜡烛）第一根开始挖 → 打开背包界面（每组一次，而非整个密室一次）
            if (!lock.opened) {
                lock.opened = true;
                openBackpack(client);
                landBackpackTicks = 0; // 蜡烛组开始挖：取消降落后的短暂背包脉冲，避免其倒计时误关本组背包
            }
            lock.target = candidate;
            ensureHoldingPickaxe(client);
            if (p != null) lookAtBlockPacket(p, candidate, CANDLE_AIM_Y);
            if (p != null) {
                double dx = p.getX() - (candidate.getX() + 0.5);
                double dy = p.getY() - (candidate.getY() + 0.5);
                double dz = p.getZ() - (candidate.getZ() + 0.5);
                if (!brokeThisTick) {
                    // ★ 2.0.49 同修正：暴露面 + 无遮挡 双门控，只有玩家与蜡烛之间无遮挡才挖。
                    // ★ 2.0.94：遮挡若是半砖，先挖半砖疏通
                    if (clearSlabToCandle(client, p, candidate)) {
                        return true;
                    }
                    Direction face = pickBreakFace(client, p, candidate);
                    boolean occluded2 = useOcclusion && isObstructedBetween(client, p, candidate);
                    if (face != null && !occluded2
                            && (dx * dx + dy * dy + dz * dz) <= reachSq) {
                        client.interactionManager.updateBlockBreakingProgress(candidate, face);
                        brokeThisTick = true;
                    } else if (face == null || occluded2) {
                        // ★ 2.0.313（用户要求2）：本组第一根也被挡/无暴露面 → 先寻路到蜡烛旁边再挖
                        BlockPos approach = findCandleApproach(client, p, candidate);
                        if (approach != null
                                && !(p.getBlockX() == approach.getX() && p.getBlockZ() == approach.getZ() && p.isOnGround())) {
                            ensurePathTo(client, approach);
                        }
                    }
                }
            }
            return true;
        }
        // 本组（连续蜡烛）已全部挖完、无更多候选 → 关闭背包界面收尾（每组一次）
        if (lock.opened) {
            lock.opened = false;
            closeBackpack(client);
        }
        lock.target = null;
        return false;
    }

    /** 打开背包界面（用户要求「挖蜡烛时打开背包」的客户端动作）。
     *  注意：1.21.8 原版「打开背包」不再向服务器发送 C2S 包（ClientStatusC2SPacket.Mode 仅 PERFORM_RESPAWN / REQUEST_STATS，
     *  1.21 起打开背包为纯客户端行为），故无法按字面发送「打开背包的包」。此处用本地打开背包界面作为对应动作。
     *  若需向特定服务器/框架发自定义「背包打开」包，请提供具体包类，再行替换此处。 */
    private void openBackpack(MinecraftClient client) {
        if (client.currentScreen == null && client.player != null) {
            client.setScreen(new InventoryScreen(client.player));
        }
    }

    /** 关闭背包界面（与 openBackpack 配对，每组蜡烛挖完收尾）。 */
    private void closeBackpack(MinecraftClient client) {
        if (client.currentScreen instanceof InventoryScreen) {
            client.setScreen(null);
        }
    }

    /**
     * 需求5：扫描以 center 为中心、半径 CANDLE_CLEAR_R 的立方体范围内所有红蜡烛(RED_CANDLE)并破掉。
     * 破每块前先 lookAtBlockPacket 发旋转包（规避 Grim RotationBreak）。
     * 返回 true 表示范围内已无任何红蜡烛（全部清除或原本就无）；false 表示仍有蜡烛待清。
     * 注意：只破坏 RED_CANDLE（红蜡烛），不破坏红带釉陶瓦导航标记，避免误拆结构/标记。
     * 采用持久化目标 minePersistCandle：锁定一根连续破到消失才换，杜绝跨 tick 空挥。
     */
    /**
     * 需求5：开完宝库后清周边红蜡烛。宝库附近蜡烛为固定成对排列，采用几何轨迹法：
     * 取范围内「相互距离最近」的两根作为轨迹端点，玩家沿该直线接近、依次破掉（先破离玩家近的一根），
     * 撤掉脆弱的「遮挡射线」判断——下半砖会让眼睛视线从其上方空气穿过→误判无遮挡→空挖。
     * 破块仍由 pickBreakFace（暴露面）门控，保证不隔墙挖。每 tick 重扫，破完一对自动处理下一对/剩余单根。
     * 返回 true=范围内已无红蜡烛；false=仍有待清。
     */
    // 清蜡烛 5 秒无挖掘放弃（改动2）：同一蜡烛瞄准满 100 tick(5s) 仍未挖掉→放弃并回 vault 正上方。
    private final java.util.Set<BlockPos> skippedCandles = new java.util.HashSet<>();
    private BlockPos lastCandleCenter = null;
    private BlockPos lastCandleTarget = null;
    private int candleStuckTicks = 0;

    private boolean clearVaultCandles(MinecraftClient client, BlockPos center) {
        if (client.world == null || center == null) {
            return true;
        }
        ClientPlayerEntity p = client.player;
        if (p == null) return true;
        ensureHoldingPickaxe(client); // 开宝库后主手可能是钥匙，挖蜡烛前必须切回镐
        int r = CANDLE_CLEAR_R;
        // 换 vault（center 变化）→ 重置跳过集合与卡顿计时，避免把上一 vault 的放弃记录带到本 vault
        if (lastCandleCenter == null || !lastCandleCenter.equals(center)) {
            skippedCandles.clear();
            lastCandleCenter = center;
            lastCandleTarget = null;
            candleStuckTicks = 0;
        }
        // 收集范围内所有红蜡烛（排除已放弃的）
        java.util.ArrayList<BlockPos> candles = new java.util.ArrayList<>();
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos c = center.add(dx, dy, dz);
                    if (client.world.getBlockState(c).isOf(Blocks.RED_CANDLE) && !skippedCandles.contains(c)) {
                        candles.add(c);
                    }
                }
            }
        }
        // 已锁定的蜡烛不在本次范围 → 上一 vault 遗留，重置改锁本次周边蜡烛
        if (lockVault.target != null) {
            boolean inRange = false;
            for (BlockPos c : candles) {
                if (c.equals(lockVault.target)) { inRange = true; break; }
            }
            if (!inRange) {
                lockVault.target = null;
                lockVault.ticks = 0;
                lockVault.opened = false;
            }
        }
        if (candles.isEmpty()) {
            lockVault.target = null;
            lockVault.ticks = 0;
            if (lockVault.opened) { lockVault.opened = false; closeBackpack(client); }
            // 范围清空（含全部放弃）→ 重置跳过集合，便于下次进新 vault 重新判定
            skippedCandles.clear();
            return true;
        }
        // 选定本 tick 目标：取范围内离玩家最近的一根蜡烛
        BlockPos target = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos c : candles) {
            double d = c.getSquaredDistance(p.getBlockPos());
            if (d < bestD) { bestD = d; target = c; }
        }
        // ★ 改动2：每根蜡烛「瞄准但 5 秒未挖掉」即放弃。仅当「本 tick 确实没在挖」才累计卡顿：
        //   ① 在触及范围内但无合法破面/被挡（inRange 且 !canBreak）；② 够不到且 Baritone 没在寻路（route 失败冻结）。
        //   正在逼近（isBaritoneBusy）或正在破（下一 tick 即消失）都不累计，避免误杀合法远蜡烛。
        // ★ 2.0.313（用户要求2）：「挖掘站位」= 蜡烛正上方 target.up()。够得到但被挡（典型：不详宝库夹在
        //   玩家与蜡烛之间）时，必须**寻路到蜡烛旁边/上方再挖**；旧代码只把 canBreak 判 false 然后干等 5 秒、
        //   把蜡烛塞进 skippedCandles 永不处理 —— 这正是用户看到的「隔着宝库就不挖了、也没走过去」。
        final double reachSq = 4.5 * 4.5;
        double tdx = p.getX() - (target.getX() + 0.5);
        double tdy = p.getY() - (target.getY() + 0.5);
        double tdz = p.getZ() - (target.getZ() + 0.5);
        double distSq = tdx * tdx + tdy * tdy + tdz * tdz;
        boolean inRange = distSq <= reachSq;
        // ★ 2.0.316（用户报「手也够的到、也没有遮挡，就是不挖」）：能否挖的**权威判据是「眼睛/准星射线」**
        //   ——服务端校验的就是玩家视线是否命中该方块。旧的 isObstructedBetween 用的是「脚+头两条射线」，
        //   只要脚那条被地板/台阶边缘蹭到就判「有遮挡」→ canBreak=false → 既不挖也不走 → 5 秒后把这根
        //   蜡烛塞进 skippedCandles 跳过。这正是用户看到的现象。
        //   现在：准星（眼射线）通畅 或 头顶射线通畅 → 就允许挖；只有两条都挡才去走位/放弃。
        Direction tf = inRange ? pickBreakFace(client, p, target) : null;
        boolean eyeClear = inRange && lineClearToCandle(client, p.getBlockPos(), target);
        boolean bodyBlocked = inRange && isObstructedBetween(client, p, target);
        boolean canBreak = tf != null && (eyeClear || !bodyBlocked);
        if (inRange && tf != null && eyeClear && bodyBlocked) {
            logDeclutter("蜡烛 " + target.toShortString() + " 脚部射线被地板/台阶蹭到，但准星通畅 → 照挖");
        }
        // 是否已站在「蜡烛正上方」这个锚定挖掘位（站着仍破不了 => 才真的该放弃）
        boolean atCandleTop = p.isOnGround()
                && p.getBlockX() == target.getX() && p.getBlockZ() == target.getZ();
        boolean needWalk = !canBreak && !atCandleTop; // 够不到 或 被挡：都需要换站位
        boolean approaching = needWalk && isBaritoneBusy(); // ★ 2.0.311：算路中也是「正在接近」
        boolean stuck = !canBreak && !approaching;
        if (target.equals(lastCandleTarget)) {
            if (stuck) candleStuckTicks++; else candleStuckTicks = 0;
        } else {
            candleStuckTicks = 0;
            lastCandleTarget = target;
        }
        if (candleStuckTicks > 100) {
            skippedCandles.add(target);
            lockVault.target = null;
            lockVault.ticks = 0;
            candleStuckTicks = 0;
            lastCandleTarget = null;
            sendChat("§e[fuyi] 蜡烛 " + target + " 瞄准 5 秒仍未挖掉，放弃并回到宝库正上方继续。");
            ensurePathTo(client, center.up());
            return false;
        }
        // ★ 2.0.94：不论远近，只要视线被半砖挡就先挖半砖疏通（用户报：贴脸半砖挡视线→永久卡死）
        if (clearSlabToCandle(client, p, target)) {
            return false;
        }
        // 背包：每组蜡烛开始挖时打开一次（每组一次，而非整个密室一次）
        if (!lockVault.opened) {
            lockVault.opened = true;
            openBackpack(client);
            landBackpackTicks = 0;
        }
        if (distSq > reachSq) {
            // 未到位：先看玩家与蜡烛之间是否夹着半砖——是则直接挖半砖疏通
            BlockPos slab = firstObstructionBetween(client, p, target);
            if (slab != null && client.world.getBlockState(slab).getBlock() instanceof SlabBlock) {
                ensureHoldingPickaxe(client);
                lookAtBlockPacket(p, slab);
                if (!brokeThisTick) {
                    client.interactionManager.updateBlockBreakingProgress(slab, InteractionUtil.faceTowardPlayer(p, slab));
                    brokeThisTick = true;
                }
                lookAtBlockPacket(p, target);
                return false;
            }
            // 被 vault 等不可破障碍挡视线 → 回 vault 正上方，从上方看蜡烛
            if (slab != null && !isBreakableObstacle(client.world, slab, client.world.getBlockState(slab))) {
                ensurePathTo(client, center.up());
                lookAtBlockPacket(p, target);
                return false;
            }
            // ★ 改动1：蜡烛与 vault 水平毗邻（|Δx|+|Δz|<=1）→ 锚定 vault 正上方破，绝不走去蜡烛（vault 毗邻）。
            //   玩家站 vault.up() 时 vault 在脚下、不挡自上而下射线，毗邻蜡烛从上方即可破；仅远蜡烛才逼近它。
            int vdx = target.getX() - center.getX();
            int vdz = target.getZ() - center.getZ();
            if (Math.abs(vdx) + Math.abs(vdz) <= 1) {
                ensurePathTo(client, center.up());
                lookAtBlockPacket(p, target);
                return false;
            }
            // 远蜡烛（非毗邻）→ 走到蜡烛旁边再挖。
            // ★ 2.0.314（用户要求）：**绝不以「蜡烛正上方一格」为目标**——那是踩在蜡烛上，
            //   Baritone canWalkOn(蜡烛)=NO ⇒ 永远走不到（旧写法 ensurePathTo(target.up()) 就是这么卡死的）。
            //   先挑一个真正能站、且能挖到它的相邻格；实在挑不到才退回原目标（pathTo 内部已降级为 GoalNear）。
            BlockPos approachFar = findCandleApproach(client, p, target);
            ensurePathTo(client, approachFar != null ? approachFar : target.up());
            lookAtBlockPacket(p, target);
            return false;
        }
        // ★ 2.0.313（用户要求2）：够得到（distSq ≤ 4.5）但**被挡**——典型就是「不详宝库夹在玩家与蜡烛之间」，
        //   也可能是墙/柱子。旧代码在这里什么都不做：只 lookAt 干等，candleStuckTicks 攒满 100 tick(5s)
        //   就把这根蜡烛塞进 skippedCandles 永不处理 ⇒ 用户看到的「隔着宝库就不挖了，也没走过去」。
        //   现在：先按「蜡烛正上方 → 四周可站立且视线不被夹的格」挑一个站位，寻路过去再从那里挖；
        //   已站在蜡烛正上方仍破不了（真被包死）才交给上面的 5 秒计时放弃，绝不原地打转死循环。
        if (inRange && !canBreak && !atCandleTop) {
            BlockPos approach = findCandleApproach(client, p, target);
            if (approach != null
                    && !(p.getBlockX() == approach.getX() && p.getBlockZ() == approach.getZ() && p.isOnGround())) {
                ensurePathTo(client, approach);
                lookAtBlockPacket(p, target);
                return false;
            }
        }
        cancelPathing();
        lockVault.target = target;
        lockVault.ticks = 0;
        ensureHoldingPickaxe(client);
        lookAtBlockPacket(p, target);
        if (!brokeThisTick) {
            // ★ 2.0.316：与上面同一判据——准星（眼射线）通畅即可挖，不再被脚部射线误判拦住。
            Direction face = pickBreakFace(client, p, target);
            boolean ok = face != null
                    && (lineClearToCandle(client, p.getBlockPos(), target) || !isObstructedBetween(client, p, target))
                    && distSq <= reachSq;
            if (ok) {
                client.interactionManager.updateBlockBreakingProgress(target, face);
                brokeThisTick = true;
            }
        }
        return false;
    }

    /**
     * 需求6：途经即挖。VAULT_RUN 行进途中扫描玩家附近（水平半径 STRAY_CANDLE_R、竖直 -1~+2）所有红蜡烛(RED_CANDLE)，
     * 取离玩家最近的一根破掉（每 tick 限一根，天然限速，规避 Grim fast_break / position_break_a / timer.tick）。
     * 排除当前正在处理的目标蜡烛（strayExclude），避免干扰「到达→开宝库」流程；其他蜡烛（包括其它标记的蜡烛）
     * 无论是否待处理都顺手清掉，保持通路清爽——不再仅限于开完宝库后才清周边。
     * 破块前先 lookAtBlockPacket 发旋转包（规避 Grim RotationBreak）。返回是否挖到了至少一根。
     */
    private boolean clearStrayCandleOnWay(MinecraftClient client, ClientPlayerEntity p, BlockPos strayExclude) {
        if (client.world == null || p == null) {
            return false;
        }
        BlockPos pp = p.getBlockPos();
        int r = STRAY_CANDLE_R;
        BlockPos nearest = null;
        double best = Double.MAX_VALUE;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos c = pp.add(dx, dy, dz);
                    if (c.equals(strayExclude)) {
                        continue;
                    }
                    if (client.world.getBlockState(c).isOf(Blocks.RED_CANDLE)) {
                        double d = c.getSquaredDistance(pp);
                        if (d < best) {
                            best = d;
                            nearest = c;
                        }
                    }
                }
            }
        }
        if (nearest == null) {
            return false;
        }
        // 若锁定蜡烛已不在玩家附近（玩家移动到新位置），重置改锁本次最近蜡烛，避免遗留远处蜡烛。
        if (lockStray.target != null) {
            if (Math.abs(lockStray.target.getX() - pp.getX()) > r
                    || lockStray.target.getY() - pp.getY() < -1 || lockStray.target.getY() - pp.getY() > 2
                    || Math.abs(lockStray.target.getZ() - pp.getZ()) > r) {
                lockStray.target = null;
                lockStray.ticks = 0;
            }
        }
        // 持久化(2.0.28)：一旦锁定某根蜡烛连续破到消失才换；各入口独立锁定，杜绝多入口共享目标互相覆盖空挥。
        return minePersistCandle(client, p, nearest, lockStray, true);
    }

    private boolean clearHeadObstacle(MinecraftClient client, ClientPlayerEntity p, BlockPos goal) {
        if (client.world == null || p == null) {
            return false;
        }
        World w = client.world;
        BlockPos bp = p.getBlockPos();
        int dx = Integer.signum(goal.getX() - bp.getX());
        int dz = Integer.signum(goal.getZ() - bp.getZ());
        // 仅检查「当前列」与「朝目标方向的那一列」的头部格（不无脑挖身后/两侧，避免破坏结构）。
        int[] oxs = (dx == 0) ? new int[]{0} : new int[]{0, dx};
        int[] ozs = (dz == 0) ? new int[]{0} : new int[]{0, dz};
        for (int ox : oxs) {
            for (int oz : ozs) {
                BlockPos head = bp.up(1).add(ox, 0, oz);
                BlockState st = w.getBlockState(head);
                if (isBreakableObstacle(w, head, st)) {
                    // 头部格在玩家上方，正确破块面应朝向玩家（DOWN），而非固定 UP（顶面）。
                    // 固定 UP 会让服务器判定「不可能从该视线位置破坏该面」→ Grim PositionBreakA。
                    // 每 tick 只破第一格(2.0.27)：避免同 call 内连破多格 → ABORT+START 空挥；
                    // 迭代顺序固定，第一格恒优先破到消失才轮下一格，不会跨 tick 跳变。
                    client.interactionManager.updateBlockBreakingProgress(head, InteractionUtil.faceTowardPlayer(p, head));
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 点1：寻路卡死兜底。当玩家处于「应当移动」的阶段（向下挖掘 / 滑翔飞行 / 密室清理的蜡烛寻路中），
     * 且已设定明确目标(currentGoal) 却长时间（>1.2s）无位移时，判定为「寻路卡住」，
     * 于是：① 挖掘「头顶一格」方块(bp.up(2)，字面意义，覆盖向上挖掘卡住)；
     *      ② 同时挖掘「朝目标方向的头部格」(bp.up(1) 偏移，覆盖水平通行被头格挡住)；
     *      ③ 取消假寻路并重新发布 Baritone 目标，让玩家重新动起来。
     * 补给/交互/战斗/选择等静止场景一律不触发（traveling 判定已排除），绝不会误挖。
     */
    private void checkStuckMineHead(MinecraftClient client, ClientPlayerEntity p) {
        boolean traveling = phase == Phase.FLY
                || (phase == Phase.VAULT_RUN && active != null
                    && active.getState() == TreasureTarget.State.PATHING);
        if (!traveling || currentGoal == null || client.world == null) {
            stuckHeadTicks = 0;
            stuckHeadRounds = 0;
            stuckHeadLast = null;
            return;
        }
        // ★ 2.0.311：Baritone 正在算路时玩家本来就不动 —— 绝不计入「卡死」，更不可 cancel+重发目标
        //   （否则算路被反复打断，永远算不完：用户实测「走两步就重新规划」的主要来源之一）。
        if (isBaritoneCalculating()) {
            stuckHeadTicks = 0;
            stuckHeadLast = p.getLerpedPos(1.0F);
            return;
        }
        // —— 梯子冲突修复(2.0.29) ——
        // 玩家在梯子上时，Baritone 把梯子当可通行块纳入路径，但梯子物理（减速下落/可攀爬）使水平位移落空，
        // 玩家原地上下小幅振荡、永远到不了目标（日志实证：x/z 恒定、y 在 ~3 格内振荡）。
        // 一旦「正在寻路 + 站在梯子上」，立即剪断梯子脱困（带安全检查），从根上消除寻路↔梯子冲突。
        if (isOnLadder(client, p)) {
            if (dismountLadder(client, p)) {
                if (!stuckChatShown) {
                    stuckChatShown = true;
                    sendChat("§e[fuyi] 寻路经梯子受阻：剪断梯子脱困，重新规划路径。");
                }
                cancelPathing();
                pathTo(client, currentGoal);
            }
            // 不安全（深井）未剪梯：交给下方原有卡死兜底（挖头/重发），不强行脱离避免坠落致死
            return; // 本 tick 不再挖头/重发：已脱困或交上层处理
        }
        if (stuckHeadLast != null && p.getLerpedPos(1.0F).distanceTo(stuckHeadLast) > 0.2) {
            stuckHeadTicks = 0;
            stuckHeadRounds = 0;
            stuckChatShown = false;
            stuckHeadLast = p.getLerpedPos(1.0F);
            return;
        }
        stuckHeadLast = p.getLerpedPos(1.0F);
        stuckHeadTicks++;
        if (stuckHeadTicks > 24) { // 连续约 1.2s 无位移 → 判定卡住
            stuckHeadTicks = 0; // 重置，避免每 tick 狂挖（下一轮再判定一次）
            BlockPos bp = p.getBlockPos();
            boolean dug = false;
            // ① 头顶一格（bp.up(2)）
            BlockState hs = client.world.getBlockState(bp.up(2));
            if (!hs.isAir() && hs.getBlock() != Blocks.BEDROCK) {
                ensurePickaxeForMine(client, p);
                lookAtBlockPacket(p, bp.up(2)); // 发包欺骗：破块前让服务器看到指向该块的旋转（规避 Grim RotationBreak）
                // 头顶格在玩家上方，正确破块面朝向玩家（DOWN），而非固定 UP（顶面）→ 避免 Grim PositionBreakA。
                // 纳入每 tick 破块互斥锁：本兜底先于 doVaultRun 执行，破头格后置锁，避免同 tick 又被蜡烛破块 ABORT+START。
                if (!brokeThisTick) {
                    client.interactionManager.updateBlockBreakingProgress(bp.up(2), InteractionUtil.faceTowardPlayer(p, bp.up(2)));
                    brokeThisTick = true;
                    dug = true;
                }
                if (!stuckChatShown) { stuckChatShown = true; sendChat("§e[fuyi] 寻路卡住：挖掘头顶一格方块以疏通。"); }
            }
            // ② 朝目标方向的头部格（bp.up(1) 偏移），覆盖水平通行被头格挡住
            int dx = Integer.signum(currentGoal.getX() - bp.getX());
            int dz = Integer.signum(currentGoal.getZ() - bp.getZ());
            BlockPos head = bp.up(1).add(dx, 0, dz);
            BlockState hhs = client.world.getBlockState(head);
            if (!hhs.isAir() && hhs.getBlock() != Blocks.BEDROCK) {
                ensurePickaxeForMine(client, p);
                lookAtBlockPacket(p, head); // 发包欺骗：破块前让服务器看到指向头部格的旋转（规避 Grim RotationBreak）
                // 头部格在玩家上方，正确破块面朝向玩家（DOWN），而非固定 UP（顶面）→ 避免 Grim PositionBreakA。
                // 纳入每 tick 破块互斥锁（同上）。
                if (!brokeThisTick) {
                    client.interactionManager.updateBlockBreakingProgress(head, InteractionUtil.faceTowardPlayer(p, head));
                    brokeThisTick = true;
                    dug = true;
                }
            }
            // ③ ★ 2.0.311：不再每轮都「cancelPathing + 重新 pathTo」——那会把 Baritone 正在执行的路径与
            //   正在挖的方块全部重置、A* 从头重算；实测 24 tick(1.2s) 就来一次，正是用户看到的
            //   「走两步就重新规划路线」。现在先只清障，让 Baritone 沿原路继续；
            //   只有连续多轮都没能让人动起来（真·假寻路）才重发一次目标：
            //   清掉了障碍 → 给 4 轮机会；什么都没清到 → 2 轮。
            if (++stuckHeadRounds >= (dug ? 4 : 2)) {
                stuckHeadRounds = 0;
                cancelPathing();
                pathTo(client, currentGoal);
            }
        }
    }

    /** 挖掘兜底前确保手持镐子（无镐则切到常备的 1 号镐）；进食中不切。 */
    private void ensurePickaxeForMine(MinecraftClient client, ClientPlayerEntity p) {
        if (SlotUtil.isEating(p)) {
            return;
        }
        if (!p.getMainHandStack().isIn(ItemTags.PICKAXES)) {
            SlotUtil.ensurePickaxeSlot1(client, p);
        }
    }

    /**
     * 梯子冲突修复(2.0.29)：判断玩家是否站在梯子上。
     * 玩家脚部所在格 / 头上一格 / 脚下一格任一处为梯子即视为在梯子上（梯子是沿墙的薄方块，
     * 玩家站立其内时脚部常落在该格）。此处不依赖 PlayerEntity.isOnLadder() 的碰撞盒重叠判定，
     * 直接用方块状态查询，映射无关、稳定可靠。
     */
    private boolean isOnLadder(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null || p == null) {
            return false;
        }
        BlockPos feet = p.getBlockPos();
        return client.world.getBlockState(feet).isOf(Blocks.LADDER)
                || client.world.getBlockState(feet.up()).isOf(Blocks.LADDER)
                || client.world.getBlockState(feet.down()).isOf(Blocks.LADDER);
    }

    /**
     * 梯子冲突修复(2.0.29)：玩家在梯子上、寻路水平位移落空时，剪断所在梯段强制脱离。
     * 安全检查：脚下 6 格内须有实心（非空气/非水/非梯子）落点，否则深井剪梯会坠落致死 → 返回 false 交原卡死兜底处理。
     * 梯子为瞬破方块，单 tick 即可断开；纳入每 tick 破块互斥锁，避免与蜡烛破块 ABORT+START 空挥。
     * 返回 true=已剪梯脱困（调用方应取消并重新发布寻路）；false=未处理（不安全或不在梯子上）。
     */
    private boolean dismountLadder(MinecraftClient client, ClientPlayerEntity p) {
        if (!isOnLadder(client, p) || client.world == null) {
            return false;
        }
        BlockPos feet = p.getBlockPos();
        // 安全检查：脚下 6 格内是否有实心落点
        boolean safe = false;
        for (int d = 1; d <= 6; d++) {
            BlockPos below = feet.down(d);
            BlockState bs = client.world.getBlockState(below);
            if (!bs.isAir() && client.world.getFluidState(below).isEmpty()
                    && !bs.isOf(Blocks.LADDER) && bs.getHardness(client.world, below) >= 0) {
                safe = true;
                break;
            }
        }
        if (!safe) {
            return false; // 深井：不冒险剪梯，交由上层原有卡死兜底
        }
        // 剪断玩家所在梯段（脚部格与头上一格，任一为梯子即破），强制脱离梯子落到实地
        for (BlockPos lp : new BlockPos[]{feet, feet.up()}) {
            if (client.world.getBlockState(lp).isOf(Blocks.LADDER)) {
                ensurePickaxeForMine(client, p);
                lookAtBlockPacket(p, lp); // 发包欺骗：破块前让服务器看到指向该块的旋转（规避 Grim RotationBreak）
                if (!brokeThisTick) {
                    client.interactionManager.updateBlockBreakingProgress(lp, InteractionUtil.faceTowardPlayer(p, lp));
                    brokeThisTick = true;
                }
                return true;
            }
        }
        return false;
    }

    /**
     * 破块前发包欺骗：让服务器看到玩家正看向该方块（看向其面中心），规避 Grim RotationBreak。
     * 同时改本地视角（摄像机），但关键是 McApi.sendLook 把携带正确 yaw/pitch 的 PlayerMoveC2SPacket
     * 真正发出去——Grim 校验的是它收到的包，本地 setYaw 服务器看不见。
     * yaw 取 [-180,180]（wrapDegrees，避免 ±360 跳变触发 AimModulo360），pitch 钳到 [-90,90]（BadPacketsD）。
     */
    /** 蜡烛瞄准高度系数：蜡烛只占方块底部，瞄方块正中心(0.5)会越过蜡烛本体打到上方空气，
     *  破块射线命中不到蜡烛被服务端拒绝（#219）。瞄到蜡烛本体下半部(0.3)确保射线命中。 */
    private static final double CANDLE_AIM_Y = 0.3;

    private void lookAtBlockPacket(ClientPlayerEntity p, BlockPos pos) {
        lookAtBlockPacket(p, pos, 0.5);
    }
    private void lookAtBlockPacket(ClientPlayerEntity p, BlockPos pos, double yFrac) {
        Vec3d target = new Vec3d(pos.getX() + 0.5, pos.getY() + yFrac, pos.getZ() + 0.5);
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

    /** 可破坏的阻挡方块：实心、非流体、且非基岩/屏障/黑曜石（这些视为结构不可破，不动）。 */
    private boolean isBreakableObstacle(World w, BlockPos pos, BlockState st) {
        if (st.isAir()) {
            return false;
        }
        if (!w.getFluidState(pos).isEmpty()) {
            return false; // 流体（水/熔岩）不破
        }
        if (st.isOf(Blocks.BEDROCK) || st.isOf(Blocks.BARRIER) || st.isOf(Blocks.OBSIDIAN)
                || st.isOf(Blocks.VAULT)
                || Registries.BLOCK.getId(st.getBlock()).getPath().equals("ominous_vault")) {
            return false; // ★ 2.0.94：宝库/不详宝库是目标，任何「疏通」逻辑都不得挖掘
        }
        return true;
    }

    private void rescan(MinecraftClient client) {
        for (TreasureTarget t : scanner.scan(vaultScanRadius())) {
            considerCandle(client, t);
        }
        if (client.world != null) {
            for (TreasureTarget t : targets.values()) {
                if (t.getState() == TreasureTarget.State.PENDING
                        && !client.world.getBlockState(t.getRedCandlePos()).isOf(Blocks.RED_GLAZED_TERRACOTTA)) {
                    t.setState(TreasureTarget.State.DONE);
                }
            }
        }
    }

    private TreasureTarget pickNext(ClientPlayerEntity player) {
        BlockPos pp = player.getBlockPos();
        TreasureTarget best = null;
        double bestDist = Double.MAX_VALUE;
        for (TreasureTarget t : targets.values()) {
            if (t.getState() != TreasureTarget.State.PENDING) {
                continue;
            }
            // 已在「已开记录」中的宝库：绝不重新选为目标（防御性，堵死任何遗漏路径导致的重开）。
            if (t.getVaultPos() != null && openedVaults.contains(t.getVaultPos())) {
                t.setState(TreasureTarget.State.DONE);
                continue;
            }
            double d = t.getRedCandlePos().getSquaredDistance(pp);
            if (d < bestDist) {
                bestDist = d;
                best = t;
            }
        }
        return best;
    }

    /** 当前密室内蜡烛的「前往/排除/已完成」计数（用于进入密室时的一行总览）。 */
    private String chamberBreakdown() {
        int go = 0, skip = 0, done = 0;
        for (TreasureTarget t : targets.values()) {
            switch (t.getState()) {
                case SKIPPED -> skip++;
                case DONE -> done++;
                default -> go++;
            }
        }
        return "前往 " + go + " / 排除 " + skip + " / 已完成 " + done;
    }

    private int countPending() {
        int n = 0;
        for (TreasureTarget t : targets.values()) {
            if (t.getState() == TreasureTarget.State.PENDING
                    || t.getState() == TreasureTarget.State.PATHING
                    || t.getState() == TreasureTarget.State.INTERACTING) {
                n++;
            }
        }
        return n;
    }

    private boolean arrived(MinecraftClient client, BlockPos candle) {
        if (client.world != null && !client.world.getBlockState(candle).isOf(Blocks.RED_GLAZED_TERRACOTTA)) {
            return true;
        }
        ClientPlayerEntity player = client.player;
        if (player == null) {
            return false;
        }
        double d = player.getLerpedPos(1.0F).squaredDistanceTo(candle.getX() + 0.5, candle.getY() + 0.5, candle.getZ() + 0.5);
        return d <= ARRIVE_DIST * ARRIVE_DIST;
    }

    /** 玩家是否在指定方块半径 r（方块）内（用于「走到宝库周边吸取掉落物」的距离判定）。 */
    private boolean nearEnough(ClientPlayerEntity player, BlockPos pos, double r) {
        if (player == null || pos == null) {
            return false;
        }
        double d = player.getLerpedPos(1.0F).squaredDistanceTo(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        return d <= r * r;
    }

    /**
     * ★ 2.0.312（用户要求「开完宝库一直停在宝库正上方」）：玩家是否<b>真的站在指定站立格上</b>。
     *
     * <p>与 {@link #nearEnough} 的区别：nearEnough 用「拾取半径(默认 4 格)」这种粗半径，
     * 人还在 4 格外就判「到位」；本方法要求同格（或水平偏差 ≤0.8 格、且踩在地面上），
     * 用来保证「停留点在宝库正上方」这件事真的成立，而不是停在 4 格外的宝库前面。</p>
     */
    private boolean atLootStand(ClientPlayerEntity p, BlockPos goal) {
        if (p == null || goal == null) {
            return false;
        }
        if (!p.isOnGround()) {
            return false;
        }
        if (p.getBlockX() == goal.getX() && p.getBlockZ() == goal.getZ()) {
            return true;
        }
        return Math.hypot(p.getX() - (goal.getX() + 0.5), p.getZ() - (goal.getZ() + 0.5)) <= 0.8;
    }

    /**
     * 为「吸取宝库开启后的掉落物」挑选一个站立点。
     *
     * <p>★ 2.0.312（用户要求「开完宝库一直停在宝库正上方」）——**候选顺序被彻底改过**：
     * 旧顺序是「水平四邻(东/西/南/北) → 对角 → 正上方 1~2 格」，第一个候选就是宝库<b>侧面</b>那一格，
     * 而那一格在试炼密室里正好是宝库<b>前面</b>的走廊地面格 ⇒ 开完宝库人就被带到「宝库前面」站着。
     * 这就是用户「改了很多遍都还是移动到宝库前面」的根因（改的方向全在 vaultApproachGoal，而真正生效的是这里）。
     * 现在改为<b>正上方优先</b>：先用 vault.up()（宝库顶，开宝库时人本来就站在那），
     * 1 格被占才退到正上方 2 格，再退才考虑侧面/对角（仅为「顶上方真不可站」的兜底）。
     *
     * <p>返回 null 时调用方会让机器人跳过「吸取掉落物」、直接挖蜡烛（绝不返回宝库方块本身——
     * 那是实心方块，Baritone 无法寻路进入会原地反复跳跃，且会卡住不挖蜡烛）。
     */
    private BlockPos lootStandPos(MinecraftClient client, BlockPos vault) {
        if (client.world == null) {
            return null;
        }
        // 候选偏移（dx, dy, dz）：正上方(宝库顶) → 正上方 2 格 → 水平四邻 → 对角四邻
        int[][][] rings = {
                {{0, 1, 0}},                                        // ★ 2.0.312：宝库正上方（用户要求停留点）
                {{0, 2, 0}},                                        // 正上方 2 格（仅当 1 格被占）
                {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}},     // 退而求其次：水平四邻（会站到"宝库前面"）
                {{1, 0, 1}, {1, 0, -1}, {-1, 0, 1}, {-1, 0, -1}}
        };
        for (int[][] ring : rings) {
            for (int[] o : ring) {
                BlockPos cand = new BlockPos(vault.getX() + o[0], vault.getY() + o[1], vault.getZ() + o[2]);
                if (client.world.getBlockState(cand).isAir()
                        && client.world.getBlockState(cand.down()).isSolid()) {
                    return cand;
                }
            }
        }
        return null;
    }

    /**
     * ★ 2.0.116（需求1）：玩家尚未「贴着」宝库时，只给 Baritone 一个逼近目标——宝库正上方一格(vault.up())。
     *  严格只正上方（不寻路到一阶毗邻的侧面/下面格）：用户实测证实到站侧格会导致「冲下方块」，
     *  故取消旧「上下前后左右6邻格择优」逻辑，改为仅正上方可站才返回、否则返回 null 不寻路。
     *  开宝库只需贴 vault 任意面，站正上方即满足一阶毗邻(dy==1)，由 stepInteract 拿钥匙开。
     *  清蜡烛(clearVaultCandles)已确保正上方恒为空气，极罕见被占则交回上层（不兜底侧面、不冲下方块）。
     */
    private BlockPos vaultApproachGoal(MinecraftClient client, BlockPos vault, ClientPlayerEntity player) {
        if (client.world == null || vault == null) {
            return null;
        }
        BlockPos up = vault.up();
        // 正上方必须是空气（可站）、且正下方就是 vault 本体（实心可落脚）→ 可站立，返回正上方；
        // 否则严格不兜底到侧面，返回 null 由上层处理（通常已清蜡烛、正上方恒空）。
        if (client.world.getBlockState(up).isAir()
                && client.world.getBlockState(up.down()).isSolid()) {
            return up;
        }
        return null;
    }

    /** ★ 2.0.116（需求1）：玩家是否严格站到宝库正上方一格（dx==dz==0 且 dy==1）。
     *  取消旧「曼哈顿距离==1 六邻接」判定——用户实测侧面毗邻会导致「冲下方块」，故只认正上方。 */
    private boolean isAdjacentToVault(BlockPos playerPos, BlockPos vaultPos) {
        if (playerPos == null || vaultPos == null) {
            return false;
        }
        int dx = playerPos.getX() - vaultPos.getX();
        int dy = playerPos.getY() - vaultPos.getY();
        int dz = playerPos.getZ() - vaultPos.getZ();
        return dx == 0 && dz == 0 && dy == 1;
    }

    // ------------------------------------------------------------------ helpers
    // Baritone 寻路去重：每个目标只发一次 setGoalAndPath。2.0.130 修复「远就位冻结/零位移」——
    // CustomGoalProcess 收到 setGoalAndPath 进入 PATH_REQUESTED，其 onTick 返回 FORCE_REVALIDATE_GOAL_AND_PATH
    // 会取消并重启路径计算；若每 tick 重发，状态机被反复重置→路径永远算不完→isPathing 永远 false→玩家不动。
    // 故只在「目标变化」或「超过 PATH_REPATH_TICKS 仍未执行路径(计算失败/卡死)」时重发，给 Baritone 完整计算时间。
    private BlockPos lastPathGoal;
    private int pathRetryTicks;
    private static final int PATH_REPATH_TICKS = 40;

    private void ensurePathTo(MinecraftClient client, BlockPos goal) {
        // ★ 2.0.322（用户报「都起飞了还是在计算可达超时，还在计算路径」）：**飞行中不下发地面寻路**。
        //
        // ★★★ 2026-09-23（用户报「挖一下就计算」）：这条护栏原来只看「离地 + 比目标高 3 格」，
        //   于是密室里**每往下挖一格、人跟着掉一格**时，掉落那几 tick 都会 cancelPathing() 并把
        //   lastPathGoal 抹成 null；落地那一 tick lastPathGoal==null ⇒ 必然重发一次 pathTo
        //   （213503 日志：Y=16 发一次 → 掉到 15 落地又发一次 …每格一次）。
        //   现在只有**真的在飞**（滑翔）或高得离谱（超过 AIRBORNE_PATH_HARD_MARGIN）才走这条护栏；
        //   在密室里往下挖/下落这种"离地几格"不再清目标，也就不会再每格重算。
        ClientPlayerEntity cp = client.player;
        if (cp != null && goal != null && !cp.isOnGround()
                && (DV.of(McApi.class).isGliding(cp) || cp.getY() > goal.getY() + AIRBORNE_PATH_HARD_MARGIN)) {
            cancelPathing();
            lastPathGoal = null;   // 落地后允许对同一目标重新下发
            pathRetryTicks = 0;
            return;
        }
        if (lastPathGoal == null || !lastPathGoal.equals(goal)) {
            cancelPathing();
            releaseMoveKeys(client);
            pathTo(client, goal);
            lastPathGoal = goal;
            pathRetryTicks = 0;
        } else if (!isBaritoneBusy()) {
            // ★ 2.0.311：只在「Baritone 确实没在为目标工作」时才重发；算路中（isPathing() 为 false）绝不能重发，
            //   否则 CustomGoalProcess 状态被重置、算路从头开始 → 永远算不完（走两步就重新规划的根因）。
            pathRetryTicks++;
            if (pathRetryTicks >= PATH_REPATH_TICKS) {
                cancelPathing();
                releaseMoveKeys(client);
                pathTo(client, goal);
                pathRetryTicks = 0;
            }
        } else {
            pathRetryTicks = 0;
        }
    }

    /** ★ 2.0.322：离地且比寻路目标高出这么多格时，判定为「空中、地面寻路无意义」→ 不下发路径。 */
    public static double AIRBORNE_PATH_Y_MARGIN = 3.0;

    /**
     * ★ 2026-09-23：真正判定为「在飞/在天上」的高度差——只有滑翔中，或高出寻路目标这么多格时才安静。
     * 密室里挖一格掉一格的"离地 1~3 格"不算，见 {@link #ensurePathTo} 的注释。
     */
    public static double AIRBORNE_PATH_HARD_MARGIN = 32.0;

    /**
     * ★ 2026-09-23（用户报「久未接近目标（当前 4.3 格）→ 取消重发」）：走到「离目标 r 格内」即可。
     *
     * <p>用途：接近**站不上去的目标**（试炼刷怪笼：{@code GoalBlock(刷怪笼那一格)} 要求站进刷怪笼格，
     * 永远不可达 ⇒ 玩家卡在 4 格开外、看门狗反复取消重发）。这里用 Baritone 的 GoalNear(r)，
     * 只要走到它 r 格以内就算到位，剩下交给阶段判定（距离 ≤ SPAWNER_APPROACH_R 即推进下一步）。</p>
     */
    private void ensurePathNearTo(MinecraftClient client, BlockPos goal, int r) {
        ClientPlayerEntity cp = client.player;
        if (cp != null && goal != null && !cp.isOnGround()
                && (DV.of(McApi.class).isGliding(cp) || cp.getY() > goal.getY() + AIRBORNE_PATH_HARD_MARGIN)) {
            cancelPathing();
            lastPathGoal = null;
            pathRetryTicks = 0;
            return;
        }
        Object b = getBaritone();
        if (b == null) return;
        if (lastPathGoal == null || !lastPathGoal.equals(goal)) {
            cancelPathing();
            releaseMoveKeys(client);
            currentGoal = goal;
            BaritoneBridge.pathNear(b, goal, r);
            lastPathGoal = goal;
            pathRetryTicks = 0;
        } else if (!isBaritoneBusy()) {
            pathRetryTicks++;
            if (pathRetryTicks >= PATH_REPATH_TICKS) {
                cancelPathing();
                releaseMoveKeys(client);
                BaritoneBridge.pathNear(b, goal, r);
                pathRetryTicks = 0;
            }
        } else {
            pathRetryTicks = 0;
        }
    }

    /**
     * ★ 2.0.322（用户报「都起飞了还是在计算可达超时，还在计算路径」）：进入起飞/滑翔前清空**地面寻路残留**。
     *
     * <p>现象与根因：起飞时 {@code currentGoal} 还留着上挖/回程阶段的地面目标（如地表 y=73 那一格），
     * 玩家被烟花拉到 y=140/219/293 后，两条地面看门狗（长算路 5 秒闸门、久未接近目标）仍拿着这个目标
     * 反复 {@code cancel + pathTo}，Baritone 每次都要 A* 一个「人在天上、目标在地下 200 格」的不可达路径，
     * 5 秒超时再重发——日志里就是用户看到的「都起飞了还在计算可达超时」。{@code checkStuckMineHead}
     * 的 traveling 判定也靠 currentGoal，空中还会去挖头顶方块。
     * 故在每次切进 TAKEOFF/FLY 之前把目标与看门狗状态一起清干净；飞行期间由 ElytraFlight 独创控制。</p>
     */
    private void clearGroundPathing(String why) {
        if (currentGoal != null || lastPathGoal != null) {
            logDeclutter("清空地面寻路残留（" + why + "）：目标 "
                    + (currentGoal == null ? "-" : currentGoal.toShortString()));
        }
        cancelPathing();
        currentGoal = null;
        lastPathGoal = null;
        pathRetryTicks = 0;
        stallGoal = null;
        stallTicks = 0;
        stallRetries = 0;
        stallBestDist = Double.MAX_VALUE;
        stallGiveUpUntil = 0;
        currentGoalAnyY = false;
        longCalcGoal = null;
        longCalcTicks = 0;
        longCalcRetries = 0;
        longCalcLastPos = null;
        stuckHeadTicks = 0;
        stuckHeadRounds = 0;
        stuckHeadLast = null;
    }

    private void pathTo(MinecraftClient client, BlockPos goal) {
        this.currentGoal = goal;
        this.currentGoalAnyY = false;   // ★ 2.1.1：默认按三维目标；下面退化到 GoalXZ 时置 true
        Object baritone = getBaritone();
        if (baritone == null) {
            sendChat("§c[fuyi] 未找到 Baritone，无法寻路！");
            return;
        }
        // === 2.0.106 下挖诊断日志：记录每次男中音寻路目标，goalY<玩家脚底Y 时标 ⚠下挖 ===
        if (avTraceLog && AutoVaultLogFile.get() != null && client.player != null) {
            int pby = client.player.getBlockY();
            boolean down = goal.getY() < pby;
            AutoVaultLogFile.log(String.format(
                "[pathTo] phase=%s goal=(%d,%d,%d) 玩家脚底Y=%d%s",
                phase, goal.getX(), goal.getY(), goal.getZ(), pby,
                down ? "  ⚠男中音向下挖(goalY<脚底Y)" : ""));
        }
        // ★ 2.0.314（用户要求）：**禁止把「蜡烛所在格」和「蜡烛正上方一格」当作寻路目标**。
        //
        //   为什么必须禁（Baritone 源码实证）：
        //   · Baritone 的 canWalkOn → canWalkOnBlockState 只认 normalcube(碰撞箱=完整方块)/楼梯/半砖/玻璃/箱子等，
        //     蜡烛的碰撞箱只有一小块 ⇒ canWalkOn(蜡烛)=NO ⇒ 任何「脚踩蜡烛」的格（= 蜡烛正上方一格）
        //     **永远不可达**，Baritone 会一直算路/重规划、玩家零位移；
        //   · 蜡烛格本身被蜡烛占着；红带釉陶瓦标记/宝库又已被 BaritoneBridge 列入 blocksToAvoidBreaking
        //     （Baritone 不会挖它们）⇒ 目标格同样是死路。
        //   实测（autovault_20260920_124200.log）：十字准星已经对着蜡烛，pathTo goal=蜡烛上方一格 连发 7 次、
        //   玩家 26 秒纹丝不动 —— 就是这个原因。
        //   处理：命中则改用「真能站过去」的目标（见下 2.0.322 修正）。
        if (isForbiddenPathGoal(client, goal)) {
            BlockPos stand = standableApproachFor(client, client.player, goal);
            if (stand != null) {
                // 玩家已经站在这个「可站相邻格」上了：寻路到自身会让 Baritone 立刻判到达 →
                // noPathTicks 空转、被升级链误判「无路」。此时直接不给路径，交给挖掘/交互逻辑动手。
                ClientPlayerEntity cp = client.player;
                if (cp != null && cp.getBlockX() == stand.getX() && cp.getBlockZ() == stand.getZ()
                        && Math.abs(cp.getBlockY() - stand.getY()) <= 1) {
                    AutoVaultLogFile.log("[pathTo] 目标不可站立且玩家已站在可挖相邻格 → 不寻路，直接挖掘："
                            + goal.toShortString());
                    cancelPathing();
                    return;
                }                // ★ 2.0.322（用户报「明明蜡烛可以直接挖，就是卡着；目标 2.5 格永远到不了」）：
                //   旧写法 = GoalNear(该点, 2)，而 GoalNear 是**三维**半径：蜡烛在玩家站立层上方 2 格时，
                //   任何能站的格子到蜡烛中心的距离都 ≥2.24 ⇒ GoalNear(2) 永远不满足 ⇒ Baritone 走两步就停、
                //   卡死看门狗每 4 秒「久未接近目标（2.5 格）→ 取消重算」刷屏，玩家实际就站在蜡烛旁边不动。
                //   现在先解析出一个「落脚支撑是真方块、且从该格能瞄到目标」的相邻格，用 GoalBlock 精确走过去。
                AutoVaultLogFile.log("[pathTo] ⚠目标是蜡烛/陶瓦/宝库格或蜡烛正上方一格 → 改走可站立相邻格 "
                        + stand.toShortString() + "（原目标 " + goal.toShortString() + "）");
                BaritoneBridge.pathTo(baritone, stand);
                return;
            }
            // 连可站相邻格都挑不出来（目标被包死/悬空）：用 GoalXZ —— 只要求走到该列，**不限定 Y**，
            // 从根上消除「三维 GoalNear 不可达」；到达后由上层 reach/射线逻辑决定挖或换目标。
            // ★ 2.1.1：置 currentGoalAnyY —— 这类目标的「到位」只能用水平距离判（见看门狗），
            //   否则三维距离永远差一截 → 每 4 秒误判「久未接近」→ 取消重发死循环（120+ 次实测）。
            currentGoalAnyY = true;
            AutoVaultLogFile.log("[pathTo] ⚠目标是蜡烛/陶瓦/宝库格或蜡烛正上方一格 → 无可站相邻格，"
                    + "改用 GoalXZ(同列不限Y)：" + goal.toShortString());
            BaritoneBridge.pathXZ(baritone, goal);
            return;
        }
        BaritoneBridge.pathTo(baritone, goal);
    }

    /**
     * ★ 2.0.322：为「不可站立的目标格」（蜡烛/陶瓦/宝库，或蜡烛正上方一格）解析一个**真正能站过去**的相邻格。
     * 先把目标归一化到「真目标方块本身」（若给的是蜡烛正上方一格，就退回那根蜡烛），
     * 再复用 {@link #findCandleApproach}（候选格的落脚支撑必须是真方块、且从该格瞄得到目标）。
     * 找不到返回 null（调用方退回 GoalXZ）。玩家已经站在该格上时同样返回 null 之外的值无妨——
     * 上层到达判定用距离，不会因为「目标就是自己脚下」而卡住。
     */
    private BlockPos standableApproachFor(MinecraftClient client, ClientPlayerEntity p, BlockPos goal) {
        if (client.world == null || p == null || goal == null) return null;
        BlockPos realTarget = goal;
        BlockState below = client.world.getBlockState(goal.down());
        if (!below.isAir() && Registries.BLOCK.getId(below.getBlock()).getPath().endsWith("_candle")) {
            realTarget = goal.down(); // goal 是「蜡烛正上方一格」→ 退回蜡烛本身
        }
        return findCandleApproach(client, p, realTarget);
    }

    /** ★ 2.0.314（用户要求）：蜡烛 / 红带釉陶瓦标记 / 宝库 —— 本模块的「目标物」方块（含所有颜色蜡烛）。 */
    private boolean isTargetBlockForPathing(BlockState st) {
        if (st == null || st.isAir()) return false;
        String id = Registries.BLOCK.getId(st.getBlock()).getPath();
        return id.endsWith("_candle") || id.equals("red_glazed_terracotta")
                || id.equals("vault") || id.equals("ominous_vault");
    }

    /**
     * ★ 2.0.314（用户要求）：该格是否是「绝不能用作寻路目标」的格：
     *   ① 目标物所在格本身（蜡烛/陶瓦/宝库：格子被占，且 Baritone 不挖陶瓦/宝库 ⇒ 走不进去）；
     *   ② 蜡烛正上方一格（脚下支撑是蜡烛 ⇒ Baritone canWalkOn=NO ⇒ 永远走不到）。
     * 注意：只对**蜡烛**禁「其上方一格」；陶瓦/宝库是完整方块，站上去没问题（vault.up() 是开宝库的合法站位，绝不能禁）。
     */
    private boolean isForbiddenPathGoal(MinecraftClient client, BlockPos goal) {
        if (client.world == null || goal == null) return false;
        if (isTargetBlockForPathing(client.world.getBlockState(goal))) return true;   // ① 目标格被目标物占着
        BlockState below = client.world.getBlockState(goal.down());
        String belowId = below.isAir() ? "" : Registries.BLOCK.getId(below.getBlock()).getPath();
        return belowId.endsWith("_candle");                                           // ② 蜡烛正上方一格
    }

    /** ★ 2.0.314：该格能否当「落脚支撑」（Baritone 的 canWalkOn 风格）——必须是完整碰撞箱的方块，
     *  且不是蜡烛这类特殊目标物。用于挑蜡烛旁的挖掘站位。 */
    private boolean walkableSupport(MinecraftClient client, BlockPos support) {
        if (client.world == null) return false;
        BlockState st = client.world.getBlockState(support);
        if (st.isAir() || !st.getFluidState().isEmpty()) return false;
        if (isTargetBlockForPathing(st)) return false;             // 蜡烛/陶瓦/宝库：Baritone 不认或不挖
        return st.isSolidBlock(client.world, support);
    }

    /**
     * 处理「无法到达陶瓦标记」：分三阶段持续尝试，绝不轻易放弃单个宝库。
     * 用户明确确认：没有哪个宝库是不可到达的——所谓「不可到达」多是 Baritone 段间停顿、
     * 临时无路或障碍挡路。故：
     *   1) 前 REPLAN_TRIES 次：cancel 后重新规划同一目标路径（给 Baritone 一次重新寻路的机会）；
     *   2) 之后到 UNREACH_RETRIES 次：进入手动挖通（破开障碍逼近目标）；
     *   3) 超过 UNREACH_RETRIES：才标记 SKIP（极高兜底，理论上不应触发）。
     * unreachTries 在挑选新目标时归零（见 stepVaultPhase 的 active==null 分支），本方法只负责累加。
     */
    private void handleUnreachable(MinecraftClient client, BlockPos pos) {
        unreachTries++;
        if (unreachTries <= REPLAN_TRIES) {
                        noPathTicks = 0;
            cancelPathing();
            releaseMoveKeys(client);
            pathTo(client, this.currentGoal);
        } else if (unreachTries <= UNREACH_RETRIES) {
                        manualDigging = true;
            manualTicks = 0;
            noPathTicks = 0;
            cancelPathing();
            releaseMoveKeys(client);
        } else {
            sendChat("§c[fuyi] 多次尝试仍无法到达陶瓦标记 " + pos + "，跳过（不放弃整个密室）。");
            active.setState(TreasureTarget.State.SKIPPED);
            active = null;
            noPathTicks = 0;
            manualDigging = false;
            releaseMoveKeys(client);
        }
    }

    private int vaultScanRadius() {
        return Math.max(scanRadius, VAULT_SCAN_MIN);
    }

    private int surfaceYAt(MinecraftClient client, int x, int z) {
        if (client.world == null) {
            return 64;
        }
        return client.world.getTopY(Heightmap.Type.WORLD_SURFACE, x, z);
    }

    /**
     * 需求3：取玩家周围一圈（半径 RING）列的最高地形顶面，而非玩家自身所在列。
     * 原因：玩家向上挖的竖井是 1 格宽的洞，自身所在列的 WORLD_SURFACE 高度图会被挖低（洞底），
     * 若直接用玩家列判断「是否到达地表」「向上寻路目标高度」，会在竖井里（露天但仍在井中、低于地表约两格）
     * 误判已到地表 → 反复尝试补给失败。取周围一圈的 MAX 即真实地表高度（竖井仅 1 格宽，RING 内必有完整地形）。
     */
    private int surfaceYMaxAround(MinecraftClient client, int x, int z) {
        if (client.world == null) {
            return 64;
        }
        int max = client.world.getTopY(Heightmap.Type.WORLD_SURFACE, x, z);
        final int RING = 3;
        for (int dx = -RING; dx <= RING; dx++) {
            for (int dz = -RING; dz <= RING; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                int h = client.world.getTopY(Heightmap.Type.WORLD_SURFACE, x + dx, z + dz);
                if (h > max) {
                    max = h;
                }
            }
        }
        return max;
    }

    /**
     * 取玩家周围一圈（半径 RING）列的最低地形顶面（跳过被挖低的中心列）。
     * 与 surfaceYMaxAround 互补，专门用于「是否真的已抵达地表」的判定：
     *  - 站在洼地/树旁时，MIN 取到附近最低地形≈玩家落脚点，不会像 MAX 那样被周围高地误判「未到地表」；
     *  - 密室/竖井内部玩家远低于周围真实地形，而邻居列（未开挖）的 WORLD_SURFACE 仍≈地表，故低于 MIN-tol
     *    即判定「未到地表」，可避免在又高又空的密室大厅（hasHeadroom 也成立）误起飞。
     * 中心列（1 格宽竖井）高度图已被挖低，故跳过，只取邻居。
     */
    private int surfaceYMinAround(MinecraftClient client, int x, int z) {
        if (client.world == null) {
            return 64;
        }
        int min = Integer.MAX_VALUE;
        final int RING = 3;
        for (int dx = -RING; dx <= RING; dx++) {
            for (int dz = -RING; dz <= RING; dz++) {
                if (dx == 0 && dz == 0) {
                    continue; // 跳过被挖低的中心列
                }
                int h = client.world.getTopY(Heightmap.Type.WORLD_SURFACE, x + dx, z + dz);
                if (h < min) {
                    min = h;
                }
            }
        }
        return min == Integer.MAX_VALUE ? 64 : min;
    }

    /**
     * 在玩家所在列及邻格（±2）中，寻找「从玩家 Y 起向上连续为空气」的竖井列，用于重启/暂停恢复时
     * 重建 shaftPos（磁盘无竖井记忆、但玩家确实在自己挖下来的竖井里）。优先玩家自身列；找不到连续≥3 格空气的列则返回 null。
     * 绝不返回「密室内部实心列」——那样会让 RISE_SHAFT 卡在密室顶（RISE_SHAFT 铁律：竖井起飞不向上挖头顶）。
     */
    private BlockPos findShaftColumn(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null || p == null) {
            return null;
        }
        int py = (int) p.getY();
        int px = p.getBlockX();
        int pz = p.getBlockZ();
        // 玩家自身列优先
        if (airColumnLen(client, px, py, pz) >= 3) {
            return new BlockPos(px, py, pz);
        }
        int bestLen = 0;
        BlockPos best = null;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                int len = airColumnLen(client, px + dx, py, pz + dz);
                if (len > bestLen) {
                    bestLen = len;
                    best = new BlockPos(px + dx, py, pz + dz);
                }
            }
        }
        return (best != null && bestLen >= 3) ? best : null;
    }

    /** 从 (x, py) 起向上连续空气格数（最多 48 格），遇非空气即停。 */
    private int airColumnLen(MinecraftClient client, int x, int py, int z) {
        if (client.world == null) {
            return 0;
        }
        int len = 0;
        for (int y = py; y < py + 48; y++) {
            if (client.world.getBlockState(new BlockPos(x, y, z)).isAir()) {
                len++;
            } else {
                break;
            }
        }
        return len;
    }

    /**
     * ★ 2.0.118：在玩家所在列及 ±2 邻列中找「头顶连续空气直抵地表」的真竖井(不污染磁盘记忆)。
     * 返回该列(x,z)，找不到返回 null。与 findShaftColumn(只要 3 格空气)不同，本方法要求通到地表，
     * 避免把密室空腔当成竖井写盘、导致下次重开恢复错列卡死。仅用于 boot 重建会话内 shaftPos，绝不 saveShaftState。
     */
    private BlockPos findRealShaftColumn(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null || p == null) return null;
        int py = p.getBlockY();
        int px = p.getBlockX();
        int pz = p.getBlockZ();
        if (isColumnClearAbove(client, px, py, pz)) return new BlockPos(px, 0, pz);
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (dx == 0 && dz == 0) continue;
                if (isColumnClearAbove(client, px + dx, py, pz + dz)) {
                    return new BlockPos(px + dx, 0, pz + dz);
                }
            }
        }
        return null;
    }

    /**
     * 找最近「实体落点」列作为地表寻路目标：从 (x,z) 螺旋外扩，返回最高非空气非流体的实体方块坐标。
     * 避免目标落在水面导致 Baritone 无法站立、寻路失败（需求2）。找不到则返回 null（由调用方退回原目标）。
     */
    private BlockPos findSolidSurfaceGoal(MinecraftClient client, int x, int z) {
        if (client.world == null) {
            return null;
        }
        for (int r = 0; r <= 5; r++) {
            if (r == 0) {
                BlockPos c = solidTopAt(client, x, z);
                if (c != null) {
                    return c;
                }
            } else {
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                            continue; // 仅遍历边框
                        }
                        BlockPos c = solidTopAt(client, x + dx, z + dz);
                        if (c != null) {
                            return c;
                        }
                    }
                }
            }
        }
        return null;
    }

    /** findSolidSurfaceGoal 的大范围兜底：在更大半径（6~48）内搜最近实体落点列，用于开阔水域近岸陆地较远时。 */
    private BlockPos findSolidSurfaceGoalWide(MinecraftClient client, int x, int z) {
        if (client.world == null) {
            return null;
        }
        for (int r = 6; r <= 48; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                        continue; // 仅遍历边框
                    }
                    BlockPos c = solidTopAt(client, x + dx, z + dz);
                    if (c != null) {
                        return c;
                    }
                }
            }
        }
        return null;
    }

    /** 某列地表最高的「实体」方块（非空气、非流体）。海洋列返回 null（无实体落点）。 */
    private BlockPos solidTopAt(MinecraftClient client, int x, int z) {
        int top = surfaceYAt(client, x, z);
        int bottom = client.world.getBottomY();
        for (int y = top; y >= Math.max(bottom, top - 6); y--) {
            BlockState st = client.world.getBlockState(new BlockPos(x, y, z));
            if (st.isAir()) {
                continue;
            }
            if (st.getFluidState().getFluid() != Fluids.EMPTY) {
                continue; // 水/熔岩不是实体落点
            }
            return new BlockPos(x, y, z);
        }
        return null;
    }

    private boolean isPathing() {
        Object b = getBaritone();
        return BaritoneBridge.isPathing(b);
    }

    /**
     * ★ 2.0.311：Baritone 是否正在「为目标工作」（算路中 或 执行路径中）。
     *
     * <p>铁律：<b>凡「没在寻路就重发目标 / 判无路 / 判卡死」的逻辑，一律用本方法，绝不用 isPathing()。</b>
     * 因为 Baritone 的 isPathing() 在 A* 计算期间恒为 false，用它会把「正在算路」当成「无路」→
     * 取消+重发 → 算路从头开始 → 永远算不完 → 玩家走两步就原地不动（用户 2026-09-19 实跑症状）。</p>
     */
    private boolean isBaritoneBusy() {
        return BaritoneBridge.isBusy(getBaritone());
    }

    /** ★ 2.0.311：Baritone 正在算路（还没有可执行路径）——此时玩家不动是正常的，不可判卡死。 */
    private boolean isBaritoneCalculating() {
        return BaritoneBridge.isCalculating(getBaritone());
    }

    private Object getBaritone() {
        return BaritoneBridge.getPrimary();
    }

    private void cancelPathing() {
        Object b = getBaritone();
        BaritoneBridge.cancel(b);
    }

    // ------------------------------------------------------------------------
    // Spawner avoidance (ground phases only)
    //
    // Baritone 的 mobSpawnerAvoidanceRadius 只针对普通 MOB_SPAWNER，对试炼刷怪笼无效，
    // 因此这里自己做规避。关键改进：进入危险半径后「不再取消寻路后又沿原直路返回」
    // （那样会与 Baritone 的直路寻路形成「前进-后撤」死循环），而是用几何外切线算出两个
    // 绕行点，让 Baritone 重新规划一条绕开刷怪笼的路线（必要时挖掘），依次经过两个绕行点
    // 再回到原目标；途中仍过近则换到刷怪笼另一侧，最多换一次，之后再对临界蜡烛直接快速通过。
    // ------------------------------------------------------------------------

    /**
     * 地面阶段的刷怪笼规避。返回 true 表示本 tick 由规避逻辑接管移动（调用方跳过正常移动）。
     */
    private boolean tickSpawnerAvoidance(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || DV.of(McApi.class).isGliding(p)) {
            // 飞行中/高空本就远离刷怪笼，清除任何绕行状态。
            if (retreating || detourGoal != null || !detourPath.isEmpty() || detourForce) {
                retreating = false;
                detourGoal = null;
                detourPath.clear();
                detourForce = false;
                releaseMoveKeys(client);
            }
            return false;
        }
        // 刷怪笼规避已关闭：清除任何残留绕行状态并交还控制权（正常逻辑照常前往蜡烛）。
        if (!avoidSpawners) {
            if (retreating || detourGoal != null || !detourPath.isEmpty() || detourForce) {
                retreating = false;
                detourGoal = null;
                detourPath.clear();
                detourForce = false;
                releaseMoveKeys(client);
            }
            return false;
        }
        // 仅地面「清理宝库 / 补给打包」阶段需要绕开刷怪笼（玩家在密室内部横向行走去蜡烛）。
        // 向上挖掘(DIG_UP)/垂直下挖(DESCEND_VERTICAL)是垂直路径：若在此做水平绕行，会劫持垂直挖掘、
        // 让玩家绕一小段后又回到「挖到地表→起飞→同一密室」的循环。故垂直阶段直接跳过并清理绕行状态。
        if (phase != Phase.VAULT_RUN && phase != Phase.SUPPLY_PACK) {
            if (retreating || detourGoal != null || !detourPath.isEmpty() || detourForce) {
                retreating = false;
                detourGoal = null;
                detourPath.clear();
                detourForce = false;
                releaseMoveKeys(client);
            }
            return false;
        }
        BlockPos sp = SpawnerAvoider.nearestSpawnerWithin(client, p.getX(), p.getY(), p.getZ(), SPAWNER_SCAN);
        if (sp == null) {
            // 附近无刷怪笼：若正在绕行则结束绕行，交还控制权（正常逻辑会重新寻路到目标）。
            if (detourGoal != null || !detourPath.isEmpty() || retreating) {
                retreating = false;
                detourGoal = null;
                detourPath.clear();
                detourForce = false;
                releaseMoveKeys(client);
            }
            return false;
        }
        double dx = p.getX() - (sp.getX() + 0.5);
        double dy = p.getY() - (sp.getY() + 0.5);
        double dz = p.getZ() - (sp.getZ() + 0.5);
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);

        // 强制快速通过模式：已尝试绕行仍无法避开，最后一段直接冲向临界蜡烛，不再后撤。
        if (detourForce) {
            if (dist >= SPAWNER_SAFE) {
                detourForce = false; // 已远离刷怪笼，恢复正常规避
            }
            return false; // 交还控制权，让 Baritone 继续前往目标
        }

        // 提前预判：刷怪笼挡在「玩家→目标」直线路径上 → 立即开始绕行，
        // 不要等 dist<16 才触发，否则 Baritone 会沿直线直接穿入 ≤14 格激活半径。
        if (detourGoal == null && detourPath.isEmpty() && !detourForce && spawnerInWay(client, sp, p)) {
            cancelPathing();
            detourSide = pickDetourSide(p, sp);
            detourFlips = 0;
            if (computeDetour(client, sp, p)) {
                if (!"DET_START".equals(spawnerChatState)) { spawnerChatState = "DET_START"; sendChat("§e[fuyi] 试炼刷怪笼挡路（约 " + (int) dist + " 格），提前规划绕行，避免走入激活半径。"); }
            } else {
                retreating = true;
                steerAwayFrom(client, dx, dz, Math.abs(dy) < 3);
                if (!"RETREAT".equals(spawnerChatState)) { spawnerChatState = "RETREAT"; sendChat("§c[fuyi] 试炼刷怪笼挡路（" + (int) dist + " 格），后撤规避！"); }
            }
            return true;
        }

        // —— 正在绕行中 ——
        if (detourGoal != null || !detourPath.isEmpty()) {
            // 途中再次过近：换到刷怪笼另一侧重算（最多一次）。
            if (dist < SPAWNER_DANGER) {
                if (detourFlips < 1) {
                    detourFlips++;
                    detourSide = -detourSide;
                    recomputeDetour(client, sp, p);
                    if (!"FLIP".equals(spawnerChatState)) { spawnerChatState = "FLIP"; sendChat("§e[fuyi] 绕行途中仍过近，改走刷怪笼另一侧绕行。"); }
                } else {
                    // 两侧都绕不开（临界蜡烛），最后一段直接快速通过。
                    detourForce = true;
                    detourGoal = null;
                    detourPath.clear();
                    releaseMoveKeys(client);
                    if (!"FORCE".equals(spawnerChatState)) { spawnerChatState = "FORCE"; sendChat("§c[fuyi] 无法完全避开刷怪笼，将快速通过（临界蜡烛，可能触发刷怪）。"); }
                }
                return true;
            }
            if (detourGoal != null && arrivedDetour(client, detourGoal)) {
                if (!detourPath.isEmpty()) {
                    detourGoal = detourPath.poll();
                    pathTo(client, detourGoal);
                    return true;
                }
                // 所有绕行点已走完：清除绕行状态，恢复前往原目标（此时应已从刷怪笼旁绕过）。
                BlockPos spDone = sp;
                detourGoal = null;
                detourPath.clear();
                detourSide = 1;
                detourFlips = 0;
                retreating = false;
                releaseMoveKeys(client);
                spawnerChatState = "";
                sendChat("§a[fuyi] 已绕开试炼刷怪笼 " + spDone + "，恢复前往目标。");
                if (active != null && active.getState() == TreasureTarget.State.PATHING) {
                    beginTarget(client, active);
                }
                return false;
            }
            // 仍在前往绕行点：若被打断则重发目标（ensurePathTo 超时自动重发）。
            ensurePathTo(client, detourGoal);
            return true; // 由 Baritone 接管移动，跳过正常逻辑
        }

        // —— 未绕行：进入危险半径则规划绕行（而非取消后走原路）——
        if (dist < SPAWNER_DANGER) {
            // 例外：正在开采某个蜡烛（通常不该紧邻刷怪笼，因扫描时已排除；此为兜底），允许短暂接近。
            if (active != null && active.getState() == TreasureTarget.State.INTERACTING) {
                return false;
            }
            cancelPathing();
            detourSide = pickDetourSide(p, sp);
            detourFlips = 0;
            if (computeDetour(client, sp, p)) {
                if (!"DET_START".equals(spawnerChatState)) { spawnerChatState = "DET_START"; sendChat("§c[fuyi] 检测到试炼刷怪笼过近（" + (int) dist
                        + " 格，激活半径≈14），重新规划绕行路线（可挖掘），不再走原路。"); }
            } else {
                // 理论不会失败；退回旧的后撤行为作为兜底。
                retreating = true;
                steerAwayFrom(client, dx, dz, Math.abs(dy) < 3);
                if (!"RETREAT".equals(spawnerChatState)) { spawnerChatState = "RETREAT"; sendChat("§c[fuyi] 检测到试炼刷怪笼过近（" + (int) dist + " 格），后撤规避！"); }
            }
            return true;
        }

        // 处于 (DANGER, SAFE] 之间：不干预，交给 Baritone 自然处理。
        if (retreating) {
            retreating = false;
            releaseMoveKeys(client);
        }
        return false;
    }

    // ------------------------------------------------------------------ detour helpers

    private boolean computeDetour(MinecraftClient client, BlockPos sp, ClientPlayerEntity p) {
        return computeDetourTo(client, sp, p, goalForDetour(p));
    }

    private boolean recomputeDetour(MinecraftClient client, BlockPos sp, ClientPlayerEntity p) {
        return computeDetourTo(client, sp, p, goalForDetour(p));
    }

    /** 规划绕行目标：优先用当前正在前往的最终目标，其次用当前蜡烛，最后退回玩家前方伪目标。 */
    private BlockPos goalForDetour(ClientPlayerEntity p) {
        if (currentGoal != null) {
            return currentGoal;
        }
        if (active != null) {
            return active.getRedCandlePos();
        }
        float yaw = (float) Math.toRadians(p.getYaw());
        return new BlockPos(
                (int) Math.round(p.getX() - net.minecraft.util.math.MathHelper.sin(yaw) * 8),
                p.getBlockY(),
                (int) Math.round(p.getZ() + net.minecraft.util.math.MathHelper.cos(yaw) * 8));
    }

    private boolean computeDetourTo(MinecraftClient client, BlockPos sp, ClientPlayerEntity p, BlockPos goal) {
        BlockPos[] wp = tangentWaypoints(sp, p.getBlockPos(), goal, detourSide);
        if (wp == null || wp[0] == null || wp[1] == null) {
            return false;
        }
        detourPath.clear();
        detourPath.add(wp[1]);      // 近目标侧的切点（第二个经过）
        detourGoal = wp[0];         // 近玩家侧的切点（先经过）
        pathTo(client, detourGoal);
        return true;
    }

    /**
     * 在 sp 周围、半径 DETOUR_CLEAR 的圆上取两条「外切线」点（顺序：近玩家侧 → 近目标侧）。
     * 两切点之间的直线是圆的切线，故全程距刷怪笼 ≥ DETOUR_CLEAR，天然避开危险/激活半径。
     * 绕行点设在刷怪笼高度（sp.y），使水平切线路径的 3D 距离也 ≥ DETOUR_CLEAR。
     */
    private BlockPos[] tangentWaypoints(BlockPos sp, BlockPos from, BlockPos to, int side) {
        double R = DETOUR_CLEAR;
        double pdx = from.getX() - sp.getX(), pdz = from.getZ() - sp.getZ();
        double tdx = to.getX() - sp.getX(), tdz = to.getZ() - sp.getZ();
        double pdist = Math.max(Math.hypot(pdx, pdz), R + 0.5);
        double tdist = Math.max(Math.hypot(tdx, tdz), R + 0.5);
        double betaP = Math.acos(Math.min(1.0, R / pdist));
        double betaT = Math.acos(Math.min(1.0, R / tdist));
        double aP = Math.atan2(pdz, pdx);
        double aT = Math.atan2(tdz, tdx);
        int wx1 = sp.getX() + (int) Math.round(Math.cos(aP + side * betaP) * R);
        int wz1 = sp.getZ() + (int) Math.round(Math.sin(aP + side * betaP) * R);
        int wx2 = sp.getX() + (int) Math.round(Math.cos(aT + side * betaT) * R);
        int wz2 = sp.getZ() + (int) Math.round(Math.sin(aT + side * betaT) * R);
        int y = sp.getY();
        return new BlockPos[]{ new BlockPos(wx1, y, wz1), new BlockPos(wx2, y, wz2) };
    }

    /** 选择绕行侧：以（玩家→刷怪笼）与（目标→刷怪笼）的叉积符号决定，得到一条一致的外切线。 */
    private int pickDetourSide(ClientPlayerEntity p, BlockPos sp) {
        BlockPos goal = goalForDetour(p);
        double pdx = p.getBlockX() - sp.getX(), pdz = p.getBlockZ() - sp.getZ();
        double tdx = goal.getX() - sp.getX(), tdz = goal.getZ() - sp.getZ();
        double cross = pdx * tdz - pdz * tdx;
        return cross >= 0 ? 1 : -1;
    }

    private boolean arrivedDetour(MinecraftClient client, BlockPos w) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return false;
        }
        double d = p.getLerpedPos(1.0F).squaredDistanceTo(w.getX() + 0.5, w.getY() + 0.5, w.getZ() + 0.5);
        return d <= 9.0; // 3 格内视为到达绕行点
    }

    /**
     * 试炼刷怪笼是否挡在「玩家→目标」的直线路径上：刷怪笼到该线段的垂直距离 < SPAWNER_INWAY_PERP
     * 且投影落在线段内（在玩家与目标之间）。用于提前预判绕行，避免 Baritone 沿直线穿入 ≤14 格激活半径。
     */
    private boolean spawnerInWay(MinecraftClient client, BlockPos sp, ClientPlayerEntity p) {
        BlockPos target = currentGoal != null ? currentGoal : (active != null ? active.getRedCandlePos() : null);
        if (target == null) {
            return false;
        }
        double px = p.getX(), pz = p.getZ();
        double dx = target.getX() - px, dz = target.getZ() - pz;
        double len2 = dx * dx + dz * dz;
        if (len2 < 1e-6) {
            return false;
        }
        double sx = sp.getX() + 0.5 - px, sz = sp.getZ() + 0.5 - pz;
        double t = (sx * dx + sz * dz) / len2;
        if (t < 0.0 || t > 1.0) {
            return false; // 刷怪笼不在玩家与目标之间
        }
        double perpX = sx - t * dx, perpZ = sz - t * dz;
        return Math.hypot(perpX, perpZ) < SPAWNER_INWAY_PERP;
    }

    /** 确保主手持有镐（任意镐均可，用于挖掘/下挖）。返回是否持有镐。开宝库时曾切到钥匙，需切回。 */
    /**
     * 确保手持镐（用于破地形/挖放置龛/手动掘进）。镐子【锁定在快捷栏 1 号（index 0）】：
     * 若 1 号已是镐则直接选中它；否则把背包里的镐换到 1 号并选中。这样「需要挖时切到 1 号」即可，
     * 不会到处乱切槽位、也不会把镐误换到其它位置。
     */
    private boolean ensureHoldingPickaxe(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return false;
        }
        return fuyi.modid.supply.SlotUtil.ensurePickaxeSlot1(client, p);
    }

    /** 朝远离刷怪笼的水平方向（dx,dz 为「玩家 - 刷怪笼」）移动；allowJump 时落地才起跳越障。 */
    private void steerAwayFrom(MinecraftClient client, double dx, double dz, boolean allowJump) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return;
        }
        // 与飞行一致的前向约定：yaw = atan2(-dx, +dz)
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        p.setYaw(yaw);
        setKey(client.options.forwardKey, true);
        setKey(client.options.jumpKey, allowJump && p.isOnGround());
    }

    private void releaseMoveKeys(MinecraftClient client) {
        setKey(client.options.forwardKey, false);
        setKey(client.options.backKey, false);
        setKey(client.options.leftKey, false);
        setKey(client.options.rightKey, false);
        setKey(client.options.jumpKey, false);
    }

    private void setKey(KeyBinding kb, boolean pressed) {
        if (kb != null) {
            kb.setPressed(pressed);
        }
    }

    private void nudgeToColumnCenter(MinecraftClient client, ClientPlayerEntity p, BlockPos col) {
        double dx = (col.getX() + 0.5) - p.getX();
        double dz = (col.getZ() + 0.5) - p.getZ();
        float yaw = (float) Math.toRadians(p.getYaw());
        double fwdX = Math.sin(yaw), fwdZ = -Math.cos(yaw);
        double rightX = Math.cos(yaw), rightZ = Math.sin(yaw);
        double fwd = dx * fwdX + dz * fwdZ;
        double right = dx * rightX + dz * rightZ;
        setKey(client.options.forwardKey, fwd > 0.02);
        setKey(client.options.backKey, fwd < -0.02);
        setKey(client.options.rightKey, right > 0.02);
        setKey(client.options.leftKey, right < -0.02);
    }

    /** 起飞所需：玩家头顶 HEADROOM 格内必须都是空气（防撞顶/无法张鞘翅）。 */
    /**
     * 起飞/挖通竖井所需的头顶净空判定。
     * ① 起飞瞬间不撞顶：头顶 HEADROOM 格必须都是空气（保留原最小净空语义）。
     * ② 真地表判定（根治「卡顶头起飞」）：HEADROOM 之上继续向上找第一个实心方块；
     *    若其上方仍存在方块（竖井封顶/建筑/山体内部），说明玩家仍在结构内部、未到真露天 → 非净空。
     *    旧逻辑 HEADROOM=3 在「玩家持续上挖把头顶挖出>3格空腔」的竖井里误判净空 → 切起飞撞封顶卡死；
     *    现要求「头顶第一个实心方块之上也全程露天」才算真到地表（走顶端方块后确认真地表）。
     */
    private boolean hasHeadroom(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null) {
            return true;
        }
        BlockPos base = p.getBlockPos();
        int top = base.getY() + 64; // 相对玩家头顶向上扫描上限（覆盖竖井封顶之上的密室结构/红陶瓦，足以区分竖井与真地表）
        for (int i = 1; i <= HEADROOM; i++) {
            if (base.add(0, i, 0).getY() > top) break;
            if (!client.world.getBlockState(base.add(0, i, 0)).isAir()) {
                return false;
            }
        }
        int firstSolid = -1;
        for (int i = HEADROOM + 1; ; i++) {
            BlockPos at = base.add(0, i, 0);
            if (at.getY() > top) break;
            if (!client.world.getBlockState(at).isAir()) {
                firstSolid = i;
                break;
            }
        }
        if (firstSolid == -1) {
            return true; // HEADROOM 之上到世界顶全空 → 真露天
        }
        for (int i = firstSolid + 1; ; i++) {
            BlockPos at = base.add(0, i, 0);
            if (at.getY() > top) break;
            if (!client.world.getBlockState(at).isAir()) {
                return false; // 实心方块之上还有方块 → 竖井封顶/建筑，非真地表
            }
        }
        return true; // 第一个实心方块之上一直到世界顶都是空气 → 真地表露天
    }

    /** 需求：地面阶段检测到脚下/附近红色釉陶瓦（试炼密室标记）时，将鞘翅换成胸甲以获得防护。
     *  仅地面阶段生效（飞行/起飞阶段不换，避免与起飞穿鞘翅冲突）；换装走发包路径(Grim 合规)。 */
    private void ensureChestplateOnTerracotta(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || client.world == null) return;
        if (DV.of(McApi.class).isGliding(p)) return;              // 飞行中穿鞘翅，不换
        if (phase == Phase.TAKEOFF || phase == Phase.FLY || phase == Phase.RISE_SHAFT) return; // 起飞/飞行/竖井起飞阶段保持鞘翅
        if (p.getEquippedStack(EquipmentSlot.CHEST).getItem() == Items.NETHERITE_CHESTPLATE) return; // 已穿下界合金胸甲
        BlockPos feet = p.getBlockPos();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -1; dy <= 2; dy++) {
                    BlockPos bp = feet.add(dx, dy, dz);
                    if (client.world.getBlockState(bp).isOf(Blocks.RED_GLAZED_TERRACOTTA)) {
                        flight.ensureChestplateEquipped(client);
                        return;
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // 蜡烛筛选（排除刷怪笼激活半径内） + 背包整理
    // ------------------------------------------------------------------------

    /**
     * 记录一个陶瓦标记（寻路目标，实为红带釉陶瓦而非蜡烛）目标，并在首次发现时打印「一行清单调度」：坐标 + 是否前往（每个坐标只出现一次）。
     * 若该标记落在某试炼刷怪笼 CANDLE_SPAWNER_EXCLUDE 格激活半径内，则直接排除（标记 SKIPPED，永不挖掘），
     * 避免为清蜡烛而走入刷怪笼触发刷怪（仅当「刷怪笼规避」开启时）。
     */
    private void considerCandle(MinecraftClient client, TreasureTarget t) {
        BlockPos pos = t.getRedCandlePos();
        if (targets.containsKey(pos)) {
            return; // 已记录过：确保每个坐标只处理/打印一次
        }
        String plan;
        if (doneCandles.contains(pos)) {
            // 进度记忆：此蜡烛已挖掉过 → 直接标记完成，恢复后不再碰它。
            t.setState(TreasureTarget.State.DONE);
            plan = "已完成(进度记忆，跳过)";
        } else if (SpawnerAvoider.isBreezeSpawnerThreat(client,
                t.getVaultPos() != null ? t.getVaultPos() : pos,
                SpawnerAvoider.BREEZE_SPAWNER_RADIUS)) {
            // 旋风人刷怪笼专项：无论「避开生成器」是否开启，落在旋风人刷怪笼 14 格内且无遮挡的宝库都放弃。
            t.setState(TreasureTarget.State.SKIPPED);
            plan = "跳过(旋风人刷怪笼≤" + SpawnerAvoider.BREEZE_SPAWNER_RADIUS + "格且无遮挡)";
        } else if (avoidSpawners && SpawnerAvoider.isNearSpawner(client, pos, CANDLE_SPAWNER_EXCLUDE)) {
            // 仅规避开启时，才排除靠近刷怪笼的蜡烛。
            t.setState(TreasureTarget.State.SKIPPED);
            plan = "跳过(刷怪笼≤" + CANDLE_SPAWNER_EXCLUDE + "格)";
        } else {
            // 此宝库已开启过（上次会话/中断前）→ 直接标记完成，不再前往/开宝库/挖蜡烛（避免白跑一趟）。
            if (t.getVaultPos() != null && openedVaults.contains(t.getVaultPos())) {
                t.setVaultOpened(true);
                t.setState(TreasureTarget.State.DONE);
                plan = "已完成(已开启，跳过)";
            } else {
                plan = "前往";
            }
        }
        targets.putIfAbsent(pos, t);
        // 每个陶瓦标记坐标只打印这一行（含是否前往）；后续生命周期不再重复打印坐标。
        sendChat("§b[fuyi] 陶瓦标记 " + pos + " → " + plan);
    }

    /** 是否应保留该物品（写死的白名单 + 标签匹配 + 指令追加 + 选中的食物）。 */
    public static boolean isKeepItem(ItemStack s) {
        if (s.isEmpty()) {
            return true;
        }
        Item item = s.getItem();
        // ★ 2.0.256 修复（用户报「白名单物品仍被丢弃」）：白名单判定必须排在「食物」判定之前。
        //   旧顺序是先判食物、命中即 return，于是：
        //     ① 附魔金苹果（既是食物、又在 HARDCODED_KEEP 里）被食物分支短路 → 直接判为可丢；
        //     ② 用 /fuyi keep 追加的任何食物同样被短路 → 指令加了也没用。
        //   日志实证：declutterInventory 把 minecraft:golden_apple 丢掉了（12:57:55）。
        if (HARDCODED_KEEP.contains(item)) {
            return true;   // ① 写死白名单（战利品/必需物，永久有效）
        }
        if (userKeepItems.contains(item)) {
            return true;   // ② /fuyi keep 指令白名单（与 ①③ 独立）
        }
        if (guiKeepItems.contains(item)) {
            return true;   // ④ ★ 2026-09-21/23：GUI「保留物品白名单」下拉列表里勾选的物品（与 ①②③ 独立）
        }
        if (CARRY_KEEP_MODE == CarryKeepMode.TYPE && sessionCarryKeep.contains(item)) {
            return true;   // ③ ★ 2.0.315/317：开局背包快照白名单（TYPE 整类保护模式；COUNT 模式在丢弃循环里按数量判定）
        }        if (keepFoodSelected(item)) {
            return true; // ★ 2026-09-23：GUI「保留食物」自选列表里勾中的（可勾多个；列表非空时其余食物按废弃物）
        }
        // 食物：未在「保留食物」里勾选任何东西 → 一律保留（食物是保命的，2.0.243 起开箱测试/古城飞行即按此执行）；
        //   勾选了 → 只保留勾选的，其余食物按废弃物处理。
        if (DV.of(fuyi.modid.FoodDetector.class).isFood(s)) {
            return keepFoodListEmpty();
        }
        // 标签匹配（覆盖全部材质 / 变体）
        if (s.isIn(ItemTags.PICKAXES)) return true;     // 镐
        if (s.isIn(ItemTags.SHOVELS)) return true;      // 铲
        if (s.isIn(ItemTags.SWORDS)) return true;       // 剑
        if (s.isIn(ItemTags.HEAD_ARMOR)) return true;   // 头盔
        if (s.isIn(ItemTags.CHEST_ARMOR)) return true;  // 胸甲
        if (s.isIn(ItemTags.LEG_ARMOR)) return true;    // 护腿
        if (s.isIn(ItemTags.FOOT_ARMOR)) return true;   // 靴子
        // 钻石盔甲（头盔/胸甲/护腿/靴子）不再保留：用户要求移出白名单，按可丢弃/可处理对待。
        // 注意：此排除须放在盔甲标签判断之后，否则仍会被上面的 CHEST_ARMOR 等标签重新保留。
        if (item == Items.DIAMOND_HELMET || item == Items.DIAMOND_CHESTPLATE
                || item == Items.DIAMOND_LEGGINGS || item == Items.DIAMOND_BOOTS) {
            return false;
        }
        if (DV.of(McApi.class).isShulkerBox(s)) return true; // 潜影盒（全部 17 种）
        return false;
    }

    /** 当前 /fuyi keep 追加的白名单（用于指令回显，便于确认到底加进去了什么）。 */
    public static String userKeepListText() {
        return itemSetText(userKeepItems);
    }

    /** ★ 2.0.315：开局背包白名单（本次会话临时）的回显文本——开启/关闭功能时打一行，便于核对。 */
    public static String sessionKeepListText() {
        return itemSetText(sessionCarryKeep);
    }

    /** ★ 2026-09-23：GUI「保留物品白名单」（下拉自选）的回显文本。 */
    public static String guiKeepListText() {
        return itemSetText(guiKeepItemsSnapshot());
    }

    /** 把物品集合渲染成「按 id 排序」的文本；集合为空显示（空）。 */
    private static String itemSetText(java.util.Set<Item> items) {
        if (items.isEmpty()) {
            return "（空）";
        }
        java.util.List<String> ids = new java.util.ArrayList<>();
        synchronized (items) {                       // sessionCarryKeep 是 synchronized set
            for (Item it : items) {
                ids.add(Registries.ITEM.getId(it).toString());
            }
        }
        java.util.Collections.sort(ids);
        return String.join(", ", ids);
    }

    /**
     * 背包整理：丢弃「start 之后新获取」且不在保留清单中的物品（挖掘出的石头/铜/生矿等杂物）。
     * ★ 2.0.315：保留判定统一走 {@link #isKeepItem}（① 写死战利品白名单 ② /fuyi keep 指令白名单
     * ③ 开局背包快照白名单 sessionCarryKeep），不再在本方法里单独判 baseline。
     * 仅在地面安全阶段调用，避免在补给/打包进行中误丢潜影盒。
     * 分批次丢弃：单次最多丢 DROP_BATCH 组，批次间冷却 DROP_COOLDOWN tick，避免一次性大量丢弃被服务器限制。
     */
    /** 背包整理（默认 requireStill=true：需玩家静止、未在寻路才丢）。其余调用点保持原行为。 */
    private void declutterInventory(MinecraftClient client) {
        declutterInventory(client, true);
    }

    /**
     * 背包整理。requireStill=true 时需玩家静止、未在寻路才丢（常规整理，避免移动中误丢）；
     * requireStill=false 时绕过「寻路中/移动中」守卫，强制丢（用于宝库关闭后停留窗口内持续清杂物——
     * 此时玩家已转向下一目标在移动，但 clickSlot 丢物是独立 GUI 事务，Grim 下安全，不应因移动而停摆）。
     */
    private void declutterInventory(MinecraftClient client, boolean requireStill) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return;
        }
        // ★ 2.0.316：把「为什么没丢」写进执行日志——之前完全没有日志，用户只能看到「不丢」却查不到原因。
        //   （周期触发每 3 秒一次，若这里持续打「跳过」就说明是闸门问题；若打「无可丢」说明白名单把东西全保留了。）
        // ★ 2.0.313（用户要求1）：强制丢(requireStill=false)时也要保证「开的不是容器界面」——
        //   只有空手/自己的背包界面(InventoryScreen)才允许点自身背包槽位；补给阶段的容器屏由 phase 闸门挡掉。
        if (client.currentScreen != null && !(client.currentScreen instanceof InventoryScreen)) {
            logDeclutter("跳过：当前开着非背包界面 " + client.currentScreen.getClass().getSimpleName());
            return;
        }
        // 背包整理：玩家需静止才能安全点击背包（inventory_click_while_moving）。
        // 寻路移动中直接返回，等停下再清；同时释放移动键帮助玩家尽快停稳。
        // ★ 2.0.311：算路中同样视为「即将移动」，不点背包（isBaritoneBusy 含算路中）。
        if (requireStill && isBaritoneBusy()) {
            logDeclutter("跳过：Baritone 忙（requireStill=true）");
            return;
        }
        if (requireStill) {
            releaseMoveKeys(client);
            if ((p.getVelocity().x * p.getVelocity().x + p.getVelocity().z * p.getVelocity().z) > 0.003) {
                logDeclutter("跳过：仍在明显移动（requireStill=true）");
                return; // 仍在明显移动，下 tick 再试
            }
        }
        if (declutterCooldown > 0) {
            declutterCooldown--;
            return; // 冷却中，稍后再丢下一批
        }
        var inv = p.getInventory();
        // 服务端已确认清空的槽位从「已丢」集合移除，避免永久跳过。
        declutterThrown.removeIf(slot -> slot <= 35 && inv.getStack(slot).isEmpty());
        java.util.Map<Item, Integer> carryBudget = buildCarryBudget(inv); // ★ 2.0.317：按开局数量保护额度
        int dropped = 0;
        int carryKept = 0;
        // 仅遍历 0..35（背包主库存 + 快捷栏），绝不碰 armor/offhand 槽（36..40），
        // 否则 clickSlot 会丢到胸甲/头盔等装备槽。
        for (int i = 0; i <= 35 && dropped < DROP_BATCH; i++) {
            if (declutterThrown.contains(i)) {
                continue; // 已发起丢弃，等服务器确认
            }
            ItemStack s = inv.getStack(i);
            if (s.isEmpty()) {
                continue;
            }
            if (isKeepItem(s)) {
                continue; // ①②白名单（写死战利品 / 指令）统一在此拦下
            }
            if (carryKeepCovers(s, carryBudget)) {
                carryKept++; // ★ 2.0.317：还在「开局数量」保护额度内 → 不丢（超出部分才丢）
                continue;
            }
            // 用 GUI 交易式 THROW（button=1 丢整组）：服务端当作正常库存事务处理，Grim 下安全；
            // 而非 player.dropItem（直接发 PlayerActionC2SPacket，易被反作弊判异常）。
            client.interactionManager.clickSlot(p.playerScreenHandler.syncId,
                    SlotUtil.screenSlot(i), 1, SlotActionType.THROW, p);
            declutterThrown.add(i);
            dropped++;
        }
        if (dropped > 0) {
            declutterCooldown = DROP_COOLDOWN;
            declutterTotalDropped += dropped;
            declutterEmptyScans = 0;
            logDeclutter("已丢弃 " + dropped + " 组（本次会话累计 " + declutterTotalDropped + " 组；开局白名单额度内保留 "
                    + carryKept + " 组）");
        } else {
            declutterEmptyScans++;
            // 无可丢物料时不要每 3 秒刷日志：每 20 次（≈1 分钟）打一行，说明「跑了但没东西可丢」。
            if (declutterEmptyScans % 20 == 1) {
                logDeclutter("触发但无可丢物料（背包内均为白名单/战利品；已连续 " + declutterEmptyScans + " 次）");
            }
        }
    }

    /** ★ 2.0.316：周期丢垃圾的日志输出（写执行日志文件；无日志文件时静默），便于用户核对到底有没有在丢。 */
    private void logDeclutter(String msg) {
        if (avTraceLog && AutoVaultLogFile.get() != null) {
            AutoVaultLogFile.log("[declutter] t=" + avLogTick + " " + msg);
        }
    }

    /**
     * 原地丢弃背包内所有废弃物：仅丢 0..35 主库存/快捷栏中「不在保留白名单」的物品，保留盔甲/副手槽与白名单物品。
     * 用于「每开一个宝库」即时清理背包（区别于补给阶段跑远丢弃）。返回 true=已全部丢完，false=仍在分批丢弃中。
     */
    private boolean discardWasteInPlace(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return true;
        }
        // 原地丢弃：玩家需静止才能安全点击背包（inventory_click_while_moving）。
        // 寻路移动中本 tick 不丢，等停下再丢；同时释放移动键帮助停稳。
        if (isBaritoneBusy()) { // ★ 2.0.311：算路中同样不点背包（即将移动）
            return false; // 寻路移动中：本 tick 不丢，下 tick 再试
        }
        releaseMoveKeys(client);
        if ((p.getVelocity().x * p.getVelocity().x + p.getVelocity().z * p.getVelocity().z) > 0.003) {
            return false; // 仍在明显移动，下 tick 再试
        }
        if (wasteDiscardCooldown > 0) {
            wasteDiscardCooldown--;
            return false; // 批次冷却中
        }
        var inv = p.getInventory();
        java.util.Map<Item, Integer> carryBudget = buildCarryBudget(inv); // ★ 2.0.317：按开局数量保护额度
        int dropped = 0;
        // 仅遍历 0..35（背包主库存 + 快捷栏），绝不碰 armor/offhand 槽（36..40）。
        for (int i = 0; i <= 35 && dropped < DROP_BATCH; i++) {
            ItemStack s = inv.getStack(i);
            if (s.isEmpty()) {
                continue;
            }
            if (isKeepItem(s)) {
                continue; // ①②白名单物品保留
            }
            if (carryKeepCovers(s, carryBudget)) {
                continue; // ★ 2.0.317：还在「开局数量」保护额度内 → 不丢（本次捡到的超出部分才丢）
            }
            // GUI 交易式 THROW（button=1 丢整组）：Grim 下安全，等同补给丢弃逻辑。
            client.interactionManager.clickSlot(p.playerScreenHandler.syncId,
                    SlotUtil.screenSlot(i), 1, SlotActionType.THROW, p);
            dropped++;
        }
        if (dropped > 0) {
            wasteDiscardCooldown = DROP_COOLDOWN;
                        return false; // 还有冷却，下 tick 继续
        }
        return true; // 没有可丢的废弃物了
    }

    private String phaseName() {
        return switch (phase) {
            case SELECT -> "选点";
            case DIG_UP -> "向上挖掘";
            case TAKEOFF -> "起飞";
            case FLY -> "滑翔飞行";
        case DESCEND_VERTICAL -> "垂直下挖";
        case VAULT_RUN -> "清理宝库";
        case KILL -> "击杀刷怪笼怪";
        case SPAWNER_RUN -> "密室清图"; // ★ 2.1.0
        case CLEAR_SPAWNERS -> "清除刷怪笼";
            case SUPPLY_PACK -> "补给打包";
            case SUPPLY_RELOCATE -> "补给转移";
            case SUPPLY_PLACE_EC -> "补给放置末影箱";
            case SUPPLY_SELECT -> "补给选点";
            case SUPPLY_AWAY -> "补给离开";
            case SUPPLY_DISCARD -> "补给丢弃";
            case SUPPLY_RETURN -> "补给返回";
            case SUPPLY_CLEAR -> "补给前清场";
            case SUPPLY_DROP -> "跑远丢弃";
            case SUPPLY_RECOVER_EC -> "补给收回末影箱";
            case SUPPLY_STASH -> "补给入库潜影盒";
            case SUPPLY_OFFHAND -> "补给换副手图腾";
            case RISE_SHAFT -> "竖井起飞";
            case DONE -> "结束";
        };
    }

    void sendChat(String msg) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player != null) {
            // 第二个参数 false = 仅写入客户端聊天栏、不发送到服务器公共聊天（仅对自己可见）
            client.player.sendMessage(Text.literal(msg), false);
        }
        System.out.println("[fuyi-mod] " + msg);
        AutoVaultLogFile.log(msg); // 同时写入执行日志文件（无实例时静默 no-op）
    }
}
