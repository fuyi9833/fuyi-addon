package fuyi.modid.trade;

import fuyi.modid.BaritoneBridge;
import fuyi.modid.supply.ContainerAccess;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/**
 * 对「世界中固定坐标」的箱子/潜影盒执行：男中音寻路靠近 → 右键开屏（拿到服务器同步的真实
 * ScreenHandler）→ 交给 {@link ContainerAccess.Operator} 操作槽位 → 客户端正确关闭。
 *
 * <p>与 {@link ContainerAccess}（放置自带容器）不同，这里的容器本就存在于世界里、不放不破，
 * 交易流程反复往返于绿宝石箱 / 书箱 / 输出箱之间就靠它。</p>
 */
public final class FixedChest {

    public enum Phase { PATH, OPEN, ACTIVE, CLOSING, DONE, FAIL }

    private final MinecraftClient client;
    private BlockPos pos;
    private ContainerAccess.Operator operator;
    private String purpose = "容器";

    private Phase phase = Phase.DONE;
    private int timer = 0;
    private boolean pathing = false;
    private String failMessage = "";
    private final ContainerAccess.OpCursor opCursor = new ContainerAccess.OpCursor();

    public FixedChest(MinecraftClient client) {
        this.client = client;
    }

    public void begin(BlockPos pos, ContainerAccess.Operator operator, String purpose) {
        this.pos = pos;
        this.operator = operator;
        this.purpose = purpose;
        this.phase = Phase.PATH;
        this.timer = 0;
        this.pathing = false;
        this.failMessage = "";
        this.opCursor.idx = 0; this.opCursor.sub = 0; this.opCursor.need = 0; this.opCursor.moved = 0;
    }

    public Phase phase() { return phase; }
    public boolean isDone() { return phase == Phase.DONE; }
    public boolean isFail() { return phase == Phase.FAIL; }
    public boolean isActive() { return phase != Phase.DONE && phase != Phase.FAIL; }
    public String failMessage() { return failMessage; }

    public void tick() {
        switch (phase) {
            case PATH -> doPath();
            case OPEN -> doOpen();
            case ACTIVE -> doActive();
            case CLOSING -> doClosing();
            default -> { }
        }
    }

    private void doPath() {
        ClientPlayerEntity p = client.player;
        if (p == null || client.world == null || pos == null) {
            fail("无玩家/世界/坐标");
            return;
        }
        double dist = p.getLerpedPos(1.0F).distanceTo(Vec3d.ofCenter(pos));
        if (dist <= 3.2 && !isPathing()) {
            stopPathing();
            phase = Phase.OPEN;
            timer = 0;
            return;
        }
        if (!pathing || !isPathing()) {
            Object b = baritone();
            if (b != null) {
                BaritoneBridge.pathNear(b, pos, 2);
                pathing = true;
            }
        }
        if (dist <= 3.2) {
            stopPathing();
            phase = Phase.OPEN;
            timer = 0;
            return;
        }
        if (++timer > 400) {
            stopPathing();
            fail("无法寻路到「" + purpose + "」坐标 " + posStr(pos));
        }
    }

    private void doOpen() {
        ClientPlayerEntity p = client.player;
        if (p == null || client.world == null) {
            fail("无玩家/世界");
            return;
        }
        ScreenHandler h = p.currentScreenHandler;
        if (h != null && h != p.playerScreenHandler && ContainerSlots.isContainer(h)) {
            phase = Phase.ACTIVE;
            timer = 0;
            return;
        }
        if (client.world.getBlockState(pos).isAir()) {
            fail("「" + purpose + "」坐标 " + posStr(pos) + " 处没有容器（可能未加载或已被移除）");
            return;
        }
        Vec3d vc = Vec3d.ofCenter(pos);
        client.interactionManager.interactBlock(p, Hand.MAIN_HAND,
                new BlockHitResult(vc, Direction.UP, pos, false));
        if (++timer > 40) {
            fail("无法打开「" + purpose + "」（坐标 " + posStr(pos) + " 处一直未开屏，可能被阻挡或不是容器）");
        }
    }

    private void doActive() {
        ClientPlayerEntity p = client.player;
        ScreenHandler h = p.currentScreenHandler;
        if (h == null || h == p.playerScreenHandler) {
            phase = Phase.CLOSING;
            timer = 0;
            return;
        }
        if (operator.operate(h, opCursor)) {
            phase = Phase.CLOSING;
            timer = 0;
        }
    }

    private void doClosing() {
        ClientPlayerEntity p = client.player;
        if (p != null && p.currentScreenHandler != null && p.currentScreenHandler != p.playerScreenHandler) {
            p.closeHandledScreen();
            if (client.currentScreen != null) {
                client.setScreen(null);
            }
            if (++timer > 20) {
                phase = Phase.DONE;
            }
            return;
        }
        phase = Phase.DONE;
    }

    private void fail(String msg) {
        stopPathing();
        this.failMessage = msg;
        this.phase = Phase.FAIL;
    }

    private boolean isPathing() {
        Object b = baritone();
        return BaritoneBridge.isPathing(b);
    }

    private void stopPathing() {
        if (pathing) {
            try {
                BaritoneBridge.cancel(baritone());
            } catch (Throwable ignore) {
            }
            pathing = false;
        }
    }

    private Object baritone() {
        return BaritoneBridge.getPrimary();
    }

    private static String posStr(BlockPos p) {
        return p == null ? "(未设置)" : "(" + p.getX() + "," + p.getY() + "," + p.getZ() + ")";
    }
}
