package fuyi.modid.testcheck;

import fuyi.modid.Addon;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Module;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.tag.BiomeTags;
import net.minecraft.util.Identifier;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;
import net.minecraft.world.biome.Biome;

/**
 * 测试检验（独立复制的海洋检验，便于单独调试阈值）。
 *
 * 开启功能即对玩家【当前坐标】做一次海洋判定，打印详细诊断，不复用自动宝库的 ChamberFinder，
 * 判定逻辑内联复制于此——调阈值只改本文件，不影响自动宝库本体（ChamberFinder）的线上行为。
 *
 * 判定标准（v2，按用户修正）：
 *   旧的严苛逻辑「只要这一列含水就判海洋」会把河流 / 小湖泊误杀。新逻辑改为「检查周围是否存在
 *   陆地落脚点」——因为海洋密室之所以要过滤，根因是「上方无陆地落脚点、落水后无法张开鞘翅飞走」；
 *   而河流 / 小湖泊【周边紧挨着陆地】，玩家可以降落到旁边的陆地、再从地下挖过去接近密室，
 *   根本不构成海洋过滤条件。
 *     - 中心列是陆地 → 正常下挖；
 *     - 中心列是水，但半径 R 内存在陆地落脚点列 → 可从陆地地下接近，不过滤；
 *     - 中心列是水，且半径 R 内无任何陆地（整片开阔海洋）→ 真海洋，过滤。
 *   群系 IS_OCEAN 仅作参考打印，不再单独决定过滤（避免河流 / 小湖被群系边缘误杀）。
 */
