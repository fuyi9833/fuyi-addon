package fuyi.modid.supply;

import fuyi.modid.FoodDetector;
import fuyi.modid.dynamic.DV;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import fuyi.modid.McApi;

/**
 * Slot-index helpers shared by {@link SupplyPack} and {@link ContainerAccess}.
 *
 * Minecraft's {@code ScreenHandler} slot numbering does NOT match
 * {@code PlayerInventory} slot numbering, so any {@code clickSlot} call must
 * translate through {@link #screenSlot(int)}.
 */
public final class SlotUtil {
    private SlotUtil() { }

    /**
     * Map a PlayerInventory slot index to the matching PlayerScreenHandler slot
     * index that {@code clickSlot} expects:
     *   hotbar 0-8        -> 36-44
     *   main   9-35       -> 9-35 (1:1)
     *   armor  36-39      -> 5-8 (feet,legs,chest,head)
     *   offhand 40        -> 45
     */
    public static int screenSlot(int invSlot) {
        if (invSlot <= 8) {
            return 36 + invSlot;            // 快捷栏 0-8   -> 屏幕槽 36-44
        } else if (invSlot <= 35) {
            return invSlot;                 // 主背包 9-35  -> 屏幕槽 9-35（1:1）
        } else if (invSlot <= 39) {
            return 44 - invSlot;            // 护甲 36-39   -> 屏幕槽 8-5（脚/腿/胸/头），与 PlayerScreenHandler 一致
        } else {
            return 45;                      // 副手 40      -> 屏幕槽 45
        }
    }

    // ========================================================================
    // ★2.6.172：界面 / 容器状态守卫
    //
    // 现场（2026-10-27 16:41，latest.log）：
    //   「Ignoring click in mismatching container. Click in 0, player has 28.」×52
    //   → 客户端手里还挂着一个容器（syncId 28），插件把点击发给玩家背包（syncId 0），
    //     原版 ClientPlayerInteractionManager.clickSlot 直接把整包点击**丢掉**。
    //   后果：所有「换手」动作在代码里算成功、物品其实没动 —— 拿着镐/盔甲去挖该用斧/铲的方块，
    //   破坏包一直发、方块一直不掉（AncientCityFly 2.6.90 注释记的就是这个病）。
    //   另一个来源：FireworkUse 收尾只发 CloseHandledScreenC2SPacket，没有复位
    //   currentScreenHandler ⇒ 客户端此后一直停在那个容器上（幽灵容器）。
    // 这里统一收口：先「修界面」，再决定能不能点。
    // ========================================================================

    /** 客户端当前挂的界面不是玩家背包（幽灵容器 / 别人开的界面 / 没关干净的容器）。 */
    public static boolean foreignScreen(LocalPlayer p) {
        return p != null && p.containerMenu != null && p.containerMenu != p.inventoryMenu;
    }

    /**
     * 把「不是玩家背包」的界面正确关掉：{@code closeHandledScreen()} 会发关闭包**并复位
     * currentScreenHandler**，再 {@code setScreen(null)} 关掉 GUI。
     *
     * <p>只发 {@code CloseHandledScreenC2SPacket} 是不够的（ContainerAccess:706 的老注释已经写过），
     * 客户端会一直停在那个 handler 上 → 之后所有点击被丢。</p>
     *
     * @return true = 这次确实修过（原来有幽灵容器 / 有 GUI 开着）
     */
    public static boolean recoverForeignScreen(Minecraft client) {
        if (client == null || client.player == null) {
            return false;
        }
        boolean fixed = false;
        if (foreignScreen(client.player)) {
            try {
                client.player.closeContainer();
                fixed = true;
            } catch (Throwable ignored) {
            }
        }
        if (client.screen != null) {
            try {
                client.setScreen(null);
                fixed = true;
            } catch (Throwable ignored) {
            }
        }
        return fixed;
    }

