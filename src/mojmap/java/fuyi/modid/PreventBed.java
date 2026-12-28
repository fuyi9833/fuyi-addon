package fuyi.modid;

import meteordevelopment.meteorclient.events.entity.player.InteractBlockEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 防设床：开启后，玩家右键床时既不睡觉、也不设置重生点。
 *
 * <p>实现方式：监听彗星的 {@link InteractBlockEvent}（右键方块）。该事件在
 * {@code ClientPlayerInteractionManager.interactBlock} 头部抛出，一旦被取消，流星会让
 * {@code interactBlock} 直接返回 {@code ActionResult.PASS}，从而<b>不会向服务器发送
 * PlayerInteractBlock 数据包</b>。服务端收不到右键指令，自然既不会让你入睡、也不会设置重生点。
 *
 * <p>只对「床」生效：仅当被点击的方块是 {@link BedBlock}（含全部 16 种染色床）才取消，
 * 其他一切方块（工作台、熔炉、箱子、末影箱、附魔台等工作/储物方块）的右键交互完全不受影响。
 */
public class PreventBed extends Module {

    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<Boolean> notify = sg.add(new BoolSetting.Builder()
        .name("提示")
        .description("每次拦截设床时在聊天栏提示一次（仅本地，不影响功能）。")
        .defaultValue(false)
        .build());

    public PreventBed() {
        super(Addon.CATEGORY, "防设床", "开启后右键床不睡觉、也不设置重生点；其他方块（工作台/熔炉/箱子等）一切正常。");
    }

    @EventHandler
    private void onInteractBlock(InteractBlockEvent event) {
        Minecraft client = Minecraft.getInstance();
        Level world = client.level;
        if (world == null) return;

        BlockPos pos = event.result.getBlockPos();
        BlockState state = world.getBlockState(pos);
        if (state.getBlock() instanceof BedBlock) {
            event.setCancelled(true);
            if (notify.get()) info("§e[fuyi-防设床] 已拦截对床的右键（不睡觉、不设置重生点）。");
        }
    }
}
