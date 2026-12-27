package fuyi.modid.ancient.asm.accessors;

import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 允许古城 PacketMine 固定覆盖原版方块破坏冷却。 */
@Mixin(MultiPlayerGameMode.class)
public interface IClientPlayerInteractionManagerAccess {
    @Accessor("destroyDelay")
    void setBlockBreakingCooldown(int value);
}
