package fuyi.modid.testfly;

import fuyi.modid.flight.FireworkUse;

import fuyi.modid.AutoVaultRunner;
import fuyi.modid.supply.ContainerAccess;
import fuyi.modid.supply.ContainerAccess.Operator;
import fuyi.modid.supply.ContainerAccess.OpCursor;
import fuyi.modid.supply.SlotUtil;
import fuyi.modid.dynamic.DV;
import fuyi.modid.McApi;
import fuyi.modid.ShulkerBoxReader;
import fuyi.modid.FoodDetector;
import fuyi.modid.LootBoxStore;
import fuyi.modid.ElytraFlight;
import meteordevelopment.meteorclient.utils.player.InvUtils;   // ★2.3.42：parkOutOfSlot0 用（把第 1 格物品挪到背包空槽）
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Post-chamber supply + packing. Runs once after every Trial Chamber is cleared.
 *
 * Steps (per the spec, 参照 Alien ChestStealer 的「补足到目标值」思路：
 * 从末影箱内的潜影盒取物，缺多少补多少，不一次拿空。补给物统一装在末影箱里的潜影盒中
 * —— 与 RustElytraClient 的「盒装」端判断一致）：
 *   1. Top ominous trial keys (不详试炼钥匙) up to KEY_TARGET — needed to open vaults.
 *   2. Top fireworks (烟花火箭) up to FIREWORK_TARGET — needed for elytra flight.
 *   3. Repair elytra / pickaxe / shovel with experience bottles (附魔之瓶)
 *      pulled from a shulker box stored inside the ender chest.
 *   4. Drop a fixed set of unwanted items, then pack ominous-vault loot into an
 *      EMPTY shulker box (one box at a time).
 *
 * All container access is now PHYSICAL: we place the ender chest / shulker box from
 * the backpack, right-click to open a real ScreenHandler (so the client gets a fresh
 * server sync), move items via slot clicks, then break & recover the block. See
 * {@link ContainerAccess} for the placement / recovery lifecycle and its safety notes
 * (ender chest needs a silk-touch pickaxe to recover).
 *
 * Stop conditions (停止流程):
 *   - experience bottles insufficient to finish repair  -> STOP
 *   - fireworks cannot be topped to a stack             -> STOP
 *   - ominous trial key count == 0                       -> STOP
 *   - no EMPTY shulker box available for packing         -> STOP
 *   - a container could not be opened / recovered         -> STOP (safe; item left on ground)
 */
/**
 * ★2.3.36「古城飞行 · y0 自动补给」的引擎层：{@code fuyi.modid.supply.SupplyPack} 的**独立副本**
 * （逐行照搬，原类一字未改——铁律 1/2）。只为古城流程改了下面这几处，其余（放置/开屏/搬运/回收/
 * 取物 Fetch/还盒/收尾/掉落清扫）与自动宝库那一份完全一致：
 * <ol>
 *   <li><b>★2.6.93 战利品按「拿取战利品」白名单、分门别类装盒</b>：{@code PACK_LOOT} 由
 *       「开箱测试 → 拿取战利品」白名单写入（不再写死附魔金苹果）；末影箱里已经装着某样战利品的盒子
 *       就是它的专用盒，没有专用盒的东西进「战利品盒」（含 {@code PACK_BOX_MARKERS} 标记物的那只）。
 *       用户原话："没有单独盒的装进战利品盒，有单独盒的就放进单独盒子里。"</li>
 *   <li><b>食物按开关</b>：★2.3.43（用户："加上是否补给食物的选项，可开可关，加上补给食物种类的选择"）
 *       {@code FOOD_FETCH} **按「y0 补给·补食物」开关条件性恢复**（默认关 = 2.3.36 起的不补食物行为）；
 *       开启时只补「y0 补给·食物种类」勾选的那些（列表为空 → 打日志跳过，不卡住）。</li>
 *   <li><b>顺序</b>：图腾在烟花之前 —— {@code PACK → TOTEM_FETCH → FW_FETCH →（食物开关开：FOOD_FETCH）
 *       → REPAIR_FETCH → REPAIR → FINISH}（自动宝库原顺序是 烟花→图腾→食物）。</li>
 *   <li>日志前缀 {@code [fuyi]} → {@code [古城补给]}（只改输出，不改任何判定）。</li>
 *   <li>★2.3.40 ③ <b>取物一次只取一盒</b>：一盒不够就放回末影箱再取下一盒（同种物品优先），
 *       循环到补足或没有更多盒（{@code Fetch.boxesTaken} / {@code MAX_BOXES_PER_FETCH}）。</li>
 *   <li>★2.3.40 ④ <b>修补只修身上装备（盔甲 + 鞘翅）</b>；工具（镐/铲/剑/斧）只有剩余耐久
 *       &lt; {@link #TOOL_REPAIR_DURABILITY_THRESHOLD}（40%）才切到副手参与修补。</li>
 * </ol>
 * 末影箱由编排层 {@link CitySupplyRunner} 放在「自挖 3×3×2 空间」的正中（placeOnly），
 * 本类的 PLACE 步会 findPlacedEnderChestNear 复用它，全程 keepPlaced，最后 FINISH 统一挖回。
 */
public final class CitySupplyPack {

    public enum Status { BUSY, STOP, DONE }

    // 补给模块版本横幅（每次补给开始时打印到聊天，便于核对是否加载了修复版）。
    // ★2.3.36：这是「古城飞行 · y0 自动补给」的独立副本，横幅据此改写（不再是自动宝库那条）。
    private static final String SUPPLY_VERSION = "古城 y0 补给 2.3.36（SupplyPack 独立副本）";
    private boolean versionPrinted = false;

    // 最近一次停止的原因（供上层判断是否「无放置点」以触发寻路补给）。
    private String lastFailMessage = "";

    public String lastFailMessage() {
        return lastFailMessage;
    }

    // 缺项标记（req2）：任一项物资（钥匙/烟花/图腾/食物/附魔之瓶）在本轮补给中「无法补足」时置 true。
    // 整轮补给完成（上层收到 Status.DONE）后，上层据 isIncomplete() 关闭补给功能，不再自动触发。
    private boolean supplyIncomplete = false;

    /**
     * ★2.6.256（用户 2026-11-05 裁定）：**只有"末影箱里真的没有这种物资"才算缺项/才允许关功能。**
     *
     * <p>分成两种失败：
     * <ul>
     *   <li>{@link #stockShort}：末影箱扫完都没有还能装该物品的盒（真缺货）→ 关功能；</li>
     *   <li>{@link #opFailure}：放置/开盒/搬运这类**操作失败** → **不关功能**，检查修复后重试，
     *       用完重试次数就跳过这一种、继续其它补给（永远不因为"放不上去盒子"把整个功能关掉）。</li>
     * </ul>
     *
     * <p>现场（2026-11-05 08:55 / 11:01）：放置潜影盒失败 → 所有取物都"0 个" → 被记成缺项 → 关功能。
     * 那不是缺物资，是操作失败。
     */
    private boolean stockShort = false;
    private boolean opFailure = false;
    /** 真缺货/关键缺项的可读明细，供右上角中断提示直接展示。 */
    private final java.util.LinkedHashSet<String> criticalMissing = new java.util.LinkedHashSet<>();
    /** 候选食物等可选项目缺失；最终总量达标时清空，不阻断主流程。 */
    private final java.util.LinkedHashSet<String> optionalMissing = new java.util.LinkedHashSet<>();
    /** 取盒失败（放置/开盒）的检查-修复-重试次数。 */
    private int shRetries = 0;
    private static final int SH_RETRY_MAX = 3;

    /** 本轮补给是否有「无法补足」的物资（真缺货；供上层在 DONE 后决定是否关闭补给功能）。 */
    public boolean isIncomplete() {
        return supplyIncomplete;
    }

    /** ★2.6.256：末影箱里真的没有这种物资（才允许关功能）。 */
    public boolean isStockShort() {
        return stockShort;
    }

    /** ★2.6.256：本轮出现过"操作失败"（放置/开盒/搬运），但**不代表缺货**，不许关功能。 */
    public boolean isOpFailure() {
        return opFailure;
    }

    public String criticalMissingSummary() {
        return String.join("、", criticalMissing);
    }

    public String missingSummary() {
        String critical = criticalMissingSummary();
        String optional = String.join("、", optionalMissing);
        if (critical.isEmpty()) return optional;
        if (optional.isEmpty()) return critical;
        return critical + "；可选未补：" + optional;
    }

    private void recordCriticalMissing(String detail) {
        if (detail == null || detail.isBlank()) return;
        supplyIncomplete = true;
        criticalMissing.add(detail);
        HudStatus.fail("关键物资未补足：" + detail);
    }

    private void recordOptionalMissing(String item) {
        if (item == null || item.isBlank()) return;
        optionalMissing.add(item);
    }

    /**
     * 由上层（AutoVaultRunner.start / stop）传入「本次会话的开局背包快照」。
     *
     * <p>★ 2.0.315：实际生效路径已统一到 {@code AutoVaultRunner.isKeepItem}（其内部含
     * {@code sessionCarryKeep} 这一条白名单），本 setter 只保留作兼容/记录用途——
     * 上层 start() 传入快照、stop() 传空集合表示「取消背包白名单」。</p>
     */
    public void setBaseline(Set<Item> b) {
        this.baseline = b;
    }

    private static final int STACK = 64;

    // 分批次丢弃：单次最多丢 DROP_BATCH 组、批次间冷却 DROP_COOLDOWN tick，避免一次性大量丢物品被服务器限制。
    public static int DROP_BATCH = 12;
    public static int DROP_COOLDOWN = 1;

    // ================= ★① 垫方块保留（用户 2026-09-26 要求） =================
    // 用户原话："自动丢垃圾时，保留石头或者是原石 64 个，注意是只有这两种，两者选其，看背包里有哪种，
    //   优先石头。低于 64 时不丢弃，高于 64 时丢弃多出的。"
    // 规则：只认 minecraft:stone / minecraft:cobblestone；两种都有 → 保石头（原石按普通废弃物丢）；
    //   只有原石 → 保原石；低于 64 不丢；高于 64 **只丢多出来的**（最终恰好留 64 个）。
    /** ★① 垫方块保留数量。★2.6.251（用户 2026-11-04："玩家现在不需要在背包里保留一组石头或者圆石"）→ 0。 */
    private static final int PILLAR_KEEP = 0;
    /**
     * ★① 本轮丢弃里"选中的那一种垫方块"（石头优先，其次原石；都没有 = null）。
     * 由 {@link #refreshPillarKeepType(LocalPlayer)} 在丢弃阶段刷新；{@link #isCityProtected} 依赖它，
     * 所以"选中的那一种"永远不会排进整堆丢弃队列（多出来的部分走 {@link #discardTick} 的按个数修剪）。
     */
    private static Item pillarKeepType = null;
    /** ★① 还没丢掉的"多余的垫方块"个数（-1 = 本轮尚未计算）。 */
    private int pillarExcessLeft = -1;
    /** ★① 已经打过的"保留垫方块"日志（同一句话只打一次，防每批刷屏）。 */
    private String pillarLogOnce = null;

    // 补给目标数量（参照 Alien ChestStealer 的「deficit = 目标 - 当前」按需拿取思路）：
    // 只补足到目标值，不一次拿空末影箱。可按需调整。
    // ★2.6.85：补到几组**由设置给**（见 CITY_FIREWORK_STACKS / fireworkTarget()），默认三组。
    //   原来这里是写死的 `3 * STACK`，用户改不了。
    //   （保留 FIREWORK_TARGET 这个名字只作"默认值"用，实际目标见 fireworkTarget()。）
    private static final int FIREWORK_TARGET = 3 * STACK;  // 默认三组（3×64=192）

    /**
     * ★2.6.85（用户 2026-10-14 原话："加入可以改烟花补给数量的 gui"）：
     * **y0 补给要把烟花火箭补到几组** —— 写进设置（见 AncientCityFly「y0 补给·烟花组数」），
     * 默认仍是原来的三组，单位是**组**（一组 = 64 个）。
     * 与 {@link #CITY_TOTEM_TARGET} 同一套做法：设置 → 静态字段 → FW_FETCH 那一步读它。
     */
    public static int CITY_FIREWORK_STACKS = 3;

    /** ★2.6.85：设置回调（0..16 组；0 = 不补烟花）。 */
    public static void setCityFireworkStacks(int v) {
        CITY_FIREWORK_STACKS = Math.max(0, Math.min(16, v));
    }

    /** ★2.6.85：本次要补到的烟花个数（按设置换算，clamp 到 0..STACK）。 */
    private int fireworkTarget() {
        return Math.max(0, CITY_FIREWORK_STACKS) * STACK;
    }
    private static final int REPAIR_BATCH = STACK;         // 附魔之瓶：修补按整组(64)批量取，避免一瓶一瓶反复开盒（慢且易卡）
    private static final int FOOD_TARGET = STACK;          // 食物：每次补给保证背包中有一组（64），任意品种合计

    // 废弃物品判定统一交给 AutoVaultRunner.isKeepItem（写死白名单 + 标签 + /fuyi keep 追加），
    // 不在白名单即丢弃，故此处不再单独维护 DISCARD 集合。

    /**
     * ★2.6.93（用户 2026-10-20 口径）：装盒打包的战利品 = 「开箱测试 → 拿取战利品」白名单里勾中的东西，
     * 每轮补给开始时由 {@link #setPackLootItems} 写入；不再写死「只要附魔金苹果」。
     *
     * <p>装箱规则按用户原话「分门别类：没有单独盒的装进战利品盒，有单独盒的就放进单独盒子里」：
     * 末影箱里<b>已经装着某样战利品</b>的盒子，就是那样东西的专用盒（按盒内现有内容认）；
     * 没有专用盒的东西统一进「战利品盒」（= 含 {@link #PACK_BOX_MARKERS} 标记物的那只盒）。
     */
    private static final java.util.Set<Item> PACK_LOOT = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 白名单为空时的兜底：仍按老口径只装附魔金苹果，绝不把整背包都当战利品。 */
    private static final java.util.Set<Item> PACK_LOOT_FALLBACK = java.util.Set.of(Items.ENCHANTED_GOLDEN_APPLE);

    /** ★2.6.93：本轮要装盒的战利品（来自「拿取战利品」白名单）。 */
    public static void setPackLootItems(java.util.Collection<Item> items) {
        PACK_LOOT.clear();
        if (items != null) PACK_LOOT.addAll(items);
    }

    /** 当前生效的战利品集合（白名单为空时退回「只认附魔金苹果」）。 */
    private static java.util.Set<Item> loot() {
        return PACK_LOOT.isEmpty() ? PACK_LOOT_FALLBACK : PACK_LOOT;
    }

    /** ★2.6.93：当前这只盒子要装的物品类型（打开盒子前按「盒内已有内容」定好）。 */
    private final java.util.Set<Item> packAllowed = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** ★2.6.93：刚从末影箱取出的那只盒落在背包哪个格（-1 = 本轮没有）。 */
    private int packFetchedSlot = -1;
    /**
     * ★2.6.94（用户 2026-10-20 实跑：金胡萝卜被装进附魔之瓶的盒子）：本次开箱**是否已经搬过盒**。
     *
     * <p>取盒界面在关闭前会把取盒动作再调一次（关屏前的收尾调用）；旧代码每次都会再取一只盒，
     * 实测一次开箱连取 6 只（同一只附魔之瓶盒取了两遍、后面又连取三只空盒），最后一只是空盒、
     * 被当成「剩下的全装」的战利品盒 → 胡萝卜和附魔之瓶混进同一只盒。
     * 现在：一次开箱只搬一只盒，搬过就直接返回完成，等界面关闭。
     */
    private boolean packFindPulled = false;

    /** 背包 0..35 里还剩哪些「战利品类型」（= 还没装盒的类别）。 */
    private static java.util.Set<Item> lootTypesIn(LocalPlayer p) {
        java.util.Set<Item> out = new java.util.HashSet<>();
        for (int i = 0; i <= 35; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (!s.isEmpty() && loot().contains(s.getItem())) out.add(s.getItem());
        }
        return out;
    }

    /** 打开的容器界面里，背包侧（屏幕槽 27..62）还剩哪些战利品类型。 */
    private static java.util.Set<Item> lootTypesIn(AbstractContainerMenu h) {
        java.util.Set<Item> out = new java.util.HashSet<>();
        for (int i = 27; i <= 62; i++) {
            ItemStack s = h.getSlot(i).getItem();
            if (!s.isEmpty() && loot().contains(s.getItem())) out.add(s.getItem());
        }
        return out;
    }

    /**
     * 这只盒「自己的那一类」——只认盒里数量最多的那一种，且它必须在 remaining 里。
     *
     * <p>★2.6.103（用户实跑 22:43：附魔之瓶盒里同时有紫水晶碎片，结果两样都被塞进这只盒）：
     * 旧写法把盒内**所有**与 remaining 相交的类别都返回，等于把一只混装盒当成「每一类都有专用盒」，
     * 别的战利品也跟着进去，真正的战利品盒反而轮不到。现在一只盒只认它最主要的那一类：
     * 附魔之瓶盒只收附魔之瓶；紫水晶碎片没有自己的盒 → 进战利品盒。
     *
     * <p>为什么按「盒内总数最多」认主类：盒子本身没有类别标签，只能按内容判断；数量最多的那一种
     * 就是玩家实际在往里堆的那一类。平票时取盒内靠前的那一种（读取顺序即槽位顺序）。
     */
    private static java.util.Set<Item> contentsHit(ItemStack shulker, java.util.Set<Item> remaining) {
        java.util.Map<Item, Integer> counts = new java.util.LinkedHashMap<>();
        for (ItemStack st : DV.of(ShulkerBoxReader.class).getItems(shulker)) {
            if (st.isEmpty()) continue;
            counts.merge(st.getItem(), st.getCount(), Integer::sum);
        }
        // ★2.6.248（附魔金苹果的专用盒）：**盒里有 EGA、且这一批还要装 EGA → 这只盒就是 EGA 盒。**
        //   不能按"数量最多的那一类"认主：EGA 常常只是混在战利品盒里的几个，数量远少于紫水晶/回响，
        //   于是旧逻辑会把这只盒认成别的类别，EGA 永远认领不到自己的盒子 → 走"没有专用盒 → 取空盒"
        //   → 每装一批新开一只盒子（实跑 2026-11-04 17:39:12 `装盒：「附魔金苹果」还没有专用盒 →
        //   取空盒（第 3 格）当它的专用盒。`，用户的"三个盒子"就是这么来的）。
        if (counts.containsKey(Items.ENCHANTED_GOLDEN_APPLE)
                && remaining.contains(Items.ENCHANTED_GOLDEN_APPLE)) {
            return java.util.Set.of(Items.ENCHANTED_GOLDEN_APPLE);
        }
        Item dominant = null;
        int best = -1;
        for (java.util.Map.Entry<Item, Integer> e : counts.entrySet()) {
            if (e.getValue() > best) {
                best = e.getValue();
                dominant = e.getKey();
            }
        }
        if (dominant != null && remaining.contains(dominant)) {
            return java.util.Set.of(dominant);
        }
        return java.util.Set.of();
    }

    /**
     * ★2.6.104（用户 2026-10-21 原话："装进其他有食物，任意只有食物的盒。若是没有就装进附魔金盒。"）：
     * 把「剩余战利品类型」里**属于食物**的那些挑出来 —— 它们优先装进纯食物盒
     * （盒内全是食物、且不是附魔金盒，见 {@code scanPackFindBox} 第 0 遍）。
     *
     * <p>附魔金苹果虽然也可食，但它是「附魔金盒」的标记物（{@link #PACK_BOX_MARKERS}），这里**不算食物**：
     * 否则它会被塞进纯食物盒，反而让附魔金盒空着、两者混在一起。
     */
    private static java.util.Set<Item> foodOf(java.util.Set<Item> types) {
        java.util.Set<Item> out = new java.util.HashSet<>();
        for (Item it : types) {
            if (PACK_BOX_MARKERS.contains(it)) continue;
            // ★2.6.251（用户 2026-11-04："将腐肉和蜘蛛眼移出白名单，怎么，就因为它可以吃就当成食物不丢弃了吗？"）：
            //   腐肉/蜘蛛眼虽然能吃，但**不算食物**——它们必须按垃圾丢弃，不许因为"可食"被保留或装盒。
            if (it == Items.ROTTEN_FLESH || it == Items.SPIDER_EYE) continue;
            if (DV.of(FoodDetector.class).isFood(new ItemStack(it))) out.add(it);
        }
        return out;
    }

    /** ★2.6.104：剩余类型里的**非食物**（专用盒只认这些；食物没纯食物盒就直接进战利品盒/附魔金盒）。 */
    private static java.util.Set<Item> nonFoodOf(java.util.Set<Item> types) {
        java.util.Set<Item> out = new java.util.HashSet<>(types);
        out.removeAll(foodOf(types));
        return out;
    }

    /** 屏幕槽（27..62）→ 背包 index（0..35）：27..53 = 背包 9..35，54..62 = 快捷栏 0..8。 */
    private static int screenSlotToInv(int screenSlot) {
        return screenSlot >= 54 ? screenSlot - 54 : screenSlot - 18;
    }

    // 「战利品盒」标记物：潜影盒内只要含有其中任一，即视为「战利品盒」（没有专用盒的东西都进这只盒）。
    private static final java.util.Set<Item> PACK_BOX_MARKERS = java.util.Set.of(
            Items.ENCHANTED_GOLDEN_APPLE
    );

    // 流程顺序（严格按用户要求，且「放置末影箱」与「打开取物」彻底分离）：
    //   1. START  → 进入 PLACE
    //   2. PLACE  → 只把末影箱放在地上（不打开、不取物），记录位置；玩家仍背着满背包的战利品
    //   3. DROP   → 玩家跑到放置点之外分批次丢弃废弃物，腾出背包空位，确认身上仅剩白名单物品
    //   4. PACK   → 回来打开已放置的末影箱：取（空盒/金苹果盒）→ 把**附魔金苹果**装盒打包 → 放回末影箱
    //   5. KEY_FETCH  → 补足不详试炼钥匙（照搬自动宝库这一步，古城流程未把它列为差异项）
    //   6. TOTEM_FETCH → 补足不死图腾（到「图腾补给数」这个 GUI 设置值）
    //   7. FW_FETCH   → 补足烟花火箭（三组 = 3×64）
    //   8. REPAIR_FETCH/REPAIR → 用附魔之瓶修补装备（补给收尾）
    //   9. FINISH     → 还盒 + 收回末影箱
    //   ★2.3.43（用户："加上是否补给食物的选项，可开可关，加上补给食物种类的选择"）：
    //   **FOOD_FETCH 按开关条件性恢复**，位置与自动宝库原顺序一致（FW_FETCH 之后、REPAIR_FETCH 之前）：
    //     开关关（默认）→ FW_FETCH 出口打一行「不补食物」直接进 REPAIR_FETCH（= 2.3.36 的既有行为）；
    //     开关开        → FW_FETCH 出口进 FOOD_FETCH（只补「y0 补给·食物种类」勾选的那些，补到 FOOD_TARGET）。
    //   图腾排在烟花之前不变。
    // 关键：先放置（仅放）→ 再丢弃腾空位 → 最后才打开末影箱取物（背包满时取不出来）。
    private enum Step { START, PLACE, DROP, PACK, TOTEM_FETCH, FW_FETCH, FOOD_FETCH, REPAIR_FETCH, REPAIR, FINISH }

    /** ★2.6.98：HUD 用（只读）—— 当前补给环节的中文名。不改任何判定。 */
    public String hudStepLabel() {
        return switch (step) {
            case START, PLACE -> "准备末影箱";
            case DROP -> "丢垃圾";
            case PACK -> "装盒";
            case TOTEM_FETCH -> "补图腾";
            case FW_FETCH -> "补烟花";
            case FOOD_FETCH -> "补食物";
            case REPAIR_FETCH -> "取附魔之瓶";
            case REPAIR -> "修补装备";
            case FINISH -> "收尾";
        };
    }

    /**
     * ★2.3.38（用户："根本就没有可以调整图腾补给数量的设置选项"）：**古城补给自己的图腾目标数**。
     * 由「古城飞行」设置「y0 补给·图腾数」实时写入（不再借用 `AutoVaultRunner.TOTEM_TARGET`，
     * 那样会跟自动宝库/密室清图的设置串在一起、而且古城这边根本没有可调的入口）。
     */
    public static int CITY_TOTEM_TARGET = 1;

    public static void setCityTotemTarget(int v) {
        CITY_TOTEM_TARGET = Math.max(0, Math.min(64, v));
    }

    /**
     * ★2.3.38（用户："物品白名单要加上"）：**古城补给自己的保留白名单**。
     * 与自动宝库/密室清图那份（`AutoVaultRunner.setGuiKeepItems`）**互相独立**，避免两个模块的设置
     * 互相覆盖；只在"跑远丢弃/装盒打包"里生效（命中即绝不丢）。
     */
    private static final Set<Item> CITY_KEEP = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public static void setCityKeepItems(List<Item> items) {
        CITY_KEEP.clear();
        if (items != null) CITY_KEEP.addAll(items);
    }

    /**
     * ★2.3.43（用户："同时，加上是否补给食物的选项，可开可关"）：**y0 补给要不要补食物**。
     *
     * <p>由「古城飞行」设置「y0 补给·补食物」写入；默认 **false = 不补食物**（保持 2.3.36 起
     * 用户当时要求的"不补食物"行为）。只有 true 时才会跑 {@code FOOD_FETCH} 那一步、
     * 也才让「食物种类」里勾中的食物在丢弃/装盒里受保护。
     */
    public static boolean CITY_FOOD_ENABLED = false;

    public static void setCityFoodEnabled(boolean v) {
        CITY_FOOD_ENABLED = v;
    }

    /**
     * ★2.3.43（用户："加上补给食物种类的选择"）：**y0 补给要补哪些食物种类**。
     *
     * <p>由「古城飞行」设置「y0 补给·食物种类」写入（{@code ItemListSetting}，
     * filter = {@link AutoVaultRunner#isFoodItem}，只列食物）。语义：
     * <ul>
     *   <li>{@code FOOD_FETCH} 只补这里勾选的种类（逐种取，盒内不足/无盒按原语义软跳过）；</li>
     *   <li>开关 {@link #CITY_FOOD_ENABLED} 开着时，勾中的食物在「跑远丢弃/装盒打包」里一律保留；</li>
     *   <li>开关关着时**不因"是食物"而保留或补给**（{@link #isCityFood} 直接返回 false）。</li>
     * </ul>
     * 容器用 concurrent set（与 {@link #CITY_KEEP} 一致）：GUI 改设置发生在渲染线程，不能与补给线程抢。
     */
    private static final Set<Item> CITY_FOOD_TYPES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public static void setCityFoodTypes(List<Item> items) {
        CITY_FOOD_TYPES.clear();
        if (items != null) {
            for (Item it : items) {
                if (it != null) CITY_FOOD_TYPES.add(it);
            }
        }
    }

    /**
     * ★2.3.43：该物品是否属于「y0 补给·食物种类」里勾选的种类。
     *
     * <p><b>开关关着一律 false</b> —— 用户明确要求"当开关关闭时不要因为'是食物'就去保留/补给"。
     */
    public static boolean isCityFood(ItemStack s) {
        return CITY_FOOD_ENABLED && s != null && !s.isEmpty() && CITY_FOOD_TYPES.contains(s.getItem());
    }

    /**
     * 「食物种类」的一次性快照（进 FOOD_FETCH 时取一次，供应链中途改 GUI 也不会把正在跑的一轮搞乱）。
     * 顺序不保证（concurrent set）——同一次补给内固定即可。
     */
    private static List<Item> cityFoodSnapshot() {
        return new ArrayList<>(CITY_FOOD_TYPES);
    }

    /** 该物品在古城补给里是否受保护（= 共享白名单，或古城自己的保留白名单，或开关开着时勾中的食物，
     *  ★① 或本轮选中的那一种垫方块（石头/原石））。 */
    private static boolean isCityProtected(ItemStack s) {
        if (s == null || s.isEmpty()) return false;
        // ★① 垫方块：本轮选中的那一种（石头优先，其次原石）——多出来的部分由 discardTick 按个数修剪，
        //   绝不走"整组丢弃"（整组丢会把要保留的 64 个里的也一起丢掉）。
        if (pillarKeepType != null && s.is(pillarKeepType)) return true;
        return CITY_KEEP.contains(s.getItem()) || isCityFood(s) || AutoVaultRunner.isKeepItem(s);
    }

    /**
     * ★2.6.43 修问题2：给「开箱测试」的丢垃圾（doTrash/keepItem）开的公开口子 ——
     * 城内丢垃圾时同样认这份古城保留白名单（含垫方块/食物/共享白名单），别把用户勾选保留的东西扔了。
     */
    public static boolean isCityProtectedPublic(ItemStack s) {
        return isCityProtected(s);
    }

    // ------------------------------------------------------------------ ★① 垫方块保留 / 修剪
    /**
     * ★① 刷新"本轮保留的垫方块"：背包(0..35)里**两种都有 → 石头**（原石按普通废弃物处理）；
     * 只有原石 → 原石；都没有 → null。只认 minecraft:stone / minecraft:cobblestone 这两种。
     */
    private static Item refreshPillarKeepType(LocalPlayer p) {
        boolean stone = false, cobble = false;
        for (int i = 0; i <= 35; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (s.isEmpty()) continue;
            if (s.is(Items.STONE)) stone = true;
            else if (s.is(Items.COBBLESTONE)) cobble = true;
        }
        pillarKeepType = stone ? Items.STONE : (cobble ? Items.COBBLESTONE : null);
        return pillarKeepType;
    }

    /** ★① 背包(0..35)里某种物品的总数（item == null 返回 0）。 */
    private static int countPillarItems(LocalPlayer p, Item item) {
        if (item == null) return 0;
        int c = 0;
        for (int i = 0; i <= 35; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (!s.isEmpty() && s.is(item)) c += s.getCount();
        }
        return c;
    }

    /** ★① 找一个装着"本轮垫方块"的背包槽（0..35）；没有返回 -1。 */
    private static int findPillarSlot(LocalPlayer p) {
        if (pillarKeepType == null) return -1;
        for (int i = 0; i <= 35; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (!s.isEmpty() && s.is(pillarKeepType)) return i;
        }
        return -1;
    }

    /** ★① 垫方块的中文名（日志用；只认石头/原石两种）。 */
    private static String pillarItemName(Item item) {
        if (item == Items.STONE) return "石头";
        if (item == Items.COBBLESTONE) return "原石";
        return String.valueOf(item);
    }

    /** ★① 本轮丢弃开始时的"保留垫方块"日志（同一句话只打一次）。 */
    private void logPillarKeepPlan(Item keep, int have, int excess) {
        String msg;
        if (keep == null) {
            msg = "§b[古城飞行][y0补给] 背包里没有石头/原石，垫方块可能没材料";
        } else {
            msg = "§b[古城飞行][y0补给] 丢垃圾保留垫方块：" + pillarItemName(keep) + " x" + PILLAR_KEEP;
            if (keep == Items.STONE && countPillarItems(player, Items.COBBLESTONE) > 0) {
                msg += "（石头与原石都有 → 优先石头，原石按普通废弃物处理）";
            }
            if (excess > 0) msg += "（背包现有 " + have + " 个，多余 " + excess + " 个待丢）";
        }
        if (msg.equals(pillarLogOnce)) return;
        pillarLogOnce = msg;
        chat(msg);
    }

    /** 当前是否处于「放置末影箱（仅放置）」步骤——供上层知道正在放置、尚未跑远丢弃。 */
    public boolean isPlacing() {
        return step == Step.PLACE;
    }

    /** 当前是否处于「放置末影箱/补给后、跑远丢弃」步骤——供上层编排「离开位置」移动。 */
    public boolean isDropping() {
        // ★2.6.112：上层已在垃圾通道尽头丢完 → 不能再让上层跑一遍 Phase.DROP。
        return step == Step.DROP && !outerDropDone;
    }

    /** 当前是否已进入「装盒打包」步骤（丢弃段已结束）。 */
    public boolean isPacking() {
        return step == Step.PACK || step == Step.FINISH;
    }

    /** 上层 SUPPLY_DROP 子流程跑远丢弃完毕、确认身上仅剩白名单物品后，把步骤推进到「装盒打包」。 */
    public void advanceToPack() {
        markOuterDropDone();
    }

    /**
     * ★2.6.112：上层**已确认**废弃物丢完、身上只剩白名单物品时调用。
     * 本模块之后不再跑一遍 DROP（2.6.72 实跑：末影箱放下后又去通道尽头，6 秒走不到，
     * 白白拖长\"放箱 → 开箱\"的间隔）。上层丢失败（STOP）时**不要**调用，留给本模块重试。
     */
    public void markOuterDropDone() {
        outerDropDone = true;
        if (step == Step.DROP) {
            step = Step.PACK;
        }
    }

    // ★2.3.36 起：不补食物时不刷屏 —— 「不补食物」这一行每轮补给只打一次。
    // ★2.3.43：这句话现在只在「y0 补给·补食物=关」时打，位置移到 FW_FETCH 出口（FOOD_FETCH 应在的位置）。
    private boolean foodSkipLogged = false;

    private void logFoodSkipOnce() {
        if (foodSkipLogged) {
            return;
        }
        foodSkipLogged = true;
        chat("§b[古城飞行][y0补给] 按古城设置：不补食物（y0 补给·补食物=关）。");
    }

    /**
     * ★2.3.43：**烟花之后的出口** —— 按「y0 补给·补食物」开关决定下一步去哪（用户要求的分两路）。
     *
     * <ul>
     *   <li>开关关（默认）→ {@code logFoodSkipOnce()} 打一行
     *       {@code 按古城设置：不补食物（y0 补给·补食物=关）}（每轮只打一次）→ 直接 REPAIR_FETCH；</li>
     *   <li>开关开 → FOOD_FETCH（只补勾选的种类）。</li>
     * </ul>
     */
    private Step nextAfterFireworks() {
        if (!CITY_FOOD_ENABLED) {
            logFoodSkipOnce();
            return Step.REPAIR_FETCH;
        }
        return Step.FOOD_FETCH;
    }

    /** 物品 id 路径名（只用于日志，避免为一行日志引入额外格式）。 */
    private static String nameOf(Item it) {
        return it == null ? "null" : BuiltInRegistries.ITEM.getKey(it).getPath();
    }

    /** ★2.6.89 探针：本次修补"记下的副手原物"叫什么（没记到 = 空）。 */
    private String savedOffhandItemName() {
        return savedOffhandItem == null ? "空（当时副手是空的）" : nameOf(savedOffhandItem);
    }

    private Step step = Step.START;
    /**
     * ★2.6.112：上层（y0 补给）已经在垃圾通道尽头把废弃物丢完并确认白名单。
     * 这时本模块不能再走一遍 DROP（2.6.72 实跑：末影箱放下后又去通道尽头，6 秒走不到，
     * 白白拖长"放箱 → 开箱"的间隔）。设了它，START/PLACE 转 DROP 时直接跳到 PACK。
     */
    private boolean outerDropDone = false;
    private int throwCooldown = 0;

    /**
     * ★2.3.43：本轮 FOOD_FETCH 要按顺序尝试的「食物种类」快照（进 FOOD_FETCH 时从
     * {@link #CITY_FOOD_TYPES} 取一次）与已试过的下标；两者在离开 FOOD_FETCH / {@link #reset()} 时清空。
     */
    private List<Item> foodQueue = null;
    private int foodIdx = 0;

    private Minecraft client;
    private LocalPlayer player;

    // Per-purpose fetch state machines（按 Alien ChestStealer「补足到目标值」的思路，从末影箱内的潜影盒取物）。
    private final Fetch keyFetch = new Fetch();
    private final Fetch fwFetch = new Fetch();
    private final Fetch repairFetch = new Fetch();
    private final Fetch totemFetch = new Fetch();
    private final Fetch foodFetch = new Fetch();

    // 分批次丢弃状态：进入 DROP 时收集待丢槽位，每 tick 只丢一小批，批次间冷却，避免触发服务器丢弃限制。
    private final List<Integer> dropQueue = new ArrayList<>();
    private int dropCooldown = 0;
    // 本次会话的「开局背包快照」（由上层 start/stop 传入；stop 时传空集合=取消背包白名单）。
    private Set<Item> baseline = Set.of();
    // ★ 2.0.321：本次丢弃批次里「背包白名单·按开局数量」的保护额度（buildDropQueue 建立）。
    private java.util.Map<Item, Integer> carryBudget = new java.util.HashMap<>();

    // Packing state.
    private ContainerAccess packAccess = null;
    private boolean packActive = false;
    private ContainerAccess packFindAccess = null;
    private boolean packFindActive = false;
    private int packCursor = -1;
    // ★2.6.103：装盒也走「一次 QUICK_MOVE + 等源槽变空」，装不进去就原地重发，不再用三段 PICKUP 猜成功。
    private int packQuickSrc = -1;
    private int packQuickWait = 0;
    private int packQuickConfirm = 0;
    private int packQuickRetries = 0;
    // ★2.6.103：从末影箱取「装盒用的盒」同样等源槽变空；成功后按「取盒前背包里没有盒的格子」定位落点。
    private int packFindSrc = -1;
    private int packFindWait = 0;
    private int packFindConfirm = 0;
    private int packFindRetries = 0;
    private final java.util.Set<Integer> packFindBoxesBefore = new java.util.HashSet<>();
    private java.util.Set<Item> packFindAllowed = java.util.Set.of();
    private String packFindMsg = "";
    private boolean packFindMark = false;
    // 装箱搬运：直接照搬 RustElytraClient 的「同一次 operate 调用内连发全部三段式 PICKUP」范式。
    // 屏幕刚打开、handler 同步后再一次性算好 (src,dst) 并搬完，绝不跨 tick、绝不缓存目标槽。
    private int packSyncWait = 0; // 等待容器同步的 tick 计数（防永久卡死）
    // scanPackFindBox 遇到「背包无空位 / 末影箱无可复用且无可空盒」等明确失败时置 true，外层 packTick 据此 STOP。
    private boolean packFindFailed = false;
    // scanPackFindBox 是否至少取出过一个潜影盒（复用或空，区分「一个都没找到」与「取完正常结束」）。
    private boolean packAnyFound = false;
    /**
     * ★2.3.48（用户："一次性取两个同种盒子的问题依然存在"）：上一盒「还回末影箱」失败时置位。
     *
     * <p>为什么需要：各个取物步骤（图腾/烟花/食物/修补）是**独立 Fetch**，失败或被上层软跳过时
     * 原来只是 `ph = FAIL; return STOP` —— 那一盒**已经**被搬到背包里、却没还回去，上层随即换步，
     * 下一件物品的 Fetch 又去末影箱取**第二盒** → 背包里同时躺着两个潜影盒（日志实证：
     * `2026-09-26-1` 11:52 连续取了 totem/firework/exp 三盒，全都没有还回；
     * 收尾报「世界上遗留潜影盒」+「背包仍有 1 个潜影盒未还回」）。
     *
     * <p>置位后**禁止再取新盒**（直到本轮 {@link #reset()}、或背包里确实没有潜影盒了），
     * 宁可这一件补不上、也不允许"同时拿两盒"。
     */
    private boolean orphanBoxPending = false;
    /**
     * ★2.3.48：**本轮级**不变量基线 —— 打包/取盒这一整套动作开始时，玩家背包里有几个潜影盒。
     *
     * <p>之后任何时刻只要「背包里的潜影盒数量 &gt; 这个基线」，就说明**我们自己**往背包里塞了盒却没还回
     * 末影箱（装盒跳过 / 打包中途 STOP / 还盒失败……）；此时**一律禁止再取新盒**，否则就是"同时拿两盒"。
     * 用"相对基线"而不是"数量 &gt; 0"，是为了**不把玩家自己随身带的盒误判成我们的**。
     */
    private int shulkersAtRoundStart = -1;
    // 本次 supply 流程是否已判定「缺少关键物资 → 跳过打包」（只判定一次，避免每 tick 刷提示）。
    private boolean packSkipped = false;
    // 「是否打包」决策是否已做出（一旦做出绝不再重判，避免装盒后战利品入盒导致 hasLootInBackpack 误判）。
    private boolean packDecided = false;
    // 装盒完成后，把背包里装满战利品的潜影盒放回「已放置的末影箱」（对齐 RustElytraClient：取物/装盒后盒须还回末影箱）。
    private ContainerAccess packReturnAccess = null;
    private boolean packReturnActive = false;
    // 打包收尾：把仍放置在世界上的末影箱（keepPlaced 模式下未破坏）一次性破坏并收回背包，避免遗留在世界。
    private ContainerAccess packBreakAccess = null;
    private boolean packBreakActive = false;
    private ContainerAccess recoverAccess = null;   // 需求2：放置后补给失败，单独寻路挖回末影箱用的访问器

    // 仅放置末影箱的访问器 + 放置位置（PLACE 步骤放下去后记录，PACK 步骤回来打开它）。
    private ContainerAccess placeAccess = null;
    private BlockPos placedEnderChest = null;

    // 点2：打包收尾时，若世界上仍遗落未被收回的潜影盒，用男中音 #mine 兜底挖回（beginBreakAt 已支持识别潜影盒）。
    private int packShulkerSweepTries = 0; // 兜底挖回尝试次数（防无限循环）

    // 装盒循环守卫：每开始一次「放盒→开盒→装盒→挖回背包」计一次；超过上限且背包仍有战利品即视为死循环（如末影箱无空盒、
    // 战利品卡在副手/盔甲槽装不进盒、scanPack 装盒无效），直接 STOP 并打印真相，杜绝静默卡死（2026-08-18 修复）。
    private int packCycles = 0;
    private static final int PACK_CYCLE_MAX = 80;

    // ★2.6.96：撤回 2.6.95 的「等 handler 版本号前进才算取盒成功」。
    //   2.6.95 的前提是错的 —— 1.21.8 服务端不是「每改一个槽就发一个槽更新包」：
    //   onClickSlot 里先把客户端随包带上来的 modifiedStacks 哈希写进 trackedSlots（setReceivedHash），
    //   再走 sendContentUpdates()，而 checkSlotUpdates() 只在「客户端哈希 ≠ 服务端实际槽内容」时才发包。
    //   move3 的预测结果和服务端执行结果完全一致，所以**成功时一个包都不发、版本号根本不动**；
    //   反过来「版本号动了」只说明客户端预测错了、被服务端纠正过。
    //   实跑证据（2026-10-20 19:53:56/19:54:03）：两次都是「版本号 1.6 秒没动」被判失败，
    //   但紧接着那只盒真的放到了地上、打开、装盒、挖回——点击其实每次都生效了；
    //   而判失败后 operator 又被调一次，在同一个界面里又发了一次 move3，多搬一只盒出来，
    //   最后那次放盒放的是这只「多搬出来的空气盒」，才出现「方块一直未出现在世界上」。
    //   现在的口径回到 2.6.94：一次开箱只搬一只盒、搬完当场播报并置 packFindPulled，不再猜服务端回执。

    // 最终兜底：补给收尾（FINISH）把「背包里仍遗留的所有潜影盒」全量还回末影箱，确保补给结束后潜影盒全部归位。
    // 用户反馈：补给完成後仍有潜影盒没放回末影箱——单一 Fetch 的 RET 只还第一个、可能遗漏，这里兜底全量归还。
    private ContainerAccess finishAccess = null;
    private boolean finishReturnActive = false;
    private boolean finishBreakActive = false;
    private boolean finishWorldShulkerActive = false; // ★ 2.0.103：收尾先挖回世界遗留潜影盒的状态机
    private boolean finishPlaceActive = false;        // ★ 2.0.256：收尾时世界无末影箱可取用 → 就地放一个用于还回遗留潜影盒
    private int finishPlaceTries = 0;                  // ★ 2.0.256：就地放置末影箱的失败重试计数（上限 3，防止放置失败死循环）

    // 每一样物品补给完的「背包皮潜影盒兜底还回末影箱」（用户明确要求：每一样物品补给完就检测背包里是否有潜影盒）。
    // 正常流程下 Fetch 的 RET 阶段已把借来的潜影盒还回末影箱，这里仅做「还完后再确认」的安全网——
    // 若 RET 因故遗漏（开屏错屏/末影箱满/同步异常），此处兜底还回，避免盒留在背包或地上。
    private ContainerAccess perItemReturnAccess = null;
    private boolean perItemReturnActive = false;
    private boolean perItemReturnPending = false; // 某取物环节刚 READY，须先跑一次兜底还回再进下一环节
    private Step pendingNextStep = null;          // 兜底还回完成后要推进到的下一步
    // 兜底还回若失败/超时（shulker 仍留背包）允许重试，避免「前两个盒子回收不了」(2.0.84 教训)。
    private int perItemReturnRetries = 0;
    private static final int PER_ITEM_RETURN_MAX_RETRIES = 4; // 最多 4 次（每次 4s，共 16s 内必还）

    // 补给收尾「周围潜影盒清扫」：这一切结束后扫描地面遗落的潜影盒（含全部染色版）逐一挖回背包。
    private ContainerAccess shulkerSweepAccess = null;
    private boolean shulkerSweepMining = false;
    private int shulkerSweepTries = 0;
    private static final int SHULKER_SWEEP_RADIUS = 12; // 收尾清扫半径（方块）
    private static final int SHULKER_SWEEP_MAX = 8;     // 最多尝试挖回次数（防无法回收时死循环）

    // ★2.3.104（用户 2026-09-30 原话："将补给阶段的修补，工具不切换到副手，而是改成维持主手修补，
    //   将附魔之瓶以和烟花一样的方式后台丢出或者说发包丢出。"）：
    //   **新口径** —— ①工具（镐/铲/剑/斧）**留在主手**（经验修补会修「手持 + 穿戴」的装备，主手持有即可），
    //   不再 `swapToOffhand`；②附魔之瓶放到**副手**，用 `PlayerInteractItemC2SPacket(OFF_HAND, seq, yaw, 90)`
    //   **后台发包丢出**（照抄工程里发烟花那套 `FireworkUse.sendSequencedPacket` 的机制，但**不**复用它的
    //   方法——那会把"最近一次烟花发射时刻"记脏，影响飞行节流）。
    private Item savedMainItem = null;        // 修补前主手的物品（收尾还原用）
    private boolean repairSaved = false;
    private Item savedOffhandItem = null;     // ★2.3.104：修补前副手的物品（收尾还原用）
    /** ★2.3.104：工具已换到主手并保持住的槽（-1 = 当前无需处理工具）。 */
    private int repairMainSlot = -1;

    /**
     * ★2.3.40 ④（用户原话："要修补工具的时候，也就是镐铲剑这些，先看耐久度，若是耐久度低于40%，
     * 再切换到副手修补，否则就只修补身上的装备，盔甲鞘翅而不修补工具。"）
     * ——**工具参与修补的剩余耐久阈值**（判据 {@code 1 - damage/maxDamage < 这个值}）。
     * ★2.3.104：阈值不变，但**"切换到副手"改成"维持主手"**（见上面用户 2026-09-30 的口径）。
     */
    public static final double TOOL_REPAIR_DURABILITY_THRESHOLD = 0.40;
    /** ★④ 已经打过「耐久判定」日志的工具槽（每轮补给一次，防每 tick 刷屏）。 */
    private final java.util.Set<Integer> repairToolLogged = new java.util.HashSet<>();
    /** ★④ 已经打过「身上装备修补」说明日志（每轮补给一次）。 */
    private boolean wornRepairLogged = false;

    public void reset() {
        step = Step.START;
        // ★2.6.134：绕房间一圈的状态按轮次清零
        roomWalkPending = false;
        roomWalkDone = false;
        roomWalkIdx = 0;
        roomWalkPath = null;
        roomWalkStallTicks = 0;
        outerDropDone = false;     // ★2.6.112：新一轮补给重新判断上层是否已丢完垃圾
        chestEquipSwapCd = 0;      // ★2.6.43 修问题4：新一轮补给重置右键换装节奏
        chestEquipSwapGaveUp = false; // ★2.6.43 修问题4：新一轮补给重新允许试右键换装
        foodSkipLogged = false; // ★2.3.36：每轮补给重新允许打一次「不补食物」说明
        foodQueue = null;       // ★2.3.43：每轮重新按设置快照「食物种类」
        foodIdx = 0;            // ★2.3.43
        throwCooldown = 0;
        versionPrinted = false;
        dropQueue.clear();
        dropCooldown = 0;
        pillarExcessLeft = -1;   // ★① 新一轮补给重新计算"多余的垫方块"
        pillarKeepType = null;   // ★① 重新按背包里的石头/原石选一种
        pillarLogOnce = null;    // ★① 重新允许打一次"保留垫方块"说明
        keyFetch.reset();
        fwFetch.reset();
        repairFetch.reset();
        totemFetch.reset();
        foodFetch.reset();
        orphanBoxPending = false;   // ★2.3.48：新一轮补给重新允许取盒
        shulkersAtRoundStart = -1;  // ★2.3.48：本轮基线重新采样
        packAccess = null;
        packActive = false;
        packFindAccess = null;
        packFindActive = false;
        packCursor = -1;
        packQuickSrc = -1;
        packQuickWait = 0;
        packQuickConfirm = 0;
        packQuickRetries = 0;
        packFindSrc = -1;
        packFindWait = 0;
        packFindConfirm = 0;
        packFindRetries = 0;
        packFindBoxesBefore.clear();
        packFindAllowed = java.util.Set.of();
        packFindMsg = "";
        packFindMark = false;
        packFindFailed = false;
        packSyncWait = 0;
        packSkipped = false;
        packDecided = false;
        packAllowed.clear();       // ★2.6.93：新一轮补给重新按盒内内容分类
        packFetchedSlot = -1;      // ★2.6.93
        packReturnActive = false;
        packReturnAccess = null;
        packBreakActive = false;
        packBreakAccess = null;
        repairSaved = false;
        savedMainItem = null;
        savedOffhandItem = null;    // ★2.3.104
        repairMainSlot = -1;        // ★2.3.104
        repairToolLogged.clear();   // ★2.3.40 ④：每轮补给重新打一次「工具耐久判定」日志
        wornRepairLogged = false;   // ★2.3.40 ④：每轮补给重新打一次「身上装备修补」说明
        lastFailMessage = "";
        supplyIncomplete = false; // 复位缺项标记（req2）
        criticalMissing.clear();
        optionalMissing.clear();
        stockShort = false;       // ★2.6.256：本轮"真缺货"标记
        opFailure = false;        // ★2.6.256：本轮"操作失败"标记（不关功能）
        shRetries = 0;            // ★2.6.256：取盒检查-修复-重试计数
        placeAccess = null;
        // ★2.6.233 根治：坐标只在那一格真的不是末影箱时才清（原来无条件清 → 收尾丢坐标、误判"没有箱子"）
        if (placedEnderChest != null && (this.client == null || this.client.level == null
                || !this.client.level.getBlockState(placedEnderChest).is(net.minecraft.world.level.block.Blocks.ENDER_CHEST))) {
            placedEnderChest = null;
        }
        packShulkerSweepTries = 0;
        packCycles = 0;
        shulkerSweepAccess = null;
        shulkerSweepMining = false;
        shulkerSweepTries = 0;
        perItemReturnActive = false;
        perItemReturnAccess = null;
        perItemReturnPending = false;
        pendingNextStep = null;
        perItemReturnRetries = 0;
        // ★ 2.0.256：收尾「就地放末影箱还盒」状态与重试计数（每轮补给开始复位，避免上一轮的失败计数残留）。
        finishPlaceActive = false;
        finishPlaceTries = 0;
    }

    /** 需求2：若末影箱已作为方块放置在世界上（placedEnderChest 非空），返回 true（供上层判断是否需要收回）。 */
    public boolean hasPlacedEnderChest() {
        return placedEnderChest != null;
    }

    // ====================================================================
    // ★2.3.42（用户原话："自动补给的时候，会出现将镐子换到背包里的情况，任何要使用的物品、要放置的物品，
    //   都换到除了第一格之外的格子防止干扰镐子"）
    //
    // 代码事实：把末影箱/潜影盒「换到手」是 ContainerAccess.doHold() 里的
    //   `SlotUtil.ensureHolding`（ContainerAccess.java:336），它把物品 SWAP 到**当前选中槽**。
    //   补给链前面的挖掘会把选中槽留在快捷栏第 1 格（index 0），于是 SWAP(容器槽, 0)
    //   → **第 1 格的镐子被换进容器原来所在的背包槽**（用户实测现象）。
    // 对策：每个「创建 HOLD 访问器」的位置开工前、以及 HOLD 持续期间，都把选中槽挪到 1~8 的工作槽。
    //   只动选中槽、不动任何物品槽；一旦进入 PLACE/AIM，主手物品就是即将放下的容器，绝不介入。
    // ====================================================================

    /** HOLD 持续期间的每 tick 守卫：确认有访问器处在 HOLD 才动选中槽（不误切主手物品）。 */
    private void guardSlot0DuringHold() {
        if (player == null || !anyHolderInHold()) {
            return;
        }
        SlotUtil.selectWorkSlotNot0(client, player);
    }

    /** 马上要调用 {@code ContainerAccess.begin(...)}（= 下一 tick 进 HOLD 换手）之前调用。 */
    private void guardSlot0BeforeHold() {
        if (player == null) {
            return;
        }
        SlotUtil.selectWorkSlotNot0(client, player);
    }

    /** 是否有任一个正在跑的 ContainerAccess 处在 HOLD 阶段（= 立刻要调 ensureHolding 把容器换到手）。 */
    private boolean anyHolderInHold() {
        return inHold(placeAccess) || inHold(packAccess) || inHold(packFindAccess) || inHold(packReturnAccess)
                || inHold(packBreakAccess) || inHold(finishAccess) || inHold(perItemReturnAccess)
                || inHold(recoverAccess) || inHold(shulkerSweepAccess) || anyFetchInHold();
    }

    /** ★2.6.113：取物 Fetch 自己的 access/sweepAccess 也必须纳入 HOLD 守卫。 */
    private boolean anyFetchInHold() {
        return keyFetch.holderInHold() || fwFetch.holderInHold() || repairFetch.holderInHold()
                || totemFetch.holderInHold() || foodFetch.holderInHold();
    }

    /** 这个访问器是不是正处在「HOLD（换手）」阶段。 */
    private static boolean inHold(ContainerAccess a) {
        return a != null && a.phase() == ContainerAccess.Phase.HOLD;
    }

    /**
     * ★2.3.42：把「第 1 格（index 0）里的物品」先挪到一个非 0 的空槽，返回挪到的新槽位。
     *
     * <p>用途：① 修补的那把工具正好在快捷栏第 1 格时，直接 {@code swapToOffhand(0)} 会把副手旧物
     * 塞进第 1 格；② 鞘翅在快捷栏第 1 格时，{@code ElytraFlight.swapToChestSlot(0)} 会把胸甲塞进第 1 格。
     * 两者都先 park 出来再操作，第 1 格自始至终不被占用（物品不丢：只是换个槽，收尾按快照复原）。
     *
     * @return 非 0 槽原样返回；是 0 且挪成功 → 返回新槽；有容器屏幕 / 找不到空槽 → -1（调用方应跳过这次操作）
     */
    private int parkOutOfSlot0(LocalPlayer p, int invSlot) {
        if (invSlot != 0) {
            return invSlot;   // 本来就不在第 1 格，无需挪
        }
        if (p.containerMenu != p.inventoryMenu) {
            return -1;        // 有容器界面开着：不动槽位（换手类操作本来也要求无容器界面）
        }
        var inv = p.getInventory();
        String moved = itemName(inv.getItem(0));
        for (int i = 1; i <= 8; i++) {
            if (inv.getItem(i).isEmpty()) {
                // 快捷栏 → 快捷栏：SWAP（button = 目标快捷栏下标），一步到位
                client.gameMode.handleContainerInput(p.inventoryMenu.containerId,
                        SlotUtil.screenSlot(0), i, ContainerInput.SWAP, p);
                chat("§b[fuyi] 第 1 格里的 " + moved + " 已挪到快捷栏第 " + (i + 1)
                        + " 格（第 1 格是镐位，绝不占它；收尾按快照复原）。");
                return i;
            }
        }
        for (int i = 9; i <= 35; i++) {
            if (inv.getItem(i).isEmpty()) {
                InvUtils.move().from(0).to(i);   // 背包空槽：PICKUP 两步
                chat("§b[fuyi] 第 1 格里的 " + moved + " 已挪到背包槽 " + i
                        + "（第 1 格是镐位，绝不占它；收尾按快照复原）。");
                return i;
            }
        }
        return -1;   // 一个空槽都没有：本次不动第 1 格（调用方打日志跳过）
    }

    /** 物品名（日志用；空栈返回"空"）。 */
    private static String itemName(ItemStack s) {
        return (s == null || s.isEmpty()) ? "空" : BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
    }

    /**
     * 需求2：把放置在世界上的末影箱挖回背包（用精准采集镐，ContainerAccess.beginBreakAt 会自动装备），
     * 用于「放置后补给判断失败」时寻路到末影箱并收回，避免遗留在世界上。
     * 返回 DONE=已收回 / STOP=收回失败 / BUSY=进行中（上层需继续 tick）。
     */
    public Status recoverPlacedEnderChest(Minecraft client) {
        if (placedEnderChest == null) {
            return Status.DONE;
        }
        if (recoverAccess == null) {
            recoverAccess = new ContainerAccess(client);
            recoverAccess.beginBreakAt(placedEnderChest, true, 12);
        }
        recoverAccess.tick();
        if (recoverAccess.isFail()) {
            String m = recoverAccess.failMessage();
            lastFailMessage = (m == null ? "" : m);
            chat("§c[fuyi] 末影箱收回失败：" + (m == null ? "未知" : m));
            recoverAccess = null;
            return Status.STOP;
        }
        if (recoverAccess.isDone()) {
            recoverAccess = null;
            // ★2.6.229 根治：坐标只在这格真的不是末影箱时才清（原来无条件清空 → 收尾丢失坐标）
            if (placedEnderChest != null && (client.level == null || !client.level.getBlockState(placedEnderChest).is(net.minecraft.world.level.block.Blocks.ENDER_CHEST))) {
                // ★2.6.233 根治：坐标只在那一格真的不是末影箱时才清（原来无条件清 → 收尾丢坐标、误判"没有箱子"）
                if (placedEnderChest != null && (this.client == null || this.client.level == null
                        || !this.client.level.getBlockState(placedEnderChest).is(net.minecraft.world.level.block.Blocks.ENDER_CHEST))) {
                    placedEnderChest = null;
                }
            }
            chat("§a[fuyi] 已寻路收回放置在世界上的末影箱（补给失败后不遗留）。");
            return Status.DONE;
        }
        return Status.BUSY;
    }

    /** Advance one tick of the supply/pack sequence. */
    public Status tick(Minecraft client) {
        this.client = client;
        this.player = client.player;
        if (player == null) {
            return Status.STOP;
        }
        // ★2.3.42（用户要求 1/2）：只要有容器正准备「换到手」（HOLD 阶段），就保证选中槽不是快捷栏第 1 格。
        guardSlot0DuringHold();
        if (!versionPrinted) {
            versionPrinted = true;
            chat("§b[古城补给] 补给模块版本: " + SUPPLY_VERSION);
        }
        // 每一样物品补给完的兜底还回：某取物环节刚 READY 时先拦截，把背包里仍有的潜影盒还回末影箱，
        // 完成后再推进到下一步（避免重新触发该取物环节）。
        if (perItemReturnPending) {
            Status pr = perItemReturnShulkers();
            if (pr == Status.BUSY) {
                return Status.BUSY;
            }
            perItemReturnPending = false;
            if (pendingNextStep != null) {
                step = pendingNextStep;
                pendingNextStep = null;
            }
            return Status.BUSY;
        }
        // ★2.6.112：上层已经在垃圾通道尽头丢完垃圾 → 跳过本模块的 DROP 再走一遍。
        if (outerDropDone && step == Step.DROP) {
            step = Step.PACK;
        }
        switch (step) {
            case START -> {
                // 严格按用户要求：第一步是「放置末影箱」（仅放置，不打开、不取物），之后再跑远丢弃腾空位。
                step = Step.PLACE;
                return Status.BUSY; // 本帧只切换步骤，下帧进入 PLACE 真正放置；切勿漏 return 否则会落到方法末尾的 DONE
            }
            case PLACE -> {
                // ★ 固定只放置一个末影箱：若本次会话已记录 placedEnderChest，或地上已有一个末影箱
                //   （补给中途 STOP→reset 丢失引用、但旧末影箱仍在地上），直接复用，绝不重放第二个。
                if (placedEnderChest != null) {
                    step = outerDropDone ? Step.PACK : Step.DROP;
                    return Status.BUSY;
                }
                BlockPos existingEc = ContainerAccess.findPlacedEnderChestNear(client, player, 12);
                if (existingEc != null) {
                    placedEnderChest = existingEc;
                    chat("§a[fuyi] 复用地上已有的末影箱（全程只放置一个，不重放）。");
                    step = outerDropDone ? Step.PACK : Step.DROP;
                    return Status.BUSY;
                }
                // 只把末影箱放在地上（placeOnly），不打开、不回收。放置完成后记录位置，进入 DROP 跑远丢弃。
                if (placeAccess == null) {
                    // ★ 改动5：末影箱严格放在玩家 3×3 范围内（水平 ±1），不再散落 ±3（7×7）。
                    BlockPos sup = ContainerAccess.findSupportStrict3x3(client, player);
                    if (sup == null) {
                        // 兜底：优先「脚底水平」的最近合法点；若最近点会把末影箱放进脚底以下（坑里），
                        // 改找更宽范围的脚底格，绝不在坑里放置。
                        BlockPos fb = ContainerAccess.findSupport(client, player);
                        if (fb != null && fb.getY() < player.blockPosition().getY() - 1) {
                            fb = ContainerAccess.findSupportWide(client, player, 5);
                        }
                        sup = fb;
                    }
                    placeAccess = new ContainerAccess(client);
                    placeAccess.begin(
                            (Predicate<ItemStack>) s -> s.is(Items.ENDER_CHEST),
                            (Operator) (handler, cur) -> true, "末影箱", true, false, sup);
                }
                placeAccess.tick();
                if (placeAccess.isFail()) {
                    lastFailMessage = placeAccess.failMessage();
                    return Status.STOP;
                }
                if (placeAccess.isDone()) {
                    placedEnderChest = placeAccess.placedPos();
                    placeAccess = null;
                    chat("§a[fuyi] 末影箱已放置在地上（待丢弃腾出空位后再打开取物）。");
                    // ★2.6.112：上层已经丢完 → 不再进入跑远丢弃，直接装盒。
                    step = outerDropDone ? Step.PACK : Step.DROP;
                }
                return Status.BUSY;
            }
            case FW_FETCH -> {
                boolean fetchActive = fwFetch.active();
                int have = player.getInventory().countItem(Items.FIREWORK_ROCKET);
                // ★2.6.85：补到几组由设置给（默认 3 组），不再写死。
                int fwTarget = fireworkTarget();
                if (!fetchActive && have >= fwTarget) {
                    // ★2.3.43：烟花之后按「y0 补给·补食物」开关分两路（关 → 打一行说明后直接修补）
                    step = nextAfterFireworks();
                    return Status.BUSY;
                }
                if (fwFetch.finished()) {
                    // 上一轮 fetch 已结束（成功或失败）：若失败（盒内不足/无盒），软跳过，不阻断其余补给
                    if (fwFetch.failMessage() != null && !fwFetch.failMessage().isEmpty()) {
                        supplyIncomplete = true; // 缺项标记（req2）
                        recordCriticalMissing("烟花未补足");
                        chat("§e[fuyi] 烟花补足未完成：" + fwFetch.failMessage() + "（跳过，其余补给继续）");
                    }
                    // ★2.6.249（用户 2026-11-04："补给时没有补足烟花还继续行动了"）：
                    //   **不信 fetch 自报，结束时按实际数量核对。** 实跑 19:37:55：目标 4 组(256)、
                    //   身上 149，fetch 结束时 failMessage 为空 → 旧代码当成正常收工，一行提示都没有，
                    //   supplyIncomplete 也没置位，于是整个流程带着 149 发烟花继续飞。
                    int fwNow = player.getInventory().countItem(Items.FIREWORK_ROCKET);
                    if (fwNow < fwTarget) {
                        // ★2.6.256：只有"真缺货"才算缺项；操作失败（放不上去/开不了盒）不关功能
                        boolean realShort = stockShort && !opFailure;
                        HudStatus.fail(realShort ? "烟花不足（" + fwNow + "/" + fwTarget + "，末影箱内已无更多）"
                                                 : "烟花未补满（" + fwNow + "/" + fwTarget + "，本轮操作失败）");
                        if (realShort) {
                            supplyIncomplete = true;
                            recordCriticalMissing("烟花 " + fwNow + "/" + fwTarget);
                            chat("§c[fuyi] 烟花只补到 " + fwNow + "/" + fwTarget + "（末影箱里确实没有更多）→ 记为缺项");
                        } else {
                            chat("§e[fuyi] 烟花只补到 " + fwNow + "/" + fwTarget + "（本轮取物操作失败，非缺货）→ 继续，不关功能");
                        }
                    }
                    fwFetch.reset();
                    step = nextAfterFireworks();   // ★2.3.43
                    return Status.BUSY;
                }
                Fetch.Result r = fwFetch.tick(client, player, Items.FIREWORK_ROCKET, fwTarget - have);
                if (r == Fetch.Result.STOP) {
                    // 软跳过：盒内不足或无盒，不阻断其余补给（图腾/食物/修补照常）
                    supplyIncomplete = true; // 缺项标记（req2）
                    recordCriticalMissing("烟花未补足");
                    chat("§e[fuyi] 烟花补足失败：" + fwFetch.failMessage() + "（跳过，其余补给继续）");
                    step = nextAfterFireworks();   // ★2.3.43
                    return Status.BUSY;
                }
                if (r == Fetch.Result.READY) {
                    // 烟花已补足（三组）→ 按开关进「食物补足」或直接「装备修补」（先兜底还回借来的潜影盒）
                    perItemReturnPending = true;
                    pendingNextStep = nextAfterFireworks();   // ★2.3.43
                    return Status.BUSY;
                }
                return Status.BUSY; // 取物进行中/刚切换步骤：本帧只推进，下帧继续；勿漏否则掉到末尾 DONE 误判完成
            }
            case TOTEM_FETCH -> {
                // 补足不死图腾（供 AutoTotem 自动消耗），从末影箱内的潜影盒取（同烟花）。
                // ★2.3.38：目标数 = CITY_TOTEM_TARGET（由「古城飞行」的「y0 补给·图腾数」设置写入）。
                // ★2.3.43：这里**不再**打「不补食物」——食物那一步已恢复成 FOOD_FETCH，去/不去由
                //   FW_FETCH 出口的 nextAfterFireworks() 按开关决定（这一版之前是借这里的一句话代替）。
                boolean fetchActive = totemFetch.active();
                int have = player.getInventory().countItem(Items.TOTEM_OF_UNDYING);
                if (!fetchActive && have >= CITY_TOTEM_TARGET) {
                    step = Step.FW_FETCH;
                    return Status.BUSY;
                }
                if (totemFetch.finished()) {
                    totemFetch.reset();
                }
                Fetch.Result r = totemFetch.tick(client, player, Items.TOTEM_OF_UNDYING, CITY_TOTEM_TARGET - have);
                if (r == Fetch.Result.STOP) {
                    // 末影箱内无足够不死图腾：软跳过，不阻断其余补给（烟花/食物/修补照常）。
                    supplyIncomplete = true; // 缺项标记（req2）
                    recordCriticalMissing("不死图腾未补足");
                    chat("§e[fuyi] 末影箱内无足够不死图腾，跳过图腾补足（其余补给继续）。");
                    step = Step.FW_FETCH;
                    return Status.BUSY;
                }
                if (r == Fetch.Result.READY) {
                    perItemReturnPending = true;
                    pendingNextStep = Step.FW_FETCH;
                    return Status.BUSY;
                }
                return Status.BUSY; // 取物进行中/刚切换步骤：本帧只推进，下帧继续；勿漏否则掉到末尾 DONE 误判完成
            }
            // ★2.3.43（用户："加上是否补给食物的选项，可开可关，加上补给食物种类的选择"）：
            //   2.3.36 整步删掉的 FOOD_FETCH 按开关**条件性恢复**；位置与自动宝库原顺序一致
            //   （FW_FETCH 之后、REPAIR_FETCH 之前）。进入本步的唯一入口是 FW_FETCH 出口
            //   （nextAfterFireworks()，仅在开关开时返回本步）；本步内再判一次开关，是为了
            //   "跑到一半用户把开关关掉"时立刻按不补食物退出，而不是硬把这一轮补完。
            //   取物本身完全照搬自动宝库那一份（Fetch.tick + foodFetch），只把"取哪种"从
            //   「任意食物（tickFood）」换成「勾选的种类逐个 tick」。
            case FOOD_FETCH -> {
                // ① 开关关 → 不补食物（每轮只打一次说明），直接进修补。
                if (!CITY_FOOD_ENABLED) {
                    logFoodSkipOnce();
                    foodQueue = null;
                    foodIdx = 0;
                    step = Step.REPAIR_FETCH;
                    return Status.BUSY;
                }
                // ② 食物总量（任意品种合计）已够 FOOD_TARGET → 不必补（照 SupplyPack 原判据 countFood）。
                int have = countFood(player);
                if (!foodFetch.active() && have >= FOOD_TARGET) {
                    chat("§b[古城飞行][y0补给] 食物已够：身上 " + have + " ≥ 目标 " + FOOD_TARGET + " → 不补食物，进装备修补。");
                    foodQueue = null;
                    foodIdx = 0;
                    foodFetch.reset();
                    step = Step.REPAIR_FETCH;
                    return Status.BUSY;
                }
                // ③ 第一次进这一步：按设置快照一次「食物种类」。留空 = 打日志跳过，**绝不卡住**。
                if (foodQueue == null) {
                    foodIdx = 0;
                    foodQueue = cityFoodSnapshot();
                    if (foodQueue.isEmpty()) {
                        chat("§e[古城飞行][y0补给] 食物种类没勾选任何东西 → 跳过食物补给（身上 " + have
                                + "/" + FOOD_TARGET + "），进装备修补。");
                        foodQueue = null;
                        step = Step.REPAIR_FETCH;
                        return Status.BUSY;
                    }
                    StringBuilder sb = new StringBuilder();
                    for (Item it : foodQueue) {
                        if (sb.length() > 0) sb.append('、');
                        sb.append(nameOf(it));
                    }
                    chat("§b[古城飞行][y0补给] 开始补食物：目标 " + FOOD_TARGET + "（身上 " + have
                            + "），只补勾选的 " + foodQueue.size() + " 种：" + sb);
                }
                // ④ 逐个勾选种类取物：一种取到（或软跳过）再下一种；盒内不足/无盒照 SupplyPack 原语义软跳过。
                while (foodIdx < foodQueue.size()) {
                    Item want = foodQueue.get(foodIdx);
                    int need = Math.max(0, FOOD_TARGET - have);   // ★照 SupplyPack 原样传「缺口」
                    int inInv = player.getInventory().countItem(want);
                    // ★2.6.259（用户 2026-11-05）：**只有"这一种自己就达到目标总量"才跳过。**
                    //   旧判据用"总缺口"（例：need=12）去比单品种持有量（面包 41）→ 41≥12 判成
                    //   "这一种不用补"，于是没去盒子里取面包；紧接着熟牛肉盒里没有 → 两种都跳过，
                    //   食物停在 52/64 → 误报"末影箱内不够"（实跑 20:24 就这样）。
                    if (!foodFetch.active() && inInv >= FOOD_TARGET) {
                        chat("§b[古城飞行][y0补给] 食物「" + nameOf(want) + "」身上已有 " + inInv
                                + " ≥ 缺口 " + need + " → 这一种不用补。");
                        foodIdx++;
                        foodFetch.reset();
                        continue;
                    }
                    if (foodFetch.finished()) {
                        // 上一轮取物已结束（成功或失败）：失败就软跳过这一种，不阻断其余补给。
                        if (foodFetch.failMessage() != null && !foodFetch.failMessage().isEmpty()) {
                            supplyIncomplete = true; // 缺项标记（req2）
                            recordOptionalMissing("食物 " + nameOf(want) + " 未补足");
                            chat("§e[古城飞行][y0补给] 食物「" + nameOf(want) + "」补足未完成："
                                    + foodFetch.failMessage() + "（跳过这一种，其余补给继续）");
                        }
                        foodIdx++;
                        foodFetch.reset();
                        continue;
                    }
                    Fetch.Result r = foodFetch.tickOptional(client, player, want, need);
                    if (r == Fetch.Result.STOP) {
                        // 软跳过：末影箱内没这种食物 / 无盒 / 背包无空位，不阻断其余补给。
                        supplyIncomplete = true; // 缺项标记（req2）
                        recordOptionalMissing("食物 " + nameOf(want) + " 未补足");
                        chat("§e[古城飞行][y0补给] 食物「" + nameOf(want) + "」补足失败："
                                + foodFetch.failMessage() + "（跳过这一种，其余补给继续）");
                        foodIdx++;
                        foodFetch.reset();
                        continue;
                    }
                    if (r == Fetch.Result.READY) {
                        // 这一种已取到缺口量 → 先兜底还回借来的潜影盒，再进「装备修补」。
                        if (countFood(player) >= FOOD_TARGET) optionalMissing.clear();
                        chat("§a[古城飞行][y0补给] 食物「" + nameOf(want) + "」已补（身上共 "
                                + countFood(player) + "/" + FOOD_TARGET + "）→ 进装备修补。");
                        foodQueue = null;
                        foodIdx = 0;
                        perItemReturnPending = true;
                        pendingNextStep = Step.REPAIR_FETCH;
                        return Status.BUSY;
                    }
                    return Status.BUSY; // 取物进行中/刚切换步骤：本帧只推进，下帧继续；勿漏否则掉到末尾 DONE 误判完成
                }
                // ⑤ 勾选的种类全部试完仍未到 FOOD_TARGET → 照 SupplyPack 原语义软跳过，进装备修补（绝不卡住）。
                supplyIncomplete = true; // 缺项标记（req2）
                recordOptionalMissing("食物 " + countFood(player) + "/" + FOOD_TARGET);
                chat("§e[古城飞行][y0补给] 勾选的 " + foodQueue.size() + " 种食物都试过了，身上共 "
                        + countFood(player) + "/" + FOOD_TARGET + "（末影箱内不够）→ 跳过剩余食物补给，进装备修补。");
                foodQueue = null;
                foodIdx = 0;
                foodFetch.reset();
                step = Step.REPAIR_FETCH;
                return Status.BUSY;
            }
            case REPAIR_FETCH -> {
                // ★2.6.98：取物已经开始就**不许**再走「身上有瓶子 → 直接进修补」这条捷径，
                //   否则会在盒子界面还开着的时候跳步（换鞘翅被容器挡回、瓶子点击全被丢弃）。
                if (!repairFetch.active() && player.getInventory().countItem(Items.EXPERIENCE_BOTTLE) > 0) {
                    step = Step.REPAIR;
                    return Status.BUSY;
                }
                if (repairFetch.finished()) {
                    repairFetch.reset();
                }
                Fetch.Result r = repairFetch.tick(client, player, Items.EXPERIENCE_BOTTLE, REPAIR_BATCH);
                if (r == Fetch.Result.STOP) {
                    // 末影箱内无附魔之瓶盒（或背包满抽不出盒）：软跳过修补，不阻断其余补给（钥匙/烟花/图腾已补足）。
                    // 否则会像「无法手持容器物品」同类那样硬停整个补给流程。
                    // 带上精确原因，便于区分「盒里没瓶 / 根本没盒 / 背包满抽不出」。
                    String detail = repairFetch.failMessage();
                    supplyIncomplete = true; // 缺项标记（req2）
                    recordCriticalMissing("附魔之瓶未取到");
                    chat("§e[fuyi] 末影箱内无可用附魔之瓶（" + (detail != null && !detail.isEmpty() ? detail : "详情见上方") + "），跳过装备修补（其余补给继续）。");
                    step = Step.FINISH;
                    return Status.BUSY;
                }
                if (r == Fetch.Result.READY) {
                    // 附魔之瓶已取够 → 进入「抛瓶修补」阶段（先兜底还回借来的潜影盒）
                    perItemReturnPending = true;
                    pendingNextStep = Step.REPAIR;
                    return Status.BUSY;
                }
                return Status.BUSY; // 取物进行中/刚切换步骤：本帧只推进，下帧继续；勿漏否则掉到末尾 DONE 误判完成
            }
            case REPAIR -> {
                // 修补阶段：抛附魔之瓶修装备。repairTick 完成时内部置 step=FINISH，
                // 下一 tick 走 FINISH→DONE；若中途 STOP（附魔之瓶耗尽等）则上抛停止。
                // 之前此处缺失该分支，step 进入 REPAIR 后永远命中 default 的 return BUSY 卡死。
                Status s = repairTick();
                if (s == Status.STOP) {
                    return Status.STOP;
                }
                // s == BUSY（含修补完成已内部切到 FINISH）：本帧返回 BUSY，下帧继续，绝不掉到末尾 DONE 误判完成。
                return Status.BUSY;
            }
            case DROP -> {
                // 按用户要求：先跑远丢弃、腾出背包空位，之后才能从末影箱内的潜影盒取物。
                // 本步骤只负责实际丢弃（废弃物落在放置点之外，不干扰末影箱/潜影盒）；
                // 放置末影箱与取物延后到 PACK 阶段（丢弃完成、回来后）才发生。
                // 位置移动（跑远→丢弃→返回）由上层 AutoVaultRunner 编排；丢弃完成后由上层
                // advanceToPack() 把 step 推进到 PACK（确认身上仅剩白名单物品后回来装盒取物）。
                Status s = discardTick(client);
                if (s == Status.DONE || s == Status.STOP) {
                    // 不在此自动进 PACK：等上层 SUPPLY_DROP 子流程跑远丢完、确认白名单后调用 advanceToPack()。
                }
                return Status.BUSY;
            }
            case PACK -> {
                // 丢弃已完成、回来后：放置末影箱 → 从末影箱内的潜影盒取物装盒打包战利品。
                Status s = packTick();
                if (s == Status.STOP) {
                    return Status.STOP; // 真正取空盒/装盒失败：上抛停止
                }
                if (s == Status.BUSY) {
                    return Status.BUSY;
                }
                // s == DONE：装盒完成 → 进入「补图腾」步骤（★2.3.38：用户指令里没有"不详钥匙"这一项，
                //   已把照搬来的 KEY_FETCH 整步删掉 —— 古城不补钥匙、也不该出现"找不到不详钥匙"的字样）。
                step = Step.TOTEM_FETCH;
                return Status.BUSY; // 本帧只切换步骤，下帧进入 TOTEM_FETCH 真正取物；切勿漏 return 否则掉到末尾 DONE 误判完成
            }
            case FINISH -> {
                // 最终兜底：把背包里仍遗留的「所有潜影盒」全量还回末影箱，并把放置在世界的末影箱挖回背包。
                // 逻辑抽到 finishStashStep()（与对外 stashRemainingShulkers 共用），避免重复与漂移。
                Status fs = finishStashStep();
                if (fs == Status.STOP) return Status.STOP;
                if (fs == Status.BUSY) return Status.BUSY;
                // fs == DONE：无待归还/已归还完毕 → 落入下方「清扫遗留潜影盒」兜底。
            }
        }   // switch 结束
        // —— 最终兜底清扫：补给「这一切」结束后，扫描周围地面是否还有遗落潜影盒
        //    （含全部 17 种染色版 + 未染色），有则逐一挖回背包。哪怕前面 PACK/FETCH 各环漏了，
        //    这里也能把世界里的盒收回来，绝不把玩家的盒丢在地图上（用户要求）。
        if (shulkerSweepMining || shulkerSweepAccess != null) {
            shulkerSweepAccess.tick();
            if (shulkerSweepAccess.isFail()) {
                chat("§e[fuyi] 清扫遗留潜影盒失败（" + shulkerSweepAccess.failMessage()
                        + "），继续处理其余。");
                shulkerSweepMining = false;
                shulkerSweepAccess = null;
                shulkerSweepTries++;
            } else if (shulkerSweepAccess.isDone()) {
                shulkerSweepMining = false;
                shulkerSweepAccess = null;
                shulkerSweepTries++;
                chat("§a[fuyi] 已挖回一个遗落潜影盒（累计第 " + shulkerSweepTries + " 个）。");
            }
            return Status.BUSY; // 继续找下一个 / 等本次挖完
        }
        BlockPos leftover = sweepFindShulker(SHULKER_SWEEP_RADIUS);
        if (leftover != null && shulkerSweepTries < SHULKER_SWEEP_MAX) {
            shulkerSweepAccess = new ContainerAccess(client);
            shulkerSweepAccess.beginBreakAt(leftover);
            shulkerSweepMining = true;
            return Status.BUSY;
        }
        if (leftover != null) {
            chat("§c[fuyi] 多次尝试仍无法收回遗落在世界的潜影盒，跳过（请手动拾取）。");
        }
        // ★2.6.134（用户 2026-10-24 原话："所有物资补给完沿着房间步行绕一圈防止有潜影盒掉地上不捡起来"）：
        //   收尾前**绕房间走一圈**（房间外沿一圈站得住的格），走完再回来扫一遍。
        if (roomWalkPending) {
            doRoomWalk();
            return Status.BUSY;
        }
        if (!roomWalkDone) {
            roomWalkDone = true;
            chat("§a[fuyi] 补给收尾：物资已补完 → 绕房间走一圈捡漏（防止潜影盒掉在地上没捡起）。");
            roomWalkPending = true;
            roomWalkIdx = 0;
            roomWalkPath = buildRoomWalkPath();
            return Status.BUSY;
        }
        return Status.DONE;
    }

    // ================= ★2.6.134：补给收尾"绕房间走一圈" =================
    private boolean roomWalkPending = false;
    private boolean roomWalkDone = false;
    private int roomWalkIdx = 0;
    private java.util.List<BlockPos> roomWalkPath = null;
    private int roomWalkStallTicks = 0;

    /** ★2.6.134：绕房间一圈的路径 = 末影箱周围 8 格 + 房间 3×3 外沿，按环形顺序。 */
    private java.util.List<BlockPos> buildRoomWalkPath() {
        java.util.List<BlockPos> out = new java.util.ArrayList<>();
        BlockPos c = (placedEnderChest != null) ? placedEnderChest
            : (player != null ? player.blockPosition() : null);
        if (c == null || client == null || client.level == null) return out;
        int[][] ring = {{2,0},{2,2},{0,2},{-2,2},{-2,0},{-2,-2},{0,-2},{2,-2}};
        for (int[] r : ring) {
            BlockPos at = c.offset(r[0], 0, r[1]);
            // 要能站：脚下实心、本格与上一格是空气
            BlockPos below = at.below();
            if (!client.level.hasChunk(at.getX() >> 4, at.getZ() >> 4)) continue;
            if (!client.level.getBlockState(below).isRedstoneConductor(client.level, below)) continue;
            if (!client.level.getBlockState(at).getCollisionShape(client.level, at).isEmpty()) continue;
            if (!client.level.getBlockState(at.above()).getCollisionShape(client.level, at.above()).isEmpty()) continue;
            out.add(at);
        }
        return out;
    }

    /** ★2.6.134：绕圈走一步（用 Baritone 走，走不动就跳过这个点，绝不卡死）。 */
    private void doRoomWalk() {
        if (roomWalkPath == null || roomWalkIdx >= roomWalkPath.size() || player == null) {
            roomWalkPending = false;
            if (roomWalkPath != null) {
                chat("§a[fuyi] 绕房间走完（" + roomWalkPath.size() + " 个点）→ 补给它收尾完成。");
            }
            return;
        }
        BlockPos at = roomWalkPath.get(roomWalkIdx);
        double d = Math.hypot(player.getX() - (at.getX() + 0.5), player.getZ() - (at.getZ() + 0.5));
        if (d <= 1.6) {
            roomWalkIdx++;
            roomWalkStallTicks = 0;
            return;
        }
        if (roomWalkStallTicks > 60) {
            chat("§e[fuyi] 绕房间：第 " + (roomWalkIdx + 1) + "/" + roomWalkPath.size()
                + " 个点走不过去（3 秒没到）→ 跳过这个点继续绕。");
            roomWalkIdx++;
            roomWalkStallTicks = 0;
            return;
        }
        roomWalkStallTicks++;
        fuyi.modid.BaritoneBridge.pathNear(fuyi.modid.BaritoneBridge.getPrimary(), at, 1);
    }

    /**
     * 单独跑「分批次丢弃废弃物品」步骤（在补给阶段「离开放置点」后由上层调用，使废弃物落在放置点之外，
     * 不会干扰末影箱/潜影盒的放置）。返回 BUSY=进行中 / DONE=丢弃完毕 / STOP=出错（极少，如无法手持等）。
     */
    public Status discardTick(Minecraft client) {
        this.client = client;
        this.player = client.player;
        if (player == null) {
            return Status.STOP;
        }
        // ★① 先算一次"保留 64 个垫方块、多出多少"（石头优先，其次原石；两种都没有 = 无事可做），
        //   多出来的部分在下面**按个数一个一个丢**（整组丢会把要保留的 64 个里的也一起扔掉）。
        if (pillarExcessLeft < 0) {
            Item keep = refreshPillarKeepType(player);
            int have = countPillarItems(player, keep);
            pillarExcessLeft = (keep == null) ? 0 : Math.max(0, have - PILLAR_KEEP);
            logPillarKeepPlan(keep, have, pillarExcessLeft);
        }
        if (dropCooldown > 0) {
            dropCooldown--;
            return Status.BUSY; // 批次冷却中
        }
        int n = 0;          // 本 tick 发出的丢弃动作总数（受 DROP_BATCH 限制）
        int nStacks = 0;    // 其中"整组丢弃"的动作数（保持原来那句日志的口径）
        // ★① 垫方块修剪：只丢"高于 64 的多出来的部分"，一次只丢一个（button=0）。
        //   每一发之前都**按当前背包重算一次**"还多出来几个"（而不是只减本地计数）——
        //   这样即使某一发被服务端打回，也不会把额度算丢、更不会碰到要保留的那 64 个。
        if (pillarExcessLeft > 0) {
            int thrown = 0;
            while (n < DROP_BATCH) {
                int excessNow = Math.max(0, countPillarItems(player, pillarKeepType) - PILLAR_KEEP);
                if (excessNow <= 0) {
                    pillarExcessLeft = 0;
                    break;
                }
                int slot = findPillarSlot(player);
                if (slot < 0) {
                    // 背包里已经没有"本轮垫方块"了（却又算得出多余量）→ 记下重算结果，下一次调用再处理，绝不空转
                    pillarExcessLeft = excessNow;
                    break;
                }
                client.gameMode.handleContainerInput(player.inventoryMenu.containerId,
                        SlotUtil.screenSlot(slot), 0, ContainerInput.THROW, player);  // button=0 → 只丢一个
                pillarExcessLeft = Math.max(0, excessNow - 1);
                n++;
                thrown++;
            }
            if (thrown > 0) {
                chat("§e[fuyi] 丢弃多余的" + pillarItemName(pillarKeepType) + " x" + thrown);
            }
        }
        // ★① 修剪完（或本轮本来就没有多余的垫方块）才收集"整组丢弃"队列 —— 它们可以在同一 tick 内接力，
        //   免得"修剪刚好在这一 tick 结束"时把普通废弃物漏掉。
        if (dropQueue.isEmpty() && pillarExcessLeft <= 0) {
            buildDropQueue(); // 收集待丢槽位（已排除 baseline 起点物品）
        }
        while (n < DROP_BATCH && !dropQueue.isEmpty()) {
            int slot = dropQueue.remove(0);
            ItemStack d = player.getInventory().getItem(slot);
            // 重新校验（丢弃过程中背包可能被改动），避免误丢不该丢的物品
            if (!d.isEmpty() && isDiscard(d)) {
                // 用 GUI 交易式 THROW（button=1 丢整组）：服务端当作正常库存事务处理，Grim 下安全；
                // 而非 player.dropItem（直接发 PlayerActionC2SPacket，易被反作弊判异常）。
                // 此步骤在地面执行（无容器开屏），故玩家屏幕 handler 即 playerScreenHandler，槽位映射用 SlotUtil.screenSlot。
                client.gameMode.handleContainerInput(player.inventoryMenu.containerId,
                        SlotUtil.screenSlot(slot), 1, ContainerInput.THROW, player);
                n++;
                nStacks++;
            }
        }
        if (n > 0) {
            dropCooldown = DROP_COOLDOWN;
            if (nStacks > 0) {
                chat("§e[fuyi] 已丢弃 " + nStacks + " 组不需要的物品（分批次丢弃中）。");
            }
        }
        if (dropQueue.isEmpty() && pillarExcessLeft <= 0) {
            return Status.DONE; // 全部丢完
        }
        return Status.BUSY;
    }

    // ------------------------------------------------------------------ repair
    /**
     * 修补阶段：
     *  - ★2.3.40 ④（用户原话："…否则就只修补身上的装备，盔甲鞘翅而不修补工具"）**默认只修补穿在身上的装备**
     *    （盔甲 4 件 + 鞘翅）：它们穿戴即生效，直接丢附魔之瓶，经验修补自动修「正在穿戴」的装备；
     *  - ★2.3.40 ④ 工具（镐/铲/剑/斧）**只有剩余耐久 &lt; {@value #TOOL_REPAIR_DURABILITY_THRESHOLD}
     *    （40%）时才切到副手参与修补**（{@code 1 - damage/maxDamage < 0.4}）；耐久 ≥ 40% 的工具一律不碰。
     *    旧逻辑「只要受损就换副手修」正是用户要改掉的那条 —— 工具只在背包/副手时才修得到，
     *    故仍须先换到副手（穿戴装备不需要换）。
     *  - 胸甲满耐久时自动换上鞘翅（套用 ElytraFlight 的胸甲槽 SWAP）—— 原有行为，未改。
     * 全部修满（或无待修）→ FINISH 收尾。
     */
    private Status repairTick() {
        LocalPlayer p = this.player;
        // 胸甲满耐久 → 自动换上鞘翅（用户要求：胸甲满耐久自动切换鞘翅）
        // ★2.3.129（用户 2026-09-30："为什么又是空着胸甲槽？为什么又是不修补鞘翅？！"）：
        //   **换甲没走完就不许判"待修件"** —— 分 tick 换甲（ElytraFlight ★2.3.128-A）在把胸甲拿出来、
        //   鞘翅还没放进去的那几 tick 里，胸甲槽是**空的**，`hasDamagedWornEquipment()` 于是判成
        //   "没有待修装备" ⇒ 立刻 `装备均已修复` 收尾 ⇒ **换甲半途而废、胸甲槽留空、鞘翅也没修**
        //   （现场 `latest.log` 1158→1170 只隔 1 秒、1205 `胸甲=minecraft:air`）。
        //   现在：换甲未就绪 → 本 tick 只推进换甲、直接 BUSY 返回。
        if (!ensureChestForRepair(p)) {
            return Status.BUSY;
        }
        // ★④ 用户要求"每个工具都要打一行"：这里先无条件扫一遍背包里的工具并打耐久判定日志（每槽一次），
        //    工具到底参不参与修补仍由下面同一个 40% 阈值决定 —— 这样即使这一轮只修装备，
        //    日志也能证明每个工具都被按 40% 判过。
        int tool = findDamagedMendingTool(p);
        // ★④ 1) **只修补身上装备（盔甲 + 鞘翅）**：穿戴即生效，直接丢瓶。
        //     原来这里只判「胸甲槽那一件」，现按用户口径把头盔/胸甲/护腿/靴子四件都算上。
        if (hasDamagedWornEquipment(p)) {
            if (!wornRepairLogged) {
                wornRepairLogged = true;
                chat("§b[fuyi] ④ 修补：身上装备（盔甲/鞘翅）有「有经验修补且受损」的件 → 修补穿戴装备"
                        + "（工具按耐久 < " + (int) Math.round(TOOL_REPAIR_DURABILITY_THRESHOLD * 100) + "% 的阈值另判）。");
            }
            Status t = throwBottle();
            if (t == Status.STOP) {
                return Status.STOP;
            }
            return Status.BUSY;
        }
        // ★④ 2) 工具（镐/铲/剑/斧）：**只有剩余耐久 < 40% 才修**（否则完全不碰工具）；
        //    ★2.3.104（用户 2026-09-30："工具不切换到副手，而是改成维持主手修补"）：
        //    把工具放到**主手并保持住**，靠副手丢瓶子的经验球修它（经验修补修「手持 + 穿戴」的装备）。
        //    原来的 `swapToOffhand(tool)` + 等副手修满再换回那一整套已删除。
        if (tool >= 0) {
            if (!p.getMainHandItem().is(p.getInventory().getItem(tool).getItem())) {
                guardSlot0BeforeHold();   // ★2.3.42：换手前把选中槽挪离第 1 格（否则第 1 格的镐子被顶进背包）
                if (!SlotUtil.ensureHolding(client, p, p.getInventory().getItem(tool).getItem())) {
                    chat("§e[fuyi] 工具（槽 " + tool + "）需要修补，但无法把它换到主手 → 本次不修这把工具。");
                    repairMainSlot = -1;
                } else {
                    if (repairMainSlot != tool) {
                        repairMainSlot = tool;
                        chat("§b[fuyi] 修补：工具（槽 " + tool + "，耐久 < "
                                + (int) Math.round(TOOL_REPAIR_DURABILITY_THRESHOLD * 100)
                                + "%）→ 保持**主手**修补（★2.6.23：发包丢附魔之瓶，副手不换）；");
                    }
                }
            }
            Status t = throwBottle();
            if (t == Status.STOP) {
                return Status.STOP;
            }
            return Status.BUSY;
        }
        // 无待修目标：收尾（先把主手/副手物品栏恢复原样）
        if (repairSaved && savedMainItem != null) {
            guardSlot0BeforeHold();   // ★2.3.42：换手前把选中槽挪离第 1 格（否则第 1 格的镐子被顶进背包）
            SlotUtil.ensureHolding(client, p, savedMainItem);
        }
        if (savedOffhandItem != null) {          // ★2.3.104：副手也还原
            // ★2.6.89 探针（用户 2026-10-20："加副手探针"）：这一句是补给里**唯一**按快照把副手换回去的地方。
            CitySupplyRunner.probeOffhand("修补收尾：还原副手前（要还原成 " + savedOffhandItemName() + "）", p);
            SlotUtil.ensureOffHand(client, p, savedOffhandItem);
            CitySupplyRunner.probeOffhand("修补收尾：还原副手后（同一 tick 内，服务端确认还没回来）", p);
        }
        repairSaved = false;
        savedMainItem = null;
        savedOffhandItem = null;
        repairMainSlot = -1;
        chat("§a[fuyi] 装备均已修复（或无需修复），完成补给收尾。");
        step = Step.FINISH;
        return Status.BUSY;
    }

    /**
     * ★2.3.40 ④：身上穿戴的装备（头盔/胸甲/护腿/靴子，胸甲槽若是鞘翅也算）里是否有
     * 「有经验修补（Mending）且已受损」的一件；有 → 该丢附魔之瓶修它了。
     */
    private boolean hasDamagedWornEquipment(LocalPlayer p) {
        EquipmentSlot[] slots = { EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET };
        for (EquipmentSlot es : slots) {
            ItemStack s = p.getItemBySlot(es);
            if (s.isEmpty()) {
                continue;
            }
            boolean wearable = s.is(Items.ELYTRA) || s.is(ItemTags.HEAD_ARMOR) || s.is(ItemTags.CHEST_ARMOR)
                    || s.is(ItemTags.LEG_ARMOR) || s.is(ItemTags.FOOT_ARMOR);
            if (wearable && hasMending(s) && s.getDamageValue() > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 胸甲满耐久且有鞘翅时，换上鞘翅（套用男中音/ElytraFlight 的胸甲槽 SWAP）。
     *
     * <p>★2.3.116（用户 2026-09-30："为什么补给不修复鞘翅？"）：原来这里只在
     * {@code 胸甲是护甲 && 胸甲满耐久 && 胸甲有经验修补} 时才把鞘翅换上来 —— 只要胸甲**有磨损**（下挖段一直穿着
     * 它挨打）就永远不换，于是**鞘翅一直躺在背包里，修补那一步只看"穿戴中的装备" ⇒ 鞘翅永远修不到**。
     * 现在补一条：**背包里有「有经验修补且受损」的鞘翅、且它没穿在身上 → 就把它换到胸甲槽**（随后
     * {@code repairTick} 的"身上装备修补"那条路会正常修它），并打一行日志说明原因。
     */
    private boolean ensureChestForRepair(LocalPlayer p) {
        ItemStack chest = p.getItemBySlot(EquipmentSlot.CHEST);
        int ely = findItem(p, Items.ELYTRA);
        boolean needElytra = ely >= 0 && hasMending(p.getInventory().getItem(ely))
            && p.getInventory().getItem(ely).getDamageValue() > 0;
        boolean chestFullAndMendable = chest.is(ItemTags.CHEST_ARMOR) && chest.getDamageValue() == 0 && hasMending(chest);
        if (!chestFullAndMendable && !needElytra) {
            return true;                       // 无需换甲 → 就绪
        }
        if (chest.is(Items.ELYTRA)) {
            chestEquipWaitTicks = 0;
            return true;                       // 胸甲槽已经是鞘翅 → 就绪（可以开始丢瓶修补）
        }
        if (ely < 0) {
            return true;                       // 没有鞘翅可用 → 不阻塞
        }
        if (chestEquipSwapGaveUp) {
            return true;                       // ★2.6.43 修问题4：本轮已试满 40 tick 放弃 → 按现状继续
        }
        // ★2.3.42（用户要求 1）：鞘翅若正好在快捷栏第 1 格（镐位），直接 swapToChestSlot(0)
        //   会把被顶出来的胸甲塞进第 1 格（SWAP 双向）→ 先把鞘翅 park 到非 0 空槽再换胸甲槽。
        int slot = parkOutOfSlot0(p, ely);
        if (slot < 0) {
            chat("§e[fuyi] 鞘翅在快捷栏第 1 格（镐位）但背包没有空槽可暂放 → 本次不换胸甲（不占第 1 格）。");
            return true;                       // 换不了 → 别死等
        }
        // ★2.6.43 修问题4（实跑证据 2026-10-11 19:26:53–19:27:08）：这里原来**每 tick** 发一发
        //   swapToChestSlot（快移）——胸甲槽被下界合金占着时原版 quickMove 换不进去，鞘翅就在
        //   「快捷栏2 ↔ 背包16」之间每 tick 来回弹，16 秒发出 287 个快移包，还每 2 秒刷一行
        //   「换甲等了 40 tick 还没生效」。现改走**右键互换**（ElytraFlight.equipStackByUsePacket，
        //   与入城下挖同一条 2.6.35 路）：服务端原生右键原子换装、胸槽被占也能换进；
        //   10 tick 一发不连发（用户铁律：绝不每 tick 连发）。
        if (chestEquipSwapCd > 0) {
            chestEquipSwapCd--;
        } else if (ElytraFlight.equipStackByUsePacket(client, s -> s.is(Items.ELYTRA), "鞘翅") != -1) {
            chestEquipSwapCd = 10;             // 已发出一发（中转或右键）→ 10 tick 后再发下一发
        }
        if (!elytraEquipLogged) {
            elytraEquipLogged = true;
            chat("§b[fuyi] 修补：背包里的鞘翅有经验修补且受损 → 换到胸甲槽参与修补"
                + "（★2.3.129：换甲生效后才判待修件；原来胸甲没满耐久就不换 ⇒ 鞘翅永远修不到）");
        }
        // ★2.3.129：以**胸甲槽实际内容**为准 —— 没穿上鞘翅就不算就绪（换甲继续，repairTick 本 tick BUSY）。
        //   兜底：最多等 CHEST_EQUIP_WAIT_TICKS（我自己定的安全阀，防容器界面/断线导致死等）。
        if (p.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA)) {
            chestEquipWaitTicks = 0;
            return true;
        }
        if (++chestEquipWaitTicks > CHEST_EQUIP_WAIT_TICKS) {
            chestEquipWaitTicks = 0;
            chestEquipSwapGaveUp = true;   // ★2.6.43 修问题4：本轮不再试（下次补给 reset() 清零）
            chat("§e[fuyi] 换甲等了 " + CHEST_EQUIP_WAIT_TICKS + " tick 还没生效（胸甲槽="
                + p.getItemBySlot(EquipmentSlot.CHEST).getItem() + "）→ 不再等，按现状继续修补判定"
                + "（★2.6.43：本轮放弃右键换装，不再重试）。");
            return true;
        }
        return false;
    }

    /** ★2.3.129：换甲未生效时的等待上限（我定的安全阀，只防死等）。 */
    private static final int CHEST_EQUIP_WAIT_TICKS = 40;
    /** ★2.3.129：换甲等待计数。 */
    private int chestEquipWaitTicks = 0;
    /** ★2.6.43 修问题4：右键互换的发包节奏（10 tick 一发，防每 tick 连发）。 */
    private int chestEquipSwapCd = 0;
    /** ★2.6.43 修问题4：本轮补给右键换装试满 40 tick 仍未穿上 → 本轮不再试（reset() 时清）。 */
    private boolean chestEquipSwapGaveUp = false;
    /** ★2.3.129：本次补给是否已经打过"换鞘翅参与修补"那行说明。 */
    private boolean elytraEquipLogged = false;

    /**
     * ★2.3.40 ④：背包(0..35)里第一把「有经验修补、已受损、**且剩余耐久 &lt; 40%**」的工具槽位；找不到返回 -1。
     *
     * <p><b>用户原话</b>："要修补工具的时候，也就是镐铲剑这些，先看耐久度，若是耐久度低于40%，再切换到副手
     * 修补，否则就只修补身上的装备，盔甲鞘翅而不修补工具。……每个工具都要打一行。" →
     * <ul>
     *   <li><b>工具集合</b>：剑/镐/铲/斧（{@code ItemTags.SWORDS/SHOVELS/PICKAXES/AXES}；用户两次口径
     *       "镐铲剑这些"、"镐、铲、剑、斧等可损坏工具"）；</li>
     *   <li><b>阈值</b>：{@code 1 - damage/maxDamage < }{@value #TOOL_REPAIR_DURABILITY_THRESHOLD}（40%），
     *       常量已写在日志里；</li>
     *   <li><b>日志</b>：每个工具一行 {@code 工具 X（槽 i）耐久 37% < 40% → 切副手修补} /
     *       {@code … ≥ 40% → 不修}，由 {@link #repairToolLogged} 保证每轮补给只打一次（不刷屏）。</li>
     * </ul>
     */
    private int findDamagedMendingTool(LocalPlayer p) {
        var inv = p.getInventory();
        int picked = -1;
        final int limitPct = (int) Math.round(TOOL_REPAIR_DURABILITY_THRESHOLD * 100);
        for (int i = 0; i <= 35; i++) {
            ItemStack s = inv.getItem(i);
            if (!isRepairableTool(s)) {
                continue;
            }
            double ratio = durabilityRatio(s);
            int pct = (int) Math.round(ratio * 100);
            boolean below = ratio < TOOL_REPAIR_DURABILITY_THRESHOLD;
            boolean usable = hasMending(s) && s.getDamageValue() > 0;
            if (below) {
                if (!usable) {
                    logToolOnce(i, "工具 " + toolName(s) + "（槽 " + i + "）耐久 " + pct + "% < " + limitPct
                            + "% 但没有经验修补/未受损 → 不修（经验修补修不了它）");
                } else {
                    logToolOnce(i, "工具 " + toolName(s) + "（槽 " + i + "）耐久 " + pct + "% < " + limitPct
                            + "% → 切副手修补");
                }
            } else {
                logToolOnce(i, "工具 " + toolName(s) + "（槽 " + i + "）耐久 " + pct + "% ≥ " + limitPct + "% → 不修");
            }
            if (below && usable && picked < 0) {
                picked = i;
            }
        }
        return picked;
    }

    /** ★④ 该物品算不算「工具」（镐/铲/剑/斧）——本类判定的工具集合。 */
    private static boolean isRepairableTool(ItemStack s) {
        return !s.isEmpty()
                && (s.is(ItemTags.SWORDS) || s.is(ItemTags.SHOVELS)
                 || s.is(ItemTags.PICKAXES) || s.is(ItemTags.AXES));
    }

    /** ★④ 剩余耐久比例 = {@code 1 - damage/maxDamage}；不可损坏物品返回 1.0（永不触发修补）。 */
    private static double durabilityRatio(ItemStack s) {
        int max = s.getMaxDamage();
        if (max <= 0) {
            return 1.0;
        }
        return 1.0 - (double) s.getDamageValue() / (double) max;
    }

    /** ★④ 工具名（日志用，物品注册名）。 */
    private static String toolName(ItemStack s) {
        return BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
    }

    /** ★④ 每个工具槽只打一次耐久判定日志（本类 chat 同时写聊天栏与 latest.log）。 */
    private void logToolOnce(int slot, String msg) {
        if (repairToolLogged.add(slot)) {
            chat("§b[fuyi] " + msg);
        }
    }

    private int findItem(LocalPlayer p, Item item) {
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).is(item)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 抛附魔之瓶修装备 —— ★2.6.23 项7（用户 2026-10-07 原话："本该使用发包丢出的附魔之瓶换到副手丢出"）：
     * **完全不换副手、纯发包**，照抄鞘翅控制模块后台用烟花的两条路（{@code FireworkUse.useFireworkFromHotbar:74-80}
     * / {@code useFireworkFromScreenSlot:82-89}），用 {@code PlayerInteractItemC2SPacket(MAIN_HAND, seq, yaw, 90)}
     * 后台丢出（客户端视角一点不动）。经验修补会修「手持（主手工具）+ 穿戴（盔甲/鞘翅）」的装备。
     *
     * <p>★2.3.104 的旧口径是"瓶子常驻**副手** + OFF_HAND 发包"（{@code SlotUtil.swapToOffhand} 换进去）——
     * 正是用户这次要撤掉的动作。副手的图腾现在一格都不动。
     *
     * <p>发包本身仍**故意不复用** {@code FireworkUse.sendSequencedPacket()} —— 那个方法内部会
     * {@code markLaunch()} 记"最近一次烟花发射时刻"，用它丢瓶子会把飞行节流的时间戳记脏。
     */
    private Status throwBottle() {
        LocalPlayer p = this.player;
        if (p.getInventory().countItem(Items.EXPERIENCE_BOTTLE) == 0) {
            // 需要更多瓶子 —— 让 fetch 状态机从末影箱取
            if (repairFetch.finished()) {
                repairFetch.reset();
            }
            Fetch.Result r = repairFetch.tick(client, p, Items.EXPERIENCE_BOTTLE, REPAIR_BATCH);
            if (r == Fetch.Result.STOP) {
                // 末影箱内也无附魔之瓶：不再硬停整个补给，跳过修补直接进入收尾（其余补给已完成）。
                chat("§e[fuyi] 附魔之瓶耗尽且无法补充，跳过装备修补（其余补给已完成）。");
                step = Step.FINISH;
                return Status.DONE;
            }
            return Status.BUSY;
        }
        if (throwCooldown > 0) {
            throwCooldown--;
            return Status.BUSY;
        }
        // 首次修补前记录主手/副手原有物品，结束后还原。
        if (!repairSaved) {
            savedMainItem = p.getMainHandItem().getItem();
            savedOffhandItem = p.getOffhandItem().isEmpty() ? null : p.getOffhandItem().getItem();
            repairSaved = true;
            // ★2.6.89 探针（用户 2026-10-20："加副手探针"）：记下"修补要还原的副手原物"是什么。
            CitySupplyRunner.probeOffhand("修补开始：记下副手原物（收尾就还原成它）", p);
        }
        // ============ ★2.6.23 项7（用户 2026-10-07 原话：）============
        //   "本该使用发包丢出的附魔之瓶换到副手丢出"
        //   → 用户裁决："7 使用方法 A 完全不换副手、纯发包是可以做到的，之前的版本就是这样的，
        //      可以参看鞘翅控制模块是如何后台使用烟花的，同样的方法即可。"
        //   于是**照抄 FireworkUse 的两条路**，副手一格都不碰（图腾始终留在副手）：
        //     · 瓶子已在快捷栏 0-8 → FireworkUse.useFireworkFromHotbar:74-80
        //       （临时切选中槽 → 发包 → 立刻切回；只换"选中哪一格"，不搬任何物品）
        //     · 瓶子在主背包 9-35 → FireworkUse.useFireworkFromScreenSlot:82-89
        //       （单包 SWAP(源槽↔选中槽) → 发包 → 单包 SWAP 换回）
        //   服务端只认"发出交互那一刻手里那个物品"，所以必须让它短暂落到主手——这是方法 A 的代价，
        //   但只占 1 tick；经验球要再过若干 tick 才落地，落地时工具早已换回主手，修补不受影响。
        //   ⚠ 依旧**不**复用 FireworkUse.sendSequencedPacket —— 它内部会 markLaunch() 记"最近一次
        //      烟花发射时刻"，用它丢瓶子会把飞行节流的时间戳记脏（见上面 :1406-1407 的注释）。
        //   （背包源 SWAP 用的是当前选中槽；补给链前面的 ensureWorkSlotSelected 已保证 sel≠0，
        //     所以第 1 格的镐不会被顶走 —— 见 CitySupplyRunner.java:441-443 对策②。）
        int bottleSlot = findItem(p, Items.EXPERIENCE_BOTTLE);
        if (bottleSlot < 0) {
            chat("§c[fuyi] 背包里找不到附魔之瓶，停止修补流程。");
            lastFailMessage = "背包里找不到附魔之瓶";
            return Status.STOP;
        }
        throwCooldown = 4;
        int selected = DV.of(McApi.class).getSelectedSlot(p.getInventory());
        if (bottleSlot <= 8) {
            // 瓶子已在快捷栏：只动"选中哪一格"，零物品搬运
            if (bottleSlot != selected) {
                fuyi.modid.flight.FlyInventory.switchToSlot(bottleSlot);
            }
            sendUseMainHandPacket(90f);
            if (bottleSlot != selected) {
                fuyi.modid.flight.FlyInventory.switchToSlot(selected);
            }
        } else {
            // 瓶子在主背包：单包 SWAP 换到选中槽 → 发包 → 立刻换回
            int srcScreen = SlotUtil.screenSlot(bottleSlot);
            client.gameMode.handleContainerInput(p.inventoryMenu.containerId,
                    srcScreen, selected, ContainerInput.SWAP, p);
            sendUseMainHandPacket(90f);
            client.gameMode.handleContainerInput(p.inventoryMenu.containerId,
                    srcScreen, selected, ContainerInput.SWAP, p);
        }
        return Status.BUSY;
    }

    /**
     * ★2.6.23 项7：以"后台发包"方式用**主手**物品一次（附魔之瓶）——**不换副手、纯发包**。
     *
     * <p>机制与 {@code FireworkUse.sendSequencedPacket} 完全相同：从 `IClientWorld` 的 pending update manager
     * 取 sequence（1.21.8 里 `interactionManager.sendSequencedPacket` 是 private），再发
     * {@code PlayerInteractItemC2SPacket(Hand.MAIN_HAND, seq, yaw, pitch)}；方向写进包里，服务端按包里的
     * rotation 处理这次交互，**客户端视角一动不动**。
     *
     * <p>★2.3.104 原来发的是 {@code Hand.OFF_HAND}，配合 {@code SlotUtil.swapToOffhand} 把瓶子常驻副手
     * —— 用户 2026-10-07 明确否掉："本该使用发包丢出的附魔之瓶换到副手丢出"。方法 A 一律用 MAIN_HAND，
     * 副手（图腾）全程不碰；瓶子由 {@link #throwBottle} 在发包前后用切选中槽 / 单包 SWAP 短暂送上主手。
     */
    private void sendUseMainHandPacket(float pitch) {
        LocalPlayer p = this.player;
        if (client.getConnection() == null || client.level == null || p == null) return;
        try (net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler pending =
                 ((fuyi.modid.compat.IClientWorld) client.level)
                     .invokeGetPendingUpdateManager().startPredicting()) {
            int seq = pending.currentSequence();
            client.getConnection().send(
                new net.minecraft.network.protocol.game.ServerboundUseItemPacket(
                    InteractionHand.MAIN_HAND, seq, p.getYRot(), pitch));
        }
    }

    // ------------------------------------------------------------------ packing
    private Status packTick() {
        // ★2.3.48：在动任何盒子**之前**记下"本轮开始时背包里有几个潜影盒"（本轮级不变量基线）。
        if (shulkersAtRoundStart < 0 && player != null) {
            shulkersAtRoundStart = countBackpackShulkers(player);
        }
        // 收尾完成且身上已无待打包战利品 → 整个打包流程结束，进入下一步补给（取钥匙/烟花）。
        // 仅在「已做过打包决策」且当前没有任何打包动作进行时结束，避免刚进入 PACK（战利品仍在背包、
        // 尚未开始装盒）就被误判为已完成。
        if (packDecided && !packActive && !packFindActive && !packReturnActive && !packBreakActive) {
            if (packSkipped || !hasLootInBackpack(player)) {
                return Status.DONE;
            }
        }
        // 「是否打包」只做一次判定：在 PACK 步骤开始、战利品仍在背包时判定背包里有没有白名单战利品。
        // 一旦决定开始打包，绝不再重复判定——否则装盒后战利品被装进盒内，hasLootInBackpack 会误判为
        // false，重发"跳过打包"提示并把已装盒的盒遗留在背包（用户反馈的根因）。
        if (!packDecided) {
            packDecided = true;
            if (!hasLootInBackpack(player)) {
                packSkipped = true;
                chat("§e[fuyi] 背包里没有「拿取战利品」白名单里的东西，跳过装盒打包。");
                // 末影箱保持常驻（不挖）：后续 KEY_FETCH..REPAIR_FETCH 仍需复用它取物，最后由 FINISH 统一挖回。
                return Status.BUSY;
            }
        }
        if (packActive) {
            packAccess.tick();
            if (packAccess.isFail()) {
                // ★2.6.96：装盒失败只作废「装盒」这一件事，不许把后面取图腾/烟花/修补一起废掉。
                //   实跑证据（2026-10-20 19:54:16）：这里 return STOP 之后，上层直接跳到收尾，
                //   玩家身上 0 个烟花、附魔之瓶也没补 —— 正是用户报的「完全不补给烟花/附魔之瓶」。
                //   现在：战利品留在背包（不丢、不塞），继续走 TOTEM_FETCH → FW_FETCH → REPAIR；
                //   已经放到地上却打不开的盒子交给 FINISH 的「遗落潜影盒扫描」收回来。
                chat("§c[fuyi] 打包失败：" + packAccess.failMessage()
                        + " → 本轮跳过装盒（战利品留在背包），继续取图腾/烟花/修补。");
                lastFailMessage = packAccess.failMessage();
                packActive = false;
                packQuickSrc = -1;
                packQuickWait = 0;
                packQuickConfirm = 0;
                packQuickRetries = 0;
                packSkipped = true;
                return Status.BUSY;   // 下一拍由 packSkipped 收口成 DONE，交给后续补给步骤
            }
            if (packAccess.isDone()) {
                packActive = false;
                packQuickSrc = -1;
                packQuickWait = 0;
                packQuickConfirm = 0;
                packQuickRetries = 0;
                // ★2.6.93：分类装盒 —— 一只盒只装它那一类，装完就还给末影箱，再开下一类。
                // 对齐 RustElytraClient：取物/装盒后盒须还回末影箱，否则盒会一直留在背包。
                if (placedEnderChest == null) {
                    lastFailMessage = "未记录已放置的末影箱位置，无法放回潜影盒";
                    return Status.STOP;
                }
                packAllowed.clear();
                packFetchedSlot = -1;
                packReturnActive = true;
                packReturnAccess = new ContainerAccess(client);
                packReturnAccess.openAt(placedEnderChest,
                        (Predicate<ItemStack>) s -> isShulkerBox(s),
                        (Operator) (handler, cur) -> scanReturnAllShulkers(handler, cur), "末影箱", true);
                return Status.BUSY;
            }
            return Status.BUSY;
        }
        if (packBreakActive) {
            // 打包收尾：破坏仍放置在世界上的末影箱（keepPlaced 模式未破坏）并收回背包。
            packBreakAccess.tick();
            if (packBreakAccess.isFail()) {
                chat("§c[fuyi] 收回末影箱失败：" + packBreakAccess.failMessage());
                lastFailMessage = packBreakAccess.failMessage();
                return Status.STOP;
            }
            if (packBreakAccess.isDone()) {
                packBreakActive = false;
                if (placedEnderChest != null) {
                    // ★2.6.233 根治：坐标只在那一格真的不是末影箱时才清（原来无条件清 → 收尾丢坐标、误判"没有箱子"）
                    if (placedEnderChest != null && (this.client == null || this.client.level == null
                            || !this.client.level.getBlockState(placedEnderChest).is(net.minecraft.world.level.block.Blocks.ENDER_CHEST))) {
                        placedEnderChest = null;
                    }
                    chat("§a[fuyi] 末影箱已收回背包。");
                }
                // 点2：收尾扫尾——检查世界上是否还有「未被收回的潜影盒」方块（打包/取盒过程可能遗落），
                // 若有则交给男中音 #mine（beginBreakAt 已支持按方块识别潜影盒）挖掉并捡回，绝不遗留。
                BlockPos left = findLeftoverShulkerBlock();
                if (left != null && packShulkerSweepTries < 8) {
                    packShulkerSweepTries++;
                    packBreakAccess = new ContainerAccess(client);
                    packBreakAccess.beginBreakAt(left);
                    packBreakActive = true;
                    chat("§e[fuyi] 发现遗落在世界的潜影盒（第 " + packShulkerSweepTries
                            + " 次），已交给男中音 #mine 挖回。");
                    return Status.BUSY;
                }
                if (left != null) {
                    chat("§c[fuyi] 多次尝试仍无法收回遗落在世界的潜影盒，跳过（请手动拾取）。");
                }
                // 收尾完成 → 返回 DONE，由上层 case PACK 推进到 KEY_FETCH（取钥匙/烟花/修补补给）。
                return Status.DONE;
            }
            return Status.BUSY;
        }
        if (packReturnActive) {
            packReturnAccess.tick();
            if (packReturnAccess.isFail()) {
                chat("§c[fuyi] 放回潜影盒失败：" + packReturnAccess.failMessage());
                lastFailMessage = packReturnAccess.failMessage();
                return Status.STOP;
            }
            if (packReturnAccess.isDone()) {
                packReturnActive = false;
                chat("§a[fuyi] 潜影盒已放回末影箱。");
                // ★2.6.93：还有别的类别没装完 → 接着开下一只盒；全装完才收工。
                // 末影箱保持常驻（keepPlaced）：后续 KEY_FETCH..REPAIR_FETCH 复用同一个末影箱取物，
                // 不再每次放回都挖掉重放（低效且增加风险）；最后由 FINISH 阶段统一挖回并走回捡掉落物。
                if (!hasLootInBackpack(player)) {
                    return Status.DONE;
                }
                return Status.BUSY;
            }
            return Status.BUSY;
        }
        if (packFindActive) {
            packFindAccess.tick();
            if (packFindFailed) {
                // scanPackFindBox 明确判定「背包无空位 / 末影箱无可复用且无可空盒」：无法装盒，
                // 跳过装盒（战利品留在背包、不丢弃），继续后续取钥匙/烟花/修补，避免一盒缺失就报废整轮补给。
                packSkipped = true;
                chat("§e[fuyi] 末影箱内无可用空潜影盒，跳过装盒打包（战利品留在背包，继续取钥匙/烟花/修补）。");
                return Status.DONE;
            }
            if (packFindAccess.isFail()) {
                chat("§c[fuyi] 无法从末影箱取出空潜影盒：" + packFindAccess.failMessage());
                lastFailMessage = packFindAccess.failMessage();
                return Status.STOP;
            }
            if (packFindAccess.isDone()) {
                packFindActive = false;
                // The empty shulker is now in the backpack; fall through to open it.
            } else {
                return Status.BUSY;
            }
        }
        // ★ 改动5 / ★2.3.48：打包盒严格放在「末影箱周围 8 格」（水平 ±1，严格 3×3），不散落 ±3。
        //   与「取盒」走**同一个** boxSupportAroundEc（用户："把取盒变得和装盒标准一样"）。
        BlockPos packAdj = boxSupportAroundEc(client, player, "装盒");
        if (packAdj == null) {
            // 与「末影箱内无可用空潜影盒」同一档：跳过装盒、战利品留在背包，继续后续环节。
            packSkipped = true;
            // ★2.3.48：但若这一轮我们已经从末影箱取出过盒（背包潜影盒数 > 本轮基线），**不能就这么跳过** ——
            //   盒留在背包里，后面取物一取盒就变成"同时两个盒子"（正是用户报的问题）。置位禁止再取新盒。
            if (shulkersAtRoundStart >= 0 && countBackpackShulkers(player) > shulkersAtRoundStart) {
                orphanBoxPending = true;
                chat("§c[fuyi] 装盒跳过：背包里的潜影盒比本轮开始时多（现有 " + countBackpackShulkers(player)
                        + " 个，本轮开始 " + shulkersAtRoundStart + " 个）→ 已禁止本轮再取新盒，"
                        + "避免同时拿两盒；收尾会再尝试把盒还回末影箱。");
            }
            return Status.DONE;
        }
        // 装盒循环守卫：反复进入「放盒→开盒→装盒→挖回」却始终装不完（背包仍有战利品）即静默死循环，
        // 直接 STOP 并打印真相，避免卡死 18 秒无任何提示（2026-08-18 修复）。
        if (packCycles > PACK_CYCLE_MAX && hasLootInBackpack(player)) {
            lastFailMessage = "装盒打包循环超过 " + PACK_CYCLE_MAX + " 次仍未完成（战利品始终装不进潜影盒，"
                    + "可能末影箱内无空盒/盒已满/某些物品无法装盒），已停止以免死循环";
            chat("§c[fuyi] " + lastFailMessage);
            return Status.STOP;
        }
        // ★2.6.93：分类装盒 —— 先从背包里找「装着剩余类别」的盒（取盒时已按盒内内容定好 packAllowed）。
        int targetSlot = packFetchedSlot;
        packFetchedSlot = -1;
        if (targetSlot < 0) {
            targetSlot = findActivePackBox(player);   // 命中时本方法内部已填好 packAllowed
        }
        if (targetSlot < 0) {
            // 背包里有空盒（玩家自带/上一轮遗留）→ 当成「战利品盒」：装所有剩下的类别。
            targetSlot = findEmptyBackpackShulker(player);
            if (targetSlot >= 0) {
                packAllowed.clear();
                packAllowed.addAll(lootTypesIn(player));
            }
        }
        if (targetSlot < 0) {
            // 背包里没有能用的盒 → 打开已放置的末影箱，由 scanPackFindBox 按「盒内已有内容」挑一只。
            if (!packFindActive) {
                if (placedEnderChest == null) {
                    lastFailMessage = "未记录已放置的末影箱位置，无法打开取空潜影盒";
                    return Status.STOP;
                }
                packFindAccess = new ContainerAccess(client);
                packFindAccess.openAt(placedEnderChest,
                        (Predicate<ItemStack>) s -> isShulkerBox(s),
                        (Operator) (handler, cur) -> scanPackFindBox(handler, cur), "末影箱", true);
                packFindActive = true;
                packCursor = -1;
                packFindSrc = -1;
                packFindWait = 0;
                packFindConfirm = 0;
                packFindRetries = 0;
                packFindBoxesBefore.clear();
                packFindAllowed = java.util.Set.of();
                packFindMsg = "";
                packFindMark = false;
                packFindFailed = false;
                packAnyFound = false;
                packFindPulled = false;   // ★2.6.94：新开一次末影箱，允许搬一只盒
            }
            return Status.BUSY;
        }
        if (packAllowed.isEmpty()) {
            return Status.DONE;   // 没有要装的类别（理论到不了这里）
        }
        // 打开这只盒，只装 packAllowed 里的类别。
        guardSlot0BeforeHold();   // ★2.3.42：换手前把选中槽挪离第 1 格（否则镐子被顶进背包）
        packAccess = new ContainerAccess(client);
        final int reuseSlot = targetSlot;
        logBoxSpot("装盒", packAdj);   // ★2.3.48：落点日志（复核是否真在末影箱周围 8 格内）
        packAccess.begin(
                (Predicate<ItemStack>) s -> isShulkerBox(s) && s == player.getInventory().getItem(reuseSlot),
                (Operator) (handler, cur) -> scanPack(handler, cur), "已用潜影盒", false, false, packAdj);
        packActive = true;
        packCycles++;
        packCursor = -1;
        packQuickSrc = -1;
        packQuickWait = 0;
        packQuickConfirm = 0;
        packQuickRetries = 0;
        return Status.BUSY;
    }

    /**
     * 从末影箱取「用于装盒的潜影盒」，按账号（fuyi/lootbox.json）优先复用【指定战利品盒】：
     *   第一遍：优先取盒内含 PACK_BOX_MARKERS 标记物的「指定战利品盒」（跨 run 复用同一盒，避免每趟另开新空盒），
     *           仅取未装满的（装满了则留给第二遍取空盒）。标记物本身即战利品，装盒时自然注入盒内。
     *   第二遍：没有指定盒（或都已装满）才取【空】潜影盒；首次（或之前的指定盒已不在）将该空盒记为指定盒。
     *   若两遍都没有可取盒：提示「既无指定盒也无空盒」，置 packFindFailed。
     * 屏幕刚打开、handler 同步后，同一次调用内连发完所有搬运；背包无空位则中途置 packFindFailed。
     */
    /**
     * ★2.3.48（用户："把取盒变得和装盒标准一样"）：**取盒 / 装盒共用**的放置点标准 ——
     * 在「已放置的末影箱」水平 ±1（严格 3×3，也就是末影箱周围那 8 格）里随机取一个能放潜影盒的支撑块。
     *
     * <p>用 {@link ContainerAccess#findSupportStrict3x3}（★2.3.48 起判据统一为「box 上方**一格**空气」：
     * 盒子本体 1 格 + 开盒头上 1 格 = 共 2 格，正好等于用户要求挖的 3×3×2 房间的竖直容量）。
     * 它原来要「头上两格空气」（共 3 格），在 3×3×2 房间里**恒不成立** → 恒返回 null →
     * 被 {@code ContainerAccess.doPlace()} 当成"没指定放置点"静默降级成"以玩家为中心 ±3"，
     * 盒子就跑到末影箱 8 格外（2026-09-26 实报：末影箱 -461746,0,-135753、盒子 -461749,0,-135753）。
     *
     * <p>**返回 null 时绝不把 null 传下去**（那等于"没指定放置点"，会再次静默退化）：由调用方明确
     * 失败/跳过，宁可这一次不放盒，也不许盒子落到 8 格外。
     *
     * @param who 日志前缀（"装盒" / "取盒"）
     * @return 支撑块（盒子落在 {@code support.up()}）；末影箱未记录或 8 格内无处可放时返回 null
     */
    private BlockPos boxSupportAroundEc(Minecraft client, LocalPlayer p, String who) {
        if (placedEnderChest == null) {
            chat("§c[fuyi] " + who + "：末影箱位置未记录（上游未放置），无法按「末影箱周围 8 格」放盒 —— 本次不放盒。");
            return null;
        }
        BlockPos sup = ContainerAccess.findSupportStrict3x3(client, p, placedEnderChest, placedEnderChest);
        if (sup == null) {
            chat("§c[fuyi] " + who + "：末影箱周围 8 格内找不到能放潜影盒的位置（严格 3×3，末影箱="
                    + placedEnderChest.toShortString() + "）—— 本次不放盒"
                    + "（不再退化成「以玩家为中心 ±3」，避免盒子落到 8 格外）。");
            return null;
        }
        return sup;
    }

    /** ★2.3.48：放下盒子那一刻打一行落点日志（可复核"盒子是否真的在末影箱周围 8 格内"）。 */
    private void logBoxSpot(String who, BlockPos support) {
        chat("§b[fuyi] " + who + "：按「末影箱周围 8 格」放盒 —— 支撑块 " + support.toShortString()
                + "，盒子落在 " + support.above().toShortString());
    }

    private boolean scanPackFindBox(AbstractContainerMenu handler, OpCursor cur) {
        // ★2.6.94：本次开箱已经搬过一只盒 → 直接回「完成」，等界面关闭。
        // 关屏前容器动作会被再调一次，若不拦住，会接着搬第二只、第三只（实测连搬 6 只，最后一只是空盒）。
        if (packFindPulled) return true;
        // 末影箱内容尚未同步（0..26 全空）时等待，避免基于空 handler 误判「无盒」。
        // ★2.6.103：已发 QUICK_MOVE 后不再用「箱里还有东西」判断同步（最后一只盒搬走后箱会空）。
        if (packFindSrc < 0 && !containerSynced(handler)) {
            if (++packSyncWait > 60) {
                // 同步超时（末影箱大概率为空 / 始终未同步）：明确判定「无可用盒」，置失败标志，
                // 交由上层干净停止/跳过，杜绝「静默返回 true → packFindActive 反复重开」死循环（2026-08-18 修复）。
                chat("§c[fuyi] 末影箱界面同步超时（可能为空箱），无法取出空潜影盒用于装盒打包。");
                packFindFailed = true;
                return true;
            }
            return false;
        }
        packSyncWait = 0;
        // ★2.6.103：已发出 QUICK_MOVE → 等源槽真的空；空了再算取到盒，绝不靠客户端预测直接宣布成功。
        if (packFindSrc >= 0) {
            ItemStack now = handler.getSlot(packFindSrc).getItem();
            if (!isShulkerBox(now)) {
                if (++packFindConfirm < 2) return false;   // 再等两下，防服务端拒收后槽被纠正回来
                int found = -1;
                for (int k = 0; k < player.getInventory().getContainerSize(); k++) {
                    if (isShulkerBox(player.getInventory().getItem(k))
                            && !packFindBoxesBefore.contains(k)) {
                        found = k;
                        break;
                    }
                }
                if (found < 0) {
                    packFindFailed = true;
                    chat("§c[fuyi] 盒子已从末影箱移出，但背包里找不到落点（取盒未真正生效）");
                    return true;
                }
                packAllowed.clear();
                packAllowed.addAll(packFindAllowed);
                packFetchedSlot = found;
                packFindPulled = true;
                packAnyFound = true;
                if (packFindMark) LootBoxStore.markDesignated(client, "PACK_BOX_MARKERS");
                if (packFindMsg != null && !packFindMsg.isEmpty()) chat(packFindMsg);
                packFindSrc = -1;
                return true;
            }
            packFindConfirm = 0;
            // 源槽还在：这一下没生效 → 原地重发；仍不行则明确失败，交给外层跳过装盒。
            if (++packFindWait > 3) {
                if (packFindRetries < 2) {
                    packFindRetries++;
                    packFindWait = 0;
                    client.gameMode.handleContainerInput(handler.containerId, packFindSrc, 0,
                            ContainerInput.QUICK_MOVE, player);
                    return false;
                }
                packFindFailed = true;
                chat("§c[fuyi] 末影箱里的盒子取不出来（点击后源槽一直不空）");
                return true;
            }
            return false;
        }
        boolean hadDesignated = LootBoxStore.hasDesignated(client);
        java.util.Set<Item> remaining = lootTypesIn(handler);
        if (remaining.isEmpty()) {
            return true;   // 背包里已经没有待装盒的战利品
        }
        if (cur.sub == 0) {
            // ★2.6.104（用户 2026-10-21 原话："装进其他有食物，任意只有食物的盒。若是没有就装进附魔金盒。"）：
            //   **食物类战利品（金胡萝卜/烤马铃薯…）优先装进「纯食物盒」** —— 末影箱里任意一只"盒内全是食物"
            //   的盒子（{@link #shulkerContainsFood}），但**不含「附魔金盒」**（含标记物那只）。
            //   找不到纯食物盒就不在这里装 → 落到下面第二遍「战利品盒 / 附魔金盒」（用户口径）。
            //   附魔金苹果本身虽可食，但它是「附魔金盒」的标记物，**不算食物**（否则会被塞进食物盒）——
            //   见 {@link #foodOf}。
            java.util.Set<Item> foodLeft = foodOf(remaining);
            if (!foodLeft.isEmpty()) {
                for (int i = cur.idx; i < 27; i++) {
                    ItemStack s = handler.getSlot(i).getItem();
                    if (!isShulkerBox(s) || isFullShulker(s)) continue;
                    if (shulkerContainsPackMarker(s)) continue;   // 附魔金盒：只有没有纯食物盒时才用它（第二遍）
                    if (!shulkerContainsFood(s)) continue;        // 必须整盒都是食物（混了战利品的不算纯食物盒）
                    int dst = firstEmptyBackpackSlotNot0(handler);   // ★2.3.42：跳过快捷栏第 1 格（镐位）
                    if (dst < 0) {
                        chat("§c[fuyi] 无法取出食物潜影盒：玩家背包无空位（丢弃阶段可能未腾出足够空间）");
                        packFindFailed = true;
                        return true;
                    }
                    StringBuilder whatFood = new StringBuilder();
                    for (Item it : foodLeft) {
                        if (whatFood.length() > 0) whatFood.append(' ');
                        whatFood.append(new ItemStack(it).getHoverName().getString());
                    }
                    return startPackMove(handler, i, dst, foodLeft,
                            "§a[fuyi] 装盒：食物「" + whatFood + "」装进纯食物盒（末影箱第 " + (i + 1) + " 格）。",
                            false);
                }
            }
            cur.sub = 1; cur.idx = 0; return false;
        }
        if (cur.sub == 1) {
            // 第一遍（非食物）：专用盒 —— 盒里**已经装着**还没装完的某类战利品，就把那一类装进这只盒。
            // ★2.6.93 用户口径：有单独盒的放进单独盒（按盒内现有东西认），没有的才进战利品盒。
            // 含标记物的「战利品盒」留到第二遍做兜底，不在这里抢专用盒的名额。
            // ★2.6.104：食物不在这里认领（见上）；没有纯食物盒的食物直接进战利品盒/附魔金盒。
            java.util.Set<Item> nonFood = nonFoodOf(remaining);
            if (nonFood.isEmpty()) { cur.sub = 2; cur.idx = 0; return false; }
            for (int i = cur.idx; i < 27; i++) {
                ItemStack s = handler.getSlot(i).getItem();
                if (!isShulkerBox(s) || isFullShulker(s)) continue;
                boolean markerBox = shulkerContainsPackMarker(s);   // 含标记物 = 附魔金苹果盒
                java.util.Set<Item> hit = contentsHit(s, nonFood);
                if (hit.isEmpty()) continue;
                // ★2.6.248：含标记物的盒子**只在认领 EGA 这一类时**参与第一遍；
                //   别的类别不许借它当专用盒（它同时是共享战利品盒，第二遍还要用）。
                if (markerBox && !(hit.size() == 1 && hit.contains(Items.ENCHANTED_GOLDEN_APPLE))) continue;
                int dst = firstEmptyBackpackSlotNot0(handler);   // ★2.3.42：跳过快捷栏第 1 格（镐位）
                if (dst < 0) {
                    chat("§c[fuyi] 无法取出专用潜影盒：玩家背包无空位（丢弃阶段可能未腾出足够空间）");
                    packFindFailed = true;
                    return true;
                }
                StringBuilder what = new StringBuilder();
                for (Item it : hit) {
                    if (what.length() > 0) what.append(' ');
                    what.append(new ItemStack(it).getHoverName().getString());
                }
                // ★2.6.96：发三连点并当场播报（不再等所谓服务端回执，理由见字段注释）。
                return startPackMove(handler, i, dst, hit,
                        "§a[fuyi] 装盒：末影箱第 " + (i + 1) + " 格的盒子已经装着「" + what + "」，这一批装进这只专用盒。",
                        false);
            }
            cur.sub = 2; cur.idx = 0; return false; // 第一遍扫完，进入第二遍
        }
        if (cur.sub == 2) {
            // ★2.6.232（用户规则：哪个盒里只有什么就放什么）：先给这一类找/开一只**空盒**做专用盒；
            //   原来这里直接进共享战利品盒 → 多种类型混进同一只盒（紫水晶+回响+瓶子）。
            // ★2.6.238（⑤ 装盒混装）：这只新开的空盒**只装一类**，不是"剩下的全倒进去"。
            //   原来这里把 `remaining`（= 剩下**所有**战利品类）传给 startPackMove，于是
            //   "这一类还没有专用盒 → 取空盒" 一执行，紫水晶/回响/瓶子…全被塞进同一只新盒 ——
            //   实跑 2026-11-02 22:49:59 这句之后就开始混装（用户报"明明都有独立盒却混装"）。
            //   现在先挑定一类单独成盒，下一轮自然轮到下一类。
            java.util.Set<Item> oneKind = nonFoodOf(remaining);
            if (!oneKind.isEmpty()) {
                Item only = oneKind.iterator().next();
                for (int i = cur.idx; i < 27; i++) {
                    ItemStack s = handler.getSlot(i).getItem();
                    if (isShulkerBox(s) && isEmptyShulker(s)) {
                        int dstNew = firstEmptyBackpackSlotNot0(handler);
                        if (dstNew >= 0) {
                            return startPackMove(handler, i, dstNew, java.util.Set.of(only),
                                "§a[fuyi] 装盒：「" + new ItemStack(only).getHoverName().getString()
                                    + "」还没有专用盒 → 取空盒（第 " + (i + 1) + " 格）当它的专用盒。", false);
                        }
                        break;
                    }
                }
            }
            // 第二遍：战利品盒 —— 优先取含标记物的指定盒（跨 run 复用同一盒）。用户口径：食物没纯食物盒也进这里。
            for (int i = cur.idx; i < 27; i++) {
                ItemStack s = handler.getSlot(i).getItem();
                if (isShulkerBox(s) && shulkerContainsPackMarker(s) && !isFullShulker(s)) {
                    int dst = firstEmptyBackpackSlotNot0(handler);   // ★2.3.42：跳过快捷栏第 1 格（镐位）
                    if (dst < 0) {
                        chat("§c[fuyi] 无法继续取出战利品盒：玩家背包无空位（丢弃阶段可能未腾出足够空间）");
                        packFindFailed = true;
                        return true;
                    }
                    // ★2.6.96：发三连点并当场播报（不再等所谓服务端回执，理由见字段注释）。
                    return startPackMove(handler, i, dst, remaining,
                            "§a[fuyi] 装盒：这批东西在末影箱里没有专用盒，装进战利品盒（第 " + (i + 1) + " 格）。",
                            false);
                }
            }
            cur.sub = 3; cur.idx = 0; return false; // 没有指定盒 → 进入第三遍找空盒
        }
        // 第三遍：没有指定盒才取一个空盒，并标记为新的战利品盒。
        for (int i = cur.idx; i < 27; i++) {
            ItemStack s = handler.getSlot(i).getItem();
            if (isShulkerBox(s) && isEmptyShulker(s)) {
                int dst = firstEmptyBackpackSlotNot0(handler);   // ★2.3.42：跳过快捷栏第 1 格（镐位）
                if (dst < 0) {
                    chat("§c[fuyi] 无法继续取出空潜影盒：玩家背包无空位（丢弃阶段可能未腾出足够空间）");
                    packFindFailed = true;
                    return true;
                }
                // ★2.6.96：发三连点并当场播报 + 更新指定盒记录（不再等所谓服务端回执）。
                String msg = hadDesignated
                        ? "§e[fuyi] 之前的指定盒已不在末影箱内，使用此空盒作为新的战利品盒（已更新 fuyi/lootbox.json）。"
                        : "§a[fuyi] 未发现战利品盒，已使用空盒并标记为新的战利品盒（按账号记录于 fuyi/lootbox.json）。";
                return startPackMove(handler, i, dst, remaining, msg, true);
            }
        }
        chat("§c[fuyi] 末影箱内既无战利品盒、也无空潜影盒，无法打包战利品（请确保末影箱里放有空盒用于装战利品）"
                + (hadDesignated ? "（之前标记的指定盒已不在末影箱内）" : ""));
        packFindFailed = true;
        return true;
    }

    /**
     * ★2.6.94/2.6.96：发出「末影箱第 src 格盒子 → 背包 dst 格」的三连点，**当场**算本次取盒完成
     * （一次开箱只搬一只盒），并记下 dst 对应的背包槽供 {@link #packTick} 直接使用。
     *
     * <p>为什么不等服务端回执：见 2.6.96 字段注释 —— 1.21.8 的槽位同步是哈希比对式的，
     * 客户端预测与服务端结果一致时服务端一个包都不发，等回执等于把「成功」判成「失败」。
     */
    private boolean startPackMove(AbstractContainerMenu handler, int src, int dst,
                                  java.util.Set<Item> allowed, String msg, boolean markDesignated) {
        // ★2.6.103：和古城开箱一样，一次 QUICK_MOVE 把整盒搬走；先返回 false 让屏幕保持打开，
        //   下一拍确认「源槽真的空了」再算成功。旧的三段 PICKUP 在 22:43:27 实跑里预测成功、
        //   实际盒子没进背包，随后报「背包中找不到已用潜影盒」，战利品盒根本没用上。
        packFindSrc = src;
        packFindWait = 0;
        packFindConfirm = 0;
        packFindRetries = 0;
        packFindAllowed = new java.util.HashSet<>(allowed);
        packFindMsg = msg;
        packFindMark = markDesignated;
        packFindBoxesBefore.clear();
        for (int k = 0; k < player.getInventory().getContainerSize(); k++) {
            if (isShulkerBox(player.getInventory().getItem(k))) packFindBoxesBefore.add(k);
        }
        client.gameMode.handleContainerInput(handler.containerId, src, 0, ContainerInput.QUICK_MOVE, player);
        return false;
    }

    /** 把玩家背包（27..62）中**属于这只盒**的战利品装进潜影盒（0..26）。先 mergeItemInInv 合并背包同类腾空位，
     *  再把战利品槽 → 盒内「同物未满槽（优先）或空槽」搬完（同一次 operate 调用内连发，绝不跨 tick）。
     *  优先合并到盒内已有的同物槽，确保同一物品尽量集中到一格，而不是散落多个格子（用户反馈的「没合并到一格」）。
     *  ★2.6.93：只搬 {@link #packAllowed} 里的类别 —— 专用盒只装它那一类，战利品盒装没有专用盒的那些。 */
    private boolean scanPack(AbstractContainerMenu handler, OpCursor cur) {
        // 阶段 A：逐个 target 合并玩家背包同类腾空位（每个 target 一次调用，降低单 tick 发包）。
        java.util.List<Item> targets = new java.util.ArrayList<>(packAllowed);
        if (cur.sub < targets.size()) {
            mergeItemInInv(client, player, handler, targets.get(cur.sub));
            cur.sub++;
            return false; // 让出本 tick，下 tick 再合并下一个 target
        }
        // 阶段 B：装盒，一次 QUICK_MOVE 搬一个战利品槽；等源槽真空了再搬下一个。
        // ★2.6.103：旧写法用三段 PICKUP（拿起→放到预算槽→再点源槽），预测成功但服务端没认时，
        //   背包里的战利品没减少，盒子被原样放回，下一轮又选中同一只盒 —— 实跑里就是「同一只
        //   附魔之瓶盒被取了两次」。QUICK_MOVE 是古城开箱一直在用的整组搬法，成功判据也直接：源槽空。
        if (packQuickSrc >= 0) {
            ItemStack now = handler.getSlot(packQuickSrc).getItem();
            boolean still = !now.isEmpty() && packAllowed.contains(now.getItem());
            if (!still) {
                if (++packQuickConfirm < 2) return false;   // 再等两下，防服务端拒收后槽被纠正回来
                cur.idx = packQuickSrc + 1;
                packQuickSrc = -1;
                packQuickConfirm = 0;
                packQuickWait = 0;
                packQuickRetries = 0;
                return false; // 下一拍继续搬下一槽
            }
            packQuickConfirm = 0;
            if (++packQuickWait > 3) {
                if (packQuickRetries < 2) {
                    packQuickRetries++;
                    packQuickWait = 0;
                    client.gameMode.handleContainerInput(handler.containerId, packQuickSrc, 0,
                            ContainerInput.QUICK_MOVE, player);
                    return false;
                }
                // 点了多次还不进盒：多半盒已满/该槽无法整组搬 → 结束本次装盒，外层会换盒或收尾。
                packQuickSrc = -1;
                return true;
            }
            return false;
        }
        for (int i = Math.max(cur.idx, 27); i <= 62; i++) {
            ItemStack s = handler.getSlot(i).getItem();
            if (!s.isEmpty() && packAllowed.contains(s.getItem())) {
                packQuickSrc = i;
                packQuickWait = 0;
                packQuickConfirm = 0;
                packQuickRetries = 0;
                client.gameMode.handleContainerInput(handler.containerId, i, 0, ContainerInput.QUICK_MOVE, player);
                return false; // 等源槽真空
            }
        }
        return true;
    }

    /** 在 handler [min,max] 内找一个「同物且未满」的槽（用于装盒时把同类物品合并到同一格）。无则 -1。 */
    private static int findMergeSlot(AbstractContainerMenu h, int min, int max, Item item) {
        for (int i = min; i <= max; i++) {
            ItemStack st = h.getSlot(i).getItem();
            if (!st.isEmpty() && st.is(item) && st.getCount() < st.getMaxStackSize()) {
                return i;
            }
        }
        return -1;
    }

    /** 装盒完成后，把背包（27..62）里「所有」潜影盒搬回末影箱空槽（0..26）。
     *  对齐 RustElytraClient（1076-1078：取物/装盒后盒须还回末影箱），否则盒会一直留在背包。
     *  屏幕刚打开、handler 同步后，同一次 operate 调用内连发完所有三段式 PICKUP（绝不跨 tick）。 */
    private boolean scanReturnAllShulkers(AbstractContainerMenu handler, OpCursor cur) {
        // ★ 修复「还盒场景 containerSynced 永远 false → 40 tick 屏超时 (2.0.86)」：
        //   containerSynced 要求「末影箱 0..26 任一槽非空」才视为同步，但「还盒」场景末影箱本身
        //   就是空的（我们要往里放）→ 永远 false → packSyncWait 涨到 60 → 期间 doActive 早 40 tick
        //   就强关屏 → 一次搬运都没发生 → 末影箱仍在 → 后续 BREAK 阶段被误判完成（doMine 修复后
        //   兜底手动挖掘仍能挖回，但开屏超时会导致 placedEnderChest 误置空 + placed 丢失）。
        //   还盒场景的「同步」只需「handler 已从 playerScreenHandler 切到容器界面」即可开始搬运——
        //   doOpen 已确保进入 ACTIVE 时 handler 是 GenericContainerScreenHandler / ShulkerBoxScreenHandler。
        if (handler == null
                || handler == client.player.inventoryMenu
                || handler.containerId == 0) {
            if (++packSyncWait > 60) return true; // 极端：handler 一直没切到容器界面，按老逻辑兜底
            return false;
        }
        packSyncWait = 0;
        // ★ 清掉上一轮遗留、且不是潜影盒的光标物品，避免干扰下方 move3：光标非空时 move3 的
        //   PICKUP 语义错乱，导致潜影盒搬不进末影箱、且 finishStashStep 扫不到光标上的盒（真根因）。
        if (!handler.getCarried().isEmpty() && !isShulkerBox(handler.getCarried())) {
            int back = firstEmptyBackpackSlotNot0(handler);   // ★2.3.42：跳过快捷栏第 1 格（镐位）
            if (back >= 0) {
                client.gameMode.handleContainerInput(handler.containerId, back, 0, ContainerInput.PICKUP, player);
                return false;
            }
        }
        // ★ 真根因修复(2.0.87)：源只扫「背包(27..62)」，末影箱(0..26)只当目的地。
        //   旧逻辑从 cur.idx(=0) 扫到 62，把「末影箱里已有的盒(0..26)」也当源搬到另一末影箱空槽
        //   → 每 tick 把一个箱里盒挪到新空格、新格仍在 0..26、下轮又被当源再搬 → 箱内盒在格间无限互搬
        //   （用户实测：开箱后箱内盒被反复拿上光标又放回），cur.idx 永远到不了 27，backpack 里真要还的
        //   盒纹丝不动。故源区间强制从 27 起，箱里已有的盒一律不动。
        for (int i = Math.max(cur.idx, 27); i <= 62; i++) {
            ItemStack s = handler.getSlot(i).getItem();
            if (isShulkerBox(s)) {
                int dst = firstEmptySlot(handler, 0, 26);
                if (dst < 0) {
                    chat("§c[fuyi] 末影箱已满，无法放回所有潜影盒（其余留在背包）");
                    return true;
                }
                move3(client, player, handler, i, dst);
                cur.idx = i + 1;
                return false; // 只搬一个盒，下次续
            }
        }
        // ★ 处理残留在光标上的潜影盒（装盒/取物阶段 move3 序列可能遗留）：直接放下到末影箱空槽。
        if (isShulkerBox(handler.getCarried())) {
            int dst = firstEmptySlot(handler, 0, 26);
            if (dst >= 0) {
                client.gameMode.handleContainerInput(handler.containerId, dst, 0, ContainerInput.PICKUP, player);
                return false; // 放下后继续检查，避免漏放
            }
        }
        return true;
    }

    /** 收集 handler [min,max] 内为空的屏幕槽（仅在屏幕刚打开、状态准确时调用一次）。 */
    private static java.util.List<Integer> collectEmptySlots(AbstractContainerMenu h, int min, int max) {
        java.util.List<Integer> out = new ArrayList<>();
        for (int i = min; i <= max; i++) {
            if (h.getSlot(i).getItem().isEmpty()) out.add(i);
        }
        return out;
    }

    /** 取 handler [min,max] 内第一个为空屏幕槽；无则 -1。 */
    private static int firstEmptySlot(AbstractContainerMenu h, int min, int max) {
        for (int i = min; i <= max; i++) {
            if (h.getSlot(i).getItem().isEmpty()) return i;
        }
        return -1;
    }

    /**
     * ★2.3.42（用户要求 2："任何要使用的物品、要放置的物品，都换到除了第一格之外的格子防止干扰镐子"）：
     * 玩家背包（屏幕槽 27..62）里第一个**空槽**，但**跳过屏幕槽 54 = 快捷栏第 1 格（inventory index 0）**。
     *
     * <p>27 槽容器（末影箱/潜影盒）的玩家侧槽位布局：27..53 = 背包 9..35（主库存）、54..62 = 快捷栏 0..8；
     * 故 54 就是第 1 格。原来 {@code firstEmptySlot(handler, 27, 62)} 在背包满时会返回 54 →
     * 潜影盒/补给物落进第 1 格、把镐子顶走。这里改成 27..53 然后 55..62（先背包、再快捷栏 2~9 格），
     * 与用户给的优先顺序一致；第 1 格永远不参与。
     */
    private static int firstEmptyBackpackSlotNot0(AbstractContainerMenu h) {
        int s = firstEmptySlot(h, 27, 53);
        return (s >= 0) ? s : firstEmptySlot(h, 55, 62);
    }

    /** 容器（0..26）是否已从服务端同步：任一槽非空即认为已同步。对齐 RustElytraClient 的
     *  ContainerScreenChecker.anyNonEmpty——屏幕刚打开时内容可能滞后 1~2 tick，须等同步再搬运，
     *  否则会基于空 handler 建空计划、什么都没拿就关屏（表现即"盒里还有却不拿/报不足"）。 */
    private static boolean containerSynced(AbstractContainerMenu h) {
        for (int i = 0; i < 27; i++) {
            if (!h.getSlot(i).getItem().isEmpty()) return true;
        }
        return false;
    }

    /**
     * ★2.6.237（④ 光标残留→先放回再关屏）：把光标上的东西**放回玩家背包**（能合并就合并，否则放空格）。
     *
     * <p>为什么必须补这一下：容器界面关闭的那一刻，**光标上的东西会被原版丢在脚边地上**。旧流程里
     * 三连 PICKUP 只要有一下被拒收/错位，光标就留着东西，随后关屏 → 物品掉在地上，而**没有任何
     * "丢弃"日志**（不是本 mod 的丢弃代码干的，所以查不到）。2026-11-02 19:19 / 19:51 实跑就抓到
     * 光标上挂着物品/潜影盒的瞬间。
     *
     * <p>只在"一次搬运做完、光标本该是空的却还有东西"时调用 —— **不做每拍清理**：搬运途中光标本来
     * 就必须是非空的，每拍清会打断三连点。背包确实无处可放时什么都不做（不丢、不倒），由调用方按原逻辑报失败。
     */
    private static void putCursorBack(Minecraft client, LocalPlayer p, AbstractContainerMenu h) {
        if (client.gameMode == null || h == null || p == null) return;
        ItemStack cur = h.getCarried();
        if (cur.isEmpty()) return;
        // ① 先找能合并的同类槽（容器界面里玩家背包是 27..62）
        for (int s = 27; s < 63; s++) {
            ItemStack st = h.getSlot(s).getItem();
            if (!st.isEmpty() && ItemStack.isSameItemSameComponents(st, cur)
                    && st.getCount() < st.getMaxStackSize()) {
                client.gameMode.handleContainerInput(h.containerId, s, 0, ContainerInput.PICKUP, p);
                if (h.getCarried().isEmpty()) return;
            }
        }
        // ② 再找空格放
        for (int s = 27; s < 63; s++) {
            if (h.getSlot(s).getItem().isEmpty()) {
                client.gameMode.handleContainerInput(h.containerId, s, 0, ContainerInput.PICKUP, p);
                return;
            }
        }
    }

    /** 三段式 PICKUP（对齐 RustElytraClient 的 PutOutSupply）：从 src 拿起 → 放到 dst（真实空槽，
     *  合并/交换由服务端按权威状态处理）→ 若 src 残留则拿回。dst 必须是真实空槽，避免 Grim 吞 QUICK_MOVE 与跨 tick 缓存 bug。
     *  ★2.6.237：收尾把残留光标放回背包（④），别让它跟着关屏掉到地上。 */
    private static void move3(Minecraft client, LocalPlayer p, AbstractContainerMenu h, int src, int dst) {
        client.gameMode.handleContainerInput(h.containerId, src, 0, ContainerInput.PICKUP, p);
        client.gameMode.handleContainerInput(h.containerId, dst, 0, ContainerInput.PICKUP, p);
        client.gameMode.handleContainerInput(h.containerId, src, 0, ContainerInput.PICKUP, p);
        putCursorBack(client, p, h);
    }

    /**
     * 从盒子槽 src（含 before≥need 个物品）精确拿出 need 个到玩家空槽 dst，盒内仅剩 (before-need) 个：
     *   1) PICKUP src      → 光标=before，盒 src 空
     *   2) PICKUP dst      → dst=before，光标空（整组搬入玩家）
     *   3) PICKUP dst      → 光标=before，dst 空（整组拿回光标）
     *   4) 右键盒 src ×excess → 光标每点回 1 个到盒 src，excess 次后盒 src=excess、光标=need
     *   5) PICKUP dst      → dst=need，光标空（完成）
     * 用于「只补足所需数量、多的不取」——避免一次性把盒内物品全搬空（用户反馈：烟花火箭应只补到三组）。
     */
    private static void extractExact(Minecraft client, LocalPlayer p, AbstractContainerMenu h, int src, int dst, int need) {
        if (need <= 0) return;
        int before = h.getSlot(src).getItem().getCount();
        if (before <= need) {
            move3(client, p, h, src, dst); // 整组都需拿走，直接三段式
            return;
        }
        int excess = before - need; // >0，需留回盒内
        client.gameMode.handleContainerInput(h.containerId, src, 0, ContainerInput.PICKUP, p); // 光标=before
        client.gameMode.handleContainerInput(h.containerId, dst, 0, ContainerInput.PICKUP, p); // dst=before
        client.gameMode.handleContainerInput(h.containerId, dst, 0, ContainerInput.PICKUP, p); // 光标=before，dst 空
        for (int k = 0; k < excess; k++) {
            client.gameMode.handleContainerInput(h.containerId, src, 1, ContainerInput.PICKUP, p); // 右键每次回 1 个到盒 src
        }
        client.gameMode.handleContainerInput(h.containerId, dst, 0, ContainerInput.PICKUP, p); // dst=need，完成
        putCursorBack(client, p, h);   // ★2.6.237 ④：精确拆分若中途被拒，残留光标先放回背包再关屏
    }

    /** 对齐 RustElytraClient.mergeItemInInv：把玩家背包（27..62）同类物品合并，腾出空槽。
     *  顺序扫描找可合并对（不排序、不重排槽位——用户明确要求放回盒时直接放进去、不要重新排序）。
     *  本 tick 内 handler 是滞后状态，加硬上限防意外死循环。 */
    private static void mergeItemInInv(Minecraft client, LocalPlayer p, AbstractContainerMenu handler, Item target) {
        int guard = 0;
        while (guard++ < 64) {
            int a = -1, b = -1;
            for (int i = 27; i < 63; i++) {
                ItemStack si = handler.getSlot(i).getItem();
                if (si.isEmpty() || si.getCount() >= si.getMaxStackSize() || !si.is(target)) continue;
                for (int j = i + 1; j < 63; j++) {
                    ItemStack sj = handler.getSlot(j).getItem();
                    if (sj.isEmpty() || !sj.is(target)) continue;
                    a = i; b = j; break;
                }
                if (a >= 0) break;
            }
            if (a < 0) break; // 没有可合并的同类对，无法腾出空槽
            client.gameMode.handleContainerInput(handler.containerId, a, 0, ContainerInput.PICKUP, p);
            client.gameMode.handleContainerInput(handler.containerId, a, 0, ContainerInput.PICKUP_ALL, p);
            client.gameMode.handleContainerInput(handler.containerId, a, 0, ContainerInput.PICKUP, p);
        }
        putCursorBack(client, p, handler);   // ★2.6.237 ④：合并动作同样是"经过光标"，收尾务必清干净
    }

    private int findEmptyBackpackShulker(LocalPlayer p) {
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (isShulkerBox(s) && isEmptyShulker(s)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 把背包里仍遗留的「所有潜影盒」全量还回末影箱，并把放置在世界的末影箱挖回背包。
     * 由 FINISH 阶段与对外 stashRemainingShulkers 共用：保证补给结束后潜影盒全部归位（用户要求）。
     * 返回 BUSY=进行中 / DONE=无待归还或已归还完毕 / STOP=出错（如无末影箱可取用）。
     */
    private Status finishStashStep() {
        this.client = client;
        this.player = client.player;
        if (player == null) return Status.STOP;
        // ★ 2.0.103：收尾前先扫描世界上遗留的潜影盒（取物界面被 40tick/100tick 强关屏而没走 BREAK→RECOVER 挖回，
        //   会留在世界上）。必须先把世界盒挖回背包，否则下面的 needReturn 只查背包/光标（世界盒查不到）→
        //   直接挖末影箱会把世界盒孤儿化（用户实测：先挖末影箱、没先挖食物潜影盒、再报无箱可还停止）。
        if (!finishWorldShulkerActive && !finishReturnActive && !finishBreakActive) {
            BlockPos worldShulker = ContainerAccess.findPlacedShulkerNear(client, player, 16);
            if (worldShulker != null) {
                finishAccess = new ContainerAccess(client);
                finishAccess.beginBreakAt(worldShulker, false, 12);
                finishWorldShulkerActive = true;
                chat("§e[fuyi] 收尾发现世界上遗留潜影盒，先挖回背包：" + worldShulker.toShortString());
                return Status.BUSY;
            }
        }
        if (finishWorldShulkerActive) {
            finishAccess.tick();
            if (finishAccess.isFail()) {
                chat("§c[fuyi] 挖回世界遗留潜影盒失败：" + finishAccess.failMessage() + "（继续常规收尾，该盒请手动处理）。");
                finishWorldShulkerActive = false;
            } else if (finishAccess.isDone()) {
                finishWorldShulkerActive = false;
                chat("§e[fuyi] 世界遗留潜影盒已挖回背包，继续收尾归还末影箱。");
                // 挖回后背包应有该盒，落到下面 needReturn 流程打开末影箱还回、最后才挖末影箱。
            }
            return Status.BUSY;
        }
        // ★ 2.0.256：世界无末影箱可取用时，就地放一个（放置完成后再走下面的 return → break 流程）。
        if (finishPlaceActive) {
            finishAccess.tick();
            if (finishAccess.isFail()) {
                chat("§c[fuyi] 收尾为还盒就地放置末影箱失败：" + finishAccess.failMessage()
                        + "（继续常规收尾，遗留盒请手动处理）。");
                finishPlaceActive = false;
                finishPlaceTries++; // ★ 2.0.256：计数，达上限后不再重放（防放置失败死循环）
                finishAccess = null;
                return Status.BUSY;
            }
            if (finishAccess.isDone()) {
                finishPlaceActive = false;
                placedEnderChest = finishAccess.placedPos();
                chat("§a[fuyi] 末影箱已就地放置，继续把遗留潜影盒还回。");
            }
            return Status.BUSY;
        }
        boolean needReturn = hasBackpackShulker(player) || isCursorShulker(client);
        boolean needRecover = placedEnderChest != null;
        if (!needReturn && !needRecover) return Status.DONE;
        if (!finishReturnActive && !finishBreakActive) {
            chat("§e[fuyi][入库诊断] backpackShulkers=" + countBackpackShulkers(player)
                    + " cursorShulker=" + isCursorShulker(client)
                    + " placedEnderChest=" + (placedEnderChest != null));
            finishAccess = new ContainerAccess(client);
            BlockPos ecRecover = placedEnderChest;
            if (ecRecover == null) {
                // ★ 2.0.102 修复「末影箱仍在世界上却假报已收回」：引用丢失（如 PACK 收尾曾置 null）时，
                //   绝不另放新箱（否则会孤儿化原箱、挖新箱假报成功）。改为到世界上找真正还躺着的末影箱。
                ecRecover = ContainerAccess.findPlacedEnderChestNear(client, player, 16);
            }
            if (ecRecover != null) {
                finishAccess.openAt(ecRecover,
                        (Predicate<ItemStack>) s -> isShulkerBox(s),
                        (Operator) (handler, cur) -> scanReturnAllShulkers(handler, cur), "末影箱", true);
            } else {
                // 世界上确实没有末影箱：若有遗留盒无法还，只能停止让用户手动处理；否则直接收完。
                if (hasBackpackShulker(player) || isCursorShulker(client)) {
                    // ★ 2.0.256（用户要求：解决「收尾入库潜影盒失败（无末影箱可取用）」）：
                    //   不再直接放弃——若背包里有末影箱，就地放一个把遗留盒还回（还完由下方 BREAK 统一挖回）。
                    if (finishPlaceTries < 3 && player.getInventory().countItem(Items.ENDER_CHEST) > 0) {
                        BlockPos sup = ContainerAccess.findSupportStrict3x3(client, player);
                        if (sup == null) sup = ContainerAccess.findSupport(client, player);
                        chat("§e[fuyi] 世界上无末影箱可取用，就地放置一个末影箱，用于还回 "
                                + countBackpackShulkers(player) + " 个遗留潜影盒。");
                        guardSlot0BeforeHold();   // ★2.3.42：换手前把选中槽挪离第 1 格（否则镐子被顶进背包）
                        finishAccess.begin(
                                (Predicate<ItemStack>) s -> s.is(Items.ENDER_CHEST),
                                (Operator) (handler, cur) -> true, "末影箱", true, false, sup);
                        finishPlaceActive = true;
                        return Status.BUSY;
                    }
                    lastFailMessage = "背包仍有 " + countBackpackShulkers(player) + " 个潜影盒未还回（"
                            + (finishPlaceTries >= 3 ? "就地放置末影箱连续失败 " + finishPlaceTries + " 次" : "世界与背包均无末影箱可用")
                            + "）";
                    chat("§c[fuyi] " + lastFailMessage + "，请手动放回。");
                    return Status.STOP;
                }
                return Status.DONE;
            }
            finishReturnActive = true;
            packSyncWait = 0;
            return Status.BUSY;
        }
        if (finishReturnActive) {
            finishAccess.tick();
            if (finishAccess.isFail()) {
                chat("§c[fuyi] 最终放回潜影盒失败：" + finishAccess.failMessage());
                lastFailMessage = finishAccess.failMessage();
                return Status.STOP;
            }
            if (finishAccess.isDone()) {
                finishReturnActive = false;
                if (placedEnderChest == null) {
                    placedEnderChest = finishAccess.placedPos(); // 记录刚放置的末影箱位置
                }
                if (placedEnderChest != null) {
                    finishAccess = new ContainerAccess(client);
                    finishAccess.beginBreakAt(placedEnderChest, true, 16);
                    finishBreakActive = true;
                }
            }
            return Status.BUSY;
        }
        if (finishBreakActive) {
            finishAccess.tick();
            if (finishAccess.isFail()) {
                chat("§c[fuyi] 最终收回末影箱失败：" + finishAccess.failMessage());
                lastFailMessage = finishAccess.failMessage();
                return Status.STOP;
            }
            if (finishAccess.isDone()) {
                finishBreakActive = false;
                // ★ 修复「方块未真正被挖掉却 placedEnderChest 置 null (2.0.86)」：
                //   旧逻辑无条件 placedEnderChest = null；doMine/doRecover 已修，但若 BREAK 走完仍
                //   出现方块在 placed 处没被挖掉（doRecover 异常路径），不能贸然置 null，否则下一轮
                //   又会放新末影箱（重复摆放）。硬校验：方块已消失才置 null，否则保留原引用（让玩家手动处理）。
                if (finishAccess.placedPos() != null
                        && client.level != null
                        && !client.level.getBlockState(finishAccess.placedPos()).isAir()) {
                    chat("§c[fuyi] 末影箱仍在位置 " + finishAccess.placedPos()
                            + " 未被挖回（BREAK 阶段完成但方块仍存在），保留 placedEnderChest 引用以便恢复。");
                    // 保留 placedEnderChest 不动；停止循环（手动处理）
                    return Status.STOP;
                }
                // ★2.6.233 根治：坐标只在那一格真的不是末影箱时才清（原来无条件清 → 收尾丢坐标、误判"没有箱子"）
                if (placedEnderChest != null && (this.client == null || this.client.level == null
                        || !this.client.level.getBlockState(placedEnderChest).is(net.minecraft.world.level.block.Blocks.ENDER_CHEST))) {
                    placedEnderChest = null;
                }
                // ★ 修复死循环(2026-08-17)：挖回末影箱后必须校验「背包里已无潜影盒」才算真正还完。
                //   旧逻辑仅 chat 一句就当成功，下一帧 hasBackpackShulker 仍 true → 又调 begin 放新末影箱 →
                //   开屏/还盒早退 → 又挖回 → chat → ... 死循环（截图实证：日志反复「末影箱已收回背包」）。
                //   此处硬校验：若背包里还有盒，禁止再 begin（不重开新末影箱），明确 STOP，让上层
                //   finishSupplyPostStash 进入 SUPPLY_OFFHAND / 下一阶段，遗留盒由玩家手动处理。
                if (hasBackpackShulker(player)) {
                    chat("§c[fuyi] 末影箱已收回但背包仍有 " + countBackpackShulkers(player)
                            + " 个潜影盒未还回（开屏错屏/末影箱已满/同步超时），停止循环，请手动放回。");
                    return Status.STOP;
                }
                chat("§a[fuyi] 末影箱已收回背包（潜影盒全部归位）。");
            }
            return Status.BUSY;
        }
        return Status.DONE;
    }

    /** 对外：补给收尾后由 AutoVaultRunner 在 SUPPLY_STASH 阶段调用，
     *  再次确认并把背包里仍遗留的潜影盒全量放回末影箱（FINISH 之后的双保险，用户明确要求）。 */
    public Status stashRemainingShulkers(Minecraft client) {
        this.client = client;
        this.player = client.player;
        guardSlot0DuringHold();   // ★2.3.42：这条路径不经过 tick()，HOLD 守卫要单独挂一次
        return finishStashStep();
    }

    /**
     * 每一样物品补给完的兜底（用户明确要求：每一样物品补给完就检测背包里是否有潜影盒，有就放回末影箱）。
     * 正常流程下 Fetch 的 RET 阶段已把借来的潜影盒还回末影箱；此处仅做「还完后再确认」的安全网——
     * 若 RET 因故遗漏（开屏错屏/末影箱满/同步异常），打开（已放置的）末影箱把背包皮潜影盒全量还回。
     * 仅做「还回」，绝不挖掉末影箱（末影箱由 FINISH 统一挖回）。返回 BUSY=进行中 / DONE=无需还或已还完。
     */
    private Status perItemReturnShulkers() {
        this.client = client;
        this.player = client.player;
        if (player == null) {
            return Status.DONE;
        }
        if (!hasBackpackShulker(player) && !isCursorShulker(client)) {
            return Status.DONE; // 背包无盒且光标无盒：无需处理（正常路径 RET 已还回）
        }
        if (perItemReturnActive) {
            perItemReturnAccess.tick();
            if (perItemReturnAccess.isFail()) {
                chat("§c[fuyi] 每样补给后还回潜影盒失败：" + perItemReturnAccess.failMessage() + "（继续后续补给）");
                lastFailMessage = perItemReturnAccess.failMessage();
                perItemReturnActive = false;
                perItemReturnAccess = null;
                return Status.DONE; // 失败不卡死，继续
            }
            if (perItemReturnAccess.isDone()) {
                // ★ 修复「前两个盒子必定回收不了」(2.0.84)：
                //   旧版只判断 isDone() 就走人，若 EC 开屏超时被强关（scanReturnAllShulkers 静默 return true），
                //   实际一个盒也没还回，背包仍有盒会被误判为「末影箱已满」交收尾处理，导致前 2 个 FETCH 借的盒永远留背包。
                //   正确做法：isDone 后必须再硬校验「背包是否还有盒」，有则重开末影箱（最多 4 次）把剩下的盒继续还回。
                if (hasBackpackShulker(player)) {
                    perItemReturnActive = false;
                    perItemReturnAccess = null;
                    if (perItemReturnRetries < PER_ITEM_RETURN_MAX_RETRIES) {
                        perItemReturnRetries++;
                        chat("§e[fuyi] 每样补给后还回潜影盒：检测到背包仍有 "
                                + countBackpackShulkers(player) + " 个未还回（可能 EC 开屏超时/同步异常），重试 "
                                + perItemReturnRetries + "/" + PER_ITEM_RETURN_MAX_RETRIES + "。");
                        // 不 return，继续往下走开新一次开屏
                    } else {
                        chat("§c[fuyi] 每样补给后还回潜影盒：已重试 " + PER_ITEM_RETURN_MAX_RETRIES
                                + " 次背包仍有 " + countBackpackShulkers(player)
                                + " 个未还回（末影箱满/同步异常），交由收尾阶段处理。");
                        perItemReturnRetries = 0;
                        return Status.DONE;
                    }
                } else {
                    perItemReturnActive = false;
                    perItemReturnAccess = null;
                    perItemReturnRetries = 0;
                    return Status.DONE;
                }
            } else {
                return Status.BUSY;
            }
        }
        if (placedEnderChest == null) {
            // 末影箱在背包：放一个（keepPlaced 常驻）再打开还回。
            guardSlot0BeforeHold();   // ★2.3.42：换手前把选中槽挪离第 1 格（否则镐子被顶进背包）
            perItemReturnAccess = new ContainerAccess(client);
            perItemReturnAccess.begin((Predicate<ItemStack>) s -> s.is(Items.ENDER_CHEST),
                    (Operator) (handler, cur) -> scanReturnAllShulkers(handler, cur), "末影箱", false, true);
        } else {
            perItemReturnAccess = new ContainerAccess(client);
            perItemReturnAccess.openAt(placedEnderChest,
                    (Predicate<ItemStack>) s -> isShulkerBox(s),
                    (Operator) (handler, cur) -> scanReturnAllShulkers(handler, cur), "末影箱", true);
        }
        perItemReturnActive = true;
        return Status.BUSY;
    }

    /** 玩家背包（0..35）里是否还留有任意潜影盒（用于 FINISH 最终兜底归还判断）。 */
    private boolean hasBackpackShulker(LocalPlayer p) {
        return countBackpackShulkers(p) > 0;
    }

    /** 玩家背包（0..35）里潜影盒总数（用于死循环修复的报错提示）。 */
    private int countBackpackShulkers(LocalPlayer p) {
        int n = 0;
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            if (isShulkerBox(p.getInventory().getItem(i))) n++;
        }
        return n;
    }

    /** 当前屏幕光标（手持/鼠标拿起）上是否残留潜影盒。装盒/取物阶段的 move3 序列若未清空光标，
     *  盒子会卡在光标上——hasBackpackShulker 扫不到光标，导致收尾阶段误判「背包无盒」而 DONE 漏还。 */
    private static boolean isCursorShulker(Minecraft client) {
        if (client.player == null) return false;
        AbstractContainerMenu h = client.player.containerMenu;
        return h != null && isShulkerBox(h.getCarried());
    }

    /** 背包里「已装入战利品且尚未装满」的潜影盒槽位（复用标记：有内容物且仍有空槽）。
     *  用于实现「第一次装盒后一直复用同一盒子，直到装满为止」。 */
    /** ★2.6.93：背包里「已经装着剩余某类战利品、且没装满」的盒子 —— 那就是那一类的专用盒；
     *  命中时把这一盒该收的类别写进 packAllowed。没有专用盒就返回 -1（交给末影箱那边按内容挑）。 */
    private int findActivePackBox(LocalPlayer p) {
        java.util.Set<Item> remaining = lootTypesIn(p);
        if (remaining.isEmpty()) return -1;
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (!isShulkerBox(s) || isFullShulker(s)) continue;
            java.util.Set<Item> hit = contentsHit(s, remaining);
            if (hit.isEmpty()) continue;
            packAllowed.clear();
            packAllowed.addAll(hit);
            return i;
        }
        return -1;
    }

    private static boolean shulkerContainsPackMarker(ItemStack s) {
        return DV.of(ShulkerBoxReader.class).getItems(s).stream()
                .anyMatch(st -> PACK_BOX_MARKERS.contains(st.getItem()));
    }

    private static boolean isFullShulker(ItemStack s) {
        for (ItemStack st : DV.of(ShulkerBoxReader.class).getItems(s)) {
            if (st.isEmpty()) return false; // 还有空槽 → 没满
        }
        return true;
    }

    /**
     * 点2：在玩家附近（半径 6、纵向 ±2）扫描「仍留在世界上的潜影盒方块」（未被收回背包的）。
     * 用于打包收尾时兜底回收——若正常 ContainerAccess 回收失败导致潜影盒遗落，这里用男中音 #mine 补挖回。
     * 任何 ShulkerBoxBlock 实例（含 16 种染色 + 未染色）都会被识别。
     */
    private BlockPos findLeftoverShulkerBlock() {
        if (client.level == null || player == null) {
            return null;
        }
        BlockPos origin = player.blockPosition();
        int r = 6;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (client.level.getBlockState(p).getBlock() instanceof ShulkerBoxBlock) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    /**
     * 收尾清扫：在玩家周围（半径 radius 立方）扫描「仍留在世界上的潜影盒方块」，返回离玩家最近的那个坐标；
     * 找不到返回 null。任何 ShulkerBoxBlock 实例（含 16 种染色 + 未染色）都会被识别——用户明确要求
     * 「潜影盒加所有的染色版本」都纳入清扫。跳过玩家自身占据的两格（无法挖、且非遗落盒）。
     */
    private BlockPos sweepFindShulker(int radius) {
        if (client.level == null || player == null) {
            return null;
        }
        BlockPos origin = player.blockPosition();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (p.equals(origin) || p.equals(origin.above())) {
                        continue; // 跳过玩家自身占据两格（非遗落盒、且无法挖）
                    }
                    if (client.level.getBlockState(p).getBlock() instanceof ShulkerBoxBlock) {
                        double d = player.distanceToSqr(p.getCenter());
                        if (d < bestD) {
                            bestD = d;
                            best = p;
                        }
                    }
                }
            }
        }
        return best;
    }

    private boolean hasLootInBackpack(LocalPlayer p) {
        // 仅查 0..35（主库存 + 快捷栏）：与 scanPack 能装盒的屏幕槽 27..62（= 背包 0..35）严格对齐，
        // 绝不碰盔甲(36..39)/副手(40)。否则战利品卡在副手/盔甲时 hasLootInBackpack 恒真、scanPack 却装不进，
        // 导致「放盒→开盒→空转→挖回」无限循环（2026-08-18 修复）。
        for (int i = 0; i <= 35; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (!s.isEmpty() && loot().contains(s.getItem())) {
                return true;
            }
        }
        return false;
    }

    /** 收集待丢弃槽位（已排除 baseline 起点物品），供 DROP 阶段分批次丢弃。
     *  仅扫描 0..35（背包主库存 + 快捷栏），绝不碰 armor/offhand 槽（36..40），否则 THROW 会丢装备。
     *  ★ 2.0.321（用户报「开启功能时背包里的铁砧在自动补给时被丢掉」）：本方法原来只看
     *  {@code AutoVaultRunner.isKeepItem}，而 2.0.317 起「背包白名单」在**按开局数量**模式下是
     *  按额度判定的、并不在 isKeepItem 里 —— 于是补给阶段的跑远丢弃完全看不见这条白名单，
     *  开局带着的东西（铁砧等）会被当垃圾丢掉。现改为与自动宝库那两个丢弃循环走同一套额度。 */
    private void buildDropQueue() {
        dropQueue.clear();
        var inv = player.getInventory();
        carryBudget = AutoVaultRunner.buildCarryBudget(inv); // ★ 2.0.321：本次丢弃的「开局数量」保护额度
        for (int i = 0; i <= 35; i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty() || !isDiscard(s)) {
                continue;
            }
            if (AutoVaultRunner.carryKeepCovers(s, carryBudget)) {
                continue; // ★ 2.0.321：还在背包白名单的「开局数量」额度内 → 绝不丢（铁砧这类开局携带物）
            }
            dropQueue.add(i);
        }
    }

    // ------------------------------------------------------------------ shulker contents (read-only, via components)
    /** 是否潜影盒：直接按「物品对应的方块是否为 ShulkerBoxBlock」判定，覆盖全部 17 种染色盒（含未染色）。
     *  与 RustElytraClient 一致，比 ItemTags.SHULKER_BOXES 更可靠（不依赖标签映射）。 */
    private static boolean isShulkerBox(ItemStack s) {
        if (s.isEmpty() || !(s.getItem() instanceof BlockItem bi)) return false;
        return bi.getBlock() instanceof ShulkerBoxBlock;
    }

    /** 潜影盒是否为空：用 Component 内容拷贝到 27 槽列表后遍历非空，与 RustElytraClient 一致。
     *  container==null（全新空盒不带组件）视为空。 */
    private static boolean isEmptyShulker(ItemStack s) {
        for (ItemStack st : DV.of(ShulkerBoxReader.class).getItems(s)) {
            if (!st.isEmpty()) return false;
        }
        return true;
    }

    private static boolean shulkerContains(ItemStack s, Item item) {
        return DV.of(ShulkerBoxReader.class).getItems(s).stream().anyMatch(st -> st.is(item));
    }

    /** ★ 2.1.00：是否为「食物补给盒」——盒内所有非空物品均为食物（纯食物盒才算）。
     *  旧判定只看「含任意一个食物」：战利品盒里零星点缀的食物（金苹果/面包等）会被误判为食物盒取出
     *  （用户实测：误将战利品盒取出拿取食物）。纯食物盒判定排除一切混有战利品的盒子。 */
    private static boolean shulkerContainsFood(ItemStack s) {
        boolean hasFood = false;
        for (ItemStack st : DV.of(ShulkerBoxReader.class).getItems(s)) {
            if (st.isEmpty()) continue;
            if (!DV.of(FoodDetector.class).isFood(st)) return false; // 任一非食物 → 不是纯食物盒
            hasFood = true;
        }
        return hasFood;
    }

    /** 统计玩家背包(0..35，含快捷栏与主库存)中食物总数。 */
    private static int countFood(LocalPlayer p) {
        int c = 0;
        var inv = p.getInventory();
        for (int i = 0; i <= 35; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && DV.of(FoodDetector.class).isFood(s)) c += s.getCount();
        }
        return c;
    }

    /** 食物模式：把玩家背包里同种食物合并，腾出空槽（供从盒取食物）。 */
    private static void mergeFoodInInv(Minecraft client, LocalPlayer p, AbstractContainerMenu handler) {
        java.util.Set<Item> kinds = new java.util.LinkedHashSet<>();
        for (int i = 27; i < 63; i++) {
            ItemStack st = handler.getSlot(i).getItem();
            if (!st.isEmpty() && DV.of(FoodDetector.class).isFood(st)) kinds.add(st.getItem());
        }
        for (Item k : kinds) CitySupplyPack.mergeItemInInv(client, p, handler, k);
    }

    /** Read the non-empty slots of a shulker box. Read-only. */
    private static List<ItemStack> readShulker(ItemStack s) {
        List<ItemStack> out = new ArrayList<>();
        DV.of(ShulkerBoxReader.class).getItems(s).stream()
                .filter(st -> !st.isEmpty())
                .forEach(out::add);
        return out;
    }

    // ------------------------------------------------------------------ misc
    /** 是否应作为「不需要的物品」丢弃。
     *  规则（严格按用户「跑远丢弃、确认身上只有白名单物品」）：
     *   - 战利品（「拿取战利品」白名单里勾中的，将装盒打包）绝不丢；
     *   - 白名单物品（写死 + 标签 + /fuyi keep + 食物）绝不丢；
     *   - 其余（非白名单、非战利品，如挖出的石头/铜/生矿等废弃物）一律丢弃，以腾出背包空位，
     *     供之后从末影箱取出空潜影盒装盒。
     *  注意：★ 2.0.315 起 `AutoVaultRunner.isKeepItem` 内含「开局背包快照白名单(sessionCarryKeep)」
     *  （用户要求：开启功能时携带的物品本次会话不再当垃圾丢），所以补给 DROP 也会保留它们。
     *  历史提醒：若开局背包被「非战利品、非白名单」的携带物塞满，DROP 将腾不出空位、
     *  PACK 取不出空盒 → 走到 STOP（见类头停止条件）。这是用户明确选择的语义：自己的东西不丢；
     *  真遇到请先清空背包再开功能，或把该物品用 /fuyi keep 之外的规则另议。 */
    private boolean isDiscard(ItemStack s) {
        if (loot().contains(s.getItem())) {
            return false; // 战利品留着装盒，绝不丢
        }
        // ★① 垫方块：本轮选中的那一种（石头优先，其次原石）永远不在这里丢 —— 它由 discardTick
        //   按"保留 64 个、只丢多出来的"逐个修剪（见 isCityProtected 与 pillarExcessLeft）。
        //   没有选中另一种（例如身上有石头时的那堆原石）不在此列，按普通废弃物处理。
        // ★ 2.0.256：统一走 AutoVaultRunner.isKeepItem（写死白名单 + 标签匹配 + /fuyi keep 追加 + 食物规则）。
        //   旧实现在此又抄了一遍「食物」判定，且与 isKeepItem 同样把「未指定保留食物」当成「食物全丢」——
        //   两处逻辑还要人工保持同步，极易再漂移；现收敛为单一来源。
        return !isCityProtected(s);
    }

    private boolean hasMending(ItemStack s) {
        Holder<Enchantment> mending = DV.of(McApi.class).getMending(client.level.registryAccess());
        return EnchantmentHelper.getItemEnchantmentLevel(mending, s) > 0;
    }

    private void chat(String msg) {
        // ★2.6.98（用户要求："接下来的版本里，不再在聊天栏打印信息，而是转而在坐标的下方显示"）：
        //   补给进度不再发到聊天栏，只写日志文件；当前环节显示在右上角坐标下方。
        String m = msg.replace("[fuyi]", "[古城补给]");
        System.out.println("[fuyi-mod] " + m);
    }

    // ------------------------------------------------------------------
    // 补给前置自检：开始补给前一次性列出关键前置条件，便于玩家定位
    // 「不放置末影箱 / 箱子里没有盒子 / 没有镐」等失败原因。
    // ------------------------------------------------------------------
    private boolean hasEnderChestInBackpack(LocalPlayer p) {
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            if (p.getInventory().getItem(i).is(Items.ENDER_CHEST)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Fetch: pull `item` out of a shulker stored inside the ender chest.
    //   EC  : open ender chest, move a shulker containing `item` to the player
    //   SH  : open that shulker, move `item` to the player
    //   RET : open ender chest again, return the (now emptied) shulker
    // ★2.3.40 ③（用户："一次只能取一盒，一盒取完不够了，放回去然后取第二盒同种物品。"）：
    //   一盒不够（gained > 0 且 have < 目标）→ RET 放回后**回到 EC 再取下一盒**（同种物品优先），
    //   循环到补足 / 末影箱里没有更多含该物品的盒 / 达到 MAX_BOXES_PER_FETCH 上限；
    //   任何时刻背包里最多一盒「正在用的那一盒」。
    // EMPTY mode skips SH/RET and just moves an empty shulker out.
    // ------------------------------------------------------------------
    private final class Fetch {
        enum Result { BUSY, READY, STOP }

        private enum Mode { NORMAL, EMPTY }
        private enum Ph { INIT, EC, SH, RET, SWEEP, OK, FAIL }

        // 取物(scanShulkerExtract)是网络事务：发出 clickSlot 后本地背包需等服务端确认才更新。
        // SH 阶段 access.isDone() 后必须先等若干 tick 让本地背包同步，再读 count() 判定，
        // 否则会读到 0（竞态）→ 误报「仅0个需要N」→ 连锁「耗尽且无法补充」STOP（与「无法手持容器物品」同类 bug）。
        private static final int POST_SYNC_WAIT = 8;

        private Mode mode = Mode.NORMAL;
        private Item item;
        private int minHave;
        private boolean foodMode = false; // 食物模式：按「任意食物」补足，而非单一 Item
        /** 可选候选（例如某一种食物）：缺货只记录提示，不污染关键物资 stockShort。 */
        private boolean optionalStock = false;
        private Ph ph = null;
        private ContainerAccess access;
        // ============ ★2.6.23 项6 ============
        // 用户原话："补给阶段有盒子放置在世界上不挖掘就拿取下一个盒子"
        // ① 取下一盒之前先扫世界、发现遗留盒先挖回 → 新增 Ph.SWEEP（用独立的 sweepAccess，
        //    不与取物的 access 打架）；② 原来的守卫（还盒后数背包潜影盒）只看得见背包、看不见世界，
        //    补上世界盒这一路；③ SH/RET 各加探针心跳 —— 10/7 盒A(10:44:35)/盒C(10:44:49)
        //    既没有"取出 N 个"、也没有"已放回"、也没有"开盒失败"，说明存在静默卡点，日志必须能指出来。
        private ContainerAccess sweepAccess;    // 专挖"世界遗留潜影盒"，与取物的 access 分开
        private int sweepTicks = 0;
        private int shTicks = 0;                // 进入 Ph.SH 已多少 tick（探针心跳）
    /**
     * ★2.6.254（用户 2026-11-05 批准）：**取物的"待确认"记账。**
     *
     * <p>病根：`scanShulkerExtract` 发出 QUICK_MOVE 就 `cur.moved += inSlot` —— 点击是否真的把物品
     * 搬进背包，从来不核对。实跑 2026-11-04 08:29 三次"取出 64 个"、玩家身上 0 个；随后
     * "一盒不够 → 把这一盒还回末影箱"又把盒子（连里面的东西）搬回去，账面 192、实际 0。
     *
     * <p>现在：点击后记下"槽 + 点击前数量"，下一拍核对源槽是否真的空了/变少，确认后才记账。
     * 连续 {@link #SH_VERIFY_MAX_TRIES} 拍没减少 → 判"这一盒没取出东西"，不再假记账。
     */
    private int shVerifySlot = -1;
    private int shVerifyCount = 0;
    private int shVerifyTries = 0;
    private static final int SH_VERIFY_MAX_TRIES = 4;
        private int retTicks = 0;               // 进入 Ph.RET 已多少 tick（探针心跳）
        /** 我定的兜底：SH/RET/SWEEP 卡这么久（300 tick = 15 秒）就打心跳日志，绝不静默卡死。 */
        private static final int STUCK_TICKS = 300;
        private boolean found = false;
        private boolean shulkerSeen = false;
        private String failMsg = "";
        private Minecraft client;
        private LocalPlayer player;
        // 直接照搬 RustElytraClient 的搬运范式：屏幕刚打开、handler 同步后，在「同一次 operate 调用」
        // 内算好全部 (src,dst) 并连发三段式 PICKUP，绝不跨 tick、绝不缓存目标槽。
        // 屏幕刚打开时 handler 容器内容可能滞后 1~2 tick，故先等 containerSynced 再动手
        // （对齐 Rust 的 WaitForScreen + ContainerScreenChecker.anyNonEmpty）。
        private boolean noRoom = false;  // 找到了盒/物品但玩家背包无空位，无法搬运
        private int syncWait = 0;        // 等待容器同步的 tick 计数（防永久卡死）
        private int postWait = 0;        // 取物完成后等待本地背包同步的 tick 计数（防 count 竞态误判）
        /** ★2.6.99：EC 取盒后，等「盒真的进背包」的 tick 数；没进就绝不进入放置阶段。 */
        private int ecBoxWaitTicks = 0;
        /** ★2.6.101：EC 取盒改用「一次 QUICK_MOVE + 等源槽变空」，失败可原地重发。 */
        private int ecQuickSrc = -1;
        private int ecQuickWait = 0;
        private int ecQuickConfirmWait = 0;
        private int ecQuickRetries = 0;
        /** ★2.6.101：QUICK_MOVE 重发多次后源槽仍在 → 标记为「盒子取不出来」，走重开重试。 */
        private boolean ecMoveFailed = false;
        /** ★2.6.101：整个取盒步骤失败后重开末影箱再取的最大次数。 */
        private int ecFetchRetries = 0;
        private final java.util.Set<Integer> ecBoxSlotsBefore = new java.util.HashSet<>();

        // ================================================================
        // ★2.3.40 ③：一次只从末影箱取**一盒**；用它补够数量；一盒不够就把它放回末影箱、再取下一盒
        //   （同种物品优先，scanEcs 只挑含该物品的盒），循环到补足或没有更多盒。
        //   任何时刻背包里最多一盒「正在用的那一盒」（★2.3.48 起由 boxInBackpack/startReturnBox 硬保证）。
        //
        // ★2.3.48 更正引用（本节原来写着"用户原话：我发现你一次取出所有的盒子，比如我有三个盒子装了烟花，
        //   你就一次性把三盒全部取出来…"）：**该引用已撤下**。事实是：
        //   ① 这句话唯一的出处是本工程 `.workbuddy-ai/memory/MEMORY.md` 的 2.3.40 条（同轮我自己写的记录）；
        //   ② 全树穷尽搜索（所有文件类型）只有该处 + 本注释引用它，**没有任何原始会话/聊天记录**，
        //      daily log 那条也只是"用户原话见 MEMORY.md 2.3.40 条"的转指，不构成独立佐证；
        //   ③ 2026-09-26 用户当面否认下过该指令（"我绝对不可能下过这种指令"）。
        //   故不再把它当"用户原话"引用。**行为本身保留**：用户 2.3.48 的消息把"一次性取两个同种盒子"
        //   明确列为要修的问题，即"一次只取一盒"仍是他要的结果。
        // ================================================================
        private int boxesTaken = 0;               // 本次取物已经从末影箱取过几盒
        private int extractedTotal = 0;           // 本次取物跨盒累计取到多少个
        private int haveBeforeBox = 0;            // 开这一盒之前背包里已有多少个（算本盒贡献）
        private int haveAtFetchStart = 0;         // 本次 Fetch 启动时的实物基线
        private int targetHave = 0;               // 冻结目标 = 启动时数量 + 本次缺口
        private boolean targetReached = false;    // 只有实物达到冻结目标才算完成
        private boolean loopForMoreBox = false;   // 这一盒放回末影箱后是否要再取下一盒
        private int lastBoxEcSlot = -1;           // 上一盒是从末影箱哪个槽取出来的（日志用）
    /**
     * ★2.6.252：**本轮已经从末影箱取空过的槽**。选盒时跳过它们，避免"还回去→又取同一只空盒"，
     * 也避免把"又选到同一只"误判成"末影箱里没有别的盒"。
     * （上一版 2.6.251 用一个 `prevBoxEcSlot` 槽号相等就宣布"已取尽"，是错的判据，已删除。）
     */
    private final java.util.Set<Integer> ecExhaustedSlots = new java.util.HashSet<>();
        /** ★2.6.99：刚取出的盒子落在玩家背包的哪个**背包下标**（0..35）；SH 只放置这一盒。 */
        private int lastBoxDstInv = -1;
        // ★2.3.48：把"任何时刻背包里最多一盒"从"顺带做到"变成**硬不变量**（用户："一次性取两个同种盒子的问题依然存在"）。
        private boolean boxInBackpack = false;    // 本 Fetch 从末影箱取出的那一盒现在还在背包里（未还回）
        private boolean returnBeforeFail = false; // 还完盒再报 FAIL：失败路径也必须先还盒
        private int shulkerBaseline = 0;          // 本 Fetch 开始时装包里潜影盒的数量（用来验证"还盒真的生效"）
        /** 我定的硬上限：单次取物最多取 32 盒（防"盒内容一直不同步/贡献恒为 0"这类异常导致死循环）。 */
        private static final int MAX_BOXES_PER_FETCH = 32;

        void reset() {
            mode = Mode.NORMAL;
            item = null;
            minHave = 0;
            foodMode = false;
            optionalStock = false;
            ph = null;
            access = null;
            sweepAccess = null;   // ★2.6.23 项6
            sweepTicks = 0;
            shTicks = 0;
            retTicks = 0;
            found = false;
            shulkerSeen = false;
            failMsg = "";
            client = null;
            player = null;
            noRoom = false;
            syncWait = 0;
            postWait = 0;
            ecBoxWaitTicks = 0;
            ecQuickSrc = -1;
            ecQuickWait = 0;
            ecQuickConfirmWait = 0;
            ecQuickRetries = 0;
            ecMoveFailed = false;
            ecFetchRetries = 0;
            ecBoxSlotsBefore.clear();
            boxesTaken = 0;          // ★③
            ecExhaustedSlots.clear(); // ★2.6.252：新一轮取物，已取空的槽清空
            extractedTotal = 0;      // ★③
            haveBeforeBox = 0;       // ★③
            haveAtFetchStart = 0;
            targetHave = 0;
            targetReached = false;
            loopForMoreBox = false;  // ★③
            lastBoxEcSlot = -1;      // ★③
            lastBoxDstInv = -1;
            boxInBackpack = false;   // ★2.3.48
            returnBeforeFail = false;// ★2.3.48
            shulkerBaseline = 0;     // ★2.3.48
        }

        boolean finished() {
            return ph == Ph.OK || ph == Ph.FAIL;
        }

        /**
         * ★2.6.98：本 Fetch 已经启动、但还没到终态。
         *
         * <p>实跑取证（2026-10-20 20:32:04–20:32:11）：取附魔之瓶时，开盒那一步刚把瓶子搬进背包，
         * 外层 {@code REPAIR_FETCH} 的「身上已有瓶子 → 直接进修补」就先命中，**趁盒子界面还开着**
         * 跳进了 REPAIR。结果换鞘翅被「容器开着」挡回（40 次全 -1），丢瓶子的点击全是
         * 「Ignoring click in mismatching container」，鞘翅一格没修，5 秒后界面才被强关。
         * 修法：数量达标只在 Fetch **没启动**时当作「不用取」，启动后一律等它自己走到 READY/STOP。
         */
        boolean active() {
            return ph != null && ph != Ph.OK && ph != Ph.FAIL;
        }

        /** ★2.6.113：本 Fetch 的容器访问是否正处在 HOLD（外层每 tick 用它守住第 1 格镐位）。 */
        boolean holderInHold() {
            return inHold(access) || inHold(sweepAccess);
        }

        String failMessage() {
            return failMsg;
        }

        /** 食物模式入口：按「任意食物」补足到 minHave（多品种合计）。 */
        Result tickFood(Minecraft client, LocalPlayer p, int minHave) {
            this.foodMode = true;
            this.optionalStock = true;
            return tick(client, p, null, minHave);
        }

        /** 指定的可选物品：仍按具体 Item 取物，但缺货不算关键物资缺货。 */
        Result tickOptional(Minecraft client, LocalPlayer p, Item item, int minHave) {
            this.optionalStock = true;
            return tick(client, p, item, minHave);
        }

        Result tick(Minecraft client, LocalPlayer p, Item item, int minHave) {
            this.client = client;
            this.player = p;
            if (ph == null) {
                // 一轮取物的目标量必须冻结。外层每 tick 都会按“当前持有量”重算缺口；
                // 若这里跟着覆盖，取物过程中会把目标越改越小，最终把 0 贡献误判成成功。
                this.item = item;
                this.minHave = Math.max(0, minHave);
                this.haveAtFetchStart = foodMode ? countFood(p) : p.getInventory().countItem(item);
                this.targetHave = haveAtFetchStart + this.minHave;
                this.targetReached = this.minHave == 0;
                System.out.println("[取盒·目标] 启动：已有 " + haveAtFetchStart + "，本次缺口 "
                    + this.minHave + "，必须达到实物 " + targetHave + " 才算完成");
            // ★2.3.48：硬不变量 —— 背包里绝不能还躺着上一盒。上一轮若"还盒失败"（orphanBoxPending），
            //   这里就**不再取新盒**：否则这次取盒会变成"同时拿两个盒子"，正是用户报的那个问题。
            shulkerBaseline = countBackpackShulkers(p);
            // ★2.3.125-B（用户 2026-09-30："箱子里有附魔瓶你给我说没有？"）：
            //   **删掉"数量比本轮开始时多 ⇒ 就判定成孤儿盒 ⇒ 禁止取盒"这条数量推测** ——
            //   现场（`latest.log` 19:38:03）：本轮开始时背包 0 个潜影盒、取物时已有 2 个，于是这里把
            //   "**本轮自己**为装盒（战利品盒）从末影箱取出来、还穿在流程里的 2 个盒"当成"上一盒没还回"，
            //   拒绝取盒 → 直接报 `末影箱内无可用附魔之瓶` → **修补整段被跳过**（末影箱里其实有瓶子）。
            //   孤儿只信**显式状态**：只有"还盒真的失败/末影箱位置丢了/装盒跳过"那 3 处才置 `orphanBoxPending`；
            //   下面这段继续用这个标志把关（数量差不作为判据）。
            if (orphanBoxPending) {
                // ★2.3.48：判定"还有没有多出来的盒"必须用**本轮基线**（原来写 `shulkerBaseline == 0`，
                //   玩家自己随身带盒时那个条件永远不成立 → 会一直卡住），且玩家自己带的盒不算我们的。
                if (shulkersAtRoundStart < 0 || shulkerBaseline <= shulkersAtRoundStart) {
                    orphanBoxPending = false;   // 已经没有多出来的盒了（放回 / 入库 / 手动处理）→ 恢复取盒
                } else {
                    failMsg = "背包里还多着 " + (shulkerBaseline - shulkersAtRoundStart) + " 个潜影盒（现有 "
                            + shulkerBaseline + " 个，本轮开始 " + shulkersAtRoundStart
                            + " 个）→ 本次不再从末影箱取新盒，避免「一次性拿两个盒子」；收尾会再尝试还回";
                    ph = Ph.FAIL;
                    chat("§c[fuyi] " + failMsg);
                    return Result.STOP;
                }
            }
            // ★2.6.23 项6（用户原话："补给阶段有盒子放置在世界上不挖掘就拿取下一个盒子"）：
            //   取下一盒**之前**先扫末影箱周围，发现还插在世界上的潜影盒就先挖回来再开末影箱。
            //   原来只有收尾（finishStashStep:2002-2007）会回收世界盒，主流程的守卫（还盒后数背包）
            //   只看得见背包、看不见世界 —— 于是 SH 卡住时（10/7 盒A 10:44:35、盒C 10:44:49 两盒
            //   全程无"取出/已放回/开盒失败"任何日志）盒子留在地上，下一件补给照旧开末影箱取新盒。
            BlockPos leftOver = ContainerAccess.findPlacedShulkerNear(client, p, 16);
            if (leftOver != null) {
                sweepAccess = new ContainerAccess(client);
                sweepAccess.beginBreakAt(leftOver, false, 12);
                sweepTicks = 0;
                chat("§e[fuyi] 取下一盒之前，先挖回世界上遗留的潜影盒："
                        + leftOver.getX() + ", " + leftOver.getY() + ", " + leftOver.getZ());
                ph = Ph.SWEEP;
                return Result.BUSY;
            }
            ph = Ph.EC;
            return beginEcPhase();
        }
            switch (ph) {
                case EC -> {
                    access.tick();
                    if (access.isFail()) {
                        failMsg = access.failMessage();
                        if (found) {
                            // ★2.3.48：这一盒**已经**被搬进背包了（游标已 found）→ 同样必须先还盒再失败。
                            boxInBackpack = true;
                            chat("§c[fuyi] 取盒失败：" + failMsg + " → 先把这一盒还回末影箱再结束。");
                            if (!startReturnBox()) { ph = Ph.FAIL; return Result.STOP; }
                            returnBeforeFail = true;
                            return Result.BUSY;
                        }
                        ph = Ph.FAIL;
                        return Result.STOP;
                    }
                    if (access.isDone()) {
                        if (placedEnderChest == null) {
                            placedEnderChest = access.placedPos();
                        }
                    if (!found) {
                        if (ecMoveFailed) {
                            if (ecFetchRetries < 2) {
                                ecFetchRetries++;
                                found = false;
                                shulkerSeen = false;
                                noRoom = false;
                                ecBoxWaitTicks = 0;
                                chat("§e[fuyi] 盒子没取出来 → 重开末影箱再取一次（第 "
                                        + (ecFetchRetries + 1) + " 次）");
                                return beginEcPhase();
                            }
                            failMsg = "末影箱里的盒子连续 " + (ecFetchRetries + 1)
                                    + " 次都没取出来（点击后源槽一直不空）";
                            ph = Ph.FAIL;
                            chat("§c[fuyi] " + failMsg);
                            return Result.STOP;
                        }
                        if (noRoom) {
                            failMsg = "玩家背包无空位，无法取出含「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath()) + "」的潜影盒（请先丢弃废弃物腾出空间）";
                        } else if (shulkerSeen) {
                            failMsg = "末影箱内的潜影盒中未找到「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath())
                                    + "」（潜影盒里没有该物品）";
                        } else {
                            failMsg = "末影箱内没有任何潜影盒（补给物应装在末影箱内的潜影盒中）";
                        }
                        ph = Ph.FAIL;
                        chat("§c[fuyi] " + failMsg);
                        return Result.STOP;
                    }
                        // ★2.6.99（实跑取证 2026-10-20 21:57:05）：末影箱界面已经关了，
                        //   但盒子并没有真的进背包（背包潜影盒仍是 0），随后 SH 却照样去“放置”——
                        //   放的是背包里别的盒/客户端残留，服务端不认，最后报「无法放置末影箱」。
                        //   ★2.6.101（用户要求）：没进背包就重开末影箱再取（最多 3 轮），
                        //   绝不一次失败就收手，也绝不进放置阶段。
                        int nowBoxes = countBackpackShulkers(player);
                        if (nowBoxes <= shulkerBaseline) {
                            if (++ecBoxWaitTicks > 20) {
                                // ★2.6.101（用户要求）：没拿到就重开末影箱再取，不许一次失败就收手。
                                if (ecFetchRetries < 2) {
                                    ecFetchRetries++;
                                    ecBoxWaitTicks = 0;
                                    found = false;
                                    shulkerSeen = false;
                                    lastBoxEcSlot = -1;
                                    lastBoxDstInv = -1;
                                    chat("§e[fuyi] 盒子没进背包 → 重开末影箱再取一次（第 "
                                            + (ecFetchRetries + 1) + " 次）");
                                    return beginEcPhase();
                                }
                                failMsg = "取盒连续 " + (ecFetchRetries + 1) + " 次都没有真正进背包（背包潜影盒 "
                                        + nowBoxes + " 个，取盒前 " + shulkerBaseline
                                        + " 个）→ 不再做放置动作";
                                chat("§c[fuyi] " + failMsg);
                                ph = Ph.FAIL;
                                return Result.STOP;
                            }
                            return Result.BUSY;
                        }
                        ecBoxWaitTicks = 0;
                        if (mode == Mode.EMPTY) {
                            ph = Ph.OK;
                            return Result.READY;
                        }
                        // ★③ 一次只取一盒：这一盒已从末影箱搬到背包（scanEcs 只搬一个盒），记下计数与"开盒前有几个"
                        boxesTaken++;
                        boxInBackpack = true;   // ★2.3.48：从这一刻起本 Fetch 必须为这一盒负责（任何出口前都要还回）
                        haveBeforeBox = foodMode ? countFood(player) : player.getInventory().countItem(item);
                        chat("§b[fuyi] 取物：第 " + boxesTaken + " 盒（末影箱槽 " + lastBoxEcSlot + "）已取出，放入背包"
                                + "（一次只取一盒）；开盒前身上已有 " + haveBeforeBox + " 个「"
                                + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath()) + "」。");
                        // ★2.3.48（用户："把取盒变得和装盒标准一样"）：取盒的放置点走**和装盒同一个**标准
                        //   （以已放置的末影箱为中心、严格水平 ±1）。找不到就明确失败并先还盒，绝不再退化成
                        //   「以玩家为中心 ±3」——那正是 2026-09-26 实报"盒子跑到末影箱 8 格外"的原因。
                        // ★2.6.238（④ 修补被跳过）：进放置阶段之前**再确认一次盒子真的在背包里**。
                        //   实跑 2026-11-02 22:42:22 取了盒 → 22:42:24 `背包潜影盒=0` → SH 报
                        //   「背包中找不到「潜影盒」」→ 补附魔之瓶那一步整段被跳过 → 装备没修补；
                        //   22:50:18 同一句话又来一次（两次全没修）。这里不再硬着头皮往下走，
                        //   按"没进背包"重开末影箱再取（沿用 ecFetchRetries，最多 2 次）。
                        if (countBackpackShulkers(player) <= 0) {
                            if (ecFetchRetries < 2) {
                                ecFetchRetries++;
                                ecBoxWaitTicks = 0;
                                found = false;
                                shulkerSeen = false;
                                lastBoxEcSlot = -1;
                                lastBoxDstInv = -1;
                                boxesTaken = Math.max(0, boxesTaken - 1);
                                boxInBackpack = false;
                                chat("§e[fuyi] 取盒后背包里没有盒子 → 重开末影箱再取一次（第 "
                                        + (ecFetchRetries + 1) + " 次）");
                                return beginEcPhase();
                            }
                            failMsg = "取盒后背包里一直没有潜影盒（重试 " + ecFetchRetries
                                    + " 次）→ 不做放置动作";
                            chat("§c[fuyi] " + failMsg);
                            ph = Ph.FAIL;
                            return Result.STOP;
                        }
                        BlockPos boxSup = boxSupportAroundEc(client, player, "取盒");
                        if (boxSup == null) {
                            failMsg = "取盒：末影箱周围 8 格内找不到可放潜影盒的位置（严格 3×3）";
                            chat("§c[fuyi] " + failMsg + " → 先把这一盒还回末影箱，再结束本次取物。");
                            if (!startReturnBox()) { ph = Ph.FAIL; return Result.STOP; }
                            returnBeforeFail = true;
                            return Result.BUSY;
                        }
                        logBoxSpot("取盒", boxSup);
                        access = new ContainerAccess(client);
                        access.setPreferredSourceSlot(lastBoxDstInv);   // ★2.6.99：只放刚取出的这一盒
                        access.begin(
                                (Predicate<ItemStack>) s -> isShulkerBox(s) && (foodMode ? shulkerContainsFood(s) : shulkerContains(s, item)),
                                (Operator) (handler, cur) -> scanShulkerExtract(handler, cur), "潜影盒", false, false, boxSup);
                        shTicks = 0;
                        System.out.println("[取盒·探针] 进入 SH：第 " + boxesTaken + " 盒，盒子落在 "
                                + boxSup.getX() + ", " + boxSup.getY() + ", " + boxSup.getZ());
                        ph = Ph.SH;
                    }
                    return Result.BUSY;
                }
                case SH -> {
                    access.tick();
                    shTicks++;
                    if (shTicks % 40 == 0) {
                        // ★2.6.23 项6 探针：10/7 盒A(10:44:35)/盒C(10:44:49) 两盒既没有"取出 N 个"、
                        //   也没有"已放回"、也没有"开盒失败"—— 说明卡在 SH 里根本没走到任何终态分支。
                        //   这条心跳把断点指出来（每 40 tick 一行，不刷屏）。
                        System.out.println("[取盒·探针] 卡在 SH：" + shTicks + " tick 未到终态（第 " + boxesTaken
                                + " 盒，done=" + access.isDone() + " fail=" + access.isFail()
                                + "，背包潜影盒=" + countBackpackShulkers(player)
                                + "，世界遗留盒=" + (ContainerAccess.findPlacedShulkerNear(client, player, 16) != null)
                                + "，光标=" + player.inventoryMenu.getCarried().getItem() + "）");
                    }
                    if (access.isFail()) {
                        failMsg = access.failMessage();
                        System.out.println("[取盒·探针] SH 失败分支（第 " + boxesTaken + " 盒）：" + failMsg);
                        // ★2.6.256（用户 2026-11-05 裁定）：**放置/开盒失败 = 操作失败，不是缺物资。**
                        //   → 先检查并修复（关屏、重置取盒状态、回收遗留盒），再从末影箱重取一次；
                        //   最多 SH_RETRY_MAX 次；用完只把这一种标成"操作失败"跳过，**绝不关功能、绝不原地死放**。
                        opFailure = true;
                        shRetries++;
                        if (shRetries <= SH_RETRY_MAX) {
                            chat("§e[fuyi] 取盒失败（" + failMsg + "）→ 第 " + shRetries + "/" + SH_RETRY_MAX
                                + " 次：检查修复（关屏 + 清取盒状态 + 回收遗留盒）后重试，不原地重放");
                            // 检查修复：先确保界面关掉、状态清空，交给 beginEcPhase 重新开末影箱取盒
                            if (client.screen != null) {
                                client.setScreen(null);
                            }
                            found = false;
                            shulkerSeen = false;
                            lastBoxEcSlot = -1;
                            lastBoxDstInv = -1;
                            shVerifySlot = -1;
                            shVerifyTries = 0;
                            access = null;
                            return beginEcPhase();
                        }
                        chat("§c[fuyi] 取盒连续 " + SH_RETRY_MAX + " 次失败（操作问题，**不是缺物资**）→ 跳过这一种，其余补给继续");
                        if (!startReturnBox()) { ph = Ph.FAIL; return Result.STOP; }
                        returnBeforeFail = true;
                        return Result.BUSY;
                    }
                    if (access.isDone()) {
                        // 取物(clickSlot)是网络事务：scanShulkerExtract 发出后本地背包需等服务端确认才更新。
                        // 不能立刻读 count()——否则读到 0 → 误报「仅0个需要N」→ 连锁「耗尽且无法补充」STOP。
                        // 先等 POST_SYNC_WAIT tick 让本地背包同步，再判定。
                        if (postWait < POST_SYNC_WAIT) {
                            postWait++;
                            return Result.BUSY;
                        }
                        int have = foodMode ? countFood(player) : player.getInventory().countItem(item);
                        final String what = foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath();
                        int gained = Math.max(0, have - haveBeforeBox);   // ★③ 这一盒的贡献
                        extractedTotal += gained;
                        boolean reachedNow = have >= targetHave;
                        targetReached |= reachedNow;
                        chat("§b[fuyi] 取物：第 " + boxesTaken + " 盒取出「" + what + "」" + gained
                                + " 个；本轮贡献 " + extractedTotal + "/" + minHave + "（开始时 " + haveAtFetchStart
                                + "，现在实物 " + have + "/" + targetHave + "，"
                                + (reachedNow ? "已补足" : "还差 " + Math.max(0, targetHave - have)) + "）");
                        if (reachedNow) {
                            // 足量，正常进入回收阶段。
                            // ★2.6.23 项6 探针：这一支**原来一个字都不打** —— 盒A 到底走没走到这里
                            //   完全看不出来（现场就是"什么日志都没有"），补一行把断点显出来。
                            System.out.println("[取盒·探针] SH 完成·足量（第 " + boxesTaken + " 盒）：gained="
                                    + gained + "，have=" + have + " ≥ targetHave=" + targetHave
                                    + "（启动 " + haveAtFetchStart + " + 缺口 " + minHave + "）→ 转 RET 还盒");
                        } else if (gained > 0 && boxesTaken < MAX_BOXES_PER_FETCH) {
                            // ★③ 用户要求：一盒不够 → **把它放回末影箱，再取下一盒**（同种物品优先，scanEcs 只会挑含该物品的盒）
                            // ★2.6.252：这只盒已经取空 → 记进"已取空槽"，下一轮选盒时跳过它（否则会又选中同一只）
                            if (lastBoxEcSlot >= 0) ecExhaustedSlots.add(lastBoxEcSlot);
                            loopForMoreBox = true;
                            chat("§e[fuyi] 一盒不够：实物 " + have + "/" + targetHave + "，还差 "
                                    + Math.max(0, targetHave - have)
                                    + " → 先把这一盒放回末影箱，再取下一盒（任何时刻背包里最多一盒）。");
                        } else if (gained > 0) {
                            // 盒内不足但已取到一部分：对消耗品（附魔之瓶）按「有多少用多少」继续修补；
                            // 其余补给也降级处理（比因盒内不足就硬停更稳，且 FW/TOTEM 原本就是软跳过）。
                            failMsg = "实物仅到「" + have + "/" + targetHave + "」；本次取出「" + what
                                    + "」" + extractedTotal + " 个，仍差 " + Math.max(0, targetHave - have)
                                    + "（末影箱里已无更多含该物品的盒";
                            if (boxesTaken >= MAX_BOXES_PER_FETCH) {
                                failMsg += "，或已达单次取盒上限 " + MAX_BOXES_PER_FETCH;
                            }
                            failMsg += "）";
                            chat("§e[fuyi] 从盒中取出「" + what + "」" + gained + " 个（盒内不足，已取尽可用部分）。");
                            chat("§e[fuyi] 取物未达标：共取 " + boxesTaken + " 盒，本轮贡献 " + extractedTotal
                                    + "/" + minHave + "，实物 " + have + "/" + targetHave + "，仍差 "
                                    + Math.max(0, targetHave - have) + "（末影箱里已无更多含该物品的盒"
                                    + (boxesTaken >= MAX_BOXES_PER_FETCH ? "，或已达单次取盒上限 " + MAX_BOXES_PER_FETCH : "")
                                    + "）。");
                            returnBeforeFail = true;
                        } else {
                            // 真正什么都没取到：盒内无此物 / 背包无空位 / 搬运未生效。
                            opFailure = true;   // 0 贡献是搬运/界面状态失败，不能记成“缺货”
                            failMsg = "第 " + boxesTaken + " 盒贡献 0：玩家身上「" + what + "」仍为 "
                                    + have + "/" + targetHave + "（本次需要补 " + minHave
                                    + " 个；多为背包无空位或搬运未生效）";
                            // ★2.3.48：同样先还盒再报失败（这条路径原来直接 FAIL，盒子就留在背包里了 ——
                            //   2026-09-26-4 那轮"背包仍有 1 个潜影盒未还回"就是它）。
                            chat("§c[fuyi] " + failMsg + " → 先把这一盒还回末影箱再结束。");
                            if (!startReturnBox()) { ph = Ph.FAIL; return Result.STOP; }
                            returnBeforeFail = true;
                            return Result.BUSY;
                        }
                    // 复用 PACK/PLACE 已放置并常驻的末影箱：把取完物的潜影盒还回（openAt + keepPlaced，绝不重放）。
                    // ★2.3.48：统一走 startReturnBox()（末影箱位置丢失时它会置 orphanBoxPending 并打日志）。
                    if (!startReturnBox()) { ph = Ph.FAIL; return Result.STOP; }
                    }
                    return Result.BUSY;
                }
                case RET -> {
                    access.tick();
                    retTicks++;
                    if (retTicks % 40 == 0) {
                        // ★2.6.23 项6 探针：还盒同样可能静默卡住（开屏超时/末影箱满/同步异常都未必报错）
                        System.out.println("[取盒·探针] 卡在 RET：" + retTicks + " tick 未到终态（第 " + boxesTaken
                                + " 盒，done=" + access.isDone() + " fail=" + access.isFail()
                                + "，背包潜影盒=" + countBackpackShulkers(player) + "）");
                    }
                    if (access.isFail()) {
                        failMsg = access.failMessage();
                        // ★2.3.48：还盒流程本身失败 → 背包里可能还留着盒，禁止本轮再取新盒。
                        orphanBoxPending = true;
                        chat("§c[fuyi] 还盒失败：" + failMsg + " → 已禁止本轮再取新盒（避免同时拿两盒）；"
                                + "收尾阶段会再尝试收回末影箱/归还盒子。");
                        ph = Ph.FAIL;
                        return Result.STOP;
                    }
                    if (access.isDone()) {
                        // ★2.6.239（根除：账本按实物现算，不再信手写布尔）：只要"背包里比开始时多"或
                        //   "世界上还留着盒"，就是欠着一盒，必须还。旧写法只读 boxInBackpack，
                        //   任何一条回填路径漏写（SWEEP 挖回、服务端纠正、光标上的盒）就会产生孤儿盒。
                        boolean owedBox = boxInBackpack
                            || countBackpackShulkers(player) > shulkerBaseline
                            || ContainerAccess.findPlacedShulkerNear(client, player, 16) != null;
                        boxInBackpack = false;
                        // ★2.3.48：校验"还盒真的生效了"——背包里潜影盒数量必须回落到本 Fetch 开始时的水平。
                        //   没回落就说明盒还留在背包里（开屏错屏/末影箱满/同步超时），立刻禁止再取新盒。
                        int nowShulkers = countBackpackShulkers(player);
                        // ★2.6.23 项6：守卫从"只数背包"扩到"背包 **+ 世界**"——
                        //   旧守卫（下面那段）只查 countBackpackShulkers，**看不见插在世界上的盒子**，
                        //   于是 SH 卡住导致盒子留在地里时，这一关照样放行 → 下一件补给直接去取下一盒。
                        BlockPos worldLeftBox = ContainerAccess.findPlacedShulkerNear(client, player, 16);
                        if (owedBox && worldLeftBox != null) {
                            orphanBoxPending = true;
                            chat("§c[fuyi] 还盒时世界上还遗留潜影盒（" + worldLeftBox.getX() + ", "
                                    + worldLeftBox.getY() + ", " + worldLeftBox.getZ()
                                    + "）→ 已禁止本轮再取新盒（绝不「不挖掘就取下一盒」）；下轮入口会先挖回它。");
                        }
                        if (owedBox && nowShulkers > shulkerBaseline) {
                            orphanBoxPending = true;
                            chat("§c[fuyi] 还盒没生效：背包里仍有 " + nowShulkers + " 个潜影盒（本次取物开始时有 "
                                    + shulkerBaseline + " 个）→ 已禁止本轮再取新盒，避免同时拿两盒。");
                        }
                        if (returnBeforeFail) {
                            returnBeforeFail = false;
                            ph = Ph.FAIL;
                            return Result.STOP;
                        }
                        // ★③ 这一盒已经放回末影箱：一盒不够 → 回头再取下一盒（同种物品）
                        if (loopForMoreBox) {
                            loopForMoreBox = false;
                            reopenEnderChestForNextBox();
                            return Result.BUSY;
                        }
                        if (!targetReached) {
                            if (failMsg == null || failMsg.isEmpty()) {
                                failMsg = "取物结束时实物未达到冻结目标 " + targetHave + "（贡献 "
                                    + extractedTotal + "/" + minHave + "）";
                            }
                            chat("§c[fuyi] 取物失败：" + failMsg + "；潜影盒已先归还。");
                            ph = Ph.FAIL;
                            return Result.STOP;
                        }
                        chat("§b[fuyi] 取物结束：共取 " + boxesTaken + " 盒，本轮贡献 " + extractedTotal + "/" + minHave
                                + "，实物达到启动目标 " + targetHave + "（一盒一取，取完即放回末影箱）。");
                        ph = Ph.OK;
                        return Result.READY;
                    }
                    return Result.BUSY;
                }
                case SWEEP -> {
                    // ★2.6.23 项6：挖回"世界遗留潜影盒"，挖完才允许开末影箱取下一盒。
                    //   用独立的 sweepAccess，绝不复用取物的 access（否则会把取物状态机搅乱）。
                    sweepAccess.tick();
                    if (++sweepTicks > STUCK_TICKS) {
                        chat("§c[fuyi] 挖回世界遗留潜影盒超时（" + STUCK_TICKS + " tick）→ 禁止本轮再取新盒；收尾会再试。");
                        orphanBoxPending = true;
                        ph = Ph.FAIL;
                        return Result.STOP;
                    }
                    if (sweepAccess.isFail()) {
                        chat("§c[fuyi] 挖回世界遗留潜影盒失败：" + sweepAccess.failMessage()
                                + " → 禁止本轮再取新盒（绝不「不挖掘就取下一盒」）；收尾会再试。");
                        orphanBoxPending = true;
                        ph = Ph.FAIL;
                        return Result.STOP;
                    }
                    if (sweepAccess.isDone()) {
                        // ★2.6.239（根除：账本不再漏记）：盒子被 SWEEP 从世界挖回背包，**账必须记回去**。
                        //   2026-11-03 13:12:44 那局：13:12:41 把盒放进世界时 boxInBackpack 置 false（合理），
                        //   13:12:44 `世界遗留潜影盒已挖回背包` 却没人把欠账记回来 → 盒子实物回到背包、
                        //   账上没有 → 收尾 owedBox=false → 没人还它 → 13:12:55 只剩一句
                        //   "背包仍有 1 个潜影盒未还回，请手动放回"。这就是"偏偏这一只盒子没还回去"的根。
                        boxInBackpack = true;
                        chat("§a[fuyi] 世界遗留潜影盒已挖回背包 → 继续取下一盒");
                        sweepAccess = null;
                        sweepTicks = 0;
                        ph = Ph.EC;
                        return beginEcPhase();
                    }
                    if (sweepTicks % 40 == 0) {
                        System.out.println("[取盒·探针] SWEEP 心跳：挖回世界遗留盒已 " + sweepTicks + " tick 未完成");
                    }
                    return Result.BUSY;
                }
                case OK -> {
                    return Result.READY;
                }
                case FAIL -> {
                    return Result.STOP;
                }
                default -> {
                    return Result.BUSY;
                }
            }
        }

        /**
         * ★2.3.40 ③：这一盒用完（不够）已放回末影箱 → **重新打开末影箱，接着取下一盒同种物品**。
         *
         * <p>用户原话："一次只能取一盒，一盒取完不够了，放回去然后取第二盒同种物品。"
         * 复用 EC 阶段同一套：{@code openAt(末影箱) + scanEcs}（scanEcs 只挑"盒内含该物品"的潜影盒，
         * 且一次只搬一盒到背包 → 任何时刻背包里最多一盒）。
         */
        /**
         * ★2.6.23 项6：开末影箱、进入 EC 阶段（Fetch 入口与 SWEEP 挖完遗留盒之后共用同一段初始化）。
         *
         * <p>末影箱必须已在 PACK/PLACE 阶段放置并常驻（keepPlaced）。绝不在此重新放置/挖掉末影箱 ——
         * 旧版「兜底 begin 重放末影箱」正是用户痛恨的「每次放回都挖一次末影箱、挖完又放新的」根因。
         * 若位置为空说明上游放置异常，明确失败而非偷偷重放。
         */
        private Result beginEcPhase() {
            if (placedEnderChest == null) {
                System.out.println("[fuyi-mod][Fetch] EC 阶段 placedEnderChest 为空，无法取物（上游未放置末影箱）");
                failMsg = "未记录已放置的末影箱位置，无法取物（末影箱应常驻、不重放）";
                ph = Ph.FAIL;
                return Result.STOP;
            }
            access = new ContainerAccess(client);
            // 复用 PACK/PLACE 已放置并常驻的末影箱（openAt + keepPlaced，不重新放置/不破坏方块）。
            access.openAt(placedEnderChest,
                    (Predicate<ItemStack>) s -> s.is(Items.ENDER_CHEST),
                    (Operator) (handler, cur) -> scanEcs(handler, cur), "末影箱", true);
            shTicks = 0;
            retTicks = 0;
            found = false;
            shulkerSeen = false;
            noRoom = false;
            syncWait = 0;
            postWait = 0;
            ecBoxWaitTicks = 0;
            ecQuickSrc = -1;
            ecQuickWait = 0;
            ecQuickConfirmWait = 0;
            ecQuickRetries = 0;
            ecMoveFailed = false;
            ecBoxSlotsBefore.clear();
            lastBoxDstInv = -1;
            return Result.BUSY;
        }

        private void reopenEnderChestForNextBox() {
            if (placedEnderChest == null) {
                chat("§e[fuyi] 一盒不够，但末影箱位置已丢失 → 不再取下一盒，按当前数量继续后续补给。");
                ph = Ph.OK;
                return;
            }
            found = false;
            shulkerSeen = false;
            noRoom = false;
            syncWait = 0;
            postWait = 0;
            access = new ContainerAccess(client);
            access.openAt(placedEnderChest,
                    (Predicate<ItemStack>) s -> s.is(Items.ENDER_CHEST),
                    (Operator) (handler, cur) -> scanEcs(handler, cur), "末影箱", true);
            ph = Ph.EC;
            chat("§b[fuyi] 已把这一盒放回末影箱 → 重新打开末影箱取下一盒（已取 " + boxesTaken + " 盒，累计 "
                    + extractedTotal + " 个，一次只取一盒）。");
        }

        /**
         * ★2.3.48：进入「把手上这一盒还回末影箱」流程（ph = RET）。
         *
         * <p><b>为什么必须有这个统一出口</b>：本 Fetch 一旦把盒从末影箱搬到背包（{@code boxInBackpack}），
         * 它就**必须**在任何出口（成功 / 开盒失败 / 一盒贡献 0 / 找不到放置点）之前把盒还回去。
         * 原来这些失败路径都是 `ph = FAIL; return STOP`，盒子留在背包里；上层（如 TOTEM_FETCH）
         * 遇到 STOP 只是**软跳过换步**，于是下一件物品的 Fetch 又去末影箱取一盒 ——
         * 背包里同时躺着两盒 = 用户报的"一次性取两个同种盒子"。
         *
         * @return false = 末影箱位置丢了、还不了（调用方直接 FAIL；这里已置 orphanBoxPending 禁止再取新盒）
         */
        private boolean startReturnBox() {
            if (placedEnderChest == null) {
                orphanBoxPending = true;
                chat("§c[fuyi] 还盒失败：末影箱位置未记录（异常）→ 背包里这一盒只能手动放回；"
                        + "已禁止本轮再取新盒（避免同时拿两盒）。");
                return false;
            }
            access = new ContainerAccess(client);
            access.openAt(placedEnderChest,
                    (Predicate<ItemStack>) s -> s.is(Items.ENDER_CHEST),
                    (Operator) (handler, cur) -> scanReturnShulker(handler, cur), "末影箱", true);
            ph = Ph.RET;
            retTicks = 0;
            return true;
        }

        /**
         * 打开末影箱后，遍历 27 格寻找「含该物品的潜影盒」。找到后**像开古城箱子一样**
         * 发一次 QUICK_MOVE（shift 点击），然后等源槽真正变空；源槽还在就原地重发。
         *
         * <p>★2.6.101（用户追问"古城拿物品那么利索，取个盒子为什么这么难，区别到底在哪"）：
         * 古城开箱走的是 QUICK_MOVE（一次点击、服务端整组搬运、每件之间等确认）；
         * 这里原来走的是三段 PICKUP（拿起→放到预算槽→再点源槽），同 tick 连发，
         * 依赖客户端预算的目标槽完全正确、服务端逐包接受。屏幕/槽位只要有一点滞后，三下就错位，
         * 盒子没进背包却以为成功 → 后面拿背包里别的盒去放 → 放置失败。
         * 取一整盒本来就是"整组搬走"，QUICK_MOVE 最合适，成功判据也最直接：源槽变空。
         */
        private boolean scanEcs(AbstractContainerMenu handler, OpCursor cur) {
            // 容器内容尚未从服务端同步（0..26 全空）时等待，避免基于空 handler 误判「无潜影盒」。
            // ★2.6.103：已经发出 QUICK_MOVE 后不再用「箱里还有东西」判断同步 —— 如果这是最后一只盒，
            //   源槽空了会让 containerSynced 误判为「没同步」，从而永远走不到下面的确认逻辑。
            if (ecQuickSrc < 0 && !CitySupplyPack.containerSynced(handler)) {
                if (++syncWait > 60) return true; // 异常：久等不同步也别死循环
                return false;
            }
            syncWait = 0;
            // 光标有遗留物先放下（QUICK_MOVE 不经过光标，但遗留物会干扰关屏/后续还盒）。
            if (!handler.getCarried().isEmpty()) {
                int back = CitySupplyPack.firstEmptyBackpackSlotNot0(handler);
                if (back >= 0) {
                    client.gameMode.handleContainerInput(handler.containerId, back, 0, ContainerInput.PICKUP, player);
                    return false;
                }
            }
            // 已经发过 QUICK_MOVE：等源槽变空，不靠"客户端乐观结果"直接宣布成功。
            if (ecQuickSrc >= 0) {
                ItemStack now = handler.getSlot(ecQuickSrc).getItem();
                if (now.isEmpty() || !isShulkerBox(now)) {
                    // 源槽空了：再等两下，若服务端拒收，槽会被纠正回来（此时不宣布成功）。
                    if (++ecQuickConfirmWait < 2) {
                        return false;
                    }
                    lastBoxDstInv = -1;
                    for (int k = 0; k < player.getInventory().getContainerSize(); k++) {
                        if (isShulkerBox(player.getInventory().getItem(k))
                                && !ecBoxSlotsBefore.contains(k)) {
                            lastBoxDstInv = k;
                            break;
                        }
                    }
                    found = true;
                    return true; // 这一盒确实从末影箱搬走了（每次只搬一盒）
                }
                ecQuickConfirmWait = 0;
                // 源槽还在：这一下没生效 → 原地重发一次；还不行就关屏，由外层重开再取。
                if (++ecQuickWait > 3) {
                    if (ecQuickRetries < 1) {
                        ecQuickRetries++;
                        ecQuickWait = 0;
                        client.gameMode.handleContainerInput(handler.containerId, ecQuickSrc, 0,
                                ContainerInput.QUICK_MOVE, player);
                        return false;
                    }
                    ecMoveFailed = true;   // 交给外层：重开末影箱再取
                    found = false;
                    return true;
                }
                return false;
            }
            // ★2.6.252（用户 2026-11-04："我的箱子里有成盒的附魔之瓶，为什么没有拿取？"）：
            //   **先扫全部槽位，按"盒内该物品数量"从多到少选**，不再"碰到第一个含该物品的就拿"。
            //   实跑 23:06:32 取的是"末影箱槽 3"那只只剩 4 个的盒，成盒的那只根本没被看过 →
            //   附魔之瓶停在 4/64 → 缺项 → 关功能。
            int bestIdx = -1;
            int bestCount = 0;
            for (int k = 0; k < 27; k++) {
                if (ecExhaustedSlots.contains(k)) continue;   // 本轮已取空的盒不再选（否则会反复取同一只）
                ItemStack s = handler.getSlot(k).getItem();
                if (!isShulkerBox(s)) continue;
                shulkerSeen = true;
                if (!(foodMode ? shulkerContainsFood(s) : shulkerContains(s, item))) continue;
                int amount = 0;
                for (ItemStack in : DV.of(ShulkerBoxReader.class).getItems(s)) {
                    if (in.isEmpty()) continue;
                    if (foodMode ? DV.of(FoodDetector.class).isFood(in) : in.is(item)) amount += in.getCount();
                }
                if (amount > bestCount) { bestCount = amount; bestIdx = k; }
            }
            if (bestIdx < 0) {
                // ★2.6.252：整个末影箱扫完都没有"还装着该物品"的盒 → 这才是真的取尽
                // ★2.6.257（用户 2026-11-05）：**本轮有过操作失败（开不了屏/SH 卡死）时，
                //   "扫不到盒"不算缺货** —— 那种情况末影箱内容根本没读到，误置会导致错误关功能。
                // 食物是可选补给：盒内没有勾选的某种食物只会让本轮显示“食物未补足”，
                // 不能污染关键物资缺货标记并暂停整个古城运行。
                if (!opFailure && !optionalStock) {
                    stockShort = true;
                    recordCriticalMissing(nameOf(item));
                }
                found = false;
                return true;
            }
            {
                int i = bestIdx;
                ItemStack s = handler.getSlot(i).getItem();
                // 背包里要有一个「非第 1 格」的空位，免得盒子把镐子顶走。
                if (CitySupplyPack.firstEmptyBackpackSlotNot0(handler) < 0) {
                    boolean merged = freeBackpackSlot(handler, client, player);
                    if (CitySupplyPack.firstEmptyBackpackSlotNot0(handler) < 0) {
                        if (!merged) {
                            noRoom = true;
                            return true; // 已无同类可合并、背包仍满 → 真无空位
                        }
                        return false; // 已发起合并，等下 tick 看是否出现空槽
                    }
                }
                ecQuickSrc = i;
                ecQuickWait = 0;
                ecQuickConfirmWait = 0;
                ecQuickRetries = 0;
                lastBoxEcSlot = i;
                ecBoxSlotsBefore.clear();
                for (int k = 0; k < player.getInventory().getContainerSize(); k++) {
                    if (isShulkerBox(player.getInventory().getItem(k))) {
                        ecBoxSlotsBefore.add(k);
                    }
                }
                // 与古城开箱同款：一次 QUICK_MOVE 搬整盒，不再三段 PICKUP。
                client.gameMode.handleContainerInput(handler.containerId, i, 0, ContainerInput.QUICK_MOVE, player);
                return false; // 屏幕保持打开，下一 tick 确认源槽真的空了
            }
        }

        /** 若背包（27..62）有可合并的同类物品，合并以腾出一个空槽，使「抽出潜影盒」得以进行。
         *  @return 是否至少做了一次合并（即存在可合并对）；若背包已无同类可合并对则返回 false。
         *  带硬上限防意外循环（网络点击滞后，读到的槽状态可能滞后 1 tick）。 */
        private boolean freeBackpackSlot(AbstractContainerMenu h, Minecraft c, LocalPlayer p) {
            boolean didMerge = false;
            int guard = 0;
            while (guard++ < 64) {
                if (CitySupplyPack.firstEmptyBackpackSlotNot0(h) >= 0) break;   // ★2.3.42：第 1 格不算空位
                int a = -1, b = -1;
                for (int i = 27; i < 63; i++) {
                    ItemStack si = h.getSlot(i).getItem();
                    if (si.isEmpty() || si.getCount() >= si.getMaxStackSize()) continue;
                    for (int j = i + 1; j < 63; j++) {
                        ItemStack sj = h.getSlot(j).getItem();
                        if (sj.isEmpty() || sj.getCount() >= sj.getMaxStackSize()) continue;
                        if (ItemStack.isSameItem(si, sj)) { a = i; b = j; break; }
                    }
                    if (a >= 0) break;
                }
                if (a < 0) break; // 没有可合并的同类对，无法腾出空槽
                c.gameMode.handleContainerInput(h.containerId, a, 0, ContainerInput.PICKUP, p);
                c.gameMode.handleContainerInput(h.containerId, b, 0, ContainerInput.PICKUP, p);
                c.gameMode.handleContainerInput(h.containerId, a, 0, ContainerInput.PICKUP, p);
                didMerge = true;
            }
            return didMerge;
        }

        /** 打开借来的潜影盒，按「补足到目标值」的思路只取 minHave 个（多的不取，留在盒里供下次/复用）。
         *  先 mergeItemInInv 合并玩家同类物品腾空位（基于刚同步的准确 handler），
         *  再逐组把盒内目标物品搬到玩家背包，直到累计拿到 minHave 个为止；最后一组若超量则用 extractExact 精确拆分，
         *  绝不把整盒搬空（用户反馈：烟花火箭应只补到三组，多的不取）。同一次 operate 调用内连发完，绝不跨 tick。 */
        private boolean scanShulkerExtract(AbstractContainerMenu handler, OpCursor cur) {
            // 盒内容尚未同步（0..26 全空）时等待——否则会基于空 handler 建空计划、什么都没拿就关屏。
            if (!CitySupplyPack.containerSynced(handler)) {
                if (++syncWait > 60) return true;
                return false;
            }
            syncWait = 0;
            if (cur.sub == 0) {
                // 阶段 A：合并玩家同类物品腾空位（基于刚同步的准确 handler）。一次调用发若干包但仅一次，包量小。
                // ★ 2.0.101：食物模式不做 mergeFoodInInv 预合并——其内部 mergeItemInInv 对多品种部分堆叠食物
                //   会连点同一槽 a 三次（从不点 b），污染光标状态并冲掉取物包信道，导致食物盒界面无法被子机正常关闭。
                //   食物与原单品种盒统一走下方 firstEmptySlot 取物（背包满时 firstEmptySlot<0 令子机 soft-skip 关界面）。
                if (!foodMode) CitySupplyPack.mergeItemInInv(client, player, handler, item);
                cur.sub = 1;
                cur.idx = 0;
                cur.need = minHave; // 记录抽取缺口，跨调用续做
                cur.moved = 0;
                return false; // 让出本 tick，下 tick 进入抽物阶段
            }
            // 阶段 B：每次只搬一组（一个 move3 或一次 extractExact），逐个来、降速
            if (cur.need <= 0) {
                if (cur.moved > 0) chat("§e[fuyi] 从盒中取出「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath()) + "」" + cur.moved + " 个（补足所需，多的留在盒内）。");
                return true;
            }
            // ★2.6.254：**先确认上一拍那次 QUICK_MOVE 到底搬走没有。**
            //   服务端确认的标志 = 源槽空了 / 该物品变少；确认到了才记账，没确认就一直等，
            //   连续 SH_VERIFY_MAX_TRIES 拍没变化 → 判"这一盒没取出东西"（不再假记账）。
            if (shVerifySlot >= 0) {
                ItemStack now = handler.getSlot(shVerifySlot).getItem();
                boolean stillThere = !now.isEmpty()
                    && (foodMode ? DV.of(FoodDetector.class).isFood(now) : now.is(item));
                int nowCount = stillThere ? now.getCount() : 0;
                if (!stillThere || nowCount < shVerifyCount) {
                    int took = shVerifyCount - nowCount;
                    cur.moved += took;
                    cur.need -= took;
                    shVerifySlot = -1;
                    shVerifyTries = 0;
                } else if (++shVerifyTries > SH_VERIFY_MAX_TRIES) {
                    chat("§c[fuyi] 点击后盒子里的「"
                        + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath())
                        + "」数量没有减少（" + nowCount + " 个）→ 这一盒没取出东西（搬运未生效）");
                    shVerifySlot = -1;
                    shVerifyTries = 0;
                    return true;
                }
                return false;
            }
            for (int i = cur.idx; i < 27 && cur.need > 0; i++) {
                ItemStack s = handler.getSlot(i).getItem();
                if (s.isEmpty() || !(foodMode ? DV.of(FoodDetector.class).isFood(s) : s.is(item))) continue;
                int dst = CitySupplyPack.firstEmptyBackpackSlotNot0(handler);   // ★2.3.42：跳过快捷栏第 1 格
                if (dst < 0) {
                    chat("§c[fuyi] 背包无空位，无法取出「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath())
                            + "」（还需 " + cur.need + " 个）。请先腾出背包空位（丢弃废弃物/少带补给）。");
                    return true;
                }
                int inSlot = s.getCount();
                if (inSlot <= cur.need) {
                    // ★2.6.237（②③ 补给取物）：整组搬走改成**一次 QUICK_MOVE**（= 城内开箱一直在用的那一下
                    //   shift 点，见 ChestTest.doLoot:7205）。
                    //   旧写法 move3() 是"拿起→放到 dst→再点源槽"三连 PICKUP，**每一步都经过光标**：
                    //   只要那一刻光标不干净 / 背包没空位，第一下就错位，后两下全跟着错，物品滞留在光标上；
                    //   而关屏时原版会把光标上的东西**丢在脚边地上**（2026-11-02 这局 19:19、19:51 实跑
                    //   抓到光标上挂着 shulker_box，随后图腾/物品少了却没有任何"丢弃"日志 —— 就是这条）。
                    //   QUICK_MOVE 不经过光标，从根上不产生光标残留。
                    client.gameMode.handleContainerInput(handler.containerId, i, 0, ContainerInput.QUICK_MOVE, player);
                    // ★2.6.254：**不再点击即记账。** 记下"槽 + 点击前数量"，下一拍核对源槽真的少了才记账。
                    //   旧写法 `cur.moved += inSlot` 是假的：实跑 08:29 三次"取出 64 个"、实际 0 个，
                    //   盒子还回末影箱时把东西一起带回去 —— 账面 192、背包里空。
                    shVerifySlot = i;
                    shVerifyCount = inSlot;
                    shVerifyTries = 0;
                    return false; // 等下一拍确认
                } else {
                    CitySupplyPack.extractExact(client, player, handler, i, dst, cur.need); // 精确拆分，只拿 need 个
                    cur.moved += cur.need;
                    cur.need = 0;
                    return true; // 精确拆分后完成
                }
            }
            // 0..26 扫完：盒内不足，取尽可用部分
            if (cur.moved > 0) chat("§e[fuyi] 从盒中取出「" + (foodMode ? "食物" : BuiltInRegistries.ITEM.getKey(item).getPath()) + "」" + cur.moved + " 个（盒内不足，已取尽可用部分，继续补给）。");
            return true;
        }

        /** 把背包里的潜影盒（借来取物后）放回末影箱。每次只搬一个盒，逐个来、降速。 */
        private boolean scanReturnShulker(AbstractContainerMenu handler, OpCursor cur) {
            // ★ 同步判定改用 handler 状态(2026-08-18 对齐 2.0.86)：还盒场景末影箱可能为空
            //   （要往里放），containerSynced 要求 0..26 非空前会永远 false → 60tick 后误 return true
            //   一次没搬。只要 handler 已切到容器界面即可开始。
            if (handler == null
                    || handler == client.player.inventoryMenu
                    || handler.containerId == 0) {
                if (++syncWait > 60) return true;
                return false;
            }
            syncWait = 0;
            // ★ 同 scanReturnAllShulker 真根因：源只扫背包(27..62)，末影箱(0..26)只当目的地。
            //   否则从 0 扫会把箱里已有的盒在格间无限互搬，背包盒永远扫不到、纹丝不动。
            for (int i = Math.max(cur.idx, 27); i <= 62; i++) {
                if (isShulkerBox(handler.getSlot(i).getItem())) {
                    int dst = CitySupplyPack.firstEmptySlot(handler, 0, 26);
                    if (dst >= 0) CitySupplyPack.move3(client, player, handler, i, dst);
                    cur.idx = i + 1;
                    return false; // 只搬一个盒，下次续
                }
            }
            return true;
        }

        private void chat(String msg) {
            // ★2.6.98：同外层，进度只写日志，不再发聊天栏（当前环节在右上角 HUD）。
            String m = msg.replace("[fuyi]", "[古城补给]");
            System.out.println("[fuyi-mod] " + m);
        }
    }
}
