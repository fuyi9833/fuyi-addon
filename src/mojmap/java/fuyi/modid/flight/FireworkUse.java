package fuyi.modid.flight;

import fuyi.modid.McApi;
import fuyi.modid.compat.IClientWorld;
import fuyi.modid.dynamic.DV;
import meteordevelopment.meteorclient.MeteorClient;
import net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler;
import net.minecraft.client.multiplayer.prediction.PredictiveAction;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/** LeavesHack 1.7.2 FireworkUse 移植（烟花使用：实体检测/计数/主副手/背包鬼手/热键栏）。 */
public final class FireworkUse {
    private FireworkUse() { }

    public static boolean hasOwnedFireworkEntity() {
        if (mc.level == null || mc.player == null) return false;
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (entity instanceof FireworkRocketEntity firework && firework.getOwner() == mc.player) {
                return true;
            }
        }
        return false;
    }

    public static int countFireworks(boolean fullInventory) {
        if (mc.player == null) return 0;
        int fireworks = 0;
        int limit = fullInventory ? 45 : 9;
        for (int i = 0; i < limit; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (stack.getItem() == Items.FIREWORK_ROCKET) fireworks += stack.getCount();
        }
        return fireworks;
    }

    public static boolean tryUseFirework(fuyi.modid.flight.Timer fireworkTimer, long cooldownMs, boolean checkEntity, boolean inventorySwap, boolean deferToBaritoneElytra) {
        if (mc.player == null || mc.level == null) return false;
        long effective = effectiveCooldownMs(cooldownMs);
        if (!fireworkTimer.passedMs(effective)) return false;
        if (!launchAllowed(effective)) return false;
        if (checkEntity && hasOwnedFireworkEntity()) return false;
        if (tryUseHeldFirework(InteractionHand.MAIN_HAND)) { fireworkTimer.reset(); return true; }
        if (tryUseHeldFirework(InteractionHand.OFF_HAND)) { fireworkTimer.reset(); return true; }
        int fireworkSlot;
        if (inventorySwap && (fireworkSlot = FlyInventory.findItemInventorySlot(Items.FIREWORK_ROCKET)) != -1
            && useFireworkFromScreenSlot(fireworkSlot)) {
            // ★2.6.172：这里原来只发 CloseHandledScreenC2SPacket —— 客户端 currentScreenHandler
            //   不会复位，之后就停在那个容器上（幽灵容器，syncId≠0），后面所有 clickSlot 都被
            //   「Ignoring click in mismatching container」整包丢弃（10-27 16:41 现场 52 条）。
            //   改用统一收口：closeHandledScreen()（发包 + 复位 handler）+ setScreen(null)。
            fuyi.modid.supply.SlotUtil.recoverForeignScreen(mc);
            fireworkTimer.reset();
            return true;
        }
        int hotbarSlot = FlyInventory.findItem(Items.FIREWORK_ROCKET);
        if (hotbarSlot != -1 && useFireworkFromHotbar(hotbarSlot)) {
            fireworkTimer.reset();
            return true;
        }
        return false;
    }

    private static boolean tryUseHeldFirework(InteractionHand hand) {
        ItemStack stack = hand == InteractionHand.MAIN_HAND ? mc.player.getMainHandItem() : mc.player.getOffhandItem();
        if (stack.getItem() != Items.FIREWORK_ROCKET) return false;
        sendSequencedPacket(id -> new ServerboundUseItemPacket(hand, id, mc.player.getYRot(), mc.player.getXRot()));
        return true;
    }

    private static boolean useFireworkFromHotbar(int hotbarSlot) {
        int old = DV.of(McApi.class).getSelectedSlot(mc.player.getInventory());
        if (hotbarSlot != old) FlyInventory.switchToSlot(hotbarSlot);
        sendSequencedPacket(id -> new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, id, mc.player.getYRot(), mc.player.getXRot()));
        if (hotbarSlot != old) FlyInventory.switchToSlot(old);
        return true;
    }

    private static boolean useFireworkFromScreenSlot(int screenSlot) {
        int selected = DV.of(McApi.class).getSelectedSlot(mc.player.getInventory());
        if (screenSlot >= 36 && screenSlot <= 44) return useFireworkFromHotbar(screenSlot - 36);
        mc.gameMode.handleContainerInput(mc.player.containerMenu.containerId, screenSlot, selected, ContainerInput.SWAP, (Player) mc.player);
        sendSequencedPacket(id -> new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, id, mc.player.getYRot(), mc.player.getXRot()));
        mc.gameMode.handleContainerInput(mc.player.containerMenu.containerId, screenSlot, selected, ContainerInput.SWAP, (Player) mc.player);
        return true;
    }

    /**
     * ★2.3.53 ②（用户 2026-09-26）：**最近一次"我们发出烟花"的时间戳**（ms；0 = 本次会话还没发过）。
     *
     * <p>为什么需要它：掉落前那道"等自己名下烟花烧完"的守卫原来只看<b>客户端实体列表</b>
     * （{@link #hasOwnedFireworkEntity()}）。2026-09-26 17:43 那局箱 `-465078,-50,-136275`
     * **没有**打那行等待日志（同局另外 10 箱都打了），随后自由下坠落偏 **8.262 格**、方向正是刹停前
     * 最后测到的 0.79 格/tick（+z）—— 说明**服务端那侧还有推力的烟花，而客户端已经看不到它了**
     * （远程服务器 + Via/包处理下，客户端实体扫描不可靠）。所以改为"不依赖实体"：
     * 只要最近 {@code N} ms 内我们发过烟花，就一律先静止等够。
     */
    private static volatile long lastLaunchMs = 0L;

    /**
     * ★2.6.170：全工程共享的最小发射间隔。原来律、开箱规划、ElytraFlight、原版 useKey
     * 各自计时，最密能叠到 4~10 tick 一发；这里给所有走 FireworkUse 的路径加一道总闸。
     * 默认 1500ms（时长 1 的火箭基本烧完），实际值由「烟花飞行时长」设置写入。
     */
    private static volatile long minLaunchIntervalMs = 1500L;

    public static void setMinLaunchIntervalMs(long ms) {
        minLaunchIntervalMs = Math.max(0L, ms);
    }

    public static long minLaunchIntervalMs() {
        return minLaunchIntervalMs;
    }

    /** 有效冷却 = 调用方自己的冷却与全局下限取大。 */
    public static long effectiveCooldownMs(long cooldownMs) {
        return Math.max(cooldownMs, minLaunchIntervalMs);
    }

    /** 距离上一发是否已经够久；从没发过返回 true。 */
    public static boolean launchAllowed(long cooldownMs) {
        long since = msSinceLastLaunch();
        return since == Long.MAX_VALUE || since >= effectiveCooldownMs(cooldownMs);
    }

    /** 全局冷却对应的 tick 数（向上取整），给 ElytraFlight 这类按 tick 计时的路径用。 */
    public static int cooldownTicks() {
        return (int) Math.max(1L, (minLaunchIntervalMs + 49L) / 50L);
    }

    /** ★2.3.53 ②：记录一次烟花发射。所有发烟花的路径都经过 {@link #sendSequencedPacket}。 */
    public static void markLaunch() {
        lastLaunchMs = System.currentTimeMillis();
    }

    /** ★2.3.53 ②：距最近一次发烟花过了多少 ms；从没发过返回 {@link Long#MAX_VALUE}。 */
    public static long msSinceLastLaunch() {
        long t = lastLaunchMs;
        return t == 0L ? Long.MAX_VALUE : System.currentTimeMillis() - t;
    }

    public static void sendSequencedPacket(PredictiveAction packetCreator) {
        if (mc.getConnection() == null || mc.level == null) return;
        // ★2.3.53 ②：本方法目前**只**被发烟花调用（FireworkUse 三条 + ElytraControl/ElytraControlLaw/
        //   ElytraTakeoff 各一条），所以在这里记发射时间最省事、且覆盖所有路径。
        markLaunch();
        try (BlockStatePredictionHandler pendingUpdateManager = ((fuyi.modid.compat.IClientWorld) mc.level).invokeGetPendingUpdateManager().startPredicting()) {
            int i = pendingUpdateManager.currentSequence();
            mc.getConnection().send(packetCreator.predict(i));
        }
    }
}
