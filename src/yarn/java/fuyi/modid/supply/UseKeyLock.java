package fuyi.modid.supply;

import net.minecraft.client.MinecraftClient;

/**
 * 全局「使用物品键（useKey）」所有权锁 —— ★2.6.172。
 *
 * <p><b>为什么需要</b>：原版 {@code MinecraftClient.handleInputEvents()} 里有一句铁律
 * ——「useKey 没按住 → 立刻 {@code interactionManager.stopUsingItem(player)}」。
 * 而本插件里有四个模块各自直接写这个全局键：</p>
 * <ul>
 *   <li>{@code AutoEat}（彗星自带，进食时按住；它只写 true）；</li>
 *   <li>{@code AutoDrink}（喝不祥之瓶：起手 true、收尾 <b>false</b>）；</li>
 *   <li>{@code AutoVaultRunner}（喝不祥之瓶，同上）；</li>
 *   <li>{@code AutoDefense}（举盾：按住 true、收盾时还原成<b>记下来的旧值</b>）。</li>
 * </ul>
 * <p>原来的写法都是「谁收尾谁直接 {@code setPressed(false)}」。只要那一刻彗星的自动吃正吃到一半，
 * 这一发 false 就会让原版立刻发 {@code stopUsingItem} —— 进食 32 tick 计时归零，AutoEat 下一 tick
 * 又 {@code rightClick()} 重新起吃，表现为「一直嚼、永远不咽」。日志现场（2026-10-27 16:47）
 * 就是「★正在进食」和 `[换槽] 换胸甲` 同一秒出现。</p>
 *
 * <p><b>语义</b>：引用计数 + 保存/还原。第一个持有者记下当时的按键状态并按住；</p>
 * <ul>
 *   <li>还有别人持有时，任何一次释放都<b>不会</b>把键放掉（不打断别人）；</li>
 *   <li>最后一个释放者才把它还原成「第一个持有者接管前」的状态
 *       （如果那时 AutoEat 已经按着，就还原成按着，不会打断它）。</li>
 * </ul>
 *
 * <p>注意：彗星自己的 {@code AutoEat} 不经过本锁（不能改别人的 jar），但它的写法只有
 * 「进食时 setPressed(true) / 吃完 setPressed(false)」，所以只要本插件不再乱放键，
 * 两边就不会互相打断；AutoEat 吃完放键是它自己的正常收尾。</p>
 */
public final class UseKeyLock {
    private UseKeyLock() { }

    /** 持有者集合（用身份比较：同一个模块实例/同一个静态 key 对象才算同一个持有者）。 */
    private static final java.util.IdentityHashMap<Object, Boolean> OWNERS = new java.util.IdentityHashMap<>();

    /** 第一个持有者接管前 useKey 的真实状态（全部释放后还原成它）。 */
    private static boolean savedPressed = false;

    /** 当前是否真的把键接管住了（false = 拿不到客户端/玩家，什么都没做）。 */
    private static boolean engaged = false;

    /**
     * 申请按住「使用物品键」。可重入（同一 owner 多次调用只算一次）。
     *
     * @param owner 持有者标识（通常传模块实例 {@code this}，静态场景传一个固定对象）
     * @return true = 现在键是按住状态（本次或别人早就在按）
     */
    public static synchronized boolean acquire(Object owner) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (owner == null || mc == null || mc.options == null || mc.options.useKey == null) {
            return false;
        }
        if (OWNERS.isEmpty()) {
            // 第一个持有者：记下真实状态（可能 AutoEat 已经按着 = true）
            savedPressed = mc.options.useKey.isPressed();
            engaged = true;
        }
        OWNERS.put(owner, Boolean.TRUE);
        mc.options.useKey.setPressed(true);
        return true;
    }

    /** 释放「使用物品键」。只有最后一个持有者释放时才真正还原。 */
    public static synchronized void release(Object owner) {
        if (owner == null) return;
        if (OWNERS.remove(owner) == null) return;   // 本来就没持有 → 什么都不做（绝不误放别人的键）
        if (!OWNERS.isEmpty()) return;              // 还有别人在用 → 保持按住
        MinecraftClient mc = MinecraftClient.getInstance();
        if (engaged && mc != null && mc.options != null && mc.options.useKey != null) {
            // ★2.6.176：不能再无脑还原 savedPressed。若接管时 AutoEat 正在吃（savedPressed=true），
            //   它中途吃完会自己 setPressed(false)；我们最后一个释放时又把 true 还原回去，
            //   原版就会一直发“使用食物”的包（用户现场：“放下食物之后还一直发食物的包，卡住”）。
            //   只在 AutoEat 确实还在 eating，或按键此刻仍被外部按着时，才保持 true。
            boolean current = mc.options.useKey.isPressed();
            boolean autoEatEating = autoEatEating();
            mc.options.useKey.setPressed(autoEatEating || (savedPressed && current));
        }
        engaged = false;
        savedPressed = false;
    }

    /** 该 owner 当前是否持有。 */
    public static synchronized boolean heldBy(Object owner) {
        return owner != null && OWNERS.containsKey(owner);
    }

    /** 是否有任何持有者。 */
    public static synchronized boolean anyHeld() {
        return !OWNERS.isEmpty();
    }

    /** 强制全部释放（断线/关模块/异常兜底用）。 */
    public static synchronized void releaseAll() {
        if (OWNERS.isEmpty()) {
            engaged = false;
            return;
        }
        OWNERS.clear();
        MinecraftClient mc = MinecraftClient.getInstance();
        if (engaged && mc != null && mc.options != null && mc.options.useKey != null) {
            // 强制释放只保留 AutoEat 自己正在吃的那一份，绝不把 savedPressed=true 再还原回去。
            mc.options.useKey.setPressed(autoEatEating());
        }
        engaged = false;
        savedPressed = false;
    }

    /** ★2.6.176：彗星 AutoEat 是否真的在进食（它不经过本锁，只能读它的公开 eating 字段）。 */
    private static boolean autoEatEating() {
        try {
            meteordevelopment.meteorclient.systems.modules.player.AutoEat eat =
                meteordevelopment.meteorclient.systems.modules.Modules.get()
                    .get(meteordevelopment.meteorclient.systems.modules.player.AutoEat.class);
            return eat != null && eat.isActive() && eat.eating;
        } catch (Throwable t) {
            return false;
        }
    }
}
