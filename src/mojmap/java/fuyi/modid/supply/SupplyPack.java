package fuyi.modid.supply;

import fuyi.modid.AutoVaultRunner;
import fuyi.modid.supply.ContainerAccess.Operator;
import fuyi.modid.supply.ContainerAccess.OpCursor;
import fuyi.modid.dynamic.DV;
import fuyi.modid.McApi;
import fuyi.modid.ShulkerBoxReader;
import fuyi.modid.FoodDetector;
import fuyi.modid.LootBoxStore;
import fuyi.modid.ElytraFlight;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.block.ShulkerBoxBlock;

/**
 * Post-chamber supply + packing. Runs once after every Trial Chamber is cleared.
 *
 * Steps (per the spec, 参照 Alien ChestStealer 的「补足到目标值」思路：
 * 从末影箱内的潜影盒取物，缺多少补多少，不一次拿空。补给物统一装在末影箱里的潜影盒中
 * —— 与 RustElytraClient 的「盒装」端判断一致）：
 *   1. Top ominous trial keys (不详试炼钥匙) up to KEY_TARGET — needed to open vaults.
 *   2. Top fireworks (烟花火箭) up to FIREWORK_TARGET — needed for elytra flight.
 *   3. Repair elytra / pickaxe / shovel with experience bottles (附魔之瓶)
 *      pulled from a shulker box stored inside the ender chest.
 *   4. Drop a fixed set of unwanted items, then pack ominous-vault loot into an
 *      EMPTY shulker box (one box at a time).
 *
 * All container access is now PHYSICAL: we place the ender chest / shulker box from
 * the backpack, right-click to open a real ScreenHandler (so the client gets a fresh
 * server sync), move items via slot clicks, then break & recover the block. See
 * {@link ContainerAccess} for the placement / recovery lifecycle and its safety notes
 * (ender chest needs a silk-touch pickaxe to recover).
 *
 * Stop conditions (停止流程):
 *   - experience bottles insufficient to finish repair  -> STOP
 *   - fireworks cannot be topped to a stack             -> STOP
 *   - ominous trial key count == 0                       -> STOP
 *   - no EMPTY shulker box available for packing         -> STOP
 *   - a container could not be opened / recovered         -> STOP (safe; item left on ground)
 */
public final class SupplyPack {

    public enum Status { BUSY, STOP, DONE }

    // 补给模块版本横幅（每次补给开始时打印到聊天，便于核对是否加载了修复版）。
    // 注意：与部署文件名保持一致——构建产物恒名 fuyi-addon-1.1.0.jar，部署脚本按补丁号递增，
    // 故实际复制到 PCL 的 jar 可能是 1.1.1 / 1.1.2 ……；本常量随之更新。
    private static final String SUPPLY_VERSION = "0.1";
    private boolean versionPrinted = false;

    // 最近一次停止的原因（供上层判断是否「无放置点」以触发寻路补给）。
    private String lastFailMessage = "";

    public String lastFailMessage() {
        return lastFailMessage;
    }

    // 缺项标记（req2）：任一项物资（钥匙/烟花/图腾/食物/附魔之瓶）在本轮补给中「无法补足」时置 true。
    // 整轮补给完成（上层收到 Status.DONE）后，上层据 isIncomplete() 关闭补给功能，不再自动触发。
    private boolean supplyIncomplete = false;

    /** 本轮补给是否有「无法补足」的物资（供上层在 DONE 后决定是否关闭补给功能）。 */
    public boolean isIncomplete() {
        return supplyIncomplete;
    }

    /**
     * 由上层（AutoVaultRunner.start / stop）传入「本次会话的开局背包快照」。
     *
     * <p>★ 2.0.315：实际生效路径已统一到 {@code AutoVaultRunner.isKeepItem}（其内部含
     * {@code sessionCarryKeep} 这一条白名单），本 setter 只保留作兼容/记录用途——
     * 上层 start() 传入快照、stop() 传空集合表示「取消背包白名单」。</p>
     */
    public void setBaseline(Set<Item> b) {
        this.baseline = b;
    }

    private static final int STACK = 64;

    // 分批次丢弃：单次最多丢 DROP_BATCH 组、批次间冷却 DROP_COOLDOWN tick，避免一次性大量丢物品被服务器限制。
    public static int DROP_BATCH = 12;
    public static int DROP_COOLDOWN = 1;

    // 补给目标数量（参照 Alien ChestStealer 的「deficit = 目标 - 当前」按需拿取思路）：
    // 只补足到目标值，不一次拿空末影箱。可按需调整。
    private static final int FIREWORK_TARGET = 3 * STACK;  // 烟花火箭：飞行消耗，补足到三组（3×64=192）
    private static final int REPAIR_BATCH = STACK;         // 附魔之瓶：修补按整组(64)批量取，避免一瓶一瓶反复开盒（慢且易卡）
    private static final int FOOD_TARGET = STACK;          // 食物：每次补给保证背包中有一组（64），任意品种合计

    // 废弃物品判定统一交给 AutoVaultRunner.isKeepItem（写死白名单 + 标签 + /fuyi keep 追加），
    // 不在白名单即丢弃，故此处不再单独维护 DISCARD 集合。

    // 应被装盒打包的试炼战利品集合。须与 PACK_REQUIRE（打包门槛）保持一致：PACK_REQUIRE 中出现、
    // 却不在 LOOT 的物品，会触发"有其一即打包"门槛却永远不被装盒（附魔金苹果被"忘在外面"的 bug 即源于此）。
    // 装盒扫描顺序：标记物(PACK_BOX_MARKERS)优先，确保第一个盒一装入就带标记物，
    // 从而能被 findActivePackBox / scanPackFindBox 识别为「复用盒」继续装（否则盒子若先被
    // 非标记物填满，反而因无标记物而不被识别为打包盒，被迫另开新盒）。
    private static final java.util.Set<Item> LOOT = java.util.Set.of(
            Items.ENCHANTED_GOLDEN_APPLE,   // 附魔金苹果（标记物）
            Items.EMERALD_BLOCK,            // 绿宝石块（标记物）
            Items.DIAMOND_BLOCK,            // 钻石块（标记物）
            Items.HEAVY_CORE,               // 沉重核心（标记物）
            Items.ENCHANTED_BOOK,           // 附魔书（标记物）
            Items.EMERALD,                  // 绿宝石（标记物）
            Items.DIAMOND                   // 钻石（标记物）
    );

    // 打包前置校验：身上至少含有以下关键物资中的「一种」才装盒打包；一种都没有则跳过（战利品留背包）。
    // 这些值来自试炼密室战利品，分散在不同结构，不可能一次性凑齐全部，故改为「任一即可」。
    private static final java.util.Set<Item> PACK_REQUIRE = java.util.Set.of(
            Items.ENCHANTED_GOLDEN_APPLE,   // 附魔金苹果
            Items.ENCHANTED_BOOK,           // 风暴附魔书（泛指附魔书）
            Items.EMERALD_BLOCK,            // 绿宝石块
            Items.DIAMOND,                  // 钻石
            Items.DIAMOND_BLOCK,            // 钻石块
            Items.HEAVY_CORE                // 沉重核心
    );

    // 「打包盒」标记物：潜影盒内只要含有其中任一，即视为「打包盒」（复用它继续装，而不是另开空盒）。
    // 即用户指定的：附魔金苹果 / 绿宝石块 / 钻石块 / 沉重核心 / 附魔书 / 绿宝石 / 钻石。
    private static final java.util.Set<Item> PACK_BOX_MARKERS = java.util.Set.of(
            Items.ENCHANTED_GOLDEN_APPLE,
            Items.EMERALD_BLOCK,
            Items.DIAMOND_BLOCK,
            Items.HEAVY_CORE,
            Items.ENCHANTED_BOOK,
            Items.EMERALD,
            Items.DIAMOND
    );

    /** 身上是否含有 PACK_REQUIRE 中至少一种关键物资。有一种即打包；一种都没有才跳过。 */
    private boolean hasAnyPackRequire(LocalPlayer p) {
        for (Item it : PACK_REQUIRE) {
            if (p.getInventory().countItem(it) > 0) {
                return true;
            }
        }
        return false;
    }

    // 流程顺序（严格按用户要求，且「放置末影箱」与「打开取物」彻底分离）：
    //   1. START  → 进入 PLACE
    //   2. PLACE  → 只把末影箱放在地上（不打开、不取物），记录位置；玩家仍背着满背包的战利品
    //   3. DROP   → 玩家跑到放置点之外分批次丢弃废弃物，腾出背包空位，确认身上仅剩白名单物品
    //   4. PACK   → 回来打开已放置的末影箱：取空潜影盒 → 把战利品装盒打包
    //   5. KEY_FETCH  → 补足不详试炼钥匙
    //   6. FW_FETCH   → 补足烟花火箭
    //   7. REPAIR_FETCH/REPAIR → 用附魔之瓶修补装备（补给收尾）
    //   8. FINISH
    // 关键：先放置（仅放）→ 再丢弃腾空位 → 最后才打开末影箱取物（背包满时取不出来）。
    private enum Step { START, PLACE, DROP, PACK, KEY_FETCH, FW_FETCH, TOTEM_FETCH, FOOD_FETCH, REPAIR_FETCH, REPAIR, FINISH }

    /** 当前是否处于「放置末影箱（仅放置）」步骤——供上层知道正在放置、尚未跑远丢弃。 */
    public boolean isPlacing() {
        return step == Step.PLACE;
    }

    /** 当前是否处于「放置末影箱/补给后、跑远丢弃」步骤——供上层编排「离开位置」移动。 */
    public boolean isDropping() {
        return step == Step.DROP;
    }

    /** 当前是否已进入「装盒打包」步骤（丢弃段已结束）。 */
    public boolean isPacking() {
        return step == Step.PACK || step == Step.FINISH;
    }

    /** 上层 SUPPLY_DROP 子流程跑远丢弃完毕、确认身上仅剩白名单物品后，把步骤推进到「装盒打包」。 */
    public void advanceToPack() {
        if (step == Step.DROP) {
            step = Step.PACK;
        }
    }

    private Step step = Step.START;
    private int throwCooldown = 0;

    private Minecraft client;
    private LocalPlayer player;

    // Per-purpose fetch state machines（按 Alien ChestStealer「补足到目标值」的思路，从末影箱内的潜影盒取物）。
    private final Fetch keyFetch = new Fetch();
    private final Fetch fwFetch = new Fetch();
    private final Fetch repairFetch = new Fetch();
    private final Fetch totemFetch = new Fetch();
    private final Fetch foodFetch = new Fetch();

    // 分批次丢弃状态：进入 DROP 时收集待丢槽位，每 tick 只丢一小批，批次间冷却，避免触发服务器丢弃限制。
    private final List<Integer> dropQueue = new ArrayList<>();
    private int dropCooldown = 0;
    // 本次会话的「开局背包快照」（由上层 start/stop 传入；stop 时传空集合=取消背包白名单）。
    private Set<Item> baseline = Set.of();
    // ★ 2.0.321：本次丢弃批次里「背包白名单·按开局数量」的保护额度（buildDropQueue 建立）。
    private java.util.Map<Item, Integer> carryBudget = new java.util.HashMap<>();

    // Packing state.
    private ContainerAccess packAccess = null;
    private boolean packActive = false;
    private ContainerAccess packFindAccess = null;
    private boolean packFindActive = false;
    private int packCursor = -1;
    // 装箱搬运：直接照搬 RustElytraClient 的「同一次 operate 调用内连发全部三段式 PICKUP」范式。
    // 屏幕刚打开、handler 同步后再一次性算好 (src,dst) 并搬完，绝不跨 tick、绝不缓存目标槽。
    private int packSyncWait = 0; // 等待容器同步的 tick 计数（防永久卡死）
    // scanPackFindBox 遇到「背包无空位 / 末影箱无可复用且无可空盒」等明确失败时置 true，外层 packTick 据此 STOP。
    private boolean packFindFailed = false;
    // scanPackFindBox 是否至少取出过一个潜影盒（复用或空，区分「一个都没找到」与「取完正常结束」）。
    private boolean packAnyFound = false;
    // 本次 supply 流程是否已判定「缺少关键物资 → 跳过打包」（只判定一次，避免每 tick 刷提示）。
    private boolean packSkipped = false;
    // 「是否打包」决策是否已做出（一旦做出绝不再重判，避免装盒后关键物资入盒导致 hasAnyPackRequire 误判）。
    private boolean packDecided = false;
    // 装盒完成后，把背包里装满战利品的潜影盒放回「已放置的末影箱」（对齐 RustElytraClient：取物/装盒后盒须还回末影箱）。
    private ContainerAccess packReturnAccess = null;
    private boolean packReturnActive = false;
    // 打包收尾：把仍放置在世界上的末影箱（keepPlaced 模式下未破坏）一次性破坏并收回背包，避免遗留在世界。
    private ContainerAccess packBreakAccess = null;
    private boolean packBreakActive = false;
    private ContainerAccess recoverAccess = null;   // 需求2：放置后补给失败，单独寻路挖回末影箱用的访问器

    // 仅放置末影箱的访问器 + 放置位置（PLACE 步骤放下去后记录，PACK 步骤回来打开它）。
    private ContainerAccess placeAccess = null;
    private BlockPos placedEnderChest = null;

    // 点2：打包收尾时，若世界上仍遗落未被收回的潜影盒，用男中音 #mine 兜底挖回（beginBreakAt 已支持识别潜影盒）。
    private int packShulkerSweepTries = 0; // 兜底挖回尝试次数（防无限循环）

    // 装盒循环守卫：每开始一次「放盒→开盒→装盒→挖回背包」计一次；超过上限且背包仍有战利品即视为死循环（如末影箱无空盒、
    // 战利品卡在副手/盔甲槽装不进盒、scanPack 装盒无效），直接 STOP 并打印真相，杜绝静默卡死（2026-08-18 修复）。
    private int packCycles = 0;
    private static final int PACK_CYCLE_MAX = 80;

