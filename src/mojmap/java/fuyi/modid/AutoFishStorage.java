package fuyi.modid;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.Utils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import fuyi.modid.dynamic.DV;
import fuyi.modid.trade.ContainerSlots;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 「持续钓鱼」—— 钓鱼逻辑与彗星本体 {@code AutoFish} 完全一致（咬钩检测、收杆节奏、自动换竿、防断竿），
 * 额外增加<b>自动储物</b>：可输入指定坐标；一旦检测到背包满，立即用男中音（Baritone）寻路到该坐标的
 * 容器，把钓鱼产物（除鱼竿外的物品）存入其中，然后返回原位置、原角度、原朝向，继续钓鱼。
 *
 * <p>钓鱼部分逐行对照 {@code meteordevelopment.meteorclient.systems.modules.player.AutoFish}（1.21.8 源码）：
 * 使用 {@code mc.player.fishHook} 状态机（{@code State.BOBBING} / 钩中实体）与 {@code caughtFish} 判定咬钩，
 * 仅在 {@code catchDelay} 后收杆；{@code auto-switch} / {@code anti-break} / {@code auto-cast} / {@code cast-delay}
 * / {@code catch-delay} 设置与原版一致。为不依赖彗星内部的 mixin 访问器，咬钩判定改用对 {@code caughtFish}
 * 字段的反射（缓存），与原版行为等价且跨 1.21.1/1.21.4/1.21.8 同份源码可用。</p>
 *
 * <p>储物部分为独立状态机，不改动任何钓鱼逻辑，仅在「背包满」这一触发点切入，结束后再无缝切回钓鱼。</p>
 */
public class AutoFishStorage extends Module {

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgStorage = settings.createGroup("自动储物");

