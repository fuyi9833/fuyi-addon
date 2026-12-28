package fuyi.modid.ancient.fly.events;

import meteordevelopment.meteorclient.events.Cancellable;
import net.minecraft.world.entity.Entity;

/** LeavesHack ElytraUpdateEvent 移植：鞘翅姿态更新钩子，cancel 后视为非滑翔（站飞）。 */
public class ElytraUpdateEvent extends Cancellable {
    private final Entity entity;

    public ElytraUpdateEvent(Entity entity) {
        this.entity = entity;
    }

    public Entity getEntity() {
        return entity;
    }
}
