package fuyi.modid.elytra;

import net.minecraft.client.option.GameOptions;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/**
 * 纯鞘翅飞行控制的数学部分。
 *
 * <p>这里刻意<b>逐字复刻原版公式</b>而不是自己发明一套——原因见
 * {@code SlimefunHelper鞘翅飞行控制_悬停与平飞.md} 第 4 节：Grim 等反作弊会按原版滑翔物理
 * 预测你下一 tick 的速度，客户端算的预测值只要和原版差一点，整个「允许盒」就整体偏了。
 * 所以凡是原版已有的公式，一律照抄。
 */
public final class ElytraPhysics {

    private ElytraPhysics() {
    }

    /**
     * 原版 {@code Entity.movementInputToVelocity(Vec3d, float, float)} 的复刻。
     *
     * <p>原方法是 {@code protected static}，本包无法直接调用；公式本身只有 6 行，直接内联复刻
     * 比改 accesswidener 更稳（accesswidener 会跨版本失效）。
     *
     * <p>注意：<b>只有长度 > 1 才会 normalize</b>。所以传入 {@code (0, 1, 0)}（只按跳跃）时
     * 得到的是 {@code (0, speed, 0)}，而传入 {@code (1, 1, 0)} 会先归一化成 45°。
     *
     * @param movementInput 请求向量：x=左右, y=上下, z=前后
     * @param speed         速度量程
     * @param yaw           玩家朝向（度）
     */
    public static Vec3d movementInputToVelocity(Vec3d movementInput, float speed, float yaw) {
        double lengthSq = movementInput.lengthSquared();
        if (lengthSq < 1.0E-7) {
            return Vec3d.ZERO;
        }
        Vec3d scaled = (lengthSq > 1.0 ? movementInput.normalize() : movementInput).multiply(speed);
        float sin = MathHelper.sin(yaw * 0.017453292F);
        float cos = MathHelper.cos(yaw * 0.017453292F);
        return new Vec3d(scaled.x * cos - scaled.z * sin, scaled.y, scaled.z * cos + scaled.x * sin);
    }

    /**
     * 读取玩家按键构成的「请求向量」：{@code x} = 左右(+左/-右)，{@code y} = 上下(+跳跃/-潜行)，
     * {@code z} = 前后(+前/-后)。
     *
     * <p>直接读 {@link GameOptions} 的按键而不是读 {@code player.input}：{@code Input}/{@code PlayerInput}
     * 的类型在 1.21.2 前后完全不同（字段名从 {@code pressingForward} 变成 {@code playerInput}），
     * 按键绑定名却一直稳定。OpenKalama 的 {@code PlayerInputUtils.of(options)} 也是这么做的。
     */
    public static Vec3d readInput(GameOptions options) {
        double sideways = 0.0;
        double up = 0.0;
        double forward = 0.0;

        if (options.forwardKey.isPressed()) forward += 1.0;
        if (options.backKey.isPressed()) forward -= 1.0;
        if (options.leftKey.isPressed()) sideways += 1.0;
        if (options.rightKey.isPressed()) sideways -= 1.0;
        if (options.jumpKey.isPressed()) up += 1.0;
        if (options.sneakKey.isPressed()) up -= 1.0;

        return new Vec3d(sideways, up, forward);
    }

    /**
     * 速度向量 → pitch（度）。抄自 SlimefunHelper {@code EntityUtils.rotationToPitch}
     * （注意原码<b>不 normalize</b>，调用方保证已归一）。
     */
    public static float rotationToPitch(Vec3d vec) {
        return (float) Math.toDegrees(Math.asin(-vec.y));
    }

    /** 速度向量 → yaw（度）。抄自 {@code EntityUtils.rotationToYaw}。 */
    public static float rotationToYaw(Vec3d vec) {
        return (float) Math.toDegrees(Math.atan2(-vec.x, vec.z));
    }

