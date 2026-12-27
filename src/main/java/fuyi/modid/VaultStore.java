package fuyi.modid;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/**
 * 已开启宝库记录（按账号区分的 JSON 持久化）。
 *
 * 与旧版「挖掉红蜡烛做完成标记」不同，本工程现在【不挖蜡烛】：每开启一个宝库就把它的坐标
 * 写入 {@code <配置目录>/fuyi/vaults.json}，下次加载（同账号）自动跳过这些宝库、继续处理
 * 未开启的。蜡烛只在「寻路被它挡住」时，由 AutoVaultRunner.clearNearbyObstacleCandle
 * 作为最后手段挖掉。
 *
 * 文件结构（一个文件存所有账号，按游戏内名称区分）：
 * <pre>
 * {
 *   "PlayerName":  ["x,y,z", "x,y,z", ...],
 *   "AnotherAcct": ["x,y,z", ...]
 * }
 * </pre>
 *
 * 账号标识：优先用玩家游戏内名称（多人服按此精确区分），无玩家在场时退回会话用户名，
 * 兜底为 "default"。与旧版 ProgressStore 按「存档/服务器」区分不同，这里按「玩家账号」区分——
 * 同一存档换号登录也不会串记录。
 */
public final class VaultStore {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private VaultStore() {
    }

    // ★ 2026-08-21：记忆目录改为用户主目录下固定位置，跨 PCL 多版本实例共享。
    //   原 getConfigDir().resolve("fuyi") 会因「每个 MC 版本是独立游戏实例」而随版本改变，
    //   导致换版本后读不到旧记忆。改用 user.home/.fuyi 后所有版本共用同一份记忆（子键仍按账号区分）。
    private static Path file() {
        return Path.of(System.getProperty("user.home"), ".fuyi", "vaults.json");
    }

    /** 当前账号标识：优先玩家游戏内名称，退回会话用户名，再兜底 default。 */
    public static String accountName(MinecraftClient client) {
        if (client.player != null) {
            String n = client.player.getName().getString();
            if (n != null && !n.isEmpty()) {
                return n;
            }
        }
        try {
            String s = client.getSession().getUsername();
            if (s != null && !s.isEmpty()) {
                return s;
            }
        } catch (Throwable ignore) {
            // session 可能未就绪
        }
        return "default";
    }

    private static JsonObject loadRoot() {
        try {
            Path f = file();
            if (Files.exists(f)) {
                try (InputStream in = Files.newInputStream(f)) {
                    JsonElement e = GSON.fromJson(new InputStreamReader(in, StandardCharsets.UTF_8), JsonElement.class);
                    if (e != null && e.isJsonObject()) {
                        return e.getAsJsonObject();
                    }
                }
            }
        } catch (Exception ignore) {
            System.out.println("[fuyi-mod] 读取 vaults.json 失败: " + ignore);
        }
        return new JsonObject();
    }

    private static void saveRoot(JsonObject root) {
        try {
            Path f = file();
            Path dir = f.getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            try (OutputStream out = Files.newOutputStream(f)) {
                out.write(GSON.toJson(root).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            System.out.println("[fuyi-mod] 保存 vaults.json 失败: " + e);
        }
    }

    private static BlockPos parse(String tok) {
        if (tok == null) {
            return null;
        }
        String[] p = tok.split(",");
        if (p.length == 3) {
            try {
                return new BlockPos(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
            } catch (NumberFormatException ignore) {
                // 跳过损坏条目
            }
        }
        return null;
    }

    private static String encode(BlockPos b) {
        return b.getX() + "," + b.getY() + "," + b.getZ();
    }

    /** 读入当前账号已开启的宝库坐标集合。 */
    public static Set<BlockPos> loadOpenedVaults(MinecraftClient client) {
        Set<BlockPos> out = new HashSet<>();
        JsonObject root = loadRoot();
        JsonElement e = root.get(accountName(client));
        if (e != null && e.isJsonArray()) {
            for (JsonElement item : e.getAsJsonArray()) {
                if (item.isJsonPrimitive()) {
                    BlockPos b = parse(item.getAsString());
                    if (b != null) {
                        out.add(b.toImmutable());
                    }
                }
            }
        }
        return out;
    }

    /** 记一个已开启的宝库（去重后写入 JSON）。 */
    public static void addOpenedVault(MinecraftClient client, BlockPos pos) {
        JsonObject root = loadRoot();
        String acc = accountName(client);
        JsonArray arr = (root.has(acc) && root.get(acc).isJsonArray())
                ? root.getAsJsonArray(acc) : new JsonArray();
        String enc = encode(pos.toImmutable());
        for (JsonElement item : arr) {
            if (item.isJsonPrimitive() && enc.equals(item.getAsString())) {
                return; // 已存在，不重复写
            }
        }
        arr.add(enc);
        root.add(acc, arr);
        saveRoot(root);
    }

    /** 撤销一个已开启记录（开宝库失败重试时调用）。 */
    public static void removeOpenedVault(MinecraftClient client, BlockPos pos) {
        JsonObject root = loadRoot();
        String acc = accountName(client);
        if (!root.has(acc) || !root.get(acc).isJsonArray()) {
            return;
        }
        JsonArray arr = root.getAsJsonArray(acc);
        String enc = encode(pos.toImmutable());
        JsonArray out = new JsonArray();
        for (JsonElement item : arr) {
            if (!(item.isJsonPrimitive() && enc.equals(item.getAsString()))) {
                out.add(item);
            }
        }
        if (out.size() == 0) {
            root.remove(acc);
        } else {
            root.add(acc, out);
        }
        saveRoot(root);
    }
}
