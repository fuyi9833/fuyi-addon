package fuyi.modid.testfly.navigation;

import java.util.*;

/**
 * Incremental, bounded 6-neighbour A*. World access stays on the calling (client) thread.
 *
 * <p><b>拐弯代价</b>（用户要求"若无必要尽量少拐弯"）：搜索状态是「格 + 进来方向」，每次转向都要
 * 额外付 {@link #turnPenalty}。没有这项时拐弯是免费的 —— 等长的「阶梯路」和「直走+换层的干净路」
 * 代价完全相同，A* 会随手给出阶梯（实测古城里出现过 137 格 / 43 段 / 42 个拐弯的路径）；
 * 加上代价后，只要多绕一点就能少拐几个弯的路会胜出。
 */
public final class GridPathPlanner {
    public record Cell(int x, int y, int z) {
        public Cell add(int dx, int dy, int dz) { return new Cell(x + dx, y + dy, z + dz); }
        public double distance(Cell b) {
            return Math.abs((double) x - b.x) + 1.35 * Math.abs((double) y - b.y) + Math.abs((double) z - b.z);
        }
    }
    public interface Space {
        boolean loaded(Cell cell);
        boolean clear(Cell cell);
        boolean edgeClear(Cell from, Cell to);
        /**
         * 走廊规则（用户要求）：这条边的两个端点，在垂直于该步行进方向的截面上必须离任何方块
         * 足够远（侧向≥2 / 上4 / 下1）。默认不额外约束，由 {@code WorldSpace} 按
         * {@link FlightCorridor} 实现；豁免区（箱子正上方降落/起飞）由实现自己判定。
         */
        default boolean corridorClear(Cell from, Cell to) { return true; }

        /**
         * 终点入边白名单：默认全放行。上层用它强制「必须从正上方竖直进入终点」——
         * 只能从侧面接近的目标直接判不可达（用户规则：不从侧面接近箱子，要从正上方掉落）。
         */
        default boolean goalEntryAllowed(Cell goal, Cell from) { return true; }

        /**
         * ★2.6.207（用户 2026-10-30）：受保护的箱子列（x/z 与箱子相同、y ≥ 悬停格）。
         * 路径**最后一次水平进入**该列时不允许来自箱子正面；在列内竖直移动、或从正面进入后
         * 再横向离开（离开即清零），都不算「从正面到达」。默认不启用。
         */
        default boolean guardedColumn(Cell cell) { return false; }

        /** 该步是否「从箱子正面水平进入受保护列」（只在 {@link #guardedColumn(Cell)} 为真时有意义）。 */
        default boolean frontEntry(Cell from, Cell to) { return false; }
    }
    public enum Status { SEARCHING, FOUND, FRONTIER, UNREACHABLE, LIMIT }
    public record Result(Status status, List<Cell> path, int expanded) {}

    /**
     * 搜索节点 = 格 + 进来方向（0 = 起点/无方向，1..6 = 六方向之一的相反数配对见 {@link #isOpposite}）
     * + 「当前这一段在受保护箱列内、且是从正面进来的」标记。
     *
     * <p>标记只在 {@link Space#guardedColumn(Cell)} 为真的列内保持：在列内竖直移动时原样传递；
     * 水平离开列即清零；从列外水平进入时按 {@link Space#frontEntry(Cell, Cell)} 重新置位。
     * 终点入边若仍带着这个标记 → 说明最后是从正面进列并一路降下来的，直接判非法。
     */
    /**
     * {@code turnLocked} 表示最后一步刚发生转向。此时下一步只允许沿当前方向直行，
     * 从搜索树层禁止“相邻两格连续转向”的锯齿路线。
     */
    private record Node(Cell cell, int dir, boolean fromFront, boolean turnLocked) {}
    private record Entry(Node node, double g, double f, long order) {}

