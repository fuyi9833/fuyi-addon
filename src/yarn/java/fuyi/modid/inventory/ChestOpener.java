package fuyi.modid.inventory;

import fuyi.modid.McApi;
import fuyi.modid.PacketDedup;
import fuyi.modid.dynamic.DV;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.util.math.Vec3d;

/**
 * Opening the ominous vault: ensures the player is holding the Ominous Trial Key
 * (swapping it from the inventory if needed) and right-clicks the vault with it.
 */
public class ChestOpener {

    /**
     * Make sure the player is holding the Ominous Trial Key, swapping it from the
     * inventory into the selected hotbar slot if necessary.
     */
    public static boolean ensureHoldingKey(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null) {
            return false;
        }
        if (player.getMainHandStack().isOf(Items.OMINOUS_TRIAL_KEY)) {
            return true;
        }

        PlayerInventory inv = player.getInventory();

        // hotbar first
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).isOf(Items.OMINOUS_TRIAL_KEY)) {
                DV.of(McApi.class).setSelectedSlot(inv, i);
                return true;
            }
        }

        // main inventory
        int invSlot = -1;
        for (int i = 9; i < 36; i++) {
            if (inv.getStack(i).isOf(Items.OMINOUS_TRIAL_KEY)) {
                invSlot = i;
                break;
            }
        }
        if (invSlot == -1) {
            return false;
        }

        int sel = DV.of(McApi.class).getSelectedSlot(inv);
        client.interactionManager.clickSlot(player.playerScreenHandler.syncId, invSlot, sel, SlotActionType.SWAP, player);
        DV.of(McApi.class).setSelectedSlot(inv, sel);
        return player.getMainHandStack().isOf(Items.OMINOUS_TRIAL_KEY);
    }

    /**
     * 开宝库交互返回码：
     *  - {@link #VAULT_SENT}   本次已真正发出「右键交互包」（钥匙消耗与否仍由开启声音确认）；
     *  - {@link #VAULT_AIMING} 仍在瞄准（已发选中槽包+旋转包，静候服务器应用），调用方本 tick 不应推进；
     *  - {@link #VAULT_FAIL}   无法开（无钥匙等）。
     */
    public static final int VAULT_SENT = 1;
    public static final int VAULT_AIMING = 0;
    public static final int VAULT_FAIL = -1;

    private static final int AIM_LOOK_TICKS = 3; // 持续朝面中心发旋转包的 tick 数（抗丢包）
    private static final int AIM_WAIT_TICKS = 4; // 静候旋转+选中槽被服务器应用的 tick 数
    private static int vaultAimTimer = 0;
    private static BlockPos vaultAimPos = null;

    /**
     * 开宝库：先确保主手持钥匙并向服务器发「选中槽包」（钥匙在选中槽、服务端才知道主手是钥匙），
     * 再朝宝库面中心发旋转包；静候数 tick 让服务器（含 Grim 延迟补偿）应用旋转与选中槽后，
     * 才发「右键交互包 + 摆臂包」。
     *
     * <p>分两阶段是为了让旋转包与交互包不在同一 tick 发出（Grim 会拒校验），并修复此前
     * 「只改本地选中槽、从不发 {@code UpdateSelectedSlotC2SPacket} → 服务端不知主手是钥匙 →
     * 钥匙不消耗 → 每 tick 重试洪泛 look+interact+swing 包」的致命 bug（抓包实证：
     * timer.tick / post.invalid_order 在开宝库窗口爆量即源于此）。</p>
     *
     * @return 见上述三个常量。
     */
    public static int openVaultWithKey(MinecraftClient client, BlockPos vaultPos) {
        ClientPlayerEntity player = client.player;
        if (player == null || vaultPos == null) {
            vaultAimPos = null;
            vaultAimTimer = 0;
            return VAULT_FAIL;
        }
        if (!ensureHoldingKey(client)) {
            vaultAimPos = null;
            vaultAimTimer = 0;
            return VAULT_FAIL;
        }

        // 新一轮：开始瞄准（先发选中槽包 + 朝面中心发旋转包）
        if (vaultAimPos == null || !vaultAimPos.equals(vaultPos)) {
            vaultAimPos = vaultPos;
            vaultAimTimer = 0;
            // 关键：本地 setSelectedSlot 不会发包，必须显式发 UpdateSelectedSlotC2SPacket，
            // 否则服务端仍按旧槽处理 → 交互用错物品 → 钥匙不消耗。
            int sel = DV.of(McApi.class).getSelectedSlot(player.getInventory());
            if (PacketDedup.slotChanged(sel)) {
                player.networkHandler.sendPacket(new UpdateSelectedSlotC2SPacket(sel));
            }
            sendVaultLook(player, vaultPos);
            return VAULT_AIMING;
        }

        vaultAimTimer++;
        if (vaultAimTimer <= AIM_LOOK_TICKS) {
            sendVaultLook(player, vaultPos); // 持续朝面中心发旋转包（抗丢包；相同则去重跳过）
            return VAULT_AIMING;
        }
        if (vaultAimTimer < AIM_LOOK_TICKS + AIM_WAIT_TICKS) {
            return VAULT_AIMING; // 静候旋转+选中槽被服务器应用（关键：不与交互包同 tick）
        }

        // 旋转与选中槽已应用：仅发「右键交互包 + 摆臂包」（不重复发旋转包/选中槽包）
        Direction side = DV.of(McApi.class).fromVector(player.getBlockPos().subtract(vaultPos), Direction.UP);
        Vec3d center = Vec3d.ofCenter(vaultPos);
        Vec3d facePoint = center.add(
                side.getVector().getX() * 0.5,
                side.getVector().getY() * 0.5,
                side.getVector().getZ() * 0.5);
        DV.of(McApi.class).sendBlockInteract(player, Hand.MAIN_HAND, new BlockHitResult(facePoint, side, vaultPos, false));
        vaultAimPos = null;
        vaultAimTimer = 0;
        return VAULT_SENT;
    }

    /** 朝宝库面中心发旋转包（携带正确 yaw/pitch，Grim 校验的是它收到的包）。 */
    private static void sendVaultLook(ClientPlayerEntity player, BlockPos vaultPos) {
        Direction side = DV.of(McApi.class).fromVector(player.getBlockPos().subtract(vaultPos), Direction.UP);
        Vec3d center = Vec3d.ofCenter(vaultPos);
        Vec3d facePoint = center.add(
                side.getVector().getX() * 0.5,
                side.getVector().getY() * 0.5,
                side.getVector().getZ() * 0.5);
        Vec3d eye = player.getEyePos();
        double dx = facePoint.x - eye.x;
        double dy = facePoint.y - eye.y;
        double dz = facePoint.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        float pitch = MathHelper.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
        player.setYaw(yaw);
        player.setPitch(pitch);
        DV.of(McApi.class).sendLook(player, player.getX(), player.getY(), player.getZ(), yaw, pitch, player.isOnGround());
    }
}
