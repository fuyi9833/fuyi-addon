package fuyi.modid.impl.v1215;

import fuyi.modid.OminousBottleReader;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.OminousBottleAmplifierComponent;
import net.minecraft.item.ItemStack;

/**
 * 1.21.2+ 实现：不祥之瓶等级存在专门的 OminousBottleAmplifierComponent 值类的 value() 上。
 */
public class OminousBottleAmplifierImpl implements fuyi.modid.OminousBottleReader {
    @Override
    public int levelOf(ItemStack stack) {
        OminousBottleAmplifierComponent comp = stack.get(DataComponentTypes.OMINOUS_BOTTLE_AMPLIFIER);
        return comp == null ? 1 : comp.value() + 1;
    }
}
