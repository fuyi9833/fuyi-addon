package fuyi.modid.ancient.asm.mixin;

import fuyi.modid.ancient.fly.events.ElytraUpdateEvent;
import fuyi.modid.ancient.fly.events.TravelEvent;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import meteordevelopment.meteorclient.MeteorClient;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.Vec3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/** LeavesHack MixinLivingEntity 移植：isGliding 包装（站飞 + 同步甲飞引擎滑翔状态）。 */
@Mixin(LivingEntity.class)
public class FlyMixinLivingEntity {

    @WrapOperation(
        method = "tick",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/entity/LivingEntity;isGliding()Z")
    )
    private boolean wrapIsFallFlying(LivingEntity instance, Operation<Boolean> original) {
        if (instance == mc.player) {
            ElytraUpdateEvent elytraTransformEvent = new ElytraUpdateEvent(instance);
            MeteorClient.EVENT_BUS.post(elytraTransformEvent);
            if (elytraTransformEvent.isCancelled()) {
                return false;
            }
        }
        return original.call(instance);
    }

    /**
     * travelGliding 的最终 setVelocity（Minecraft 1.21.8 bytecode ordinal 6）。
     *
     * <p>此时原版已经用本拍真实朝向、服务端上一拍继承速度和服务端重力算出 v3。
     * 控制律只能在这里提交服务端允许盒内的候选；在 travel HEAD 改速度会让客户端
     * 与服务端的 v1 分叉。
     */
    @WrapOperation(
        method = "travel",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/entity/LivingEntity;setVelocity(Lnet/minecraft/util/math/Vec3d;)V",
            ordinal = 6
        )
    )
    private void wrapElytraFinalVelocity(
        LivingEntity instance,
        Vec3d simulatedVelocity,
        Operation<Vec3d> original
    ) {
        if (instance != mc.player) {
            original.call(instance, simulatedVelocity);
            return;
        }

        TravelEvent event = new TravelEvent((PlayerEntity) instance, TravelEvent.Phase.FINAL);
        event.setSimulatedVelocity(simulatedVelocity);
        MeteorClient.EVENT_BUS.post(event);

        Vec3d replacement = event.replacementVelocity();
        original.call(instance, replacement == null ? simulatedVelocity : replacement);
    }
}