    // 最终兜底：补给收尾（FINISH）把「背包里仍遗留的所有潜影盒」全量还回末影箱，确保补给结束后潜影盒全部归位。
    // 用户反馈：补给完成後仍有潜影盒没放回末影箱——单一 Fetch 的 RET 只还第一个、可能遗漏，这里兜底全量归还。
    private ContainerAccess finishAccess = null;
    private boolean finishReturnActive = false;
    private boolean finishBreakActive = false;
    private boolean finishWorldShulkerActive = false; // ★ 2.0.103：收尾先挖回世界遗留潜影盒的状态机
    private boolean finishPlaceActive = false;        // ★ 2.0.256：收尾时世界无末影箱可取用 → 就地放一个用于还回遗留潜影盒
    private int finishPlaceTries = 0;                  // ★ 2.0.256：就地放置末影箱的失败重试计数（上限 3，防止放置失败死循环）

    // 每一样物品补给完的「背包皮潜影盒兜底还回末影箱」（用户明确要求：每一样物品补给完就检测背包里是否有潜影盒）。
    // 正常流程下 Fetch 的 RET 阶段已把借来的潜影盒还回末影箱，这里仅做「还完后再确认」的安全网——
    // 若 RET 因故遗漏（开屏错屏/末影箱满/同步异常），此处兜底还回，避免盒留在背包或地上。
    private ContainerAccess perItemReturnAccess = null;
    private boolean perItemReturnActive = false;
    private boolean perItemReturnPending = false; // 某取物环节刚 READY，须先跑一次兜底还回再进下一环节
    private Step pendingNextStep = null;          // 兜底还回完成后要推进到的下一步
    // 兜底还回若失败/超时（shulker 仍留背包）允许重试，避免「前两个盒子回收不了」(2.0.84 教训)。
    private int perItemReturnRetries = 0;
    private static final int PER_ITEM_RETURN_MAX_RETRIES = 4; // 最多 4 次（每次 4s，共 16s 内必还）

    // 补给收尾「周围潜影盒清扫」：这一切结束后扫描地面遗落的潜影盒（含全部染色版）逐一挖回背包。
    private ContainerAccess shulkerSweepAccess = null;
    private boolean shulkerSweepMining = false;
    private int shulkerSweepTries = 0;
    private static final int SHULKER_SWEEP_RADIUS = 12; // 收尾清扫半径（方块）
    private static final int SHULKER_SWEEP_MAX = 8;     // 最多尝试挖回次数（防无法回收时死循环）

    // 修补时把附魔之瓶临时换到主手，结束后把主手物品栏恢复原样。
    private Item savedMainItem = null;
    private boolean repairSaved = false;
    // 当前正在修补、且被换到副手的工具所在背包槽；-1 表示无（目标为穿戴装备，无需换副手）。
    private int repairSlot = -1;
    private boolean repairOffhand = false;

    public void reset() {
        step = Step.START;
        throwCooldown = 0;
        versionPrinted = false;
        dropQueue.clear();
        dropCooldown = 0;
        keyFetch.reset();
        fwFetch.reset();
        repairFetch.reset();
        totemFetch.reset();
        foodFetch.reset();
        packAccess = null;
        packActive = false;
        packFindAccess = null;
        packFindActive = false;
        packCursor = -1;
        packFindFailed = false;
        packSyncWait = 0;
        packSkipped = false;
        packDecided = false;
        packReturnActive = false;
        packReturnAccess = null;
        packBreakActive = false;
        packBreakAccess = null;
        repairSaved = false;
        savedMainItem = null;
        repairSlot = -1;
        repairOffhand = false;
        lastFailMessage = "";
        supplyIncomplete = false; // 复位缺项标记（req2）
        placeAccess = null;
        placedEnderChest = null;
        packShulkerSweepTries = 0;
        packCycles = 0;
        shulkerSweepAccess = null;
        shulkerSweepMining = false;
        shulkerSweepTries = 0;
        perItemReturnActive = false;
        perItemReturnAccess = null;
        perItemReturnPending = false;
        pendingNextStep = null;
        perItemReturnRetries = 0;
        // ★ 2.0.256：收尾「就地放末影箱还盒」状态与重试计数（每轮补给开始复位，避免上一轮的失败计数残留）。
        finishPlaceActive = false;
        finishPlaceTries = 0;
    }

    /** 需求2：若末影箱已作为方块放置在世界上（placedEnderChest 非空），返回 true（供上层判断是否需要收回）。 */
    public boolean hasPlacedEnderChest() {
        return placedEnderChest != null;
    }

    /**
     * 需求2：把放置在世界上的末影箱挖回背包（用精准采集镐，ContainerAccess.beginBreakAt 会自动装备），
     * 用于「放置后补给判断失败」时寻路到末影箱并收回，避免遗留在世界上。
     * 返回 DONE=已收回 / STOP=收回失败 / BUSY=进行中（上层需继续 tick）。
     */
    public Status recoverPlacedEnderChest(Minecraft client) {
        if (placedEnderChest == null) {
            return Status.DONE;
        }
        if (recoverAccess == null) {
            recoverAccess = new ContainerAccess(client);
            recoverAccess.beginBreakAt(placedEnderChest, true, 12);
        }
        recoverAccess.tick();
        if (recoverAccess.isFail()) {
            String m = recoverAccess.failMessage();
            lastFailMessage = (m == null ? "" : m);
            chat("§c[fuyi] 末影箱收回失败：" + (m == null ? "未知" : m));
            recoverAccess = null;
            return Status.STOP;
        }
        if (recoverAccess.isDone()) {
            recoverAccess = null;
            placedEnderChest = null;
            chat("§a[fuyi] 已寻路收回放置在世界上的末影箱（补给失败后不遗留）。");
            return Status.DONE;
        }
        return Status.BUSY;
    }

    /** Advance one tick of the supply/pack sequence. */
    public Status tick(Minecraft client) {
        this.client = client;
        this.player = client.player;
        if (player == null) {
            return Status.STOP;
        }
        if (!versionPrinted) {
            versionPrinted = true;
            chat("§b[fuyi] 补给模块版本: " + SUPPLY_VERSION
                    + "（若看不到此横幅或版本更旧，说明加载的是旧 jar，请复制 D:/fuyi端/fuyi/ 下最新的 fuyi-addon-0.1.jar 到 PCL mods 并重启）");
        }
        // 每一样物品补给完的兜底还回：某取物环节刚 READY 时先拦截，把背包里仍有的潜影盒还回末影箱，
        // 完成后再推进到下一步（避免重新触发该取物环节）。
        if (perItemReturnPending) {
            Status pr = perItemReturnShulkers();
            if (pr == Status.BUSY) {
                return Status.BUSY;
            }
            perItemReturnPending = false;
            if (pendingNextStep != null) {
                step = pendingNextStep;
                pendingNextStep = null;
            }
            return Status.BUSY;
        }
        switch (step) {
            case START -> {
                // 严格按用户要求：第一步是「放置末影箱」（仅放置，不打开、不取物），之后再跑远丢弃腾空位。
                step = Step.PLACE;
                return Status.BUSY; // 本帧只切换步骤，下帧进入 PLACE 真正放置；切勿漏 return 否则会落到方法末尾的 DONE
            }
            case PLACE -> {
                // ★ 固定只放置一个末影箱：若本次会话已记录 placedEnderChest，或地上已有一个末影箱
                //   （补给中途 STOP→reset 丢失引用、但旧末影箱仍在地上），直接复用，绝不重放第二个。
                if (placedEnderChest != null) {
                    step = Step.DROP;
                    return Status.BUSY;
                }
                BlockPos existingEc = ContainerAccess.findPlacedEnderChestNear(client, player, 12);
                if (existingEc != null) {
                    placedEnderChest = existingEc;
                    chat("§a[fuyi] 复用地上已有的末影箱（全程只放置一个，不重放）。");
                    step = Step.DROP;
                    return Status.BUSY;
                }
                // 只把末影箱放在地上（placeOnly），不打开、不回收。放置完成后记录位置，进入 DROP 跑远丢弃。
                if (placeAccess == null) {
                    // ★ 改动5：末影箱严格放在玩家 3×3 范围内（水平 ±1），不再散落 ±3（7×7）。
                    BlockPos sup = ContainerAccess.findSupportStrict3x3(client, player);
                    if (sup == null) {
                        // 兜底：优先「脚底水平」的最近合法点；若最近点会把末影箱放进脚底以下（坑里），
                        // 改找更宽范围的脚底格，绝不在坑里放置。
                        BlockPos fb = ContainerAccess.findSupport(client, player);
                        if (fb != null && fb.getY() < player.blockPosition().getY() - 1) {
                            fb = ContainerAccess.findSupportWide(client, player, 5);
                        }
                        sup = fb;
                    }
                    placeAccess = new ContainerAccess(client);
                    placeAccess.begin(
                            (Predicate<ItemStack>) s -> s.is(Items.ENDER_CHEST),
                            (Operator) (handler, cur) -> true, "末影箱", true, false, sup);
                }
                placeAccess.tick();
                if (placeAccess.isFail()) {
                    lastFailMessage = placeAccess.failMessage();
                    return Status.STOP;
                }
                if (placeAccess.isDone()) {
                    placedEnderChest = placeAccess.placedPos();
                    placeAccess = null;
                    chat("§a[fuyi] 末影箱已放置在地上（待丢弃腾出空位后再打开取物）。");
                    step = Step.DROP; // 进入跑远丢弃
                }
                return Status.BUSY;
            }
            case KEY_FETCH -> {
                int have = player.getInventory().countItem(Items.OMINOUS_TRIAL_KEY);
                if (have >= AutoVaultRunner.KEY_TARGET) {
                    step = Step.FW_FETCH;
                    return Status.BUSY;
                }
                if (keyFetch.finished()) {
                    keyFetch.reset();
                }
                Fetch.Result r = keyFetch.tick(client, player, Items.OMINOUS_TRIAL_KEY, AutoVaultRunner.KEY_TARGET - have);
                if (r == Fetch.Result.STOP) {
                    // 钥匙无法补足（缺项）：不硬停整个补给，置缺项标记并软跳过，其余环节照常完成；
                    // 整轮补给结束（上层收到 DONE）后会据 isIncomplete() 关闭补给功能（req2）。
                    supplyIncomplete = true;
                    chat("§e[fuyi] 不详试炼钥匙无法补足（" + (keyFetch.failMessage() == null ? "末影箱/盒中无钥匙" : keyFetch.failMessage())
                            + "），跳过钥匙补足，其余补给继续；本轮结束后将关闭补给功能。");
                    step = Step.FW_FETCH;
                    return Status.BUSY;
                }
                if (r == Fetch.Result.READY) {
                    // 每一样物品补给完：先兜底还回借来的潜影盒，再进下一环节（见 tick 顶部拦截）。
                    perItemReturnPending = true;
                    pendingNextStep = Step.FW_FETCH;
                    return Status.BUSY;
                }
                return Status.BUSY; // 取物进行中/刚切换步骤：本帧只推进，下帧继续；勿漏否则掉到末尾 DONE 误判完成
            }
            case FW_FETCH -> {
                int have = player.getInventory().countItem(Items.FIREWORK_ROCKET);
                if (have >= FIREWORK_TARGET) {
                    step = Step.TOTEM_FETCH;
                    return Status.BUSY;
                }
                if (fwFetch.finished()) {
                    // 上一轮 fetch 已结束（成功或失败）：若失败（盒内不足/无盒），软跳过，不阻断其余补给
                    if (fwFetch.failMessage() != null && !fwFetch.failMessage().isEmpty()) {
                        supplyIncomplete = true; // 缺项标记（req2）
                        chat("§e[fuyi] 烟花补足未完成：" + fwFetch.failMessage() + "（跳过，其余补给继续）");
                    }
                    fwFetch.reset();
                    step = Step.TOTEM_FETCH;
                    return Status.BUSY;
                }
                Fetch.Result r = fwFetch.tick(client, player, Items.FIREWORK_ROCKET, FIREWORK_TARGET - have);
                if (r == Fetch.Result.STOP) {
                    // 软跳过：盒内不足或无盒，不阻断其余补给（钥匙/图腾/修补照常）
                    supplyIncomplete = true; // 缺项标记（req2）
                    chat("§e[fuyi] 烟花补足失败：" + fwFetch.failMessage() + "（跳过，其余补给继续）");
                    step = Step.TOTEM_FETCH;
                    return Status.BUSY;
                }
                if (r == Fetch.Result.READY) {
                    // 烟花已补足 → 进入「图腾补足」（先兜底还回借来的潜影盒）
                    perItemReturnPending = true;
                    pendingNextStep = Step.TOTEM_FETCH;
                    return Status.BUSY;
                }
                return Status.BUSY; // 取物进行中/刚切换步骤：本帧只推进，下帧继续；勿漏否则掉到末尾 DONE 误判完成
            }
            case TOTEM_FETCH -> {
                // 补足不死图腾（供 AutoTotem 自动消耗），从末影箱内的潜影盒取（同钥匙/烟花）。
                int have = player.getInventory().countItem(Items.TOTEM_OF_UNDYING);
                if (have >= AutoVaultRunner.TOTEM_TARGET) {
                    step = Step.FOOD_FETCH;
                    return Status.BUSY;
                }
                if (totemFetch.finished()) {
                    totemFetch.reset();
                }
                Fetch.Result r = totemFetch.tick(client, player, Items.TOTEM_OF_UNDYING, AutoVaultRunner.TOTEM_TARGET - have);
                if (r == Fetch.Result.STOP) {
                    // 末影箱内无足够不死图腾：软跳过，不阻断其余补给（钥匙/烟花/修补照常）。
                    supplyIncomplete = true; // 缺项标记（req2）
                    chat("§e[fuyi] 末影箱内无足够不死图腾，跳过图腾补足（其余补给继续）。");
                    step = Step.FOOD_FETCH;
                    return Status.BUSY;
                }
                if (r == Fetch.Result.READY) {
                    perItemReturnPending = true;
                    pendingNextStep = Step.FOOD_FETCH;
                    return Status.BUSY;
                }
                return Status.BUSY; // 取物进行中/刚切换步骤：本帧只推进，下帧继续；勿漏否则掉到末尾 DONE 误判完成
            }
            case FOOD_FETCH -> {
                // 保证背包中有一组(64)食物：不足则从末影箱内的潜影盒取食物补足（多品种合计）。
                int have = countFood(player);
                if (have >= FOOD_TARGET) {
                    step = Step.REPAIR_FETCH;
                    return Status.BUSY;
                }
                if (foodFetch.finished()) {
                    foodFetch.reset();
                }
                Fetch.Result r = foodFetch.tickFood(client, player, FOOD_TARGET - have);
                if (r == Fetch.Result.STOP) {
                    // 末影箱内无足够食物：软跳过，不阻断其余补给。
                    supplyIncomplete = true; // 缺项标记（req2）
                    chat("§e[fuyi] 末影箱内无足够食物，跳过食物补足（其余补给继续）。");
                    step = Step.REPAIR_FETCH;
                    return Status.BUSY;
                }
                if (r == Fetch.Result.READY) {
                    perItemReturnPending = true;
                    pendingNextStep = Step.REPAIR_FETCH;
                    return Status.BUSY;
                }
                return Status.BUSY; // 取物进行中/刚切换步骤：本帧只推进，下帧继续；勿漏否则掉到末尾 DONE 误判完成
            }
            case REPAIR_FETCH -> {
                if (player.getInventory().countItem(Items.EXPERIENCE_BOTTLE) > 0) {
                    step = Step.REPAIR;
                    return Status.BUSY;
                }
                if (repairFetch.finished()) {
                    repairFetch.reset();
                }
                Fetch.Result r = repairFetch.tick(client, player, Items.EXPERIENCE_BOTTLE, REPAIR_BATCH);
                if (r == Fetch.Result.STOP) {
                    // 末影箱内无附魔之瓶盒（或背包满抽不出盒）：软跳过修补，不阻断其余补给（钥匙/烟花/图腾已补足）。
                    // 否则会像「无法手持容器物品」同类那样硬停整个补给流程。
                    // 带上精确原因，便于区分「盒里没瓶 / 根本没盒 / 背包满抽不出」。
                    String detail = repairFetch.failMessage();
                    supplyIncomplete = true; // 缺项标记（req2）
                    chat("§e[fuyi] 末影箱内无可用附魔之瓶（" + (detail != null && !detail.isEmpty() ? detail : "详情见上方") + "），跳过装备修补（其余补给继续）。");
                    step = Step.FINISH;
                    return Status.BUSY;
                }
                if (r == Fetch.Result.READY) {
                    // 附魔之瓶已取够 → 进入「抛瓶修补」阶段（先兜底还回借来的潜影盒）
                    perItemReturnPending = true;
                    pendingNextStep = Step.REPAIR;
                    return Status.BUSY;
                }
                return Status.BUSY; // 取物进行中/刚切换步骤：本帧只推进，下帧继续；勿漏否则掉到末尾 DONE 误判完成
            }
            case REPAIR -> {
                // 修补阶段：抛附魔之瓶修装备。repairTick 完成时内部置 step=FINISH，
                // 下一 tick 走 FINISH→DONE；若中途 STOP（附魔之瓶耗尽等）则上抛停止。
                // 之前此处缺失该分支，step 进入 REPAIR 后永远命中 default 的 return BUSY 卡死。
                Status s = repairTick();
                if (s == Status.STOP) {
                    return Status.STOP;
                }
                // s == BUSY（含修补完成已内部切到 FINISH）：本帧返回 BUSY，下帧继续，绝不掉到末尾 DONE 误判完成。
                return Status.BUSY;
            }
            case DROP -> {
                // 按用户要求：先跑远丢弃、腾出背包空位，之后才能从末影箱内的潜影盒取物。
                // 本步骤只负责实际丢弃（废弃物落在放置点之外，不干扰末影箱/潜影盒）；
                // 放置末影箱与取物延后到 PACK 阶段（丢弃完成、回来后）才发生。
                // 位置移动（跑远→丢弃→返回）由上层 AutoVaultRunner 编排；丢弃完成后由上层
                // advanceToPack() 把 step 推进到 PACK（确认身上仅剩白名单物品后回来装盒取物）。
                Status s = discardTick(client);
                if (s == Status.DONE || s == Status.STOP) {
                    // 不在此自动进 PACK：等上层 SUPPLY_DROP 子流程跑远丢完、确认白名单后调用 advanceToPack()。
                }
                return Status.BUSY;
            }
            case PACK -> {
                // 丢弃已完成、回来后：放置末影箱 → 从末影箱内的潜影盒取物装盒打包战利品。
                Status s = packTick();
                if (s == Status.STOP) {
                    return Status.STOP; // 真正取空盒/装盒失败：上抛停止
                }
                if (s == Status.BUSY) {
                    return Status.BUSY;
                }
                // s == DONE：装盒完成 → 进入「取钥匙/烟花」步骤（之后才是修补补给）。
                step = Step.KEY_FETCH;
                return Status.BUSY; // 本帧只切换步骤，下帧进入 KEY_FETCH 真正取物；切勿漏 return 否则掉到末尾 DONE 误判完成
            }
            case FINISH -> {
                // 最终兜底：把背包里仍遗留的「所有潜影盒」全量还回末影箱，并把放置在世界的末影箱挖回背包。
                // 逻辑抽到 finishStashStep()（与对外 stashRemainingShulkers 共用），避免重复与漂移。
                Status fs = finishStashStep();
                if (fs == Status.STOP) return Status.STOP;
                if (fs == Status.BUSY) return Status.BUSY;
                // fs == DONE：无待归还/已归还完毕 → 落入下方「清扫遗留潜影盒」兜底。
            }
        }   // switch 结束
        // —— 最终兜底清扫：补给「这一切」结束后，扫描周围地面是否还有遗落潜影盒
        //    （含全部 17 种染色版 + 未染色），有则逐一挖回背包。哪怕前面 PACK/FETCH 各环漏了，
        //    这里也能把世界里的盒收回来，绝不把玩家的盒丢在地图上（用户要求）。
        if (shulkerSweepMining || shulkerSweepAccess != null) {
            shulkerSweepAccess.tick();
            if (shulkerSweepAccess.isFail()) {
                chat("§e[fuyi] 清扫遗留潜影盒失败（" + shulkerSweepAccess.failMessage()
                        + "），继续处理其余。");
                shulkerSweepMining = false;
                shulkerSweepAccess = null;
                shulkerSweepTries++;
            } else if (shulkerSweepAccess.isDone()) {
                shulkerSweepMining = false;
                shulkerSweepAccess = null;
                shulkerSweepTries++;
                chat("§a[fuyi] 已挖回一个遗落潜影盒（累计第 " + shulkerSweepTries + " 个）。");
            }
            return Status.BUSY; // 继续找下一个 / 等本次挖完
        }
        BlockPos leftover = sweepFindShulker(SHULKER_SWEEP_RADIUS);
        if (leftover != null && shulkerSweepTries < SHULKER_SWEEP_MAX) {
            shulkerSweepAccess = new ContainerAccess(client);
            shulkerSweepAccess.beginBreakAt(leftover);
            shulkerSweepMining = true;
            return Status.BUSY;
        }
        if (leftover != null) {
            chat("§c[fuyi] 多次尝试仍无法收回遗落在世界的潜影盒，跳过（请手动拾取）。");
        }
        return Status.DONE;
    }

