package fuyi.modid.ancient.asm.accessors;

import net.minecraft.client.network.PendingUpdateManager;
import net.minecraft.client.world.ClientWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** LeavesHack IClientWorld 移植：取 PendingUpdateManager 用于 sequenced 发包（烟花右键）。 */
@Mixin(ClientWorld.class)
public interface IClientWorld {
    @Invoker("getPendingUpdateManager")
    PendingUpdateManager invokeGetPendingUpdateManager();
}