public class TestCheck extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Keybind> checkKey = sgGeneral.add(new KeybindSetting.Builder()
        .name("检验一次")
        .description("开启功能即对当前坐标做一次海洋检验并打印详细诊断；已开启时再按=重新检验一次。")
        .action(() -> runCheck())
        .build());

    // 检查「中心水域列周边是否有陆地落脚点」的水平半径（格）。河流 / 小湖通常在 R 内必有河岸 / 湖岸陆地，
    // 故不过滤；开阔海洋 R 内全水，才过滤。可调：湖更大就调大。
    private static final int LAND_SCAN_RADIUS = 16;

    public TestCheck() {
        super(Addon.CATEGORY, "测试检验", "独立复制的海洋检验（调试用）：开启即对当前坐标检查周围是否有陆地落脚点，判断是否为真海洋（河流/小湖周边有陆地则不过滤）。");
    }

    @Override
    public void onActivate() {
        runCheck();
    }

    @Override
    public void onDeactivate() {
        // 诊断工具：无持续行为，关闭即停。
    }

    private void runCheck() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null || client.world == null) {
            ChatUtils.info("§c[fuyi] 测试检验：世界未就绪，无法检验。");
            return;
        }
        ClientPlayerEntity p = client.player;
        int px = p.getBlockX(), pz = p.getBlockZ(), py = p.getBlockY();
        ChatUtils.info("§b[fuyi] 测试检验 @ (" + px + "," + py + "," + pz + ") 开始（陆地扫描半径=" + LAND_SCAN_RADIUS + "）：");

        // —— 子项1：群系（仅供参考，不再单独决定过滤）——
        boolean biomeOcean = isOceanRaw(client, px, pz);

        // —— 子项2：中心列是否陆地落脚点（表面非水即陆地）——
        boolean centerLand = isLandColumn(client, px, pz);

        // —— 子项3（核心）：中心半径 R 内陆地列数 ——
        int landN = 0, scanned = 0;
        for (int dx = -LAND_SCAN_RADIUS; dx <= LAND_SCAN_RADIUS; dx++) {
            for (int dz = -LAND_SCAN_RADIUS; dz <= LAND_SCAN_RADIUS; dz++) {
                int x = px + dx, z = pz + dz;
                if (!client.world.isChunkLoaded(x >> 4, z >> 4)) continue; // 未加载列不计入（避免误判）
                scanned++;
                if (isLandColumn(client, x, z)) landN++;
            }
        }

        // —— 结论 ——
        boolean isOcean;
        String conclusion;
        if (centerLand) {
            isOcean = false;
            conclusion = "§a[fuyi] 结论: 中心是陆地，可直接降落并下挖（正常，不过滤）";
        } else if (landN > 0) {
            isOcean = false;
            conclusion = "§e[fuyi] 结论: 中心是水域，但周边有陆地落脚点(" + landN + "/" + scanned
                    + "列)，可降落到陆地、从地下接近密室 → 不过滤";
        } else {
            isOcean = true;
            conclusion = "§c[fuyi] 结论: 真海洋（中心水域且半径内 " + scanned
                    + " 列无任何陆地落脚点）→ 过滤";
        }

        ChatUtils.info("§b[fuyi]   群系: " + (biomeOcean ? "海洋群系(参考)" : "非海洋群系"));
        ChatUtils.info("§b[fuyi]   中心列: " + (centerLand ? "陆地" : "水域"));
        ChatUtils.info("§b[fuyi]   陆地落脚点: " + landN + " 列（半径 " + LAND_SCAN_RADIUS + " 内扫描 " + scanned + " 已加载列）");
        ChatUtils.info(conclusion + "  [调试副本，放宽阈值请改本文件 LAND_SCAN_RADIUS / isLandColumn]");
    }

    // ===== 以下为内联复制的判定方法（改这里不影响自动宝库 ChamberFinder）=====
    private static final RegistryKey<Biome> FROZEN_OCEAN =
            RegistryKey.of(RegistryKeys.BIOME, Identifier.ofVanilla("frozen_ocean"));
    private static final RegistryKey<Biome> DEEP_FROZEN_OCEAN =
            RegistryKey.of(RegistryKeys.BIOME, Identifier.ofVanilla("deep_frozen_ocean"));

    /**
     * 该列最高点（含流体）本身是否为非流体的实体方块：是=陆地落脚点，否=水/未加载/空气。
     * 注意：WORLD_SURFACE 高度图值是「最高方块 y+1」，getTopPosition 返回的是其上方空气格，
     * 必须 .down() 取到最高方块本身再查流体，否则海洋/河流表面那格空气会被误判成陆地（历史 bug）。
     */
    private boolean isLandColumn(MinecraftClient client, int x, int z) {
        if (!client.world.isChunkLoaded(x >> 4, z >> 4)) return false;
        try {
            BlockPos top = client.world.getTopPosition(Heightmap.Type.WORLD_SURFACE, new BlockPos(x, 0, z));
            BlockPos surface = top.down(); // 取到最高方块（含流体）本身，而非上方那格空气
            BlockState st = client.world.getBlockState(surface);
            if (st.isAir()) return false; // 取不到实体方块（极端）：不当陆地
            return client.world.getFluidState(surface).isEmpty(); // 空=陆地，非空=水（河/湖/海洋）
        } catch (Throwable t) {
            ChatUtils.info("§c[fuyi] 测试检验: 取表面异常 X=" + x + " Z=" + z + " " + t);
            return false;
        }
    }

    /** 群系是否 IS_OCEAN（仅供参考打印，不单独决定过滤）。 */
    private boolean isOceanRaw(MinecraftClient client, int x, int z) {
        try {
            RegistryEntry<Biome> biome = client.world.getBiomeAccess()
                    .getBiomeForNoiseGen(new BlockPos(x, 64, z));
            return biome.isIn(BiomeTags.IS_OCEAN)
                    || biome.matchesKey(FROZEN_OCEAN)
                    || biome.matchesKey(DEEP_FROZEN_OCEAN);
        } catch (Throwable t) {
            ChatUtils.info("§c[fuyi] 测试检验: getBiome 异常 X=" + x + " Z=" + z + " " + t);
            return false;
        }
    }
}