    /**
     * 单独跑「分批次丢弃废弃物品」步骤（在补给阶段「离开放置点」后由上层调用，使废弃物落在放置点之外，
     * 不会干扰末影箱/潜影盒的放置）。返回 BUSY=进行中 / DONE=丢弃完毕 / STOP=出错（极少，如无法手持等）。
     */
    public Status discardTick(Minecraft client) {
        this.client = client;
        this.player = client.player;
        if (player == null) {
            return Status.STOP;
        }
        if (dropQueue.isEmpty()) {
            buildDropQueue(); // 收集待丢槽位（已排除 baseline 起点物品）
        }
        if (dropCooldown > 0) {
            dropCooldown--;
            return Status.BUSY; // 批次冷却中
        }
        int n = 0;
        while (n < DROP_BATCH && !dropQueue.isEmpty()) {
            int slot = dropQueue.remove(0);
            ItemStack d = player.getInventory().getItem(slot);
            // 重新校验（丢弃过程中背包可能被改动），避免误丢不该丢的物品
            if (!d.isEmpty() && isDiscard(d)) {
                // 用 GUI 交易式 THROW（button=1 丢整组）：服务端当作正常库存事务处理，Grim 下安全；
                // 而非 player.dropItem（直接发 PlayerActionC2SPacket，易被反作弊判异常）。
                // 此步骤在地面执行（无容器开屏），故玩家屏幕 handler 即 playerScreenHandler，槽位映射用 SlotUtil.screenSlot。
                client.gameMode.handleContainerInput(player.inventoryMenu.containerId,
                        SlotUtil.screenSlot(slot), 1, ContainerInput.THROW, player);
                n++;
            }
        }
        if (n > 0) {
            dropCooldown = DROP_COOLDOWN;
            chat("§e[fuyi] 已丢弃 " + n + " 组不需要的物品（分批次丢弃中）。");
        }
        if (dropQueue.isEmpty()) {
            return Status.DONE; // 全部丢完
        }
        return Status.BUSY;
    }

    // ------------------------------------------------------------------ repair
    /**
     * 修补阶段：
     *  - 穿戴的鞘翅/胸甲（有经验修补且受损）→ 直接丢附魔之瓶，经验修补自动修「正在穿戴」的装备；
     *  - 背包里的剑/镐/铲（有经验修补且受损）→ 先换到副手（穿戴生效），再丢瓶，修满后换回原槽；
     *    这正是旧逻辑「不断丢瓶却修不到工具」的根因：工具只在背包、不在手持/穿戴，经验修补无法定位它。
     *  - 胸甲满耐久时自动换上鞘翅（套用 ElytraFlight 的胸甲槽 SWAP），便于飞行与修鞘翅。
     * 全部修满（或无待修）→ FINISH 收尾。
     */
    private Status repairTick() {
        LocalPlayer p = this.player;
        // 已把工具换到副手：等它修满再换回原背包槽。
        if (repairOffhand) {
            ItemStack off = p.getItemBySlot(EquipmentSlot.OFFHAND);
            if (off.getDamageValue() == 0 || !hasMending(off)) {
                SlotUtil.swapToOffhand(client, p, repairSlot); // 换回原槽
                repairOffhand = false;
                repairSlot = -1;
            } else {
                Status t = throwBottle();
                if (t == Status.STOP) {
                    return Status.STOP;
                }
            }
            return Status.BUSY;
        }
        // 胸甲满耐久 → 自动换上鞘翅（用户要求：胸甲满耐久自动切换鞘翅）
        ensureChestForRepair(p);
        // 1) 胸甲槽穿戴的鞘翅/胸甲（有经验修补且受损）→ 穿戴即生效，直接丢瓶
        ItemStack chest = p.getItemBySlot(EquipmentSlot.CHEST);
        if ((chest.is(Items.ELYTRA) || chest.is(ItemTags.CHEST_ARMOR))
                && hasMending(chest) && chest.getDamageValue() > 0) {
            Status t = throwBottle();
            if (t == Status.STOP) {
                return Status.STOP;
            }
            return Status.BUSY;
        }
        // 2) 背包里的剑/镐/铲（有经验修补且受损）→ 换到副手再丢瓶
        int tool = findDamagedMendingTool(p);
        if (tool >= 0) {
            SlotUtil.swapToOffhand(client, p, tool);
            repairOffhand = true;
            repairSlot = tool;
            return Status.BUSY;
        }
        // 无待修目标：收尾（先把主手物品栏恢复原样）
        if (repairSaved && savedMainItem != null) {
            SlotUtil.ensureHolding(client, p, savedMainItem);
        }
        repairSaved = false;
        savedMainItem = null;
        chat("§a[fuyi] 装备均已修复（或无需修复），完成补给收尾。");
        step = Step.FINISH;
        return Status.BUSY;
    }

    /** 胸甲满耐久且有鞘翅时，换上鞘翅（套用男中音/ElytraFlight 的胸甲槽 SWAP）。 */
    private void ensureChestForRepair(LocalPlayer p) {
        ItemStack chest = p.getItemBySlot(EquipmentSlot.CHEST);
        if (chest.is(ItemTags.CHEST_ARMOR) && chest.getDamageValue() == 0 && hasMending(chest)) {
            int ely = findItem(p, Items.ELYTRA);
            if (ely >= 0) {
                ElytraFlight.swapToChestSlot(client, ely);
            }
        }
    }

    /** 背包(0..35)里第一把「有经验修补且受损」的剑/镐/铲槽位；找不到返回 -1。 */
    private int findDamagedMendingTool(LocalPlayer p) {
        var inv = p.getInventory();
        for (int i = 0; i <= 35; i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(ItemTags.SWORDS) || s.is(ItemTags.SHOVELS) || s.is(ItemTags.PICKAXES)) {
                if (hasMending(s) && s.getDamageValue() > 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private int findItem(LocalPlayer p, Item item) {
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).is(item)) {
                return i;
            }
        }
        return -1;
    }

