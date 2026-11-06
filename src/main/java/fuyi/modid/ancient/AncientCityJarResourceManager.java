package fuyi.modid.ancient;

import net.minecraft.resource.InputSupplier;
import net.minecraft.resource.Resource;
import net.minecraft.resource.ResourceManager;
import net.minecraft.resource.ResourcePack;
import net.minecraft.resource.ResourcePackInfo;
import net.minecraft.resource.ResourcePackSource;
import net.minecraft.resource.ResourceType;
import net.minecraft.resource.metadata.ResourceMetadataSerializer;
import net.minecraft.util.Identifier;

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

/**
 * 从版本客户端 jar 直接读 data/ 数据的 ResourceManager（多人服客户端资源管理器不含数据包，
 * 但版本 jar 里 data/minecraft/... 完整存在——用它喂给 RegistryLoader 就能正规加载全部
 * worldgen 动态注册表，与单人服行为一致）。
 */
public class AncientCityJarResourceManager implements ResourceManager {

    /** 最小可用资源包（Resource.getKnownPackInfo() 会调 pack，不能传 null）。 */
    private static final ResourcePack MIN_PACK = new ResourcePack() {
        private final ResourcePackInfo info = new ResourcePackInfo(
            "fuyi-jar", net.minecraft.text.Text.literal("fuyi-jar"),
            ResourcePackSource.BUILTIN, Optional.empty());

        @Override public InputSupplier<InputStream> openRoot(String... path) { return null; }
        @Override public InputSupplier<InputStream> open(net.minecraft.resource.ResourceType type, Identifier id) { return null; }
        @Override public void findResources(net.minecraft.resource.ResourceType type, String namespace, String prefix, ResultConsumer consumer) { }
        @Override public Set<String> getNamespaces(net.minecraft.resource.ResourceType type) { return Set.of(); }
        @Override public <T> T parseMetadata(net.minecraft.resource.metadata.ResourceMetadataSerializer<T> serializer) { return null; }
        @Override public ResourcePackInfo getInfo() { return info; }
        @Override public void close() { }
    };

    private final ZipFile jar;

    public AncientCityJarResourceManager(ZipFile jar) {
        this.jar = jar;
    }

    @Override
    public Set<String> getAllNamespaces() {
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
    public List<Resource> getAllResources(Identifier id) {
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
    public Map<Identifier, Resource> findResources(String parentType, Predicate<Identifier> predicate) {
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
                id = Identifier.of(ns, path);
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
    public Map<Identifier, List<Resource>> findAllResources(String parentType, Predicate<Identifier> predicate) {
        Map<Identifier, List<Resource>> out = new HashMap<>();
        findResources(parentType, predicate).forEach((k, v) -> out.put(k, List.of(v)));
        return out;
    }

    @Override
    public Stream<ResourcePack> streamResourcePacks() {
        return Stream.of();
    }

    @Override
    public Optional<Resource> getResource(Identifier id) {
        List<Resource> list = getAllResources(id);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    private InputSupplier<InputStream> supplier(ZipEntry ze) {
        return () -> {
            try {
                return jar.getInputStream(ze);
            } catch (Exception e) {
                throw new java.io.IOException("jar read failed: " + ze.getName(), e);
            }
        };
    }
}
