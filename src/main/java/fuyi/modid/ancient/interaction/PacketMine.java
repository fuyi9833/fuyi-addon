package fuyi.modid.ancient.interaction;

import fuyi.modid.ancient.asm.accessors.IClientWorld;
import fuyi.modid.interaction.InteractionUtil;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.PendingUpdateManager;
import net.minecraft.network.packet.c2s.play.HandSwingC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/**
 * SlimefunHelper {@code PacketMine} 发包挖掘核心的独立移植。
 *
 * <p>原模块由“原版左键先发 START，随后 PacketMine 每 tick 重复发 STOP”驱动。
 * 古城飞行是自动挖掘，没有原版左键这一步，所以本类在目标切换时自行补发
 * {@code START_DESTROY_BLOCK}，之后严格按原模块顺序执行：
 *
 * <ol>
 *   <li>记录当前目标与朝向面；</li>
 *   <li>用方块破坏增量 × 已挖 tick 数估算进度；</li>
 *   <li>达到阈值后，每 tick 循环发送 {@code multiplePackets} 个
 *       {@code STOP_DESTROY_BLOCK}；</li>
 *   <li>可选的挥手、真实破坏和进度预测与原 PacketMine 一致。</li>
 * </ol>
 *
 * <p>1.21.8 的 {@code ClientPlayerInteractionManager.sendSequencedPacket} 是 private，
 * 因此通过工程已有的 {@link IClientWorld} accessor 取 {@link PendingUpdateManager}
 * 并给每个动作包分配独立序号。这里仍然只发原版
 * {@link PlayerActionC2SPacket}，没有自定义协议。
 */
public final class PacketMine {
    private BlockPos target;
    private Direction face;
    private int ticks;
    private boolean started;
    private boolean unbreakable;

    /**
     * 推进一 tick 发包挖掘。
     *
     * @return true = 目标方块已经消失（或本来就是空气/流体）
     */
    public boolean mine(
        MinecraftClient client,
        ClientPlayerEntity player,
        BlockPos pos,
        int multiplePackets,
        double mineThreshold,
        boolean realBreak,
        boolean swingHand
    ) {
        if (client == null || client.world == null || player == null || pos == null) {
            return true;
        }

        BlockState state = client.world.getBlockState(pos);
        if (state.isAir() || !client.world.getFluidState(pos).isEmpty()) {
            reset();
            return true;
        }

        if (state.getHardness(client.world, pos) < 0.0F) {
            unbreakable = true;
            ticks++;
            return false;
        }
        unbreakable = false;

        if (target == null || !target.equals(pos)) {
            cancel(client);
            target = pos.toImmutable();
            face = InteractionUtil.faceTowardPlayer(player, target);
            ticks = 0;
        }

        aimWithoutMovementPacket(player, target, face);
        if (!started && !startMiningBlock(client, target, face)) {
            return false;
        }

        ticks++;
        float progress = getCurrentMiningProgress(client, player, state);
        if (mineThreshold > 0.0D
            && progress <= Math.min(0.98D, mineThreshold)) {
            return false;
        }

        // 对应 SlimefunHelper PacketMine 的 simulate-real-break：
        // 本地预测已经超过 0.98 时调用原版破坏路径，避免客户端世界滞后。
        if (realBreak && progress > 0.98F && client.interactionManager != null) {
            client.interactionManager.breakBlock(target);
        }

        int packets = Math.max(1, multiplePackets);
        for (int i = 0; i < packets; i++) {
            if (swingHand && client.getNetworkHandler() != null) {
                client.getNetworkHandler().sendPacket(new HandSwingC2SPacket(Hand.MAIN_HAND));
            }
            sendBreakPacket(client, target, face);
        }

        return client.world.getBlockState(pos).isAir();
    }

    /** 清空当前目标，不向服务器发送动作。 */
    public void reset() {
        target = null;
        face = null;
        ticks = 0;
        started = false;
        unbreakable = false;
    }

    /** 结束当前目标；若 START 已经发出，则补一个 ABORT 清掉服务端破坏状态。 */
    public void cancel(MinecraftClient client) {
        if (started && target != null && face != null) {
            sendAction(client, PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, target, face);
        }
        reset();
    }

    public boolean isStarted() {
        return started;
    }

    public int ticks() {
        return ticks;
    }

    public boolean unbreakable() {
        return unbreakable;
    }

    private boolean startMiningBlock(MinecraftClient client, BlockPos pos, Direction direction) {
        started = sendAction(client, PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, pos, direction);
        return started;
    }

    private void sendBreakPacket(MinecraftClient client, BlockPos pos, Direction direction) {
        sendAction(client, PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, pos, direction);
    }

    private float getCurrentMiningProgress(
        MinecraftClient client,
        ClientPlayerEntity player,
        BlockState state
    ) {
        float delta = state.calcBlockBreakingDelta(player, client.world, target);
        if (!(delta > 0.0F) || !Float.isFinite(delta)) {
            return 0.0F;
        }
        return delta * ticks;
    }

    /**
     * 自动下挖时目标在脚下，必须让客户端视线也落到目标上，否则服务端/反作弊看到的
     * 眼位与破块面不一致。与原 PacketMine “只计算朝向、不额外发移动包”的口径一致：
     * 这里只改本地 yaw/pitch，旋转交给原版下一 tick 的正常 PlayerMoveC2SPacket。
     */
    private static void aimWithoutMovementPacket(
        ClientPlayerEntity player,
        BlockPos pos,
        Direction face
    ) {
        Vec3d center = Vec3d.ofCenter(pos);
        Vec3d faceCenter = center.add(
            face.getVector().getX() * 0.5D,
            face.getVector().getY() * 0.5D,
            face.getVector().getZ() * 0.5D
        );
        Vec3d eye = player.getEyePos();
        double dx = faceCenter.x - eye.x;
        double dy = faceCenter.y - eye.y;
        double dz = faceCenter.z - eye.z;
        double horizontal = Math.hypot(dx, dz);
        player.setYaw(MathHelper.wrapDegrees(
            (float) Math.toDegrees(Math.atan2(-dx, dz))
        ));
        player.setPitch(MathHelper.clamp(
            (float) Math.toDegrees(Math.atan2(-dy, horizontal)),
            -90.0F,
            90.0F
        ));
    }

    private static boolean sendAction(
        MinecraftClient client,
        PlayerActionC2SPacket.Action action,
        BlockPos pos,
        Direction direction
    ) {
        if (client == null || client.world == null || client.getNetworkHandler() == null) {
            return false;
        }

        try (PendingUpdateManager pending =
                 ((IClientWorld) client.world)
                     .invokeGetPendingUpdateManager()
                     .incrementSequence()) {
            int sequence = pending.getSequence();
            client.getNetworkHandler().sendPacket(
                new PlayerActionC2SPacket(action, pos, direction, sequence)
            );
            return true;
        }
    }
}
