package fuyi.modid.impl.v2612;

import fuyi.modid.OminousBottleReader;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.OminousBottleAmplifier;

/**
 * 26.1+ 实现：不祥之瓶等级存在专门的 OminousBottleAmplifier 值类的 value() 上。
 */
public class OminousBottleAmplifierImpl implements OminousBottleReader {
    @Override
    public int levelOf(ItemStack stack) {
        OminousBottleAmplifier comp = stack.get(DataComponents.OMINOUS_BOTTLE_AMPLIFIER);
        return comp == null ? 1 : comp.value() + 1;
    }
}
