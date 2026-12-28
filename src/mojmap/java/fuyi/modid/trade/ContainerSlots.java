package fuyi.modid.trade;

import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.item.ItemStack;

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
    public static int containerSize(AbstractContainerMenu h) {
        if (h instanceof ChestMenu g) {
            return g.getRowCount() * 9;
        }
        if (h instanceof ShulkerBoxMenu) {
            return 27;
        }
        return 0;
    }

    public static boolean isContainer(AbstractContainerMenu h) {
        return h instanceof ChestMenu || h instanceof ShulkerBoxMenu;
    }

    /**
     * 从容器区取出至多 {@code maxStacks} 组匹配物品到玩家背包（shift 点击）。
     * 返回实际点击搬运的组数。
     */
    public static int withdraw(Minecraft client, LocalPlayer p, AbstractContainerMenu h,
                               Predicate<ItemStack> match, int maxStacks) {
        int size = containerSize(h);
        int moved = 0;
        for (int i = 0; i < size && moved < maxStacks; i++) {
            ItemStack s = h.getSlot(i).getItem();
            if (!s.isEmpty() && match.test(s)) {
                client.gameMode.handleContainerInput(h.containerId, i, 0, ContainerInput.QUICK_MOVE, p);
                moved++;
            }
        }
        return moved;
    }

    /**
     * 把玩家背包区里所有匹配物品存入容器（shift 点击）。
     * 返回本次点击搬运的组数。
     */
    public static int deposit(Minecraft client, LocalPlayer p, AbstractContainerMenu h,
                              Predicate<ItemStack> match) {
        int size = containerSize(h);
        int total = h.slots.size();
        int moved = 0;
        for (int i = size; i < total; i++) {
            ItemStack s = h.getSlot(i).getItem();
            if (!s.isEmpty() && match.test(s)) {
                client.gameMode.handleContainerInput(h.containerId, i, 0, ContainerInput.QUICK_MOVE, p);
                moved++;
            }
        }
        return moved;
    }

    /** 容器区是否已满（每个槽位都非空）。用于判定输出容器塞满。 */
    public static boolean isContainerFull(AbstractContainerMenu h) {
        int size = containerSize(h);
        for (int i = 0; i < size; i++) {
            if (h.getSlot(i).getItem().isEmpty()) {
                return false;
            }
        }
        return size > 0;
    }

    /** 统计玩家背包区内匹配物品的「物品数量」总和（非组数）。 */
    public static int countInPlayer(AbstractContainerMenu h, Predicate<ItemStack> match) {
        int size = containerSize(h);
        int total = h.slots.size();
        int count = 0;
        for (int i = size; i < total; i++) {
            ItemStack s = h.getSlot(i).getItem();
            if (!s.isEmpty() && match.test(s)) {
                count += s.getCount();
            }
        }
        return count;
    }
}
