package fuyi.modid.ancient.asm.mixin;

import fuyi.modid.ancient.fly.events.ElytraUpdateEvent;
import fuyi.modid.ancient.fly.events.TravelEvent;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import meteordevelopment.meteorclient.MeteorClient;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.Vec3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/** LeavesHack MixinPlayerEntity 移植：travel 前后钩子（velocity 控制）+ getExpectedPose（站飞）。 */
@Mixin(PlayerEntity.class)
public abstract class FlyMixinPlayerEntity {

    @Inject(method = "travel", at = @At("HEAD"), cancellable = true)
    private void onTravelPre(Vec3d movementInput, CallbackInfo ci) {
        PlayerEntity player = (PlayerEntity) (Object) this;
        if (player != mc.player) return;
        TravelEvent event = new TravelEvent(player, TravelEvent.Phase.PRE);
        MeteorClient.EVENT_BUS.post(event);
        if (event.isCancelled()) {
            ci.cancel();
            // ★2.3.7 根因修复（用户："为什么关闭功能了这些东西还是不关闭？！"）：
            //   这里原来是 `new TravelEvent(player, TravelEvent.Phase.PRE)` —— **复制粘贴错了**。
            //   律的写法是「travel 头 setNoGravity(true) / travel 尾(POST) 还原」，而悬停 = 在头里 cancel；
            //   `ci.cancel()` 之后方法立刻返回，`@At("RETURN")` 的 POST 注入**根本不会执行** →
            //   那次"还原水平无重力"永远不跑，只能靠关闭模块时补；而多实例记账又会把 noGravityPrev 污染成
            //   true，于是关掉功能后 noGravity 留在身上：人浮在空中、WASD 几乎不动（实测 y 恒定 1.0、
            //   服务端位置校正 Δy 全为负）。补的这一次必须是 **POST**，才等于"travel 尾"。
            event = new TravelEvent(player, TravelEvent.Phase.POST);
            MeteorClient.EVENT_BUS.post(event);
        }
    }

    @Inject(method = "travel", at = @At("RETURN"))
    private void onTravelPost(Vec3d movementInput, CallbackInfo ci) {
        PlayerEntity player = (PlayerEntity) (Object) this;
        if (player != mc.player) return;
        // ★2.0.245：RETURN 是 POST —— 订阅方拿它还原"本 tick 临时开过的水平无重力"，
        //   不再按 PRE 重复做速度注入（原来两次都当 PRE，速度被写两遍、YTrace 每 tick 两行）。
        TravelEvent event = new TravelEvent(player, TravelEvent.Phase.POST);
        MeteorClient.EVENT_BUS.post(event);
    }

    @WrapOperation(method = "getExpectedPose", at = @At(value = "INVOKE", target = "Lnet/minecraft/entity/player/PlayerEntity;isGliding()Z"))
    private boolean hookUpdatePose(PlayerEntity instance, Operation<Boolean> original) {
        if (instance == mc.player) {
            ElytraUpdateEvent elytraTransformEvent = new ElytraUpdateEvent(instance);
            MeteorClient.EVENT_BUS.post(elytraTransformEvent);
            if (elytraTransformEvent.isCancelled()) {
                return false;
            }
        }
        return instance.isGliding();
    }
}
