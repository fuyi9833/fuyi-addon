package fuyi.modid.impl.v1211;

import fuyi.modid.FoodDetector;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;

/**
 * 1.21.1 实现：食物信息在 DataComponentTypes.FOOD 组件里（与 1.21.2+ 一致）。
 * 1.21.1 没有 Item.getFoodComponent() 的映射名，故用 contains(FOOD) 判断。
 */
public class FoodDetectorImpl implements fuyi.modid.FoodDetector {
    @Override
    public boolean isFood(ItemStack stack) {
        return stack.contains(DataComponentTypes.FOOD);
    }
}
