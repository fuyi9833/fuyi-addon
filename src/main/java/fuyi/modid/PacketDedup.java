package fuyi.modid;

/**
 * 发包去重：跟踪「上次实际发给服务器」的选中槽与朝向，避免重复发包触发 Grim 的
 * {@code BadPacketsA}(duplicate_slot) / {@code AimDuplicateLook} / {@code AimModulo360}。
 *
 * <p>为什么需要：本插件的多个交互路径（开宝库、放置末影箱、挖蜡烛、攻击）会反复调用
 * {@code UpdateSelectedSlotC2SPacket} / 旋转包，若连续两次发送相同值，Grim 直接判违规。
 * 此处统一把关——值没变就不发。</p>
 *
 * <p>注意：这是「客户端→服务器」的去重，与服务端当前状态无关；只要本次要发的值跟上一次发出的一致，
 * 就跳过（上一次已经让服务器处于该状态）。跨模块共享同一份缓存（supply 与开宝库复用）。</p>
 */
public final class PacketDedup {
    private PacketDedup() { }

    private static int lastSlot = -999;
    private static float lastYaw = Float.NaN;
    private static float lastPitch = Float.NaN;
    private static boolean forceNextLook = false;

    /** 选中槽是否相对上次发送发生变化；调用方仅在返回 true 时才发 {@code UpdateSelectedSlotC2SPacket}。 */
    public static boolean slotChanged(int slot) {
        if (slot == lastSlot) {
            return false;
        }
        lastSlot = slot;
        return true;
    }

    /**
     * 强制下一次 {@link #lookChanged} 返回 true（绕过相同值去重）。
     * AIM 阶段需「多发几次抗丢包」让服务器稳定应用该朝向，但朝向值不变会被去重只发一次；
     * 调用方在 AIM 每 tick 发旋转包前调本方法，确保每次都真正发（见 ContainerAccess.doAim）。
     */
    public static void forceLook() {
        forceNextLook = true;
    }

    /** 朝向是否相对上次发送发生变化；调用方仅在返回 true 时才发旋转包。 */
    public static boolean lookChanged(float yaw, float pitch) {
        if (forceNextLook) {
            forceNextLook = false;
            lastYaw = yaw;
            lastPitch = pitch;
            return true;
        }
        if (yaw == lastYaw && pitch == lastPitch) {
            return false;
        }
        lastYaw = yaw;
        lastPitch = pitch;
        return true;
    }

    /** 开始新一轮交互前调用，清空缓存（避免上一轮残留值影响本轮首包）。 */
    public static void reset() {
        lastSlot = -999;
        lastYaw = Float.NaN;
        lastPitch = Float.NaN;
    }
}
