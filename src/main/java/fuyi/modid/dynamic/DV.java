package fuyi.modid.dynamic;

import fuyi.modid.gen.ImplRegistry;

import java.lang.reflect.Constructor;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 版本实现分发器（无第三方依赖版）。
 *
 * 构建脚本会根据目标 MC 版本，在 src/main/java/fuyi/modid/impl 下只保留「版本号 ≤ 目标版本」的
 * 最高一份实现，其余 exclude 掉，并生成 fuyi.modid.gen.ImplRegistry（接口 FQN -> 实现 FQN 映射）。
 * 本类在运行时按接口类查表、实例化并缓存单例。
 */
public final class DV {
    private static final Map<Class<?>, Object> BEAN_MAP = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public static <T> T of(Class<T> clazz) {
        Object cached = BEAN_MAP.get(clazz);
        if (cached != null) {
            return (T) cached;
        }
        String implFqn = ImplRegistry.REGISTRY.get(clazz.getName());
        if (implFqn == null) {
            throw new IllegalStateException("未注册版本实现: " + clazz.getName());
        }
        try {
            Class<?> implClass = Class.forName(implFqn);
            Constructor<?> ctor = implClass.getDeclaredConstructor();
            T bean = (T) ctor.newInstance();
            BEAN_MAP.put(clazz, bean);
            return bean;
        } catch (Exception e) {
            throw new RuntimeException("实例化版本实现失败: " + implFqn, e);
        }
    }

    private DV() { }
}
