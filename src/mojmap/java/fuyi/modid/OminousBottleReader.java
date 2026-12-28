package fuyi.modid;

import net.minecraft.world.item.ItemStack;

/**
 * 读取不祥之瓶等级（1–5）的跨版本接口。
 * 1.21.2+ 有专门的 {@code OminousBottleAmplifierComponent} 值类（{@code value()} 取放大值）；
 * 1.21.1 及更早该组件值类型在 yarn 中未映射，需用反射兜底读取。
 * 由 fuyi.modid.dynamic.DV 在运行时按目标 MC 版本分发到对应实现。
 */
public interface OminousBottleReader {
    /** 返回不祥之瓶等级（1–5）。读不到时返回 1（默认 1 级）。 */
    int levelOf(ItemStack stack);
}
