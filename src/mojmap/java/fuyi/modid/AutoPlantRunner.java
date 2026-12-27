package fuyi.modid;

import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import fuyi.modid.supply.SlotUtil;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import java.util.*;

/**
 * 自动种植 / 收获 runner。
 *
 * <p>行为：
 *  - 开启后先扫描附近「可种植地块」（空农田 = FARMLAND 且上方为空气；地狱疣 = SOUL_SAND 且上方为空气），
 *    用选定种子逐个种上；土豆/胡萝卜直接种它们自身（其种子物品就是自身）。
 *  - 种子消耗一空则清空种植队列，转入「只收获」模式。
 *  - 之后循环：检测成熟作物（小麦/胡萝卜/土豆/甜菜 age==max；地狱疣 age==3），寻路过去，
 *    用锄头右击打谷收获（作物重置 age0 = 自动重新种上），地狱疣用手/任意物品右击收获。
 *  - 不支持南瓜/西瓜（其茎与果实机制不同，本模块直接排除）。
 *
 * <p>交互严格复刻开宝库模板：先 {@code sendLook} 朝面中心瞄准数 tick，再 {@code sendBlockInteract}
 * 发右击包（已自带摆臂包），避免同 tick 发 look+interact 被 Grim 拒。移动复用 {@link BaritoneBridge#pathNear}。
 */
public class AutoPlantRunner {
    private static AutoPlantRunner instance;

    public static AutoPlantRunner getInstance() {
        if (instance == null) {
            instance = new AutoPlantRunner();
        }
        return instance;
    }

    private final Minecraft client = Minecraft.getInstance();

    // ---- 配置（由模块 setting 推入）----
    private int radius = 16;
    private AutoPlant.PlantType chosen = AutoPlant.PlantType.AUTO;
    private boolean enabled = false;

    // ---- 运行态 ----
    private final List<BlockPos> plantTargets = new ArrayList<>();
    private final List<BlockPos> harvestTargets = new ArrayList<>();
    private int scanTimer = 0;
    private static final int SCAN_INTERVAL = 12; // 每 12 tick 全扫一次候选列表

    private BlockPos current = null;
    private boolean currentIsPlant = false;
    private int aimTimer = 0;
    private final Map<BlockPos, Integer> attempts = new HashMap<>();
    private final Set<BlockPos> giveUp = new HashSet<>();

    private AutoPlant.PlantType resolved = null;
    private boolean warnedNoType = false;
    private static final double REACH = 4.2; // 方块交互可达距离（小于生存 4.5 留余量）

    public void configure(int radius, AutoPlant.PlantType type) {
        this.radius = radius;
        this.chosen = type;
    }

    public void start() {
        enabled = true;
        reset();
        if (!BaritoneBridge.present()) {
            ChatUtils.info("§e[fuyi] 未检测到 Baritone：自动种植将只处理你走近（reach 内）的方块，建议安装 Baritone 以自动寻路。");
        }
        ChatUtils.info("§a[fuyi] 自动种植已启动。");
    }

    public void stop() {
        enabled = false;
        cancelPath();
        reset();
        ChatUtils.info("§c[fuyi] 自动种植已停止。");
    }

    public void status() {
        if (!enabled) {
            ChatUtils.info("§c[fuyi] 自动种植未运行。");
            return;
        }
        ChatUtils.info("§a[fuyi] 自动种植：类型=" + (resolved == null ? chosen : resolved)
                + " 待种=" + plantTargets.size() + " 待收=" + harvestTargets.size()
                + (current == null ? "" : " 当前目标=" + (currentIsPlant ? "种植@" : "收获@") + current));
    }

    private void reset() {
        plantTargets.clear();
        harvestTargets.clear();
        current = null;
        aimTimer = 0;
        attempts.clear();
        giveUp.clear();
        scanTimer = 0;
        resolved = null;
        warnedNoType = false;
    }

