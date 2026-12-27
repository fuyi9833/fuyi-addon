package fuyi.modid.impl.v1215;

import fuyi.modid.FoodDetector;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;

/**
 * 1.21.2+ 实现：食物信息在 DataComponentTypes.FOOD 组件里。
 */
public class FoodDetectorImpl implements fuyi.modid.FoodDetector {
    @Override
    public boolean isFood(ItemStack stack) {
        return stack.contains(DataComponentTypes.FOOD);
    }
}
