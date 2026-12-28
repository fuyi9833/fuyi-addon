package fuyi.modid.ancient.interaction;

import fuyi.modid.McApi;
import fuyi.modid.compat.IClientWorld;
import fuyi.modid.dynamic.DV;
import fuyi.modid.ancient.asm.accessors.IClientPlayerInteractionManagerAccess;
import fuyi.modid.interaction.InteractionUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * SlimefunHelper {@code PacketMine} 发包挖掘核心的独立移植。
 *
 * <p>原模块由“原版左键先发 START，随后 PacketMine 每 tick 重复发 STOP”驱动。
 * 古城飞行是自动挖掘，没有原版左键这一步，所以本类保留原版
 * {@code updateBlockBreakingProgress} 状态机，再叠加 SlimefunHelper 的额外 STOP：
 *
 * <ol>
 *   <li>记录当前目标与朝向面；</li>
 *   <li>用方块破坏增量 × 已挖 tick 数估算进度；</li>
 *   <li>达到阈值后，每 tick 循环发送 {@code multiplePackets} 个
 *       {@code STOP_DESTROY_BLOCK}；</li>
 *   <li>固定采用 SlimefunHelper 实测抗反作弊参数，并按网络延迟估算服务端进度。</li>
 * </ol>
 *
 * <p>1.21.8 的 {@code ClientPlayerInteractionManager.sendSequencedPacket} 是 private，
 * 因此通过工程已有的 {@link IClientWorld} accessor 取 {@link BlockStatePredictionHandler}
 * 并给每个动作包分配独立序号。这里仍然只发原版
 * {@link ServerboundPlayerActionPacket}，没有自定义协议。
 */
public final class PacketMine {
    public static final boolean QUICK_MINE = true;
    public static final boolean BYPASS_GRIM_BAD_PACKETS = true;
    public static final double BREAK_THRESHOLD = 0.7D;
    public static final boolean OPTIMIZE_ONE_BLOCK = true;
    public static final boolean GHOST_HAND_MINE = true;
    public static final boolean COOLDOWN_OVERRIDE = true;
    public static final int COOLDOWN_OVERRIDE_VALUE = 4;
    public static final int MULTIPLE_PACKETS = 2;

    /** 除 ping 单程估算外，再给服务端 tick 排程留一拍余量。 */
    private static final int SERVER_TICK_SAFETY = 1;
    private static final int GRIM_BAD_PACKETS_Y = 9178;
    private static final int GRIM_PUNISHMENT_THRESHOLD = 500;
    private static final int GRIM_COOLDOWN_RESET_SCORE = 150;
    private static final int GRIM_RESET_COOLDOWN_TICKS = 6;

    private BlockPos target;
    private Direction face;
    private int ticks;
    private boolean started;
    private boolean bypassSent;
    private boolean unbreakable;
    private boolean grimTargetSeen;
    private int lastFinishBreakingTick;
    private int gainedAdvantageCooldown;
    private int gainedAdvantageMining;

    /**
     * 推进一 tick 发包挖掘。
     *
     * @return true = 目标方块已经消失（或本来就是空气/流体）
     */
    public boolean mine(
        Minecraft client,
        LocalPlayer player,
        BlockPos pos
    ) {
        if (!QUICK_MINE) {
            return false;
        }
        if (client == null || client.level == null || player == null || pos == null) {
            return true;
        }

        BlockState state = client.level.getBlockState(pos);
        if (state.isAir() || !client.level.getFluidState(pos).isEmpty()) {
            reset();
            return true;
        }

        if (state.getDestroySpeed(client.level, pos) < 0.0F) {
            unbreakable = true;
            ticks++;
            return false;
        }
        unbreakable = false;

        if (target == null || !target.equals(pos)) {
            /*
             * SlimefunHelper same-block-optimize：切换目标时，对仍有剩余进度的
             * 旧方块发送 STOP，让服务端继续结算旧目标，而不是直接 ABORT 丢弃进度。
             */
            if (OPTIMIZE_ONE_BLOCK
                && started
                && target != null
                && face != null
                && !client.level.getBlockState(target).isAir()) {
                sendBreakPacket(client, target, face);
                reset();
            } else {
                cancel(client);
            }
            target = pos.immutable();
            face = InteractionUtil.faceTowardPlayer(player, target);
            ticks = 0;
            bypassSent = false;
        }

        aimWithoutMovementPacket(player, target, face);
        if (client.gameMode == null) {
            return false;
        }

        if (!started) {
            started = client.gameMode.startDestroyBlock(target, face);
            if (!started) {
                return false;
            }
            onStartingMine(player);
            sendGrimBadPacketsBypass(client, player);
        }

        player.swing(InteractionHand.MAIN_HAND);

        ticks++;
        /*
         * START 从客户端发出到服务端记账存在单程网络延迟。原 PacketMine 依赖原版
         * attackBlock 已建立本地挖掘状态；自动下挖是手动补 START，如果直接用客户端
         * tick 达到 0.7 就发 STOP，服务端可能还不到自己的 0.7 阈值。服务端插件一旦
         * 在失败 STOP 后结束本次 mining 会话，后续 STOP 就不会再生效。
         *
         * 因此发包阈值按“服务端估算进度”判断：扣除 ping 单程 tick，再留一拍余量。
         * ping 在 Minecraft 中是 RTT(ms)，一个 tick 为 50ms，单程约为 RTT/100ms。
         */
        int latencyTicks = serverLatencyTicks(client, player) + SERVER_TICK_SAFETY;
        int serverElapsedTicks = Math.max(0, ticks - latencyTicks);
        float serverProgress = getProgressAtTick(client, player, state, serverElapsedTicks);
        if (serverProgress <= Math.min(0.98D, BREAK_THRESHOLD)) {
            return false;
        }

        for (int i = 0; i < MULTIPLE_PACKETS; i++) {
            sendPredictiveBreakPacket(client, target, face);
        }

        if (client.level.getBlockState(target).isAir()) {
            onFinishedMining(player, state);
            applyManagedCooldown(client);
            reset();
            return true;
        }
        return false;
    }

