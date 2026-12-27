package fuyi.modid.testfly.navigation;

import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;

import java.util.HashMap;
import java.util.Map;

/**
 * Adapts the live client world to the planner. Every query is read-only and runs on the
 * client thread, and unloaded chunks are reported as unknown rather than as free space.
 *
 * <p>Strictness (per requirement): a node is usable only when the whole body volume is
 * <b>genuinely open</b>. Solid blocks and incomplete blocks (slab / stair / chest / fence / pane /
 * snow layer / sculk vein / plant / torch …) as well as fluids all count as obstacles, so the
 * route has to go around them instead of clipping through.
 *
 * <p><b>走廊规则</b>（用户要求）：除了体积之外，路径<b>全程</b>还要满足
 * {@link FlightCorridor} 的净空要求 —— 垂直于航向的截面上离任何方块至少两格（侧向 ±2）、
 * 上方 4 格、下方 1 格。唯一豁免是目标箱正上方（将要降落开箱 / 开完箱起飞），由构造时传入的
 * {@link FlightCorridor.Waiver} 划定：落在豁免区里的线格跳过截面校验，体积校验照做。
 *
 * <p>规划期间世界视为静态：同一个实例会对「格是否真空」做缓存（性能考虑，截面一次要查几十格）。
 * 换一次规划必须新建实例，别把实例留到世界变化之后。
 */
public final class WorldSpace implements GridPathPlanner.Space {
    /** 单格真空判定的缓存上限（超过就清空，避免长时间规划无限涨）。 */
    private static final int FREE_CACHE_MAX = 400_000;
    /** ★2.3.6 体格/截面/区块的三个缓存上限（同上，超了清空）。 */
    private static final int CLEAR_CACHE_MAX = 400_000;
    private static final int SECTION_CACHE_MAX = 400_000;
    private static final int CHUNK_CACHE_MAX = 65_536;

    private final MinecraftClient mc;
    private final FlightCorridor corridor;
    private final FlightCorridor.Waiver waiver;
    private final int bodyHeight;
    private final Map<Long, Boolean> freeCache = new HashMap<>();
    /**
     * ★2.3.6：把「体格是否为空」（{@link #clear}）、「截面是否为空」（{@link #sectionFree}，按轴存 2 bit）、
     * 「区块是否已加载」都记忆化。
     *
     * <p>动机（实测数据）：A* 每条边会重复问这些判定（`clear(to)` 一条边里被算两遍、截面 29 格 ×2 端点），
     * 2.3.5 实测 80000 节点烧 6 秒（≈12 µs/节点、每 tick 只 660 节点），主因是**热路径里反复重建截面表 + 重复查格**；
     * 记忆化后同样的规则、同样的结果，每个节点只剩几次 map 命中的成本。
     */
    private final Map<Long, Boolean> clearCache = new HashMap<>();
    private final Map<Long, Byte> sectionState = new HashMap<>();   // 每轴 2 bit：0=未知 1=通 2=堵
    private final Map<Long, Boolean> chunkLoadedCache = new HashMap<>();
    private final BlockPos.Mutable probe = new BlockPos.Mutable();

    /** 只查体积（旧行为）：不套用任何走廊净空。 */
    public WorldSpace(MinecraftClient mc, int bodyHeight) {
        this(mc, FlightCorridor.bodyOnly(bodyHeight), FlightCorridor.NONE);
    }

    /** 查体积 + 走廊净空，不设豁免区。 */
    public WorldSpace(MinecraftClient mc, FlightCorridor corridor) {
        this(mc, corridor, FlightCorridor.NONE);
    }

    /** 查体积 + 走廊净空，并给出豁免区（目标箱正上方、起飞列）。 */
    public WorldSpace(MinecraftClient mc, FlightCorridor corridor, FlightCorridor.Waiver waiver) {
        this.mc = mc;
        this.corridor = corridor == null ? FlightCorridor.bodyOnly(3) : corridor;
        this.waiver = waiver == null ? FlightCorridor.NONE : waiver;
        this.bodyHeight = this.corridor.bodyHeight();
    }

    public FlightCorridor corridor() { return corridor; }