    /** 六方向（顺序固定：+X -X +Z -Z +Y -Y；状态码 = 下标 + 1，同轴正反相邻成对）。 */
    private static final int[][] DIRECTIONS = {{1,0,0},{-1,0,0},{0,0,1},{0,0,-1},{0,1,0},{0,-1,0}};
    private static final double STEP_XZ = 1.0;
    private static final double STEP_Y = 1.35;

    /**
     * 拐弯代价（等效于"愿意为少拐一个弯多飞几格"）。0 = 旧行为（拐弯免费，会给出阶梯路）。
     * 由 {@code ChestTest} 的「拐弯代价」设置写入，方便实机调；默认 1.5。
     */
    public static double turnPenalty = 1.5;
    /** 掉头（180° 反向）代价：必须明显高于拐弯，避免原地来回抖。 */
    public static double reversePenalty = 4.0;
    /**
     * ★2026-09-24 新增：启发式权重（weighted A*），{@code f = g + weight × h}。
     *
     * <p>1.0 = 精确（保证最短，但长航段要探的格子数按"半径的立方"涨 —— 实测 49/60 格航段
     * 探满两万格还没摸到终点）；&gt;1 = 朝终点冲，探的格子数骤降、路径可能比最短多一两个拐点。
     * 由 {@code ChestTest} 的「搜索启发权重」设置写入，默认 1.5。
     */
    public static double heuristicWeight = 1.0;

    private final Space space;
    private final Cell start;
    private final Set<Cell> goals;
    /** ★2.6.108：非 final —— 撞上限后可以"提上限接着算"，不必重建重算（见 {@link #raiseLimit(int)}）。 */
    private int maxNodes;
    private final int horizontalRange, minY, maxY;
    private final PriorityQueue<Entry> open = new PriorityQueue<>(Comparator.comparingDouble(Entry::f)
        .thenComparingDouble(e -> -e.g()).thenComparingLong(Entry::order));
    private final Map<Node, Double> costs = new HashMap<>();
    private final Map<Node, Node> parents = new HashMap<>();
    private final Set<Node> closed = new HashSet<>();
    private Cell frontier;
    private double frontierH = Double.POSITIVE_INFINITY;
    private Node frontierNode;
    private int expanded;
    private long sequence;
    private Result result;
    /**
     * ★2.6.110（用户 2026-10-22："将搜索的过程可视化"）：**探索轨迹**（环形缓冲，只留最近
     * {@value #TRAIL_MAX} 个扩展格），供 {@code ChestTest} 用白框画出来。
     * 每个扩展只多一次数组写入，对搜索速度无可见影响。
     */
    private static final int TRAIL_MAX = 4096;
    private final Cell[] trail = new Cell[TRAIL_MAX];
    private int trailCount;

    /** ★2.6.110：探索轨迹数组（环形，前 {@link #trailSize()} 项有效）。 */
    public Cell[] trail() { return trail; }

    /** ★2.6.110：轨迹里有效格数（≤ {@value #TRAIL_MAX}）。 */
    public int trailSize() { return Math.min(trailCount, TRAIL_MAX); }

    public GridPathPlanner(Space space, Cell start, Collection<Cell> goals, int maxNodes,
                           int horizontalRange, int minY, int maxY) {
        this.space = space;
        this.start = start;
        this.goals = Set.copyOf(goals);
        this.maxNodes = maxNodes;
        this.horizontalRange = horizontalRange;
        this.minY = minY;
        this.maxY = maxY;
        Node root = new Node(start, 0, false, false);
        if (goals.isEmpty() || !space.loaded(start) || !space.clear(start)) {
            result = new Result(Status.UNREACHABLE, List.of(), 0);
        } else {
            costs.put(root, 0.0);
            open.add(new Entry(root, 0, heuristicWeight * heuristic(start), sequence++));
        }
    }

