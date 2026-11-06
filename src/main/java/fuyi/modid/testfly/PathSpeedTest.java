package fuyi.modid.testfly;

import fuyi.modid.Addon;
import fuyi.modid.testfly.navigation.FlightCorridor;
import fuyi.modid.testfly.navigation.GridPathPlanner;
import fuyi.modid.testfly.navigation.WorldSpace;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;

import java.util.ArrayList;
import java.util.List;

/**
 * ★2.6.126（用户 2026-10-23 原话）："开启时不规划，记录钻石块放置的位置，按快捷键开始规划，
 * 规划过程可视化，把那半途的两个箱子也标出来，规划的路线颜色严格按照古城飞行来，完全一模一样！"
 *
 * <p><b>只规划、不飞、不挖</b>。
 * <ol>
 *   <li>开启：只**记录**——扫最近的钻石块（半径 200），并按「玩家 → 钻石块」直线三等分，
 *       记下 1/3、2/3 两点最近的箱子（就是出城那两段接力用的箱子），只打日志、不规划；</li>
 *   <li>按「开始规划」快捷键：才真正从玩家当前位置规划过去（与古城飞行同一条 6 邻 A* + 走廊规则）；</li>
 *   <li>可视化：搜索过程 = 白框（与古城飞行同一个白色）；路线 = 水平红 / 爬升橙 / 下降金；
 *       目标 = 绿框；两个中途箱子 = 青绿框 —— **颜色与古城飞行逐位相同**。</li>
 * </ol>
 */
public class PathSpeedTest extends Module {

    // ===== 与古城飞行（ChestTest）逐位相同的颜色 =====
    private static final Color C_CLIMB = new Color(255, 130, 0, 255);
    private static final Color C_FLY = new Color(255, 0, 0, 255);
    private static final Color C_DESCEND = new Color(255, 215, 0, 255);
    private static final Color C_TARGET = new Color(0, 255, 100, 255);
    private static final Color C_SEARCH = new Color(255, 255, 255, 210);
    private static final Color C_PRE = new Color(0, 255, 170, 160);

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Integer> radius = sgGeneral.add(new IntSetting.Builder()
        .name("扫描半径")
        .description("以玩家为中心找钻石块（diamond_block）的水平半径（格）。")
        .defaultValue(200).min(8).max(400).sliderRange(16, 256)
        .build()
    );

    private final Setting<Integer> maxNodes = sgGeneral.add(new IntSetting.Builder()
        .name("节点上限")
        .description("单次规划最多扩展多少节点（到顶就停，报失败）。")
        .defaultValue(200_000).min(1_000).max(2_000_000).sliderRange(10_000, 500_000)
        .build()
    );