    /** 有任何 GUI 开着（背包/容器/暂停菜单）。自动动主手之前应判它。 */
    public static boolean screenOpen(Minecraft client) {
        return client != null && client.screen != null;
    }

    /**
     * 「点击前提」：只处理**幽灵容器**（currentScreenHandler 不是玩家背包）。
     *
     * <p>注意：这里**不**强行关玩家的 GUI（背包/暂停菜单）—— 玩家自己开着的界面里点击（syncId 0）
     * 是合法的，强行关掉只会打断玩家。只有在客户端挂着别的容器 handler（幽灵容器，点击会被整包
     * 丢弃）时才 closeHandledScreen() 把它复位。</p>
     *
     * @return true = 现在发出的 clickSlot 会被客户端真正执行（不会被静默丢弃）
     */
        /** ★2.6.236：光标残留不再"拒绝"，而是**把光标上的物品放回背包**（能合并就合并，否则放空格）。
         *  一次只点一下，未生效就下一拍继续 —— 结果只有两种：光标清空（放行）或背包确实无处可放（拒绝）。 */
        private static boolean clearCursor(Minecraft client, LocalPlayer p) {
            var h = p.inventoryMenu;
            if (h.getCarried().isEmpty()) return true;
            if (client.gameMode == null) return false;
            ItemStack cur = h.getCarried();
            for (int s = 9; s <= 44; s++) {
                ItemStack st = h.getSlot(s).getItem();
                if (!st.isEmpty() && ItemStack.isSameItemSameComponents(st, cur) && st.getCount() < st.getMaxStackSize()) {
                    client.gameMode.handleContainerInput(h.containerId, s, 0, ContainerInput.PICKUP, p);
                    return h.getCarried().isEmpty();
                }
            }
            for (int s = 9; s <= 44; s++) {
                if (h.getSlot(s).getItem().isEmpty()) {
                    client.gameMode.handleContainerInput(h.containerId, s, 0, ContainerInput.PICKUP, p);
                    return h.getCarried().isEmpty();
                }
            }
            return false;
        }

    public static boolean clicksReady(Minecraft client, LocalPlayer p) {
        if (client == null || p == null) {
            return false;
        }
        // ★2.6.221（换手问题②：光标残留）：手上还捏着东西就点格子 = 换手结果错位（日志「光标」42 条）。
        //   这里统一在唯一入口处拦：光标不空就先不放行，等这一下同步完成（调用方下一拍自然重试）。
        if (!clearCursor(client, p)) {
            return false;
        }
        if (!foreignScreen(p)) {
            return true;
        }
        try {
            p.closeContainer();   // 发包 + 把 currentScreenHandler 复位回 playerScreenHandler
        } catch (Throwable ignored) {
        }
        return !foreignScreen(p);
    }


