package fuyi.modid.flight;

import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * LeavesHack InventoryUtil 移植（裁剪版）：只保留甲飞需要的背包操作——
 * sendPacket / findItemInventorySlot(含盔甲槽) / inventorySwap(背包鬼手) / switchToSlot / findItem(热键栏)。
 * 已去掉 GlobalSetting(noBadPackets/clientSwitch) 与 BlockUtil(shiftBlocks) 依赖。
 */
public class FlyInventory {
    private static int lastSlot = -1;
    private static int lastSelect = -1;

    public static void sendPacket(Packet<?> packet) {
        mc.getConnection().send(packet);
    }

    /**
     * 找物品所在槽，返回【PlayerScreenHandler 屏幕槽】供 clickSlot 直接使用：
     *   热键栏 0-8   -> 36-44
     *   主背包 9-35  -> 9-35（1:1）
     *   副手 40      -> 45
     * ★ 与 LeavesHack 原版的差异（修复「甲飞把鞘翅塞进合成栏」）：
     *   原版 `i < 9 ? i + 36 : i` 把盔甲槽 36-39 原样返回，而屏幕槽 36-39 其实是热键栏 0-3、
     *   屏幕槽 0-4 才是合成结果/2x2 合成栏。于是「已穿在胸甲槽(38)的鞘翅」会被当成屏幕槽 38
     *   （=热键栏第 3 格），每 tick 反复穿脱并把热键栏物品顶来顶去；同理副手 40 会被当成
     *   热键栏第 5 格。故此处跳过盔甲槽（它们不是可换装的"备份源"），并把副手映射为 45。
     */
    public static int findItemInventorySlot(Item item) {
        for (int i = 0; i < 41; ++i) {
            if (i >= 36 && i <= 39) continue;   // 盔甲槽：跳过（见上说明）
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (stack.getItem() == item) return i < 9 ? i + 36 : (i == 40 ? 45 : i);
        }
        return -1;
    }

    /** 热键栏内找物品（0-8）。 */
    public static int findItem(Item item) {
        for (int i = 0; i < 9; ++i) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (stack.getItem() == item) return i;
        }
        return -1;
    }

    /** 背包鬼手：把 slot（45 槽位编号）的物品换到热键栏 selectedSlot，再换回。 */
    public static void inventorySwap(int slot, int selectedSlot) {
        if (slot == lastSlot) {
            switchToSlot(lastSelect);
            lastSlot = -1;
            lastSelect = -1;
            return;
        }
        if (slot - 36 == selectedSlot) return;
        if (slot - 36 >= 0) {
            lastSlot = slot;
            lastSelect = selectedSlot;
            switchToSlot(slot - 36);
            return;
        }
        mc.gameMode.handleContainerInput(mc.player.containerMenu.containerId, slot, selectedSlot, ContainerInput.SWAP, mc.player);
    }

    /** 切热键栏槽位并发包。 */
    public static void switchToSlot(int slot) {
        DV.of(McApi.class).setSelectedSlot(mc.player.getInventory(), slot);
        sendPacket(new ServerboundSetCarriedItemPacket(slot));
    }
}
