package fuyi.modid;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Categories;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.SlotUtils;
import net.minecraft.entity.player.PlayerInventory;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import fuyi.modid.OminousBottleReader;
import fuyi.modid.dynamic.DV;
import fuyi.modid.McApi;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;

import java.lang.reflect.Method;

/**
 * 彗星端模块「自动喝药」。
 *
 * <p>按三种模式自动饮用不祥之瓶（Ominous Bottle）：
 * <ul>
 *   <li><b>前哨站模式</b>：检查玩家是否处于一场袭击中，袭击中不喝，袭击结束立即喝。</li>
 *   <li><b>试炼模式</b>：玩家身上存在试炼之兆时不喝，没有试炼之兆就喝。</li>
 *   <li><b>定时模式</b>：固定间隔（分钟）喝，1–40 分钟可调。</li>
 * </ul>
 * 无论哪种模式，都可以在「可消耗等级」里勾选允许喝掉的不祥之瓶等级（I–V，优先喝等级最高的）。
 * 当背包与物品栏里没有任何被勾选等级的不祥之瓶时，模块自动关闭。所有提示只发给自己。</p>
 */
public class AutoDrink extends Module {

    /** 喝药模式；枚举覆写 toString 以显示中文。 */
    public enum DrinkMode {
        OUTPOST("前哨站模式"),
        TRIAL("试炼模式"),
        TIMED("定时模式");

        private final String label;

        DrinkMode(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgLevels = settings.createGroup("可消耗等级（勾选）");

    private final Setting<DrinkMode> mode = sgGeneral.add(new EnumSetting.Builder<DrinkMode>()
        .name("模式")
        .description("前哨站模式：处于袭击中不喝，袭击结束立即喝；试炼模式：有试炼之兆不喝，否则喝；定时模式：固定间隔喝。")
        .defaultValue(DrinkMode.TIMED)
        .build());

    private final Setting<Integer> interval = sgGeneral.add(new IntSetting.Builder()
        .name("定时间隔(分钟)")
        .description("定时模式下，每隔多少分钟喝一瓶。范围 1–40。")
        .defaultValue(5).min(1).max(40).sliderMin(1).sliderMax(40)
        .visible(() -> mode.get() == DrinkMode.TIMED)
        .build());

    // 五个等级勾选框：勾选的等级才会被消耗，优先消耗等级最高的。
    private final Setting<Boolean> lvl1 = sgLevels.add(new BoolSetting.Builder().name("消耗 I 级").defaultValue(true).build());
    private final Setting<Boolean> lvl2 = sgLevels.add(new BoolSetting.Builder().name("消耗 II 级").defaultValue(true).build());
    private final Setting<Boolean> lvl3 = sgLevels.add(new BoolSetting.Builder().name("消耗 III 级").defaultValue(true).build());
    private final Setting<Boolean> lvl4 = sgLevels.add(new BoolSetting.Builder().name("消耗 IV 级").defaultValue(true).build());
    private final Setting<Boolean> lvl5 = sgLevels.add(new BoolSetting.Builder().name("消耗 V 级").defaultValue(true).build());

    // ---- 喝药状态机 ----
    private boolean drinking = false;
    private int drinkingSourceScreen = -1; // 用户原物品所在的屏幕处理器槽（喝完搬回选中热键栏格）；-1 表示无需
    private int drinkTimer = 0;
    private int drinkingLevel = 1;
    private long nextDrinkTick = 0;

    private static final int DRINK_HOLD = 36;   // 喝一瓶的按压时长缓冲（tick ≈ 1.8s）
    private static final int DRINK_SETTLE = 8;  // 开始后等待服务器同步/起喝的 tick

    /** 非定时模式下两瓶之间的间隔（tick）。避免一瓶接一瓶瞬间喝光。 */
    private static final int DRINK_COOLDOWN = 40; // 2 秒

    public AutoDrink() {
        super(Addon.CATEGORY, "自动喝药", "按模式自动饮用不祥之瓶。");
    }

    @Override
    public void onDeactivate() {
        if (drinking && MinecraftClient.getInstance().player != null) {
            // ★2.6.172：改走全局所有权锁 —— 只放自己那一份，绝不把别人（AutoEat）按着的键放掉
            fuyi.modid.supply.UseKeyLock.release(this);
        }
        drinking = false;
        drinkingSourceScreen = -1;
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!isActive()) {
            return;
        }
        MinecraftClient client = MinecraftClient.getInstance();
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null) {
            return;
        }