    /** 抛附魔之瓶修装备：瓶在主手、待修目标在副手或穿戴；经验修补自动修「正在使用」的装备。 */
    private Status throwBottle() {
        LocalPlayer p = this.player;
        if (p.getInventory().countItem(Items.EXPERIENCE_BOTTLE) == 0) {
            // 需要更多瓶子 —— 让 fetch 状态机从末影箱取
            if (repairFetch.finished()) {
                repairFetch.reset();
            }
            Fetch.Result r = repairFetch.tick(client, p, Items.EXPERIENCE_BOTTLE, REPAIR_BATCH);
            if (r == Fetch.Result.STOP) {
                // 末影箱内也无附魔之瓶：不再硬停整个补给，跳过修补直接进入收尾（其余补给已完成）。
                chat("§e[fuyi] 附魔之瓶耗尽且无法补充，跳过装备修补（其余补给已完成）。");
                step = Step.FINISH;
                return Status.DONE;
            }
            return Status.BUSY;
        }
        if (throwCooldown > 0) {
            throwCooldown--;
            return Status.BUSY;
        }
        throwCooldown = 4;
        // 首次修补前记录主手原有物品，结束后还原。
        if (!repairSaved) {
            savedMainItem = p.getMainHandItem().getItem();
            repairSaved = true;
        }
        // 确保附魔之瓶在主手（待修工具已在副手、鞘翅/胸甲在胸甲槽，均穿戴生效）。
        if (!p.getMainHandItem().is(Items.EXPERIENCE_BOTTLE)) {
            if (!SlotUtil.ensureHolding(client, p, Items.EXPERIENCE_BOTTLE)) {
                chat("§c[fuyi] 无法将附魔之瓶换到主手，停止流程。");
                lastFailMessage = "无法将附魔之瓶换到主手";
                return Status.STOP;
            }
        }
        // 低头朝地面扔出瓶子：瓶子落在脚边，经验球就近被吸收，修补穿戴/手持的装备（如鞘翅、副手工具）。
        p.setXRot(90f);
        client.gameMode.useItem(p, InteractionHand.MAIN_HAND);
        return Status.BUSY;
    }

    // ------------------------------------------------------------------ packing
    private Status packTick() {
        // 收尾完成且身上已无待打包战利品 → 整个打包流程结束，进入下一步补给（取钥匙/烟花）。
        // 仅在「已做过打包决策」且当前没有任何打包动作进行时结束，避免刚进入 PACK（战利品仍在背包、
        // 尚未开始装盒）就被误判为已完成。
        if (packDecided && !packActive && !packFindActive && !packReturnActive && !packBreakActive) {
            if (packSkipped || !hasLootInBackpack(player)) {
                return Status.DONE;
            }
        }
        // 「是否打包」只做一次判定：在 PACK 步骤开始、战利品仍在背包时根据是否含关键物资决定。
        // 一旦决定开始打包，绝不再重复判定——否则装盒后关键物资被装进盒内，hasAnyPackRequire 会误判为
        // false，重发"跳过打包"提示并把已装盒的盒遗留在背包（用户反馈的根因）。
        if (!packDecided) {
            packDecided = true;
            if (!hasAnyPackRequire(player)) {
                packSkipped = true;
                chat("§e[fuyi] 未发现关键补给物资（附魔金苹果/附魔书/绿宝石块/钻石/钻石块/沉重核心，至少需其一），跳过装盒打包，战利品留在背包。");
                // 末影箱保持常驻（不挖）：后续 KEY_FETCH..REPAIR_FETCH 仍需复用它取物，最后由 FINISH 统一挖回。
                return Status.BUSY;
            }
        }
        if (packActive) {
            packAccess.tick();
            if (packAccess.isFail()) {
                chat("§c[fuyi] 打包失败：" + packAccess.failMessage());
                lastFailMessage = packAccess.failMessage();
                return Status.STOP;
            }
            if (packAccess.isDone()) {
                packActive = false;
                if (!hasLootInBackpack(player)) {
                    // 战利品已全部装盒：把背包里装满战利品的潜影盒放回末影箱收尾。
                    // 对齐 RustElytraClient：取物/装盒后盒须还回末影箱，否则盒会一直留在背包。
                    if (placedEnderChest == null) {
                        lastFailMessage = "未记录已放置的末影箱位置，无法放回潜影盒";
                        return Status.STOP;
                    }
                    packReturnActive = true;
                packReturnAccess = new ContainerAccess(client);
                packReturnAccess.openAt(placedEnderChest,
                        (Predicate<ItemStack>) s -> isShulkerBox(s),
                        (Operator) (handler, cur) -> scanReturnAllShulkers(handler, cur), "末影箱", true);
                }
                // 还有战利品未装完：留到下一 tick，由下方 findActivePackBox / findEmptyBackpackShulker
                // / packFindActive 决定复用背包里的盒、或去末影箱取可复用盒/空盒继续装（绝不提前还盒）。
                return Status.BUSY;
            }
            return Status.BUSY;
        }
        if (packBreakActive) {
            // 打包收尾：破坏仍放置在世界上的末影箱（keepPlaced 模式未破坏）并收回背包。
            packBreakAccess.tick();
            if (packBreakAccess.isFail()) {
                chat("§c[fuyi] 收回末影箱失败：" + packBreakAccess.failMessage());
                lastFailMessage = packBreakAccess.failMessage();
                return Status.STOP;
            }
            if (packBreakAccess.isDone()) {
                packBreakActive = false;
                if (placedEnderChest != null) {
                    placedEnderChest = null; // 已收回，避免 FINISH 兜底重复挖
                    chat("§a[fuyi] 末影箱已收回背包。");
                }
                // 点2：收尾扫尾——检查世界上是否还有「未被收回的潜影盒」方块（打包/取盒过程可能遗落），
                // 若有则交给男中音 #mine（beginBreakAt 已支持按方块识别潜影盒）挖掉并捡回，绝不遗留。
                BlockPos left = findLeftoverShulkerBlock();
                if (left != null && packShulkerSweepTries < 8) {
                    packShulkerSweepTries++;
                    packBreakAccess = new ContainerAccess(client);
                    packBreakAccess.beginBreakAt(left);
                    packBreakActive = true;
                    chat("§e[fuyi] 发现遗落在世界的潜影盒（第 " + packShulkerSweepTries
                            + " 次），已交给男中音 #mine 挖回。");
                    return Status.BUSY;
                }
                if (left != null) {
                    chat("§c[fuyi] 多次尝试仍无法收回遗落在世界的潜影盒，跳过（请手动拾取）。");
                }
                // 收尾完成 → 返回 DONE，由上层 case PACK 推进到 KEY_FETCH（取钥匙/烟花/修补补给）。
                return Status.DONE;
            }
            return Status.BUSY;
        }
        if (packReturnActive) {
            packReturnAccess.tick();
            if (packReturnAccess.isFail()) {
                chat("§c[fuyi] 放回潜影盒失败：" + packReturnAccess.failMessage());
                lastFailMessage = packReturnAccess.failMessage();
                return Status.STOP;
            }
            if (packReturnAccess.isDone()) {
                packReturnActive = false;
                chat("§a[fuyi] 潜影盒已放回末影箱。");
                // 末影箱保持常驻（keepPlaced）：后续 KEY_FETCH..REPAIR_FETCH 复用同一个末影箱取物，
                // 不再每次放回都挖掉重放（低效且增加风险）；最后由 FINISH 阶段统一挖回并走回捡掉落物。
                return Status.DONE;
            }
            return Status.BUSY;
        }
        if (packFindActive) {
            packFindAccess.tick();
            if (packFindFailed) {
                // scanPackFindBox 明确判定「背包无空位 / 末影箱无可复用且无可空盒」：无法装盒，
                // 跳过装盒（战利品留在背包、不丢弃），继续后续取钥匙/烟花/修补，避免一盒缺失就报废整轮补给。
                packSkipped = true;
                chat("§e[fuyi] 末影箱内无可用空潜影盒，跳过装盒打包（战利品留在背包，继续取钥匙/烟花/修补）。");
                return Status.DONE;
            }
            if (packFindAccess.isFail()) {
                chat("§c[fuyi] 无法从末影箱取出空潜影盒：" + packFindAccess.failMessage());
                lastFailMessage = packFindAccess.failMessage();
                return Status.STOP;
            }
            if (packFindAccess.isDone()) {
                packFindActive = false;
                // The empty shulker is now in the backpack; fall through to open it.
            } else {
                return Status.BUSY;
            }
        }
        // ★ 改动5：打包盒严格放在「末影箱 3×3 范围内」（水平 ±1），所有盒聚成 3×3 簇，不散落 ±3。
        //   以已放置的末影箱方块为搜索中心、并排除末影箱自身；末影箱未记录时退化为以玩家为中心。
        BlockPos packAdj = (placedEnderChest != null)
                ? ContainerAccess.findSupportStrict3x3(client, player, placedEnderChest, placedEnderChest)
                : ContainerAccess.findSupportStrict3x3(client, player);
        // 装盒循环守卫：反复进入「放盒→开盒→装盒→挖回」却始终装不完（背包仍有战利品）即静默死循环，
        // 直接 STOP 并打印真相，避免卡死 18 秒无任何提示（2026-08-18 修复）。
        if (packCycles > PACK_CYCLE_MAX && hasLootInBackpack(player)) {
            lastFailMessage = "装盒打包循环超过 " + PACK_CYCLE_MAX + " 次仍未完成（战利品始终装不进潜影盒，"
                    + "可能末影箱内无空盒/盒已满/某些物品无法装盒），已停止以免死循环";
            chat("§c[fuyi] " + lastFailMessage);
            return Status.STOP;
        }
        // 优先复用「已装入战利品且尚未装满」的潜影盒（背包里），而不是每次都去末影箱拿新空盒。
        // 这样同一盒子会一直被复用，直到装满为止；装满后 hasLootInBackpack 仍为真，下一轮会落入下方取新盒分支。
        int reuse = findActivePackBox(player);
        if (reuse >= 0) {
            packAccess = new ContainerAccess(client);
            final int reuseSlot = reuse;
            packAccess.begin(
                    (Predicate<ItemStack>) s -> isShulkerBox(s) && s == player.getInventory().getItem(reuseSlot),
                    (Operator) (handler, cur) -> scanPack(handler, cur), "已用潜影盒", false, false, packAdj);
            packActive = true;
            packCycles++;
            packCursor = -1;
            return Status.BUSY;
        }
        int slot = findEmptyBackpackShulker(player);
        if (slot < 0) {
            // No empty shulker in backpack — open the ALREADY-PLACED ender chest (placed in PLACE step)
            // and pull an empty shulker out of it.
            if (!packFindActive) {
                if (placedEnderChest == null) {
                    lastFailMessage = "未记录已放置的末影箱位置，无法打开取空潜影盒";
                    return Status.STOP;
                }
                packFindAccess = new ContainerAccess(client);
                packFindAccess.openAt(placedEnderChest,
                        (Predicate<ItemStack>) s -> isShulkerBox(s),
                        (Operator) (handler, cur) -> scanPackFindBox(handler, cur), "末影箱", true);
                packFindActive = true;
                packCursor = -1;
                packFindFailed = false;
                packAnyFound = false;
            }
            return Status.BUSY;
        }
        // Open the empty shulker we found and pack loot into it.
        packAccess = new ContainerAccess(client);
        packAccess.begin(
                (Predicate<ItemStack>) s -> isShulkerBox(s) && isEmptyShulker(s),
                (Operator) (handler, cur) -> scanPack(handler, cur), "空潜影盒", false, false, packAdj);
        packActive = true;
        packCycles++;
        packCursor = -1;
        return Status.BUSY;
    }

    /**
     * 从末影箱取「用于装盒的潜影盒」，按账号（fuyi/lootbox.json）优先复用【指定战利品盒】：
     *   第一遍：优先取盒内含 PACK_BOX_MARKERS 标记物的「指定战利品盒」（跨 run 复用同一盒，避免每趟另开新空盒），
     *           仅取未装满的（装满了则留给第二遍取空盒）。标记物本身即战利品，装盒时自然注入盒内。
     *   第二遍：没有指定盒（或都已装满）才取【空】潜影盒；首次（或之前的指定盒已不在）将该空盒记为指定盒。
     *   若两遍都没有可取盒：提示「既无指定盒也无空盒」，置 packFindFailed。
     * 屏幕刚打开、handler 同步后，同一次调用内连发完所有搬运；背包无空位则中途置 packFindFailed。
     */
    private boolean scanPackFindBox(AbstractContainerMenu handler, OpCursor cur) {
        // 末影箱内容尚未同步（0..26 全空）时等待，避免基于空 handler 误判「无盒」。
        if (!containerSynced(handler)) {
            if (++packSyncWait > 60) {
                // 同步超时（末影箱大概率为空 / 始终未同步）：明确判定「无可用盒」，置失败标志，
                // 交由上层干净停止/跳过，杜绝「静默返回 true → packFindActive 反复重开」死循环（2026-08-18 修复）。
                chat("§c[fuyi] 末影箱界面同步超时（可能为空箱），无法取出空潜影盒用于装盒打包。");
                packFindFailed = true;
                return true;
            }
            return false;
        }
        packSyncWait = 0;
        boolean hadDesignated = LootBoxStore.hasDesignated(client);
        if (cur.sub == 0) {
            // 第一遍：优先取指定战利品盒（含标记物、未装满），逐个搬出（保留原语义：取出所有指定盒）。
            for (int i = cur.idx; i < 27; i++) {
                ItemStack s = handler.getSlot(i).getItem();
                if (isShulkerBox(s) && shulkerContainsPackMarker(s) && !isFullShulker(s)) {
                    int dst = firstEmptySlot(handler, 27, 62);
                    if (dst < 0) {
                        chat("§c[fuyi] 无法继续取出指定战利品盒：玩家背包无空位（丢弃阶段可能未腾出足够空间）");
                        packFindFailed = true;
                        return true;
                    }
                    move3(client, player, handler, i, dst);
                    packAnyFound = true;
                    cur.idx = i + 1;
                    return true; // 只取一只指定战利品盒即完成（用户要求一次一只盒打包），第二遍会统一提示
                }
            }
            cur.sub = 1; cur.idx = 0; return false; // 第一遍扫完，进入第二遍
        } else {
            // 第二遍：仅当无任何指定盒时取一个空盒，并标记为新的指定盒。
            if (packAnyFound) {
                chat("§a[fuyi] 已取出指定战利品盒（按账号已标记于 fuyi/lootbox.json），继续装盒。");
                return true;
            }
            for (int i = cur.idx; i < 27; i++) {
                ItemStack s = handler.getSlot(i).getItem();
                if (isShulkerBox(s) && isEmptyShulker(s)) {
                    int dst = firstEmptySlot(handler, 27, 62);
                    if (dst < 0) {
                        chat("§c[fuyi] 无法继续取出空潜影盒：玩家背包无空位（丢弃阶段可能未腾出足够空间）");
                        packFindFailed = true;
                        return true;
                    }
                    move3(client, player, handler, i, dst);
                    packAnyFound = true;
                    LootBoxStore.markDesignated(client, "PACK_BOX_MARKERS");
                    if (hadDesignated) {
                        chat("§e[fuyi] 之前的指定盒已不在末影箱内，使用此空盒作为新的指定战利品盒（已更新 fuyi/lootbox.json）。");
                    } else {
                        chat("§a[fuyi] 未发现指定战利品盒，已使用空盒并标记为新的指定战利品盒（按账号记录于 fuyi/lootbox.json）。");
                    }
                    return true; // 取到一个空盒即完成
                }
            }
            if (!packAnyFound) {
                chat("§c[fuyi] 末影箱内既无指定战利品盒、也无空潜影盒，无法打包战利品（请确保末影箱里放有空盒用于装战利品）"
                        + (hadDesignated ? "（之前标记的指定盒已不在末影箱内）" : ""));
                packFindFailed = true;
            }
            return true;
        }
    }

