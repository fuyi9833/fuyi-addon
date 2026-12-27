package fuyi.modid.testfly.navigation;

import java.util.ArrayList;
import java.util.List;

/**
 * 航段走廊规则（纯逻辑，不 import Minecraft，可脱离游戏自测）。
 *
 * <p><b>用户要求</b>：规划出来的那条线，<b>全程</b>在它「垂直的截面」上都要离任何方块足够远 ——
 * 侧向（垂直于航向的水平方向）至少 2 格、上方 4 格、下方 1 格。线是东西走向时，就是
 * <b>南北两侧各 2 格内不得有方块，下方 1 格、上方 4 格内不得有方块</b>。
 *
 * <p><b>唯一豁免</b>：处于箱子正上方（将要降落开箱 / 开完箱起飞）时可以无约束 —— 由调用方用
 * {@link Waiver} 划出豁免区。落在豁免区里的线格直接跳过截面校验；注意豁免的是「离方块多远」，
 * 不是「可以穿方块」：体积（碰撞箱/轮廓/流体）校验任何情况下都照做。
 *
 * <p>截面按<b>行进轴</b>决定（本模块只允许六方向单步，所以每一步只有一个轴）：
 * <ul>
 *   <li>东西向（X 轴）→ 截面 = 南北(Z) ±lateral × 竖直 [-down, +up]</li>
 *   <li>南北向（Z 轴）→ 截面 = 东西(X) ±lateral × 竖直 [-down, +up]</li>
 *   <li>上下（Y 轴）→ 垂直于它的面是水平面 → 东西南北各 ±lateral 的方框</li>
 * </ul>
 * 竖直段不套用「上 up / 下 down」：线的方向就是竖直，前方由路径自身逐格保证（每个线格都被
 * 体积校验过）。
 */
public final class FlightCorridor {
    /** 单步的行进轴（东西 / 上下 / 南北）。 */
    public enum Axis {
        X("东西"),
        Y("上下"),
        Z("南北");

