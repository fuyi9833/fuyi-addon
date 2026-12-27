package fuyi.modid.testfly.navigation;

import java.util.*;
import java.util.function.ToDoubleBiFunction;
import java.util.function.ToDoubleFunction;

/**
 * 开链（固定起点、不回程）的目标访问顺序。
 *
 * <p>{@link #plan} 是启发式：最近邻构造 + 2-opt 局部搜索（一直保留，当精确算法的兜底与初值）。
 *
 * <p>★2.6.148（用户 2026-10-25："单城数箱子 小于15用Held-Karp，16到30用分支限界"）：
 * {@link #planExact} 按箱数选精确算法 ——
 * <ul>
 *   <li>n ≤ {@link #HELD_KARP_MAX}(15)：Held-Karp 动态规划，精确最优；</li>
 *   <li>16 ≤ n ≤ {@link #BRANCH_BOUND_MAX}(30)：分支限界，带墙钟闸门（超时就用已找到的最好解）；</li>
 *   <li>n &gt; 30：退回最近邻 + 2-opt。</li>
 * </ul>
 *
 * <p>★2.6.149（用户 2026-10-25："将竖井作为固定终点，如果规划足够优，那么可以直接规划过去不需要接力"）：
 * 可以给一个**固定终点**（竖井列，{@code toEnd}）。此时问题变成"起点固定 + 终点固定"的开放路径：
 * 距离矩阵里多一个虚拟节点（= 竖井），
 * <ul>
 *   <li>Held-Karp：收尾时改成 {@code min(dp[full][j] + d[j][竖井])}；</li>
 *   <li>分支限界：下界的最小生成树要把竖井节点一起算进去，终止时加上"最后一箱→竖井"；</li>
 *   <li>启发式初值：最近邻构造后只反转 {@code [1, n-2]} 区间，首尾（起点侧 / 竖井侧）不动。</li>
 * </ul>
 * 这样最后几箱自然落在竖井附近，出城就能直飞过去，不必再拿箱子当接力点。
 */
public final class VisitOrder {
    private VisitOrder() {}

    /** ★2.6.148：单城箱数 ≤ 这个值 → Held-Karp（2^15×15 ≈ 49 万状态、约 4 MB，几十毫秒）。 */
    public static final int HELD_KARP_MAX = 15;
    /** ★2.6.148：16..这个值 → 分支限界；再大就退回启发式。 */
    public static final int BRANCH_BOUND_MAX = 30;

    /** Deterministic nearest-neighbour + open-path 2-opt, with a fixed player origin (no return leg). */
    public static <T> List<T> plan(Collection<T> targets, Comparator<T> tieBreak,
                                   ToDoubleFunction<T> fromStart, ToDoubleBiFunction<T, T> distance) {
        List<T> remaining = new ArrayList<>(new LinkedHashSet<>(targets));
        remaining.sort(tieBreak);
        List<T> route = new ArrayList<>();
        while (!remaining.isEmpty()) {
            T last = route.isEmpty() ? null : route.getLast();
            int best = 0;
            double cost = Double.POSITIVE_INFINITY;
            for (int i = 0; i < remaining.size(); i++) {
                double d = last == null ? fromStart.applyAsDouble(remaining.get(i)) : distance.applyAsDouble(last, remaining.get(i));
                if (d < cost) { cost = d; best = i; }
            }
            route.add(remaining.remove(best));
        }
        // Symmetric metric; re-evaluate only the two changed edges, including end-of-open-path reversal.
        for (int pass = 0; pass < 32; pass++) {
            boolean improved = false;
            for (int i = 0; i < route.size() - 1; i++) {
                for (int j = i + 1; j < route.size(); j++) {
                    double before = i == 0 ? fromStart.applyAsDouble(route.get(i)) : distance.applyAsDouble(route.get(i - 1), route.get(i));
                    double after = i == 0 ? fromStart.applyAsDouble(route.get(j)) : distance.applyAsDouble(route.get(i - 1), route.get(j));
                    if (j + 1 < route.size()) {
                        before += distance.applyAsDouble(route.get(j), route.get(j + 1));
                        after += distance.applyAsDouble(route.get(i), route.get(j + 1));
                    }
                    if (after + 1e-7 < before) {
                        Collections.reverse(route.subList(i, j + 1));
                        improved = true;
                    }
                }
            }
            if (!improved) break;
        }
        return List.copyOf(route);
    }

