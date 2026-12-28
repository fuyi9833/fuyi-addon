package fuyi.modid.ancient;

import fuyi.modid.SeedStore;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/**
 * 古城搜索记忆持久化（.fuyi/ancient_city_progress.properties，按 server 隔离）：
 * - cleared.<key>  ：已清箱子坐标（防重复破箱）
 * - cities.<key>   ：cubiomes 扫描出的古城中心列表（上次结果，开启时优先接续）
 * - doneCities.<key>：已探索完的古城（箱子清完/无剩余），下次跳过
 */
public class AncientCityProgressStore {
    private static final Path FILE = Path.of(System.getProperty("user.home"), ".fuyi", "ancient_city_progress.properties");
    private static final Properties props = new Properties();

    static {
        try {
            if (Files.exists(FILE)) {
                try (var in = Files.newInputStream(FILE)) {
                    props.load(in);
                }
            }
        } catch (IOException e) {
            System.out.println("[古城搜索] 读取记忆失败: " + e);
        }
    }

    private static String key(MinecraftClient client, String prefix) {
        return prefix + "." + SeedStore.contextKey(client);
    }

    private static Set<String> loadSet(MinecraftClient client, String prefix) {
        Set<String> set = new HashSet<>();
        String v = props.getProperty(key(client, prefix));
        if (v != null && !v.isEmpty()) {
            for (String s : v.split(";")) {
                if (!s.isEmpty()) set.add(s);
            }
        }
        return set;
    }

    private static void save(MinecraftClient client, String prefix, Set<String> set) {
        props.setProperty(key(client, prefix), String.join(";", set));
        persist();
    }

    private static void persist() {
        try {
            Files.createDirectories(FILE.getParent());
            try (var out = Files.newOutputStream(FILE)) {
                props.store(out, "fuyi ancient city search progress");
            }
        } catch (IOException e) {
            System.out.println("[古城搜索] 保存记忆失败: " + e);
        }
    }

    // ---- 已清箱子 ----

    public static boolean isCleared(MinecraftClient client, BlockPos pos) {
        return loadSet(client, "cleared").contains(encode(pos));
    }

    public static void markCleared(MinecraftClient client, BlockPos pos) {
        Set<String> set = loadSet(client, "cleared");
        set.add(encode(pos));
        save(client, "cleared", set);
    }

    // ---- 古城中心列表（cubiomes 扫描结果）----

    public static List<BlockPos> loadCities(MinecraftClient client) {
        return decodeList(loadSet(client, "cities"));
    }

    public static void saveCities(MinecraftClient client, List<BlockPos> cities) {
        Set<String> set = new HashSet<>();
        for (BlockPos c : cities) set.add(encode(c));
        save(client, "cities", set);
    }

    // ---- 已完成古城 ----

    public static boolean isDoneCity(MinecraftClient client, BlockPos city) {
        return loadSet(client, "doneCities").contains(encode(city));
    }

    public static void markDoneCity(MinecraftClient client, BlockPos city) {
        Set<String> set = loadSet(client, "doneCities");
        set.add(encode(city));
        save(client, "doneCities", set);
    }

    /**
     * ★2.6.91：一次标记多座（整批扫城时用）。
     * 原来是一城一次 {@link #markDoneCity}，每次都把整份记忆写一遍盘；
     * 2026-10-20 18:19:40–18:19:58 那一轮有 355 个候选被判「无可用箱子」，
     * 逐座写盘就是 355 次整文件重写 —— 现在合成一次写。
     */
    public static void markDoneCities(MinecraftClient client, List<BlockPos> cities) {
        if (cities == null || cities.isEmpty()) return;
        Set<String> set = loadSet(client, "doneCities");
        for (BlockPos c : cities) set.add(encode(c));
        save(client, "doneCities", set);
    }

    /**
     * ★2.6.41：已探索古城的坐标列表（y 一律 0，与 {@link #decodeList} 同一口径）。
     * 供快捷键「最近古城标记未探索」在<b>模块没扫过城</b>时也能找到候选（saveCities 目前无人调用，
     * 所以持久化下来真正有内容的只有 doneCities 这一项）。
     */
    public static List<BlockPos> loadDoneCities(MinecraftClient client) {
        return decodeList(loadSet(client, "doneCities"));
    }

    /**
     * ★2.6.41：把这座城从「已探索」记忆里摘掉（快捷键「最近古城标记未探索」用）。
     *
     * @return true = 记忆里本来有它、这次真的摘掉了；false = 记忆里没有它（什么都没改，也不写盘）
     */
    public static boolean unmarkDoneCity(MinecraftClient client, BlockPos city) {
        Set<String> set = loadSet(client, "doneCities");
        if (!set.remove(encode(city))) return false;
        save(client, "doneCities", set);
        return true;
    }

    private static List<BlockPos> decodeList(Set<String> set) {
        List<BlockPos> out = new ArrayList<>();
        for (String s : set) {
            try {
                String[] p = s.split(",");
                out.add(new BlockPos(Integer.parseInt(p[0]), 0, Integer.parseInt(p[2])));
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static String encode(BlockPos pos) {
        return pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }
}
