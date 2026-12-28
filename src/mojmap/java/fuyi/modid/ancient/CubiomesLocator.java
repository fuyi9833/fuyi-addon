package fuyi.modid.ancient;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;

/**
 * 古城候选定位（vanilla placement 算法；仍须通过生物群系与结构生成校验，不能等同 /locate，
 * 参照 ChamberFinder 同款实现）。
 * ★cubiomes.dll 定位与 1.21.8 实际生成不一致（实测 cubiomes 返回 chunk(-27,34)，真实古城在
 * chunk(-259,0)），已废弃改用 vanilla 算法。
 * ancient_cities structure_set: random_spread, spacing=24, separation=8, salt=20083232。
 */
public class CubiomesLocator {

    private static final int SPACING = 24;
    private static final int SEPARATION = 8;
    private static final int SALT = 20083232;
    private static final RandomSpreadType DEFAULT_SPREAD = RandomSpreadType.LINEAR; // JSON 省略时的游戏默认值

    /**
     * 找玩家 radiusBlocks 内的所有古城，返回古城【起始区块角】世界坐标（Y=0 占位）。
     */
    public static List<BlockPos> findAncientCities(long seed, BlockPos playerPos, int radiusBlocks) {
        return findCandidates(seed, playerPos, radiusBlocks, placementFor(Minecraft.getInstance()));
    }

    /** Placement alone yields candidates, NOT confirmed structures; biome validation is mandatory. */
    public static RandomSpreadStructurePlacement placementFor(Minecraft mc) {
        RandomSpreadStructurePlacement placement = loadPlacement(mc);
        return placement != null ? placement : new RandomSpreadStructurePlacement(SPACING, SEPARATION, DEFAULT_SPREAD, SALT);
    }

    /** Pure candidate calculation: caller captures placement before starting background work. */
    public static List<BlockPos> findCandidates(long seed, BlockPos playerPos, int radiusBlocks,
                                               RandomSpreadStructurePlacement placement) {
        List<BlockPos> out = new ArrayList<>();
        int spacing = placement.spacing();
        int pcx = playerPos.getX() >> 4;
        int pcz = playerPos.getZ() >> 4;
        int r = radiusBlocks / 16 / spacing + 2;
        double maxSq = (double) radiusBlocks * radiusBlocks;
        Set<Long> seen = new HashSet<>();
        for (int i = -r; i <= r; i++) {
            for (int j = -r; j <= r; j++) {
                int ox = Math.floorDiv(pcx, spacing) + i;
                int oz = Math.floorDiv(pcz, spacing) + j;
                try {
                    ChunkPos start = placement.getPotentialStructureChunk(seed, ox * spacing, oz * spacing);
                    if (start == null) continue;
                    long key = ((long) start.x() << 32) | (start.z() & 0xFFFFFFFFL);
                    if (!seen.add(key)) continue;
                    int bx = start.x() << 4;
                    int bz = start.z() << 4;
                    double dx = bx - playerPos.getX();
                    double dz = bz - playerPos.getZ();
                    if (dx * dx + dz * dz <= maxSq) {
                        out.add(new BlockPos(bx, 0, bz));
                    }
                } catch (Throwable t) {
                    // 单区域异常忽略
                }
            }
        }
        out.sort(Comparator.comparingDouble(c -> {
            double dx = c.getX() - playerPos.getX();
            double dz = c.getZ() - playerPos.getZ();
            return dx * dx + dz * dz;
        }));
        return out;
    }

    /** 从世界注册表读 ancient_cities 的 placement（多人服缺 worldgen 注册表时返回 null → 内置构造）。 */
    private static RandomSpreadStructurePlacement loadPlacement(Minecraft mc) {
        try {
            if (mc == null || mc.level == null) return null;
            Registry<StructureSet> reg = mc.level.registryAccess().lookupOrThrow(Registries.STRUCTURE_SET);
            StructureSet set = reg.getValue(Identifier.withDefaultNamespace("ancient_cities"));
            if (set == null) return null;
            StructurePlacement p = set.placement();
            if (p instanceof RandomSpreadStructurePlacement rsp) {
                return rsp;
            }
        } catch (Throwable t) {
            System.out.println("[古城搜索] 读取 ancient_cities placement 失败，回退内置构造: " + t);
        }
        return null;
    }
}