    // ===== 钓鱼设置（与彗星本体 AutoFish 一致）=====
    private final Setting<Boolean> autoSwitch = sgGeneral.add(new BoolSetting.Builder()
        .name("auto-switch")
        .description("自动切换到钓鱼竿。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> antiBreak = sgGeneral.add(new BoolSetting.Builder()
        .name("anti-break")
        .description("避免使用即将损坏（再抛一次就会断）的鱼竿。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> autoCast = sgGeneral.add(new BoolSetting.Builder()
        .name("auto-cast")
        .description("自动抛出钓鱼竿。")
        .defaultValue(true)
        .build());

    private final Setting<Integer> castDelay = sgGeneral.add(new IntSetting.Builder()
        .name("cast-delay")
        .description("若浮漂没能落进水里，两次抛竿之间等待的刻数。")
        .defaultValue(14)
        .min(1)
        .sliderMax(60)
        .build());

    private final Setting<Integer> catchDelay = sgGeneral.add(new IntSetting.Builder()
        .name("catch-delay")
        .description("咬钩后到收杆之间等待的刻数。")
        .defaultValue(6)
        .min(1)
        .sliderMax(20)
        .build());

    // ===== 自动储物设置 =====
    private final Setting<Boolean> storageEnabled = sgStorage.add(new BoolSetting.Builder()
        .name("启用自动储物")
        .description("背包满后，用男中音寻路到指定坐标的容器存入钓鱼产物，再返回原位继续钓鱼。")
        .defaultValue(true)
        .build());

    private final Setting<Integer> storageX = sgStorage.add(new IntSetting.Builder()
        .name("储物坐标X")
        .description("储物容器（箱子/潜影盒等）的方块 X 坐标。")
        .defaultValue(0)
        .build());

    private final Setting<Integer> storageY = sgStorage.add(new IntSetting.Builder()
        .name("储物坐标Y")
        .description("储物容器的方块 Y 坐标。")
        .defaultValue(64)
        .build());

    private final Setting<Integer> storageZ = sgStorage.add(new IntSetting.Builder()
        .name("储物坐标Z")
        .description("储物容器的方块 Z 坐标。")
        .defaultValue(0)
        .build());

    private final Setting<Boolean> keepRod = sgStorage.add(new BoolSetting.Builder()
        .name("保留鱼竿")
        .description("存入时只存「非鱼竿」物品（钓鱼产物），鱼竿始终留在背包以便继续钓。关闭则把所有物品都存进去。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> notify = sgStorage.add(new BoolSetting.Builder()
        .name("提示")
        .description("储物往返时在聊天栏提示状态（仅本地）。")
        .defaultValue(true)
        .build());

    // ===== 钓鱼运行时（与彗星一致）=====
    private double castDelayLeft = 0.0;
    private double catchDelayLeft = 0.0;
    private boolean wasHooked = false;

    // ===== 储物状态机 =====
    private enum State { FISHING, GO_STORAGE, DEPOSIT, RETURN }
    private State state = State.FISHING;

    /** 离开钓鱼点时记录的原位置/朝向/选中槽，用于储物后还原。 */
    private Vec3 returnPos = Vec3.ZERO;
    private float returnYaw = 0f;
    private float returnPitch = 0f;
    private int returnSlot = 0;

    private int subTimer = 0; // 通用子状态计时（开屏/寻路超时）

    public AutoFishStorage() {
        super(Addon.CATEGORY, "auto-fish-storage", "持续钓鱼：钓鱼逻辑与彗星一致，背包满自动寻路储物后返回原位继续钓。");
    }

    @Override
    public void onActivate() {
        castDelayLeft = 0.0;
        catchDelayLeft = 0.0;
        wasHooked = false;
        state = State.FISHING;
        subTimer = 0;
    }

    @Override
    public void onDeactivate() {
        Object b = BaritoneBridge.getPrimary();
        if (b != null) BaritoneBridge.cancel(b);
        state = State.FISHING;
        subTimer = 0;
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (!isActive()) return;
        Minecraft client = Minecraft.getInstance();
        LocalPlayer player = client.player;
        if (player == null || client.level == null) return;

        switch (state) {
            case FISHING -> {
                runFishing(client, player);
                checkStorage(client, player);
            }
            case GO_STORAGE -> tickGoStorage(client, player);
            case DEPOSIT -> tickDeposit(client, player);
            case RETURN -> tickReturn(client, player);
        }
    }

    // ===================== 钓鱼（与彗星 AutoFish 逐行对照）=====================

    private void runFishing(Minecraft client, LocalPlayer player) {
        int bestRodSlot = findBestRod(player);
        if (autoSwitch.get() && bestRodSlot != -1 && DV.of(McApi.class).getSelectedSlot(player.getInventory()) != bestRodSlot) {
            DV.of(McApi.class).setSelectedSlot(player.getInventory(), bestRodSlot);
        }
        if (!(player.getMainHandItem().getItem() instanceof FishingRodItem)) return;
        tryCast(client, player);
        tryCatch(client, player);
    }

    private void tryCast(Minecraft client, LocalPlayer player) {
        if (player.fishing != null) return;
        if (!autoCast.get()) return;
        if (castDelayLeft > 0) {
            castDelayLeft -= 1.0;
            return;
        }
        useRod(client, player);
    }

    private void tryCatch(Minecraft client, LocalPlayer player) {
        if (player.fishing == null) return;
        if (player.fishing.getHookedIn() != null) {
            useRod(client, player);
            return;
        }
        if (!isBobbing(player.fishing)) return;
        if (!wasHooked) {
            if (hasCaughtFish(player.fishing)) {
                catchDelayLeft = catchDelay.get();
                wasHooked = true;
            }
            return;
        }
        if (catchDelayLeft > 0) {
            catchDelayLeft -= 1.0;
            return;
        }
        useRod(client, player);
    }

    private void useRod(Minecraft client, LocalPlayer player) {
        client.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        wasHooked = false;
        castDelayLeft = castDelay.get();
    }

    private int findBestRod(LocalPlayer player) {
        int bestSlot = -1;
        int bestScore = -1;
        for (int i = 0; i < 9; i++) {
            ItemStack stack = player.getInventory().getItem(i);
            if (!(stack.getItem() instanceof FishingRodItem)) continue;
            if (antiBreak.get() && stack.getDamageValue() == stack.getMaxDamage() - 1) continue;
            int score = 0;
            score += Utils.getEnchantmentLevel(stack, Enchantments.LUCK_OF_THE_SEA);
            score += Utils.getEnchantmentLevel(stack, Enchantments.LURE);
            score += Utils.getEnchantmentLevel(stack, Enchantments.MENDING);
            score += Utils.getEnchantmentLevel(stack, Enchantments.UNBREAKING);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = i;
            }
            if (score == 10) break; // 满配鱼竿
        }
        return bestSlot;
    }

    /** 咬钩判定：复用彗星访问器读取的 {@code caughtFish} 字段，缓存反射避免每刻开销。 */
    private static Field caughtFishField;
    private static Method hasCaughtFishMethod;
    private static Field stateField;
    private static Object bobbingConst;
    private static boolean reflectInit = false;
    private static boolean hasCaughtFish(FishingHook bobber) {
        if (bobber == null) return false;
        if (!reflectInit) {
            reflectInit = true;
            try {
                hasCaughtFishMethod = FishingHook.class.getMethod("hasCaughtFish");
            } catch (NoSuchMethodException e) {
                for (String fieldName : new String[] {"caughtFish", "biting"}) {
                    try {
                        caughtFishField = FishingHook.class.getDeclaredField(fieldName);
                        caughtFishField.setAccessible(true);
                        break;
                    } catch (NoSuchFieldException ignored) { }
                }
            }
            // 26.1+ 官方命名里咬钩状态字段是 biting，状态字段是 currentState（枚举 FishHookState.BOBBING）；
            // 用反射读取并在无法判定时退化为「视为在水中浮动」（不影响咬钩检测）。
            for (String fieldName : new String[] {"state", "currentState"}) {
                try {
                    stateField = FishingHook.class.getDeclaredField(fieldName);
                    stateField.setAccessible(true);
                    Field bobbingField = stateField.getType().getField("BOBBING");
                    bobbingField.setAccessible(true);
                    bobbingConst = bobbingField.get(null);
                    break;
                } catch (Throwable ignored) { }
            }
        }
        try {
            if (hasCaughtFishMethod != null) return (Boolean) hasCaughtFishMethod.invoke(bobber);
            if (caughtFishField != null) return caughtFishField.getBoolean(bobber);
        } catch (Throwable ignored) { }
        return false;
    }

    /** 浮漂是否处于「浮动(BOBBING)」状态；无法判定时返回 true（继续处理）。 */
    private static boolean isBobbing(FishingHook bobber) {
        if (bobber == null) return false;
        if (stateField == null || bobbingConst == null) return true;
        try {
            return stateField.get(bobber) == bobbingConst;
        } catch (Throwable t) {
            return true;
        }
    }

    // ===================== 自动储物 =====================

    private BlockPos storagePos() {
        return new BlockPos(storageX.get(), storageY.get(), storageZ.get());
    }

    private boolean shouldDeposit(ItemStack s) {
        if (s.isEmpty()) return false;
        if (keepRod.get() && s.getItem() instanceof FishingRodItem) return false;
        return true;
    }

    private void checkStorage(Minecraft client, LocalPlayer player) {
        if (!storageEnabled.get()) return;
        if (!BaritoneBridge.present()) {
            if (notify.get()) info("§c[fuyi-持续钓鱼] 未检测到 Baritone，无法自动储物，请安装 Baritone。");
            return;
        }
        if (player.getInventory().getFreeSlot() >= 0) return; // 背包没满

        // 背包满 → 记录原位、收线、切入储物
        returnPos = player.getPosition(1.0F);
        returnYaw = player.getYRot();
        returnPitch = player.getXRot();
        returnSlot = DV.of(McApi.class).getSelectedSlot(player.getInventory());
        wasHooked = false;
        castDelayLeft = 0;
        catchDelayLeft = 0;

        if (player.fishing != null) {
            client.gameMode.useItem(player, InteractionHand.MAIN_HAND); // 收杆，避免离开期间白钓
        }

        Object b = BaritoneBridge.getPrimary();
        if (b != null) BaritoneBridge.pathNear(b, storagePos(), 1);
        state = State.GO_STORAGE;
        subTimer = 0;
        if (notify.get()) info("§b[fuyi-持续钓鱼] 背包已满，前往储物坐标 " + posStr(storagePos()) + " 存放钓鱼产物。");
    }

    private void tickGoStorage(Minecraft client, LocalPlayer player) {
        Object b = BaritoneBridge.getPrimary();
        double dist = player.getPosition(1.0F).distanceTo(Vec3.atCenterOf(storagePos()));
        if (dist <= 3.2 && (b == null || !BaritoneBridge.isPathing(b))) {
            if (b != null) BaritoneBridge.cancel(b);
            state = State.DEPOSIT;
            subTimer = 0;
            return;
        }
        if (b != null && !BaritoneBridge.isPathing(b)) {
            BaritoneBridge.pathNear(b, storagePos(), 1);
        }
        if (++subTimer > 400) {
            if (b != null) BaritoneBridge.cancel(b);
            if (notify.get()) info("§c[fuyi-持续钓鱼] 无法寻路到储物坐标，放弃本次储物，返回原位。");
            startReturn(client, player);
        }
    }

    private void tickDeposit(Minecraft client, LocalPlayer player) {
        AbstractContainerMenu h = player.containerMenu;
        if (h == null || h == player.inventoryMenu || !ContainerSlots.isContainer(h)) {
            // 还没开屏：先确认坐标处有容器，再右键打开
            if (client.level.getBlockState(storagePos()).isAir()) {
                if (notify.get()) info("§c[fuyi-持续钓鱼] 储物坐标 " + posStr(storagePos()) + " 处没有容器，放弃储物。");
                startReturn(client, player);
                return;
            }
            client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                new BlockHitResult(Vec3.atCenterOf(storagePos()), Direction.UP, storagePos(), false));
            if (++subTimer > 40) {
                if (notify.get()) info("§c[fuyi-持续钓鱼] 无法打开储物容器（可能被阻挡或不是容器），放弃储物。");
                startReturn(client, player);
            }
            return;
        }

        // 已开屏：每刻存入少量（限速，避免单刻爆发 clickSlot 触发 Grim 发包检查）
        int size = ContainerSlots.containerSize(h);
        int total = h.slots.size();
        int moved = 0;
        int PER_TICK = 3;
        for (int i = size; i < total && moved < PER_TICK; i++) {
            ItemStack s = h.getSlot(i).getItem();
            if (shouldDeposit(s)) {
                client.gameMode.handleContainerInput(h.containerId, i, 0, ContainerInput.QUICK_MOVE, player);
                moved++;
            }
        }

        if (moved == 0) {
            boolean stillLeft = playerStillHasDepositable(player);
            if (stillLeft && notify.get()) {
                info("§e[fuyi-持续钓鱼] 储物容器已满，仍有钓鱼产物未能存入。");
            }
            player.closeContainer();
            if (client.screen != null) client.setScreen(null);
            startReturn(client, player);
        }
    }

    private boolean playerStillHasDepositable(LocalPlayer player) {
        for (int i = 0; i < 36; i++) { // 仅主背包+快捷栏（0..35），不碰盔甲/副手
            if (shouldDeposit(player.getInventory().getItem(i))) return true;
        }
        return false;
    }

    private void startReturn(Minecraft client, LocalPlayer player) {
        Object b = BaritoneBridge.getPrimary();
        if (b != null) BaritoneBridge.pathNear(b, BlockPos.containing(returnPos), 1);
        state = State.RETURN;
        subTimer = 0;
    }

    private void tickReturn(Minecraft client, LocalPlayer player) {
        Object b = BaritoneBridge.getPrimary();
        double dist = player.getPosition(1.0F).distanceTo(returnPos);
        if (dist <= 1.6 && (b == null || !BaritoneBridge.isPathing(b))) {
            if (b != null) BaritoneBridge.cancel(b);
            // 还原原朝向 + 原选中槽，继续钓鱼
            DV.of(McApi.class).setSelectedSlot(player.getInventory(), returnSlot);
            DV.of(McApi.class).sendLook(player, player.getX(), player.getY(), player.getZ(),
                returnYaw, returnPitch, player.onGround());
            state = State.FISHING;
            if (notify.get()) info("§a[fuyi-持续钓鱼] 已返回原位，继续钓鱼。");
            return;
        }
        if (b != null && !BaritoneBridge.isPathing(b)) {
            BaritoneBridge.pathNear(b, BlockPos.containing(returnPos), 1);
        }
        if (++subTimer > 400) {
            if (b != null) BaritoneBridge.cancel(b);
            if (notify.get()) info("§e[fuyi-持续钓鱼] 无法精确返回原位，就地继续钓鱼。");
            state = State.FISHING;
        }
    }

    private static String posStr(BlockPos p) {
        return "(" + p.getX() + "," + p.getY() + "," + p.getZ() + ")";
    }
}
