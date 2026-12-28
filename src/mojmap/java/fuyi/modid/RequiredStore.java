package fuyi.modid;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 必须携带物品配置（全局，跨存档/服务器共享）。持久化到 <游戏目录>/config/fuyi/required_items.txt，
 * 每行格式： <命名空间:物品ID> <数量>，例如： minecraft:elytra 1
 *
 * 每次 /fuyi start 时校验背包（含装备槽）是否携带全部必带物品且数量足够，缺项则拒绝启动并列出缺失。
 * 配置命令见 /fuyi require。
 */
public final class RequiredStore {

    private static final List<Entry> items = new ArrayList<>();

    static {
        load();
    }

    private RequiredStore() {
    }

    private static Path file() {
        Path dir = FabricLoader.getInstance().getConfigDir().resolve("fuyi");
        return dir.resolve("required_items.txt");
    }

    private static void load() {
        items.clear();
        try {
            Path f = file();
            if (Files.exists(f)) {
                List<String> lines = Files.readAllLines(f);
                for (String line : lines) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) {
                        continue;
                    }
                    String[] parts = line.split("\\s+");
                    Item item = BuiltInRegistries.ITEM.getValue(Identifier.tryParse(parts[0]));
                    if (item == Items.AIR) {
                        continue;
                    }
                    int count = parts.length >= 2 ? Integer.parseInt(parts[1].trim()) : 1;
                    items.add(new Entry(item, Math.max(1, count)));
                }
            }
        } catch (Exception e) {
            System.out.println("[fuyi-mod] 读取必须携带物品失败: " + e);
        }
    }

    private static void save() {
        try {
            Path f = file();
            Path dir = f.getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            List<String> lines = new ArrayList<>();
            lines.add("# 必须携带物品：<命名空间:物品ID> <数量>  每行一项；/fuyi start 时校验");
            for (Entry e : items) {
                lines.add(BuiltInRegistries.ITEM.getKey(e.item) + " " + e.count);
            }
            Files.write(f, lines);
        } catch (IOException e) {
            System.out.println("[fuyi-mod] 保存必须携带物品失败: " + e);
        }
    }

    public static List<Entry> getItems() {
        return List.copyOf(items);
    }

    public static boolean add(Item item, int count) {
        for (Entry e : items) {
            if (e.item == item) {
                e.count = Math.max(e.count, Math.max(1, count));
                save();
                return true;
            }
        }
        items.add(new Entry(item, Math.max(1, count)));
        save();
        return true;
    }

    public static boolean remove(Item item) {
        boolean removed = items.removeIf(e -> e.item == item);
        if (removed) {
            save();
        }
        return removed;
    }

    public static void clear() {
        items.clear();
        save();
    }

    public static boolean isEmpty() {
        return items.isEmpty();
    }

    public static final class Entry {
        public final Item item;
        public int count;

        Entry(Item item, int count) {
            this.item = item;
            this.count = count;
        }
    }
}
