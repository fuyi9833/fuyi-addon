package fuyi.modid;

import java.util.List;
import net.minecraft.world.item.ItemStack;

/**
 * 读取潜影盒内部 27 个槽位物品的跨版本接口。
 * 1.21.2 起潜影盒内容在 DataComponentTypes.CONTAINER 组件里；
 * 1.21.1 及更早版本内容仍在 NBT 的 BlockEntityTag 里。
 * 由各版本专属实现（impl/vXXXX/ShulkerContainerImpl）提供，构建时按目标 MC 版本自动选一份，
 * 运行时由 fuyi.modid.dynamic.DV 分发。
 */
public interface ShulkerBoxReader {
    /** 返回潜影盒内 27 个槽位的物品列表，空槽为 ItemStack.EMPTY。 */
    List<ItemStack> getItems(ItemStack shulker);
}