    /** 把玩家背包（27..62）中的战利品装进潜影盒（0..26）。先 mergeItemInInv 合并背包同类腾空位，
     *  再把战利品槽 → 盒内「同物未满槽（优先）或空槽」搬完（同一次 operate 调用内连发，绝不跨 tick）。
     *  优先合并到盒内已有的同物槽，确保同一物品尽量集中到一格，而不是散落多个格子（用户反馈的「没合并到一格」）。 */
    private boolean scanPack(AbstractContainerMenu handler, OpCursor cur) {
        // 阶段 A：逐个 LOOT target 合并玩家背包同类腾空位（每个 target 一次调用，降低单 tick 发包）。
        if (cur.sub < LOOT.size()) {
            java.util.List<Item> lootList = new java.util.ArrayList<>(LOOT);
            mergeItemInInv(client, player, handler, lootList.get(cur.sub));
            cur.sub++;
            return false; // 让出本 tick，下 tick 再合并下一个 target
        }
        // 阶段 B：装盒，每次只搬一个战利品槽（一个 move3），逐个来、降速。
        // 盒（0..26）此刻应为空（空盒刚打开），无需等同步闸门；只往空槽搬，未同步也无害。
        java.util.List<Integer> emptyBox = collectEmptySlots(handler, 0, 26);
        for (int i = cur.idx; i <= 62; i++) {
            ItemStack s = handler.getSlot(i).getItem();
            if (i >= 27 && !s.isEmpty() && LOOT.contains(s.getItem())) {
                // 优先合并到盒内已有的同物（未满）槽；没有才用空槽。这样同类物品最终集中到尽量少的格子。
                int dst = findMergeSlot(handler, 0, 26, s.getItem());
                if (dst < 0) {
                    if (emptyBox.isEmpty()) return true; // 盒满了，剩下的战利品留在背包（外层会再开一个空盒）
                    dst = emptyBox.remove(0);
                }
                move3(client, player, handler, i, dst);
                cur.idx = i + 1;
                return false; // 只搬一个，下次续
            }
        }
        return true;
    }

    /** 在 handler [min,max] 内找一个「同物且未满」的槽（用于装盒时把同类物品合并到同一格）。无则 -1。 */
    private static int findMergeSlot(AbstractContainerMenu h, int min, int max, Item item) {
        for (int i = min; i <= max; i++) {
            ItemStack st = h.getSlot(i).getItem();
            if (!st.isEmpty() && st.is(item) && st.getCount() < st.getMaxStackSize()) {
                return i;
            }
        }
        return -1;
    }

    /** 装盒完成后，把背包（27..62）里「所有」潜影盒搬回末影箱空槽（0..26）。
     *  对齐 RustElytraClient（1076-1078：取物/装盒后盒须还回末影箱），否则盒会一直留在背包。
     *  屏幕刚打开、handler 同步后，同一次 operate 调用内连发完所有三段式 PICKUP（绝不跨 tick）。 */
    private boolean scanReturnAllShulkers(AbstractContainerMenu handler, OpCursor cur) {
        // ★ 修复「还盒场景 containerSynced 永远 false → 40 tick 屏超时 (2.0.86)」：
        //   containerSynced 要求「末影箱 0..26 任一槽非空」才视为同步，但「还盒」场景末影箱本身
        //   就是空的（我们要往里放）→ 永远 false → packSyncWait 涨到 60 → 期间 doActive 早 40 tick
        //   就强关屏 → 一次搬运都没发生 → 末影箱仍在 → 后续 BREAK 阶段被误判完成（doMine 修复后
        //   兜底手动挖掘仍能挖回，但开屏超时会导致 placedEnderChest 误置空 + placed 丢失）。
        //   还盒场景的「同步」只需「handler 已从 playerScreenHandler 切到容器界面」即可开始搬运——
        //   doOpen 已确保进入 ACTIVE 时 handler 是 GenericContainerScreenHandler / ShulkerBoxScreenHandler。
        if (handler == null
                || handler == client.player.inventoryMenu
                || handler.containerId == 0) {
            if (++packSyncWait > 60) return true; // 极端：handler 一直没切到容器界面，按老逻辑兜底
            return false;
        }
        packSyncWait = 0;
        // ★ 清掉上一轮遗留、且不是潜影盒的光标物品，避免干扰下方 move3：光标非空时 move3 的
        //   PICKUP 语义错乱，导致潜影盒搬不进末影箱、且 finishStashStep 扫不到光标上的盒（真根因）。
        if (!handler.getCarried().isEmpty() && !isShulkerBox(handler.getCarried())) {
            int back = firstEmptySlot(handler, 27, 62);
            if (back >= 0) {
                client.gameMode.handleContainerInput(handler.containerId, back, 0, ContainerInput.PICKUP, player);
                return false;
            }
        }
        // ★ 真根因修复(2.0.87)：源只扫「背包(27..62)」，末影箱(0..26)只当目的地。
        //   旧逻辑从 cur.idx(=0) 扫到 62，把「末影箱里已有的盒(0..26)」也当源搬到另一末影箱空槽
        //   → 每 tick 把一个箱里盒挪到新空格、新格仍在 0..26、下轮又被当源再搬 → 箱内盒在格间无限互搬
        //   （用户实测：开箱后箱内盒被反复拿上光标又放回），cur.idx 永远到不了 27，backpack 里真要还的
        //   盒纹丝不动。故源区间强制从 27 起，箱里已有的盒一律不动。
        for (int i = Math.max(cur.idx, 27); i <= 62; i++) {
            ItemStack s = handler.getSlot(i).getItem();
            if (isShulkerBox(s)) {
                int dst = firstEmptySlot(handler, 0, 26);
                if (dst < 0) {
                    chat("§c[fuyi] 末影箱已满，无法放回所有潜影盒（其余留在背包）");
                    return true;
                }
                move3(client, player, handler, i, dst);
                cur.idx = i + 1;
                return false; // 只搬一个盒，下次续
            }
        }
        // ★ 处理残留在光标上的潜影盒（装盒/取物阶段 move3 序列可能遗留）：直接放下到末影箱空槽。
        if (isShulkerBox(handler.getCarried())) {
            int dst = firstEmptySlot(handler, 0, 26);
            if (dst >= 0) {
                client.gameMode.handleContainerInput(handler.containerId, dst, 0, ContainerInput.PICKUP, player);
                return false; // 放下后继续检查，避免漏放
            }
        }
        return true;
    }

    /** 收集 handler [min,max] 内为空的屏幕槽（仅在屏幕刚打开、状态准确时调用一次）。 */
    private static java.util.List<Integer> collectEmptySlots(AbstractContainerMenu h, int min, int max) {
        java.util.List<Integer> out = new ArrayList<>();
        for (int i = min; i <= max; i++) {
            if (h.getSlot(i).getItem().isEmpty()) out.add(i);
        }
        return out;
    }

    /** 取 handler [min,max] 内第一个为空屏幕槽；无则 -1。 */
    private static int firstEmptySlot(AbstractContainerMenu h, int min, int max) {
        for (int i = min; i <= max; i++) {
            if (h.getSlot(i).getItem().isEmpty()) return i;
        }
        return -1;
    }

    /** 容器（0..26）是否已从服务端同步：任一槽非空即认为已同步。对齐 RustElytraClient 的
     *  ContainerScreenChecker.anyNonEmpty——屏幕刚打开时内容可能滞后 1~2 tick，须等同步再搬运，
     *  否则会基于空 handler 建空计划、什么都没拿就关屏（表现即"盒里还有却不拿/报不足"）。 */
    private static boolean containerSynced(AbstractContainerMenu h) {
        for (int i = 0; i < 27; i++) {
            if (!h.getSlot(i).getItem().isEmpty()) return true;
        }
        return false;
    }

    /** 三段式 PICKUP（对齐 RustElytraClient 的 PutOutSupply）：从 src 拿起 → 放到 dst（真实空槽，
     *  合并/交换由服务端按权威状态处理）→ 若 src 残留则拿回。dst 必须是真实空槽，避免 Grim 吞 QUICK_MOVE 与跨 tick 缓存 bug。 */
    private static void move3(Minecraft client, LocalPlayer p, AbstractContainerMenu h, int src, int dst) {
        client.gameMode.handleContainerInput(h.containerId, src, 0, ContainerInput.PICKUP, p);
        client.gameMode.handleContainerInput(h.containerId, dst, 0, ContainerInput.PICKUP, p);
        client.gameMode.handleContainerInput(h.containerId, src, 0, ContainerInput.PICKUP, p);
    }

    /**
     * 从盒子槽 src（含 before≥need 个物品）精确拿出 need 个到玩家空槽 dst，盒内仅剩 (before-need) 个：
     *   1) PICKUP src      → 光标=before，盒 src 空
     *   2) PICKUP dst      → dst=before，光标空（整组搬入玩家）
     *   3) PICKUP dst      → 光标=before，dst 空（整组拿回光标）
     *   4) 右键盒 src ×excess → 光标每点回 1 个到盒 src，excess 次后盒 src=excess、光标=need
     *   5) PICKUP dst      → dst=need，光标空（完成）
     * 用于「只补足所需数量、多的不取」——避免一次性把盒内物品全搬空（用户反馈：烟花火箭应只补到三组）。
     */
    private static void extractExact(Minecraft client, LocalPlayer p, AbstractContainerMenu h, int src, int dst, int need) {
        if (need <= 0) return;
        int before = h.getSlot(src).getItem().getCount();
        if (before <= need) {
            move3(client, p, h, src, dst); // 整组都需拿走，直接三段式
            return;
        }
        int excess = before - need; // >0，需留回盒内
        client.gameMode.handleContainerInput(h.containerId, src, 0, ContainerInput.PICKUP, p); // 光标=before
        client.gameMode.handleContainerInput(h.containerId, dst, 0, ContainerInput.PICKUP, p); // dst=before
        client.gameMode.handleContainerInput(h.containerId, dst, 0, ContainerInput.PICKUP, p); // 光标=before，dst 空
        for (int k = 0; k < excess; k++) {
            client.gameMode.handleContainerInput(h.containerId, src, 1, ContainerInput.PICKUP, p); // 右键每次回 1 个到盒 src
        }
        client.gameMode.handleContainerInput(h.containerId, dst, 0, ContainerInput.PICKUP, p); // dst=need，完成
    }

    /** 对齐 RustElytraClient.mergeItemInInv：把玩家背包（27..62）同类物品合并，腾出空槽。
     *  顺序扫描找可合并对（不排序、不重排槽位——用户明确要求放回盒时直接放进去、不要重新排序）。
     *  本 tick 内 handler 是滞后状态，加硬上限防意外死循环。 */
    private static void mergeItemInInv(Minecraft client, LocalPlayer p, AbstractContainerMenu handler, Item target) {
        int guard = 0;
        while (guard++ < 64) {
            int a = -1, b = -1;
            for (int i = 27; i < 63; i++) {
                ItemStack si = handler.getSlot(i).getItem();
                if (si.isEmpty() || si.getCount() >= si.getMaxStackSize() || !si.is(target)) continue;
                for (int j = i + 1; j < 63; j++) {
                    ItemStack sj = handler.getSlot(j).getItem();
                    if (sj.isEmpty() || !sj.is(target)) continue;
                    a = i; b = j; break;
                }
                if (a >= 0) break;
            }
            if (a < 0) break; // 没有可合并的同类对，无法腾出空槽
            client.gameMode.handleContainerInput(handler.containerId, a, 0, ContainerInput.PICKUP, p);
            client.gameMode.handleContainerInput(handler.containerId, a, 0, ContainerInput.PICKUP_ALL, p);
            client.gameMode.handleContainerInput(handler.containerId, a, 0, ContainerInput.PICKUP, p);
        }
    }

