package fuyi.modid.trade;

import fuyi.modid.SeedStore;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * 交易所记忆的持久化：按「存档 / 服务器」上下文（复用 {@link SeedStore#contextKey}）保存到
 * {@code config/fuyi/trades.properties}。每个交易所存成一条 {@code <ctx>.post.<id> = <编码行>}。
 *
 * <p>这样同一存档/服务器的多个交易所互不干扰，重开游戏后仍在；换服/换档则各自独立。</p>
 */
public final class TradeStore {

    private static final Properties props = new Properties();
    private static final String KEY_PREFIX = "post.";

    static {
        load();
    }

    private TradeStore() {
    }

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("fuyi").resolve("trades.properties");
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
            System.out.println("[fuyi-mod] 读取交易所记忆失败: " + e);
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
                props.store(out, "fuyi-mod enchant trading posts (per save/server).");
            }
        } catch (IOException e) {
            System.out.println("[fuyi-mod] 保存交易所记忆失败: " + e);
        }
    }

    private static String ctx(MinecraftClient client) {
        return SeedStore.contextKey(client);
    }

    /** 载入当前上下文的全部交易所，按 id 升序。 */
    public static List<TradingPost> loadAll(MinecraftClient client) {
        String prefix = ctx(client) + "." + KEY_PREFIX;
        List<TradingPost> out = new ArrayList<>();
        for (String name : props.stringPropertyNames()) {
            if (name.startsWith(prefix)) {
                TradingPost tp = TradingPost.decode(props.getProperty(name));
                if (tp != null) {
                    out.add(tp);
                }
            }
        }
        out.sort((a, b) -> Integer.compare(a.id, b.id));
        return out;
    }

    /** 下一个可用的交易所编号（当前最大 id + 1，从 1 开始）。 */
    public static int nextId(MinecraftClient client) {
        int max = 0;
        for (TradingPost tp : loadAll(client)) {
            max = Math.max(max, tp.id);
        }
        return max + 1;
    }

    /** 新增/覆盖一个交易所。 */
    public static void put(MinecraftClient client, TradingPost tp) {
        props.setProperty(ctx(client) + "." + KEY_PREFIX + tp.id, tp.encode());
        save();
    }

    /** 按 id 取交易所；不存在返回 null。 */
    public static TradingPost get(MinecraftClient client, int id) {
        String v = props.getProperty(ctx(client) + "." + KEY_PREFIX + id);
        return v == null ? null : TradingPost.decode(v);
    }

    /** 删除一个交易所。 */
    public static void remove(MinecraftClient client, int id) {
        props.remove(ctx(client) + "." + KEY_PREFIX + id);
        save();
    }

    /** 清空当前上下文的全部交易所。 */
    public static void clearAll(MinecraftClient client) {
        String prefix = ctx(client) + "." + KEY_PREFIX;
        List<String> toRemove = new ArrayList<>();
        for (String name : props.stringPropertyNames()) {
            if (name.startsWith(prefix)) {
                toRemove.add(name);
            }
        }
        for (String n : toRemove) {
            props.remove(n);
        }
        save();
    }
}