    /**
     * 把「纯水平向量」压成指定仰角/俯角：{@code |y| = tan(angle) * 水平长度}。
     *
     * <p>对应 OpenKalama 的 {@code override-pullup-angle} / {@code override-downward-angle}：
     * 只按 W+跳跃 时原版向量是 45° 斜上，想让爬升更平/更陡就得显式指定角度。传 {@code <= 0}
     * 表示不接管，保留按键向量原样。
     *
     * @param vector 原始请求向量
     * @param angle  角度（度），正数；{@code <= 0} 或 {@code >= 90} 时不接管
     * @param upward true=爬升(正 Y)，false=俯冲(负 Y)
     */
    public static Vec3d applyAngle(Vec3d vector, double angle, boolean upward) {
        if (angle <= 0.0 || angle >= 90.0) {
            return vector;
        }
        double y = Math.tan(Math.toRadians(angle)) * vector.horizontalLength();
        return vector.withAxis(net.minecraft.util.math.Direction.Axis.Y, upward ? y : -y);
    }
    /**
     * 抄自 SFH {@code EntityUtils.getSafeYawDiff}：把 yaw 差归一化到 [-180,180]。
     */
    public static float getSafeYawDiff(float oldYaw, float newYaw) {
        float diff = newYaw - oldYaw;
        float normalizedDiff = (diff % 360.0F + 720.0F + 180.0F) % 360.0F - 180.0F;
        if (oldYaw > 1000 && normalizedDiff > 179) {
            normalizedDiff -= 360.0F;
        } else if (oldYaw < -1000 && normalizedDiff < -179) {
            normalizedDiff += 360.0F;
        }
        return normalizedDiff;
    }

    /**
     * ★★逐字抄 SFH {@code PlayerInputUtils.tryCorrectMovementInput}（俗称 move fix）。
     *
     * <p><b>为什么飞行链非它不可</b>：静默转头（{@link #rotationToPitch} 那套）会在一 tick 内把玩家朝向
     * 改成飞行方向，可**你按的键没变**。于是原版/服务端会用「新朝向」重新解释同一组按键
     * （A 还是"新朝向的左边"）→ 每 tick 多出一份斜向分量，表现就是"按 A 只是斜着漂、永远不转向"。
     * SFH 的解法就是在改完朝向后，用 yaw 差把按键重映射一遍
     * （{@code LegalMovementManager.postInputTick} → {@code tryCorrectMovementInput} → {@code input.applyInput(player)}），
     * 让"按键在新朝向下"仍然指向原来的世界方向 → 于是按 A = 机头转向左并继续往前飞。
     *
     * @param input       按键向量：x=左右(+左/-右)，y=上下，z=前后(+前/-后)
     * @param originalYaw 本 tick 开始（未转头前）的 yaw
     * @param currentYaw  静默转头之后的 yaw
     */
    public static Vec3d tryCorrectMovementInput(Vec3d input, float originalYaw, float currentYaw) {
        float diff = getSafeYawDiff(originalYaw, currentYaw);
        int movementForward = (int) Math.signum(input.z);
        int movementSideways = (int) Math.signum(input.x);
        int forwardSpeed;
        int sidewaySpeed;
        if (diff < 22.5 && diff >= -22.5) {
            return input;
        } else if (diff < 67.5 && diff >= 22.5) {
            forwardSpeed = (movementForward - movementSideways);
            sidewaySpeed = (movementForward + movementSideways);
        } else if (diff >= 67.5 && diff < 90.0F + 22.5F) {
            forwardSpeed = -movementSideways;
            sidewaySpeed = movementForward;
        } else if (diff >= 90.0F + 22.5F && diff < 90.0F + 67.5F) {
            forwardSpeed = (-movementForward - movementSideways);
            sidewaySpeed = (movementForward - movementSideways);
        } else if (diff >= 90.0F + 67.5F || diff < -90.0F - 67.5F) {
            forwardSpeed = -movementForward;
            sidewaySpeed = -movementSideways;
        } else if (diff >= -90.0F - 67.5F && diff < -90.0F - 22.5F) {
            forwardSpeed = (-movementForward + movementSideways);
            sidewaySpeed = (-movementForward - movementSideways);
        } else if (diff >= -90.0F - 22.5F && diff < -90.0F + 22.5F) {
            forwardSpeed = movementSideways;
            sidewaySpeed = -movementForward;
        } else if (diff >= -90.0F + 22.5F && diff < -22.5F) {
            forwardSpeed = (movementForward + movementSideways);
            sidewaySpeed = (-movementForward + movementSideways);
        } else {
            return input;
        }
        return new Vec3d(
                Math.signum(sidewaySpeed), input.y, Math.signum(forwardSpeed));
    }
}