package fuyi.modid;

import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.tag.BiomeTags;
import net.minecraft.structure.StructureSet;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.block.BlockState;
import net.minecraft.world.Heightmap;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.gen.chunk.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.gen.chunk.placement.SpreadType;
import net.minecraft.world.gen.chunk.placement.StructurePlacement;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Computes the coordinates of nearby Trial Chambers from the world seed.
 *
 * 算法已用游戏真实类（ChunkRandom/CheckedRandom/SpreadType）逐一核对，与
 * RandomSpreadStructurePlacement.getStartChunk + getLocatePos 逐字节一致；
 * 并离线复算确认 trial_chambers 默认 spread_type = LINEAR（JSON 省略该字段时
 * 游戏常量池默认即 LINEAR），spacing=34 separation=12 salt=94251327 均取自
 * data/minecraft/worldgen/structure_set/trial_chambers.json。
 *
 * 因此：只要传入的 seed 等于服务器真实世界种子，算出的坐标与游戏内
 *   /locate structure minecraft:trial_chambers
 * 完全一致（误差 ≤ 1 区块：getLocatePos 取起始区块角/中心）。
 *
 * 坐标错误只可能来自一处：seed 不对。
 *   - 反作弊多人服客户端拿不到真实世界种子（ClientWorld 也无 getSeed()，且服务端常伪造），
 *     必须用 /fuyi seed <真实世界种子> 手动设置；单人可用 /seed 查看后填入。
 *   - 设种子后会立即打印最近若干密室坐标，请用游戏内 /locate structure minecraft:trial_chambers
 *     对比；若不一致，说明种子不对。
 *   - 运行时注册表取不到 trial_chambers placement（罕见）时走回退，回退同样用游戏真实
 *     RandomSpreadStructurePlacement 构造（LINEAR），逐字节一致。
 *
 * 一个“密室”坐标是其起始区块上方的地表 XZ；实际红蜡烛在结构 9x9 区块足迹内，
 * 约在起始区块角 ~4 区块（~64 格）范围内，下挖时在该足迹内寻找即可。
 */
public final class ChamberFinder {

    // ---- Vanilla trial_chambers placement (random_spread), from the 1.21.8 jar ----
    private static final int SPACING = 34;
    private static final int SEPARATION = 12;
    private static final int SALT = 94251327;
    private static final SpreadType DEFAULT_SPREAD = SpreadType.LINEAR; // JSON 省略时的游戏默认值

    // 已访问密室的「邻近排除」半径（方块）。试炼密室最小间距≈544块（spacing=34区块），
    // 远大于此值，故不会误将两个不同密室并为一个；此半径用于容忍「同一密室因种子/存储/公式边界
    // 导致地表中心算出略有偏差」而让精确相等排除失效、反复重入已完成的密室（起飞→下挖→竖井起飞循环）。
    private static final int VISITED_PROXIMITY = 128;

    // 冻结海洋变体（无论是否在 IS_OCEAN 标签内，都显式剔除）
    private static final RegistryKey<Biome> FROZEN_OCEAN =
            RegistryKey.of(RegistryKeys.BIOME, Identifier.ofVanilla("frozen_ocean"));
    private static final RegistryKey<Biome> DEEP_FROZEN_OCEAN =
            RegistryKey.of(RegistryKeys.BIOME, Identifier.ofVanilla("deep_frozen_ocean"));

    private ChamberFinder() {
    }

    /**
     * @param origin    player position (only XZ matters)
     * @param count     how many chambers to return
     * @param exclude   chambers already visited / consumed (won't be returned)
     * @param seed      the world seed (required; supplied via {@code /fuyi seed <seed>})
     * @return up to {@code count} nearest chamber surface centers, nearest first
     */
    public static List<BlockPos> findNearest(MinecraftClient client, BlockPos origin,
                                             int count, Set<BlockPos> exclude, long seed) {
        if (seed == 0L) {
            System.out.println("[fuyi-mod] 未设置世界种子，无法计算试炼密室坐标。请用 /fuyi seed <真实世界种子> 设置"
                    + "（反作弊多人服客户端拿不到真实种子，必须手动输入；单人可用 /seed 查看后填入）。");
            return List.of();
        }
        return findViaFormula(client, seed, origin, count, exclude);
    }