    /** Swap `item` from a backpack slot into the MAIN hand. True if the swap was issued (item is in the inventory). */
    public static boolean ensureHolding(Minecraft client, LocalPlayer p, Item item) {
        if (p.getMainHandItem().is(item)) {
            return true;
        }
        if (!clicksReady(client, p)) {
            return false;   // ★2.6.172：幽灵容器/别人的界面开着 → 点击会被客户端整包丢弃，先修界面
        }
        int sel = DV.of(McApi.class).getSelectedSlot(p.getInventory());
        // 物品已在快捷栏某槽：直接选中该槽即可（无需 SWAP），最稳妥。
        for (int h = 0; h <= 8; h++) {
            if (p.getInventory().getItem(h).is(item)) {
                if (h != sel) {
                    // 关键：setSelectedSlot 会触发服务端 UpdateSelectedSlotC2SPacket（选槽包）。
                    // Grim 的 packet-order 检查要求「选槽/动作包」前必须有 PlayerMove 包打头，否则判
                    // invalid_order（选槽包顺序非法 Post）→ 反复 setback 拉回玩家 → 男中音挖掘/寻路被
                    // 持续打断、表现为长时间卡死。故切槽前先发一个 Full 移动包（与当前状态一致，不会触发
                    // simulation）。这是修复「男中音卡住」的统一收口点（supply / 开宝库 / 清怪还原复用）。
                    if (p != null) {
                        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(),
                                p.getYRot(), p.getXRot(), p.onGround());
                    }
                    DV.of(McApi.class).setSelectedSlot(p.getInventory(), h);
                }
                return true;
            }
        }
        // 物品在主背包：与选中快捷栏槽 SWAP，换到主手。
        for (int i = 9; i < p.getInventory().getContainerSize(); i++) {
            if (p.getInventory().getItem(i).is(item)) {
                // SWAP 的 button 必须是快捷栏下标 0-8（= sel，当前选中槽），不是屏幕槽位。
                client.gameMode.handleContainerInput(p.inventoryMenu.containerId,
                        screenSlot(i), sel, ContainerInput.SWAP, p);
                // 关键：SWAP 是网络事务，客户端背包需等服务端确认（或屏幕同步）才更新；
                // 旧逻辑在 SWAP 后立刻读 getMainHandItem().is(item)，瞬间读到的仍是旧值 → 误报
                // "无法手持容器物品" 并中止补给。这里改为直接返回 true（本地已确认该物品在背包 i 槽，
                // SWAP 必把它换到选中槽；即便有网络延迟，下一 tick 主手即持该物品），由调用方下一 tick 复核。
                return true;
            }
        }
        return false; // 背包里确实没有该物品
    }

    /**
     * 精确把指定背包槽的物品换到主手（背包里有多个同类物品时不会换错）。
     *
     * <p>★2.6.99：取盒流程刚把某一盒放进背包的某个槽，SH 阶段必须放**这一盒**；
     * 旧 {@link #ensureHolding} 只按物品类型找第一个，会把背包里别的潜影盒拿去放。
     * 仅在没有容器屏幕时调用（SWAP 用 playerScreenHandler）。
     */
    public static boolean ensureHoldingExact(Minecraft client, LocalPlayer p, int invSlot) {
        if (p == null || invSlot < 0 || invSlot >= p.getInventory().getContainerSize()) {
            return false;
        }
        ItemStack stack = p.getInventory().getItem(invSlot);
        if (stack.isEmpty() || client.gameMode == null) {
            return false;
        }
        if (!clicksReady(client, p)) {
            return false;   // ★2.6.172：幽灵容器开着时点击会被丢，先修界面
        }
        int sel = DV.of(McApi.class).getSelectedSlot(p.getInventory());
        if (sel == invSlot) {
            return p.getMainHandItem() == stack;
        }
        if (invSlot <= 8) {
            DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(),
                    p.getYRot(), p.getXRot(), p.onGround());
            DV.of(McApi.class).setSelectedSlot(p.getInventory(), invSlot);
            return true;
        }
        client.gameMode.handleContainerInput(p.inventoryMenu.containerId,
                screenSlot(invSlot), sel, ContainerInput.SWAP, p);
        return true;
    }

    /** Swap `item` from a backpack slot into the OFF hand (screen slot 45). */
    public static boolean ensureOffHand(Minecraft client, LocalPlayer p, Item item) {
        if (p.getOffhandItem().is(item)) {
            return true;
        }
        if (!clicksReady(client, p)) {
            return false;   // ★2.6.172：幽灵容器开着时点击会被丢
        }
        // 先把物品换到主手（选中的快捷栏槽），再与主手槽交换到副手
        if (!ensureHolding(client, p, item)) {
            return false;
        }
        int sel = DV.of(McApi.class).getSelectedSlot(p.getInventory());
        client.gameMode.handleContainerInput(p.inventoryMenu.containerId,
                45, sel, ContainerInput.SWAP, p);
        return p.getOffhandItem().is(item);
    }

    /**
     * 把背包某槽物品直接换进副手（屏幕槽 45），与 {@link #ensureOffHand} 按物品类型不同：
     * 本方法按「槽位」精确交换（避免背包里有多个同类物品时换错）。
     * 仅当 playerScreenHandler 为当前屏幕（无容器开屏）时操作。
     */
    public static void swapToOffhand(Minecraft client, LocalPlayer p, int invSlot) {
        if (!clicksReady(client, p)) {
            return; // ★2.6.172：幽灵容器开着 → 先修界面，本次不操作
        }
        int srcScreen = screenSlot(invSlot);
        if (invSlot <= 8) {
            // 快捷栏源：SWAP（button = 快捷栏下标 0-8）
            client.gameMode.handleContainerInput(p.inventoryMenu.containerId,
                    45, invSlot, ContainerInput.SWAP, p);
        } else {
            // ★2.6.23 项4（用户原话："打开背包发现胸甲/鞘翅在光标上"）：**一个原子包**搞定。
            //   原来是同 tick 连发三个 PICKUP（拿起源 → 放入副手 → 把旧副手物放回源槽）——
            //   服务端按屏幕 revision 校验，客户端在收到同步前 revision 没变 ⇒ 后两下会被拒/错位
            //   ⇒ 物品滞留光标。这与 ElytraFlight.java ★2.3.128-A 记的是**同一个病**，
            //   那边（换装三步）早就改成每 tick 一步了，这边一直没改。
            //   1.21 的 SlotActionType.SWAP：slot = 源槽、button = 40（SWAP_OFFHAND）
            //   ⇒ 源槽 ↔ 副手，**单包原子、不经过光标**（见 SlotUtil.screenSlot:33 offhand→45）。
            if (invSlot == 40) {
                return; // 源本来就是副手 → 无事可做（SWAP(45,40) 也没意义）
            }
            client.gameMode.handleContainerInput(p.inventoryMenu.containerId,
                    srcScreen, 40, ContainerInput.SWAP, p);
        }
    }

    /**
     * 玩家是否正在「进食 / 喝药 / 用掉一件消耗品」——此时切换手持物会打断它，必须等它完成再切。
     *
     * <p>★ 2026-09-23（用户报「下挖会和自动喝药抢物品」）：旧实现只认「食物」和「PotionItem」，
     * 而「自动喝药」喝的是**不祥之瓶**（1.21 里它不是 PotionItem）⇒ 这里恒返回 false ⇒
     * 下挖阶段以为没人正在用物品，继续 {@code equipBestTool → ensurePickaxeSlot1} 把镐换进 1 号槽并选中，
     * 和喝药抢同一个选中槽。现在判据改为：**只要玩家正在使用物品（isUsingItem）就让位**。</p>
     */
    public static boolean isEating(LocalPlayer p) {
        if (!p.isUsingItem()) return false;
        ItemStack active = p.getUseItem();
        if (DV.of(FoodDetector.class).isFood(active)) return true;
        if (active.getItem() instanceof net.minecraft.world.item.PotionItem) return true;
        if (active.is(net.minecraft.world.item.Items.OMINOUS_BOTTLE)) return true; // 不祥之瓶（自动喝药）
        // ★ 兜底：任何「正在被使用」的物品都算——宁可让挖掘多等，也不打断玩家/AutoDrink 的用物品动作
        //   （旧实现漏掉不祥之瓶，就是这个兜底要防的情形）。
        return !active.isEmpty();
    }

    /**
     * 确保【镐锁定在快捷栏 1 号（inventory index 0）】并切到它：
     *  - 优先精准采集镐（末影箱回收必须用精准采集破坏，否则不掉落本体）；没有精准采集镐时退而求其次用任意镐；
     *  - 若 1 号已是镐 → 直接选中（若世界另有精准采集镐而 1 号不是，则换成精准采集镐）；
     *  - 否则把背包里的镐换到 1 号（先选中 1 号，再与镐所在槽 SWAP），并选中 1 号。
     * 挖掘回收（ContainerAccess.doBreak）前调用本方法，可保证 Baritone 能从快捷栏选中镐；
     * 否则镐在背包（不在快捷栏）时 Baritone 无法选用 → 末影箱收不回（用户反馈的根因）。
     * 进食中：不切换，等进食完成。
     */
    public static boolean ensurePickaxeSlot1(Minecraft client, LocalPlayer p) {
        if (p == null) return false;
        if (isEating(p)) return p.getMainHandItem().is(ItemTags.PICKAXES);
        Inventory inv = p.getInventory();
        int best = bestPickaxeSlot(client, p);
        if (best < 0) {
            return false; // 背包里没有任何镐
        }
        if (best == 0) {
            if (DV.of(McApi.class).getSelectedSlot(inv) != 0) {
                // 切槽前先发 PlayerMove（见 ensureHolding 同款说明）：保证触发的选槽包前有移动包打头，
                // 避免 Grim invalid_order 反复 setback 打断男中音挖掘。
                if (p != null) {
                    DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(),
                            p.getYRot(), p.getXRot(), p.onGround());
                }
                DV.of(McApi.class).setSelectedSlot(inv, 0);
            }
            return true;
        }
        // 把 best 槽的镐换到 1 号：先选中 1 号，再与 best 槽做 SWAP（按钮=选中栏下标 0）。
        int sel = DV.of(McApi.class).getSelectedSlot(inv);
        if (sel != 0) {
            if (p != null) {
                DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(),
                        p.getYRot(), p.getXRot(), p.onGround());
            }
            DV.of(McApi.class).setSelectedSlot(inv, 0);
            sel = 0;
        }
        if (!clicksReady(client, p)) {   // ★2.6.172：幽灵容器开着 → SWAP 会被整包丢弃
            return false;
        }
        client.gameMode.handleContainerInput(p.inventoryMenu.containerId,
                screenSlot(best), sel, ContainerInput.SWAP, p);
        return true;
    }

    /** 同 ensurePickaxeSlot1，但选「铲」到 1 号（泥土/沙砾/沙用铲比镐快得多）。 */
    public static boolean ensureShovelSlot1(Minecraft client, LocalPlayer p) {
        if (p == null) return false;
        if (isEating(p)) return p.getMainHandItem().is(ItemTags.SHOVELS);
        Inventory inv = p.getInventory();
        int best = bestShovelSlot(client, p);
        if (best < 0) {
            return false; // 背包里没有任何铲
        }
        if (best == 0) {
            if (DV.of(McApi.class).getSelectedSlot(inv) != 0) {
                if (p != null) {
                    DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(),
                            p.getYRot(), p.getXRot(), p.onGround());
                }
                DV.of(McApi.class).setSelectedSlot(inv, 0);
            }
            return true;
        }
        int sel = DV.of(McApi.class).getSelectedSlot(inv);
        if (sel != 0) {
            if (p != null) {
                DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(),
                        p.getYRot(), p.getXRot(), p.onGround());
            }
            DV.of(McApi.class).setSelectedSlot(inv, 0);
            sel = 0;
        }
        if (!clicksReady(client, p)) {   // ★2.6.172：幽灵容器开着 → SWAP 会被整包丢弃
            return false;
        }
        client.gameMode.handleContainerInput(p.inventoryMenu.containerId,
                screenSlot(best), sel, ContainerInput.SWAP, p);
        return true;
    }

    /** 选一把「铲」的背包槽位；-1 表示没有任何铲。 */
    private static int bestShovelSlot(Minecraft client, LocalPlayer p) {
        Inventory inv = p.getInventory();
        int any = -1;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(ItemTags.SHOVELS)) {
                if (any < 0) any = i;
            }
        }
        return any;
    }

    /** 选一把「最佳镐」的背包槽位：优先精准采集镐，否则任意镐；-1 表示没有任何镐。 */
    private static int bestPickaxeSlot(Minecraft client, LocalPlayer p) {
        Inventory inv = p.getInventory();
        int silk = -1, any = -1;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(ItemTags.PICKAXES)) {
                if (any < 0) any = i;
                if (silk < 0 && hasSilkTouch(client, s)) silk = i;
            }
        }
        return silk >= 0 ? silk : any;
    }

    /** 该镐是否有精准采集附魔（读不到附魔注册表时安全返回 false）。 */
    private static boolean hasSilkTouch(Minecraft client, ItemStack s) {
        try {
            Holder<Enchantment> silk = DV.of(McApi.class).getSilkTouch(client.level.registryAccess());
            return EnchantmentHelper.getItemEnchantmentLevel(silk, s) > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    // ========================================================================
    // ★2.3.42 新增（**只新增方法，上面既有方法一字未改、行为完全不变**）
    //
    // 背景（用户 2026-09-27 实测上报）：自动补给时「镐子被换到背包里」。代码事实：既有
    // {@link #ensureHolding} 是把物品 SWAP 到**当前选中槽**的（`sel`）；只要那一刻选中槽还是
    // 快捷栏第 1 格（inventory index 0），第 1 格里的镐子就会被顶进那个物品原来的背包槽里。
    // 用户要求：① 第 1 格是镐位、补给期间绝不许被顶掉/换走；② 补给要用/要放的东西一律换到
    // 「除第 1 格以外」的格子。下面两个方法只做「避开第 1 格」这一件事：
    //   - {@link #workHotbarSlotNot0}：挑一个永远不是 0 的「补给工作槽」；
    //   - {@link #selectWorkSlotNot0}：保证当前选中槽不是第 1 格（是就切走）。
    // 其余模块（自动宝库/密室清图/测试补给）继续用老方法，互不影响。
    // ========================================================================

    /**
     * 挑一个**永远不是第 1 格**的「补给工作槽」（快捷栏下标 1~8）：优先空槽（换进去不会顶掉任何东西），
     * 其次当前选中槽（若已在 1~8），都没有就退回 1 号下标。绝不返回 0。
     */
    public static int workHotbarSlotNot0(LocalPlayer p) {
        if (p == null) {
            return 1;
        }
        Inventory inv = p.getInventory();
        for (int i = 1; i <= 8; i++) {
            if (inv.getItem(i).isEmpty()) {
                return i;   // 空槽最稳：换手/换入都不会把别的东西挤到背包里
            }
        }
        int sel = DV.of(McApi.class).getSelectedSlot(inv);
        if (sel >= 1 && sel <= 8) {
            return sel;
        }
        return 1;
    }

    /**
     * ★2.3.42：保证「当前选中槽」不是快捷栏第 1 格（index 0）。选中的是第 1 格时，改用
     * {@link #workHotbarSlotNot0} 选出的 1~8 槽；切换前先补发一个 PlayerMove 包，理由与
     * {@link #ensureHolding} 里的同款注释一致（Grim 要求选槽包前有移动包打头）。
     *
     * <p>调用时机：**只在「接下来要把某件物品换到主手/副手」之前**调用（此时主手持什么无所谓）；
     * 绝不要在「放置/开屏交互已经进入 AIM/PLACE」之后调用——那时主手物品就是即将放下的东西。
     *
     * @return true = 现在选中槽已在 1~8（可以安全用 ensureHolding/ensureOffHand 这类把物品换进
     *         「选中槽」的方法，第 1 格不会被当换手目标）；false = 没换成（无玩家）。
     */
    public static boolean selectWorkSlotNot0(Minecraft client, LocalPlayer p) {
        if (p == null) {
            return false;
        }
        Inventory inv = p.getInventory();
        int sel = DV.of(McApi.class).getSelectedSlot(inv);
        if (sel != 0) {
            return true;   // 已经不在第 1 格，什么都不做
        }
        int t = workHotbarSlotNot0(p);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot(), p.onGround());
        DV.of(McApi.class).setSelectedSlot(inv, t);
        return true;
    }
}