    private void cancelPath() {
        BaritoneBridge.cancel(BaritoneBridge.getPrimary());
    }

    public void tick() {
        if (!enabled) {
            return;
        }
        LocalPlayer p = client.player;
        if (p == null || client.level == null) {
            return;
        }
        if (client.screen != null) {
            return; // 不在任何 GUI 时运行（避免误触）
        }

        if (resolved == null) {
            resolved = resolveType(p);
            if (resolved == null) {
                if (!warnedNoType) {
                    ChatUtils.info("§c[fuyi] 无法确定作物类型：背包无种子且附近无作物。请携带种子，或在设置里选择作物类型。");
                    warnedNoType = true;
                }
                return;
            }
        }

        if (--scanTimer <= 0) {
            scan(p);
            scanTimer = SCAN_INTERVAL;
        }

        if (current == null) {
            pickTarget(p);
        }
        if (current == null) {
            cancelPath(); // 无活可干，停步等待作物生长
            return;
        }

        // 目标仍有效？
        if (!isValidTarget(p, current, currentIsPlant)) {
            current = null;
            return;
        }

        BlockHitResult hit = buildHit(current);
        Vec3 fp = hit.getLocation();
        Vec3 eye = p.getEyePosition();
        double dist = eye.distanceTo(fp);
        boolean reachable = dist <= REACH;

        if (!reachable) {
            Object b = BaritoneBridge.getPrimary();
            if (b != null) {
                if (!BaritoneBridge.isPathing(b)) {
                    BaritoneBridge.pathNear(b, current, 2);
                }
            } else {
                // 无 Baritone：只处理玩家自己走近的方块，放弃当前（避免卡死）
                giveUp.add(current);
                current = null;
            }
            return;
        }

        cancelPath();

        // 持对应物品
        if (currentIsPlant) {
            if (!SlotUtil.ensureHolding(client, p, resolved.seed)) {
                plantTargets.clear();
                current = null;
                ChatUtils.info("§c[fuyi] 种子（" + resolved.toString() + "）已耗尽，停止种植，转入只收获。");
                return;
            }
        } else {
            if (resolved.nether) {
                // 手持地狱疣右击成熟地狱疣可触发收获并重置 age0，且不消耗手持地狱疣
                SlotUtil.ensureHolding(client, p, Items.NETHER_WART);
            } else {
                if (!ensureHoe(client, p)) {
                    ChatUtils.info("§c[fuyi] 背包没有锄头，无法收获作物。请携带任意锄头。");
                    current = null;
                    return;
                }
            }
        }

        // 两阶段：先瞄准数 tick，再发交互（避免同 tick look+interact 被 Grim 拒）
        sendLookTo(p, fp);
        aimTimer++;
        final int AIM = 3, WAIT = 4;
        if (aimTimer < AIM + WAIT) {
            return;
        }

        DV.of(McApi.class).sendBlockInteract(p, InteractionHand.MAIN_HAND, hit);
        current = null;
        aimTimer = 0;
    }

