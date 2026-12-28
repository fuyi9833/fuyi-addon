package fuyi.modid.testfly;

import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * 发包监控（后台诊断工具）：开启后静默记录客户端发出的关键数据包到 ~/.fuyi/packet_monitor.log——
 * 移动包（onGround/坐标）、命令包（START_FALL_FLYING 等）、点击换装、破块动作、切槽。
 * 不影响游戏运行；关闭时写结束标记。用于诊断"关闭功能后强制滑翔残留"是谁在发 START/换鞘翅。
 */
public class PacketMonitor extends Module {
    private PrintWriter writer;
    private int seq = 0;

    public PacketMonitor() {
        super(fuyi.modid.Addon.CATEGORY, "发包监控",
            "后台记录客户端发出的关键包（移动/命令/点击/破块）到 .fuyi/packet_monitor.log，诊断滑翔残留/甲飞发包用");
    }

    @Override
    public void onActivate() {
        try {
            Path p = Path.of(System.getProperty("user.home"), ".fuyi", "packet_monitor.log");
            Files.createDirectories(p.getParent());
            writer = new PrintWriter(Files.newBufferedWriter(p, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND));
            writer.println("=== 发包监控开始 " + java.time.LocalTime.now() + " ===");
            writer.flush();
            System.out.println("[发包监控] 已启动，记录到 " + p);
        } catch (IOException e) {
            writer = null;
            System.out.println("[发包监控] 启动失败: " + e);
        }
    }

    @Override
    public void onDeactivate() {
        if (writer != null) {
            writer.println("=== 发包监控结束 " + java.time.LocalTime.now() + "（共 " + seq + " 行）===");
            writer.flush();
            writer.close();
            writer = null;
        }
        System.out.println("[发包监控] 已停止（" + seq + " 行）");
    }

    @EventHandler
    private void onPacketSend(PacketEvent.Send event) {
        if (writer == null) return;
        Packet<?> p = event.packet;
        String line = null;
        if (p instanceof ServerboundMovePlayerPacket mv) {
            double x = mv.getX(mc.player != null ? mc.player.getX() : 0.0);
            double y = mv.getY(mc.player != null ? mc.player.getY() : 0.0);
            double z = mv.getZ(mc.player != null ? mc.player.getZ() : 0.0);
            line = String.format("MOVE onGround=%b pos=(%.2f,%.2f,%.2f)", mv.isOnGround(), x, y, z);
        } else if (p instanceof ServerboundPlayerCommandPacket cmd) {
            line = "CMD mode=" + cmd.getAction();
        } else if (p instanceof ServerboundContainerClickPacket cs) {
            line = "CLICK slot=" + cs.slotNum() + " btn=" + cs.buttonNum() + " act=" + cs.containerInput();
        } else if (p instanceof ServerboundPlayerActionPacket pa) {
            line = "ACTION " + pa.getAction() + " " + pa.getPos() + " dir=" + pa.getDirection() + " seq=" + pa.getSequence();
        } else if (p instanceof ServerboundSetCarriedItemPacket us) {
            line = "SELECT slot=" + us.getSlot();
        }
        if (line != null) {
            seq++;
            writer.println(String.format("%05d t=%d %s",
                seq, mc.player != null ? mc.player.tickCount : -1, line));
            writer.flush();
        }
    }
}
