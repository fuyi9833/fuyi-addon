package fuyi.modid.trade;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.ShulkerBoxScreenHandler;
import net.minecraft.screen.slot.SlotActionType;

import java.util.function.Predicate;

/**
 * 通用容器（箱子 / 潜影盒）在打开状态下的槽位读写工具。
 *
 * <p>{@code ScreenHandler.slots} 前半段是容器本身的槽位、后半段是玩家背包。这里提供
 * 「容器槽位数」判定，以及以 {@code QUICK_MOVE}（shift 点击）在容器与背包之间搬运整组物品的
 * 取出 / 存入辅助。所有 {@code clickSlot} 都走客户端交互管理器，会同步到服务器。</p>
 */
public final class ContainerSlots {

    private ContainerSlots() {
    }

    /** 该容器（不含玩家背包区）的槽位数量；非通用容器返回 0。 */
    public static int containerSize(ScreenHandler h) {
        if (h instanceof GenericContainerScreenHandler g) {
            return g.getRows() * 9;
        }
        if (h instanceof ShulkerBoxScreenHandler) {
            return 27;
        }
        return 0;
    }

    public static boolean isContainer(ScreenHandler h) {
        return h instanceof GenericContainerScreenHandler || h instanceof ShulkerBoxScreenHandler;
    }

    /**
     * 从容器区取出至多 {@code maxStacks} 组匹配物品到玩家背包（shift 点击）。
     * 返回实际点击搬运的组数。
     */
    public static int withdraw(MinecraftClient client, ClientPlayerEntity p, ScreenHandler h,
                               Predicate<ItemStack> match, int maxStacks) {
        int size = containerSize(h);
        int moved = 0;
        for (int i = 0; i < size && moved < maxStacks; i++) {
            ItemStack s = h.getSlot(i).getStack();
            if (!s.isEmpty() && match.test(s)) {
                client.interactionManager.clickSlot(h.syncId, i, 0, SlotActionType.QUICK_MOVE, p);
                moved++;
            }
        }
        return moved;
    }

    /**
     * 把玩家背包区里所有匹配物品存入容器（shift 点击）。
     * 返回本次点击搬运的组数。
     */
    public static int deposit(MinecraftClient client, ClientPlayerEntity p, ScreenHandler h,
                              Predicate<ItemStack> match) {
        int size = containerSize(h);
        int total = h.slots.size();
        int moved = 0;
        for (int i = size; i < total; i++) {
            ItemStack s = h.getSlot(i).getStack();
            if (!s.isEmpty() && match.test(s)) {
                client.interactionManager.clickSlot(h.syncId, i, 0, SlotActionType.QUICK_MOVE, p);
                moved++;
            }
        }
        return moved;
    }

    /** 容器区是否已满（每个槽位都非空）。用于判定输出容器塞满。 */
    public static boolean isContainerFull(ScreenHandler h) {
        int size = containerSize(h);
        for (int i = 0; i < size; i++) {
            if (h.getSlot(i).getStack().isEmpty()) {
                return false;
            }
        }
        return size > 0;
    }

    /** 统计玩家背包区内匹配物品的「物品数量」总和（非组数）。 */
    public static int countInPlayer(ScreenHandler h, Predicate<ItemStack> match) {
        int size = containerSize(h);
        int total = h.slots.size();
        int count = 0;
        for (int i = size; i < total; i++) {
            ItemStack s = h.getSlot(i).getStack();
            if (!s.isEmpty() && match.test(s)) {
                count += s.getCount();
            }
        }
        return count;
    }
}
