package fuyi.modid.ancient;

import com.mojang.datafixers.DataFixer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.heightproviders.ConstantHeight;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pools.DimensionPadding;
import net.minecraft.world.level.levelgen.structure.pools.ListPoolElement;
import net.minecraft.world.level.levelgen.structure.pools.SinglePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.levelgen.structure.structures.JigsawStructure;
import net.minecraft.world.level.levelgen.structure.templatesystem.LiquidSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.storage.LevelStorageSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipFile;

/** Vanilla jigsaw/biome validation and ordered chest LootTableSeed enumeration. */
public class AncientCityChestFinder {
    // Legacy AncientCityFly opt-out only; the complete ChestTest search does NOT discard these heights.
    public static final Set<Integer> FORBIDDEN_CHEST_Y = Set.of(-36, -37, -38);
    private static final int DECORATION_STEP = GenerationStep.Decoration.UNDERGROUND_DECORATION.ordinal();
    private static final int STRUCTURE_INDEX = 0;
    public record ChestEntry(BlockPos pos, String lootTable, long lootSeed, long[] seedsByVariant) {}

    /**
     * ★2.3.33（用户实测："判断附魔金一个没有，全城搜索有三个"）：**候选种子变体**。
     *
     * <p>为什么要把"变体"做成数据而不是一个常量：`setDecoratorSeed(decorationSeed, index, step)` 里的
     * {@code step} 是 {@code GenerationStep.Feature} 的 **ordinal**，而这个枚举**随版本增加过条目**：
     * 1.21.8 里是 `…STRONGHOLDS=5, UNDERGROUND_ORES=6, UNDERGROUND_DECORATION=7…`，而 **1.20.x 没有
     * `UNDERGROUND_ORES`**（它是后来加的）→ 同一座古城的 `step` 会是 **6**。用户是**用 ViaFabricPlus 连服务器**的，
     * 服务端原生版本无从从客户端直接读出，而"预测整条偏掉（0 真阳性、假阳性/假阴性同时出现）"正是
     * "step 差 1"能造成的现象。{@code index} 同理：它是一个 step 内结构的**注册序号**
     * （`underground_decoration` 组里还有 `fortress`、`nether_fossil`，服务端数据包也可能插进别的结构）。
     *
     * <p>2.3.33 起：枚举时**把每个候选变体的种子全算出来**，开箱时拿"实际开出来的整箱物品"去逐一比对，
     * 哪个变体全中对得上就是它 —— 用一次实跑把种子链钉死，不再靠猜。
     */
    public record Variant(String label, int step, int index) {}

    /** 候选变体表（顺序即日志里的 v0..v5）。v0 = 原行为（1.21+ / index=0），保持向后兼容。 */
    public static final List<Variant> VARIANTS = List.of(
        new Variant("v0 step=7(1.21+) index=0", 7, 0),
        new Variant("v1 step=7 index=1", 7, 1),
        new Variant("v2 step=7 index=2", 7, 2),
        new Variant("v3 step=6(1.20.x) index=0", 6, 0),
        new Variant("v4 step=6 index=1", 6, 1),
        new Variant("v5 step=6 index=2", 6, 2));

    private record RawChest(BlockPos pos, String lootTable) {}
    public record Enumeration(boolean validCity, List<ChestEntry> chests) {}

    /** Capture on the client thread. No worker reads mc.world or a subsequent connection. */
    public record Inputs(RegistryAccess base, ResourceManager resources, DataFixer fixer,
                         LevelHeightAccessor height, ZipFile jar) {
        public static Inputs capture(Minecraft mc) {
            if (mc.level == null || mc.getConnection() == null) throw new IllegalStateException("世界未就绪");
            ZipFile jar = AncientCityWorldgenData.openJar(mc);
            if (jar == null) throw new IllegalStateException("无法读取当前版本原版数据");
            return new Inputs(mc.getConnection().registryAccess(), mc.getResourceManager(), mc.getFixerUpper(),
                LevelHeightAccessor.create(mc.level.getMinY(), mc.level.getHeight()), jar);
        }
    }

