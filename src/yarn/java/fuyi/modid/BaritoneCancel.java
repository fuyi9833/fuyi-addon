package fuyi.modid;

import baritone.api.IBaritone;

import java.lang.reflect.Method;

/**
 * 反射式停止 Baritone 寻路。
 *
 * <p>原因：本模组以 compileOnly 方式引用 {@code baritone-api-stub-1.15.0.jar} 编译，
 * 但该 stub 把 {@code IPathingBehavior.cancelEverything()} 错声明为返回 {@code void}，
 * 而运行时真实 Baritone 1.15.0 的该方法返回 {@code boolean}（真实描述符为 {@code ()Z}）。
 * 编译出的调用按 {@code ()V} 查找，运行时找不到匹配的 {@code ()V} 方法，抛
 * {@code NoSuchMethodError} 导致客户端崩溃。</p>
 *
 * <p>反射按「方法名 + 参数类型」查找，忽略返回类型差异，因此能在运行时命中真实的
 * {@code boolean cancelEverything()}。同时兼容其它版本里可能存在的
 * {@code forceCancel} / {@code cancelCurrentGoal} / {@code cancel} 等停止方法。</p>
 */
public final class BaritoneCancel {
    private static final String[] CANDIDATES = {"cancelEverything", "forceCancel", "cancelCurrentGoal", "cancel"};
    private static volatile Method cached;

    private BaritoneCancel() {
    }

    public static void pathing(IBaritone baritone) {
        if (baritone == null) {
            return;
        }
        Object pb;
        try {
            pb = baritone.getPathingBehavior();
        } catch (Throwable t) {
            return;
        }
        if (pb == null) {
            return;
        }

        // 命中缓存：直接调用真实方法
        Method m = cached;
        if (m != null) {
            try {
                m.invoke(pb);
                return;
            } catch (Throwable t) {
                cached = null; // 缓存失效，重新探测
            }
        }

        // 在真实实现类（及其父类）上探测可用的停止方法
        Class<?> c = pb.getClass();
        for (String name : CANDIDATES) {
            try {
                Method found = c.getMethod(name);
                found.setAccessible(true);
                found.invoke(pb);
                cached = found;
                return;
            } catch (NoSuchMethodException ignore) {
                // 尝试下一个候选名
            } catch (Throwable t) {
                System.out.println("[fuyi-mod] BaritoneCancel: invoke " + name + " failed: " + t);
                return;
            }
        }
        System.out.println("[fuyi-mod] BaritoneCancel: no stop method found on " + c.getName());
    }
}
