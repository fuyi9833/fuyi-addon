package fuyi.modid.impl.v2612;

import fuyi.modid.ShulkerBoxReader;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;

import java.util.List;

/**
 * 26.1+ 实现：潜影盒内容在 {@code DataComponents.CONTAINER} 组件内。
 */
public class ShulkerContainerImpl implements ShulkerBoxReader {
    @Override
    public List<ItemStack> getItems(ItemStack shulker) {
        NonNullList<ItemStack> inner = NonNullList.withSize(27, ItemStack.EMPTY);
        ItemContainerContents c = shulker.get(DataComponents.CONTAINER);
        if (c != null) {
            c.copyInto(inner);
        }
        return inner;
    }
}
