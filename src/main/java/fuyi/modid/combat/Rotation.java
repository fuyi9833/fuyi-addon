package fuyi.modid.combat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/**
 * 单个旋转请求（移植自 meteor-miku 的 Rotation，版本无关，无需 DV 分发）。
 * 仅持有 yaw/pitch/priority/waitTime。由目标点构造时，从玩家眼位算到 vec 的角度，
 * 使用标准 Minecraft 约定（yaw = atan2(dz, dx) - 90，pitch = -atan2(dy, distXZ)），
 * 与 Meteor 的 Rotations 工具一致。
 */
public class Rotation {
    float yaw;
    float pitch;
    int priority = 0;
    int waitTime = 100;

    public Rotation(float yaw, float pitch) {
        this.yaw = yaw;
        this.pitch = pitch;
    }

    /** 由目标点构造：从玩家眼位算到 vec 的偏航/俯仰角。 */
    public Rotation(Vec3d vec) {
        MinecraftClient mc = MinecraftClient.getInstance();
        Vec3d eyes = mc.player.getEyePos();
        float[] angle = getRotation(eyes, vec);
        this.yaw = angle[0];
        this.pitch = angle[1];
    }

    public float getYaw() {
        return yaw;
    }

    public float getPitch() {
        return pitch;
    }

    public void setYaw(float yaw) {
        this.yaw = yaw;
    }

    public void setPitch(float pitch) {
        this.pitch = pitch;
    }

    public int getPriority() {
        return priority;
    }

    /** 优先级越高越优先；杀戮用 10。 */
    public Rotation setPriority(int priority) {
        this.priority = priority;
        return this;
    }

    public int getWaitTime() {
        return waitTime;
    }

    public Rotation setWaitTime(int waitTime) {
        this.waitTime = waitTime;
        return this;
    }

    private float[] getRotation(Vec3d eyes, Vec3d vec) {
        double dx = vec.x - eyes.x;
        double dy = vec.y - eyes.y;
        double dz = vec.z - eyes.z;
        double dxz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) Math.toDegrees(Math.atan2(dz, dx)) - 90.0F;
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, dxz)));
        return new float[]{MathHelper.wrapDegrees(yaw), MathHelper.wrapDegrees(pitch)};
    }
}