    /** 全扫一次，重建种植 / 收获候选列表（已放弃的块跳过）。 */
    private void scan(LocalPlayer p) {
        plantTargets.clear();
        harvestTargets.clear();
        Level w = client.level;
        BlockPos c = p.blockPosition();
        int r = radius;
        boolean nether = resolved.nether;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dy = -2; dy <= 2; dy++) {
                    BlockPos pos = c.offset(dx, dy, dz);
                    if (giveUp.contains(pos)) {
                        continue;
                    }
                    BlockState s = w.getBlockState(pos);
                    if (nether) {
                        if (s.is(Blocks.SOUL_SAND) && w.getBlockState(pos.above()).isAir()) {
                            plantTargets.add(pos);
                        } else if (isMatureWart(s)) {
                            harvestTargets.add(pos);
                        }
                    } else {
                        if (s.is(Blocks.FARMLAND) && w.getBlockState(pos.above()).isAir()) {
                            plantTargets.add(pos);
                        } else if (isMatureCropOf(s, resolved)) {
                            harvestTargets.add(pos);
                        }
                    }
                }
            }
        }
    }

    /** 从候选中选最近的、当前仍有效的目标：先种满空农田，再收获成熟作物。 */
    private void pickTarget(LocalPlayer p) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        boolean bestPlant = false;

        for (BlockPos pos : plantTargets) {
            if (giveUp.contains(pos) || !isValidTarget(p, pos, true)) {
                continue;
            }
            double d = p.blockPosition().distSqr(pos);
            if (d < bestD) {
                bestD = d;
                best = pos;
                bestPlant = true;
            }
        }
        if (best == null) {
            for (BlockPos pos : harvestTargets) {
                if (giveUp.contains(pos) || !isValidTarget(p, pos, false)) {
                    continue;
                }
                double d = p.blockPosition().distSqr(pos);
                if (d < bestD) {
                    bestD = d;
                    best = pos;
                    bestPlant = false;
                }
            }
        }
        if (best != null) {
            current = best;
            currentIsPlant = bestPlant;
            aimTimer = 0;
            int tries = attempts.merge(best, 1, Integer::sum);
            if (tries > 8) {
                giveUp.add(best); // 反复失败（如被墙永久挡住）放弃该块
                current = null;
            }
        }
    }

    private boolean isValidTarget(LocalPlayer p, BlockPos pos, boolean isPlant) {
        Level w = client.level;
        BlockState s = w.getBlockState(pos);
        if (isPlant) {
            if (resolved.nether) {
                return s.is(Blocks.SOUL_SAND) && w.getBlockState(pos.above()).isAir();
            }
            return s.is(Blocks.FARMLAND) && w.getBlockState(pos.above()).isAir();
        }
        if (resolved.nether) {
            return isMatureWart(s);
        }
        return isMatureCropOf(s, resolved);
    }

    /** 指定类型的作物是否成熟（age 达该方块最大值）。 */
    private boolean isMatureCropOf(BlockState s, AutoPlant.PlantType t) {
        Block b = s.getBlock();
        int age = s.getValue(CropBlock.AGE); // 所有作物方块共用 CropBlock.AGE 属性
        if (t == AutoPlant.PlantType.WHEAT && b == Blocks.WHEAT) return age >= 7;
        if (t == AutoPlant.PlantType.CARROT && b == Blocks.CARROTS) return age >= 7;
        if (t == AutoPlant.PlantType.POTATO && b == Blocks.POTATOES) return age >= 7;
        if (t == AutoPlant.PlantType.BEETROOT && b == Blocks.BEETROOTS) return age >= 3;
        return false;
    }

    private boolean isMatureWart(BlockState s) {
        return s.getBlock() == Blocks.NETHER_WART
                && s.getValue(NetherWartBlock.AGE) >= 3; // 地狱疣最大 age = 3
    }

    /** 朝目标方块顶面中心构造交互 hit（与开宝库模板一致：面中心 + 顶面偏移）。 */
    private BlockHitResult buildHit(BlockPos pos) {
        Direction side = Direction.UP;
        Vec3 center = Vec3.atCenterOf(pos);
        Vec3 facePoint = center.add(0, 0.5, 0); // 顶面中心
        return new BlockHitResult(facePoint, side, pos, false);
    }

    /** 朝面中心发旋转包（携带正确 yaw/pitch，Grim 校验的是它收到的包）。 */
    private void sendLookTo(LocalPlayer p, Vec3 fp) {
        Vec3 eye = p.getEyePosition();
        double dx = fp.x - eye.x;
        double dy = fp.y - eye.y;
        double dz = fp.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        float pitch = Mth.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
        p.setYRot(yaw);
        p.setXRot(pitch);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), yaw, pitch, p.onGround());
    }

    /** 确保主手持任意锄头（标签匹配），找不到则 false。 */
    private boolean ensureHoe(Minecraft client, LocalPlayer p) {
        if (p.getMainHandItem().is(ItemTags.HOES)) {
            return true;
        }
        var inv = p.getInventory();
        int sel = DV.of(McApi.class).getSelectedSlot(inv);
        for (int h = 0; h <= 8; h++) {
            if (inv.getItem(h).is(ItemTags.HOES)) {
                if (h != sel) {
                    DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot(), p.onGround());
                    DV.of(McApi.class).setSelectedSlot(inv, h);
                }
                return true;
            }
        }
        for (int i = 9; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).is(ItemTags.HOES)) {
                client.gameMode.handleContainerInput(p.inventoryMenu.containerId,
                        SlotUtil.screenSlot(i), sel, ContainerInput.SWAP, p);
                return true;
            }
        }
        return false;
    }

    /** 解析实际作物类型（AUTO 时按背包种子数量推断，否则按附近已有作物推断）。 */
    private AutoPlant.PlantType resolveType(LocalPlayer p) {
        if (chosen != AutoPlant.PlantType.AUTO) {
            return chosen;
        }
        Map<AutoPlant.PlantType, Integer> counts = new EnumMap<>(AutoPlant.PlantType.class);
        for (ItemStack st : DV.of(McApi.class).getMainStacks(p.getInventory())) {
            Item it = st.getItem();
            if (it == Items.WHEAT_SEEDS) {
                counts.merge(AutoPlant.PlantType.WHEAT, st.getCount(), Integer::sum);
            } else if (it == Items.CARROT) {
                counts.merge(AutoPlant.PlantType.CARROT, st.getCount(), Integer::sum);
            } else if (it == Items.POTATO) {
                counts.merge(AutoPlant.PlantType.POTATO, st.getCount(), Integer::sum);
            } else if (it == Items.BEETROOT_SEEDS) {
                counts.merge(AutoPlant.PlantType.BEETROOT, st.getCount(), Integer::sum);
            } else if (it == Items.NETHER_WART) {
                counts.merge(AutoPlant.PlantType.NETHER_WART, st.getCount(), Integer::sum);
            }
        }
        AutoPlant.PlantType best = null;
        int bestC = 0;
        for (var e : counts.entrySet()) {
            if (e.getValue() > bestC) {
                bestC = e.getValue();
                best = e.getKey();
            }
        }
        if (best != null) {
            return best;
        }
        return detectNearbyType(p);
    }

    private AutoPlant.PlantType detectNearbyType(LocalPlayer p) {
        Level w = client.level;
        BlockPos c = p.blockPosition();
        int r = Math.min(radius, 12);
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dy = -2; dy <= 2; dy++) {
                    BlockState s = w.getBlockState(c.offset(dx, dy, dz));
                    Block b = s.getBlock();
                    if (b == Blocks.WHEAT || b == Blocks.CARROTS || b == Blocks.POTATOES || b == Blocks.BEETROOTS) {
                        return switch (b == Blocks.WHEAT ? 0 : b == Blocks.CARROTS ? 1 : b == Blocks.POTATOES ? 2 : 3) {
                            case 0 -> AutoPlant.PlantType.WHEAT;
                            case 1 -> AutoPlant.PlantType.CARROT;
                            case 2 -> AutoPlant.PlantType.POTATO;
                            default -> AutoPlant.PlantType.BEETROOT;
                        };
                    }
                    if (b == Blocks.NETHER_WART) {
                        return AutoPlant.PlantType.NETHER_WART;
                    }
                    if (b == Blocks.SOUL_SAND) {
                        return AutoPlant.PlantType.NETHER_WART;
                    }
                    if (b == Blocks.FARMLAND) {
                        return AutoPlant.PlantType.WHEAT;
                    }
                }
            }
        }
        return null;
    }
}
