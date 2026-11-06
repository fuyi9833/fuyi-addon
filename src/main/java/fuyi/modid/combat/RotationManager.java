package fuyi.modid.combat;

import meteordevelopment.meteorclient.utils.player.Rotations;
import net.minecraft.client.MinecraftClient;
import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;

/**
 * 旋转管理器（移植自 meteor-miku 的 RotationManager，精简掉未使用的计时器；版本无关）。
 *
 * <p>统一管理所有模块的视角旋转需求，基于优先级处理冲突，提供「瞬转 + 还原」机制：</p>
 * <ul>
 *   <li>{@link #register(Rotation)}：优先级足够则发 {@code PlayerMoveC2SPacket.Full}
 *       更新服务器侧朝向，并 {@code Rotations.setCamRotation} 同步客户端摄像机；</li>
 *   <li>{@link #sync()}：发回玩家真实朝向并清空 currentRotation，恢复自然视角。</li>
 * </ul>
 *
 * <p>杀戮阶段用「OnHit」模式：出刀瞬间 register、攻击后立即 sync，平时镜头不动——
 * 取代原先每 tick 死盯怪的 {@code lookAt}，美观且对 grim 反作弊友好。</p>
 */
public class RotationManager {
    // 单例实例，双重检查锁定确保线程安全
    private static volatile RotationManager instance;

    public Rotation currentRotation = null;

    private RotationManager() {}

    public static RotationManager getInstance() {
        if (instance == null) {
            synchronized (RotationManager.class) {
                if (instance == null) {
                    instance = new RotationManager();
                }
            }
        }
        return instance;
    }

    /**
     * 注册一个旋转请求；若当前已有更高优先级的旋转在进行则拒绝。
     * 接受后向服务器发送携带新 yaw/pitch 的 Full 包，并同步客户端摄像机。
     *
     * @return 请求被接受并执行返回 true；被更高优先级抢占返回 false
     */
    public boolean register(Rotation rotation) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null) return false;
        if (this.currentRotation != null && this.currentRotation.getPriority() > rotation.getPriority()) {
            return false;
        }
        this.currentRotation = rotation;
        DV.of(McApi.class).sendLook(mc.player,
            mc.player.getX(), mc.player.getY(), mc.player.getZ(),
            rotation.getYaw(), rotation.getPitch(), mc.player.isOnGround());
        Rotations.setCamRotation(rotation.getYaw(), rotation.getPitch());
        return true;
    }

    /** 同步并重置旋转状态：发回玩家真实朝向，清除 currentRotation，恢复自然视角。 */
    public void sync() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null) return;
        DV.of(McApi.class).sendLook(mc.player,
            mc.player.getX(), mc.player.getY(), mc.player.getZ(),
            mc.player.getYaw(), mc.player.getPitch(), mc.player.isOnGround());
        this.currentRotation = null;
    }
}
