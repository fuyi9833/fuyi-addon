package fuyi.modid;

import net.fabricmc.loader.api.FabricLoader;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 自动宝库执行日志。
 *
 * 开启「自动宝库」时，在游戏目录的 fuyi/ 子目录下生成带时间戳的
 * autovault_YYYYMMDD_HHmmss.log，把模块运行期间每一条执行轨迹
 * （阶段切换、关键决策、起飞/落地逐 tick 判定）记录到文件，便于事后排查
 * （例如之前的「降落到 #1 又以 #1 起飞」落地死循环）。
 *
 * 设计要点：
 *  - 仅在「自动宝库」激活期间写入；关闭（stop）时 flush 并关闭文件。
 *  - 全部写操作吞掉异常，绝不影响模组正常运行。
 *  - 行缓冲 + 每 50 行 flush 一次，兼顾性能与崩溃时可追。
 */
public class AutoVaultLogFile {
    private static AutoVaultLogFile current;

    private final BufferedWriter writer;
    private final String path;
    private int pending = 0;

    /** 开启一个新的日志文件（先关闭旧文件）。 */
    public static void open() {
        closeGlobal();
        try {
            current = new AutoVaultLogFile();
        } catch (IOException e) {
            current = null;
        }
    }

    /** 关闭并置空全局实例（flush 落盘）。 */
    public static void closeGlobal() {
        if (current != null) {
            current.close();
            current = null;
        }
    }

    public static AutoVaultLogFile get() {
        return current;
    }

    /** 便捷写：无实例（未开启/已关闭）时静默 no-op。 */
    public static void log(String msg) {
        if (current != null) current.log0(msg);
    }

    private AutoVaultLogFile() throws IOException {
        Path dir = FabricLoader.getInstance().getGameDir().resolve("fuyi");
        Files.createDirectories(dir);
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        Path file = dir.resolve("autovault_" + ts + ".log");
        this.path = file.toString();
        this.writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
        log0("=== 自动宝库执行日志 开始 === " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        log0("日志路径: " + this.path);
    }

    private void log0(String msg) {
        if (writer == null) return;
        try {
            String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss.SSS"));
            writer.write("[" + ts + "] " + msg);
            writer.newLine();
            if (++pending >= 50) {
                writer.flush();
                pending = 0;
            }
        } catch (IOException e) {
            // 吞掉异常，绝不影响模组运行
        }
    }

    public void close() {
        if (writer == null) return;
        try {
            writer.flush();
            writer.close();
        } catch (IOException e) {
            // 吞掉异常
        }
    }

    public String getPath() {
        return path;
    }
}