    private int findEmptyBackpackShulker(LocalPlayer p) {
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (isShulkerBox(s) && isEmptyShulker(s)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 把背包里仍遗留的「所有潜影盒」全量还回末影箱，并把放置在世界的末影箱挖回背包。
     * 由 FINISH 阶段与对外 stashRemainingShulkers 共用：保证补给结束后潜影盒全部归位（用户要求）。
     * 返回 BUSY=进行中 / DONE=无待归还或已归还完毕 / STOP=出错（如无末影箱可取用）。
     */
    private Status finishStashStep() {
        this.client = client;
        this.player = client.player;
        if (player == null) return Status.STOP;
        // ★ 2.0.103：收尾前先扫描世界上遗留的潜影盒（取物界面被 40tick/100tick 强关屏而没走 BREAK→RECOVER 挖回，
        //   会留在世界上）。必须先把世界盒挖回背包，否则下面的 needReturn 只查背包/光标（世界盒查不到）→
        //   直接挖末影箱会把世界盒孤儿化（用户实测：先挖末影箱、没先挖食物潜影盒、再报无箱可还停止）。
        if (!finishWorldShulkerActive && !finishReturnActive && !finishBreakActive) {
            BlockPos worldShulker = ContainerAccess.findPlacedShulkerNear(client, player, 16);
            if (worldShulker != null) {
                finishAccess = new ContainerAccess(client);
                finishAccess.beginBreakAt(worldShulker, false, 12);
                finishWorldShulkerActive = true;
                chat("§e[fuyi] 收尾发现世界上遗留潜影盒，先挖回背包：" + worldShulker.toShortString());
                return Status.BUSY;
            }
        }
        if (finishWorldShulkerActive) {
            finishAccess.tick();
            if (finishAccess.isFail()) {
                chat("§c[fuyi] 挖回世界遗留潜影盒失败：" + finishAccess.failMessage() + "（继续常规收尾，该盒请手动处理）。");
                finishWorldShulkerActive = false;
            } else if (finishAccess.isDone()) {
                finishWorldShulkerActive = false;
                chat("§e[fuyi] 世界遗留潜影盒已挖回背包，继续收尾归还末影箱。");
                // 挖回后背包应有该盒，落到下面 needReturn 流程打开末影箱还回、最后才挖末影箱。
            }
            return Status.BUSY;
        }
        // ★ 2.0.256：世界无末影箱可取用时，就地放一个（放置完成后再走下面的 return → break 流程）。
        if (finishPlaceActive) {
            finishAccess.tick();
            if (finishAccess.isFail()) {
                chat("§c[fuyi] 收尾为还盒就地放置末影箱失败：" + finishAccess.failMessage()
                        + "（继续常规收尾，遗留盒请手动处理）。");
                finishPlaceActive = false;
                finishPlaceTries++; // ★ 2.0.256：计数，达上限后不再重放（防放置失败死循环）
                finishAccess = null;
                return Status.BUSY;
            }
            if (finishAccess.isDone()) {
                finishPlaceActive = false;
                placedEnderChest = finishAccess.placedPos();
                chat("§a[fuyi] 末影箱已就地放置，继续把遗留潜影盒还回。");
            }
            return Status.BUSY;
        }
        boolean needReturn = hasBackpackShulker(player) || isCursorShulker(client);
        boolean needRecover = placedEnderChest != null;
        if (!needReturn && !needRecover) return Status.DONE;
        if (!finishReturnActive && !finishBreakActive) {
            chat("§e[fuyi][入库诊断] backpackShulkers=" + countBackpackShulkers(player)
                    + " cursorShulker=" + isCursorShulker(client)
                    + " placedEnderChest=" + (placedEnderChest != null));
            finishAccess = new ContainerAccess(client);
            BlockPos ecRecover = placedEnderChest;
            if (ecRecover == null) {
                // ★ 2.0.102 修复「末影箱仍在世界上却假报已收回」：引用丢失（如 PACK 收尾曾置 null）时，
                //   绝不另放新箱（否则会孤儿化原箱、挖新箱假报成功）。改为到世界上找真正还躺着的末影箱。
                ecRecover = ContainerAccess.findPlacedEnderChestNear(client, player, 16);
            }
            if (ecRecover != null) {
                finishAccess.openAt(ecRecover,
                        (Predicate<ItemStack>) s -> isShulkerBox(s),
                        (Operator) (handler, cur) -> scanReturnAllShulkers(handler, cur), "末影箱", true);
            } else {
                // 世界上确实没有末影箱：若有遗留盒无法还，只能停止让用户手动处理；否则直接收完。
                if (hasBackpackShulker(player) || isCursorShulker(client)) {
                    // ★ 2.0.256（用户要求：解决「收尾入库潜影盒失败（无末影箱可取用）」）：
                    //   不再直接放弃——若背包里有末影箱，就地放一个把遗留盒还回（还完由下方 BREAK 统一挖回）。
                    if (finishPlaceTries < 3 && player.getInventory().countItem(Items.ENDER_CHEST) > 0) {
                        BlockPos sup = ContainerAccess.findSupportStrict3x3(client, player);
                        if (sup == null) sup = ContainerAccess.findSupport(client, player);
                        chat("§e[fuyi] 世界上无末影箱可取用，就地放置一个末影箱，用于还回 "
                                + countBackpackShulkers(player) + " 个遗留潜影盒。");
                        finishAccess.begin(
                                (Predicate<ItemStack>) s -> s.is(Items.ENDER_CHEST),
                                (Operator) (handler, cur) -> true, "末影箱", true, false, sup);
                        finishPlaceActive = true;
                        return Status.BUSY;
                    }
                    lastFailMessage = "背包仍有 " + countBackpackShulkers(player) + " 个潜影盒未还回（"
                            + (finishPlaceTries >= 3 ? "就地放置末影箱连续失败 " + finishPlaceTries + " 次" : "世界与背包均无末影箱可用")
                            + "）";
                    chat("§c[fuyi] " + lastFailMessage + "，请手动放回。");
                    return Status.STOP;
                }
                return Status.DONE;
            }
            finishReturnActive = true;
            packSyncWait = 0;
            return Status.BUSY;
        }
        if (finishReturnActive) {
            finishAccess.tick();
            if (finishAccess.isFail()) {
                chat("§c[fuyi] 最终放回潜影盒失败：" + finishAccess.failMessage());
                lastFailMessage = finishAccess.failMessage();
                return Status.STOP;
            }
            if (finishAccess.isDone()) {
                finishReturnActive = false;
                if (placedEnderChest == null) {
                    placedEnderChest = finishAccess.placedPos(); // 记录刚放置的末影箱位置
                }
                if (placedEnderChest != null) {
                    finishAccess = new ContainerAccess(client);
                    finishAccess.beginBreakAt(placedEnderChest, true, 16);
                    finishBreakActive = true;
                }
            }
            return Status.BUSY;
        }
        if (finishBreakActive) {
            finishAccess.tick();
            if (finishAccess.isFail()) {
                chat("§c[fuyi] 最终收回末影箱失败：" + finishAccess.failMessage());
                lastFailMessage = finishAccess.failMessage();
                return Status.STOP;
            }
            if (finishAccess.isDone()) {
                finishBreakActive = false;
                // ★ 修复「方块未真正被挖掉却 placedEnderChest 置 null (2.0.86)」：
                //   旧逻辑无条件 placedEnderChest = null；doMine/doRecover 已修，但若 BREAK 走完仍
                //   出现方块在 placed 处没被挖掉（doRecover 异常路径），不能贸然置 null，否则下一轮
                //   又会放新末影箱（重复摆放）。硬校验：方块已消失才置 null，否则保留原引用（让玩家手动处理）。
                if (finishAccess.placedPos() != null
                        && client.level != null
                        && !client.level.getBlockState(finishAccess.placedPos()).isAir()) {
                    chat("§c[fuyi] 末影箱仍在位置 " + finishAccess.placedPos()
                            + " 未被挖回（BREAK 阶段完成但方块仍存在），保留 placedEnderChest 引用以便恢复。");
                    // 保留 placedEnderChest 不动；停止循环（手动处理）
                    return Status.STOP;
                }
                placedEnderChest = null;
                // ★ 修复死循环(2026-08-17)：挖回末影箱后必须校验「背包里已无潜影盒」才算真正还完。
                //   旧逻辑仅 chat 一句就当成功，下一帧 hasBackpackShulker 仍 true → 又调 begin 放新末影箱 →
                //   开屏/还盒早退 → 又挖回 → chat → ... 死循环（截图实证：日志反复「末影箱已收回背包」）。
                //   此处硬校验：若背包里还有盒，禁止再 begin（不重开新末影箱），明确 STOP，让上层
                //   finishSupplyPostStash 进入 SUPPLY_OFFHAND / 下一阶段，遗留盒由玩家手动处理。
                if (hasBackpackShulker(player)) {
                    chat("§c[fuyi] 末影箱已收回但背包仍有 " + countBackpackShulkers(player)
                            + " 个潜影盒未还回（开屏错屏/末影箱已满/同步超时），停止循环，请手动放回。");
                    return Status.STOP;
                }
                chat("§a[fuyi] 末影箱已收回背包（潜影盒全部归位）。");
            }
            return Status.BUSY;
        }
        return Status.DONE;
    }

    /** 对外：补给收尾后由 AutoVaultRunner 在 SUPPLY_STASH 阶段调用，
     *  再次确认并把背包里仍遗留的潜影盒全量放回末影箱（FINISH 之后的双保险，用户明确要求）。 */
    public Status stashRemainingShulkers(Minecraft client) {
        this.client = client;
        this.player = client.player;
        return finishStashStep();
    }

    /**
     * 每一样物品补给完的兜底（用户明确要求：每一样物品补给完就检测背包里是否有潜影盒，有就放回末影箱）。
     * 正常流程下 Fetch 的 RET 阶段已把借来的潜影盒还回末影箱；此处仅做「还完后再确认」的安全网——
     * 若 RET 因故遗漏（开屏错屏/末影箱满/同步异常），打开（已放置的）末影箱把背包皮潜影盒全量还回。
     * 仅做「还回」，绝不挖掉末影箱（末影箱由 FINISH 统一挖回）。返回 BUSY=进行中 / DONE=无需还或已还完。
     */
    private Status perItemReturnShulkers() {
        this.client = client;
        this.player = client.player;
        if (player == null) {
            return Status.DONE;
        }
        if (!hasBackpackShulker(player) && !isCursorShulker(client)) {
            return Status.DONE; // 背包无盒且光标无盒：无需处理（正常路径 RET 已还回）
        }
        if (perItemReturnActive) {
            perItemReturnAccess.tick();
            if (perItemReturnAccess.isFail()) {
                chat("§c[fuyi] 每样补给后还回潜影盒失败：" + perItemReturnAccess.failMessage() + "（继续后续补给）");
                lastFailMessage = perItemReturnAccess.failMessage();
                perItemReturnActive = false;
                perItemReturnAccess = null;
                return Status.DONE; // 失败不卡死，继续
            }
            if (perItemReturnAccess.isDone()) {
                // ★ 修复「前两个盒子必定回收不了」(2.0.84)：
                //   旧版只判断 isDone() 就走人，若 EC 开屏超时被强关（scanReturnAllShulkers 静默 return true），
                //   实际一个盒也没还回，背包仍有盒会被误判为「末影箱已满」交收尾处理，导致前 2 个 FETCH 借的盒永远留背包。
                //   正确做法：isDone 后必须再硬校验「背包是否还有盒」，有则重开末影箱（最多 4 次）把剩下的盒继续还回。
                if (hasBackpackShulker(player)) {
                    perItemReturnActive = false;
                    perItemReturnAccess = null;
                    if (perItemReturnRetries < PER_ITEM_RETURN_MAX_RETRIES) {
                        perItemReturnRetries++;
                        chat("§e[fuyi] 每样补给后还回潜影盒：检测到背包仍有 "
                                + countBackpackShulkers(player) + " 个未还回（可能 EC 开屏超时/同步异常），重试 "
                                + perItemReturnRetries + "/" + PER_ITEM_RETURN_MAX_RETRIES + "。");
                        // 不 return，继续往下走开新一次开屏
                    } else {
                        chat("§c[fuyi] 每样补给后还回潜影盒：已重试 " + PER_ITEM_RETURN_MAX_RETRIES
                                + " 次背包仍有 " + countBackpackShulkers(player)
                                + " 个未还回（末影箱满/同步异常），交由收尾阶段处理。");
                        perItemReturnRetries = 0;
                        return Status.DONE;
                    }
                } else {
                    perItemReturnActive = false;
                    perItemReturnAccess = null;
                    perItemReturnRetries = 0;
                    return Status.DONE;
                }
            } else {
                return Status.BUSY;
            }
        }
        if (placedEnderChest == null) {
            // 末影箱在背包：放一个（keepPlaced 常驻）再打开还回。
            perItemReturnAccess = new ContainerAccess(client);
            perItemReturnAccess.begin((Predicate<ItemStack>) s -> s.is(Items.ENDER_CHEST),
                    (Operator) (handler, cur) -> scanReturnAllShulkers(handler, cur), "末影箱", false, true);
        } else {
            perItemReturnAccess = new ContainerAccess(client);
            perItemReturnAccess.openAt(placedEnderChest,
                    (Predicate<ItemStack>) s -> isShulkerBox(s),
                    (Operator) (handler, cur) -> scanReturnAllShulkers(handler, cur), "末影箱", true);
        }
        perItemReturnActive = true;
        return Status.BUSY;
    }

    /** 玩家背包（0..35）里是否还留有任意潜影盒（用于 FINISH 最终兜底归还判断）。 */
    private boolean hasBackpackShulker(LocalPlayer p) {
        return countBackpackShulkers(p) > 0;
    }

    /** 玩家背包（0..35）里潜影盒总数（用于死循环修复的报错提示）。 */
    private int countBackpackShulkers(LocalPlayer p) {
        int n = 0;
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            if (isShulkerBox(p.getInventory().getItem(i))) n++;
        }
        return n;
    }

    /** 当前屏幕光标（手持/鼠标拿起）上是否残留潜影盒。装盒/取物阶段的 move3 序列若未清空光标，
     *  盒子会卡在光标上——hasBackpackShulker 扫不到光标，导致收尾阶段误判「背包无盒」而 DONE 漏还。 */
    private static boolean isCursorShulker(Minecraft client) {
        if (client.player == null) return false;
        AbstractContainerMenu h = client.player.containerMenu;
        return h != null && isShulkerBox(h.getCarried());
    }

    /** 背包里「已装入战利品且尚未装满」的潜影盒槽位（复用标记：有内容物且仍有空槽）。
     *  用于实现「第一次装盒后一直复用同一盒子，直到装满为止」。 */
    private int findActivePackBox(LocalPlayer p) {
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (isShulkerBox(s) && shulkerContainsPackMarker(s) && !isFullShulker(s)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean shulkerContainsPackMarker(ItemStack s) {
        return DV.of(ShulkerBoxReader.class).getItems(s).stream()
                .anyMatch(st -> PACK_BOX_MARKERS.contains(st.getItem()));
    }

    private static boolean isFullShulker(ItemStack s) {
        for (ItemStack st : DV.of(ShulkerBoxReader.class).getItems(s)) {
            if (st.isEmpty()) return false; // 还有空槽 → 没满
        }
        return true;
    }

    /**
     * 点2：在玩家附近（半径 6、纵向 ±2）扫描「仍留在世界上的潜影盒方块」（未被收回背包的）。
     * 用于打包收尾时兜底回收——若正常 ContainerAccess 回收失败导致潜影盒遗落，这里用男中音 #mine 补挖回。
     * 任何 ShulkerBoxBlock 实例（含 16 种染色 + 未染色）都会被识别。
     */
    private BlockPos findLeftoverShulkerBlock() {
        if (client.level == null || player == null) {
            return null;
        }
        BlockPos origin = player.blockPosition();
        int r = 6;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (client.level.getBlockState(p).getBlock() instanceof ShulkerBoxBlock) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    /**
     * 收尾清扫：在玩家周围（半径 radius 立方）扫描「仍留在世界上的潜影盒方块」，返回离玩家最近的那个坐标；
     * 找不到返回 null。任何 ShulkerBoxBlock 实例（含 16 种染色 + 未染色）都会被识别——用户明确要求
     * 「潜影盒加所有的染色版本」都纳入清扫。跳过玩家自身占据的两格（无法挖、且非遗落盒）。
     */
    private BlockPos sweepFindShulker(int radius) {
        if (client.level == null || player == null) {
            return null;
        }
        BlockPos origin = player.blockPosition();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (p.equals(origin) || p.equals(origin.above())) {
                        continue; // 跳过玩家自身占据两格（非遗落盒、且无法挖）
                    }
                    if (client.level.getBlockState(p).getBlock() instanceof ShulkerBoxBlock) {
                        double d = player.distanceToSqr(p.getCenter());
                        if (d < bestD) {
                            bestD = d;
                            best = p;
                        }
                    }
                }
            }
        }
        return best;
    }

    private boolean hasLootInBackpack(LocalPlayer p) {
        // 仅查 0..35（主库存 + 快捷栏）：与 scanPack 能装盒的屏幕槽 27..62（= 背包 0..35）严格对齐，
        // 绝不碰盔甲(36..39)/副手(40)。否则战利品卡在副手/盔甲时 hasLootInBackpack 恒真、scanPack 却装不进，
        // 导致「放盒→开盒→空转→挖回」无限循环（2026-08-18 修复）。
        for (int i = 0; i <= 35; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (!s.isEmpty() && LOOT.contains(s.getItem())) {
                return true;
            }
        }
        return false;
    }

    /** 收集待丢弃槽位（已排除 baseline 起点物品），供 DROP 阶段分批次丢弃。
     *  仅扫描 0..35（背包主库存 + 快捷栏），绝不碰 armor/offhand 槽（36..40），否则 THROW 会丢装备。
     *  ★ 2.0.321（用户报「开启功能时背包里的铁砧在自动补给时被丢掉」）：本方法原来只看
     *  {@code AutoVaultRunner.isKeepItem}，而 2.0.317 起「背包白名单」在**按开局数量**模式下是
     *  按额度判定的、并不在 isKeepItem 里 —— 于是补给阶段的跑远丢弃完全看不见这条白名单，
     *  开局带着的东西（铁砧等）会被当垃圾丢掉。现改为与自动宝库那两个丢弃循环走同一套额度。 */
    private void buildDropQueue() {
        dropQueue.clear();
        var inv = player.getInventory();
        carryBudget = AutoVaultRunner.buildCarryBudget(inv); // ★ 2.0.321：本次丢弃的「开局数量」保护额度
        for (int i = 0; i <= 35; i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty() || !isDiscard(s)) {
                continue;
            }
            if (AutoVaultRunner.carryKeepCovers(s, carryBudget)) {
                continue; // ★ 2.0.321：还在背包白名单的「开局数量」额度内 → 绝不丢（铁砧这类开局携带物）
            }
            dropQueue.add(i);
        }
    }

