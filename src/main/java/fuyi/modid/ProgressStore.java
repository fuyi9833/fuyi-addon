package fuyi.modid;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/**
 * 进度记忆：按「存档 / 服务器」持久化探索进度，避免 stop 后重新 start、或重开游戏后
 * 丢失已探索过的密室/宝库/蜡烛，从而重复开已开的宝库、或重新寻路到已探索的密室、或在
 * 未清完一个密室时错误地返回地表。
 *
 * 记忆文件位于 <游戏配置目录>/fuyi/progress.properties，每行一个「上下文键.字段」条目。
 * 上下文键复用 SeedStore 的规则（多人服用地址、单人存档用关卡名），因此同一存档/服务器
 * 的记忆互不干扰。
 *
 * 持久化内容：
 *   - visited       : 已「完成」的密室地表中心（x,0,z）
 *   - openedVaults  : 已用钥匙开启过的宝库坐标（x,y,z）——恢复后跳过开宝库、直接挖蜡烛
 *   - doneCandles   : 已挖掉的红色蜡烛坐标（x,y,z）——恢复后直接跳过这些蜡烛
 */
public final class ProgressStore {

    private static final Properties props = new Properties();
    private static final String KEY_VISITED = "visited";
    private static final String KEY_OPENED  = "openedVaults";
    private static final String KEY_DONE    = "doneCandles";
    private static final String KEY_SHAFT   = "shaftPos";
    private static final String KEY_CAMEDOWN = "cameDownViaShaft";

    static {
        load();
    }

    private ProgressStore() {
    }

    // ★ 2026-08-21：记忆目录改为用户主目录下固定位置，跨 PCL 多版本实例共享（详见 VaultStore）。
    private static Path file() {
        return Path.of(System.getProperty("user.home"), ".fuyi", "progress.properties");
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
            System.out.println("[fuyi-mod] 读取进度记忆失败: " + e);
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
                props.store(out, "fuyi-mod progress memory (per save/server).");
            }
        } catch (IOException e) {
            System.out.println("[fuyi-mod] 保存进度记忆失败: " + e);
        }
    }

    private static String ctx(MinecraftClient client) {
        return SeedStore.contextKey(client);
    }

    // ------------------------------------------------------------------ codec
    private static Set<BlockPos> decode(String raw) {
        Set<BlockPos> out = new HashSet<>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (String tok : raw.split(";")) {
            tok = tok.trim();
            if (tok.isEmpty()) {
                continue;
            }
            String[] p = tok.split(",");
            try {
                if (p.length == 3) {
                    out.add(new BlockPos(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2])));
                } else if (p.length == 2) {
                    out.add(new BlockPos(Integer.parseInt(p[0]), 0, Integer.parseInt(p[1])));
                }
            } catch (NumberFormatException ignore) {
                // 跳过损坏的条目
            }
        }
        return out;
    }

    private static String encode(Set<BlockPos> set) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (BlockPos b : set) {
            if (!first) {
                sb.append(';');
            }
            sb.append(b.getX()).append(',').append(b.getY()).append(',').append(b.getZ());
            first = false;
        }
        return sb.toString();
    }

    private static Set<BlockPos> getSet(MinecraftClient client, String key) {
        return decode(props.getProperty(ctx(client) + "." + key));
    }

    private static void putSet(MinecraftClient client, String key, Set<BlockPos> set) {
        props.setProperty(ctx(client) + "." + key, encode(set));
        save();
    }

    // ------------------------------------------------------------------ visited chambers
    public static Set<BlockPos> loadVisited(MinecraftClient client) {
        return getSet(client, KEY_VISITED);
    }

    public static void addDoneChamber(MinecraftClient client, BlockPos chamberCenter) {
        Set<BlockPos> s = getSet(client, KEY_VISITED);
        s.add(new BlockPos(chamberCenter.getX(), 0, chamberCenter.getZ()));
        putSet(client, KEY_VISITED, s);
    }

    public static void removeDoneChamber(MinecraftClient client, BlockPos chamberCenter) {
        Set<BlockPos> s = getSet(client, KEY_VISITED);
        s.remove(new BlockPos(chamberCenter.getX(), 0, chamberCenter.getZ()));
        putSet(client, KEY_VISITED, s);
    }

    // ------------------------------------------------------------------ opened vaults
    public static Set<BlockPos> loadOpenedVaults(MinecraftClient client) {
        return getSet(client, KEY_OPENED);
    }

    public static void addOpenedVault(MinecraftClient client, BlockPos vaultPos) {
        Set<BlockPos> s = getSet(client, KEY_OPENED);
        s.add(vaultPos.toImmutable());
        putSet(client, KEY_OPENED, s);
    }

    public static void removeOpenedVault(MinecraftClient client, BlockPos vaultPos) {
        Set<BlockPos> s = getSet(client, KEY_OPENED);
        s.remove(vaultPos.toImmutable());
        putSet(client, KEY_OPENED, s);
    }

    // ------------------------------------------------------------------ done candles
    public static Set<BlockPos> loadDoneCandles(MinecraftClient client) {
        return getSet(client, KEY_DONE);
    }

    public static void addDoneCandle(MinecraftClient client, BlockPos candlePos) {
        Set<BlockPos> s = getSet(client, KEY_DONE);
        s.add(candlePos.toImmutable());
        putSet(client, KEY_DONE, s);
    }

    // ------------------------------------------------------------------ shaft state
    // 竖井状态持久化：跨会话（在密室里重启 / 崩溃）后仍能恢复「经竖井下挖」标记与竖井最底格，
    // 避免重启后所有「竖井 vs 挖头顶」决策点因易失字段丢失而误走 DIG_UP（反复出现的「不在竖井起飞」根因）。
    public static void saveShaftState(MinecraftClient client, BlockPos pos, boolean cameDown) {
        String c = ctx(client);
        if (pos != null) {
            props.setProperty(c + "." + KEY_SHAFT, pos.getX() + "," + pos.getY() + "," + pos.getZ());
        } else {
            props.remove(c + "." + KEY_SHAFT);
        }
        props.setProperty(c + "." + KEY_CAMEDOWN, Boolean.toString(cameDown));
        save();
    }

    public static BlockPos loadShaftPos(MinecraftClient client) {
        String raw = props.getProperty(ctx(client) + "." + KEY_SHAFT);
        if (raw == null || raw.isEmpty()) return null;
        String[] p = raw.split(",");
        if (p.length == 3) {
            try {
                return new BlockPos(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
            } catch (NumberFormatException ignore) {
                return null;
            }
        }
        return null;
    }

    public static boolean loadCameDownViaShaft(MinecraftClient client) {
        return Boolean.parseBoolean(props.getProperty(ctx(client) + "." + KEY_CAMEDOWN, "false"));
    }

    public static void clearShaftState(MinecraftClient client) {
        String c = ctx(client);
        props.remove(c + "." + KEY_SHAFT);
        props.remove(c + "." + KEY_CAMEDOWN);
        save();
    }

    // ------------------------------------------------------------------ reset
    public static void clearAll(MinecraftClient client) {
        String c = ctx(client);
        props.remove(c + "." + KEY_VISITED);
        props.remove(c + "." + KEY_OPENED);
        props.remove(c + "." + KEY_DONE);
        props.remove(c + "." + KEY_SHAFT);
        props.remove(c + "." + KEY_CAMEDOWN);
        save();
    }
}
