package fuyi.modid.ancient.fly.util;

import fuyi.modid.ancient.asm.accessors.IPlayerInterectItemC2SPacket;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * LeavesHack Rotation 移植（裁剪版）：只保留甲飞需要的——
 * elytraSnapAt（视角吸附，只记目标视角不动玩家视角）+ onPacketSend（右键交互包视角改写 + 记录 look）。
 * 已去掉 GlobalSetting(moveFix/grimRotation/snapBack) 与 MoveFixUtil 依赖。
 */
public class FlyRotation {
    public static final FlyRotation INSTANCE = new FlyRotation();

    private FlyRotation() {
        MeteorClient.EVENT_BUS.subscribe(this);
    }

    public static float rotationYaw = 0;
    public static float rotationPitch = 0;
    public static boolean rotation = false;
    public static float targetYaw = 0;
    public static float targetPitch = 0;
    public static float lastYaw = 0;
    public static float lastPitch = 0;
    public static boolean lastGround;

    /** 鞘翅吸附：设目标视角（供发视角包/改交互包用），不直接改玩家视角。 */
    public static void elytraSnapAt(float yaw, float pitch) {
        rotation = true;
        targetPitch = pitch;
        targetYaw = yaw;
    }

    public static void sendPacket(Packet<?> packet) {
        mc.getConnection().send(packet);
    }

    @EventHandler(priority = -999)
    public void onPacketSend(PacketEvent.Send event) {
        if (mc.player == null || event.isCancelled()) return;
        // BadPacketJ Disabler：右键物品包（放烟花）视角改为目标视角，Grim 视角校验合规
        if (event.packet instanceof ServerboundUseItemPacket packet && rotation) {
            ((IPlayerInterectItemC2SPacket) packet).setYaw(targetYaw);
            ((IPlayerInterectItemC2SPacket) packet).setPitch(targetPitch);
        }
        if (event.packet instanceof ServerboundMovePlayerPacket packet) {
            if (packet.hasRotation()) {
                lastYaw = packet.getYRot(lastYaw);
                lastPitch = packet.getXRot(lastPitch);
            }
            lastGround = packet.isOnGround();
        }
    }

    public static float[] getRotation(Vec3 from, Vec3 to) {
        double diffX = to.x - from.x;
        double diffY = to.y - from.y;
        double diffZ = to.z - from.z;
        double diffXZ = Math.sqrt(diffX * diffX + diffZ * diffZ);
        float yaw = (float) Math.toDegrees(Math.atan2(diffZ, diffX)) - 90.0f;
        float pitch = (float) (-Math.toDegrees(Math.atan2(diffY, diffXZ)));
        return new float[]{Mth.wrapDegrees(yaw), Mth.wrapDegrees(pitch)};
    }
}
