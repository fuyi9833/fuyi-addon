package fuyi.modid.testsupply;

import fuyi.modid.AutoVaultLogFile;
import fuyi.modid.AutoVaultRunner;       // 仅复用其 public static isKeepItem / KEY_TARGET / TOTEM_TARGET
import fuyi.modid.BaritoneBridge;
import fuyi.modid.RequiredStore;
import fuyi.modid.dynamic.DV;
import fuyi.modid.McApi;
import fuyi.modid.interaction.InteractionUtil;
import fuyi.modid.safety.SpawnerAvoider;
import fuyi.modid.supply.ContainerAccess;
import fuyi.modid.supply.SlotUtil;
import fuyi.modid.supply.SupplyPack;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.entity.Entity;
import net.minecraft.entity.mob.CreeperEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 测试补给（独立复制的自动补给编排层）。
 *
 * 这是从 AutoVaultRunner 的 SUPPLY_* 状态子机「原样复制」出来的一份独立实现，
 * 不修改 AutoVaultRunner 任何代码。区别：
 *   - 引擎层（SupplyPack / ContainerAccess / SlotUtil）直接复用原文件，未复制；
 *   - **删除了「允许到地表补给」这一条**：地下找不到开阔补给区 / 补给失败 / 找不到丢弃点，
 *     一律直接停止，绝不再挖/飞到地表重补（对应原 AutoVaultRunner 的 supplyPending /
 *     supplySurfaceMode / RISE_SHAFT / DIG_UP 转地表分支，这里完全不引入）；
 *   - 不复制「补给前清场」战斗逻辑（doKill / RotationManager 等），附近有怪仅提示、不自动清场；
 *   - 补完包含副手补不死图腾（SUPPLY_OFFHAND），完成后自动结束。
 *
 * 由 TestSupply 模块的一个按钮驱动：按下即在玩家当前位置跑一次完整补给，完事自动停。
 */
public final class TestSupplyRunner {

    // ---- 仅补给相关的阶段（不含探索 / 地表回程） ----
    private enum Phase {
        SUPPLY_SELECT, SUPPLY_RELOCATE, SUPPLY_PLACE_EC, SUPPLY_PACK, SUPPLY_DROP,
        SUPPLY_AWAY, SUPPLY_DISCARD, SUPPLY_RETURN, SUPPLY_RECOVER_EC,
        SUPPLY_STASH, SUPPLY_OFFHAND, DONE
    }

    private static final TestSupplyRunner INSTANCE = new TestSupplyRunner();
    public static TestSupplyRunner getInstance() { return INSTANCE; }

    // ---- 常量（沿用原值） ----
    private static final int DROP_BATCH = 12;
    private static final int DROP_COOLDOWN = 1;
    private static final int SUPPLY_CLEAR_MAX = 16;
    private static final double SUPPLY_SAFE_RADIUS = 12.0;

    private final SupplyPack supplyPack = new SupplyPack();

    private Phase phase = Phase.DONE;
    private boolean running = false;
    private TestSupply module = null;

    // 补给阶段状态
    private BlockPos supplySpot = null;
    private BlockPos supplyAway = null;
    private int supplyAwayStage = 0;
    private BlockPos supplyClearPos = null;
    private int supplyClearTries = 0;
    private BlockPos supplyRelocate = null;
    private int supplyRelocateTries = 0;
    // ★ 2.0.95 区域控制：3×3 平滑区域中心格（末影箱放置位）+ 预先放置末影箱的 access
    private BlockPos supplyEcCenter = null;
    private ContainerAccess placeEcAccess = null;
    // ★ 2.0.99 单个潜影盒界面关闭超时（5s=100 tick）与独立日志（不依赖自动宝库的 AutoVaultLogFile）
    private int supplyScreenOpenTicks = 0;
    private static Writer tsLog = null;
    // ★ 2.1.00 副手图腾换装防抖：只发一次 SWAP 后等同步，不每 tick 重复发
    private boolean offhandSwapSent = false;
    private Phase supplyRecoverNextPhase = Phase.SUPPLY_SELECT;
    private int phaseTimer = 0;
    private boolean supplyForceRelocate = false;
    private int supplyFailTries = 0;
    private BlockPos currentGoal = null;

    // 背包整理 / 基线
    private final Set<Item> baselineItems = new HashSet<>();
    private int declutterCooldown = 0;
    private final Set<Integer> declutterThrown = new HashSet<>();