    /** ★2.6.148：自由终点版（向后兼容）。 */
    public static <T> List<T> planExact(Collection<T> targets, Comparator<T> tieBreak,
                                        ToDoubleFunction<T> fromStart, ToDoubleBiFunction<T, T> distance,
                                        long budgetMs) {
        return planExact(targets, tieBreak, fromStart, distance, null, budgetMs);
    }

    /**
     * ★2.6.148/2.6.149：按箱数选精确算法，可带**固定终点**（{@code toEnd != null} = 竖井）。
     *
     * @param toEnd    每箱到固定终点的代价（竖井）；null = 自由终点
     * @param budgetMs 分支限界的墙钟预算（毫秒），超时返回"已找到的最好解"（起步值就是启发式，
     *                 结果永远不会比启发式差）
     */
    public static <T> List<T> planExact(Collection<T> targets, Comparator<T> tieBreak,
                                        ToDoubleFunction<T> fromStart, ToDoubleBiFunction<T, T> distance,
                                        ToDoubleFunction<T> toEnd, long budgetMs) {
        List<T> items = new ArrayList<>(new LinkedHashSet<>(targets));
        items.sort(tieBreak);
        int n = items.size();
        boolean fixedEnd = toEnd != null;
        List<T> heuristic = fixedEnd
            ? planFixedEnd(items, fromStart, distance)
            : plan(items, tieBreak, fromStart, distance);
        if (n < 4) return heuristic;

        // 距离矩阵：0..n-1 = 箱子；n = 虚拟的"固定终点"（竖井），只有 fixedEnd 时存在。
        int dim = fixedEnd ? n + 1 : n;
        double[] startDist = new double[n];
        double[][] d = new double[dim][dim];
        for (int i = 0; i < n; i++) {
            startDist[i] = fromStart.applyAsDouble(items.get(i));
            for (int j = 0; j < n; j++) {
                d[i][j] = i == j ? 0.0 : distance.applyAsDouble(items.get(i), items.get(j));
            }
        }
        int endNode = fixedEnd ? n : -1;
        if (fixedEnd) {
            for (int i = 0; i < n; i++) {
                d[i][n] = toEnd.applyAsDouble(items.get(i));
                d[n][i] = d[i][n];
            }
            d[n][n] = 0.0;
        }

        int[] initial = new int[n];
        for (int i = 0; i < n; i++) initial[i] = items.indexOf(heuristic.get(i));
        double initialCost = orderCost(initial, startDist, d, endNode);

        int[] order;
        if (n <= HELD_KARP_MAX) {
            order = heldKarp(startDist, d, n, endNode);
        } else if (n <= BRANCH_BOUND_MAX) {
            order = branchAndBound(startDist, d, n, endNode, initial, initialCost,
                System.nanoTime() + Math.max(1L, budgetMs) * 1_000_000L);
        } else {
            order = initial;
        }
        if (order == null) return heuristic;
        List<T> out = new ArrayList<>(n);
        for (int idx : order) out.add(items.get(idx));
        return List.copyOf(out);
    }