    // ------------------------------------------------------------------ shulker contents (read-only, via components)
    /** 是否潜影盒：直接按「物品对应的方块是否为 ShulkerBoxBlock」判定，覆盖全部 17 种染色盒（含未染色）。
     *  与 RustElytraClient 一致，比 ItemTags.SHULKER_BOXES 更可靠（不依赖标签映射）。 */
    private static boolean isShulkerBox(ItemStack s) {
        if (s.isEmpty() || !(s.getItem() instanceof BlockItem bi)) return false;
        return bi.getBlock() instanceof ShulkerBoxBlock;
    }

    /** 潜影盒是否为空：用 Component 内容拷贝到 27 槽列表后遍历非空，与 RustElytraClient 一致。
     *  container==null（全新空盒不带组件）视为空。 */
    private static boolean isEmptyShulker(ItemStack s) {
        for (ItemStack st : DV.of(ShulkerBoxReader.class).getItems(s)) {
            if (!st.isEmpty()) return false;
        }
        return true;
    }

    private static boolean shulkerContains(ItemStack s, Item item) {
        return DV.of(ShulkerBoxReader.class).getItems(s).stream().anyMatch(st -> st.is(item));
    }

    /** ★ 2.1.00：是否为「食物补给盒」——盒内所有非空物品均为食物（纯食物盒才算）。
     *  旧判定只看「含任意一个食物」：战利品盒里零星点缀的食物（金苹果/面包等）会被误判为食物盒取出
     *  （用户实测：误将战利品盒取出拿取食物）。纯食物盒判定排除一切混有战利品的盒子。 */
    private static boolean shulkerContainsFood(ItemStack s) {
        boolean hasFood = false;
        for (ItemStack st : DV.of(ShulkerBoxReader.class).getItems(s)) {
            if (st.isEmpty()) continue;
            if (!DV.of(FoodDetector.class).isFood(st)) return false; // 任一非食物 → 不是纯食物盒
            hasFood = true;
        }
        return hasFood;
    }