    // ====================================================================
    // 入口：由 TestSupply 模块按钮调用
    // ====================================================================
    public void startSupply(TestSupply m) {
        MinecraftClient client = MinecraftClient.getInstance();
        ClientPlayerEntity p = client.player;
        if (p == null) {
            sendChat("§c[fuyi-测试补给] 玩家尚未就绪，无法开始。");
            return;
        }
        this.module = m;
        this.running = true;
        this.phaseTimer = 0;
        this.supplyForceRelocate = false;
        this.supplyFailTries = 0;
        this.supplyRelocateTries = 0;

        // 记录起点背包物品（避免把本来就有的东西判定为废弃丢弃）
        baselineItems.clear();
        var inv = p.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack s = inv.getStack(i);
            if (!s.isEmpty()) baselineItems.add(s.getItem());
        }
        supplyPack.setBaseline(baselineItems);

        // 必备物品自检
        List<RequiredStore.Entry> missing = missingRequiredItems(p);
        if (!missing.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (RequiredStore.Entry e : missing) {
                sb.append("\n  - §c").append(net.minecraft.registry.Registries.ITEM.getId(e.item)).append(" §cx").append(e.count);
            }
            sendChat("§c[fuyi-测试补给] 缺少必须携带的物品，已停止：" + sb);
            // ★ 2.0.96：失败即关闭模块（onActivate 入口下模块已激活，不关会空转），不再遗留空激活状态。
            stop();
            return;
        }

        // 附近有怪提示（测试补给不自动清场）
        if (nearestHostile(client, p, SUPPLY_SAFE_RADIUS) != null) {
            sendChat("§e[fuyi-测试补给] 补给点附近有怪物，补给可能受干扰（本功能不自动清场，请留意）。");
        }