    /**
     * ★2.6.108（用户 2026-10-22 原话："为什么重算呢？不应该 10 万算不出来就加到 20 万、30 万吗？"）：
     * **提高节点上限、接着算** —— `open` / `closed` / `costs` / `parents` 全部保留，已经探过的部分不再重探。
     *
     * <p>以前 `maxNodes` 是构造参数（final），撞上限只能 `new GridPathPlanner(...)` 从头再来，
     * 于是"加到 20 万"实际是把 10 万格的活重做一遍：2.6.107 实跑 18:45:55–18:46:05 那 10 秒里
     * 两轮共 100,000 + 146,590 ≈ 24.6 万次扩展，其中约 10 万是纯重复。
     */
    public void raiseLimit(int newMax) {
        if (newMax <= maxNodes) return;
        maxNodes = newMax;
        // 撞上限那一下返回的 LIMIT 结果被缓存在 result 里 → 清掉，step() 才会接着往下算。
        if (result != null && result.status() == Status.LIMIT) result = null;
    }

    /** ★2.6.108：当前节点上限（日志用）。 */
    public int maxNodes() { return maxNodes; }

    /**
     * ★2.6.120（用户 2026-10-23 原话："划出一段连接玩家和竖井格的线段，
     * 当搜索到达上限时仍旧没有达到竖井，那么选择这条线段上与寻路可达的格子的最远交点"）：
     *
     * <p>本方法**不重新搜索**。它只在已经生成过（costs 里有父链）的格子里，找
     * <b>沿 start→goal 线段投影最远、且离线不超过 maxPerp 格</b>的那一格，
     * 再把从起点到它的合法路径原样取出来。用于"A* 撞节点上限、但已经探到一段
     * 可走区域"时先飞过去，到了那里再悬停重规划，而不是当场判不可达。
     *
     * <p>为什么用 costs 而不是只信 closed：生成子节点时已经验过 loaded/clear/edge/
     * corridor，父链就是一条合法路径；closed 里还包含"弹出来后才发现不 clear"的格。
     * 这里仍再验一次 loaded/clear，保证落点本身能待。
     *
     * @param goal      线段另一端（竖井目标格）
     * @param maxPerp   允许离线段的垂直距离（格）
     * @param minCells  至少要走这么多格才值得单独飞一程
     * @return 到最远交点的路径；没有合格交点时 null
     */
    public Result farthestReachableOnSegment(Cell goal, double maxPerp, int minCells) {
        if (goal == null) return null;
        double dx = (double) goal.x - start.x;
        double dy = (double) goal.y - start.y;
        double dz = (double) goal.z - start.z;
        double len2 = dx * dx + dy * dy + dz * dz;
        if (len2 < 1e-9) return null;

        Node best = null;
        double bestT = -1.0;
        double bestPerp = Double.POSITIVE_INFINITY;
        double bestG = Double.POSITIVE_INFINITY;
        for (Map.Entry<Node, Double> e : costs.entrySet()) {
            Node node = e.getKey();
            Cell c = node.cell();
            double px = (double) c.x() - start.x;
            double py = (double) c.y() - start.y;
            double pz = (double) c.z() - start.z;
            double t = (px * dx + py * dy + pz * dz) / len2;
            if (t <= 0.02 || t > 1.0 + 1e-9) continue;
            double qx = px - t * dx;
            double qy = py - t * dy;
            double qz = pz - t * dz;
            double perp = Math.sqrt(qx * qx + qy * qy + qz * qz);
            if (perp > maxPerp) continue;
            // 同一投影位置优先选离线更近的；再相同则选 g 更小的那条父链。
            boolean better = best == null
                || t > bestT + 1e-6
                || (Math.abs(t - bestT) <= 1e-6
                    && (perp < bestPerp - 1e-9
                        || (Math.abs(perp - bestPerp) <= 1e-9 && e.getValue() < bestG)));
            if (!better) continue;
            if (!space.loaded(c) || !space.clear(c)) continue;
            best = node;
            bestT = t;
            bestPerp = perp;
            bestG = e.getValue();
        }
        if (best == null) return null;

        List<Cell> path = pathTo(best);
        if (path.size() < Math.max(2, minCells)) return null;
        return new Result(Status.FOUND, List.copyOf(path), expanded);
    }

