package fuyi.modid.ancient;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

/**
 * 从版本客户端 jar 直接读 data/ 数据的 ResourceManager（多人服客户端资源管理器不含数据包，
 * 但版本 jar 里 data/minecraft/... 完整存在——用它喂给 RegistryLoader 就能正规加载全部
 * worldgen 动态注册表，与单人服行为一致）。
 */
public class AncientCityJarResourceManager implements ResourceManager {

    /** 最小可用资源包（Resource.getKnownPackInfo() 会调 pack，不能传 null）。 */
    private static final PackResources MIN_PACK = new PackResources() {
        private final PackLocationInfo info = new PackLocationInfo(
            "fuyi-jar", net.minecraft.network.chat.Component.literal("fuyi-jar"),
            PackSource.BUILT_IN, Optional.empty());

        @Override public IoSupplier<InputStream> getRootResource(String... path) { return null; }
        @Override public IoSupplier<InputStream> getResource(net.minecraft.server.packs.PackType type, Identifier id) { return null; }
        @Override public void listResources(net.minecraft.server.packs.PackType type, String namespace, String prefix, ResourceOutput consumer) { }
        @Override public Set<String> getNamespaces(net.minecraft.server.packs.PackType type) { return Set.of(); }
        @Override public <T> T getMetadataSection(net.minecraft.server.packs.metadata.MetadataSectionType<T> serializer) { return null; }
        @Override public PackLocationInfo location() { return info; }
        @Override public void close() { }
    };

    private final ZipFile jar;

    public AncientCityJarResourceManager(ZipFile jar) {
        this.jar = jar;
    }

    @Override
    public Set<String> getNamespaces() {
        Set<String> ns = new HashSet<>();
        Enumeration<? extends ZipEntry> e = jar.entries();
        while (e.hasMoreElements()) {
            String n = e.nextElement().getName();
            if (n.startsWith("data/")) {
                int idx = n.indexOf('/', 5);
                if (idx > 5) ns.add(n.substring(5, idx));
            }
        }
        return ns;
    }

    @Override
    public List<Resource> getResourceStack(Identifier id) {
        String entry = "data/" + id.getNamespace() + "/" + id.getPath();
        try {
            ZipEntry ze = jar.getEntry(entry);
            if (ze == null) return List.of();
            return List.of(new Resource(MIN_PACK, supplier(ze)));
        } catch (Throwable t) {
            return List.of();
        }
    }

    @Override
    public Map<Identifier, Resource> listResources(String parentType, Predicate<Identifier> predicate) {
        Map<Identifier, Resource> out = new HashMap<>();
        Enumeration<? extends ZipEntry> e = jar.entries();
        while (e.hasMoreElements()) {
            String name = e.nextElement().getName();
            if (!name.startsWith("data/")) continue;
            int idx = name.indexOf('/', 5);
            if (idx <= 5) continue;
            String ns = name.substring(5, idx);
            String path = name.substring(idx + 1);
            if (!path.startsWith(parentType + "/")) continue;
            Identifier id;
            try {
                id = Identifier.fromNamespaceAndPath(ns, path);
            } catch (Throwable t) {
                continue;
            }
            if (!predicate.test(id)) continue;
            ZipEntry ze = jar.getEntry(name);
            if (ze != null) out.put(id, new Resource(MIN_PACK, supplier(ze)));
        }
        return out;
    }

    @Override
    public Map<Identifier, List<Resource>> listResourceStacks(String parentType, Predicate<Identifier> predicate) {
        Map<Identifier, List<Resource>> out = new HashMap<>();
        listResources(parentType, predicate).forEach((k, v) -> out.put(k, List.of(v)));
        return out;
    }

    @Override
    public Stream<PackResources> listPacks() {
        return Stream.of();
    }

    @Override
    public Optional<Resource> getResource(Identifier id) {
        List<Resource> list = getResourceStack(id);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    private IoSupplier<InputStream> supplier(ZipEntry ze) {
        return () -> {
            try {
                return jar.getInputStream(ze);
            } catch (Exception e) {
                throw new java.io.IOException("jar read failed: " + ze.getName(), e);
            }
        };
    }
}
