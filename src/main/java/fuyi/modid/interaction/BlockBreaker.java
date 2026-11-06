package fuyi.modid.interaction;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;

/**
 * 状态化、合规的方块挖掘驱动（修复「挖到一半重新开始挖」「用镐挖泥土挖不掉」）。
 *
 * 旧 manualApproachTick 采用「边走边破」：每 tick 一边按前进/跳跃键移动、一边 updateBlockBreakingProgress。
 * 问题：玩家移动导致客户端因「超出触及距离/位移」自动 abort 本次挖掘（breakingPos 被置空），
 * 下一 tick 从头发 START → 进度永远归零、方块永远挖不掉；同时移动中破块触发
 * Grim PositionBreakA（impossible eye position）、AirLiquidBreak（破到空气）、FastBreak、Timer。
 *
 * 本驱动：① 锁定单一目标，挖掉前/挖掉中释放移动键（玩家必须站定，客户端才不会 abort 挖掘）；
 * ② 取「朝向玩家」的可达面（不是永远 UP）；③ 已是空气/液体直接视为完成（绝不对其发包）；
 * ④ 沿用原版正确节奏：首 tick 由 updateBlockBreakingProgress 自动 START，之后每 tick 推进，绝不重复 START，
 * 天然限速不会 FastBreak。
 */
public final class BlockBreaker {

    private BlockPos target = null;
    private int ticks = 0;
    /** ★2.6.172：上一 tick 的 mine() 是因为「方块硬度 &lt; 0（原版不可破）」而拒绝开挖。 */
    private boolean unbreakable = false;

    /** 开始/继续挖指定方块。调用期间不得再驱动移动（本方法会释放移动键）。
     *  @return true 表示方块已不存在（挖掉或本就是空气/液体）。 */
    public boolean mine(MinecraftClient client, ClientPlayerEntity p, BlockPos pos) {
        if (client.world == null || p == null) {
            return true;
        }
        // 空气/液体：直接完成，绝不发包（防御 Grim AirLiquidBreak）。
        if (client.world.getBlockState(pos).isAir() || !client.world.getFluidState(pos).isEmpty()) {
            reset();
            unbreakable = false;
            return true;
        }
        // ★2.6.172：硬度 < 0 = 原版不可破坏（加固深板岩 / 屏障 / 结构方块）。
        //   旧逻辑对它照样每 tick 发包 + 挥手，客户端本地永远不判定完成 ⇒ 表现就是
        //   「镐子一直在挖、方块破不掉，一直磨到调用方的超时才放弃」。这里直接拒绝开挖并置标志，
        //   由调用方立刻换列/交接（见 AncientCityFly 竖井下挖的 digLimit < 0 分支）。
        if (client.world.getBlockState(pos).getHardness(client.world, pos) < 0.0F) {
            unbreakable = true;
            ticks++;
            return false;
        }
        unbreakable = false;
        if (target == null || !target.equals(pos)) {
            target = pos;
            ticks = 0; // 新目标：本 tick 发 START
        }
        releaseMoveKeys(client); // 站定，避免移动导致挖掘被服务端/客户端 abort → 重启
        Direction face = InteractionUtil.faceTowardPlayer(p, pos);
        aimFace(p, pos, face);   // 本地视角 + 旋转包（让服务器看到指向该面的视线，规避 Grim RotationBreak/PositionBreakA）
        ClientPlayerInteractionManager im = client.interactionManager;
        if (im == null) {
            reset();
            return false;
        }
        im.updateBlockBreakingProgress(pos, face); // 首 tick 自动 START，之后推进
        // ★2.3.128-D（用户 2026-09-30："我发现你下挖镐子根本不动啊，没有挥动镐子的动作，泥土也是手挖的，
        //   看不到手的动作"）：**这里原来一句 `swingHand` 都没有**（工程里其它 5 处挖掘/攻击都会挥手：
        //   CitySupplyRunner:727、KillHelper:105、AutoBuild:2644…），所以客户端没有挥臂/挥镐动画。
        //   按正常玩家行为补上（与 CitySupplyRunner 那句同一口径：客户端动画 + 正常玩家行为）。
        p.swingHand(Hand.MAIN_HAND);
        ticks++;
        return client.world.getBlockState(pos).isAir();
    }

    public void reset() {
        target = null;
        ticks = 0;
    }

    public BlockPos target() {
        return target;
    }

    /** 当前锁定挖掘持续的 tick 数（供调用方做超时兜底）。 */
    public int ticks() {
        return ticks;
    }

    /** 上一次 {@link #mine} 是否因「硬度 &lt; 0、原版不可破」而拒绝开挖。★2.6.172 */
    public boolean unbreakable() {
        return unbreakable;
    }

    // ========================================================================
    // ★2.6.172：按「方块硬度 + 当前实际手持物」算破块时间 —— 不再用写死的 60 tick
    //
    // 现场（2026-10-27 15:55:30，latest.log）：
    //   「竖井下挖：脚下方块(Block{minecraft:dark_oak_planks}) 挖了 60 tick 仍未掉」
    // 木板硬度 2.0，空手每 tick 伤害 = 1/2/30 ⇒ 正好 60 拍挖掉。而调用方的超时阈值
    // 也正好是 60 拍 ⇒ **每一拍都差最后一下**，于是放弃、换目标、那一格永远破不掉，
    // 玩家看到的就是「镐子一直在挥、方块不掉」。顺带：背包里没有斧头时（本局工具清单
    // 只有镐/锹/剑），木结构必然走这条死路。
    //
    // 现在改为：预计拍数 = ceil(1 / (speed / hardness / (canHarvest ? 30 : 100)))，
    // 超时 = max(60, 预计 × 3 + 20)（留 3 倍余量给网络往返/Grim 校验/重发 START）。
    // 硬度 < 0 返回 -1，调用方必须直接放弃这一格（原版挖不动）。
    // ========================================================================