    @Override
    public boolean loaded(GridPathPlanner.Cell cell) {
        if (mc.world == null) return false;
        if (cell.y() < mc.world.getBottomY() || cell.y() + bodyHeight > mc.world.getTopYInclusive()) return false;
        long ck = ((long) (cell.x() >> 4) << 32) ^ ((cell.z() >> 4) & 0xFFFFFFFFL);
        Boolean hit = chunkLoadedCache.get(ck);
        if (hit != null) return hit;
        boolean v = mc.world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4);
        if (chunkLoadedCache.size() >= CHUNK_CACHE_MAX) chunkLoadedCache.clear();
        chunkLoadedCache.put(ck, v);
        return v;
    }

    @Override
    public boolean clear(GridPathPlanner.Cell cell) {
        long key = BlockPos.asLong(cell.x(), cell.y(), cell.z());
        Boolean hit = clearCache.get(key);
        if (hit != null) return hit;
        boolean v = true;
        // ★2.3.28（用户："规划线从两个半砖围住的一格中穿过，导致卡住"）：
        //   原来这里只查"bodyHeight 格空气"（每格 cellFree）——**脚下的半砖/台阶不在被查的格子里**，
        //   它把地面抬高 0.5，实际净空只有 1.5，人（1.8 高）根本站不进去，可规划器认为通。
        //   现在把"脚下那一块的碰撞顶面"算进来：净空必须 ≥ 1.8。
        if (v && !floorFits(cell.x(), cell.y(), cell.z())) v = false;
        for (int dy = 0; dy < bodyHeight && v; dy++) {
            v = cellFree(cell.x(), cell.y() + dy, cell.z());
        }
        if (clearCache.size() >= CLEAR_CACHE_MAX) clearCache.clear();
        clearCache.put(key, v);
        return v;
    }

    /** 玩家站立高度（格）。 */
    private static final double PLAYER_HEIGHT = 1.8;

    /**
     * 用户 2026-10-03 原话："**踩不实的方块不挖干什么？没有不挖的理由。**"（2026-10-05 应用到开箱通道）。
     *
     * <p><b>掉落通道专用</b>：只要该格**没有碰撞箱、且不是流体**就算能过 —— 幽匿脉络 / 雪层 / 花 /
     * 火把 / 地毯这类"无碰撞但占位"的方块，**不许**把整只箱子判成"正上方有遮挡"而跳过。
     * 规划器那份严格判据（{@link BlockPolicy}，要求连 outline 也空）**一个字没动** —— 那是 2.3.28
     * 用户点名要的（"规划线从两个半砖围住的一格中穿过，导致卡住"）。
     */
    public boolean passableForDrop(GridPathPlanner.Cell cell) {
        for (int dy = 0; dy < bodyHeight; dy++) {
            BlockPos probe = new BlockPos(cell.x(), cell.y() + dy, cell.z());
            if (!mc.world.isChunkLoaded(probe.getX() >> 4, probe.getZ() >> 4)) return false;
            var st = mc.world.getBlockState(probe);
            if (!st.getFluidState().isEmpty()) return false;
            if (!st.getCollisionShape(mc.world, probe).isEmpty()) return false;
        }
        return true;
    }

    /**
     * ★2.3.28：脚下那一块的**碰撞顶面**（半砖 0.5 / 台阶 0.5~1）抬高了地面 → 从"顶面"往上必须还有
     * {@value #PLAYER_HEIGHT} 格；不够就必须判"站不进去"（否则规划线会从两半砖夹的一格里穿过）。
     */
    private boolean floorFits(int x, int y, int z) {
        BlockPos below = new BlockPos(x, y - 1, z);
        var st = mc.world.getBlockState(below);
        var shape = st.getCollisionShape(mc.world, below);
        if (shape.isEmpty()) return true;                     // 脚下是空气：无抬高
        double top = shape.getMax(net.minecraft.util.math.Direction.Axis.Y);
        return top + PLAYER_HEIGHT <= bodyHeight + 1.0e-6;     // 净空（bodyHeight 格）够 1.8 才放行
    }

    /**
     * Adjacent cells are only connected along a single axis. Because both endpoint volumes are
     * fully free and the step is one block, the swept volume equals their union — so a legal edge
     * can never pass through a block, and a slanted or multi-cell edge is refused outright.
     */
    @Override
    public boolean edgeClear(GridPathPlanner.Cell from, GridPathPlanner.Cell to) {
        if (!GridPathPlanner.isSingleAxisStep(from, to)) return false;
        return clear(from) && clear(to);
    }

    /**
     * 走廊净空：这一步的行进轴上，两个端点的垂直截面都要离任何方块足够远。
     * 豁免区里的端点直接跳过（「处于箱子上方将要降落开箱 / 开完箱起飞」时无约束）。
     * 拐点格会被两个方向的边各查一次（进、出），所以拐弯处两个截面都被约束到。
     */
    @Override
    public boolean corridorClear(GridPathPlanner.Cell from, GridPathPlanner.Cell to) {
        if (corridor.isBodyOnly()) return true;
        FlightCorridor.Axis axis = FlightCorridor.axisBetween(from, to);
        if (axis == null) return true;   // 非单轴步：交给 edgeClear 拒绝，这里不重复报
        if (!waived(from) && !sectionFree(from, axis)) return false;
        if (!waived(to) && !sectionFree(to, axis)) return false;
        return true;
    }

    private boolean waived(GridPathPlanner.Cell cell) {
        return waiver.waived(cell.x(), cell.y(), cell.z());
    }

    /** 截面（垂直于 axis）全部为真空？★2.3.6：结果按 (格, 轴) 记忆化（同一格会被相邻的边反复问到）。 */
    private boolean sectionFree(GridPathPlanner.Cell cell, FlightCorridor.Axis axis) {
        long key = BlockPos.asLong(cell.x(), cell.y(), cell.z());
        int shift = axis.ordinal() * 2;
        Byte st = sectionState.get(key);
        if (st != null) {
            int known = (st >> shift) & 3;
            if (known == 1) return true;
            if (known == 2) return false;
        }
        boolean free = true;
        for (FlightCorridor.Offset off : corridor.section(axis)) {
            if (!cellFree(cell.x() + off.dx(), cell.y() + off.dy(), cell.z() + off.dz())) { free = false; break; }
        }
        if (sectionState.size() >= SECTION_CACHE_MAX) { sectionState.clear(); st = null; }
        byte nv = (byte) ((st == null ? 0 : st) | ((free ? 1 : 2) << shift));
        sectionState.put(key, nv);
        return free;
    }

    /**
     * 单格是否真空（不含身体高度）——用于"悬停格周边有没有对位空间"这类单格探测。
     * 与体积/走廊判定同源（碰撞箱空 + 轮廓空 + 无流体 + 区块已加载）。
     */
    public boolean freeCell(int x, int y, int z) {
        return cellFree(x, y, z);
    }

    /** One cell of the body volume: no collision, no outline, no fluid. Unloaded = not free. */
    private boolean cellFree(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        Boolean hit = freeCache.get(key);
        if (hit != null) return hit;
        boolean free = probeFree(x, y, z);
        if (freeCache.size() >= FREE_CACHE_MAX) freeCache.clear();
        freeCache.put(key, free);
        return free;
    }

    private boolean probeFree(int x, int y, int z) {
        if (mc.world == null) return false;
        // 未加载的区块不能断言为空（保守）：走廊探测可能跨到没加载的列，宁可当阻碍。
        if (!mc.world.isChunkLoaded(x >> 4, z >> 4)) return false;
        probe.set(x, y, z);
        BlockState state = mc.world.getBlockState(probe);
        if (state.isAir()) return true;   // 快路径：走廊探测绝大多数命中这里
        return BlockPolicy.free(
            state.getCollisionShape(mc.world, probe).isEmpty(),
            state.getOutlineShape(mc.world, probe).isEmpty(),
            !state.getFluidState().isEmpty());
    }

    /** Rejection reason for the first blocking cell of the volume (logs / diagnostics). */
    public String blockedReason(GridPathPlanner.Cell cell) {
        for (int dy = 0; dy < bodyHeight; dy++) {
            String why = blockedAt(cell.x(), cell.y() + dy, cell.z());
            if (why != null) return "y+" + dy + " 处 " + why;
        }
        return null;
    }

    /**
     * 走廊截面上第一个阻碍的原因（没阻碍返回 null）。规划失败时用来把「是严格净空没路」
     * 还是「真被封死」讲清楚。
     */
    public String corridorBlockedReason(GridPathPlanner.Cell cell, FlightCorridor.Axis axis) {
        for (FlightCorridor.Offset off : corridor.section(axis)) {
            int x = cell.x() + off.dx(), y = cell.y() + off.dy(), z = cell.z() + off.dz();
            String why = blockedAt(x, y, z);
            if (why != null) return describeOffset(off) + "：" + why;
        }
        return null;
    }

    private static String describeOffset(FlightCorridor.Offset off) {
        if (off.dx() == 0 && off.dz() == 0) {
            return (off.dy() > 0 ? "正中上方 " : "正中下方 ") + Math.abs(off.dy()) + " 格";
        }
        return "侧向偏移(" + off.dx() + "," + off.dy() + "," + off.dz() + ")";
    }

    /** 三个轴向的截面是否通畅，拼成一行日志。 */
    public String corridorReport(GridPathPlanner.Cell cell) {
        StringBuilder sb = new StringBuilder();
        for (FlightCorridor.Axis axis : FlightCorridor.Axis.values()) {
            String why = corridorBlockedReason(cell, axis);
            sb.append(axis).append("向=").append(why == null ? "通" : why).append("；");
        }
        return sb.toString();
    }

    /** 单格阻碍原因；真空返回 null。 */
    private String blockedAt(int x, int y, int z) {
        if (mc.world == null) return "世界未加载";
        if (!mc.world.isChunkLoaded(x >> 4, z >> 4)) return "区块未加载";
        probe.set(x, y, z);
        BlockState state = mc.world.getBlockState(probe);
        boolean collisionEmpty = state.getCollisionShape(mc.world, probe).isEmpty();
        boolean outlineEmpty = state.getOutlineShape(mc.world, probe).isEmpty();
        boolean hasFluid = !state.getFluidState().isEmpty();
        if (BlockPolicy.free(collisionEmpty, outlineEmpty, hasFluid)) return null;
        return state.getBlock().getName().getString()
            + "（" + BlockPolicy.rejectReason(collisionEmpty, outlineEmpty, hasFluid) + "）";
    }
}
