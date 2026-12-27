package fuyi.modid;

import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.EntityType;

import fuyi.modid.dynamic.DV;
import net.minecraft.entity.projectile.AbstractWindChargeEntity;
import net.minecraft.entity.projectile.BreezeWindChargeEntity;
import net.minecraft.entity.projectile.WindChargeEntity;
import net.minecraft.network.packet.c2s.play.PlayerInteractEntityC2SPacket;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/**
 * 风弹防御（最高优先级）：改编自 RustElytraClient 的 RSTFireballProtect（自动击飞恶魂火球）。
 * 这里把目标从 EntityType.FIREBALL（恶魂火球）换成风弹：BREEZE_WIND_CHARGE（微风投掷的风弹）
 * 与 WIND_CHARGE（玩家风弹），二者均继承自 AbstractWindChargeEntity。
 *
 * 用法：在 AutoVaultRunner.tick() 的最前（所有相位/战斗逻辑之前）调用 WindChargeDefense.defend(client)，
 * 若返回 true 表示正在击飞风弹，调用方应本 tick 直接 return，使风弹防御获得最高优先级。
 */
class WindChargeDefense {
    private static final HashSet<UUID> ignored = new HashSet<>();
    private static boolean flag = false;

    /** 当前是否正在应对风弹 */
    static boolean isDefending() {
        return flag;
    }

    private static void chat(MinecraftClient client, String msg) {
        if (client.player != null) {
            client.player.sendMessage(Text.literal("§e[fuyi] " + msg), false);
        }
    }

    /** 获取玩家附近的风弹（微风风弹 + 玩家风弹） */
    private static List<AbstractWindChargeEntity> getNearby(MinecraftClient client) {
        List<AbstractWindChargeEntity> result = new ArrayList<>();
        if (client.player == null || client.world == null || client.interactionManager == null) {
            return result;
        }
        Vec3d playerPos = client.player.getLerpedPos(1.0F);
        // 1.21.8 的 mappings 无 PLAYER_ENTITY_INTERACTION_RANGE 字段，改用固定半径（玩家攻击距离+余量）。
        double range = 4.5;
        Box box = new Box(
                playerPos.x - range, playerPos.y - range, playerPos.z - range,
                playerPos.x + range, playerPos.y + range, playerPos.z + range);
        // 微风投掷的风弹
        result.addAll(client.world.getEntitiesByType(EntityType.BREEZE_WIND_CHARGE, box, e -> true));
        // 玩家手持风弹物品释放的风弹
        result.addAll(client.world.getEntitiesByType(EntityType.WIND_CHARGE, box, e -> true));
        return result;
    }

    /**
     * 自动击飞靠近的风弹（最高优先级）。
     * @return true 表示本 tick 正在处理风弹（调用方应跳过其余逻辑）；false 表示周围无风弹。
     */
    static boolean defend(MinecraftClient client) {
        List<AbstractWindChargeEntity> list = getNearby(client);
        if (list.isEmpty()) {
            if (flag) {
                flag = false;
                ignored.clear();
            }
            return false;
        }
        if (client.player != null && client.interactionManager != null && client.getNetworkHandler() != null) {
            AbstractWindChargeEntity wc = list.get(0);
            if (ignored.contains(wc.getUuid())) {
                return true; // 已处理过，本 tick 跳过其余逻辑
            }
            // 瞄准风弹中心
            Vec3d target = wc.getLerpedPos(1.0F).add(0, 0.5, 0);
            Vec3d eye = client.player.getEyePos();
            double dx = target.x - eye.x;
            double dy = target.y - eye.y;
            double dz = target.z - eye.z;
            double horizontal = Math.sqrt(dx * dx + dz * dz);
            float yaw = (float) (Math.atan2(dz, dx) * 180.0 / Math.PI) - 90.0f;
            float pitch = (float) (-Math.atan2(dy, horizontal) * 180.0 / Math.PI);
            client.player.setYaw(yaw);
            client.player.setPitch(pitch);
            // 将视角同步到服务器（与 fuyi 其余瞄准一致），确保击飞判定稳定
            DV.of(McApi.class).sendLook(client.player, client.player.getX(), client.player.getY(),
                    client.player.getZ(), yaw, pitch, client.player.isOnGround());
            if (!flag) {
                chat(client, "准备拦截风弹！");
            }
            flag = true;
            ignored.add(wc.getUuid());
            // 击飞（攻击实体 + 发包 + 挥手）
            client.interactionManager.attackEntity(client.player, wc);
            PlayerInteractEntityC2SPacket attack = PlayerInteractEntityC2SPacket.attack(wc, client.player.isSneaking());
            client.getNetworkHandler().sendPacket(attack);
            client.player.swingHand(Hand.MAIN_HAND);
            return true;
        }
        return false;
    }
}
