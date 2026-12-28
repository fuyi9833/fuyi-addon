package fuyi.modid.ancient.asm.accessors;

import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/** LeavesHack IPlayerMoveC2SPacket 移植：移动包字段改写（Grim 视角校验规避备用）。 */
@Mixin(ServerboundMovePlayerPacket.class)
public interface IPlayerMoveC2SPacket {
    @Mutable
    @Accessor("onGround")
    void setOnGround(boolean onGround);

    @Mutable
    @Accessor("xRot")
    void setPitch(float pitch);

    @Mutable
    @Accessor("yRot")
    void setYaw(float yaw);

    @Mutable
    @Accessor("y")
    void setY(double y);

    @Accessor("y")
    double getY();
}
