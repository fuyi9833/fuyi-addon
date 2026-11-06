package fuyi.modid.impl.v1215;

import fuyi.modid.ShulkerBoxReader;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;
import net.minecraft.util.collection.DefaultedList;
import java.util.List;

/**
 * 1.21.2+ 实现：潜影盒内容在 DataComponentTypes.CONTAINER 组件内。
 */
public class ShulkerContainerImpl implements fuyi.modid.ShulkerBoxReader {
    @Override
    public List<ItemStack> getItems(ItemStack shulker) {
        DefaultedList<ItemStack> inner = DefaultedList.ofSize(27, ItemStack.EMPTY);
        ContainerComponent c = shulker.get(DataComponentTypes.CONTAINER);
        if (c != null) {
            c.copyTo(inner);
        }
        return inner;
    }
}
