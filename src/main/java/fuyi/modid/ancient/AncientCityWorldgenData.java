package fuyi.modid.ancient;

import net.minecraft.client.MinecraftClient;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.RegistryLoader;
import net.minecraft.registry.RegistryWrapper;
import net.minecraft.structure.StructureTemplate;
import net.minecraft.util.Identifier;
import net.minecraft.world.level.storage.LevelStorage;

import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 古城搜索数据层（2.0.146 重写）：
 * 多人服客户端没有 worldgen 动态注册表（服务端不同步），且 getResourceManager() 不含 data/ 数据包
 * （RegistryLoader 走资源管理器读 data/ 一个文件都找不到→表全空，2.0.139~2.0.143 连踩的根因）。
 *
 * 最终方案：{@link AncientCityJarResourceManager} 包装版本客户端 jar 直接读 data/ 数据，
 * 喂给正统 RegistryLoader 加载全部需要的 worldgen 注册表（含 DENSITY_FUNCTION/STRUCTURE/
 * TEMPLATE_POOL/BIOME 等），与单人服行为一致。结构 nbt 模板另解压进 session 目录供
 * StructureTemplateManager 读取。
 */
public class AncientCityWorldgenData {

    /** 版本 jar 内结构模板前缀。 */
    private static final String STRUCTURE_PREFIX = "data/minecraft/structure/ancient_city/";

    /** 合并后的注册表管理器（base + jar 加载的 worldgen 表），session 内一次。 */
    private static DynamicRegistryManager mergedDrm = null;
    private static ZipFile jarCache = null;

    /**
     * 需要从 jar 加载的动态注册表子集。
     * 注意：BIOME 不在此列——服务端同步的 base 注册表已有全部群系（含 tags），
     * 从 jar 重载会撞上下界群系 carvers 单值格式的解析失败（Not a json array）。
     */
    private static final List<RegistryKey<?>> NEED = List.of(
        RegistryKeys.STRUCTURE, RegistryKeys.STRUCTURE_SET, RegistryKeys.TEMPLATE_POOL,
        RegistryKeys.PROCESSOR_LIST, RegistryKeys.DENSITY_FUNCTION, RegistryKeys.NOISE_PARAMETERS,
        RegistryKeys.CHUNK_GENERATOR_SETTINGS, RegistryKeys.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST,
        RegistryKeys.CONFIGURED_FEATURE, RegistryKeys.PLACED_FEATURE
    );

    // ================= 对外入口 =================

    /** 获取含 worldgen 注册表的 registry manager（base 服务端同步 + jar 加载本地表）。 */
    public static synchronized DynamicRegistryManager getRegistryManager(MinecraftClient mc) {
        if (mc.getNetworkHandler() == null) return null;
        return getRegistryManager(mc.getNetworkHandler().getRegistryManager(), openJar(mc));
    }

    private static DynamicRegistryManager cachedBase;

    /** Use a captured registry, never read a new world's network handler from a worker thread. */
    public static synchronized DynamicRegistryManager getRegistryManager(DynamicRegistryManager base, ZipFile jar) {
        if (base == cachedBase && mergedDrm != null) return mergedDrm;
        cachedBase = base;
        mergedDrm = null;
        if (base.getOptional(RegistryKeys.STRUCTURE).isPresent()
            && base.getOptional(RegistryKeys.DENSITY_FUNCTION).isPresent()) {
            // 单人服：服务端注册表完整，直接用
            mergedDrm = base;
            return mergedDrm;
        }
        System.out.println("[古城搜索] 客户端缺 worldgen 注册表，从版本 jar 加载...");
        try {
            if (jar == null) {
                System.out.println("[古城搜索] 无法定位客户端版本 jar");
                return null;
            }
            // 前置注册表：客户端已有的全部（Registry 实现 RegistryWrapper.Impl）
            List<RegistryWrapper.Impl<?>> existing = new ArrayList<>();
            base.streamAllRegistries().forEach(e -> existing.add((RegistryWrapper.Impl<?>) e.value()));
            // 子集加载（保 DYNAMIC_REGISTRIES 原依赖顺序）
            List<RegistryLoader.Entry<?>> entries = RegistryLoader.DYNAMIC_REGISTRIES.stream()
                .filter(e -> NEED.contains(e.key()))
                .toList();
            System.out.println("[古城搜索] 待加载 " + entries.size() + " 张注册表: " +
                entries.stream().map(e -> e.key().getValue().toString()).toList());
            DynamicRegistryManager.Immutable loaded = RegistryLoader.loadFromResource(
                new AncientCityJarResourceManager(jar), existing, entries);
            // 调试：各表元素数
            for (RegistryKey<?> k : NEED) {
                try {
                    Registry<?> reg = (Registry<?>) loaded.getOptional((RegistryKey) k).orElse(null);
                    System.out.println("[古城搜索] jar 加载后 " + k.getValue() + " -> " + (reg == null ? "MISSING" : "size=" + reg.size()));
                } catch (Throwable t) {
                    System.out.println("[古城搜索] jar 加载后 " + k.getValue() + " 查询异常: " + t);
                }
            }
            mergedDrm = new MergedDrm(base, loaded);
            System.out.println("[古城搜索] 注册表加载完成");
            return mergedDrm;
        } catch (Throwable t) {
            System.out.println("[古城搜索] 注册表加载失败: " + t);
            t.printStackTrace();
            return null;
        }
    }