    // ------------------------------------------------------------------------
    // Replicate vanilla RandomSpreadStructurePlacement.getStartChunk(long, int, int)
    // using the real game placement. Two sources, both exact:
    //   - registry placement (carries the server's actual spread_type/salt), or
    //   - a freshly constructed RandomSpreadStructurePlacement (same constants).
    // ------------------------------------------------------------------------
    private static List<BlockPos> findViaFormula(MinecraftClient client, long seed, BlockPos origin,
                                                 int count, Set<BlockPos> exclude) {
        RandomSpreadStructurePlacement placement = loadPlacement(client);
        if (placement == null) {
            // 注册表取不到（极少见）：用游戏真实类构造，保证与 /locate 逐字节一致
            System.out.println("[fuyi-mod] 注册表未取到 trial_chambers placement，改用内置真实常量构造（LINEAR）。");
            placement = new RandomSpreadStructurePlacement(SPACING, SEPARATION, DEFAULT_SPREAD, SALT);
        }
        int spacing = placement.getSpacing();

        int originChunkX = origin.getX() >> 4;
        int originChunkZ = origin.getZ() >> 4;
        int originRegionX = Math.floorDiv(originChunkX, spacing);
        int originRegionZ = Math.floorDiv(originChunkZ, spacing);

        // 每区域一个密室，扫描玩家周围方形区域。
        // 先从最近半径 R=8 起扫；本圈内找不到未访问陆地密室（就近这批次已用尽，或全被海洋过滤），
        // 就逐圈扩大 R+=4 重扫，直到找到「下一批」密室。这样附近密室清完后 bot 会自动飞往更远的世界继续，
        // 不会因「就近 count 个用尽」就 stop 关功能。只有 R 扩到上限仍无候选（世界真穷尽/剩的全是海洋）才返回空，
        // 那时 AutoVaultRunner 的 stop 才是真正合理的「全部清完」。
        final int R_MIN = 8, R_MAX = 64, R_STEP = 4;
        for (int R = R_MIN; R <= R_MAX; R += R_STEP) {
            Set<ChunkPos> seen = new HashSet<>();
            List<BlockPos> centers = new ArrayList<>();
            for (int i = originRegionX - R; i <= originRegionX + R; i++) {
                for (int j = originRegionZ - R; j <= originRegionZ + R; j++) {
                    // getStartChunk 内部 floorDiv(chunkX, spacing) 求区域，故传区域底边区块 i*spacing
                    ChunkPos chamber = placement.getStartChunk(seed, i * spacing, j * spacing);
                    BlockPos center = placement.getLocatePos(chamber);
                    if (seen.add(chamber)) {
                        centers.add(center);
                    }
                }
            }
            // 关键顺序：先按海洋过滤（回流 v2：中心水域且周边无陆地才判真海洋，河/湖密室保留），
            // 再排除已访问、取最近 count 个。若先截断到 count 再过滤，就近 count 个恰好都是海洋会把更远的陆地密室丢掉 → 误关功能。
            List<BlockPos> filtered = filterOcean(client, centers);
            List<BlockPos> ranked = rankAndFilter(filtered, origin, count, exclude);
            if (!ranked.isEmpty()) {
                if (R > R_MIN) {
                    System.out.println("[fuyi-mod] 就近密室已用尽（已排除 " + (exclude == null ? 0 : exclude.size())
                            + " 个），扩大搜索半径 R=" + R + "（约 " + (R * spacing * 16) + " 格）找到新批次密室 " + ranked.size() + " 个。");
                }
                return ranked;
            }
        }
        return List.of(); // 所有半径圈内都无未访问陆地密室 → 世界已穷尽（或剩的全是海洋）
    }

