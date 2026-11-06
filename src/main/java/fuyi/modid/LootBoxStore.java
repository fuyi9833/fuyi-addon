package fuyi.modid;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 指定战利品盒记录（按账号区分的 JSON 持久化）。
 *
 * 仿 {@link VaultStore}：玩家最初用来装入战利品的空盒，一旦首次被装入战利品（盒内含有
 * SupplyPack.PACK_BOX_MARKERS 标记物），即被「标记」为该账号的指定战利品盒。之后每次打包补给都
 * 优先取这个盒子（跨 run 复用，避免每趟另开新空盒）；只有在该指定盒不存在且末影箱内也无任何空盒时，
 * 才提示「没有空盒」。
 *
 * 潜影盒本身没有持久 ID，只能靠内容物识别，因此「盒子的身份」由盒内是否含标记物判定；
 * 本文件只按账号记录「是否已指定」及标记物种类，供消息提示与兜底逻辑使用，真正的盒子发现仍靠扫描内容物。
 *
 * 文件结构（一个文件存所有账号，按游戏内名称区分）：
 * <pre>
 * {
 *   "PlayerName": { "designated": true, "marker": "PACK_BOX_MARKERS" },
 *   "AnotherAcct": { "designated": true, "marker": "PACK_BOX_MARKERS" }
 * }
 * </pre>
 */
public final class LootBoxStore {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private LootBoxStore() {
    }

    private static Path file() {
        Path dir = FabricLoader.getInstance().getConfigDir().resolve("fuyi");
        return dir.resolve("lootbox.json");
    }

    /** 当前账号标识：优先玩家游戏内名称，退回会话用户名，再兜底 default。 */
    public static String accountName(MinecraftClient client) {
        if (client != null && client.player != null) {
            String n = client.player.getName().getString();
            if (n != null && !n.isEmpty()) {
                return n;
            }
        }
        try {
            if (client != null) {
                String s = client.getSession().getUsername();
                if (s != null && !s.isEmpty()) {
                    return s;
                }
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
            System.out.println("[fuyi-mod] 读取 lootbox.json 失败: " + ignore);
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
            System.out.println("[fuyi-mod] 保存 lootbox.json 失败: " + e);
        }
    }

    /** 当前账号是否已指定过战利品盒（按账号读取，供消息/兜底判断）。 */
    public static boolean hasDesignated(MinecraftClient client) {
        JsonObject root = loadRoot();
        JsonElement e = root.get(accountName(client));
        if (e != null && e.isJsonObject()) {
            JsonElement d = e.getAsJsonObject().get("designated");
            return d != null && d.getAsBoolean();
        }
        return false;
    }

    /** 标记当前账号已指定战利品盒（首次将空盒装入战利品时调用）。marker 记录识别用的标记物种类。 */
    public static void markDesignated(MinecraftClient client, String marker) {
        JsonObject root = loadRoot();
        String acc = accountName(client);
        JsonObject o = (root.has(acc) && root.get(acc).isJsonObject())
                ? root.getAsJsonObject(acc) : new JsonObject();
        o.addProperty("designated", true);
        if (marker != null) {
            o.addProperty("marker", marker);
        }
        root.add(acc, o);
        saveRoot(root);
    }

    /** 清除当前账号的指定记录（如玩家丢弃了指定盒、想重新指定时调用）。 */
    public static void clear(MinecraftClient client) {
        JsonObject root = loadRoot();
        root.remove(accountName(client));
        saveRoot(root);
    }
}