    /** 从根到某个已生成节点的父链（起点在 index 0）。 */
    private List<Cell> pathTo(Node last) {
        List<Cell> path = new ArrayList<>();
        for (Node n = last; n != null; n = parents.get(n)) path.add(n.cell());
        Collections.reverse(path);
        return path;
    }

    /** 单步代价：基础步长 + 转向附加（同向不加，拐弯加 {@link #turnPenalty}，掉头加 {@link #reversePenalty}）。 */
    public static double stepCost(int dirIndex, int prevDirState) {
        double base = DIRECTIONS[dirIndex][1] == 0 ? STEP_XZ : STEP_Y;
        int now = dirIndex + 1;
        if (prevDirState == 0 || now == prevDirState) return base;
        return base + (isOpposite(now, prevDirState) ? reversePenalty : turnPenalty);
    }

    /** 两个状态码是否互为反向（同轴正反相邻成对：(1,2)=X、(3,4)=Z、(5,6)=Y）。 */
    private static boolean isOpposite(int a, int b) {
        return a != b && (a - 1) / 2 == (b - 1) / 2;
    }

    /** maxNanos is a per-tick budget, not a wall-clock timeout for the whole search. */
    public Result step(int nodeBudget, long maxNanos) {
        if (result != null) return result;
        long began = System.nanoTime();
        int steps = 0;
        while (!open.isEmpty() && steps < nodeBudget && System.nanoTime() - began < maxNanos) {
            Entry cur = open.poll();
            // Never mutate entries already in PriorityQueue (decrease-key uses a new immutable entry).
            if (cur.g() > costs.getOrDefault(cur.node(), Double.POSITIVE_INFINITY) || !closed.add(cur.node())) continue;
            Cell c = cur.node().cell();
            if (!space.loaded(c) || !space.clear(c)) continue;
            if (goals.contains(c)) return finish(Status.FOUND, cur.node());
            expanded++;
            steps++;
            trail[(trailCount++) % TRAIL_MAX] = c;   // ★2.6.110：记进探索轨迹（白框可视化用）
            // Budget exhausted mid-search: a reachable-but-unexplored frontier means "ask again later".
            if (expanded >= maxNodes) return finishFrontierOr(Status.LIMIT);
            for (int i = 0; i < DIRECTIONS.length; i++) {
                int[] d = DIRECTIONS[i];
                Cell n = c.add(d[0], d[1], d[2]);
                // Belt and braces: the 6-neighbour table is the only source of edges, and this
                // assertion guarantees no slanted edge can ever enter the tree.
                if (!isSingleAxisStep(c, n)) continue;
                if (n.y < minY || n.y > maxY || Math.abs((long) n.x - start.x) > horizontalRange
                    || Math.abs((long) n.z - start.z) > horizontalRange) continue;
                if (!space.loaded(n)) {
                    // Touching unknown space means "cannot conclude": remember the best frontier so the
                    // caller retries (or walks closer) instead of being told the goal is unreachable.
                    double h = heuristic(c);
                    if (h < frontierH) { frontier = c; frontierH = h; frontierNode = cur.node(); }
                    continue;
                }
                boolean fromFront = childFromFront(cur.node(), n);
                int childDir = i + 1;
                boolean turnNow = cur.node().dir() != 0 && childDir != cur.node().dir();
                if (cur.node().turnLocked() && turnNow) continue;
                Node child = new Node(n, childDir, fromFront, turnNow);
                if (closed.contains(child) || !space.clear(n) || !space.edgeClear(c, n)) continue;
                // 走廊净空：不满足「垂直截面上离任何方块足够远」的边一律不走（豁免区由实现放行）。
                if (!space.corridorClear(c, n)) continue;
                // 终点入边：默认全放行；ChestTest 用它强制「只能从正上方竖直进入目标格」。
                // ★2.6.207：若终点仍在「从正面进列」的那一段里，也判非法 —— 只允许最后从
                //   其余三个面进入箱列；正面进列后先横穿出去再折返（标记已清零）仍然合法。
                if (goals.contains(n) && (!space.goalEntryAllowed(n, c) || fromFront)) continue;
                double g = cur.g() + stepCost(i, cur.node().dir());
                if (g + 1e-9 < costs.getOrDefault(child, Double.POSITIVE_INFINITY)) {
                    costs.put(child, g);
                    parents.put(child, cur.node());
                    open.add(new Entry(child, g, g + heuristicWeight * heuristic(n), sequence++));
                }
            }
        }
        if (open.isEmpty()) return finishFrontierOr(Status.UNREACHABLE);
        return new Result(Status.SEARCHING, List.of(), expanded);
    }