    /**
     * 1.21.11 将 JigsawStructure 的 maxDistanceFromCenter 参数从 int 改为
     * JigsawStructure.MaxDistanceFromCenter；用反射兼容两版构造器。
     */
    private static JigsawStructure createJigsawStructure(Holder<StructureTemplatePool> pool) {
        Structure.StructureSettings config = new Structure.StructureSettings(HolderSet.direct(), Map.of(),
            GenerationStep.Decoration.UNDERGROUND_DECORATION, TerrainAdjustment.BEARD_BOX);
        try {
            for (java.lang.reflect.Constructor<?> ctor : JigsawStructure.class.getConstructors()) {
                Class<?>[] params = ctor.getParameterTypes();
                if (params.length != 11) continue;
                Object maxDistance = params[7] == int.class
                    ? Integer.valueOf(116)
                    : params[7].getConstructor(int.class).newInstance(116);
                return (JigsawStructure) ctor.newInstance(config, pool,
                    Optional.of(Identifier.withDefaultNamespace("city_anchor")), 7,
                    ConstantHeight.of(VerticalAnchor.absolute(-27)), false, Optional.empty(),
                    maxDistance, List.of(), DimensionPadding.ZERO,
                    LiquidSettings.IGNORE_WATERLOGGING);
            }
            throw new IllegalStateException("未找到 JigsawStructure 构造器");
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    /** One registry/template/noise environment per search, reused across ordered candidate locations. */
    public static final class SearchSession implements AutoCloseable {
        private final Inputs inputs;
        private final RegistryAccess drm;
        private final Path tempDir;
        private final LevelStorageSource.LevelStorageAccess session;
        private final StructureTemplateManager templates;
        private final Structure structure;
        private final BiomeSource biomes;
        private final ChunkGenerator generator;
        private final RandomState noise;
        private final long seed;

        public SearchSession(Inputs inputs, long seed) throws Exception {
            this.inputs = inputs;
            this.seed = seed;
            drm = AncientCityWorldgenData.getRegistryManager(inputs.base(), inputs.jar());
            if (drm == null) throw new IllegalStateException("世界生成注册表加载失败");
            tempDir = Files.createTempDirectory("fuyi_ancient_search_");
            // 先落地 session，保证 catch 里一定能释放（blank final 的确定赋值要求）。
            session = LevelStorageSource.createDefault(tempDir).createAccess("ancient");
            try {
                // StructureTemplateManager 构造器内部直接取 session 目录，必须给真实 Session。
                templates = new StructureTemplateManager(inputs.resources(), session, inputs.fixer(), drm.lookupOrThrow(Registries.BLOCK));
                AncientCityWorldgenData.extractTemplates(inputs.jar(), session.getLevelPath(net.minecraft.world.level.storage.LevelResource.GENERATED_DIR));
                if (templates.get(Identifier.withDefaultNamespace("ancient_city/city_center/city_center_1")).isEmpty()) {
                    throw new IllegalStateException("古城结构模板缺失");
                }
                Registry<StructureTemplatePool> pools = drm.lookupOrThrow(Registries.TEMPLATE_POOL);
                var pool = pools.getOrThrow(ResourceKey.create(Registries.TEMPLATE_POOL, Identifier.withDefaultNamespace("ancient_city/city_center")));
                structure = createJigsawStructure(pool);
                var settings = drm.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
                noise = RandomState.create(settings.value(), drm.lookupOrThrow(Registries.NOISE), seed);
                var parameters = drm.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST).getOrThrow(
                    ResourceKey.create(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST, Identifier.withDefaultNamespace("overworld")));
                biomes = MultiNoiseBiomeSource.createFromPreset(parameters);
                generator = new NoiseBasedChunkGenerator(biomes, settings);
            } catch (Exception | Error ex) {
                try { session.close(); } catch (Exception ignored) { }
                removeOwnedTemp();
                throw ex;
            }
        }

        /**
         * ★2.6.78：把 `inputs` 交出去 —— 复用同一个 {@code SearchSession} 枚举多个候选城时，
         * 外层要用它里面的 {@code jar()} / {@code base()} 去读战利品表（见
         * {@code AncientCitySearch.appleChestsOf(session, city, onlyApple)}）。
         */
        public Inputs inputs() {
            return inputs;
        }

        /**
         * ★2.6.80：**这一格有没有可能是古城** —— 判据只有一条："这一列的深暗之域群系在不在"。
         *
         * <p>古城结构只生成在深暗之域里，而深暗之域的位置由世界种子 + 坐标**确定**，
         * 可以直接采样群系算出来，不必先跑一遍完整的结构生成（拼装整座城的积木模板、裁剪、算 NBT）。
         * 所以：先问群系，整列都不是深暗之域就立刻返回 false（这一格没城），
         * 只要有一层是深暗之域就放行去跑 {@link #enumerate}。
         *
         * <p>★2.6.82（用户 2026-10-14 原话："古城的底部是-51层吧"）：
         * 2.6.81 我只按"结构锚点高度 -27"取了一层 —— 那只是结构**起始**那一层，
         * 城本身往下铺到 -51 上下，单取一层在边缘地带可能判错。
         * 现在**从 -60 往上每 8 格取一层**，哪一层是深暗之域就算"有城"；
         * 命中哪一层也打一行日志（第一次命中时打一行），下次实跑就能把范围收窄。
         * 全都不是 → 才判"没城"。判不出来（抛异常）→ **不拦**，宁可多跑一次结构生成。
         */
        public boolean mayBeAncientCity(BlockPos city) {
            var deepDark = ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace("deep_dark"));
            int bx = (city.getX() >> 4) << 4;
            int bz = (city.getZ() >> 4) << 4;
            try {
                var sampler = noise.sampler();
                for (int y = -60; y <= -4; y += 8) {
                    if (biomes.getNoiseBiome(bx, y, bz, sampler).is(deepDark)) {
                        if (!mayBeCityProbeLogged) {
                            mayBeCityProbeLogged = true;
                            System.out.println("[古城搜索] 深暗之域群系采样命中：候选 " + city.getX() + ","
                                + city.getZ() + " 在 y=" + y + " 是 deep_dark → 判定这一格可能有古城"
                                + "（采样范围 -60…-4，每 8 格一层）");
                        }
                        return true;
                    }
                }
                return false;
            } catch (Throwable t) {
                return true;     // 判不出来就**不拦** —— 宁可多跑一次结构生成，也不能把真城挡掉
            }
        }

        /** ★2.6.82：群系采样只打第一次命中那行（每格都打会刷屏）。 */
        private boolean mayBeCityProbeLogged = false;

        /** false = this placement candidate is not a city; exceptions = incomplete/error, never empty success. */
        public Enumeration enumerate(BlockPos city) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            var deepDark = ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace("deep_dark"));
            StructureStart start = structure.generate(Holder.direct(structure), Level.OVERWORLD,
                drm, generator, biomes, noise, templates, seed, new ChunkPos(city.getX() >> 4, city.getZ() >> 4),
                0, inputs.height(), biome -> biome.is(deepDark));
            if (start == null || !start.isValid()) return new Enumeration(false, List.of());

