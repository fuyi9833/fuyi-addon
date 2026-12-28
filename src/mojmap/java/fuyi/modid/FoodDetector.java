package fuyi.modid;

import net.minecraft.world.item.ItemStack;

/**
 * 判定物品是否为可食用食物（不含药水）的跨版本接口。
 * 1.21.2 起食物信息在 DataComponentTypes.FOOD 组件里；
 * 1.21.1 及更早版本食物信息在 Item.getFoodComponent() 上（组件时代之前的写法）。
 * 由各版本专属实现（impl/vXXXX/FoodDetectorImpl）提供，运行时由 fuyi.modid.dynamic.DV 分发。
 */
public interface FoodDetector {
    /** 该物品是否可食用（有食物组件 / 食物属性）。药水不算。 */
    boolean isFood(ItemStack stack);
}
