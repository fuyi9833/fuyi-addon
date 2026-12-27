package fuyi.modid.compat;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** LeavesHack IClientWorld 移植：取 PendingUpdateManager 用于 sequenced 发包（烟花右键）。 */
@Mixin(ClientLevel.class)
public interface IClientWorld {
    @Invoker("getBlockStatePredictionHandler")
    BlockStatePredictionHandler invokeGetPendingUpdateManager();
}