    /** 统计玩家背包(0..35，含快捷栏与主库存)中食物总数。 */
    private static int countFood(LocalPlayer p) {
        int c = 0;
        var inv = p.getInventory();
        for (int i = 0; i <= 35; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && DV.of(FoodDetector.class).isFood(s)) c += s.getCount();
        }
        return c;
    }

    /** 食物模式：把玩家背包里同种食物合并，腾出空槽（供从盒取食物）。 */
    private static void mergeFoodInInv(Minecraft client, LocalPlayer p, AbstractContainerMenu handler) {
        java.util.Set<Item> kinds = new java.util.LinkedHashSet<>();
        for (int i = 27; i < 63; i++) {
            ItemStack st = handler.getSlot(i).getItem();
            if (!st.isEmpty() && DV.of(FoodDetector.class).isFood(st)) kinds.add(st.getItem());
        }
        for (Item k : kinds) SupplyPack.mergeItemInInv(client, p, handler, k);
    }

    /** Read the non-empty slots of a shulker box. Read-only. */
    private static List<ItemStack> readShulker(ItemStack s) {
        List<ItemStack> out = new ArrayList<>();
        DV.of(ShulkerBoxReader.class).getItems(s).stream()
                .filter(st -> !st.isEmpty())
                .forEach(out::add);
        return out;
    }

    // ------------------------------------------------------------------ misc
    /** 是否应作为「不需要的物品」丢弃。
     *  规则（严格按用户「跑远丢弃、确认身上只有白名单物品」）：
     *   - 战利品（LOOT，将装盒打包）绝不丢；
     *   - 白名单物品（写死 + 标签 + /fuyi keep + 食物）绝不丢；
     *   - 其余（非白名单、非战利品，如挖出的石头/铜/生矿等废弃物）一律丢弃，以腾出背包空位，
     *     供之后从末影箱取出空潜影盒装盒。
     *  注意：★ 2.0.315 起 `AutoVaultRunner.isKeepItem` 内含「开局背包快照白名单(sessionCarryKeep)」
     *  （用户要求：开启功能时携带的物品本次会话不再当垃圾丢），所以补给 DROP 也会保留它们。
     *  历史提醒：若开局背包被「非战利品、非白名单」的携带物塞满，DROP 将腾不出空位、
     *  PACK 取不出空盒 → 走到 STOP（见类头停止条件）。这是用户明确选择的语义：自己的东西不丢；
     *  真遇到请先清空背包再开功能，或把该物品用 /fuyi keep 之外的规则另议。 */
    private boolean isDiscard(ItemStack s) {
        if (LOOT.contains(s.getItem())) {
            return false; // 战利品留着装盒，绝不丢
        }
        // ★ 2.0.256：统一走 AutoVaultRunner.isKeepItem（写死白名单 + 标签匹配 + /fuyi keep 追加 + 食物规则）。
        //   旧实现在此又抄了一遍「食物」判定，且与 isKeepItem 同样把「未指定保留食物」当成「食物全丢」——
        //   两处逻辑还要人工保持同步，极易再漂移；现收敛为单一来源。
        return !AutoVaultRunner.isKeepItem(s);
    }

    private boolean hasMending(ItemStack s) {
        Holder<Enchantment> mending = DV.of(McApi.class).getMending(client.level.registryAccess());
        return EnchantmentHelper.getItemEnchantmentLevel(mending, s) > 0;
    }

    private void chat(String msg) {
        if (player != null) {
            player.sendSystemMessage(Component.literal(msg));
        }
        System.out.println("[fuyi-mod] " + msg);
    }

    // ------------------------------------------------------------------
    // 补给前置自检：开始补给前一次性列出关键前置条件，便于玩家定位
    // 「不放置末影箱 / 箱子里没有盒子 / 没有镐」等失败原因。
    // ------------------------------------------------------------------
    private boolean hasEnderChestInBackpack(LocalPlayer p) {
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            if (p.getInventory().getItem(i).is(Items.ENDER_CHEST)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Fetch: pull `item` out of a shulker stored inside the ender chest.
    //   EC  : open ender chest, move a shulker containing `item` to the player
    //   SH  : open that shulker, move `item` to the player
    //   RET : open ender chest again, return the (now emptied) shulker
    // EMPTY mode skips SH/RET and just moves an empty shulker out.
    // ------------------------------------------------------------------
    private final class Fetch {
        enum Result { BUSY, READY, STOP }

        private enum Mode { NORMAL, EMPTY }
        private enum Ph { INIT, EC, SH, RET, OK, FAIL }

        // 取物(scanShulkerExtract)是网络事务：发出 clickSlot 后本地背包需等服务端确认才更新。
        // SH 阶段 access.isDone() 后必须先等若干 tick 让本地背包同步，再读 count() 判定，
        // 否则会读到 0（竞态）→ 误报「仅0个需要N」→ 连锁「耗尽且无法补充」STOP（与「无法手持容器物品」同类 bug）。
        private static final int POST_SYNC_WAIT = 8;

        private Mode mode = Mode.NORMAL;
        private Item item;
        private int minHave;
        private boolean foodMode = false; // 食物模式：按「任意食物」补足，而非单一 Item
        private Ph ph = null;
        private ContainerAccess access;
        private boolean found = false;
        private boolean shulkerSeen = false;
        private String failMsg = "";
        private Minecraft client;
        private LocalPlayer player;
        // 直接照搬 RustElytraClient 的搬运范式：屏幕刚打开、handler 同步后，在「同一次 operate 调用」
        // 内算好全部 (src,dst) 并连发三段式 PICKUP，绝不跨 tick、绝不缓存目标槽。
        // 屏幕刚打开时 handler 容器内容可能滞后 1~2 tick，故先等 containerSynced 再动手
        // （对齐 Rust 的 WaitForScreen + ContainerScreenChecker.anyNonEmpty）。
        private boolean noRoom = false;  // 找到了盒/物品但玩家背包无空位，无法搬运
        private int syncWait = 0;        // 等待容器同步的 tick 计数（防永久卡死）
        private int postWait = 0;        // 取物完成后等待本地背包同步的 tick 计数（防 count 竞态误判）

        void reset() {
            mode = Mode.NORMAL;
            item = null;
            minHave = 0;
            foodMode = false;
            ph = null;
            access = null;
            found = false;
            shulkerSeen = false;
            failMsg = "";
            client = null;
            player = null;
            noRoom = false;
            syncWait = 0;
            postWait = 0;
        }

        boolean finished() {
            return ph == Ph.OK || ph == Ph.FAIL;
        }

        String failMessage() {
            return failMsg;
        }

        /** 食物模式入口：按「任意食物」补足到 minHave（多品种合计）。 */
        Result tickFood(Minecraft client, LocalPlayer p, int minHave) {
            this.foodMode = true;
            return tick(client, p, null, minHave);
        }

        Result tick(Minecraft client, LocalPlayer p, Item item, int minHave) {
            this.client = client;
            this.player = p;
            this.item = item;
            this.minHave = minHave;
        if (ph == null) {
            ph = Ph.EC;
            access = new ContainerAccess(client);
            if (placedEnderChest == null) {
                // 末影箱必须已在 PACK/PLACE 阶段放置并常驻（keepPlaced）。绝不在此重新放置/挖掉末影箱——
                // 旧版「兜底 begin 重放末影箱」正是用户痛恨的「每次放回都挖一次末影箱、挖完又放新的」根因。
                // 若此处为空说明上游放置异常，明确失败而非偷偷重放。
                System.out.println("[fuyi-mod][Fetch] EC 阶段 placedEnderChest 为空，无法取物（上游未放置末影箱）");
                failMsg = "未记录已放置的末影箱位置，无法取物（末影箱应常驻、不重放）";
                ph = Ph.FAIL;
                return Result.STOP;
            }
            // 复用 PACK/PLACE 已放置并常驻的末影箱（openAt + keepPlaced，不重新放置/不破坏方块）。
            access.openAt(placedEnderChest,
                    (Predicate<ItemStack>) s -> s.is(Items.ENDER_CHEST),
                    (Operator) (handler, cur) -> scanEcs(handler, cur), "末影箱", true);
            return Result.BUSY;
        }
            switch (ph) {
                case EC -> {
                    access.tick();
                    if (access.isFail()) {
                        failMsg = access.failMessage();
                        ph = Ph.FAIL;
                        return Result.STOP;
                    }
                    if (access.isDone()) {
                        if (placedEnderChest == null) {
                            placedEnderChest = access.placedPos();
                        }
                    if (!found) {
                        if (noRoom) {
                            failMsg = "玩家背包无空位，无法取出含「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath()) + "」的潜影盒（请先丢弃废弃物腾出空间）";
                        } else if (shulkerSeen) {
                            failMsg = "末影箱内的潜影盒中未找到「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath())
                                    + "」（潜影盒里没有该物品）";
                        } else {
                            failMsg = "末影箱内没有任何潜影盒（补给物应装在末影箱内的潜影盒中）";
                        }
                        ph = Ph.FAIL;
                        chat("§c[fuyi] " + failMsg);
                        return Result.STOP;
                    }
                        if (mode == Mode.EMPTY) {
                            ph = Ph.OK;
                            return Result.READY;
                        }
                        access = new ContainerAccess(client);
                        access.begin(
                                (Predicate<ItemStack>) s -> isShulkerBox(s) && (foodMode ? shulkerContainsFood(s) : shulkerContains(s, item)),
                                (Operator) (handler, cur) -> scanShulkerExtract(handler, cur), "潜影盒");
                        ph = Ph.SH;
                    }
                    return Result.BUSY;
                }
                case SH -> {
                    access.tick();
                    if (access.isFail()) {
                        failMsg = access.failMessage();
                        ph = Ph.FAIL;
                        return Result.STOP;
                    }
                    if (access.isDone()) {
                        // 取物(clickSlot)是网络事务：scanShulkerExtract 发出后本地背包需等服务端确认才更新。
                        // 不能立刻读 count()——否则读到 0 → 误报「仅0个需要N」→ 连锁「耗尽且无法补充」STOP。
                        // 先等 POST_SYNC_WAIT tick 让本地背包同步，再判定。
                        if (postWait < POST_SYNC_WAIT) {
                            postWait++;
                            return Result.BUSY;
                        }
                        int have = foodMode ? countFood(player) : player.getInventory().countItem(item);
                        if (have >= minHave) {
                            // 足量，正常进入回收阶段
                        } else if (have > 0) {
                            // 盒内不足但已取到一部分：对消耗品（附魔之瓶）按「有多少用多少」继续修补；
                            // 其余补给也降级处理（比因盒内不足就硬停更稳，且 FW/TOTEM 原本就是软跳过）。
                            chat("§e[fuyi] 从盒中取出「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath())
                                    + "」" + have + " 个（盒内不足，已取尽可用部分，继续补给）。");
                        } else {
                            // 真正什么都没取到：盒内无此物 / 背包无空位 / 搬运未生效。
                            failMsg = "取出后玩家身上「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath())
                                    + "」仅 " + have + " 个，需要 " + minHave
                                    + " 个（盒内物品未真正移入背包——多为背包无空位或搬运未生效）";
                            ph = Ph.FAIL;
                            chat("§c[fuyi] " + failMsg);
                            return Result.STOP;
                        }
                    access = new ContainerAccess(client);
                    if (placedEnderChest == null) {
                        // EC 阶段已确认末影箱常驻，RET 时不应为空；若异常仍为空，明确失败而非重放末影箱。
                        failMsg = "放回盒时未记录末影箱位置（异常），无法还回";
                        ph = Ph.FAIL;
                        return Result.STOP;
                    }
                    // 复用 PACK/PLACE 已放置并常驻的末影箱：把取完物的潜影盒还回（openAt + keepPlaced，绝不重放）。
                    access.openAt(placedEnderChest,
                            (Predicate<ItemStack>) s -> s.is(Items.ENDER_CHEST),
                            (Operator) (handler, cur) -> scanReturnShulker(handler, cur), "末影箱", true);
                    ph = Ph.RET;
                    }
                    return Result.BUSY;
                }
                case RET -> {
                    access.tick();
                    if (access.isFail()) {
                        failMsg = access.failMessage();
                        ph = Ph.FAIL;
                        return Result.STOP;
                    }
                    if (access.isDone()) {
                        ph = Ph.OK;
                        return Result.READY;
                    }
                    return Result.BUSY;
                }
                case OK -> {
                    return Result.READY;
                }
                case FAIL -> {
                    return Result.STOP;
                }
                default -> {
                    return Result.BUSY;
                }
            }
        }

        /**
         * 打开末影箱后，遍历 27 格寻找「含该物品的潜影盒」。找到就把整盒搬到玩家背包。
         * 与 RustElytraClient 一致：屏幕刚打开、handler 状态准确时一次性算好搬运计划（盒槽 → 玩家空槽），
         * 之后每 tick 发少量三段式 PICKUP；dst 全部用预计算值，绝不读可能滞后的 handler，
         * 彻底消除「拿起后用过时 dst 放下→放不进→光标卡死」的旧 bug。
         */
        private boolean scanEcs(AbstractContainerMenu handler, OpCursor cur) {
            // 容器内容尚未从服务端同步（0..26 全空）时等待，避免基于空 handler 误判「无潜影盒」。
            if (!SupplyPack.containerSynced(handler)) {
                if (++syncWait > 60) return true; // 异常：久等不同步也别死循环
                return false;
            }
            syncWait = 0;
            for (int i = cur.idx; i < 27; i++) {
                ItemStack s = handler.getSlot(i).getItem();
                if (isShulkerBox(s)) {
                    shulkerSeen = true;
                    if ((foodMode ? shulkerContainsFood(s) : shulkerContains(s, item))) {
                        int dst = SupplyPack.firstEmptySlot(handler, 27, 62);
                        if (dst < 0) {
                            boolean merged = freeBackpackSlot(handler, client, player);
                            dst = SupplyPack.firstEmptySlot(handler, 27, 62);
                            if (dst < 0 && !merged) {
                                noRoom = true;
                                return true; // 已无同类可合并、背包仍满 → 真无空位
                            }
                            if (dst < 0) {
                                return false; // 已发起合并，等下 tick 看是否出现空槽
                            }
                        }
                        SupplyPack.move3(client, player, handler, i, dst);
                        found = true;
                        return true; // 抽到一个目标盒即完成（每次只搬一个，逐个来、降速）
                    }
                }
            }
            // 容器已有内容但本轮没找到目标盒：可能是内容尚未完全同步到位（开屏后偶有 1~2 tick 滞后）。
            // 再等若干 tick 让内容稳定后再下结论，避免「同步未完成就误报末影箱无该盒」。
            if (++syncWait > 20) {
                return true; // 稳定后仍无目标盒 → 确实没有，交给上层 FAIL/软跳过
            }
            return false; // 继续等容器同步
        }

        /** 若背包（27..62）有可合并的同类物品，合并以腾出一个空槽，使「抽出潜影盒」得以进行。
         *  @return 是否至少做了一次合并（即存在可合并对）；若背包已无同类可合并对则返回 false。
         *  带硬上限防意外循环（网络点击滞后，读到的槽状态可能滞后 1 tick）。 */
        private boolean freeBackpackSlot(AbstractContainerMenu h, Minecraft c, LocalPlayer p) {
            boolean didMerge = false;
            int guard = 0;
            while (guard++ < 64) {
                if (SupplyPack.firstEmptySlot(h, 27, 62) >= 0) break;
                int a = -1, b = -1;
                for (int i = 27; i < 63; i++) {
                    ItemStack si = h.getSlot(i).getItem();
                    if (si.isEmpty() || si.getCount() >= si.getMaxStackSize()) continue;
                    for (int j = i + 1; j < 63; j++) {
                        ItemStack sj = h.getSlot(j).getItem();
                        if (sj.isEmpty() || sj.getCount() >= sj.getMaxStackSize()) continue;
                        if (ItemStack.isSameItem(si, sj)) { a = i; b = j; break; }
                    }
                    if (a >= 0) break;
                }
                if (a < 0) break; // 没有可合并的同类对，无法腾出空槽
                c.gameMode.handleContainerInput(h.containerId, a, 0, ContainerInput.PICKUP, p);
                c.gameMode.handleContainerInput(h.containerId, b, 0, ContainerInput.PICKUP, p);
                c.gameMode.handleContainerInput(h.containerId, a, 0, ContainerInput.PICKUP, p);
                didMerge = true;
            }
            return didMerge;
        }

        /** 打开借来的潜影盒，按「补足到目标值」的思路只取 minHave 个（多的不取，留在盒里供下次/复用）。
         *  先 mergeItemInInv 合并玩家同类物品腾空位（基于刚同步的准确 handler），
         *  再逐组把盒内目标物品搬到玩家背包，直到累计拿到 minHave 个为止；最后一组若超量则用 extractExact 精确拆分，
         *  绝不把整盒搬空（用户反馈：烟花火箭应只补到三组，多的不取）。同一次 operate 调用内连发完，绝不跨 tick。 */
        private boolean scanShulkerExtract(AbstractContainerMenu handler, OpCursor cur) {
            // 盒内容尚未同步（0..26 全空）时等待——否则会基于空 handler 建空计划、什么都没拿就关屏。
            if (!SupplyPack.containerSynced(handler)) {
                if (++syncWait > 60) return true;
                return false;
            }
            syncWait = 0;
            if (cur.sub == 0) {
                // 阶段 A：合并玩家同类物品腾空位（基于刚同步的准确 handler）。一次调用发若干包但仅一次，包量小。
                // ★ 2.0.101：食物模式不做 mergeFoodInInv 预合并——其内部 mergeItemInInv 对多品种部分堆叠食物
                //   会连点同一槽 a 三次（从不点 b），污染光标状态并冲掉取物包信道，导致食物盒界面无法被子机正常关闭。
                //   食物与原单品种盒统一走下方 firstEmptySlot 取物（背包满时 firstEmptySlot<0 令子机 soft-skip 关界面）。
                if (!foodMode) SupplyPack.mergeItemInInv(client, player, handler, item);
                cur.sub = 1;
                cur.idx = 0;
                cur.need = minHave; // 记录抽取缺口，跨调用续做
                cur.moved = 0;
                return false; // 让出本 tick，下 tick 进入抽物阶段
            }
            // 阶段 B：每次只搬一组（一个 move3 或一次 extractExact），逐个来、降速
            if (cur.need <= 0) {
                if (cur.moved > 0) chat("§e[fuyi] 从盒中取出「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath()) + "」" + cur.moved + " 个（补足所需，多的留在盒内）。");
                return true;
            }
            for (int i = cur.idx; i < 27 && cur.need > 0; i++) {
                ItemStack s = handler.getSlot(i).getItem();
                if (s.isEmpty() || !(foodMode ? DV.of(FoodDetector.class).isFood(s) : s.is(item))) continue;
                int dst = SupplyPack.firstEmptySlot(handler, 27, 62);
                if (dst < 0) {
                    chat("§c[fuyi] 背包无空位，无法取出「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath())
                            + "」（还需 " + cur.need + " 个）。请先腾出背包空位（丢弃废弃物/少带补给）。");
                    return true;
                }
                int inSlot = s.getCount();
                if (inSlot <= cur.need) {
                    SupplyPack.move3(client, player, handler, i, dst); // 整组拿走
                    cur.moved += inSlot;
                    cur.need -= inSlot;
                    cur.idx = i + 1;
                    return false; // 只搬一组，下次续
                } else {
                    SupplyPack.extractExact(client, player, handler, i, dst, cur.need); // 精确拆分，只拿 need 个
                    cur.moved += cur.need;
                    cur.need = 0;
                    return true; // 精确拆分后完成
                }
            }
            // 0..26 扫完：盒内不足，取尽可用部分
            if (cur.moved > 0) chat("§e[fuyi] 从盒中取出「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath()) + "」" + cur.moved + " 个（盒内不足，已取尽可用部分，继续补给）。");
            return true;
        }

        /** 把背包里的潜影盒（借来取物后）放回末影箱。每次只搬一个盒，逐个来、降速。 */
        private boolean scanReturnShulker(AbstractContainerMenu handler, OpCursor cur) {
            // ★ 同步判定改用 handler 状态(2026-08-18 对齐 2.0.86)：还盒场景末影箱可能为空
            //   （要往里放），containerSynced 要求 0..26 非空前会永远 false → 60tick 后误 return true
            //   一次没搬。只要 handler 已切到容器界面即可开始。
            if (handler == null
                    || handler == client.player.inventoryMenu
                    || handler.containerId == 0) {
                if (++syncWait > 60) return true;
                return false;
            }
            syncWait = 0;
            // ★ 同 scanReturnAllShulker 真根因：源只扫背包(27..62)，末影箱(0..26)只当目的地。
            //   否则从 0 扫会把箱里已有的盒在格间无限互搬，背包盒永远扫不到、纹丝不动。
            for (int i = Math.max(cur.idx, 27); i <= 62; i++) {
                if (isShulkerBox(handler.getSlot(i).getItem())) {
                    int dst = SupplyPack.firstEmptySlot(handler, 0, 26);
                    if (dst >= 0) SupplyPack.move3(client, player, handler, i, dst);
                    cur.idx = i + 1;
                    return false; // 只搬一个盒，下次续
                }
            }
            return true;
        }

        private void chat(String msg) {
            if (player != null) {
                player.sendSystemMessage(Component.literal(msg));
            }
            System.out.println("[fuyi-mod] " + msg);
        }
    }
}