            List<RawChest> raw = new ArrayList<>();
            for (StructurePiece piece : start.getPieces()) {
                if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                if (!(piece instanceof PoolElementStructurePiece p)) continue;
                // ★★2.3.31（用户："附魔金箱还是与实际不符合"）——**这一行是那局的真凶**：
                //   原来只认 `p.getPoolElement() instanceof SinglePoolElement`，而古城的 template_pool 里
                //   还有 `minecraft:list_pool_element`（structures.json：camp_1/2/3 一组、ice_box_1 一组）——
                //   这些 piece 被**整个跳过**。后果有两层，正好对上用户日志里的两种不符：
                //     ① 它们里面的箱子（冰窖箱）根本没进目标集；
                //     ② 更致命的：那次放置**照样消耗了 LootTableSeed 的 nextLong()**，而本方法对每个 chunk
                //        是"按 piece 顺序逐个 nextLong()"→ 丢掉一个箱子，**同区块里排在它后面的箱子全部串位**
                //        （预测有苹果的开出空箱 / 真出苹果的不在预测集里，两个方向同时出现）。
                //   现在按 vanilla `ListPoolElement.generate` 的语义展开：同一个 piece 位置/旋转下，
                //   按子元素原顺序逐个取箱子。
                for (SinglePoolElement single : flattenSingles(p.getElement())) {
                    Identifier id = ((fuyi.modid.ancient.asm.accessors.ISinglePoolElement) single).getLocation().left().orElse(null);
                    if (id == null) throw new IllegalStateException("无法解析古城模板位置");
                    StructureTemplate tpl = templates.get(id).orElseThrow(() -> new IllegalStateException("缺失模板 " + id));
                    StructurePlaceSettings placement = new StructurePlaceSettings().setRotation(p.getRotation());
                    for (StructureBlockInfo info : tpl.filterBlocks(p.getPosition(), placement, Blocks.CHEST)) {
                        String table = info.nbt() == null ? null : info.nbt().getString("LootTable").orElse(null);
                        raw.add(new RawChest(info.pos().immutable(), table));
                    }
                }
            }
            // Preserve vanilla piece/template placement order within each chunk.
            Map<Long, List<RawChest>> byChunk = new LinkedHashMap<>();
            for (RawChest c : raw) byChunk.computeIfAbsent(ChunkPos.pack(c.pos().getX() >> 4, c.pos().getZ() >> 4), k -> new ArrayList<>()).add(c);
            Map<BlockPos, long[]> seeds = new HashMap<>();
            for (var entry : byChunk.entrySet()) {
                ChunkPos cp = ChunkPos.unpack(entry.getKey());
                // ★2.3.33：每个候选变体各推一条随机流（同一区块的所有箱子共享一条流，顺序 = piece 顺序）
                for (int v = 0; v < VARIANTS.size(); v++) {
                    Variant var = VARIANTS.get(v);
                    var rng = new net.minecraft.world.level.levelgen.WorldgenRandom(new net.minecraft.world.level.levelgen.XoroshiroRandomSource(0));
                    long pop = rng.setDecorationSeed(seed, cp.getMinBlockX(), cp.getMinBlockZ());
                    rng.setFeatureSeed(pop, var.index(), var.step());
                    for (RawChest c : entry.getValue()) {
                        /*
                         * Vanilla 的结构战利品随机器按区块内的 LootableInventory 顺序取种子。
                         * city_center_2 有一个固定放普通金苹果、没有 LootTable 的箱子，它一样会
                         * 消耗一次 nextLong()。这里不能先按 lootTable 是否为空跳过：只要漏一次，
                         * 同区块后面所有附魔金苹果箱的 LootTableSeed 都会整体错位。
                         */
                        long s = rng.nextLong();
                        long[] arr = seeds.computeIfAbsent(c.pos(), k -> new long[VARIANTS.size()]);
                        arr[v] = s;
                    }
                }
            }
            Map<BlockPos, ChestEntry> result = new LinkedHashMap<>();
            for (RawChest c : raw) {
                long[] arr = seeds.getOrDefault(c.pos(), new long[VARIANTS.size()]);
                result.put(c.pos(), new ChestEntry(c.pos(), c.lootTable() == null ? "" : c.lootTable(), arr[0], arr));
            }
            return new Enumeration(true, List.copyOf(result.values()));
        }

        /** ★2.3.31：把 piece 的元素展开成"真正带模板的单元素"（list 元素递归展开，顺序 = vanilla 放置顺序）。 */
        private static List<SinglePoolElement> flattenSingles(StructurePoolElement element) {
            List<SinglePoolElement> out = new ArrayList<>();
            collectSingles(element, out);
            return out;
        }

        private static void collectSingles(StructurePoolElement element, List<SinglePoolElement> out) {
            if (element instanceof SinglePoolElement single) {
                out.add(single);
            } else if (element instanceof ListPoolElement list) {
                // vanilla `ListPoolElement.generate` 就是按 elements 顺序逐个 generate → 箱子顺序 = 子元素顺序
                for (StructurePoolElement child : list.getElements()) collectSingles(child, out);
            }
            // feature/empty 元素没有模板、也没有箱子：按原样忽略
        }

        @Override public void close() throws Exception {
            try { session.close(); } finally { removeOwnedTemp(); }
        }
        private void removeOwnedTemp() {
            // Only our freshly allocated directory, no following symlinks or user save directories.
            try (var paths = Files.walk(tempDir)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            } catch (Exception ex) { System.out.println("[古城搜索] 临时生成环境释放失败: " + ex.getMessage()); }
        }
    }

    // Compatibility API for other modules. New callers use SearchSession to distinguish false/error/empty.
    public static List<ChestEntry> enumerateChestsWithSeeds(long seed, BlockPos city) {
        try (SearchSession search = new SearchSession(Inputs.capture(Minecraft.getInstance()), seed)) {
            return search.enumerate(city).chests();
        } catch (Exception ex) {
            System.out.println("[古城搜索] 枚举失败: " + ex);
            return List.of();
        }
    }
    public static List<BlockPos> enumerateChests(long seed, BlockPos city) { return enumerateChests(seed, city, true); }
    public static List<BlockPos> enumerateChests(long seed, BlockPos city, boolean requireAppleLoot) {
        List<ChestEntry> all = enumerateChestsWithSeeds(seed, city);
        if (!requireAppleLoot) return all.stream().map(ChestEntry::pos).toList();
        ZipFile jar = AncientCityWorldgenData.openJar(Minecraft.getInstance());
        return all.stream().filter(c -> !FORBIDDEN_CHEST_Y.contains(c.pos().getY()) && !c.lootTable().isEmpty()
            && lootHasApple(jar, c.lootTable())).map(ChestEntry::pos).toList();
    }
    private static boolean lootHasApple(ZipFile jar, String table) {
        if (jar == null) return true;
        try {
            Identifier id = Identifier.parse(table);
            var e = jar.getEntry("data/" + id.getNamespace() + "/loot_table/" + id.getPath() + ".json");
            if (e == null) return true;
            try (var in = jar.getInputStream(e)) {
                return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).contains("enchanted_golden_apple");
            }
        } catch (Exception ex) { return true; }
    }
}
