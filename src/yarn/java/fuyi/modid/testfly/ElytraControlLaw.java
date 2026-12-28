package fuyi.modid.testfly;

import fuyi.modid.ancient.fly.events.TravelEvent;
import fuyi.modid.elytra.ElytraControl;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/**
 * 古城/开箱路线与「鞘翅控制」之间的唯一适配器。
 *
 * <p>本类不再计算速度、无重力、烟花或悬停。它只把路线意图交给
 * {@link ElytraControl#driveRouteTravel}，实际飞行始终执行已验证模块本体的
 * {@code onTravel}。这里保留的字段仅用于现有开箱/古城遥测。
 */
public final class ElytraControlLaw {

    public String tag = "[开箱测试][鞘翅律]";
    public String debugCaller = "unknown";
    public double debugWaypointDistance = -1.0;
    public boolean hoverAltitudeAssist;
    public double hoverAltitudeTargetY = Double.NaN;
    public double amountFloor = GrimElytraEngine.MIN_DIR_SPEED;

    public boolean hovering;
    public boolean travelCancelledLastTick;
    public long travelCancelledAtAge = -1;
    public int travelCancelCount;
    public int fireworkCount;

    public Vec3d lastInjected = Vec3d.ZERO;
    public Vec3d lastRequest = Vec3d.ZERO;
    public float lastAimPitch;
    public float lastAimYaw;

    private ElytraControl controller() {
        return Modules.get().get(ElytraControl.class);
    }

    public void onTravel(GrimElytraEngine engine, TravelEvent event) {
        ElytraControl control = controller();
        if (control == null) {
            return;
        }

        if (event.phase == TravelEvent.Phase.POST) {
            control.restoreRouteNoGravity();
            return;
        }

        travelCancelledLastTick = false;
        boolean hover = engine.hoverFreeze || !engine.dirFly;
        double speed = hover
            ? 0.0
            : Math.max(Math.abs(engine.dirSpeed), amountFloor);
        boolean altitudeAssist = hover
            && hoverAltitudeAssist
            && Double.isFinite(hoverAltitudeTargetY);
        boolean suppressFirework = engine.fireworkSuppressed && !altitudeAssist;

        ElytraControl.RouteResult result = control.driveRouteTravel(
            event,
            engine.dirYaw,
            engine.dirPitch,
            speed,
            hover,
            suppressFirework,
            altitudeAssist,
            hoverAltitudeTargetY,
            debugCaller,
            debugWaypointDistance
        );

        hovering = result.hovering();
        travelCancelledLastTick = result.cancelled();
        if (travelCancelledLastTick) {
            travelCancelCount++;
            travelCancelledAtAge = mcAge();
        }

        lastRequest = result.request();
        lastInjected = result.injected();
        if (lastInjected.lengthSquared() > 1.0E-8) {
            Vec3d normalized = lastInjected.normalize();
            lastAimPitch = (float) Math.toDegrees(Math.asin(
                MathHelper.clamp(-normalized.y, -1.0, 1.0)
            ));
            lastAimYaw = (float) Math.toDegrees(Math.atan2(-normalized.x, normalized.z));
        }
        if (result.fireworkLaunched()) {
            fireworkCount++;
        }

        engine.wroteYThisTick = lastInjected.y != 0.0;
        engine.yTraceSrc = hovering
            ? "ElytraControl.route.hover"
            : "ElytraControl.route";
    }

    public void onMovementPacketsPost() {
        ElytraControl control = controller();
        if (control != null) {
            control.restoreRouteRotation();
        }
    }

    public void acceptServerPositionCorrection() {
        ElytraControl control = controller();
        if (control != null) {
            control.acceptRoutePositionCorrection();
        }
    }

    public void acceptServerVelocity(Vec3d velocity) {
        ElytraControl control = controller();
        if (control != null) {
            control.acceptRouteVelocity(velocity);
        }
    }

    public void restoreNoGravity() {
        ElytraControl control = controller();
        if (control != null) {
            control.restoreRouteNoGravity();
        }
    }

    public void reset() {
        ElytraControl control = controller();
        if (control != null) {
            control.resetRouteDriveState();
        }
        hoverAltitudeAssist = false;
        hoverAltitudeTargetY = Double.NaN;
        hovering = false;
        travelCancelledLastTick = false;
        travelCancelledAtAge = -1;
        travelCancelCount = 0;
        fireworkCount = 0;
        lastInjected = Vec3d.ZERO;
        lastRequest = Vec3d.ZERO;
        lastAimPitch = 0.0f;
        lastAimYaw = 0.0f;
    }

    public void restore() {
        ElytraControl control = controller();
        if (control != null) {
            control.resetRouteDriveState();
        }
    }

    private static long mcAge() {
        return meteordevelopment.meteorclient.MeteorClient.mc.player == null
            ? -1
            : meteordevelopment.meteorclient.MeteorClient.mc.player.age;
    }
}
