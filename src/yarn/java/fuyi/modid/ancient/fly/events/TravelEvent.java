package fuyi.modid.ancient.fly.events;

import meteordevelopment.meteorclient.events.Cancellable;
import net.minecraft.entity.player.PlayerEntity;

/**
 * LeavesHack TravelEvent 移植：玩家 travel（移动）前/后钩子，用于持续甲飞的 velocity 控制。
 *
 * <p>★2.0.245：事件<b>带阶段</b>了。移植时 mixin 在 travel 的 HEAD 与 RETURN 各 post 一次，
 * 但事件里没有阶段标记 —— 订阅方 {@code GrimElytraEngine.onTravel} 每 tick 会被调用两次，
 * 两次都按"PRE"处理（速度注入两遍、{@code wroteYThisTick} 被第二次重置、[YTrace] 每 tick 打两行）。
 * 现在明确分 {@link Phase#PRE} / {@link Phase#POST}：速度注入仍只在 PRE（保持原语义），
 * POST 专门给"本 tick 临时改过的东西"做还原（首个用户：水平无重力 setNoGravity）。
 */
public class TravelEvent extends Cancellable {

    public enum Phase {
        /** travel 之前（速度注入点）。 */
        PRE,
        /** travel 返回之后（还原点）。 */
        POST
    }

    private final PlayerEntity entity;
    public final Phase phase;

    public TravelEvent(PlayerEntity entity, Phase phase) {
        this.entity = entity;
        this.phase = phase;
    }

    /** 兼容旧调用：等同于 {@link Phase#PRE}。 */
    public TravelEvent(PlayerEntity entity) {
        this(entity, Phase.PRE);
    }

    public PlayerEntity getEntity() {
        return entity;
    }
}