    /** 固定终点的启发式初值：最近邻构造 + 只反转中间区间的 2-opt（首箱、末箱都不动）。 */
    private static <T> List<T> planFixedEnd(List<T> items, ToDoubleFunction<T> fromStart,
                                            ToDoubleBiFunction<T, T> distance) {
        List<T> remaining = new ArrayList<>(items);
        List<T> route = new ArrayList<>();
        while (!remaining.isEmpty()) {
            T last = route.isEmpty() ? null : route.getLast();
            int best = 0;
            double cost = Double.POSITIVE_INFINITY;
            for (int i = 0; i < remaining.size(); i++) {
                double dd = last == null ? fromStart.applyAsDouble(remaining.get(i))
                    : distance.applyAsDouble(last, remaining.get(i));
                if (dd < cost) { cost = dd; best = i; }
            }
            route.add(remaining.remove(best));
        }
        int m = route.size();
        for (int pass = 0; pass < 32; pass++) {
            boolean improved = false;
            for (int i = 1; i < m - 1; i++) {
                for (int j = i + 1; j < m - 1; j++) {
                    double before = distance.applyAsDouble(route.get(i - 1), route.get(i))
                        + distance.applyAsDouble(route.get(j), route.get(j + 1));
                    double after = distance.applyAsDouble(route.get(i - 1), route.get(j))
                        + distance.applyAsDouble(route.get(i), route.get(j + 1));
                    if (after + 1e-7 < before) {
                        Collections.reverse(route.subList(i, j + 1));
                        improved = true;
                    }
                }
            }
            if (!improved) break;
        }
        return route;
    }

    private static double orderCost(int[] order, double[] startDist, double[][] d, int endNode) {
        if (order.length == 0) return 0.0;
        double c = startDist[order[0]];
        for (int i = 0; i + 1 < order.length; i++) c += d[order[i]][order[i + 1]];
        if (endNode >= 0) c += d[order[order.length - 1]][endNode];
        return c;
    }

    // ==================================================================
    // Held-Karp（n ≤ HELD_KARP_MAX）：dp[mask][j] = 从起点出发、走完 mask、停在 j 的最短代价
    // ==================================================================

    private static int[] heldKarp(double[] startDist, double[][] d, int n, int endNode) {
        int full = 1 << n;
        double[] dp = new double[full * n];
        byte[] prev = new byte[full * n];      // 前驱 j（n ≤ 15，byte 够）
        Arrays.fill(dp, Double.POSITIVE_INFINITY);
        Arrays.fill(prev, (byte) -1);
        for (int j = 0; j < n; j++) dp[(1 << j) * n + j] = startDist[j];
        for (int mask = 1; mask < full; mask++) {
            for (int j = 0; j < n; j++) {
                if ((mask & (1 << j)) == 0) continue;
                double cur = dp[mask * n + j];
                if (cur == Double.POSITIVE_INFINITY) continue;
                for (int k = 0; k < n; k++) {
                    if ((mask & (1 << k)) != 0) continue;
                    int nm = mask | (1 << k);
                    double nc = cur + d[j][k];
                    if (nc < dp[nm * n + k]) {
                        dp[nm * n + k] = nc;
                        prev[nm * n + k] = (byte) j;
                    }
                }
            }
        }
        int last = 0;
        double best = Double.POSITIVE_INFINITY;
        for (int j = 0; j < n; j++) {
            double c = dp[(full - 1) * n + j];
            if (endNode >= 0) c += d[j][endNode];
            if (c < best) { best = c; last = j; }
        }
        int[] order = new int[n];
        int mask = full - 1, cur = last;
        for (int i = n - 1; i >= 0; i--) {
            order[i] = cur;
            int p = prev[mask * n + cur];
            mask &= ~(1 << cur);
            cur = p;
        }
        return order;
    }

    // ==================================================================
    // 分支限界（n ≤ BRANCH_BOUND_MAX）：DFS + 最小生成树下界 + 启发式初值 + 墙钟闸门
    // ==================================================================

