package fuyi.modid.combat;

import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.item.AxeItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.MaceItem;
import net.minecraft.item.TridentItem;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.network.packet.c2s.play.HandSwingC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractEntityC2SPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import fuyi.modid.supply.SlotUtil;

/**
 * 移动中攻击原语（参考 LeavesHack 的 Aura 实现）：
 * 直接发 {@link PlayerInteractEntityC2SPacket} 攻击包 + 重置客户端攻击冷却 + 挥剑，
 * <b>不锁旋转</b>，因此与 Baritone 的移动完全共存——玩家可以边走边杀，且在 grim 反作弊下也能命中
 * （攻击包只含实体 ID，服务端按「距离 + 视线」校验，并不要求准星精确对准目标）。
 *
 * <p>对照 Meteor 自带 KillAura 在 grim 服的坑：Meteor 走 {@code interactionManager.attackEntity}
 * 且依赖客户端旋转/冷却，常导致玩家原地挥剑、走不动也杀不死怪。这里绕过它。</p>
 */
public final class KillHelper {
    private KillHelper() {}

    /** 主手是否持武器（剑/斧/重锤/三叉戟）。 */
    public static boolean holdingWeapon(ClientPlayerEntity p) {
        ItemStack s = p.getMainHandStack();
        return s.isIn(ItemTags.SWORDS)
                || s.getItem() instanceof AxeItem
                || s.getItem() instanceof MaceItem
                || s.getItem() instanceof TridentItem;
    }

    /** 若主手无武器，从热键栏换一把；返回最终是否持武器。 */
    public static boolean ensureWeapon(MinecraftClient mc) {
        ClientPlayerEntity p = mc.player;
        if (SlotUtil.isEating(p)) return holdingWeapon(p); // 进食中：不切换，等完成
        if (holdingWeapon(p)) return true;
        FindItemResult r = InvUtils.findInHotbar(s -> s.isIn(ItemTags.SWORDS)
                || s.getItem() instanceof AxeItem
                || s.getItem() instanceof MaceItem
                || s.getItem() instanceof TridentItem);
        if (r.found()) {
            InvUtils.swap(r.slot(), false);
            return holdingWeapon(mc.player);
        }
        return false;
    }

    /**
     * 杀怪前优先换成剑（DPS 最高、不误伤挖掘掉落）。
     * 已持剑直接返回；否则热键栏优先找剑，没有剑再退而求其次找任意武器（斧/重锤/三叉戟）；
     * 都没有则保持当前手持物（例如精准采集镐，仍能造成伤害）。返回最终是否持武器。
     */
    public static boolean ensureSword(MinecraftClient mc) {
        ClientPlayerEntity p = mc.player;
        if (p == null) return false;
        if (p.getMainHandStack().isIn(ItemTags.SWORDS)) return true; // 已持剑
        if (SlotUtil.isEating(p)) return false; // 进食中：不切换，等进食完成再切
        FindItemResult r = InvUtils.findInHotbar(s -> s.isIn(ItemTags.SWORDS));
        if (r.found()) {
            InvUtils.swap(r.slot(), false);
            return mc.player.getMainHandStack().isIn(ItemTags.SWORDS);
        }
        return ensureWeapon(mc); // 没有剑，退而求其次用任意武器
    }

    /**
     * 尝试攻击目标。仅在武器冷却就绪时真正发攻击包（自然按武器速度节流）。
     * 返回是否发出了一次攻击。
     */
    public static boolean tryAttack(MinecraftClient mc, Entity target) {
        ClientPlayerEntity p = mc.player;
        if (p == null || target == null || !target.isAlive()) return false;
        if (p.getAttackCooldownProgress(0.5f) < 1.0f) return false; // 冷却未就绪，跳过
        // 朝目标 hitbox 中心发旋转包：Grim 的 combat.hitboxes 校验攻击包时要求视线 ray 穿过目标盒，
        // 纯攻击包(不转向)在玩家边走边杀时 ray 不命中 → 判违规。攻击前先把视线对准目标（同 tick 发出，
        // Grim 用最新旋转包校验攻击）。doKill 已用 RotationManager 朝目标（此处值相同被去重，无害）；
        // tickCombatOverlay 顺路补刀本不转向，此处补上 → 消除 hitboxes 违规。
        Vec3d eye = p.getEyePos();
        Vec3d center = target.getBoundingBox().getCenter();
        double dx = center.x - eye.x;
        double dy = center.y - eye.y;
        double dz = center.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        float pitch = MathHelper.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), yaw, pitch, p.isOnGround());
        mc.getNetworkHandler().sendPacket(
                PlayerInteractEntityC2SPacket.attack(target, p.isSneaking()));
        // 1.21.11 的 yarn 映射未命名 resetLastAttackedTicks（运行时方法名在 1.21.8/1.21.11 均为
        // resetLastAttackedTicks），用反射调用以兼容跨版本（重置客户端攻击冷却，否则攻击包被服务端丢弃）。
        try {
            p.getClass().getMethod("resetLastAttackedTicks").invoke(p);
        } catch (ReflectiveOperationException ignored) { }
        p.swingHand(Hand.MAIN_HAND);          // 客户端挥剑动画
        mc.getNetworkHandler().sendPacket(new HandSwingC2SPacket(Hand.MAIN_HAND)); // 同步挥剑给服务端
        return true;
    }
}
