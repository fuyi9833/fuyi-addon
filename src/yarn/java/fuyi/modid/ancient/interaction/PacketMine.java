package fuyi.modid.ancient.interaction;

import fuyi.modid.McApi;
import fuyi.modid.compat.IClientWorld;
import fuyi.modid.dynamic.DV;
import fuyi.modid.ancient.asm.accessors.IClientPlayerInteractionManagerAccess;
import fuyi.modid.interaction.InteractionUtil;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.PendingUpdateManager;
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
 * 因此通过工程已有的 {@link IClientWorld} accessor 取 {@link PendingUpdateManager}
 * 并给每个动作包分配独立序号。这里仍然只发原版
 * {@link PlayerActionC2SPacket}，没有自定义协议。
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
        MinecraftClient client,
        ClientPlayerEntity player,
        BlockPos pos
    ) {
        if (!QUICK_MINE) {
            return false;
        }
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
            /*
             * SlimefunHelper same-block-optimize：切换目标时，对仍有剩余进度的
             * 旧方块发送 STOP，让服务端继续结算旧目标，而不是直接 ABORT 丢弃进度。
             */
            if (OPTIMIZE_ONE_BLOCK
                && started
                && target != null
                && face != null
                && !client.world.getBlockState(target).isAir()) {
                sendBreakPacket(client, target, face);
                reset();
            } else {
                cancel(client);
            }
            target = pos.toImmutable();
            face = InteractionUtil.faceTowardPlayer(player, target);
            ticks = 0;
            bypassSent = false;
        }

        aimWithoutMovementPacket(player, target, face);
        if (client.interactionManager == null) {
            return false;
        }

        if (!started) {
            started = client.interactionManager.attackBlock(target, face);
            if (!started) {
                return false;
            }
            onStartingMine(player);
            sendGrimBadPacketsBypass(client, player);
        }

        player.swingHand(Hand.MAIN_HAND);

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

        if (client.world.getBlockState(target).isAir()) {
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
    public void cancel(MinecraftClient client) {
        if (started && target != null && face != null) {
            /*
             * 目标由 attackBlock 建立，必须走原版 cancelBlockBreaking，
             * 同时清理 ClientPlayerInteractionManager 的 currentBreakingPos /
             * breakingBlock / currentBreakingProgress，不能只补一个 ABORT 网络包。
             */
            if (client != null && client.interactionManager != null) {
                client.interactionManager.cancelBlockBreaking();
            } else {
                sendAction(client, PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, target, face);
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
    public void tick(MinecraftClient client, ClientPlayerEntity player) {
        tickGrimCooldownRecovery(client, player);
    }

    private void sendBreakPacket(MinecraftClient client, BlockPos pos, Direction direction) {
        sendAction(client, PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, pos, direction);
    }

    /**
     * 与 SlimefunHelper fast-break 的 sequenced STOP 一致：先在同一序号保护下
     * 本地预测破坏方块，再发送 STOP。服务端回执后 PendingUpdateManager 会采用
     * 权威方块状态；若 STOP 被拒，本地幽灵方块会回滚，不会一直卡死。
     */
    private boolean sendPredictiveBreakPacket(
        MinecraftClient client,
        BlockPos pos,
        Direction direction
    ) {
        if (client.world == null || client.interactionManager == null
            || client.getNetworkHandler() == null) {
            return false;
        }

        try (PendingUpdateManager pending =
                 ((IClientWorld) client.world)
                     .invokeGetPendingUpdateManager()
                     .incrementSequence()) {
            int sequence = pending.getSequence();
            client.interactionManager.breakBlock(pos);
            client.getNetworkHandler().sendPacket(
                new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK,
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
    private void sendGrimBadPacketsBypass(MinecraftClient client, ClientPlayerEntity player) {
        if (!BYPASS_GRIM_BAD_PACKETS || bypassSent || target == null || player.isCreative()) {
            return;
        }
        bypassSent = true;
        grimTargetSeen = target.getY() < 1145;
        BlockPos invalid = new BlockPos(player.getBlockX(), GRIM_BAD_PACKETS_Y, player.getBlockZ());
        sendAction(client, PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, invalid, Direction.DOWN);
    }

    private void onStartingMine(ClientPlayerEntity player) {
        if (!QUICK_MINE || lastFinishBreakingTick == 0) {
            return;
        }

        int now = player.age;
        if (now >= lastFinishBreakingTick + 5) {
            gainedAdvantageCooldown = (int) (gainedAdvantageCooldown * 0.9D);
        } else {
            gainedAdvantageCooldown += 300 - (now - lastFinishBreakingTick) * 50;
        }
        gainedAdvantageCooldown = clampGrimScore(gainedAdvantageCooldown);
    }

    private void onFinishedMining(ClientPlayerEntity player, BlockState state) {
        lastFinishBreakingTick = player.age;
        if (!QUICK_MINE || state == null) {
            return;
        }

        float delta = state.calcBlockBreakingDelta(player, DV.of(McApi.class).getEntityWorld(player), target);
        if (!(delta > 0.0F) || !Float.isFinite(delta)) {
            return;
        }

        int expectedTicks = Math.max(1, (int) Math.ceil(1.0D / delta));
        int advantage = Math.max(0, expectedTicks - ticks + 1) * 50;
        gainedAdvantageMining = clampGrimScore(gainedAdvantageMining + advantage);
    }

    private void tickGrimCooldownRecovery(
        MinecraftClient client,
        ClientPlayerEntity player
    ) {
        if (!BYPASS_GRIM_BAD_PACKETS || !grimTargetSeen || lastFinishBreakingTick == 0) {
            return;
        }
        if (player.age - lastFinishBreakingTick != GRIM_RESET_COOLDOWN_TICKS) {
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
                PlayerActionC2SPacket.Action.START_DESTROY_BLOCK,
                invalid,
                Direction.DOWN
            );
            gainedAdvantageCooldown = (int) (gainedAdvantageCooldown * 0.9D);
        }
    }

    private static int clampGrimScore(int score) {
        return Math.max(-1000, Math.min(1000, score));
    }

    private void applyManagedCooldown(MinecraftClient client) {
        if (COOLDOWN_OVERRIDE && client.interactionManager != null) {
            int cooldown = gainedAdvantageCooldown > GRIM_PUNISHMENT_THRESHOLD
                || gainedAdvantageMining > GRIM_PUNISHMENT_THRESHOLD
                ? 5
                : COOLDOWN_OVERRIDE_VALUE;
            ((IClientPlayerInteractionManagerAccess) client.interactionManager)
                .setBlockBreakingCooldown(cooldown);
        }
    }

    private float getProgressAtTick(
        MinecraftClient client,
        ClientPlayerEntity player,
        BlockState state,
        int tick
    ) {
        if (tick <= 0) {
            return 0.0F;
        }
        float delta = state.calcBlockBreakingDelta(player, client.world, target);
        if (!(delta > 0.0F) || !Float.isFinite(delta)) {
            return 0.0F;
        }
        return delta * tick;
    }

    private static int serverLatencyTicks(
        MinecraftClient client,
        ClientPlayerEntity player
    ) {
        if (client.getNetworkHandler() == null) {
            return SERVER_TICK_SAFETY;
        }

        var entry = client.getNetworkHandler().getPlayerListEntry(player.getUuid());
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
