package fuyi.modid.ancient.asm.accessors;

import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/** LeavesHack IPlayerInterectItemC2SPacket 移植：右键交互包 yaw/pitch 改写（放烟花时视角对齐目标）。 */
@Mixin(ServerboundUseItemPacket.class)
public interface IPlayerInterectItemC2SPacket {
    @Mutable
    @Accessor("yRot")
    void setYaw(float yaw);

    @Mutable
    @Accessor("xRot")
    void setPitch(float pitch);
}