        private final String label;
        Axis(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    /** 相对线格的偏移。 */
    public record Offset(int dx, int dy, int dz) {}

    /** 豁免区：返回 true 的格不套用走廊截面规则（箱子正上方：降落开箱 / 开完起飞）。 */
    @FunctionalInterface
    public interface Waiver {
        boolean waived(int x, int y, int z);
    }

    /** 不豁免任何格。 */
    public static final Waiver NONE = (x, y, z) -> false;

    /**
     * 箱子正上方（唯一豁免场景之一）：水平 ±radius、竖直不限。
     * 对应「将要降落开箱」与「开完箱子要起飞」——两者都在箱子正上方，可以无约束。
     */
    public static Waiver aboveChest(int x, int z, int radius) {
        return (px, py, pz) -> Math.abs(px - x) <= radius && Math.abs(pz - z) <= radius;
    }

    /**
     * 起飞点所在半边柱：水平 ±radius、且不低于起飞点（起飞离场段无约束，绝不往回下方放行）。
     */
    public static Waiver abovePoint(int x, int y, int z, int radius) {
        return (px, py, pz) -> Math.abs(px - x) <= radius && Math.abs(pz - z) <= radius && py >= y;
    }

    /** 两个豁免区取并集。 */
    public static Waiver union(Waiver a, Waiver b) {
        if (a == null || a == NONE) return b == null ? NONE : b;
        if (b == null || b == NONE) return a;
        return (x, y, z) -> a.waived(x, y, z) || b.waived(x, y, z);
    }

    private final int lateral;
    private final int up;
    private final int down;
    private final int bodyHeight;
    /**
     * ★2.3.6：三个轴的截面偏移表**预计算一次**。
     *
     * <p>为什么（性能，规则一个字不变）：A* 的每条边都要查两个端点的截面，而 {@code section(axis)}
     * 原来**每次调用都 new ArrayList + 约 30 个 Offset 记录 + List.copyOf**；每个节点最多 6 条边
     * → 每节点约 370 个临时对象。实测（2.3.5 日志）80000 个节点要烧 6 秒 ≈ **12 µs/节点**、
     * 每 tick 只推进 ~660 个节点 → 节点上限还没探完就被 `PLAN_TOTAL_TIMEOUT` 掐掉，
     * 于是"路径算不出来"被误判成"规则下没有合规路径"，一串箱子被冤枉跳过。
     */
    private final List<Offset> secX;
    private final List<Offset> secY;
    private final List<Offset> secZ;
    private final List<Offset> bodyVolume;

    public FlightCorridor(int lateral, int up, int down, int bodyHeight) {
        this.lateral = Math.max(0, lateral);
        this.up = Math.max(0, up);
        this.down = Math.max(0, down);
        this.bodyHeight = Math.max(1, bodyHeight);
        List<Offset> x = new ArrayList<>(), y = new ArrayList<>(), z = new ArrayList<>();
        for (int dz = -this.lateral; dz <= this.lateral; dz++) {
            for (int dy = -this.down; dy <= this.up; dy++) {
                if (dz == 0 && dy == 0) continue;   // 线格本身由体积校验负责
                x.add(new Offset(0, dy, dz));
            }
        }
        for (int dx = -this.lateral; dx <= this.lateral; dx++) {
            for (int dy = -this.down; dy <= this.up; dy++) {
                if (dx == 0 && dy == 0) continue;
                z.add(new Offset(dx, dy, 0));
            }
        }
        for (int dx = -this.lateral; dx <= this.lateral; dx++) {
            for (int dz = -this.lateral; dz <= this.lateral; dz++) {
                if (dx == 0 && dz == 0) continue;
                y.add(new Offset(dx, 0, dz));
            }
        }
        this.secX = List.copyOf(x);
        this.secY = List.copyOf(y);
        this.secZ = List.copyOf(z);
        List<Offset> b = new ArrayList<>(this.bodyHeight);
        for (int dy = 0; dy < this.bodyHeight; dy++) b.add(new Offset(0, dy, 0));
        this.bodyVolume = List.copyOf(b);
    }

    /** 旧行为（只要求身体体积内没有方块）：侧向 0、上方只留身体高度、下方 0。 */
    public static FlightCorridor bodyOnly(int bodyHeight) {
        return new FlightCorridor(0, Math.max(1, bodyHeight) - 1, 0, bodyHeight);
    }

    public int lateral() { return lateral; }
    public int up() { return up; }
    public int down() { return down; }
    public int bodyHeight() { return bodyHeight; }

    /** 是否只是「体积规则」（三个净空全为 0）——用于日志判断要不要提走廊。 */
    public boolean isBodyOnly() {
        return lateral == 0 && up == bodyHeight - 1 && down == 0;
    }

    /** 单步的行进轴；不是「单轴单步」则返回 null（调用方按非法边处理）。 */
    public static Axis axisOf(int dx, int dy, int dz) {
        if (dx != 0 && dy == 0 && dz == 0) return Axis.X;
        if (dz != 0 && dx == 0 && dy == 0) return Axis.Z;
        if (dy != 0 && dx == 0 && dz == 0) return Axis.Y;
        return null;
    }

    public static Axis axisBetween(GridPathPlanner.Cell from, GridPathPlanner.Cell to) {
        return axisOf(to.x() - from.x(), to.y() - from.y(), to.z() - from.z());
    }

    /** 身体体积：线格本身 + 其上方 bodyHeight-1 格（预计算，别在热路径里 new）。 */
    public List<Offset> body() {
        return bodyVolume;
    }

    /** 垂直于航向的截面：这些格必须同样「真正空」（无碰撞、无轮廓、无流体）。预计算，无分配。 */
    public List<Offset> section(Axis axis) {
        return switch (axis) {
            case X -> secX;
            case Z -> secZ;
            case Y -> secY;
        };
    }

    /** 截面格数（日志/自测用）。 */
    public int sectionSize(Axis axis) {
        return section(axis).size();
    }

    /** 人类可读的净空描述，用于日志与设置说明。 */
    public String describe() {
        if (isBodyOnly()) return "仅体积（无走廊净空要求）";
        return "侧向±" + lateral + "、上方" + up + "、下方" + down;
    }
}
