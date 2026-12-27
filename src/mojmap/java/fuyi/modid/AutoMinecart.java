package fuyi.modid;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.phys.Vec3;
import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;

/**
 * 彗星端模块「自动上矿车」。
 *
 * <p>两件事：
 * <ol>
 *   <li><b>靠近即上车</b>：开启后，只要检测范围内出现一辆可乘坐的空矿车
 *       （{@link EntityType#MINECART}，即能坐进去的普通矿车；矿车箱/熔炉/漏斗/TNT 矿车不可坐），
 *       且玩家当前没坐在任何载具上，就自动右键交互上车。矿车沿轨道驶到玩家附近时尤其好用。</li>
 *   <li><b>下车立即重上</b>：玩家一旦从矿车上脱离（含自己主动按潜行下车），立即转向刚下的那辆矿车
 *       再次坐上。即「开启后，即使玩家自己下的矿车也要再次坐上」。</li>
 * </ol>
 *
 * <p>实现要点（Grim 安全）：
 * <ul>
 *   <li>上车本质是一次实体交互（INTERACT），走 {@code client.interactionManager.interactEntity}，
 *       该方法在 1.21.1/1.21.4/1.21.8 签名稳定、内部按版本拼出正确的包，跨版本最稳，且包一定能到服务器。</li>
 *   <li>发送交互包前先用 {@link McApi#sendLook} 把视角正对矿车中心，再发交互包。Grim 等反作弊会校验实体
 *       交互的朝向/可达，先转向后交互同 tick 发出，校验即通过。</li>
 *   <li>两次尝试之间用冷却节流；下车后留极短延迟等服务器处理脱离，避免包顺序冲突被忽略。</li>
 * </ul>
 *
 * <p>本模块只用跨版本稳定的 API，无需走 DV 分发，1.21.1 / 1.21.4 / 1.21.8 同一份源码。</p>
 */
public class AutoMinecart extends Module {

    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<Double> range = sg.add(new DoubleSetting.Builder()
        .name("检测范围")
        .description("矿车中心与玩家的距离 ≤ 此值时自动上车（格）。服务端实体交互可达约 3 格，超过可能上不去。范围 1–6。")
        .defaultValue(3.0).min(1.0).max(6.0).sliderMin(1.0).sliderMax(6.0)
        .build());