    /**
     * ★2.6.207：子节点的「正面进列」标记。
     * <ul>
     *   <li>子格不在受保护列内 → 已经横向离开箱子列，清零；</li>
     *   <li>父格也在列内 → 列内只可能是竖直移动，标记原样传递；</li>
     *   <li>父格在列外 → 这一步是水平进入列，按 {@link Space#frontEntry(Cell, Cell)} 判定。</li>
     * </ul>
     */
    private boolean childFromFront(Node parent, Cell child) {
        if (!space.guardedColumn(child)) return false;
        if (space.guardedColumn(parent.cell())) return parent.fromFront();
        return space.frontEntry(parent.cell(), child);
    }

    private double heuristic(Cell c) {
        double best = Double.POSITIVE_INFINITY;
        for (Cell goal : goals) best = Math.min(best, c.distance(goal));
        return best;
    }
    private Result finishFrontierOr(Status fallback) {
        return frontierNode == null ? (result = new Result(fallback, List.of(), expanded))
            : finish(Status.FRONTIER, frontierNode);
    }
    private Result finish(Status status, Node last) {
        List<Cell> path = new ArrayList<>();
        for (Node n = last; n != null; n = parents.get(n)) path.add(n.cell());
        Collections.reverse(path);
        return result = new Result(status, List.copyOf(path), expanded);
    }

    /**
     * The only legal edge: a single step along exactly one axis (east/west/north/south/up/down).
     * Diagonals and multi-cell jumps are rejected, which is what keeps the flight path free of
     * slanted movement. Spaces should enforce this in {@code edgeClear}.
     */
    public static boolean isSingleAxisStep(Cell a, Cell b) {
        int dx = Math.abs(a.x() - b.x());
        int dy = Math.abs(a.y() - b.y());
        int dz = Math.abs(a.z() - b.z());
        return dx + dy + dz == 1;
    }

    /** Only coalesce collinear grid edges: never cut through a corner or combine vertical and horizontal motion. */
    public static List<Cell> corners(List<Cell> path) {
        if (path.size() < 3) return List.copyOf(path);
        List<Cell> out = new ArrayList<>();
        out.add(path.getFirst());
        for (int i = 1; i + 1 < path.size(); i++) {
            Cell a = path.get(i - 1), b = path.get(i), c = path.get(i + 1);
            if (b.x - a.x != c.x - b.x || b.y - a.y != c.y - b.y || b.z - a.z != c.z - b.z) out.add(b);
        }
        out.add(path.getLast());
        return List.copyOf(out);
    }

    /** 路径里的方向变化次数（含掉头）——自测/日志用。 */
    public static int directionChanges(List<Cell> path) {
        int turns = 0;
        for (int i = 1; i + 1 < path.size(); i++) {
            Cell a = path.get(i - 1), b = path.get(i), c = path.get(i + 1);
            if (b.x - a.x != c.x - b.x || b.y - a.y != c.y - b.y || b.z - a.z != c.z - b.z) turns++;
        }
        return turns;
    }
}