    /**
     * 该方块在当前手持物下的预计破坏拍数（原版公式：每 tick 伤害 = speed / hardness / (可采集 ? 30 : 100)）。
     *
     * @return 预计拍数；-1 = 不可破（硬度 &lt; 0）或算不出来
     */
    public static int expectedTicks(MinecraftClient client, ClientPlayerEntity p, BlockPos pos) {
        if (client == null || client.world == null || p == null || pos == null) {
            return -1;
        }
        net.minecraft.block.BlockState st = client.world.getBlockState(pos);
        float hardness = st.getHardness(client.world, pos);
        if (hardness < 0.0F) {
            return -1;                 // 原版不可破坏（加固深板岩等）
        }
        if (hardness == 0.0F) {
            return 1;
        }
        float speed;
        try {
            speed = p.getBlockBreakingSpeed(st);
        } catch (Throwable t) {
            return -1;
        }
        boolean harvest = p.canHarvest(st);
        float perTick = speed / hardness / (harvest ? 30.0F : 100.0F);
        if (!(perTick > 0.0F) || !Float.isFinite(perTick)) {
            return -1;
        }
        return Math.max(1, (int) Math.ceil(1.0F / perTick));
    }

    /**
     * 挖这一格的超时拍数：max(60, 预计 × 3 + 20)。
     *
     * @return 超时拍数；-1 = 不可破（调用方应立刻放弃该格，不要继续发包）
     */
    public static int timeoutTicks(MinecraftClient client, ClientPlayerEntity p, BlockPos pos) {
        int expected = expectedTicks(client, p, pos);
        if (expected < 0) {
            return -1;
        }
        return Math.max(60, expected * 3 + 20);
    }

    private static void aimFace(ClientPlayerEntity p, BlockPos pos, Direction face) {
        Vec3d center = Vec3d.ofCenter(pos);
        Vec3d fp = center.add(face.getVector().getX() * 0.5, face.getVector().getY() * 0.5, face.getVector().getZ() * 0.5);
        double dx = fp.x - p.getEyePos().x;
        double dy = fp.y - p.getEyePos().y;
        double dz = fp.z - p.getEyePos().z;
        double horiz = Math.hypot(dx, dz);
        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        float pitch = MathHelper.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
        p.setYaw(yaw);
        p.setPitch(pitch);
        // ★2.6.30 项A（用户 2026-10-08 原话："之前的修改者总是喜欢使用额外的发包导致问题，之后反馈，
        //   你要谨慎考察是否是发包问题导致的。" + "下挖时向下掉落本来就是自然的过程，但是被拉回，
        //   我怀疑是被加入了额外的多余发包。"）：**本 tick 一发都不补，朝向只写在本地**。
        //
        //   演化链（同一处发包点，改了三轮，形态始终是「一 tick 双移动包」）：
        //     · 原版  DV.of(McApi.class).sendLook = PlayerMoveC2SPacket.Full（带位置）
        //              → 与原版 sendMovementPackets 的位置包叠成每 tick 双**位置**包 → moved wrongly；
        //     · ★2.6.23 项2 改成 LookAndOnGround（不带位置）→ 位置包的病治了，但**一 tick 两发移动包**
        //              这个形态没变；而 yaw/pitch 每 tick 都在变（人在下落，eye 高度变 ⇒ aimFace 重算 pitch）
        //              ⇒ PacketDedup.lookChanged 恒 true ⇒ 每个挖掘 tick 照发不误；
        //     · ★2.6.30 项A：**删掉 sendPacket**。
        //
        //   现场（10/8 实跑 fuyi 2.6.29，latest.log）：2.6.29 已把 ElytraFlight 降落段的额外包删干净
        //   （20:14:49 fly_approach → 20:14:53 触地，整段 0 条 [纠偏·探针]）；而「③ 下挖」阶段
        //   20:15:03–20:15:24 共 21 秒打了 **227 条** 服务端拉回包（Δy>0 189 次占 83%、累计上拽 61.5 格、
        //   单次最大 0.85、客户端 y 反向上升 54 次最大 +0.40）。同期「② 走过去」段（Baritone 驱动、
        //   fuyi 不发包）**零探针** —— 三段对照下，唯一下挖段有 fuyi 额外插发的移动包。
        //
        //   为什么这一发本身就是冗余：原版 ClientPlayerEntity.sendMovementPackets 每 tick 在 yaw/pitch
        //   变化时**本来就会**把朝向发出去。这里再补一发，服务端同一 tick 收到两发 move 包。
        //   所以只留本地 p.setYaw/setPitch（够 `updateBlockBreakingProgress` 用），发包全交给原版。
        //   ★注意：**只删发包，破块逻辑一字未动** —— 仍是锁定单目标 + 取朝向面 + updateBlockBreakingProgress
        //   + swingHand，规避 Grim PositionBreakA / AirLiquidBreak / FastBreak / Timer 的那套照旧。
    }

    private static void releaseMoveKeys(MinecraftClient client) {
        if (client.options.forwardKey != null) client.options.forwardKey.setPressed(false);
        if (client.options.backKey != null) client.options.backKey.setPressed(false);
        if (client.options.leftKey != null) client.options.leftKey.setPressed(false);
        if (client.options.rightKey != null) client.options.rightKey.setPressed(false);
        if (client.options.jumpKey != null) client.options.jumpKey.setPressed(false);
    }
}
