package fuyi.modid.testfly.navigation;

/**
 * Decides whether a single cell is allowed on a flight path.
 *
 * <p>Policy (deliberately strict — the caller asked for it): a cell is usable only if it is
 * genuinely open space. Anything that is a solid block, a fluid, <b>or an incomplete block</b>
 * (slab, stair, chest, fence, pane, snow layer, sculk vein, plant, torch …) is an obstacle that
 * the route has to go around. So a cell qualifies only when it has no collision, no visible
 * outline, and no fluid.
 *
 * <p>Pure logic, no Minecraft types, so it is unit-tested directly.
 */
public final class BlockPolicy {
    private BlockPolicy() {}

    /**
     * ★2.6.169（用户 2026-10-26 铁证：起点诊断报三面不合格，其中两面只是贴墙的**幽匿脉络**——
     *   无碰撞箱、人能直接穿过，只因为"有外形轮廓"就被判死；第三面是 2 格外的深板岩圆石）：
     * **无碰撞箱的装饰方块不再算阻挡**（幽匿脉络、藤蔓、草、火把、地毯……）。
     * 判据只看碰撞箱 + 流体，不看 outline —— 人能过去就是能过去。
     *
     * @param collisionEmpty block state's collision shape is empty
     * @param outlineEmpty   block state's outline shape is empty（★2.6.169 起不再参与判定，保留形参）
     * @param hasFluid       block state carries a fluid (water / lava)
     */
    public static boolean free(boolean collisionEmpty, boolean outlineEmpty, boolean hasFluid) {
        return collisionEmpty && !hasFluid;
    }

    /** Human-readable reason a cell is rejected, for logs. */
    public static String rejectReason(boolean collisionEmpty, boolean outlineEmpty, boolean hasFluid) {
        if (hasFluid) return "流体";
        if (!collisionEmpty) return "实体/不完整方块（有碰撞箱）";
        return "";
    }
}
