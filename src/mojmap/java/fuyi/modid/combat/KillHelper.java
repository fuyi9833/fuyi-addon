package fuyi.modid.combat;

import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundSwingPacket;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MaceItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.phys.Vec3;
import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import fuyi.modid.supply.SlotUtil;

/**
 * 移动中攻击原语（参考 LeavesHack 的 Aura 实现）：
 * 直接发 {@link ServerboundAttackPacket} 攻击包 + 重置客户端攻击冷却 + 挥剑，
 * <b>不锁旋转</b>，因此与 Baritone 的移动完全共存——玩家可以边走边杀，且在 grim 反作弊下也能命中
 * （攻击包只含实体 ID，服务端按「距离 + 视线」校验，并不要求准星精确对准目标）。
 *
 * <p>对照 Meteor 自带 KillAura 在 grim 服的坑：Meteor 走 {@code interactionManager.attackEntity}
 * 且依赖客户端旋转/冷却，常导致玩家原地挥剑、走不动也杀不死怪。这里绕过它。</p>
 */
public final class KillHelper {
    private KillHelper() {}

    /** 主手是否持武器（剑/斧/重锤/三叉戟）。 */
    public static boolean holdingWeapon(LocalPlayer p) {
        ItemStack s = p.getMainHandItem();
        return s.is(ItemTags.SWORDS)
                || s.getItem() instanceof AxeItem
                || s.getItem() instanceof MaceItem
                || s.getItem() instanceof TridentItem;
    }

    /** 若主手无武器，从热键栏换一把；返回最终是否持武器。 */
    public static boolean ensureWeapon(Minecraft mc) {
        LocalPlayer p = mc.player;
        if (SlotUtil.isEating(p)) return holdingWeapon(p); // 进食中：不切换，等完成
        if (holdingWeapon(p)) return true;
        FindItemResult r = InvUtils.findInHotbar(s -> s.is(ItemTags.SWORDS)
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
    public static boolean ensureSword(Minecraft mc) {
        LocalPlayer p = mc.player;
        if (p == null) return false;
        if (p.getMainHandItem().is(ItemTags.SWORDS)) return true; // 已持剑
        if (SlotUtil.isEating(p)) return false; // 进食中：不切换，等进食完成再切
        FindItemResult r = InvUtils.findInHotbar(s -> s.is(ItemTags.SWORDS));
        if (r.found()) {
            InvUtils.swap(r.slot(), false);
            return mc.player.getMainHandItem().is(ItemTags.SWORDS);
        }
        return ensureWeapon(mc); // 没有剑，退而求其次用任意武器
    }

    /**
     * 尝试攻击目标。仅在武器冷却就绪时真正发攻击包（自然按武器速度节流）。
     * 返回是否发出了一次攻击。
     */
    public static boolean tryAttack(Minecraft mc, Entity target) {
        LocalPlayer p = mc.player;
        if (p == null || target == null || !target.isAlive()) return false;
        if (p.getAttackStrengthScale(0.5f) < 1.0f) return false; // 冷却未就绪，跳过
        // 朝目标 hitbox 中心发旋转包：Grim 的 combat.hitboxes 校验攻击包时要求视线 ray 穿过目标盒，
        // 纯攻击包(不转向)在玩家边走边杀时 ray 不命中 → 判违规。攻击前先把视线对准目标（同 tick 发出，
        // Grim 用最新旋转包校验攻击）。doKill 已用 RotationManager 朝目标（此处值相同被去重，无害）；
        // tickCombatOverlay 顺路补刀本不转向，此处补上 → 消除 hitboxes 违规。
        Vec3 eye = p.getEyePosition();
        Vec3 center = target.getBoundingBox().getCenter();
        double dx = center.x - eye.x;
        double dy = center.y - eye.y;
        double dz = center.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        float pitch = Mth.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), yaw, pitch, p.onGround());
        mc.getConnection().send(new ServerboundAttackPacket(target.getId()));
        p.resetAttackStrengthTicker();
        p.swing(InteractionHand.MAIN_HAND);          // 客户端挥剑动画
        mc.getConnection().send(new ServerboundSwingPacket(InteractionHand.MAIN_HAND)); // 同步挥剑给服务端
        return true;
    }
}