    private final Setting<Boolean> faceCart = sg.add(new BoolSetting.Builder()
        .name("面向矿车")
        .description("上车前把视角转正对准矿车中心再发交互包。Grim 等反作弊会校验交互朝向，开启最稳；关闭则直接发交互包（非 Grim 服可关）。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> reboardOnDismount = sg.add(new BoolSetting.Builder()
        .name("下车立即重上")
        .description("玩家从矿车脱离（含自己主动潜行下车）后立即转向刚下的矿车再次坐上。关闭则只在矿车靠近时上车，不强制重上。")
        .defaultValue(true)
        .build());

    private final Setting<Integer> reboardDelay = sg.add(new IntSetting.Builder()
        .name("重上延迟(tick)")
        .description("下车到尝试重上的最小间隔（游戏刻）。留一点时间等服务器处理脱离，避免包顺序冲突被忽略。范围 0–20。")
        .defaultValue(2).min(0).max(20).sliderMin(0).sliderMax(20)
        .visible(() -> reboardOnDismount.get())
        .build());

    private final Setting<Integer> cooldown = sg.add(new IntSetting.Builder()
        .name("尝试冷却(tick)")
        .description("两次上车尝试之间的最小间隔（游戏刻）。防止上车未成功时狂发交互包。范围 2–60。")
        .defaultValue(10).min(2).max(60).sliderMin(2).sliderMax(60)
        .build());

    private final Setting<Boolean> notify = sg.add(new BoolSetting.Builder()
        .name("提示")
        .description("每次尝试上车时在聊天栏提示一次（仅本地，不影响功能）。")
        .defaultValue(true)
        .build());

    /** 下次允许尝试上车的世界时刻（tick）。 */
    private long nextMountTick = 0;

    /** 上一 tick 是否正坐在矿车上。 */
    private boolean wasRiding = false;

    /** 刚离开的矿车实体 ID（优先重上这一辆）。 */
    private int lastCartId = -1;

    public AutoMinecart() {
        super(Addon.CATEGORY, "自动上矿车", "矿车到达玩家附近自动上车；下车（含自己下车）立即转向重上。Grim 安全。");
    }

    @Override
    public void onDeactivate() {
        nextMountTick = 0;
        wasRiding = false;
        lastCartId = -1;
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!isActive()) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        LocalPlayer player = client.player;
        if (player == null || client.level == null) {
            return;
        }

        // 当前是否正坐在矿车上
        Entity veh = player.getVehicle();
        boolean ridingCart = veh != null && veh.getType() == EntityType.MINECART;

        if (ridingCart) {
            // 正坐着：记录这辆，重上逻辑不触发
            lastCartId = veh.getId();
            wasRiding = true;
            return;
        }

        // 当前没坐矿车：检测是否「刚从矿车脱离」
        if (wasRiding) {
            wasRiding = false;
            if (reboardOnDismount.get() && lastCartId >= 0) {
                // 立即安排重上（留极小延迟等服务器处理脱离）
                nextMountTick = client.level.getGameTime() + reboardDelay.get();
            }
        }

        if (client.level.getGameTime() < nextMountTick) {
            return;
        }

        // 选目标：优先刚下的那辆（仍在范围内且空着），否则选范围内最近空矿车
        Entity best = findTarget(client, player);
        if (best == null) {
            return;
        }

        // 面向矿车中心（Grim 安全）：与 KillHelper 同套 yaw/pitch 约定
        if (faceCart.get()) {
            Vec3 eye = player.getEyePosition();
            Vec3 center = best.getBoundingBox().getCenter();
            double dx = center.x - eye.x;
            double dy = center.y - eye.y;
            double dz = center.z - eye.z;
            double horiz = Math.sqrt(dx * dx + dz * dz);
            float yaw = Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
            float pitch = Mth.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
            DV.of(McApi.class).sendLook(player, player.getX(), player.getY(), player.getZ(), yaw, pitch, player.onGround());
        }

        // 发送右键交互包 → 服务端把玩家挂到矿车上
        client.gameMode.interact(player, best, new net.minecraft.world.phys.EntityHitResult(best), InteractionHand.MAIN_HAND);
        nextMountTick = client.level.getGameTime() + cooldown.get();

        if (notify.get()) {
            double d = player.distanceTo(best);
            String why = (lastCartId >= 0 && best.getId() == lastCartId) ? "重上刚下的矿车" : "附近矿车";
            info("§b[fuyi-自动上矿车] " + why + "，已发送上车交互（距离 " + String.format("%.1f", d) + " 格）");
        }

        // 本次已处理刚下的车，清空避免无限优先（下一次会重新记录）
        lastCartId = -1;
    }

    /** 选上车目标：优先 lastCartId 指向的矿车（在范围内且空着），否则范围内最近空矿车。 */
    private Entity findTarget(Minecraft client, LocalPlayer player) {
        Entity best = null;
        double bestDist = Double.MAX_VALUE;

        // 1) 优先刚下的那辆
        if (lastCartId >= 0) {
            Entity last = client.level.getEntity(lastCartId);
            if (last != null && last.getType() == EntityType.MINECART
                    && !last.isVehicle() && last.isAlive()) {
                double d = player.distanceTo(last);
                if (d <= range.get()) {
                    best = last;
                    bestDist = d;
                }
            }
        }

        // 2) 兜底：范围内最近、空着、活着的可乘坐矿车
        for (Entity e : client.level.entitiesForRendering()) {
            if (e == player || e == best) {
                continue;
            }
            if (e.getType() != EntityType.MINECART) {
                continue; // 仅空矿车可坐
            }
            if (e.isVehicle()) {
                continue;
            }
            if (!e.isAlive()) {
                continue;
            }
            double d = player.distanceTo(e);
            if (d <= range.get() && d < bestDist) {
                bestDist = d;
                best = e;
            }
        }
        return best;
    }
}
