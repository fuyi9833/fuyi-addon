package fuyi.modid.ancient.asm.mixin;

import fuyi.modid.ancient.fly.events.ElytraUpdateEvent;
import fuyi.modid.ancient.fly.events.TravelEvent;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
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
     * 直接修饰私有 calcGlidingVelocity 的返回值。
     *
     * <p>setVelocity 调用不在 travel 本体，而在私有 travelGliding 内；按 travel 的
     * ordinal 找它会扫描 0 个目标并使类转换失败。这里拿到的是确定的服务端 v3，
     * 且不会依赖其他模组是否改写 travelGliding 的调用点。
     */
    @ModifyReturnValue(method = "calcGlidingVelocity", at = @At("RETURN"))
    private Vec3d wrapElytraSimulatedVelocity(Vec3d simulatedVelocity) {
        LivingEntity instance = (LivingEntity) (Object) this;
        if (instance != mc.player) {
            return simulatedVelocity;
        }

        TravelEvent event = new TravelEvent((PlayerEntity) instance, TravelEvent.Phase.FINAL);
        event.setSimulatedVelocity(simulatedVelocity);
        MeteorClient.EVENT_BUS.post(event);

        Vec3d replacement = event.replacementVelocity();
        return replacement == null ? simulatedVelocity : replacement;
    }
}