    /** 从游戏注册表取 trial_chambers 的真实 placement（含正确 salt/spacing/spread_type）。 */
    private static RandomSpreadStructurePlacement loadPlacement(MinecraftClient client) {
        try {
            if (client == null || client.world == null) {
                return null;
            }
            Registry<StructureSet> reg = DV.of(McApi.class).getStructureSetRegistry(client.world.getRegistryManager());
            StructureSet set = reg.get(Identifier.of("minecraft", "trial_chambers"));
            if (set == null) {
                return null;
            }
            StructurePlacement p = set.placement();
            if (p instanceof RandomSpreadStructurePlacement rsp) {
                return rsp;
            }
        } catch (Throwable t) {
            System.out.println("[fuyi-mod] 无法从注册表读取 trial_chambers placement，回退内置构造：" + t);
        }
        return null;
    }

    /**
     * 供自检：打印距离 origin 最近的若干密室坐标，便于用户用
     *   /locate structure minecraft:trial_chambers
     * 核对。若不一致，说明传入的 seed 不是服务器真实世界种子。
     */
    public static void debugPrint(MinecraftClient client, long seed, BlockPos origin, int n) {
        if (seed == 0L) {
            System.out.println("[fuyi-mod] 自检：种子未设置，无法计算。请先用 /fuyi seed <真实世界种子>。");
            return;
        }
        List<BlockPos> list = findViaFormula(client, seed, origin, n, Set.of());
        System.out.println("[fuyi-mod] 自检（seed=" + seed + "）：最近 " + list.size() + " 个试炼密室坐标如下，"
                + "请在游戏内执行 /locate structure minecraft:trial_chambers 对比；若不一致，说明种子不对：");
        int k = 1;
        for (BlockPos b : list) {
            System.out.println("  #" + (k++) + "  X=" + b.getX() + "  Z=" + b.getZ()
                    + "  (方块坐标，地表上方；实际红蜡烛在该点 9x9 区块足迹内)");
        }
    }

    /**
     * 邻近排除：c 是否与 exclude 中任一中心在 XZ 平面 ≤ VISITED_PROXIMITY 内。
     * 容忍「同一密室地表中心因种子/存储/公式边界算出略有偏差」导致精确相等排除失效，
     * 避免 bot 反复重入已完成的密室（表现为起飞→下挖→竖井起飞循环）。
     * 试炼密室最小间距≈544块（spacing=34区块），远大于此半径，不会误并不同密室。
     */
    private static boolean isVisitedNear(Set<BlockPos> exclude, BlockPos c) {
        for (BlockPos v : exclude) {
            if (Math.abs(v.getX() - c.getX()) <= VISITED_PROXIMITY
                    && Math.abs(v.getZ() - c.getZ()) <= VISITED_PROXIMITY) {
                return true;
            }
        }
        return false;
    }

    private static List<BlockPos> rankAndFilter(Collection<BlockPos> centers,
                                                BlockPos origin, int count, Set<BlockPos> exclude) {
        List<Candidate> found = new ArrayList<>();
        for (BlockPos c : centers) {
            if (exclude != null && isVisitedNear(exclude, c)) {
                continue;
            }
            found.add(new Candidate(c, c.getSquaredDistance(origin)));
        }
        found.sort(Comparator.comparingDouble(c -> c.dist));
        List<BlockPos> out = new ArrayList<>();
        for (Candidate c : found) {
            if (out.size() >= count) {
                break;
            }
            out.add(c.pos);
        }
        return out;
    }