    private final Setting<Boolean> showSearch = sgGeneral.add(new BoolSetting.Builder()
        .name("显示搜索过程")
        .description("把 A* 探索过的格子画成白色框（与古城飞行同一个白色）。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> showPath = sgGeneral.add(new BoolSetting.Builder()
        .name("显示路线")
        .description("画出规划出来的路线：水平红 / 爬升橙 / 下降金；目标绿框；中途箱子青绿框。")
        .defaultValue(true)
        .build()
    );

    /** ★2.6.126：开启只记录，按这个键才开始规划。 */
    private final Setting<Keybind> startBind = sgGeneral.add(new KeybindSetting.Builder()
        .name("开始规划")
        .description("按下这个键，才从玩家当前位置规划到记录下的钻石块。")
        .defaultValue(Keybind.none())
        .action(this::startPlannedSearch)
        .build()
    );

    private final List<BlockPos> diamonds = new ArrayList<>();
    private final List<BlockPos> chests = new ArrayList<>();
    private BlockPos target;
    /** 出城三段接力用的那两个箱子（1/3、2/3 点最近的箱子）。 */
    private final List<BlockPos> relayChests = new ArrayList<>();

    private GridPathPlanner planner;
    private long startNanos;
    private int totalNodes;
    private int ticks;
    private boolean finished;
    private List<GridPathPlanner.Cell> resultPath;

    public PathSpeedTest() {
        super(Addon.CATEGORY, "路径测速",
            "只规划不飞：开启只记录（最近的钻石块 + 半途两个接力箱子），按「开始规划」才规划，并可视化搜索过程与路线。");
    }

    @Override
    public void onActivate() {
        planner = null;
        finished = false;
        resultPath = null;
        diamonds.clear();
        chests.clear();
        relayChests.clear();
        target = null;
        totalNodes = 0;
        ticks = 0;
        if (mc.player == null || mc.world == null) return;

        BlockPos p = mc.player.getBlockPos();
        long t0 = System.nanoTime();
        scan(p.getX(), p.getY(), p.getZ(), radius.get());
        long scanMs = (System.nanoTime() - t0) / 1_000_000L;

        if (diamonds.isEmpty()) {
            warning("半径 %d 格里没找到钻石块（diamond_block）→ 没有可规划的目标。", radius.get());
            return;
        }
        // ★2.6.126：**按节点数**取最近——A* 最便宜的路径 = 最少方块步（拐弯另加代价），
        //   曼哈顿距离常把"直线看着近、实际要绕很远"的钻石块挑出来（实跑 19:15 那局 6.4 个方块步
        //   水平距离相近的两块，规划起来差一大截）。这里用 |dx|+1.35|dy|+|dz|（与规划器 heuristic 同口径）。
        GridPathPlanner.Cell me = new GridPathPlanner.Cell(p.getX(), p.getY(), p.getZ());
        double bestC = Double.MAX_VALUE;
        for (BlockPos q : diamonds) {
            double c = me.distance(new GridPathPlanner.Cell(q.getX(), q.getY(), q.getZ()));
            if (c < bestC) { bestC = c; target = q; }
        }
        // 与出城同一条算法：玩家 → 目标 直线三等分，取 1/3、2/3 点最近的箱子。
        BlockPos p1 = third(p, target, 1);
        BlockPos p2 = third(p, target, 2);
        BlockPos c1 = nearestChest(p1);
        BlockPos c2 = nearestChest(p2);
        if (c1 != null) relayChests.add(c1);
        if (c2 != null && !c2.equals(c1)) relayChests.add(c2);

        info("已记录（未规划）：钻石块 %d 个，最近 %s（规划代价 %.1f 步）；箱子 %d 个；扫描 %d ms",
            diamonds.size(), target.toShortString(), bestC, chests.size(), scanMs);
        info("中途两个接力箱子：1/3 点 %s → %s；2/3 点 %s → %s",
            p1.toShortString(), c1 == null ? "-" : c1.toShortString(),
            p2.toShortString(), c2 == null ? "-" : c2.toShortString());
        info("按「开始规划」键开始规划（规划过程白色可视化）。");
    }

    /** ★2.6.126：只记录，不规划。 */
    private void scan(int px, int py, int pz, int r) {
        int r2 = r * r;
        int cx0 = (px - r) >> 4, cx1 = (px + r) >> 4;
        int cz0 = (pz - r) >> 4, cz1 = (pz + r) >> 4;
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                if (!mc.world.isChunkLoaded(cx, cz)) continue;
                WorldChunk chunk = mc.world.getChunk(cx, cz);
                ChunkSection[] secs = chunk.getSectionArray();
                for (int si = 0; si < secs.length; si++) {
                    ChunkSection sec = secs[si];
                    if (sec == null || sec.isEmpty()) continue;
                    boolean hasDiamond = sec.hasAny(st -> st.isOf(Blocks.DIAMOND_BLOCK));
                    boolean hasChest = sec.hasAny(st -> st.isOf(Blocks.CHEST) || st.isOf(Blocks.TRAPPED_CHEST));
                    if (!hasDiamond && !hasChest) continue;
                    int baseY = chunk.getBottomY() + (si << 4);
                    for (int x = 0; x < 16; x++) {
                        for (int y = 0; y < 16; y++) {
                            for (int z = 0; z < 16; z++) {
                                int wx = (cx << 4) + x, wy = baseY + y, wz = (cz << 4) + z;
                                int dx = wx - px, dz = wz - pz;
                                if (dx * dx + dz * dz > r2) continue;
                                var st = sec.getBlockState(x, y, z);
                                BlockPos q = new BlockPos(wx, wy, wz);
                                if (hasDiamond && st.isOf(Blocks.DIAMOND_BLOCK)) diamonds.add(q);
                                else if (hasChest && (st.isOf(Blocks.CHEST) || st.isOf(Blocks.TRAPPED_CHEST))) chests.add(q);
                            }
                        }
                    }
                }
            }
        }
    }

    /** 玩家 → 目标 直线的第 k/3 点。 */
    private static BlockPos third(BlockPos from, BlockPos to, int k) {
        double t = k / 3.0;
        return new BlockPos((int) Math.round(from.getX() + (to.getX() - from.getX()) * t),
            (int) Math.round(from.getY() + (to.getY() - from.getY()) * t),
            (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * t));
    }

    private BlockPos nearestChest(BlockPos q) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos c : chests) {
            double d = Math.sqrt(Math.pow(c.getX() + 0.5 - q.getX(), 2)
                + Math.pow(c.getY() + 1.0 - q.getY(), 2)
                + Math.pow(c.getZ() + 0.5 - q.getZ(), 2));
            if (d < bestD) { bestD = d; best = c; }
        }
        return best;
    }

    /** ★2.6.126：按快捷键才开始 —— 用与古城飞行完全相同的搜索（6 邻 A* + 走廊 2/2/1 + 加权 1.5）。 */
    private void startPlannedSearch() {
        if (target == null || mc.player == null || mc.world == null) {
            warning("还没有记录到钻石块（先开一次本模块记录位置）。");
            return;
        }
        BlockPos p = mc.player.getBlockPos();
        GridPathPlanner.turnPenalty = 1.5;
        GridPathPlanner.heuristicWeight = 1.5;
        GridPathPlanner.Cell start = new GridPathPlanner.Cell(p.getX(), p.getY(), p.getZ());
        GridPathPlanner.Cell goal = new GridPathPlanner.Cell(target.getX(), target.getY(), target.getZ());
        int bottom = Math.max(mc.world.getBottomY(), start.y() - 96);
        int top = Math.min(mc.world.getTopYInclusive(), start.y() + 96);
        planner = new GridPathPlanner(
            new WorldSpace(mc, new FlightCorridor(2, 2, 1, 2), FlightCorridor.NONE),
            start, List.of(goal), maxNodes.get(), 220, bottom, top);
        startNanos = System.nanoTime();
        totalNodes = 0;
        ticks = 0;
        finished = false;
        resultPath = null;
        info("开始规划：%s → %s（顶点 %d 格；走廊 侧向±2/上2/下1，加权 1.5）",
            start.toString(), goal.toString(), (int) Math.sqrt(p.getSquaredDistance(target)));
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (planner == null || finished) return;
        ticks++;
        GridPathPlanner.Result res = planner.step(20_000, 8_000_000L);
        totalNodes = res.expanded();
        if (res.status() == GridPathPlanner.Status.SEARCHING) {
            if (ticks % 20 == 0) {
                long ms = (System.nanoTime() - startNanos) / 1_000_000L;
                info("规划中：已探 %d 节点 / %d ms（%.0f 节点/秒）", totalNodes, ms,
                    ms > 0 ? totalNodes * 1000.0 / ms : 0.0);
            }
            return;
        }
        finished = true;
        long ms = (System.nanoTime() - startNanos) / 1_000_000L;
        double perSec = ms > 0 ? totalNodes * 1000.0 / ms : 0.0;
        if (res.status() == GridPathPlanner.Status.FOUND) {
            resultPath = res.path();
            info("✅ 规划完成：路径 %d 格 / 拐点 %d 个；%d 节点 / %d ms（%.0f 节点/秒）",
                res.path().size(), GridPathPlanner.corners(res.path()).size(), totalNodes, ms, perSec);
        } else {
            info("❌ 规划结束（%s）：%d 节点 / %d ms（%.0f 节点/秒）",
                res.status(), totalNodes, ms, perSec);
        }
    }

    @Override
    public void onDeactivate() {
        planner = null;
        finished = true;
        resultPath = null;
    }

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        // 目标（钻石块）：绿框 —— 与古城飞行的目标箱同色
        if (target != null) event.depthRenderer.blockLines(target.getX(), target.getY(), target.getZ(), C_TARGET, 0);
        // 半途两个接力箱子：青绿框 —— 与古城飞行的"预规划队列"同色
        for (BlockPos c : relayChests) {
            event.depthRenderer.blockLines(c.getX(), c.getY(), c.getZ(), C_PRE, 0);
        }
        // 搜索过程：白框
        if (showSearch.get() && planner != null) {
            GridPathPlanner.Cell[] trail = planner.trail();
            int n = planner.trailSize();
            int step = Math.max(1, n / 1200);
            for (int i = 0; i < n; i += step) {
                GridPathPlanner.Cell c = trail[i];
                if (c != null) event.depthRenderer.blockLines(c.x(), c.y(), c.z(), C_SEARCH, 0);
            }
        }
        // 路线：水平红 / 爬升橙 / 下降金（与古城飞行同一套颜色）
        if (!showPath.get() || resultPath == null) return;
        for (int i = 0; i + 1 < resultPath.size(); i++) {
            GridPathPlanner.Cell a = resultPath.get(i);
            GridPathPlanner.Cell b = resultPath.get(i + 1);
            Color c = (b.y() == a.y()) ? C_FLY : (b.y() > a.y() ? C_CLIMB : C_DESCEND);
            event.depthRenderer.line(a.x() + 0.5, a.y() + 0.5, a.z() + 0.5,
                b.x() + 0.5, b.y() + 0.5, b.z() + 0.5, c);
        }
    }
}
