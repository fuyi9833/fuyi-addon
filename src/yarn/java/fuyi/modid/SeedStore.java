package fuyi.modid;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.server.integrated.IntegratedServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * 种子记忆：按「存档 / 服务器」持久化世界种子，避免每次进入都要重新输入 /fuyi seed。
 *
 * 记忆文件位于 <游戏目录>/config/fuyi/seeds.properties，格式为 key=种子(长整型)，
 * 每行一个条目。上下文键的确定规则：
 *   - 多人服务器： "mp:" + 服务器地址（ServerInfo.address，如 "play.example.com"）
 *   - 单人存档：   "sp:" + 关卡名（IntegratedServer 的存档目录名，稳定且唯一）
 *   - 其它（主菜单等无法判定上下文）："unknown"（此时记忆/读取都不具意义，但安全）
 *
 * 当用户在某存档/服务器输入过一次种子后，下次 /fuyi start 会自动载入，无需重复输入；
 * 再次输入则覆盖更新。
 */
public final class SeedStore {

    private static final String PREFIX_MP = "mp:";
    private static final String PREFIX_SP = "sp:";

    private static final Properties props = new Properties();

    static {
        load();
    }

    private SeedStore() {
    }

    // ★ 2026-08-21：记忆目录改为用户主目录下固定位置，跨 PCL 多版本实例共享（详见 VaultStore）。
    private static Path file() {
        return Path.of(System.getProperty("user.home"), ".fuyi", "seeds.properties");
    }

    private static void load() {
        try {
            Path f = file();
            if (Files.exists(f)) {
                try (InputStream in = Files.newInputStream(f)) {
                    props.load(in);
                }
            }
        } catch (IOException e) {
            System.out.println("[fuyi-mod] 读取种子记忆失败: " + e);
        }
    }

    private static void save() {
        try {
            Path f = file();
            Path dir = f.getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            try (OutputStream out = Files.newOutputStream(f)) {
                props.store(out, "fuyi-mod seed memory (per save/server). key=seed");
            }
        } catch (IOException e) {
            System.out.println("[fuyi-mod] 保存种子记忆失败: " + e);
        }
    }

    /** 当前上下文键：多人服用地址，单人存档用关卡名。 */
    public static String contextKey(MinecraftClient client) {
        if (client == null) {
            return "unknown";
        }
        ServerInfo entry = client.getCurrentServerEntry();
        if (entry != null) {
            return PREFIX_MP + entry.address;
        }
        IntegratedServer srv = client.getServer();
        if (srv != null) {
            try {
                String name = srv.getSaveProperties().getLevelName();
                if (name != null && !name.isEmpty()) {
                    return PREFIX_SP + name;
                }
            } catch (Throwable t) {
                System.out.println("[fuyi-mod] 取单人存档名失败: " + t);
            }
        }
        return "unknown";
    }

    /** 读取当前存档/服务器已记忆的种子；未记忆返回 0。 */
    public static long getSeed(MinecraftClient client) {
        String v = props.getProperty(contextKey(client));
        if (v == null) {
            return 0L;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** 记忆（覆盖）当前存档/服务器的种子。 */
    public static void setSeed(MinecraftClient client, long seed) {
        props.setProperty(contextKey(client), Long.toString(seed));
        save();
    }

    /** 当前上下文是否已记忆种子。 */
    public static boolean hasSeed(MinecraftClient client) {
        return props.containsKey(contextKey(client));
    }
}