    // ------------------------------------------------------------------------
    // Ocean filter: drop chambers whose column above them is an ocean biome.
    // (Trial chambers are underground; an ocean above means no landing point and,
    //  once you land in the sea, you can't open elytra to fly away. So the user
    //  wants those targets removed at selection time — never flown to / dug.)
    // ------------------------------------------------------------------------
    private static List<BlockPos> filterOcean(MinecraftClient client, List<BlockPos> centers) {
        if (client == null || client.world == null) {
            return centers; // 无实时世界时不做剔除（仍返回全部候选供调试）
        }
        List<BlockPos> out = new ArrayList<>();
        int skipped = 0;
        for (BlockPos c : centers) {
            int ox = c.getX(), oz = c.getZ();
            boolean centerOcean = isOceanRaw(client, ox, oz);
            int oceanN = 0;
            for (int[] d : new int[][]{{12, 0}, {-12, 0}, {0, 12}, {0, -12}}) {
                if (isOceanRaw(client, ox + d[0], oz + d[1])) {
                    oceanN++;
                }
            }
            // ★ 2.0.122：海洋判定统一只用群系 isOceanRaw（isTrueOcean/hasWaterColumn 等水域补强已彻底删除）。
            //   选点与飞行复检同一标准：河流/湖泊/海底密室一律照常，仅海洋群系（开阔水面下的密室）放弃去下一批。
            //   轻量 isOceanRaw 用 getBiomeForNoiseGen 噪声源 O(1) 不查区块，未加载区块也能算。
            if (centerOcean || oceanN >= 4) {
                skipped++;
                System.out.println("[fuyi-mod] 跳过位于水域上方的密室目标  X=" + ox + "  Z=" + oz
                        + "（中心海洋=" + centerOcean + " 海洋邻列=" + oceanN + "/4）");
            } else {
                out.add(c);
            }
        }
        if (skipped > 0) {
            System.out.println("[fuyi-mod] 已去除 " + skipped + " 个位于海洋群系上方的目标点（剩余 " + out.size() + " 个可选）");
        }
        return out;
    }

    /**
     * 判断玩家【当前所在群系】是否为海洋。原版客户端 World.getBiome(player.getBlockPos())
     * 对玩家已加载的区块是可靠的（成就「探索的时光」也靠它记录到达过的群系；对于未加载区块，
     * 主世界 getBiome 直接由生物群系噪声源计算，同样可靠）。
     * 为增强海洋/陆地网格边界的鲁棒性，额外采样玩家所在 chunk 及 8 个相邻 chunk 的中心列，
     * 任一为海洋即视为海洋。
     */
    public static boolean isPlayerInOcean(MinecraftClient client) {
        if (client == null || client.player == null || client.world == null) {
            return false;
        }
        ClientPlayerEntity p = client.player;
        int cx = p.getBlockX() >> 4;
        int cz = p.getBlockZ() >> 4;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int x = (cx + dx) * 16 + 8;
                int z = (cz + dz) * 16 + 8;
                if (isOceanRaw(client, x, z)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isOceanRaw(MinecraftClient client, int x, int z) {
        if (client == null || client.world == null) {
            return false;
        }
        try {
            // 关键：用 getBiomeForNoiseGen 从「生物群系噪声源」直接计算，不依赖目标区块是否已加载。
            // 普通 getBiome(BlockPos) 在未加载区块会取错/抛异常（接口默认实现读已加载区块的群系），
            // 导致选点阶段把远处海洋密室漏过滤、飞行中也复检不到 → 飞到海里下挖/卡死。
            // 海洋列在任意 y 均为海洋群系，用 y=64（海平面）取样即可。
            RegistryEntry<Biome> biome = client.world.getBiomeAccess()
                    .getBiomeForNoiseGen(new BlockPos(x, 64, z));
            boolean ocean = biome.isIn(BiomeTags.IS_OCEAN)
                    || biome.matchesKey(FROZEN_OCEAN)
                    || biome.matchesKey(DEEP_FROZEN_OCEAN);
            if (ocean) {
                System.out.println("[fuyi-mod] 海洋复检命中 X=" + x + " Z=" + z
                        + " biome=" + biome.getKey().orElse(null));
            }
            return ocean;
        } catch (Throwable t) {
            // 不再静默返回 false：打印异常便于诊断（否则会漏过滤海洋、跑到海里下挖）。
            System.out.println("[fuyi-mod] getBiome 查询异常（X=" + x + " Z=" + z + "）：" + t);
            t.printStackTrace();
            return false;
        }
    }

    /** 2.0.122：海洋判定只用群系（isOceanRaw）。河流/湖泊/海底密室一律照常，仅海洋群系（开阔水面下的密室）放弃去下一批。 */
    public static boolean isOceanColumn(MinecraftClient client, int x, int z) {
        return isOceanRaw(client, x, z);
    }



    private static final class Candidate {
        final BlockPos pos;
        final double dist;

        Candidate(BlockPos p, double d) {
            pos = p;
            dist = d;
        }
    }
}
