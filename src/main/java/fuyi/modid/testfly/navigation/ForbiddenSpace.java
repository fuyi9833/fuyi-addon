package fuyi.modid.testfly.navigation;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * ★2.6.117（用户 2026-10-22 原话："这条路径不能和原来的路径重合"）：
 * 把一组格子**禁掉**的搜索空间包装器 —— 其余判据（体积 / 走廊 / 边界 / 终点入边）**全部透传**给内层
 * {@link GridPathPlanner.Space}，只额外拒绝"落在禁行集合里"的格子和边。
 *
 * <p>用途：卡住以后"按原路退回上一个拐点、再从那里重新规划"时，禁止新路径复用刚才那条路
 * （否则起点还是原地、路还是那条，必然又撞同一堵墙）。
 */
public final class ForbiddenSpace implements GridPathPlanner.Space {

    private final GridPathPlanner.Space inner;
    private final Set<GridPathPlanner.Cell> blocked;

    public ForbiddenSpace(GridPathPlanner.Space inner, Collection<GridPathPlanner.Cell> blocked) {
        this.inner = inner;
        this.blocked = new HashSet<>(blocked);
    }

    @Override
    public boolean loaded(GridPathPlanner.Cell cell) {
        return inner.loaded(cell);
    }

    @Override
    public boolean clear(GridPathPlanner.Cell cell) {
        return !blocked.contains(cell) && inner.clear(cell);
    }

    @Override
    public boolean edgeClear(GridPathPlanner.Cell from, GridPathPlanner.Cell to) {
        return !blocked.contains(from) && !blocked.contains(to) && inner.edgeClear(from, to);
    }

    @Override
    public boolean corridorClear(GridPathPlanner.Cell from, GridPathPlanner.Cell to) {
        return inner.corridorClear(from, to);
    }

    @Override
    public boolean goalEntryAllowed(GridPathPlanner.Cell goal, GridPathPlanner.Cell from) {
        return inner.goalEntryAllowed(goal, from);
    }
}
