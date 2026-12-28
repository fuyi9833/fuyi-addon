package fuyi.modid.impl.v1211;

import fuyi.modid.ShulkerBoxReader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.inventory.Inventories;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.world.World;

import java.util.List;

/**
 * 1.21.1 实现：潜影盒内容在 NBT 的 BlockEntityTag 内（组件时代之前的写法）。
 * 通过 DataComponentTypes.BLOCK_ENTITY_DATA 取到 NbtComponent，再 readNbt 还原。
 */
public class ShulkerContainerImpl implements fuyi.modid.ShulkerBoxReader {
    @Override
    public List<ItemStack> getItems(ItemStack shulker) {
        DefaultedList<ItemStack> inner = DefaultedList.ofSize(27, ItemStack.EMPTY);
        NbtComponent be = shulker.getComponents().get(DataComponentTypes.BLOCK_ENTITY_DATA);
        if (be != null) {
            NbtCompound nbt = be.getNbt();
            if (nbt != null) {
                MinecraftClient client = MinecraftClient.getInstance();
                World world = client.world;
                // 1.21.1 的 Inventories.readNbt 需要第三个参数 RegistryWrapper.WrapperLookup
                Inventories.readNbt(nbt, inner, world.getRegistryManager());
            }
        }
        return inner;
    }
}