    private static int[] branchAndBound(double[] startDist, double[][] d, int n, int endNode,
                                        int[] incumbent, double incumbentCost, long deadlineNanos) {
        int[] bestPath = incumbent.clone();
        double[] best = { incumbentCost };
        int[] path = new int[n];
        boolean[] used = new boolean[n];
        for (int s = 0; s < n; s++) {
            if (System.nanoTime() > deadlineNanos) break;
            if (startDist[s] + mstBound(d, n, used, s, endNode) >= best[0]) continue;
            used[s] = true;
            path[0] = s;
            dfs(1, s, startDist[s], d, n, endNode, used, path, best, bestPath, deadlineNanos);
            used[s] = false;
        }
        return bestPath;
    }

    private static void dfs(int depth, int last, double cost, double[][] d, int n, int endNode,
                            boolean[] used, int[] path, double[] best, int[] bestPath, long deadline) {
        if (cost >= best[0]) return;
        if (depth == n) {
            double total = cost + (endNode >= 0 ? d[last][endNode] : 0.0);
            if (total < best[0]) {
                best[0] = total;
                System.arraycopy(path, 0, bestPath, 0, n);
            }
            return;
        }
        if (System.nanoTime() > deadline) return;
        // 下界：剩下这些点 + 当前点 + （固定终点）必须连成一棵树 → 路径代价 ≥ 该集合的最小生成树
        if (cost + mstBound(d, n, used, last, endNode) >= best[0]) return;

        int m = n - depth;
        int[] cand = new int[m];
        int c = 0;
        for (int i = 0; i < n; i++) if (!used[i]) cand[c++] = i;
        for (int i = 1; i < m; i++) {           // 近的先走（插入排序，m ≤ 30）
            int v = cand[i], j = i - 1;
            while (j >= 0 && d[last][cand[j]] > d[last][v]) { cand[j + 1] = cand[j]; j--; }
            cand[j + 1] = v;
        }
        for (int i = 0; i < m; i++) {
            int nx = cand[i];
            double nc = cost + d[last][nx];
            if (nc >= best[0]) continue;
            if (System.nanoTime() > deadline) return;
            used[nx] = true;
            path[depth] = nx;
            dfs(depth + 1, nx, nc, d, n, endNode, used, path, best, bestPath, deadline);
            used[nx] = false;
        }
    }

    /**
     * {from} ∪ 所有未访问点 ∪（固定终点）的最小生成树代价（Prim，O(m²)）—— 开放路径的下界。
     * {@code endNode >= 0} 时把竖井节点也算进这棵树里。
     */
    private static double mstBound(double[][] d, int n, boolean[] used, int from, int endNode) {
        int m = 0;
        int[] nodes = new int[n + 1];
        boolean[] in = new boolean[n + 1];
        nodes[m++] = from;
        in[from] = true;
        for (int i = 0; i < n; i++) {
            if (!used[i] && !in[i]) { nodes[m++] = i; in[i] = true; }
        }
        if (endNode >= 0 && !in[endNode]) { nodes[m++] = endNode; in[endNode] = true; }
        if (m <= 1) return 0.0;
        boolean[] done = new boolean[n + 1];
        double[] minEdge = new double[n + 1];
        Arrays.fill(minEdge, Double.POSITIVE_INFINITY);
        done[from] = true;
        double total = 0.0;
        for (int i = 0; i < m; i++) minEdge[nodes[i]] = d[from][nodes[i]];
        for (int k = 1; k < m; k++) {
            int pick = -1;
            double bestE = Double.POSITIVE_INFINITY;
            for (int i = 0; i < m; i++) {
                int v = nodes[i];
                if (done[v]) continue;
                if (minEdge[v] < bestE) { bestE = minEdge[v]; pick = v; }
            }
            if (pick < 0) break;
            done[pick] = true;
            total += bestE;
            for (int i = 0; i < m; i++) {
                int v = nodes[i];
                if (!done[v] && d[pick][v] < minEdge[v]) minEdge[v] = d[pick][v];
            }
        }
        return total;
    }
}