    /** 清空当前目标，不向服务器发送动作。 */
    public void reset() {
        target = null;
        face = null;
        ticks = 0;
        started = false;
        bypassSent = false;
        unbreakable = false;
    }

    /** 结束当前目标；若 START 已经发出，则补一个 ABORT 清掉服务端破坏状态。 */
    public void cancel(Minecraft client) {
        if (started && target != null && face != null) {
            /*
             * 目标由 attackBlock 建立，必须走原版 cancelBlockBreaking，
             * 同时清理 ClientPlayerInteractionManager 的 currentBreakingPos /
             * breakingBlock / currentBreakingProgress，不能只补一个 ABORT 网络包。
             */
            if (client != null && client.gameMode != null) {
                client.gameMode.stopDestroyBlock();
            } else {
                sendAction(client, ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, target, face);
            }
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

    /** 与 PacketMine 的 PreGameTick 监听对应，和目标是否仍存在无关。 */
    public void tick(Minecraft client, LocalPlayer player) {
        tickGrimCooldownRecovery(client, player);
    }

    private void sendBreakPacket(Minecraft client, BlockPos pos, Direction direction) {
        sendAction(client, ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, pos, direction);
    }

    /**
     * 与 SlimefunHelper fast-break 的 sequenced STOP 一致：先在同一序号保护下
     * 本地预测破坏方块，再发送 STOP。服务端回执后 PendingUpdateManager 会采用
     * 权威方块状态；若 STOP 被拒，本地幽灵方块会回滚，不会一直卡死。
     */
    private boolean sendPredictiveBreakPacket(
        Minecraft client,
        BlockPos pos,
        Direction direction
    ) {
        if (client.level == null || client.gameMode == null
            || client.getConnection() == null) {
            return false;
        }

        try (BlockStatePredictionHandler pending =
                 ((IClientWorld) client.level)
                     .invokeGetPendingUpdateManager()
                     .startPredicting()) {
            int sequence = pending.currentSequence();
            client.gameMode.destroyBlock(pos);
            client.getConnection().send(
                new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK,
                    pos,
                    direction,
                    sequence
                )
            );
            return true;
        }
    }

    /**
     * SlimefunHelper BYPASS_GRIM_BAD_PACKETS 的目标启动补偿：
     * 在原版 START 建好当前目标后，再发送一次世界高度外的 START，使 Grim 的
     * FastBreak 优势积分失效。与原实现一样，每个挖掘目标只发送一次。
     */
    private void sendGrimBadPacketsBypass(Minecraft client, LocalPlayer player) {
        if (!BYPASS_GRIM_BAD_PACKETS || bypassSent || target == null || player.isCreative()) {
            return;
        }
        bypassSent = true;
        grimTargetSeen = target.getY() < 1145;
        BlockPos invalid = new BlockPos(player.getBlockX(), GRIM_BAD_PACKETS_Y, player.getBlockZ());
        sendAction(client, ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, invalid, Direction.DOWN);
    }

    private void onStartingMine(LocalPlayer player) {
        if (!QUICK_MINE || lastFinishBreakingTick == 0) {
            return;
        }

        int now = player.tickCount;
        if (now >= lastFinishBreakingTick + 5) {
            gainedAdvantageCooldown = (int) (gainedAdvantageCooldown * 0.9D);
        } else {
            gainedAdvantageCooldown += 300 - (now - lastFinishBreakingTick) * 50;
        }
        gainedAdvantageCooldown = clampGrimScore(gainedAdvantageCooldown);
    }

    private void onFinishedMining(LocalPlayer player, BlockState state) {
        lastFinishBreakingTick = player.tickCount;
        if (!QUICK_MINE || state == null) {
            return;
        }

        float delta = state.getDestroyProgress(player, DV.of(McApi.class).getEntityWorld(player), target);
        if (!(delta > 0.0F) || !Float.isFinite(delta)) {
            return;
        }

        int expectedTicks = Math.max(1, (int) Math.ceil(1.0D / delta));
        int advantage = Math.max(0, expectedTicks - ticks + 1) * 50;
        gainedAdvantageMining = clampGrimScore(gainedAdvantageMining + advantage);
    }

    private void tickGrimCooldownRecovery(
        Minecraft client,
        LocalPlayer player
    ) {
        if (!BYPASS_GRIM_BAD_PACKETS || !grimTargetSeen || lastFinishBreakingTick == 0) {
            return;
        }
        if (player.tickCount - lastFinishBreakingTick != GRIM_RESET_COOLDOWN_TICKS) {
            return;
        }

        int guard = 0;
        while (gainedAdvantageCooldown > GRIM_COOLDOWN_RESET_SCORE && guard++ < 16) {
            BlockPos invalid = new BlockPos(
                player.getBlockX(),
                GRIM_BAD_PACKETS_Y,
                player.getBlockZ()
            );
            sendAction(
                client,
                ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                invalid,
                Direction.DOWN
            );
            gainedAdvantageCooldown = (int) (gainedAdvantageCooldown * 0.9D);
        }
    }

    private static int clampGrimScore(int score) {
        return Math.max(-1000, Math.min(1000, score));
    }

    private void applyManagedCooldown(Minecraft client) {
        if (COOLDOWN_OVERRIDE && client.gameMode != null) {
            int cooldown = gainedAdvantageCooldown > GRIM_PUNISHMENT_THRESHOLD
                || gainedAdvantageMining > GRIM_PUNISHMENT_THRESHOLD
                ? 5
                : COOLDOWN_OVERRIDE_VALUE;
            ((IClientPlayerInteractionManagerAccess) client.gameMode)
                .setBlockBreakingCooldown(cooldown);
        }
    }

    private float getProgressAtTick(
        Minecraft client,
        LocalPlayer player,
        BlockState state,
        int tick
    ) {
        if (tick <= 0) {
            return 0.0F;
        }
        float delta = state.getDestroyProgress(player, client.level, target);
        if (!(delta > 0.0F) || !Float.isFinite(delta)) {
            return 0.0F;
        }
        return delta * tick;
    }

    private static int serverLatencyTicks(
        Minecraft client,
        LocalPlayer player
    ) {
        if (client.getConnection() == null) {
            return SERVER_TICK_SAFETY;
        }

        var entry = client.getConnection().getPlayerInfo(player.getUUID());
        int pingMs = entry == null ? 0 : Math.max(0, entry.getLatency());
        // RTT 的一半除以 50ms/tick；向上取整，宁可晚一点也不要提前 STOP。
        return (pingMs + 99) / 100;
    }

    /**
     * 自动下挖时目标在脚下，必须让客户端视线也落到目标上，否则服务端/反作弊看到的
     * 眼位与破块面不一致。与原 PacketMine “只计算朝向、不额外发移动包”的口径一致：
     * 这里只改本地 yaw/pitch，旋转交给原版下一 tick 的正常 PlayerMoveC2SPacket。
     */
    private static void aimWithoutMovementPacket(
        LocalPlayer player,
        BlockPos pos,
        Direction face
    ) {
        Vec3 center = Vec3.atCenterOf(pos);
        Vec3 faceCenter = center.add(
            face.getUnitVec3i().getX() * 0.5D,
            face.getUnitVec3i().getY() * 0.5D,
            face.getUnitVec3i().getZ() * 0.5D
        );
        Vec3 eye = player.getEyePosition();
        double dx = faceCenter.x - eye.x;
        double dy = faceCenter.y - eye.y;
        double dz = faceCenter.z - eye.z;
        double horizontal = Math.hypot(dx, dz);
        player.setYRot(Mth.wrapDegrees(
            (float) Math.toDegrees(Math.atan2(-dx, dz))
        ));
        player.setXRot(Mth.clamp(
            (float) Math.toDegrees(Math.atan2(-dy, horizontal)),
            -90.0F,
            90.0F
        ));
    }

    private static boolean sendAction(
        Minecraft client,
        ServerboundPlayerActionPacket.Action action,
        BlockPos pos,
        Direction direction
    ) {
        if (client == null || client.level == null || client.getConnection() == null) {
            return false;
        }

        try (BlockStatePredictionHandler pending =
                 ((IClientWorld) client.level)
                     .invokeGetPendingUpdateManager()
                     .startPredicting()) {
            int sequence = pending.currentSequence();
            client.getConnection().send(
                new ServerboundPlayerActionPacket(action, pos, direction, sequence)
            );
            return true;
        }
    }
}
