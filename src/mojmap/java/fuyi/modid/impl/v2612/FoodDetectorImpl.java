package fuyi.modid.impl.v2612;

import fuyi.modid.FoodDetector;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;

/**
 * 26.1+ 实现：食物信息在 {@code DataComponents.FOOD} 组件里。
 */
public class FoodDetectorImpl implements FoodDetector {
    @Override
    public boolean isFood(ItemStack stack) {
        return stack.has(DataComponents.FOOD);
    }
}
