package fuyi.modid.ancient.asm.accessors;

import net.minecraft.client.network.ClientPlayerInteractionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 允许古城 PacketMine 固定覆盖原版方块破坏冷却。 */
@Mixin(ClientPlayerInteractionManager.class)
public interface IClientPlayerInteractionManagerAccess {
    @Accessor("blockBreakingCooldown")
    void setBlockBreakingCooldown(int value);
}