        // 正在喝：推进喝药序列
        if (drinking) {
            tickDrink(client, player);
            return;
        }

        // 找一瓶被允许等级的不祥之瓶（优先等级最高）
        int slot = findBottleSlot(player);
        if (slot < 0) {
            info("§e[fuyi-喝药] 背包/物品栏中没有可选等级的不祥之瓶，已自动关闭。");
            if (isActive()) {
                toggle();
            }
            return;
        }

        // 间隔还没到
        if (client.world.getTime() < nextDrinkTick) {
            return;
        }

        // 全局防护：只要身上带有「不详之兆」，任何模式都不喝（避免叠加/误触发袭击）
        if (player.hasStatusEffect(StatusEffects.BAD_OMEN)) {
            return;
        }

        // 按模式决定是否现在喝
        boolean canDrink;
        switch (mode.get()) {
            case OUTPOST -> canDrink = !inRaid(client, player);
            case TRIAL   -> canDrink = !player.hasStatusEffect(StatusEffects.TRIAL_OMEN);
            default      -> canDrink = true; // TIMED
        }
        if (canDrink) {
            startDrink(client, player, slot);
        }
    }

    /** 把瓶子换到「选中热键栏槽」并开始喝；喝完由 finishDrink 切回原格。
     *  localSlot 为 Inventory 本地索引；通过 SlotUtils.indexToId 转成 ScreenHandler 屏槽再 clickSlot。 */
    private void startDrink(MinecraftClient client, ClientPlayerEntity player, int localSlot) {
        // ★2.6.172：界面开着时不动主手（切槽/点击会和玩家的操作打架，且点击可能被整包丢弃）
        if (client.currentScreen != null || fuyi.modid.supply.SlotUtil.foreignScreen(player)) {
            return;
        }
        drinkingLevel = levelOf(player.getInventory().getStack(localSlot));
        int selLocal = DV.of(McApi.class).getSelectedSlot(player.getInventory());
        int selScreen = SlotUtils.indexToId(selLocal);
        drinkingSourceScreen = -1;

        if (localSlot != selLocal && selScreen >= 0) {
            int fromScreen = SlotUtils.indexToId(localSlot);
            if (fromScreen >= 0) {
                int sync = player.playerScreenHandler.syncId;
                client.interactionManager.clickSlot(sync, fromScreen, 0, SlotActionType.PICKUP, player);
                client.interactionManager.clickSlot(sync, selScreen, 0, SlotActionType.PICKUP, player);
                client.interactionManager.clickSlot(sync, fromScreen, 0, SlotActionType.PICKUP, player);
                drinkingSourceScreen = fromScreen; // 用户原物品被换到了这里
            }
        }

        fuyi.modid.supply.UseKeyLock.acquire(this);   // ★2.6.172：引用计数持有，收尾只放自己这一份
        drinking = true;
        drinkTimer = 0;
        info("§b[fuyi-喝药] 喝下不祥之瓶 " + roman(drinkingLevel) + "（" + mode.get() + "）");
    }

    /** 推进喝药：前 DRINK_SETTLE tick 等同步/起喝，之后停止 use（喝完）或超时才收尾。 */
    private void tickDrink(MinecraftClient client, ClientPlayerEntity player) {
        drinkTimer++;
        boolean stopped = !player.isUsingItem();
        if ((drinkTimer > DRINK_SETTLE && stopped) || drinkTimer > DRINK_HOLD) {
            finishDrink(client, player);
        }
    }