        sendChat("§a[fuyi-测试补给] 开始：跑远丢弃 → 装盒打包 → 取钥匙/烟花 → 修补补给 → 副手图腾。");
        this.phase = Phase.SUPPLY_SELECT;
        this.phaseTimer = 0;
    }

    public boolean isRunning() { return running; }

    // ====================================================================
    // 每 tick 驱动
    // ====================================================================
    public void tick() {
        if (!running) return;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null) return;
        switch (phase) {
            case SUPPLY_PACK -> doSupplyPack(client);
            case SUPPLY_DROP -> doSupplyAway(client);
            case SUPPLY_RELOCATE -> doSupplyRelocate(client);
            case SUPPLY_PLACE_EC -> doSupplyPlaceEc(client);
            case SUPPLY_SELECT -> doSupplySelect(client);
            case SUPPLY_AWAY -> doSupplyAway(client);
            case SUPPLY_DISCARD -> doSupplyDiscard(client);
            case SUPPLY_RETURN -> doSupplyReturn(client);
            case SUPPLY_RECOVER_EC -> doSupplyRecoverEc(client);
            case SUPPLY_STASH -> doSupplyStash(client);
            case SUPPLY_OFFHAND -> doSupplyOffhand(client);
            case DONE -> stop();
        }
    }

    // ====================================================================
    // SUPPLY_* 阶段实现（复制自 AutoVaultRunner，删除地表补给分量）
    // ====================================================================

    private void doSupplySelect(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) return;
        supplyPack.setBaseline(baselineItems);
        supplyPack.reset();
        supplySpot = null;
        supplyAway = null;
        supplyAwayStage = 0;
        supplyClearPos = null;
        supplyClearTries = 0;
        supplyRelocateTries = 0;
        supplyEcCenter = null;
        supplyForceRelocate = false; // 本次选择已消费该标记
        // ★ 2.0.95 区域标准（用户 2026-08-26）：搜寻「3×3 平滑方块上表面」——
        //   以玩家脚底水平面为基准层、16 半径内找 9 格全部为「完整实心方块（排除半砖/楼梯/活板门等非平整面）
        //   且每格上方连续 2 格均为空气」的 3×3 区域。末影箱放正中、盒子放周围 8 格。
        // ★ 2.0.97：候选按距离排序，遍历跳过邻近刷怪笼者，多次尝试后才停（用户要求：不一次失败就停）。
        List<BlockPos> candidates = findSupplyRegion33(client, p);
        if (candidates.isEmpty()) {
            sendChat("§c[fuyi-测试补给] 未找到 3×3 平滑方块补给区域（9 格完整实心 + 上方 2 格空气），已停止。");
            stop();
            return;
        }
        BlockPos center = null;
        for (BlockPos c : candidates) {
            if (SpawnerAvoider.isNearSpawner(client, c.up(), 10)) {
                sendChat("§e[fuyi-测试补给] 候选区域 " + c.toShortString() + " 邻近激活刷怪笼，尝试下一候选。");
                continue;
            }
            center = c;
            break;
        }
        if (center == null) {
            sendChat("§c[fuyi-测试补给] 所有 3×3 候选区域均邻近激活刷怪笼，已停止。");
            stop();
            return;
        }
        // 玩家站位：末影箱占正中（center.up()），玩家站周围 8 格中最近可站格的上表面，避免与末影箱重叠。
        BlockPos stand = findStandPosNearCenter(client, p, center);
        if (stand == null) {
            sendChat("§c[fuyi-测试补给] 3×3 区域周围找不到玩家可站位，已停止。");
            stop();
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
        sendChat("§a[fuyi-测试补给] 已找到 3×3 平滑补给区域（中心 " + center.toShortString()
                + "），前往就位：末影箱放正中、盒子放周围，一项一收，全部完成才挖末影箱。");
    }

    /** ★ 2.0.95 新增：以玩家脚底水平面为基准层，16 半径内找「3×3 平滑方块上表面」区域。
     *  判定：9 格全部为完整实心方块（isSolidBlock && isFullCube，排除半砖/楼梯/活板门等非平整面、非流体），
     *  且每格上方连续 2 格均为空气。
     *  ★ 2.0.97：返回全部候选（按距玩家升序），供上层跳过刷怪笼邻近候选多次尝试。 */
    private List<BlockPos> findSupplyRegion33(MinecraftClient client, ClientPlayerEntity p) {
        List<BlockPos> cands = new ArrayList<>();
        World w = client.world;
        if (w == null || p == null) return cands;
        BlockPos origin = p.getBlockPos().down(); // 玩家脚底地块 = 基准层
        for (int cx = -16; cx <= 16; cx++) {
            for (int cz = -16; cz <= 16; cz++) {
                BlockPos center = origin.add(cx, 0, cz);
                boolean ok = true;
                for (int dx = -1; dx <= 1 && ok; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        BlockPos b = center.add(dx, 0, dz);
                        BlockState st = w.getBlockState(b);
                        if (!st.isSolidBlock(w, b) || !st.isFullCube(w, b) || !st.getFluidState().isEmpty()) {
                            ok = false;
                            break;
                        }
                        if (!w.getBlockState(b.up()).isAir() || !w.getBlockState(b.up(2)).isAir()) {
                            ok = false;
                            break;
                        }
                    }
                }
                if (!ok) continue;
                cands.add(center);
            }
        }
        final BlockPos originF = origin;
        cands.sort(Comparator.comparingDouble(c -> originF.getSquaredDistance(c)));
        return cands;
    }

    /** ★ 2.0.97 新增：在 3×3 区域中心周围的 8 格中，选玩家可站（脚下实心、头顶两格空气）且离玩家最近的一格，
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

    /** ★ 2.0.103：在 center 周围 radius 格（含对角）范围找玩家可站、且不占据 center.up() 的格，返回其上表面。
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

    private void doSupplyPack(MinecraftClient client) {
        // 第一步是「跑远丢弃」：切到移动子流程（away→discard→return），让废弃物落在放置点之外、确认身上仅剩白名单物品，
        // 返回后由本方法继续调 SupplyPack.tick() 从「装盒打包」步骤收尾（装盒时才放置末影箱并取物）。
        if (supplyPack.isDropping()) {
            phase = Phase.SUPPLY_DROP;
            phaseTimer = 0;
            return;
        }
        SupplyPack.Status s = supplyPack.tick(client);
        if (s == SupplyPack.Status.BUSY) {
            // ★ 2.0.99：单个潜影盒界面的关闭超时（用户规格：5s=100 tick）。
            //   旧 2.0.97/98 守卫用「玩家不动 + 寻路中/界面开」判定整体卡死——正常取物时玩家本来就站着不动，
            //   且 ContainerAccess 打开容器会内部寻路接近（isPathing=true 但玩家已到位），实测 14s 的正常取物
            //   就被误杀切断（testsupply_20260826_024914.log），导致盒子遗留、末影箱掉落物未拾取。
            //   修正：只盯「同一容器界面持续开着超过 5s」→ 强制关闭界面。ContainerAccess 自身 40tick(2s) 强关
            //   正常时不触发；此处仅兜底「界面长时间未关闭」。
            ClientPlayerEntity p = client.player;
            if (client.currentScreen != null) {
                supplyScreenOpenTicks++;
                if (supplyScreenOpenTicks > 100) {
                    supplyScreenOpenTicks = 0;
                    sendChat("§c[fuyi-测试补给] 潜影盒界面超过 5s 未关闭，强制关闭界面继续。");
                    if (p != null) {
                        p.closeHandledScreen(); // 发关屏包 + 复位 playerScreenHandler
                        client.setScreen(null); // 关闭 GUI 屏幕
                    }
                }
            } else {
                supplyScreenOpenTicks = 0;
            }
            return;
        }
        supplyScreenOpenTicks = 0;
        if (s == SupplyPack.Status.STOP) {
            // ★ 测试补给：失败即停止（删除「多次重试 / 改到地表补给」分支）。
            // ★ 2.0.97：统一走 SUPPLY_STASH 收尾（finishStashStep 内部「先还盒 → 再挖末影箱」正确顺序），
            //   不再走 SUPPLY_RECOVER_EC（它只挖末影箱、不还盒，会造成「先挖箱再收盒」错序）。
            String reason = supplyPack.lastFailMessage();
            sendChat("§c[fuyi-测试补给] 补给/打包触发停止条件：" + (reason == null ? "未知" : reason)
                    + "。收尾归还盒子后停止。");
            phase = Phase.SUPPLY_STASH;
            phaseTimer = 0;
            return;
        }
        // 补给/打包完成后再清理一次背包（此时潜影盒已处理完，安全）。
        declutterInventory(client);
        if (supplyPack.isIncomplete()) {
            sendChat("§c[fuyi-测试补给] 本轮补给存在无法补足的物资（其余环节已完成）。");
        }
        // ★ 2.0.95：末影箱全程常驻不挖。先补副手图腾，所有流程完成后才在收尾（SUPPLY_STASH）挖末影箱。
        phase = Phase.SUPPLY_OFFHAND;
        phaseTimer = 0;
    }

    private void doSupplyStash(MinecraftClient client) {
        SupplyPack.Status s = supplyPack.stashRemainingShulkers(client);
        if (s == SupplyPack.Status.BUSY) {
            return; // 仍在进行（放置/打开/搬运/收回末影箱）
        }
        if (s == SupplyPack.Status.STOP) {
            sendChat("§e[fuyi-测试补给] 补给收尾入库潜影盒失败（无末影箱可取用），继续后续流程（遗留盒请手动处理）。");
        }
        finishSupplyPostStash(client);
    }

    /** ★ 2.0.95：末影箱收尾（还盒 + 挖回）完成后的最终收尾，直接结束（测试补给付完即停，不进入下一阶段）。 */
    private void finishSupplyPostStash(MinecraftClient client) {
        supplyRelocateTries = 0;
        supplySpot = null;
        supplyAway = null;
        supplyAwayStage = 0;
        supplyFailTries = 0;
        supplyForceRelocate = false;
        supplyEcCenter = null;
        if (supplyPack.isIncomplete()) {
            sendChat("§c[fuyi-测试补给] 本轮补给存在无法补足的物资（其余环节已完成）。");
        }
        sendChat("§a[fuyi-测试补给] 全部补给流程完成（末影箱已收回）。");
        phase = Phase.DONE;
        phaseTimer = 0;
    }

    private void doSupplyRecoverEc(MinecraftClient client) {
        SupplyPack.Status r = supplyPack.recoverPlacedEnderChest(client);
        if (r == SupplyPack.Status.DONE) {
            sendChat("§a[fuyi-测试补给] 末影箱已收回。");
            phase = supplyRecoverNextPhase;
            phaseTimer = 0;
        } else if (r == SupplyPack.Status.STOP) {
            sendChat("§e[fuyi-测试补给] 末影箱收回失败，已停止（末影箱可能遗留，请手动拾取）。");
            phase = supplyRecoverNextPhase;
            phaseTimer = 0;
        }
        // BUSY：继续 tick 等待收回
    }

    /** 补给收尾：把不死图腾换入副手。每 tick 推进换副手，收敛后进入 SUPPLY_STASH（还盒 + 最后挖回末影箱）。
     *  ★ 2.1.00 防抖：ensureOffHand 的 SWAP 是网络事务，发包后立即读本地副手是旧值（竞态）→
     *    只发一次 SWAP，随后等本地同步判定（副手变图腾即完成），不再每 tick 重复 SWAP（旧版 40 次抖动后超时）。 */
    private void doSupplyOffhand(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            phase = Phase.SUPPLY_STASH;
            phaseTimer = 0;
            return;
        }
        if (p.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING)) {
            phase = Phase.SUPPLY_STASH;
            phaseTimer = 0;
            return;
        }
        if (p.getInventory().count(Items.TOTEM_OF_UNDYING) == 0) {
            sendChat("§e[fuyi-测试补给] 背包无不死图腾，跳过副手图腾（其余补给已完成）。");
            phase = Phase.SUPPLY_STASH;
            phaseTimer = 0;
            return;
        }
        // ★ 2.0.101：发 SWAP 前若仍有残留容器界面（食物盒异常未关的下游症状），先关屏等一 tick——
        //   否则 SWAP 打在残留 syncId 上被服务端拒绝，图腾留在主手、误判「副手图腾换装超时，放行」。
        if (client.currentScreen != null) {
            if (p != null) {
                p.closeHandledScreen();
                client.setScreen(null);
            }
            return;
        }
        if (!offhandSwapSent) {
            SlotUtil.ensureOffHand(client, p, Items.TOTEM_OF_UNDYING); // 只发一次 SWAP
            offhandSwapSent = true;
        }
        if (++phaseTimer > 40) {
            if (p.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING)) {
                phase = Phase.SUPPLY_STASH;
            } else {
                // 超时兜底：补发一次后放行（若 SWAP 因同步/选槽失败，至少再给一次机会）
                SlotUtil.ensureOffHand(client, p, Items.TOTEM_OF_UNDYING);
                sendChat("§e[fuyi-测试补给] 副手图腾换装超时，放行（请手动确认副手图腾）。");
                phase = Phase.SUPPLY_STASH;
            }
            offhandSwapSent = false;
            phaseTimer = 0;
        }
    }

    /** 离开选定的补给位置，走到足够远的点，以便随后把废弃物品丢在该处、不干扰末影箱/潜影盒放置。 */
    private void doSupplyAway(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || supplySpot == null) {
            sendChat("§c[fuyi-测试补给] 无法离开放置点（补给位置丢失），已停止。");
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
                sendChat("§e[fuyi-测试补给] 附近找不到 ≥8 格远离点，改为在 4 格外丢弃废弃物。");
                supplyAwayStage = 1;
                return;
            } else if (tryClearAroundForDiscard(client, p)) {
                return;
            } else {
                // ★ 测试补给：无法到达任何丢弃点 → 直接停止（不回地表）。
                sendChat("§c[fuyi-测试补给] 无法到达任何丢弃点，已停止补给。");
                stop();
                return;
            }
        }
        double d = p.getLerpedPos(1.0F).squaredDistanceTo(
                supplyAway.getX() + 0.5, supplyAway.getY(), supplyAway.getZ() + 0.5);
        if (d <= 6.25) {
            supplyAway = null;
            cancelPathing();
            releaseMoveKeys(client);
            phase = Phase.SUPPLY_DISCARD;
            phaseTimer = 0;
        } else if (phaseTimer > 120 && !isPathing()) {
            supplyAway = null;
            cancelPathing();
            releaseMoveKeys(client);
            if (supplyAwayStage == 0) {
                sendChat("§e[fuyi-测试补给] 无法走到 ≥8 格远离点，改为在 4 格外丢弃废弃物。");
                supplyAwayStage = 1;
                phaseTimer = 0;
            } else {
                // ★ 测试补给：4 格点也走不到 → 直接停止（不回地表）。
                sendChat("§c[fuyi-测试补给] 无法走到 4 格外丢弃点，已停止补给。");
                stop();
                return;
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
            sendChat("§c[fuyi-测试补给] 丢弃废弃物品时出错：" + supplyPack.lastFailMessage() + "（继续补给）。");
        } else {
            sendChat("§e[fuyi-测试补给] 废弃物品已丢弃，已确认身上仅剩白名单物品，返回装盒打包。");
        }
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
        // ★ 2.0.104：回到站位格的到达判定同样改为「玩家脚底格确为站位格」（与 RELOCATE 一致），消除同类边界误判。
        if (p.getBlockPos().equals(supplySpot)) {
            cancelPathing();
            releaseMoveKeys(client);
            phase = Phase.SUPPLY_PACK;
            phaseTimer = 0;
            return;
        }
        if (!isPathing()) {
            pathTo(client, supplySpot);
        }
    }

    /** 「走两步」到附近可放置点后的中转：到达后进入「离开位置」阶段。 */
    private void doSupplyRelocate(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null || supplyRelocate == null) {
            supplyRelocate = null;
            phase = Phase.SUPPLY_PACK;
            phaseTimer = 0;
            return;
        }
        // ★ 2.0.104：到达判定改为「玩家脚底格确为所选站位格」，而非「到格心距离<=1.0」。
        //   正交相邻格的格心距 EC 目标格(center.up())恰好 1.0，旧 d<=1.0 会把「仍站在 EC 目标格」误判为已到达，
        //   导致 PLACE_EC 反复让开→RELOCATE 反复误达的死循环（日志 16:13:11-17 约 130 次交替）。
        //   Baritone 的 GoalBlock 本就朝格心走，玩家落定后 getBlockPos()==站位格，一次让开即落定。
        if (p.getBlockPos().equals(supplyRelocate)) {
            supplyRelocate = null;
            cancelPathing();
            releaseMoveKeys(client);
            phase = Phase.SUPPLY_PLACE_EC;
            phaseTimer = 0;
            sendChat("§e[fuyi-测试补给] 已到达 3×3 补给区域，把末影箱放置在区域正中间方块。");
        } else if (!isPathing()) {
            pathTo(client, supplyRelocate); // 被打断则重发目标
        }
    }

    /** ★ 2.0.95 新增：把末影箱放置在 3×3 区域正中间方块（placeOnly，只放置不打开不回收）。
     *  随后 SupplyPack 的 PLACE 步会 findPlacedEnderChestNear 复用此末影箱（不再重放），
     *  末影箱全程 keepPlaced 常驻，直到所有流程（含副手图腾）完成才在收尾时挖回。 */
    private void doSupplyPlaceEc(MinecraftClient client) {
        if (supplyEcCenter == null) {
            sendChat("§c[fuyi-测试补给] 补给区域中心丢失，已停止。");
            stop();
            return;
        }
        if (placeEcAccess == null) {
            // ★ 2.0.98 占位保护：末影箱目标格=中心格上方(supplyEcCenter.up())。若玩家正站在该格上
            //   （玩家所在格==目标格），先让玩家寻路到旁边可站格、等玩家离开后再开始放置——
            //   往玩家身体格放方块会被服务端拒绝（实测：程序尝试在玩家所在格放置末影箱导致放不出来）。
            ClientPlayerEntity p = client.player;
            if (p != null && p.getBlockPos().equals(supplyEcCenter.up())) {
                // ★ 2.0.103：让开复用 SUPPLY_RELOCATE（d<=1.0 精确就位门），彻底消除「还差一点点没离开」——
                //   旧内联 pathTo+return 不保证精确就位，玩家可能停在相邻格边缘、身体仍与目标格 AABB 重叠→放置被拒。
                BlockPos away = findStandPosNearCenter(client, p, supplyEcCenter);
                if (away != null && !away.equals(p.getBlockPos())) {
                    supplyRelocate = away;
                    cancelPathing();
                    releaseMoveKeys(client);
                    pathTo(client, supplyRelocate);
                    phase = Phase.SUPPLY_RELOCATE;
                    phaseTimer = 0;
                    sendChat("§e[fuyi-测试补给] 玩家正站在末影箱目标格上，先让开再放置。");
                } else {
                    // 周围 8 格无站位：扩大到 2 格范围找可站格
                    BlockPos away2 = findStandPosWithin(client, p, supplyEcCenter, 2);
                    if (away2 != null) {
                        supplyRelocate = away2;
                        cancelPathing();
                        releaseMoveKeys(client);
                        pathTo(client, supplyRelocate);
                        phase = Phase.SUPPLY_RELOCATE;
                        phaseTimer = 0;
                        sendChat("§e[fuyi-测试补给] 玩家正站在末影箱目标格上，扩大范围让开再放置。");
                    } else {
                        sendChat("§c[fuyi-测试补给] 末影箱目标格周围无空位可让开，已停止。");
                        stop();
                    }
                }
                return; // 等 RELOCATE 精确就位后回到 PLACE_EC
            }
            placeEcAccess = new ContainerAccess(client);
            // ★ 2.0.97：fixedSupport 是「支撑块」，末影箱落在其上方。中心格（supplyEcCenter）是实心方块，
            //   末影箱落在 supplyEcCenter.up() = 区域正中间方块的上表面。旧版误传 supplyEcCenter.down()
            //   （落点变实心的中心格放不下→自动改选→落到周围 8 格），已修正。
            placeEcAccess.begin(
                    (Predicate<ItemStack>) s -> s.isOf(Items.ENDER_CHEST),
                    (ContainerAccess.Operator) (handler, cur) -> true, "末影箱", true, false, supplyEcCenter);
        }
        placeEcAccess.tick();
        if (placeEcAccess.isFail()) {
            sendChat("§c[fuyi-测试补给] 末影箱放置失败：" + placeEcAccess.failMessage() + "，已停止。");
            placeEcAccess = null;
            stop();
            return;
        }
        if (placeEcAccess.isDone()) {
            placeEcAccess = null;
            sendChat("§a[fuyi-测试补给] 末影箱已放置在区域正中，开始补给（跑远丢弃 → 装盒 → 取钥匙/烟花/图腾/食物 → 修补）。");
            phase = Phase.SUPPLY_PACK;
            phaseTimer = 0;
        }
    }

    // ====================================================================
    // 辅助方法（复制自 AutoVaultRunner，仅保留补给所需子集）
    // ====================================================================

    /** 从 from 出发，找一个水平距离 ≥ minDist（最远 minDist+4）、玩家能站的点作为「离开位置」。 */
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
        if (w == null) return false;
        return !w.getBlockState(pos).isSolidBlock(w, pos)
                && !w.getBlockState(pos.up()).isSolidBlock(w, pos.up())
                && w.getBlockState(pos.down()).isSolidBlock(w, pos.down());
    }

    /** 玩家被方块挡住、找不到远离丢弃点时，尝试清理周边可挖方块（绝不挖基岩），以腾出可站立的远离点。 */
    private boolean tryClearAroundForDiscard(MinecraftClient client, ClientPlayerEntity p) {
        if (SlotUtil.isEating(p)) return false; // 进食最高优先
        World w = client.world;
        if (w == null) return false;
        if (supplyClearPos != null) {
            BlockState bs = w.getBlockState(supplyClearPos);
            if (bs.isAir() || bs.isOf(Blocks.BEDROCK)) {
                supplyClearPos = null;
            } else {
                ensureHoldingPickaxe(client);
                releaseMoveKeys(client);
                lookAt(p, Vec3d.ofCenter(supplyClearPos));
                client.interactionManager.updateBlockBreakingProgress(supplyClearPos, InteractionUtil.faceTowardPlayer(p, supplyClearPos));
                return true;
            }
        }
        if (supplyClearTries >= SUPPLY_CLEAR_MAX) return false;
        BlockPos me = p.getBlockPos();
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
                        releaseMoveKeys(client);
                        lookAt(p, Vec3d.ofCenter(b));
                        client.interactionManager.updateBlockBreakingProgress(b, InteractionUtil.faceTowardPlayer(p, b));
                        return true;
                    }
                }
            }
        }
        supplyClearPos = null;
        return false;
    }

    /** 背包整理。requireStill=true 时需玩家静止、未在寻路才丢（常规整理，避免移动中误丢）。 */
    private void declutterInventory(MinecraftClient client) {
        declutterInventory(client, true);
    }

    private void declutterInventory(MinecraftClient client, boolean requireStill) {
        ClientPlayerEntity p = client.player;
        if (p == null) return;
        if (requireStill && isPathing()) return;
        if (requireStill) {
            releaseMoveKeys(client);
            if ((p.getVelocity().x * p.getVelocity().x + p.getVelocity().z * p.getVelocity().z) > 0.003) {
                return;
            }
        }
        if (declutterCooldown > 0) {
            declutterCooldown--;
            return;
        }
        var inv = p.getInventory();
        declutterThrown.removeIf(slot -> slot <= 35 && inv.getStack(slot).isEmpty());
        int dropped = 0;
        for (int i = 0; i <= 35 && dropped < DROP_BATCH; i++) {
            if (declutterThrown.contains(i)) continue;
            ItemStack s = inv.getStack(i);
            if (s.isEmpty()) continue;
            if (AutoVaultRunner.isKeepItem(s)) continue;       // 复用原白名单判定（public static）
            if (baselineItems.contains(s.getItem())) continue; // 起点已有的物品也保留
            client.interactionManager.clickSlot(p.playerScreenHandler.syncId,
                    SlotUtil.screenSlot(i), 1, SlotActionType.THROW, p);
            declutterThrown.add(i);
            dropped++;
        }
        if (dropped > 0) {
            declutterCooldown = DROP_COOLDOWN;
        }
    }

    public List<RequiredStore.Entry> missingRequiredItems(ClientPlayerEntity p) {
        List<RequiredStore.Entry> missing = new ArrayList<>();
        if (RequiredStore.isEmpty() || p == null) return missing;
        var inv = p.getInventory();
        for (RequiredStore.Entry e : RequiredStore.getItems()) {
            int have = 0;
            for (int i = 0; i < inv.size(); i++) {
                ItemStack s = inv.getStack(i);
                if (!s.isEmpty() && s.getItem() == e.item) {
                    have += s.getCount();
                }
            }
            if (have < e.count) missing.add(e);
        }
        return missing;
    }

    /** 视线转向目标点：既改本地视角，也用 McApi.sendLook 把携带正确 yaw/pitch 的包发给服务器（Grim 校验的是服务器收到的包）。 */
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

    /** 视线转向方块（含 yFrac 重载），同 lookAt 逻辑。 */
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

    private Entity nearestHostile(MinecraftClient client, ClientPlayerEntity p, double r) {
        if (client.world == null) return null;
        Entity best = null;
        double bd = r * r;
        for (Entity e : client.world.getEntities()) {
            if (!(e instanceof Monster) || !e.isAlive()) continue;
            if (e instanceof PlayerEntity) continue;   // 绝不打玩家
            if (e instanceof CreeperEntity) continue;   // 不主动打苦力怕
            double d2 = p.squaredDistanceTo(e.getLerpedPos(1.0F));
            if (d2 > bd) continue;
            bd = d2; best = e;
        }
        return best;
    }

    private void pathTo(MinecraftClient client, BlockPos goal) {
        this.currentGoal = goal;
        Object baritone = getBaritone();
        if (baritone == null) {
            sendChat("§c[fuyi-测试补给] 未找到 Baritone，无法寻路！");
            return;
        }
        BaritoneBridge.pathTo(baritone, goal);
    }

    private boolean isPathing() {
        Object b = getBaritone();
        return BaritoneBridge.isPathing(b);
    }

    private Object getBaritone() {
        return BaritoneBridge.getPrimary();
    }

    private void cancelPathing() {
        Object b = getBaritone();
        BaritoneBridge.cancel(b);
    }

    private boolean ensureHoldingPickaxe(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (p == null) return false;
        return SlotUtil.ensurePickaxeSlot1(client, p);
    }

    private void releaseMoveKeys(MinecraftClient client) {
        setKey(client.options.forwardKey, false);
        setKey(client.options.jumpKey, false);
    }

    private void setKey(KeyBinding kb, boolean pressed) {
        if (kb != null) kb.setPressed(pressed);
    }

    // ====================================================================
    // 停止
    // ====================================================================
    public void stop() {
        running = false;
        phase = Phase.DONE;
        releaseMoveKeys(MinecraftClient.getInstance());
        cancelPathing();
        // 关键：先清空 module 引用再 toggle，否则 toggle 同步触发 onDeactivate → stop() 重入死循环。
        TestSupply m = this.module;
        this.module = null;
        sendChat("§c[fuyi-测试补给] 已停止。");
        if (m != null && m.isActive()) m.toggle();
    }

    void sendChat(String msg) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player != null) {
            client.player.sendMessage(Text.literal(msg), false);
        }
        System.out.println("[fuyi-测试补给] " + msg);
        // ★ 2.0.97：独立日志（不依赖自动宝库的 AutoVaultLogFile，未开自动宝库也能记录实测过程）
        logFile(msg);
        AutoVaultLogFile.log(msg);
    }

    // ---- 独立日志（★2.0.97 用户要求：测试补给自身也落盘，便于排查） ----
    private static void ensureTsLog() {
        if (tsLog != null) return;
        try {
            Path dir = Path.of(System.getProperty("user.home"), ".fuyi");
            Files.createDirectories(dir);
            String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            tsLog = Files.newBufferedWriter(dir.resolve("testsupply_" + ts + ".log"), StandardCharsets.UTF_8);
        } catch (Exception e) {
            tsLog = new java.io.StringWriter(); // 兜底：写不了就丢弃（绝不让日志异常打断补给）
        }
    }

    private static void logFile(String msg) {
        try {
            ensureTsLog();
            if (tsLog != null) {
                tsLog.write("[" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "] " + msg + "\n");
                tsLog.flush();
            }
        } catch (Exception ignored) {
        }
    }
}
