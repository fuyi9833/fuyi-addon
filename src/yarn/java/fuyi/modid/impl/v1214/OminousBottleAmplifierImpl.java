package fuyi.modid.impl.v1214;

import fuyi.modid.OminousBottleReader;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;

/**
 * 1.21.1 实现：OMINOUS_BOTTLE_AMPLIFIER 的值类型在 yarn 中未映射成专门的值类，
 * 这里用反射兜底读取 int 放大值（方法名 value/amplifier 之一），取不到返回 1 级。
 */
public class OminousBottleAmplifierImpl implements fuyi.modid.OminousBottleReader {
    @Override
    public int levelOf(ItemStack stack) {
        Object comp = stack.get(DataComponentTypes.OMINOUS_BOTTLE_AMPLIFIER);
        if (comp == null) {
            return 1;
        }
        try {
            for (String name : new String[]{"value", "amplifier", "getValue", "getAmplifier"}) {
                try {
                    java.lang.reflect.Method m = comp.getClass().getMethod(name);
                    Object r = m.invoke(comp);
                    if (r instanceof Number) {
                        return ((Number) r).intValue() + 1;
                    }
                } catch (NoSuchMethodException ignore) {
                    // 试下一个方法名
                }
            }
        } catch (Exception ignore) {
            // 反射失败，回退默认等级
        }
        return 1;
    }
}
