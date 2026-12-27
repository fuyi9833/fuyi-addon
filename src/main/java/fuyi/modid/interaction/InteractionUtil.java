package fuyi.modid.interaction;

import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/**
 * Drives the client block-break progress to mine the red candle.
 */
public class InteractionUtil {

    /**
     * 计算「朝向玩家」的可达破块面：取玩家与方块在主轴方向上的最大分量，返回该方块上「正对玩家」的那一面。
     * 例如玩家在方块东侧→敲其 WEST 面；玩家在方块上方→敲其 DOWN（底面）；下方→敲其 UP（顶面）。
     * 固定用 Direction.UP 会在玩家位于方块侧面/下方时让服务器判定「不可能从该视线位置破坏该面」
     * → Grim PositionBreakA（Tried to break a block face from an impossible eye position）。
     */
    public static Direction faceTowardPlayer(ClientPlayerEntity p, BlockPos pos) {
        BlockPos pp = p.getBlockPos();
        int ax = pos.getX() - pp.getX();
        int ay = pos.getY() - pp.getY();
        int az = pos.getZ() - pp.getZ();
        if (Math.abs(ay) >= Math.abs(ax) && Math.abs(ay) >= Math.abs(az)) {
            return ay > 0 ? Direction.DOWN : Direction.UP; // 方块在玩家上方→敲底面；在下方→敲顶面
        }
        if (Math.abs(ax) >= Math.abs(az)) {
            return ax > 0 ? Direction.WEST : Direction.EAST; // 方块在玩家东侧→敲西面
        }
        return az > 0 ? Direction.NORTH : Direction.SOUTH; // 方块在玩家南侧→敲北面
    }

    /**
     * Advances the break progress on the block at {@code pos}. Returns true once the
     * red candle is no longer present (i.e. it has been mined).
     */
    public static boolean breakBlock(MinecraftClient client, BlockPos pos) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null) {
            return false;
        }
        // 防御：对空气/液体发挖块包会触发 Grim AirLiquidBreak（"Breaking a block that cannot be broken"）。
        if (client.world.getBlockState(pos).isAir() || !client.world.getFluidState(pos).isEmpty()) {
            return true;
        }
        if (!client.world.getBlockState(pos).isOf(Blocks.RED_CANDLE)) {
            return true;
        }

        ClientPlayerInteractionManager im = client.interactionManager;
        if (im == null) {
            return false;
        }

        // 取「朝向玩家」的可达面，而非固定 UP（见 faceTowardPlayer 注释）。
        Direction side = faceTowardPlayer(player, pos);
        im.updateBlockBreakingProgress(pos, side);

        return !client.world.getBlockState(pos).isOf(Blocks.RED_CANDLE);
    }
}