    private void finishDrink(MinecraftClient client, ClientPlayerEntity player) {
        fuyi.modid.supply.UseKeyLock.release(this);   // ★2.6.172：不再直接 setPressed(false)（会打断 AutoEat 进食）
        if (drinkingSourceScreen >= 0) {
            int selScreen = SlotUtils.indexToId(DV.of(McApi.class).getSelectedSlot(player.getInventory()));
            if (selScreen >= 0) {
                int sync = player.playerScreenHandler.syncId;
                client.interactionManager.clickSlot(sync, drinkingSourceScreen, 0, SlotActionType.PICKUP, player);
                client.interactionManager.clickSlot(sync, selScreen, 0, SlotActionType.PICKUP, player);
                client.interactionManager.clickSlot(sync, drinkingSourceScreen, 0, SlotActionType.PICKUP, player);
            }
            drinkingSourceScreen = -1;
        }
        drinking = false;
        long intervalTicks = (mode.get() == DrinkMode.TIMED)
                ? (long) interval.get() * 1200
                : DRINK_COOLDOWN;
        nextDrinkTick = client.world.getTime() + intervalTicks;
    }

    /** 在玩家背包+物品栏+副手里找一瓶被允许等级的不祥之瓶，返回本地索引（优先等级最高）。找不到返回 -1。
     *  遍历范围：热键栏 0–8 / 主背包 9–35 / 盔甲 36–39 / 副手 40（均为 Inventory 本地索引）。 */
    private int findBottleSlot(ClientPlayerEntity player) {
        int bestSlot = -1;
        int bestLevel = -1;
        PlayerInventory inv = player.getInventory();
        for (int i = 0; i <= SlotUtils.OFFHAND; i++) {
            ItemStack s = inv.getStack(i);
            if (s.isEmpty() || !s.isOf(Items.OMINOUS_BOTTLE)) {
                continue;
            }
            int lvl = levelOf(s);
            if (!levelAllowed(lvl)) {
                continue;
            }
            if (lvl > bestLevel) {
                bestLevel = lvl;
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    /** 读取不祥之瓶的等级（1–5）。等级由 OminousBottleReader 按版本分发读取。 */
    private int levelOf(ItemStack stack) {
        return DV.of(OminousBottleReader.class).levelOf(stack);
    }

    private boolean levelAllowed(int lvl) {
        return switch (lvl) {
            case 1 -> lvl1.get();
            case 2 -> lvl2.get();
            case 3 -> lvl3.get();
            case 4 -> lvl4.get();
            case 5 -> lvl5.get();
            default -> false;
        };
    }

    /** 玩家是否正处于一场袭击中（getRaidManager 在客户端为包级私有，故用反射调用）。 */
    private boolean inRaid(MinecraftClient client, ClientPlayerEntity player) {
        try {
            Object world = client.world;
            Method m1 = findMethod(world.getClass(), "getRaidManager");
            if (m1 == null) {
                return false;
            }
            Object rm = m1.invoke(world);
            if (rm == null) {
                return false;
            }
            Method m2 = findMethod(rm.getClass(), "getRaid", LivingEntity.class);
            if (m2 == null) {
                m2 = findMethod(rm.getClass(), "getRaid", PlayerEntity.class);
            }
            if (m2 == null) {
                return false;
            }
            Object raid = m2.invoke(rm, player);
            if (raid == null) {
                return false;
            }
            Method m3 = findMethod(raid.getClass(), "isActive");
            if (m3 == null) {
                return false;
            }
            return (Boolean) m3.invoke(raid);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 沿继承链查找方法（含包级私有），并放开访问限制。 */
    private static Method findMethod(Class<?> clazz, String name, Class<?>... paramTypes) {
        Class<?> c = clazz;
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static String roman(int n) {
        return switch (n) {
            case 1 -> "I";
            case 2 -> "II";
            case 3 -> "III";
            case 4 -> "IV";
            case 5 -> "V";
            default -> String.valueOf(n);
        };
    }
}