    /** 把版本 jar 内古城结构模板 nbt 解压进 session generated 目录（StructureTemplateManager 读模板的路径）。
     *  注意：客户端 stm 的 getTemplatePath 拼接的是 generated/ns/structures/ 复数目录
     *  （与单人服服务端 data pack 的 structure/ 单数不同），解压目标必须用 structures/。 */
    public static void extractTemplates(ZipFile jar, Path generatedDir) {
        if (jar == null) return;
        int count = 0;
        Enumeration<? extends ZipEntry> entries = jar.entries();
        while (entries.hasMoreElements()) {
            ZipEntry e = entries.nextElement();
            String n = e.getName();
            if (!n.startsWith(STRUCTURE_PREFIX) || !n.endsWith(".nbt")) continue;
            try {
                // jar 内 data/minecraft/structure/ancient_city/xxx.nbt → generated/minecraft/structures/ancient_city/xxx.nbt
                String rel = n.substring("data/".length()); // minecraft/structure/ancient_city/...
                String fixed = "minecraft/structures/" + rel.substring("minecraft/structure/".length());
                Path target = generatedDir.resolve(fixed);
                Files.createDirectories(target.getParent());
                try (InputStream is = jar.getInputStream(e)) {
                    Files.copy(is, target, StandardCopyOption.REPLACE_EXISTING);
                }
                count++;
            } catch (Throwable t) {
                System.out.println("[古城搜索] 模板解压失败 " + n + ": " + t);
            }
        }
        System.out.println("[古城搜索] 已解压 " + count + " 个古城结构模板到 " + generatedDir + " (structures/)");
    }

    /** 供外部复用：打开版本 jar。 */
    public static ZipFile openJar(MinecraftClient mc) {
        if (jarCache != null) return jarCache;
        // 1) 首选：StructureTemplate 类的 codeSource（生产环境=版本客户端 jar）
        try {
            URL loc = StructureTemplate.class.getProtectionDomain().getCodeSource().getLocation();
            if (loc != null && "file".equals(loc.getProtocol())) {
                Path p = Paths.get(loc.toURI());
                if (p.getFileName().toString().endsWith(".jar") && Files.exists(p)) {
                    jarCache = new ZipFile(p.toFile());
                    System.out.println("[古城搜索] 定位版本 jar: " + p);
                    return jarCache;
                }
            }
        } catch (Throwable ignored) { }
        // 2) 兜底：扫描运行目录 versions/ 找含 1.21 的目录
        try {
            Path versions = mc.runDirectory.toPath().resolve("versions");
            if (Files.isDirectory(versions)) {
                try (Stream<Path> dirs = Files.list(versions)) {
                    for (Path dir : (Iterable<Path>) dirs::iterator) {
                        String name = dir.getFileName().toString();
                        if (name.contains("1.21")) {
                            Path jar = dir.resolve(name + ".jar");
                            if (Files.exists(jar)) {
                                jarCache = new ZipFile(jar.toFile());
                                System.out.println("[古城搜索] 定位版本 jar(兜底): " + jar);
                                return jarCache;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    // ================= 组合注册表 =================

    /** 组合：base（服务端同步）优先，loaded（jar 加载）补充。 */
    private record MergedDrm(DynamicRegistryManager base, DynamicRegistryManager loaded) implements DynamicRegistryManager {
        @Override
        public <E> Optional<Registry<E>> getOptional(RegistryKey<? extends Registry<? extends E>> key) {
            Optional<Registry<E>> r = base.getOptional(key);
            if (r.isPresent()) return r;
            return loaded.getOptional(key);
        }

        @Override
        public Stream<Entry<?>> streamAllRegistries() {
            List<Entry<?>> list = new ArrayList<>(base.streamAllRegistries().toList());
            loaded.streamAllRegistries().forEach(list::add);
            return list.stream();
        }
    }
}
