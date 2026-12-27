package fuyi.modid.supply;

import fuyi.modid.BaritoneBridge;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.CloseHandledScreenC2SPacket;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.tag.ItemTags;
import fuyi.modid.McApi;
import fuyi.modid.interaction.InteractionUtil;
import fuyi.modid.PacketDedup;
import fuyi.modid.dynamic.DV;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.ShulkerBoxScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.client.option.KeyBinding;

import java.util.List;
import java.util.function.Predicate;

/**
 * Physically place a container item (ender chest or shulker box) from the backpack,
 * right-click to open it (so the client gets a FRESH server-synced ScreenHandler),
 * let an {@link Operator} manipulate its slots, then close, break the block and walk
 * onto the dropped item to recover it.
 *
 * This replaces the older "read the client inventory cache directly" approach, which
 * was stale until the player had opened the ender chest at least once this session.
 *
 * SAFETY: an ender chest only drops itself when broken with a SILK TOUCH pickaxe.
 * If no silk-touch pickaxe is available we NEVER place/break the ender chest — we
 * fail cleanly so the player can recover it manually, instead of destroying it.
 * Shulker boxes drop with any tool, so they are always recoverable.
 */
public final class ContainerAccess {

    public enum Phase {
        IDLE, HOLD, PLACE, PLACE_CONFIRM, OPEN, ACTIVE, CLOSING, BREAK, MINE, RECOVER, DONE, FAIL, DIG, AIM
    }

    @FunctionalInterface
    public interface Operator {
        /** 每次（受 doActive 节流控制）调用只做一个「原子搬运动作」；返回 true 表示全部完成。
         *  cur 为跨调用持久的有状态游标，让 operate 可从上次中断处续做，
         *  从而把「一次搬完所有槽位」拆成「每次只搬一个」，逐个来、降速，
         *  避免单 tick 爆发大量 clickSlot 包触发 Grim 发包频率/顺序检查。 */
        boolean operate(ScreenHandler handler, OpCursor cur);
    }

    /** 跨 operate 调用持久的有状态游标：把批量搬运拆成单步，逐个来、降速。 */
    public static final class OpCursor {
        public int idx = 0;   // 主扫描游标（下一个待处理槽位索引）
        public int sub = 0;   // 子游标（scanPack 的当前 LOOT target / scanShulkerExtract 的 merge→抽物阶段 / scanPackFindBox 的两遍）
        public int need = 0;  // 抽取阶段剩余需求（scanShulkerExtract 用）
        public int moved = 0; // 已抽取累计数量（用于提示）
    }

    private final MinecraftClient client;
    private Predicate<ItemStack> source;
    private Operator operator;

    private Phase phase = Phase.IDLE;
    private int timer = 0;
    private int recoverTimer = 0;
    private int mineTimer = 0;
    private int holdWait = 0;  // doHold 发出换手持包后，等待本地主手同步的 tick 计数（避免 SWAP 未同步瞬间误判）
    private boolean ourScreen = false; // 当前开着的容器界面是否是我们本次访问打开的（用于甄别「上一个访问遗留、未关闭的界面」）
    private int strayTicks = 0;        // 关闭遗留界面的等待 tick 计数（防止无限重试）
    private boolean pathing = false;
    private boolean minedByBaritone = true; // 容器是否由 Baritone 挖掘；false=无 Baritone 时玩家手动挖掘
    private int activeTimer = 0;            // ACTIVE 阶段防卡死计时（operator 迟迟不返回 true 则强制关屏）
    private int screenOpenTicks = 0;         // 界面已持续打开的 tick 数（独立于 operate 返回值，用于硬超时强关）
    private static final int SCREEN_HARD_TIMEOUT = 40; // 界面打开超过此 tick（~2s）仍不关闭，直接发关屏包强关（用户要求取完物品尽快关屏，不再等 7.5s）
    private int placeSettle = 0;
    /**
     * ★2.6.255（用户 2026-11-05 批准）：放置前"等玩家站定"的 tick 计数。
     * 旧写法只 releaseMoveKeys() 就 return，水平速度靠摩擦衰减，永远等不到静止 → 放置包一拍都不发。
     */
    private int placeStillWait = 0;
    /** 等站定的上限：到点后不再等，直接往下发放置包（绝不无限等）。 */
    private static final int PLACE_STILL_MAX = 20;
    /** 放置前等待「上一个容器界面真正关掉」的 tick 数；超过上限才报错。 */
    private int prePlaceScreenWait = 0;
    /** ★2.6.99：古城飞行接管期间，容器类提示只写日志（不再进聊天栏），由右上角 HUD 报。 */
    private static boolean chatMuted = false;
    /** ★2.6.99：只从指定背包槽取容器去放（取盒后用，避免放到背包里别的盒）。-1 = 不限制。 */
    private int preferredSourceSlot = -1;

    public static void setChatMuted(boolean muted) {
        chatMuted = muted;
    }

    /** 指定「必须从这一格（玩家背包下标 0..35）拿容器」；该格已不是容器时自动回退为普通扫描。 */
    public void setPreferredSourceSlot(int invSlot) {
        this.preferredSourceSlot = invSlot;
    }

    private final OpCursor opCursor = new OpCursor(); // 容器操作跨调用持久游标（单步搬运用）
    private int opCd = 0; // operate 节流：>0 时本 tick 不调用 operate，等其减到 0 再发下一个动作
    private static final int OP_INTERVAL = 3; // 每 3 tick（≈150ms）才发一个搬运动作，逐个来、降速，避免 Grim 判定单 tick 发包过多

    // AIM 阶段状态：朝 aimTarget 的 aimSide 面看，等待后发交互包。
    private int aimTimer = 0;
    private BlockPos aimTarget = null;
    private Direction aimSide = Direction.UP;
    private Phase aimAfter = Phase.DONE;   // 交互发完后回到哪个阶段

    // 挖出放置龛（无现成放置点时）的状态
    private BlockPos digFloor = null;
    private int digStage = 0;   // 0=挖箱体格, 1=挖头顶格, 2=已挖好
    private int digTimer = 0;

    // doHold 发出换手持包后，等待本地主手同步的最大 tick（超过则认定真正失败）。
    private static final int HOLD_SYNC_WAIT = 6;
    // 放置包发出后等待服务端确认的最大 tick；以及未确认时周期性重发放置包的间隔。
    // Grim 偶尔会按延迟/顺序丢弃 use 包，故在确认窗口内多次重发，只要任意一次被服务端接收即可。
    private static final int PLACE_RESEND_INTERVAL = 5;   // 每隔 5 tick（0.25s）重发一次放置包
    private static final int PLACE_CONFIRM_MAX = 120;     // 总共等待 120 tick（≈6s）仍无确认才判定失败

    // 放置/开屏「先朝面中心看、等几 tick 再真正交互」——直接照搬 RustElytraClient 的 TaskThread.delay(3)：
    // 旋转包与交互包若同一 tick 发出，Grim 的延迟补偿会按「交互瞬间旋转尚未被服务器应用」拒绝校验
    // → 表现为「放置/开屏未被服务端确认」。故拆成两阶段：先发旋转包并持续 AIM_LOOK tick 对准，
    // 再静候 AIM_WAIT tick 让服务器（含 Grim 延迟补偿）应用，最后才发选中槽包 + 交互包。
    private static final int AIM_LOOK = 2;   // 朝面中心发旋转包的 tick 数（多发几次抗丢包）
    private static final int AIM_WAIT = 3;   // 旋转包发完后静候的 tick 数（≈150ms，确保 Grim 延迟补偿已应用）

    // 放置后等待服务端同步的 tick 数，避免「刚放下客户端还显示空气」误判为「服务器未确认（被阻挡）」。
    private static final int OPEN_SETTLE = 4;

    // 容器操作（operator.operate 返回 true）后、发关屏包之前，额外等待的 tick 数。
    // 关键：最后一次槽位点击（QUICK_MOVE）是网络事务，服务端需要几 tick 确认并把物品真正移入背包；
    // 若 operate 一返回 true 就立刻关屏，服务端可能尚未确认移动，表现为「明明点了取盒却取不出来」
    // （关屏后物品回滚到容器内、或玩家背包里仍是空的）。加这个 settle 等服务端确认后再关屏。
    // 用户要求取完物品直接关屏，从 6 降到 2（≈0.1s，足够服务端确认一次移动，又不再明显拖慢）。
    private static final int OPERATE_SETTLE = 2;

    private BlockPos placed = null;
    private BlockPos support = null;
    private BlockPos fixedSupport = null; // 指定放置支撑（供「盒放末影箱四邻」等固定位置放置；null=自动找）
    private Direction placeSide = Direction.UP;

    private Item sourceItem = null;
    private int startCount = 0;
    private String failMessage = "";
    private String purpose = "容器";

    // placeOnly 模式：只把容器放在地上、不打开、不回收（留在世界上），供「先放置、之后再打开取物」的流程。
    private boolean placeOnly = false;

    // keepPlaced 模式：operate 完成后只关屏、不破坏方块（方块留在世界上），供后续再次打开。
    // 用于「末影箱只放置一次，之后多次打开取盒/放回盒」——若每次打开都 BREAK+RECOVER 破坏方块，
    // 第二次打开时方块已不在世界上，会导致 openAt 失败、盒子留在背包（用户反馈的「盒子没装入末影箱」根因）。
    private boolean keepPlaced = false;
    private int nearTimer = 0; // 开屏前「靠近容器」寻路超时计数（防止远离时无限卡在寻路）

    // 补给收尾扩展（用户需求：补给阶段把周围所有末影箱都挖掉，即便不是本次放置的）：
    // beginBreakAt 带 sweep 时，破坏并回收主末影箱后，继续扫描周围 sweepRadius 立方内的其它末影箱，
    // 逐个挖掉并收回背包，避免遗留方块在世界上。仅对末影箱生效（绝不误扫其它玩家的潜影盒）。
    private boolean sweepExtra = false;                                       // 是否开启「额外扫末影箱」模式
    private int sweepRadius = 12;                                             // 扫描半径（立方半边长，由 beginBreakAt 参数设定）
    private final java.util.Set<BlockPos> swept = new java.util.HashSet<>();  // 已处理（挖掉）的末影箱位置，防重复扫描/死循环
    private static final int SWEEP_RADIUS = 12;                               // 默认扫描半径

    public ContainerAccess(MinecraftClient client) {
        this.client = client;
    }

    /** Begin a full place->open->operate->recover cycle for the first backpack item matching {@code source}. */
    public void begin(Predicate<ItemStack> source, Operator operator) {
        begin(source, operator, "容器");
    }

    public void begin(Predicate<ItemStack> source, Operator operator, String purpose) {
        begin(source, operator, purpose, false, false);
    }

    /** @param placeOnly 仅放置末影箱到地上（不打开、不回收），放置完成后 isDone()=true 且 placed 记录位置。 */
    public void begin(Predicate<ItemStack> source, Operator operator, String purpose, boolean placeOnly) {
        begin(source, operator, purpose, placeOnly, false);
    }

    /** @param keepPlaced operate 完成后只关屏、不破坏方块（方块留在世界上，供之后再次打开）。 */
    public void begin(Predicate<ItemStack> source, Operator operator, String purpose, boolean placeOnly, boolean keepPlaced) {
        this.source = source;
        this.operator = operator;
        this.purpose = purpose;
        this.placeOnly = placeOnly;
        this.keepPlaced = keepPlaced;
        this.phase = Phase.HOLD;
        this.timer = 0;
        this.recoverTimer = 0;
        this.pathing = false;
        this.minedByBaritone = true;
        this.activeTimer = 0;
        this.placeSettle = 0;
        this.prePlaceScreenWait = 0;
        this.aimTimer = 0;
        this.aimTarget = null;
        this.holdWait = 0;
        this.digFloor = null;
        this.digStage = 0;
        this.digTimer = 0;
        this.placed = null;
        this.support = null;
        this.fixedSupport = null;
        this.sourceItem = null;
        this.startCount = 0;
        this.failMessage = "";
        this.ourScreen = false;
        this.strayTicks = 0;
        this.opCursor.idx = 0; this.opCursor.sub = 0; this.opCursor.need = 0; this.opCursor.moved = 0;
        this.opCd = 0;
        this.sweepExtra = false;
    }

    /** @param fixedSupport 指定放置支撑块（盒将放在 support.up()）；非 null 时绕过自动找点，
     *  用于「末影箱已放置、打包盒放其四邻」等需固定位置的场景。为 null 则与 keepPlaced 重载一致（自动找点）。 */
    public void begin(Predicate<ItemStack> source, Operator operator, String purpose, boolean placeOnly, boolean keepPlaced, BlockPos fixedSupport) {
        this.begin(source, operator, purpose, placeOnly, keepPlaced);
        this.fixedSupport = fixedSupport;
    }

    /** 仅放置模式下，放置完成后返回被放置的方块位置（供后续「回来打开」使用）。 */
    public BlockPos placedPos() {
        return placed;
    }

    /** 打开已放置在世界上、但未打开过的容器（不重新放置）：直接朝指定位置右键开屏。 */
    public void openAt(BlockPos pos, Predicate<ItemStack> source, Operator operator, String purpose) {
        openAt(pos, source, operator, purpose, false);
    }

    /** @param keepPlaced operate 完成后只关屏、不破坏方块（方块留在世界上，供之后再次打开）。 */
    public void openAt(BlockPos pos, Predicate<ItemStack> source, Operator operator, String purpose, boolean keepPlaced) {
        this.source = source;
        this.operator = operator;
        this.purpose = purpose;
        this.placeOnly = false;
        this.keepPlaced = keepPlaced;
        this.placed = pos;
        this.support = pos.down();
        this.sourceItem = Items.ENDER_CHEST;
        this.startCount = client.player != null ? client.player.getInventory().count(Items.ENDER_CHEST) : 0;
        this.phase = Phase.OPEN;
        this.timer = 0;
        this.failMessage = "";
        this.ourScreen = false;
        this.strayTicks = 0;
        this.opCursor.idx = 0; this.opCursor.sub = 0; this.opCursor.need = 0; this.opCursor.moved = 0;
        this.opCd = 0;
        this.sweepExtra = false;
        this.nearTimer = 0;
    }

    /** 仅破坏已放置在世界上、未被打开的方块（如打包收尾时回收末影箱 / 遗落潜影盒）：直接进入 BREAK 阶段，
     *  破坏后 RECOVER 把掉落物收回背包。调用前须确保屏幕已关闭。
     *  点2：按方块类型自动识别源物品（末影箱 or 潜影盒），使「无法回收潜影盒」时也能用男中音 #mine
     *  （doBreak 内部 getMineProcess().mine 正是 #mine 代码）把遗落潜影盒挖回背包。 */
    /** 仅破坏已放置在世界上、未被打开的方块（见带 sweep 重载）；默认不扫周围其它末影箱。 */
    public void beginBreakAt(BlockPos pos) {
        beginBreakAt(pos, false, SWEEP_RADIUS);
    }

    /**
     * 仅破坏已放置在世界上、未被打开的方块（如打包收尾时回收末影箱 / 遗落潜影盒）：直接进入 BREAK 阶段，
     * 破坏后 RECOVER 把掉落物收回背包。调用前须确保屏幕已关闭。
     * @param sweep  破坏主方块并回收后，继续扫描周围把其它末影箱（非本次放置的）也一并挖掉回收。
     *              仅当目标是末影箱时生效；潜影盒不会误扫。
     * @param radius 扫描半径（立方半边长，单位方块）。
     */
    public void beginBreakAt(BlockPos pos, boolean sweep, int radius) {
        Block block = (client.world != null) ? client.world.getBlockState(pos).getBlock() : Blocks.ENDER_CHEST;
        this.source = (Predicate<ItemStack>) s -> s.isOf(block.asItem());
        this.operator = (Operator) (handler, cur) -> true;
        this.purpose = (block == Blocks.ENDER_CHEST) ? "末影箱" : "潜影盒";
        this.placeOnly = false;
        this.keepPlaced = false;
        this.placed = pos;
        this.support = pos.down();
        this.sourceItem = block.asItem();
        // 破坏后会掉落本体，捡起后背包该物品数 = 破坏前数 + 1（放置时取出放到地上的那 1 个被收回）。
        // 故「目标数量」应为当前背包数 + 1；否则会立即误判为已完成（count >= startCount 恒真）。
        int before = client.player != null ? client.player.getInventory().count(sourceItem) : 0;
        this.startCount = before + 1;
        this.phase = Phase.BREAK;
        this.timer = 0;
        this.recoverTimer = 0;
        this.pathing = false;
        this.failMessage = "";
        // 扫末影箱模式：仅当目标是末影箱时启用（用户只要求清初影箱，绝不误扫潜影盒）。
        this.swept.clear();
        if (sweep && block == Blocks.ENDER_CHEST) {
            this.sweepExtra = true;
            this.sweepRadius = radius;
            this.swept.add(pos); // 主箱稍后挖掉，先登记避免重复扫描
        } else {
            this.sweepExtra = false;
        }
    }

    public Phase phase() { return phase; }
    public boolean isDone() { return phase == Phase.DONE; }
    public boolean isFail() { return phase == Phase.FAIL; }
    public String failMessage() { return failMessage; }

    public void tick() {
        switch (phase) {
            case HOLD -> doHold();
            case PLACE -> doPlace();
            case PLACE_CONFIRM -> doPlaceConfirm();
            case AIM -> doAim();
            case OPEN -> doOpen();
            case ACTIVE -> doActive();
            case CLOSING -> doClosing();
            case BREAK -> doBreak();
            case MINE -> doMine();
            case RECOVER -> doRecover();
            case DIG -> doDig();
            default -> { }
        }
    }

    // ------------------------------------------------------------------ HOLD
    private void doHold() {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            fail("无玩家");
            return;
        }
        // ★2.6.99：上一个容器界面（上一个取盒/还盒访问）还没真正关掉时，绝不能发放置包 ——
        //   实跑取证 2026-10-20 21:57:05：图腾/烟花取盒后立刻进 SH，末影箱界面仍在，
        //   放置包被服务端忽略，盒子却从背包里消失，随后报「无法放置末影箱」。
        //   瓶子那次之所以成功，是因为 21:57:35 界面超时被强关后才进 SH。
        if (p.currentScreenHandler != p.playerScreenHandler || client.currentScreen != null) {
            closeScreenNow();
            if (++prePlaceScreenWait > 30) {
                fail("上一个容器界面一直关不掉，无法放置" + purpose);
                return;
            }
            return;
        }
        prePlaceScreenWait = 0;
        // ★2.6.99：取盒流程指定了「刚取出的那一盒」的背包槽 → 只换这一盒。
        //   该格已不是潜影盒（被服务端校正/合并）时回退到普通扫描。
        if (preferredSourceSlot >= 0) {
            ItemStack pref = preferredSourceSlot < p.getInventory().size()
                    ? p.getInventory().getStack(preferredSourceSlot) : ItemStack.EMPTY;
            if (source.test(pref)) {
                if (!SlotUtil.ensureHoldingExact(client, p, preferredSourceSlot)) {
                    fail("无法手持刚取出的" + purpose + "（背包槽 " + preferredSourceSlot + " 换手失败）");
                    return;
                }
                sourceItem = pref.getItem();
                startCount = p.getInventory().count(sourceItem);
                if (p.getMainHandStack().isOf(sourceItem)) {
                    phase = Phase.PLACE;
                } else if (++holdWait > HOLD_SYNC_WAIT) {
                    fail("无法手持刚取出的" + purpose + "（换手已发出但主手一直未持有）");
                }
                return;
            }
            preferredSourceSlot = -1;
        }
        if (source.test(p.getMainHandStack())) {
            sourceItem = p.getMainHandStack().getItem();
            startCount = p.getInventory().count(sourceItem);
            phase = Phase.PLACE;
            return;
        }
        for (int i = 0; i < p.getInventory().size(); i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (source.test(s)) {
                if (!SlotUtil.ensureHolding(client, p, s.getItem())) {
                    fail("无法手持容器物品（背包中找不到该容器）");
                    return;
                }
                sourceItem = s.getItem();
                startCount = p.getInventory().count(sourceItem);
                // ensureHolding 已发出换手持包（选中/ SWAP）。本地乐观更新通常即时生效；
                // 若主手此刻尚未持有该物品（SWAP 同步滞后 1~2 tick），给 HOLD_SYNC_WAIT tick 等同步，
                // 期间不前进也不误 fail——避免「SWAP 刚发就被误判为无法手持」而中止补给。
                if (p.getMainHandStack().isOf(s.getItem())) {
                    phase = Phase.PLACE;
                } else if (++holdWait > HOLD_SYNC_WAIT) {
                    fail("无法手持容器物品（换手持包已发出但主手一直未持有该容器——可能屏幕未关闭或同步异常）");
                }
                return;
            }
        }
        fail("背包中找不到「" + purpose + "」（补给所需的" + purpose
                + "不在背包里——若是末影箱，请直接放在背包中，不要把它再塞进别的潜影盒）");
    }

    // ------------------------------------------------------------------ PLACE
    private void doPlace() {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            fail("无玩家");
            return;
        }
        // 末影箱只有用精准采集镐破坏才会掉落本体。身上没有精准采集镐就绝不放置，
        // 干净 fail 让玩家手动处理，绝不悄无声息摧毁末影箱（与 RustElytraClient 端判断一致：
        // 精准采集镐作为常备装备放在快捷栏，不尝试从盒里自动掏取）。
        if (sourceItem == Items.ENDER_CHEST && !hasSilkTouchPickaxe(client, p)) {
            fail("无法放置末影箱：回收末影箱需要精准采集镐，背包中未找到，已取消以免丢失末影箱");
            return;
        }
        if (support == null) {
            support = (fixedSupport != null) ? fixedSupport : findSupport(client, p);
            if (support == null) {
                if (fixedSupport != null) {
                    // 指定放置点不可用（被占/无支撑）：直接失败，绝不强行挖龛（那会偏离用户指定的位置语义）。
                    fail("指定的放置点不可用（被占或无支撑），取消以免遗留方块");
                    return;
                }
                // 没有现成放置点 → 创造条件：用镐子挖出一个「放置龛」（箱体空气 + 上方净空 + 下方实心）。
                BlockPos floor = findDigFloor(client, p);
                if (floor == null) {
                    fail("无法放置末影箱：附近无可用放置点，且无法用镐子挖出空间（被不可破坏方块完全封闭）");
                    return;
                }
                this.digFloor = floor;
                this.digStage = 0;
                this.digTimer = 0;
                phase = Phase.DIG;
                return;
            }
            placed = support.offset(Direction.UP);
            placeSide = Direction.UP;
        }
        // ★2.6.99：放置点被非可替换方块占着时不要再发放置包 —— 服务端会拒绝，盒子却可能从背包消失。
        BlockState target = client.world.getBlockState(placed);
        if (!target.isAir() && !target.isReplaceable()) {
            fail("放置点 " + placed.toShortString() + " 已被 " + target.getBlock() + " 占用，取消放置以免丢"
                    + purpose);
            return;
        }
        // 参照 Alien Bot 的 BlockUtil.placeBlock / clickBlock：放置前先朝支撑块看一眼，
        // 让客户端据此生成放置动画、服务端按视线方向校验，放置更可靠（避免玩家看向别处时放置失败）。
        if (placeSettle < 1) {
            lookAt(p, Vec3d.ofCenter(support));
            placeSettle++;
            return;
        }
        placeSettle = 0;
        // 放置交互前确保玩家已停稳：移动中发放置包会让视线 ray 与放置位置不符 → Grim RotationPlace。
        // 释放移动键并等玩家静止后再进入 AIM（下一 tick 重进 doPlace）。
        if ((p.getVelocity().x * p.getVelocity().x + p.getVelocity().z * p.getVelocity().z) > 0.003) {
            releaseMoveKeys();
            // ★2.6.255（用户 2026-11-05 批准）：**主动把水平速度清零，并且不许无限等。**
            //   实跑 08:55：盒子已在手上（背包潜影盒=0），放置包却一拍都没发 —— 每拍都卡在这条 return 上，
            //   目标格始终 air（1162），随后盒子回到背包（背包潜影盒=1）、报「无法打开末影箱」。
            //   旧写法只 releaseMoveKeys()，水平速度靠摩擦衰减；站在末影箱旁边的格子里永远 >0.003。
            p.setVelocity(0.0, p.getVelocity().y, 0.0);
            if (++placeStillWait <= PLACE_STILL_MAX) {
                return;                      // 等它真正静下来（最多 20 拍）
            }
            placeStillWait = 0;              // 到点仍不静 → 不再等，往下发放置包
        } else {
            placeStillWait = 0;
        }
        // 进入 AIM 阶段：先朝支撑块顶面中心发旋转包、静候几 tick 让服务器应用，再发选中槽包+放置包。
        // （直接照搬 RustElytraClient 的「看一眼再 delay(3) 再交互」，避免旋转包与交互包同 tick 被 Grim 拒。）
        aimAt(p, support, Direction.UP, Phase.PLACE_CONFIRM);
        timer = 0;
        // 放置包已发出，但客户端此刻仍显示该格为空气（方块需等服务端确认+客户端收到方块更新）。
        // 不能立刻 DONE/OPEN——否则之后 openAt 同一位置时 getBlockState 仍是空气会误判"未确认"。
        // 进入 PLACE_CONFIRM 等待方块真正出现在世界上，再决定 DONE(placeOnly) 或 OPEN。
        phase = Phase.PLACE_CONFIRM;
    }

    // ------------------------------------------------------------------ PLACE_CONFIRM
    // 放置包已发出，等待服务端确认方块真正出现在世界上（客户端 getBlockState(placed) 不再是空气）。
    // 关键：placeOnly 模式下旧逻辑是「interactAt 后就 phase=DONE」，但此时方块很可能还没同步回来，
    // 之后 openAt(同一位置) 时 doOpen 看到 getBlockState(placed).isAir()==true 会误判「服务器未确认」→ FAIL。
    // 故这里显式等待方块出现，确认放置成功后才 DONE/OPEN，保证 placedEnderChest 记录的是真实已放置的方块。
    private void doPlaceConfirm() {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            fail("无玩家");
            return;
        }
        // 保持视线朝支撑块顶面中心，避免玩家视角飘走导致后续交互异常，
        // 同时确保重发放置包时视线射线确实穿过支撑块顶面（Grim 按视线 ray 校验放置位置）。
        lookAt(p, Vec3d.ofCenter(support));
        if (!client.world.getBlockState(placed).isAir()) {
            // 方块已确认存在：放置成功。
            if (placeOnly) {
                phase = Phase.DONE; // 仅放置模式：留在地上供之后「回来打开取物」
            } else {
                phase = Phase.OPEN;
            }
            timer = 0;
            return;
        }
        timer++;
        // 放置包已发出但服务端一直未确认方块出现：周期性重发放置包。
        // Grim 等反作弊会按延迟/顺序偶发丢弃 use 包，或放置瞬间客户端视角未完全对准导致射线校验未过；
        // 每隔 PLACE_RESEND_INTERVAL tick 重新朝支撑块顶面中心看一眼并重发放置包，给服务器多次接收机会。
        if (timer % PLACE_RESEND_INTERVAL == 0) {
            // 重发也走 AIM：先朝支撑块顶面中心看、静候后再发放置包（同首次放置，确保 Grim 校验通过）。
            aimAt(p, support, Direction.UP, Phase.PLACE_CONFIRM);
        }
        if (timer > PLACE_CONFIRM_MAX) {
            // 多次重发后仍无确认，认定放置失败（被阻挡/位置不合法/视线校验始终未过/Grim 拒放）。
            fail("无法放置" + purpose + "：放置包已多次重发但服务端一直未确认方块出现（可能被阻挡、位置不合法或视线校验未通过）");
        }
    }

    // ------------------------------------------------------------------ DIG
    // 没有现成放置点时，挖出一个「放置龛」：找一块实心支撑 floor，把 floor 上方两格（箱体格 + 头顶格）
    // 挖空（若为方块），形成「空气 + 上方空气 + 下方实心」的合法放置点，再放置容器。
    private void doDig() {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            fail("无玩家");
            return;
        }
        // 挖方块用镐子（无镐则尝试切到任意镐子）。
        if (!holdingPickaxe(p)) {
            if (!ensurePickaxe(p)) {
                fail("无法手持镐子以挖出放置空间");
                return;
            }
        }
        BlockPos upper = digFloor.up();
        BlockPos upper2 = digFloor.up(2);
        if (digStage == 0) {
            if (client.world.getBlockState(upper).isAir()) {
                digStage = 1;
            } else {
                mineBlock(p, upper);
                if (client.world.getBlockState(upper).isAir()) {
                    digStage = 1;
                }
            }
        }
        if (digStage == 1) {
            if (client.world.getBlockState(upper2).isAir()) {
                digStage = 2;
            } else {
                mineBlock(p, upper2);
                if (client.world.getBlockState(upper2).isAir()) {
                    digStage = 2;
                }
            }
        }
        if (digStage == 2) {
            // 龛已挖好：切回容器物品并放置。
            if (!SlotUtil.ensureHolding(client, p, sourceItem)) {
                fail("无法手持容器物品");
                return;
            }
            support = digFloor;
            placed = digFloor.up();
            placeSide = Direction.UP;
            aimAt(p, support, Direction.UP, Phase.PLACE_CONFIRM);
            timer = 0;
            // 同 doPlace：放置后进入 PLACE_CONFIRM 等待服务端确认方块存在，再 DONE/OPEN。
            phase = Phase.PLACE_CONFIRM;
        }
    }

    private void mineBlock(ClientPlayerEntity p, BlockPos pos) {
        releaseMovement(); // 站定，避免移动导致挖掘被客户端 abort → 重启挖不掉
        lookAt(p, Vec3d.ofCenter(pos));
        // 取朝向玩家的可达面，而非固定 UP：玩家在方块侧面/下方时，UP 面会被 Grim 判为不可能破坏 → position_break_a
        client.interactionManager.updateBlockBreakingProgress(pos, InteractionUtil.faceTowardPlayer(p, pos));
    }

    private boolean holdingPickaxe(ClientPlayerEntity p) {
        return p.getMainHandStack().isIn(ItemTags.PICKAXES);
    }

    private boolean ensurePickaxe(ClientPlayerEntity p) {
        if (SlotUtil.isEating(p)) return false; // 进食中：不切换，等进食完成再切
        // 镐子锁定在快捷栏 1 号（index 0）：挖放置龛时切到 1 号即可。
        return SlotUtil.ensurePickaxeSlot1(client, p);
    }

    // ------------------------------------------------------------------ OPEN
    private void doOpen() {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            fail("无玩家");
            return;
        }
        ScreenHandler h = p.currentScreenHandler;
        boolean anyContainerOpen = (h != null && h != p.playerScreenHandler
                && (h instanceof GenericContainerScreenHandler || h instanceof ShulkerBoxScreenHandler));
        if (anyContainerOpen) {
            if (!ourScreen) {
                // 上一个访问遗留的容器界面仍未关闭（网络/关闭延迟）：若直接把它当成我们要开的容器，
                // 会误扫到错误容器（典型：EC 阶段把上一个潜影盒界面当末影箱扫描 → 误报
                // 「末影箱内没有任何潜影盒」，真实末影箱里的盒被漏掉、补给中断）。
                // 先关掉遗留界面并稍等，下一轮再开真正目标容器。
                closeScreenNow();
                if (++strayTicks > 20) {
                    fail("容器屏幕无法关闭（被其他界面占用，无法继续补给）");
                }
                return;
            }
            // 是我们为本次访问打开的屏幕：进入操作阶段。
            phase = Phase.ACTIVE;
            timer = 0;
            activeTimer = 0;
            return;
        }
        // 没有容器界面开着：先确认放置的方块已出现在世界上（针对 openAt 的末影箱 / begin 放置的潜影盒）。
        strayTicks = 0;
        // ★ 靠近：玩家离目标容器过远时先寻路到其脚底，到位后再开屏。
        //   否则 openAt 会因开屏距离上限而 FAIL（"无法开屏"超时），上层误判补给失败 →
        //   反复 SUPPLY_RECOVER_EC 挖回末影箱 + 重新放置末影箱死循环。
        //   末影箱按需求随机放在脚底水平面（可能离玩家十几格），而 doSupplyReturn 只回 supplySpot（≠ placedEnderChest），
        //   故必须在此自带寻路靠近，与放置点远近解耦。
        if (placed != null && !p.getBlockPos().isWithinDistance(placed, 4.5)) {
            // ★ 必须传 Baritone 实例（getPrimary），绝不能传 client（MinecraftClient）：
            //   isPathing/pathTo 内部会把参数强转为 IBaritone，传 client 会 ClassCastException 直接崩游戏。
            Object bar = BaritoneBridge.getPrimary();
            if (bar != null && !BaritoneBridge.isPathing(bar)) {
                BaritoneBridge.pathTo(bar, placed.down());
            }
            if (++nearTimer > 200) {
                fail("无法走到容器旁（开屏距离过远且寻路失败），补给中止");
            }
            return;
        }
        nearTimer = 0;
        if (placed == null || client.world.getBlockState(placed).isAir()) {
            timer++;
            if (placed != null) lookAt(p, Vec3d.ofCenter(placed)); // 保持视线朝放置位，便于方块出现后即时开屏
            if (timer > 40) {
                // ★2.6.220（诊断）：把"它到底在查哪一格"打出来 —— 一次就能判定是坐标为空还是坐标错了。
                System.out.println("[补给·诊断] 打开失败：记录坐标 placed=" + placed
                    + "，该格方块=" + (placed == null ? "（null）" : client.world.getBlockState(placed).getBlock())
                    + "，玩家所在=" + p.getBlockPos().toShortString());
                fail("无法打开末影箱：放置的方块一直未出现在世界上（放置可能已被服务端拒绝，"
                        + "请检查视线是否对准支撑块、周围是否有遮挡）");
            }
            return;
        }
        // 方块已存在：先标记界面为我们打开的，再进入 AIM 阶段朝顶面中心看、静候后发右键开屏包。
        // 开屏命中点统一用「顶面中心」，比侧面更稳——Grim 对「玩家看向容器顶面中心」的开屏校验更宽松。
        // 同样照搬 RustElytraClient 的「看一眼→delay→交互」，避免旋转包与开屏包同 tick 被 Grim 拒。
        ourScreen = true; // 标记：这界面是我们打开的（屏幕打开后据此进入 ACTIVE，不会被当成遗留界面误关）
        screenOpenTicks = 0; // 新开一个界面，计时归零
        if (++timer > 40 + OPEN_SETTLE) {
            fail("无法打开末影箱：方块已放置但一直无法开屏（可能被阻挡或位置不对）");
            return;
        }
        aimAt(p, placed, Direction.UP, Phase.OPEN);
    }

    // ------------------------------------------------------------------ ACTIVE
    private void doActive() {
        screenOpenTicks++;
        ScreenHandler h = client.player.currentScreenHandler;
        if (h == null || h == client.player.playerScreenHandler) {
            // Screen closed unexpectedly.
            phase = Phase.CLOSING;
            timer = 0;
            return;
        }
        // 硬超时：界面已开超过阈值（~7.5s）仍卡着（无论 operate 是否完成）。直接发关屏包（等同按 ESC）
        // 并标记完成，绝不永久卡屏。这是用户「卡住就直接发 ESC」诉求的兜底，独立于 operate 返回值。
        if (screenOpenTicks > SCREEN_HARD_TIMEOUT) {
            chat("§e[fuyi] 容器界面开启超时（" + SCREEN_HARD_TIMEOUT + " tick），直接发送关屏包强制关闭以继续。");
            closeScreenNow();
            // 非 keepPlaced（潜影盒）超时强关也必须把方块挖回，否则遗留在地上。
            phase = keepPlaced ? Phase.DONE : Phase.BREAK;
            return;
        }
        if (opCd > 0) { opCd--; return; } // 节流：等待 OP_INTERVAL tick 再发下一个搬运动作（逐个来、降速）
        if (operator.operate(h, opCursor)) {
            // 操作已完成（如已把空潜影盒/槽位物品移入背包）。不要立刻关屏——先等 OPERATE_SETTLE tick，
            // 让最后一次槽位点击（QUICK_MOVE 是网络事务）被服务端确认、物品真正落入背包，再发关屏包。
            // 否则关屏太快会导致移动未生效（服务端回滚或玩家背包仍是空的），表现为「取不出潜影盒」。
            if (timer < OPERATE_SETTLE) {
                timer++;
                return;
            }
            // 取物完成：当场发关屏包（等同按 ESC）。
            closeScreenNow();
            // ★ 修复「盒子放地上不挖回来」(2026-08-18)：operate 完成后，非 keepPlaced 的方块
            //   （潜影盒）必须进入 BREAK→RECOVER 把方块挖回背包，否则方块永远遗留在世界上。
            //   旧逻辑直接 DONE 跳过了 BREAK，导致每个用于打包/取物的潜影盒都留在地上。
            //   keepPlaced（末影箱）则保留在世界上供之后复用。
            phase = keepPlaced ? Phase.DONE : Phase.BREAK;
        } else {
            timer = 0; // 操作仍在进行（operate 还没返回 true），重置 settle 计数
            opCd = OP_INTERVAL; // 未完成：等 OP_INTERVAL tick 再发下一个原子动作（逐个来、降速）
            // 防卡死：若容器已同步但 operator 长时间不返回 true（物品丢失/同步异常），
            // 强制关闭界面，避免界面永久卡住（用户反馈的「取出后无法关闭界面」兜底）。
            if (++activeTimer > 200) {
                chat("§e[fuyi] 容器操作超时，直接发送关屏包强制关闭界面以继续。");
                closeScreenNow();
                phase = keepPlaced ? Phase.DONE : Phase.BREAK;
                activeTimer = 0;
            }
        }
    }

    // ------------------------------------------------------------------ CLOSING
    private void doClosing() {
        ScreenHandler h = client.player.currentScreenHandler;
        if (h != null && h != client.player.playerScreenHandler) {
            // 关键：仅发网络关闭包不会复位客户端的 currentScreenHandler，也不会关掉 GUI。
            // 必须调用客户端自己的关闭逻辑：closeHandledScreen() 会发 CloseHandledScreenC2SPacket
            // 并把 currentScreenHandler 复位回 playerScreenHandler；再 setScreen(null) 关掉 GUI 屏幕。
            closeScreenNow();
            timer++;
            if (timer > 20) {
                // Force break even if close did not ack (should not happen now).
                timer = 0;
                // keepPlaced 模式：关屏后保留方块（供之后再次打开），不复破坏。
                phase = keepPlaced ? Phase.DONE : Phase.BREAK;
            }
            return;
        }
        timer = 0;
        // keepPlaced 模式：关屏后保留方块（供之后再次打开），不复破坏。
        phase = keepPlaced ? Phase.DONE : Phase.BREAK;
    }

    /** 客户端侧正确关闭当前容器：复位 handler + 关 GUI + 发关闭包。 */
    private void closeScreenNow() {
        if (client.player != null
                && client.player.currentScreenHandler != null
                && client.player.currentScreenHandler != client.player.playerScreenHandler) {
            client.player.closeHandledScreen();
        }
        if (client.currentScreen != null) {
            client.setScreen(null);
        }
        ourScreen = false; // 我们打开的界面已关闭，下次 doOpen 不会把它误当成遗留界面
    }

    // ------------------------------------------------------------------ BREAK
    /**
     * 忠实抄 RustElytraClient 的 mineEnderChest / mineSupplyShulker：
     * 直接用 Baritone 挖掘进程挖掉 placed 处的方块，不手动持镐（Baritone 自行选工具，
     * 玩家背包里已有精准采集镐时它会自动选用）。随后转入 MINE 阶段轮询，直到进程结束
     * 或背包里该物品数量增加（已掉落并拾起）才罢手。
     */
    private void doBreak() {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            fail("无玩家");
            return;
        }
        ScreenHandler h = client.player.currentScreenHandler;
        if (h != null && h != client.player.playerScreenHandler) {
            // Screen still open; close it properly (reset handler + close GUI) then wait.
            closeScreenNow();
            timer++;
            if (timer > 40) {
                fail("容器屏幕无法关闭（已尝试客户端关闭仍未复位，可能被其他界面占用）");
            }
            return;
        }
        timer = 0;
        if (client.world == null) {
            fail("世界异常");
            return;
        }
        // 挖掘回收前：确保快捷栏 1 号（index 0）是镐（末影箱需精准采集），否则 Baritone 无法从快捷栏
        // 选中镐 → 末影箱不被精准采集破坏、掉落本体收不回（补给卡死/丢失末影箱）。
        // 用户要求：读背包，若 1 号不是镐则把镐从背包换到 1 号（用 SlotUtil；优先精准采集镐）。
        boolean slot0WasPick = p.getInventory().getStack(0).isIn(ItemTags.PICKAXES);
        if (!SlotUtil.ensurePickaxeSlot1(client, p)) {
            fail("无法挖掘回收" + purpose + "：背包中没有任何镐（" + purpose
                    + "回收需要镐，末影箱还需精准采集），请检查装备");
            return;
        }
        if (!slot0WasPick) {
            chat("§e[fuyi] 已将镐换入快捷栏 1 号（回收" + purpose + "需要镐，原 1 号不是镐）");
        }
        int have = p.getInventory().count(sourceItem);
        startCount = have; // 记录挖掘前数量，MINE 阶段用以判断「已掉落并拾起」
        Block block = client.world.getBlockState(placed).getBlock();
        // Rust: mine(count + 1, block)。count 取背包已有数量，保证至少挖掉世界里的那 1 个。
        // 末影箱 Rust 用 obsidianCount + 1（末影箱由黑曜石构成），潜影盒用自身数量 + 1。
        int target = have + 1;
        Object b = BaritoneBridge.getPrimary();
        if (b == null) {
            // 无 Baritone：改用玩家镐子手动挖掘（1.21.8 原生），随后自行走向掉落物拾取。
            // 这样即使不安装 Baritone，补给也能完整回收末影箱/潜影盒，不会卡死或遗留方块。
            chat("§e[fuyi] 未检测到 Baritone，改用玩家镐子手动挖掘回收" + purpose + "。");
            minedByBaritone = false;
            mineTimer = 0;
            phase = Phase.MINE;
            return;
        }
        minedByBaritone = true;
        try {
            BaritoneBridge.mine(b, target, block);
        } catch (Throwable t) {
            System.out.println("[fuyi-mod] mineProcess.mine failed: " + t);
            // 不直接 fail 留下末影箱/潜影盒：降级到玩家镐子手动挖掘兜底（站定 + 正确面）。
            chat("§e[fuyi] Baritone 挖掘启动失败，改用玩家镐子手动挖掘回收" + purpose + "。");
            minedByBaritone = false;
            mineTimer = 0;
            phase = Phase.MINE;
            return;
        }
        mineTimer = 0;
        phase = Phase.MINE;
    }

    /**
     * 轮询 Baritone 挖掘进程（忠实抄 Rust 的等待循环 mineEnderChest / mineSupplyShulker）。
     * 完成条件：进程已停 OR 背包里该物品比开始时多（已掉落并拾起）。
     * 超时（末影箱 100tick / 潜影盒 50tick）或离方块过远（>5 格）→ 取消并 fail。
     */
    private void doMine() {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            fail("无玩家");
            return;
        }
        if (minedByBaritone) {
            Object b = BaritoneBridge.getPrimary();
            Object mine = (b != null) ? BaritoneBridge.mineProcess(b) : null;
            int have = p.getInventory().count(sourceItem);
            boolean stillActive = BaritoneBridge.isMineActive(mine);
            boolean blockGone = client.world.getBlockState(placed).isAir();
            boolean gotItem = have > startCount;
            // ★ 修复「Baritone 寻路失败 → 误判末影箱已收回 (2.0.86)」：
            //   旧逻辑「!isMineActive(mine) || have > startCount」会把 Baritone「找不到目标自动 cancel」
            //   误判为「挖完」→ 进入 RECOVER；RECOVER 又只判 have>=startCount（doBreak 重设后
            //   startCount=have_before_mine，have 没变 == startCount，恒满足 >=）→ 立即 finish() →
            //   末影箱永远留在地上、placedEnderChest 仍被错误置 null → 下轮又开新末影箱 → 死循环。
            //   截图实证(2026-08-18 01:47)：「Unable to find any path to ender_chest, canceling mine」
            //   后立即「末影箱已回背包（潜影盒全部归位）」，实则末影箱仍在。
            //   正确硬条件：方块已消失（blockGone）且玩家已拿回（gotItem）才进 RECOVER。
            //   Baritone 停但方块还在（最常见：寻路失败）→ 必须降级手动挖掘，不能 finish()。
            if (blockGone && gotItem) {
                BaritoneBridge.cancelMine(mine);
                phase = Phase.RECOVER;
                recoverTimer = 0;
                return;
            }
            if (!stillActive && !blockGone) {
                // Baritone 已停（cancel/出错）但方块还在地上：100% 是 Baritone 寻路/挖掘失败，
                // 降级到玩家镐子手动挖掘（站定 + 朝向玩家面 + 持续 updateBlockBreakingProgress）。
                // 若不降级就直接 finish() → 末影箱永远留在地上、且死循环（用户多次反馈）。
                BaritoneBridge.cancelMine(mine);
                chat("§e[fuyi] Baritone 挖掘" + purpose + "未能完成（寻路失败/方块无法到达），改用玩家镐子手动挖掘回收。");
                minedByBaritone = false;
                mineTimer = 0;
                return;
            }
            mineTimer++;
            int limit = (sourceItem == Items.ENDER_CHEST) ? 100 : 50;
            if (mineTimer > limit || !p.getBlockPos().isWithinDistance(placed, 5)) {
                BaritoneBridge.cancelMine(mine);
                // 不直接 fail 留下方块：降级到玩家镐子手动挖掘兜底（站定 + 正确面）。
                chat("§e[fuyi] Baritone 挖掘" + purpose + "超时，改用玩家镐子手动挖掘回收。");
                minedByBaritone = false;
                mineTimer = 0;
                return;
            }
            return;
        }
        // 手动挖掘：朝放置块持续破坏，直到方块消失（玩家已持镐并看向它）。
        if (client.world.getBlockState(placed).isAir()) {
            phase = Phase.RECOVER;
            recoverTimer = 0;
            return;
        }
        releaseMovement(); // 站定，避免移动导致挖掘 abort → 重启挖不掉
        lookAt(p, Vec3d.ofCenter(placed));
        // 取朝向玩家的可达面，而非固定 UP（玩家在方块侧面/下方时 UP 面触发 Grim position_break_a → 末影箱收不回）
        client.interactionManager.updateBlockBreakingProgress(placed, InteractionUtil.faceTowardPlayer(p, placed));
        mineTimer++;
        if (mineTimer > 240) {
            fail("手动挖掘" + purpose + "超时（镐子可能未持稳或方块不可破），请手动收回" + purpose);
        }
    }

    // ------------------------------------------------------------------ RECOVER
    private void doRecover() {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            fail("无玩家");
            return;
        }
        int have = p.getInventory().count(sourceItem);
        boolean blockGone = client.world.getBlockState(placed).isAir();
        boolean gotItem = have >= startCount;
        // ★ 修复「Baritone 误判完成后 RECOVER 立即 finish (2.0.86)」：
        //   旧逻辑仅判 have >= startCount（doBreak 重设后 startCount = have_before_mine，
        //   have 没变 == startCount 恒满足）→ 刚进 RECOVER 第一 tick 就 finish()，
        //   方块根本没被挖掉、玩家也没真拿回 → finish() 把 phase 切到 DONE。
        //   正确硬条件：方块已消失（blockGone）才算真正完成。
        //   若 gotItem=true 但 blockGone=false（极少见，可能是背包数由别处变化）→ 仍按「未完成」走，
        //   走完 doRecover 流程仍能在下面被掉落物寻路/降级手动挖掘兜底。
        if (blockGone && gotItem) {
            releaseMovement();
            // 扫末影箱模式：主箱已收回，继续检查周围是否还有别的末影箱（非本次放置的），有则一并挖掉回收。
            if (sweepExtra && sourceItem == Items.ENDER_CHEST && sweepNext()) {
                return; // 已切到下一处末影箱，回到 BREAK 阶段继续挖
            }
            finish();
            return;
        }
        // ★ 2026-09-21（用户实报「挖掉的盒子没捡起来」，autovault_20260921_142720）：
        //   掉落物定位改成「**递增半径 + 走回挖掉那一列**」。
        //   旧实现写死半径 6 格（nearestDrop 里 bestD=36），盒子掉得稍远（有落差 / 被推走 / 掉进旁边的洞里）
        //   就直接判「容器已破坏但未能找回掉落物」放弃 ⇒ 盒子被遗留在世界上、玩家以为"收了"其实没收。
        //   现在：6 → 16 格找；都没有就先**走回「挖掉的那一格」**（掉落物正是在那格中心生成的，走过去既
        //   加载区块又靠近它），最多等 260 tick；再不行扩大到 48 格；仍没有才明确报错（并说明可能掉进岩浆/虚空）。
        ItemEntity drop = nearestDrop(p, sourceItem, 6.0);
        if (drop == null) drop = nearestDrop(p, sourceItem, 16.0);
        if (drop == null && recoverTimer < 260) {
            if (recoverTimer == 0) {
                chat("§e[fuyi] 附近 6/16 格内没找到容器掉落物 → 走回挖掉的那一格继续找："
                        + (placed == null ? "?" : placed.toShortString()));
            }
            recoverTimer++;
            if (placed != null) {
                if (minedByBaritone) {
                    Object b0 = BaritoneBridge.getPrimary();
                    if (b0 != null) {
                        BaritoneBridge.pathNear(b0, placed, 1); // 走到该格附近（它会加载区块并暴露掉落物）
                    }
                } else {
                    walkToward(Vec3d.ofCenter(placed));
                }
            }
            return;
        }
        if (drop == null) drop = nearestDrop(p, sourceItem, 48.0);
        if (drop == null) {
            releaseMovement();
            fail("容器已破坏但 48 格内仍找不到掉落物（" + sourceItem
                    + "）——可能掉进岩浆/虚空或已被其他玩家拿走，请手动处理");
            return;
        }
        recoverTimer = 0; // 找到掉落物：以「走向它」的计时重新开始
        if (minedByBaritone) {
            // 持续朝掉落物寻路，直到真正拾起（count 达到 startCount）才结束。
            // 注意：绝不在「距离 < 1.0」时提前 stopPathing——那会让玩家停在 Minecraft 自动拾取范围之外、
            // 掉落物永远捡不起来（用户反馈的「挖掘后没捡起掉落物」根因）。让 Baritone 真正走到掉落物所在
            // 方块（距离约 0.5），触发玩家碰撞箱+expand 范围内的自动拾取。
            Object b = BaritoneBridge.getPrimary();
            if (b != null && !pathing) {
                BaritoneBridge.pathTo(b, drop.getBlockPos());
                pathing = true;
            }
            if (++recoverTimer > 320) {
                stopPathing();
                pathing = false;
                // ★ 2026-09-21：区分「走不到」和「走到了却捡不起来」——后者最常见的原因就是背包没有空位
                //   （走到掉落物旁边，自动拾取因为没有空格而失败，玩家看起来就是"挖了没捡起来"）。
                boolean reached = p.getLerpedPos(1.0F).squaredDistanceTo(drop.getLerpedPos(1.0F)) <= 1.5 * 1.5;
                fail("无法回收容器掉落物（" + (reached ? "已走到掉落物旁边但仍未拾取" + (hasEmptySlot(p) ? "" : "：背包无空位") : "走不到掉落物位置")
                        + "），物品仍在地上，请手动拾取");
            }
        } else {
            // 无 Baritone：自行朝掉落物走，触发原生拾取（1.21.8 玩家靠近即捡）。
            Vec3d d = drop.getLerpedPos(1.0F);
            double dist = p.getLerpedPos(1.0F).squaredDistanceTo(d);
            if (dist <= 1.3 * 1.3) {
                releaseMovement();
                if (++recoverTimer > 120) {
                    fail("容器掉落物已在身边但未被拾取（可能被阻挡），请手动拾取");
                }
                return;
            }
            walkToward(d);
            recoverTimer = 0;
        }
    }

    private void finish() {
        releaseMovement();
        if (pathing) {
            stopPathing();
            pathing = false;
        }
        phase = Phase.DONE;
    }

    /** ★ 2026-09-21：背包 0..35 是否还有空槽（掉落物自动拾取需要空位；没有空位时"走到跟前也捡不起来"）。 */
    private static boolean hasEmptySlot(ClientPlayerEntity p) {
        if (p == null) return true;
        var inv = p.getInventory();
        for (int i = 0; i <= 35; i++) {
            if (inv.getStack(i).isEmpty()) return true;
        }
        return false;
    }

    private void fail(String msg) {
        releaseMovement();
        if (pathing) {
            stopPathing();
            pathing = false;
        }
        this.failMessage = msg;
        this.phase = Phase.FAIL;
        chat("§c[fuyi] 容器操作失败：" + msg);
    }

    private void chat(String msg) {
        if (!chatMuted && client.player != null) {
            client.player.sendMessage(Text.literal(msg), false);
        }
        System.out.println("[fuyi-mod] " + msg);
    }

    private static void stopPathing() {
        try {
            BaritoneBridge.cancel(BaritoneBridge.getPrimary());
        } catch (Throwable ignore) {
        }
    }

    /** 无 Baritone 时，朝目标点设置玩家朝向并长按前进键，自行走过去（用于捡起刚挖出的掉落物）。 */
    private void walkToward(Vec3d target) {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            return;
        }
        double dx = target.x - p.getX();
        double dz = target.z - p.getZ();
        float wantYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        p.setYaw(MathHelper.wrapDegrees(wantYaw));
        p.setPitch(0f);
        client.options.forwardKey.setPressed(true);
    }

    /** 松开移动键（进入/退出任何阶段前都调一次，避免卡在一直前进）。 */
    private void releaseMovement() {
        client.options.forwardKey.setPressed(false);
    }

    // ------------------------------------------------------------------ helpers
    // 参照 Alien Bot 的放置点搜索（BlockUtil.getSphere(3.0F, eyePos) + clientCanPlace +
    // 下方实心且可点击 + 上方净空）：在以玩家为中心 3×3×3 立方内寻找「box 本身为空气/可替换、
    // box 上方有净空、box 正下方为实心且可点击的支撑块」的放置点，取离玩家最近者。比原先只查
    // ±1 四向更可靠——在试炼密室 2 格高走廊等狭窄环境也能找到合法位置，避免频繁触发「无放置点」重定位。
    public static BlockPos findSupport(MinecraftClient client, ClientPlayerEntity p) {
        World w = client.world;
        if (w == null) {
            return null;
        }
        BlockPos origin = p.getBlockPos();
        int radius = 3; // 与 Alien Bot 的 getSphere(3.0F) 一致
        BlockPos bestBox = null;
        double bestD = Double.MAX_VALUE;
        // 放置点必须离玩家至少 2 格——玩家碰撞箱宽 0.6（半径 0.3），紧贴 1 格内的方块
        // 会被玩家体积遮挡导致放置失败。取「最近但不少于 2 格」的放置点。
        double minD = 2.0 * 2.0; // 4.0
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos box = origin.add(dx, dy, dz);
                    if (!canPlaceContainer(w, box)) {
                        continue;
                    }
                    if (box.equals(origin) || box.equals(origin.up())) {
                        continue; // 不能放在玩家自身占据的两格内，否则会被挤出/窒息
                    }
                    double d = p.squaredDistanceTo(box.toCenterPos());
                    if (d < minD) {
                        continue; // 离玩家太近（< 2 格），玩家体积会遮挡放置
                    }
                    // 取离玩家最近（与 Alien「closest」一致）
                    if (d < bestD) {
                        bestD = d;
                        bestBox = box;
                    }
                }
            }
        }
        return bestBox == null ? null : bestBox.down(); // 返回支撑方块
    }

    /** 找不到现成放置点时，寻找一块「可挖出放置龛」的实心支撑方块：其上方两格（箱体格+头顶格）
     *  可被挖空（非空气、非基岩、非液体），且挖出的箱体格不在玩家自身占据的两格内、在可挖掘距离内。
     *  返回该支撑方块（实心块）；找不到则返回 null（被基岩等不可破坏方块完全封闭）。 */
    private static BlockPos findDigFloor(MinecraftClient client, ClientPlayerEntity p) {
        World w = client.world;
        if (w == null) {
            return null;
        }
        BlockPos origin = p.getBlockPos(); // 玩家脚下的空气格（身体所在）
        int r = 3; // 扩大搜索范围以兼顾「离玩家 >= 2 格」+「可挖掘距离内」
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        double minD = 2.0 * 2.0; // 箱体格离玩家至少 2 格，避免玩家体积遮挡放置
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos floor = origin.add(dx, dy, dz);
                    if (!w.getBlockState(floor).isSolidBlock(w, floor)) {
                        continue; // 支撑必须实心
                    }
                    BlockPos up = floor.up();
                    BlockPos up2 = floor.up(2);
                    BlockState us = w.getBlockState(up);
                    BlockState us2 = w.getBlockState(up2);
                    if (!us.isAir() && !mineable(us)) {
                        continue; // 箱体格不可挖（基岩等）
                    }
                    if (!us2.isAir() && !mineable(us2)) {
                        continue; // 头顶格不可挖
                    }
                    // 挖出的箱体格不能落在玩家自身两格内（否则放置会卡/玩家窒息）
                    if (up.equals(origin) || up.equals(origin.up())) {
                        continue;
                    }
                    double boxD = p.squaredDistanceTo(up.toCenterPos());
                    if (boxD < minD) {
                        continue; // 离玩家太近（< 2 格），玩家体积会遮挡放置
                    }
                    // 必须在可挖掘距离内（约 2.5 格，放宽以兼顾距离门槛）
                    if (boxD > 6.25) {
                        continue;
                    }
                    if (boxD < bestD) {
                        bestD = boxD;
                        best = floor;
                    }
                }
            }
        }
        return best;
    }

    /** 该方块是否可被镐子挖掉（用于挖放置龛）；空气/基岩/**任何流体**不可挖。
     *  ★2.3.98（用户 2026-09-29："你没有将非源流体排除。也就是说你只排除了水源，而没有排除流体水。"）：
     *  原来这里判的是 {@code getFluidState().isStill()} —— **只认"水源（静水）"**：
     *  {@code isStill()} 对流动水（level 1~7）返回 false ⇒ 流动水会被判成"可挖"。
     *  改成 {@code !getFluidState().isEmpty()}（水源 + 流动水 + 水logged 方块全都算流体）。 */
    private static boolean mineable(BlockState s) {
        if (s.isAir()) {
            return false;
        }
        if (s.isOf(Blocks.BEDROCK)) {
            return false;
        }
        if (!s.getFluidState().isEmpty()) {
            return false;
        }
        return true;
    }

    /** 与 Alien Bot 一致的放置点判定：box 本身空气/可替换、box 上方需有净空(headroom)、
     *  box 正下方为实心且非液体的可点击支撑块。
     *  ★2.3.98：支撑块的流体判据同 {@link #mineable} —— 流动水也要排除（原来只排除了水源）。 */
    private static boolean canPlaceContainer(World w, BlockPos box) {
        BlockState self = w.getBlockState(box);
        if (!self.isAir() && !self.isReplaceable()) {
            return false;
        }
        if (!w.getBlockState(box.up()).isAir()) {
            return false; // 头顶净空，避免箱子被卡/玩家窒息
        }
        BlockState below = w.getBlockState(box.down());
        if (!below.isSolidBlock(w, box.down())) {
            return false; // 支撑必须实心
        }
        if (!below.getFluidState().isEmpty()) {
            return false; // 支撑不能是液体（水源/流动水都算）
        }
        return true;
    }

    // ★2.3.48（用户 2026-09-26 反问："盒子它自己占一格，打开要一格，那不就是两格？……有区别吗？"）
    //   这里原有 private static boolean canPlaceContainer2Air(...) —— 要求 box 上方**两格**都是空气
    //   （box.up() 与 box.up(2)），注释还写着"用于末影箱/打包盒放置：**用户要求**「脚底水平上方至少两格空气」"。
    //   **全树穷尽搜索：这条"用户要求"在任何文档里都没有出处**，只存在于该注释自身。
    //   而物理需求是：盒子本体占 1 格 + 开盒要头上 1 格 = **共 2 格**；该判据比它**多要一格**。
    //   在按用户要求挖的 3×3×2 房间里（竖直只有 2 格），3×3 环里**没有任何一格**能过这个判据 →
    //   用它的查找函数恒返回 null → 调用方把 null 当 fixedSupport 传进 begin(...) 时与"没指定"无法区分
    //   → doPlace() 静默退化成 findSupport（以玩家为中心 ±3）→ 盒子落到末影箱 8 格外（2026-09-26 实报）。
    //   故**该函数整体删除**；本项目所有放置点查找统一用 canPlaceContainer（box 上方一格空气）。

    /**
     * 随机选择一个「脚底水平（及附近）、box 上方一格空气」的合法放置支撑块，用于末影箱放置
     * （随机 + 脚下水平，而非总是取最近点）。
     * 返回支撑块（实心块，box = support.up()）；找不到返回 null（上层退化为 findSupport 最近点）。
     *
     * <p>★2.3.48：判据由「上方两格空气」改为 {@link #canPlaceContainer}（上方一格）——「两格」那条
     * 在 3×3×2 房间（竖直 2 格）里恒不成立，且其注释里的"用户要求"全树查不到出处（见上方说明）。
     * <b>本函数当前没有任何调用者</b>（2026-09-26 核实），保留仅为不删既有 API。
     */
    public static BlockPos findSupportFeetLevelRandom(MinecraftClient client, ClientPlayerEntity p) {
        World w = client.world;
        if (w == null) {
            return null;
        }
        BlockPos origin = p.getBlockPos();
        int radius = 3;
        java.util.List<BlockPos> candidates = new java.util.ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            // dy 下界为 0：放置点（box）永远不低于玩家脚底（dy=-1 会把末影箱放进脚底下的凹坑）。
            // 上界 2 作为「脚底水平被遮挡（如低矮天花板）」时的抬升兜底，绝不掉坑。
            for (int dy = 0; dy <= 2; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos box = origin.add(dx, dy, dz);
                    if (box.equals(origin) || box.equals(origin.up())) {
                        continue; // 不能放在玩家自身占据的两格内
                    }
                    if (!canPlaceContainer(w, box)) {
                        continue; // ★2.3.48：上方一格空气（原为 canPlaceContainer2Air＝两格，见上方说明）
                    }
                    double d = p.squaredDistanceTo(box.toCenterPos());
                    if (d < 4.0) {
                        continue; // 离玩家太近（< 2 格），玩家体积会遮挡放置
                    }
                    candidates.add(box.down()); // 记录支撑块
                }
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        return candidates.get((int) (java.lang.Math.random() * candidates.size()));
    }

    /**
     * 末影箱已放置在 ecBox（box 位置），在其「四邻（同高）」找一个可放置潜影盒的支撑块：
     * 返回该邻格的支撑块（=邻格.down()）；找不到返回 null（上层退化为自动找点）。
     * 自动跳过玩家自身占据的两格。
     *
     * <p>★2.3.48：判据改为 {@link #canPlaceContainer}（上方一格）；<b>本函数当前没有任何调用者</b>
     * （2026-09-26 核实），保留仅为不删既有 API。
     */
    /**
     * 在玩家周围 radius 格内找「已作为方块放置在世界上」的末影箱，返回其位置；找不到返回 null。
     * 用途：「固定只放置一个末影箱」的兜底——若因重置丢失 placedEnderChest 引用但末影箱仍在地上，
     * 复用它而非再放一个（避免打包中途 STOP→reset→重跑 PLACE 导致地上出现两个末影箱）。
     */
    public static BlockPos findPlacedEnderChestNear(MinecraftClient client, ClientPlayerEntity p, int radius) {
        if (client == null || client.world == null || p == null) return null;
        World w = client.world;
        BlockPos origin = p.getBlockPos();
        for (int dx = -radius; dx <= radius; dx++)
            for (int dy = -radius; dy <= radius; dy++)
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos bp = origin.add(dx, dy, dz);
                    if (w.getBlockState(bp).isOf(Blocks.ENDER_CHEST)) return bp;
                }
        return null;
    }

    /**
     * ★ 2.0.103：在玩家周围 radius 格内找「已作为方块放置在世界上」的潜影盒，返回其位置；找不到返回 null。
     * 用途：收尾时若取物界面被强关导致潜影盒遗留世界上，先挖回背包再还末影箱，避免孤儿化。
     */
    public static BlockPos findPlacedShulkerNear(MinecraftClient client, ClientPlayerEntity p, int radius) {
        if (client == null || client.world == null || p == null) return null;
        World w = client.world;
        BlockPos origin = p.getBlockPos();
        for (int dx = -radius; dx <= radius; dx++)
            for (int dy = -radius; dy <= radius; dy++)
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos bp = origin.add(dx, dy, dz);
                    if (w.getBlockState(bp).getBlock() instanceof net.minecraft.block.ShulkerBoxBlock) return bp;
                }
        return null;
    }

    public static BlockPos findAdjacentSupport(MinecraftClient client, BlockPos ecBox) {
        if (ecBox == null || client == null || client.world == null || client.player == null) {
            return null;
        }
        World w = client.world;
        BlockPos origin = client.player.getBlockPos();
        int[][] dirs = { {1, 0}, {-1, 0}, {0, 1}, {0, -1} };
        java.util.List<BlockPos> cands = new java.util.ArrayList<>();
        for (int[] d : dirs) {
            BlockPos box = ecBox.add(d[0], 0, d[1]); // 同高四邻
            if (box.equals(origin) || box.equals(origin.up())) {
                continue; // 跳过玩家自身占据的两格
            }
            if (canPlaceContainer(w, box)) {
                cands.add(box.down());
            }
        }
        if (cands.isEmpty()) {
            return null;
        }
        return cands.get((int) (java.lang.Math.random() * cands.size()));
    }

    /**
     * 在玩家周围更大范围（radius 格立方）内寻找一个「合法放置点」的支撑方块：要求该方块为实心、
     * 其上方两格均为空气（玩家可站在其上、头顶有净空）。用于在「就地无放置点」时，由上层把玩家
     * 寻路带到该支撑方块上方，再重试放置末影箱/潜影盒。
     * 返回支撑方块（实心块）本身；调用方应让玩家站在 {@code support.up()} 处。
     */
    /**
     * ★ 改动5 / ★2.3.48：严格 3×3 放置点查找（水平 ±1，即 3×3 足迹；垂直 dy 0..2 脚底水平），
     * 用于「末影箱/打包盒严格放在玩家（或末影箱）3×3 范围内」而非散落 ±3（7×7）。
     * 判据 = {@link #canPlaceContainer}（**box 上方一格空气** —— 盒子本体 1 格 + 开盒头上 1 格 = 共 2 格，
     * 正好等于用户要求挖的 3×3×2 房间的竖直容量）；排除玩家自身两格；允许紧贴（距离>=1）放置。
     *
     * <p>★2.3.48 更正：这里原用「box 上方**两格**空气（canPlaceContainer2Air）」，那比物理需求**多要一格**
     * → 在 3×3×2 房间里 3×3 环内**没有一格**能过 → 本函数恒返回 null → 调用方把 null 当 fixedSupport
     * 传进 {@code begin(...)} 时与"没指定"无法区分 → {@code doPlace()} 静默退化成 {@link #findSupport}
     * （以玩家为中心 ±3）→ 盒子落到末影箱 8 格外（2026-09-26 用户实报）。已统一成一格口径。
     *
     * @param origin    搜索中心（末影箱放置用玩家脚底；打包盒放置用末影箱方块），实现「全部盒子聚在 3×3 簇」。
     * @param excludeBox 已占用、不可再放的方块位置（如已放置的末影箱），可为 null。
     */
    public static BlockPos findSupportStrict3x3(MinecraftClient client, ClientPlayerEntity p, BlockPos origin, BlockPos excludeBox) {
        World w = client.world;
        if (w == null) {
            return null;
        }
        if (origin == null) {
            origin = p.getBlockPos();
        }
        BlockPos playerPos = p.getBlockPos();
        int radius = 1; // 严格 3×3 水平足迹（±1）
        java.util.List<BlockPos> candidates = new java.util.ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = 0; dy <= 2; dy++) { // 脚底水平及上方抬升兜底，绝不掉进脚底坑
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos box = origin.add(dx, dy, dz);
                    // 不能放在玩家自身占据的两格内（窒息/挤出）
                    if (box.equals(playerPos) || box.equals(playerPos.up())) {
                        continue;
                    }
                    // 不覆盖已放置的末影箱等已占用方块
                    if (excludeBox != null && box.equals(excludeBox)) {
                        continue;
                    }
                    if (!canPlaceContainer(w, box)) {
                        continue; // 上方一格空气（★2.3.48 由"两格"改来，见方法 javadoc）
                    }
                    double d = p.squaredDistanceTo(box.toCenterPos());
                    if (d < 1.0) {
                        continue; // 兜底：理论上不可能（玩家自身两格已排除），仅防贴脸放置
                    }
                    candidates.add(box.down()); // 记录支撑块
                }
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        return candidates.get((int) (java.lang.Math.random() * candidates.size()));
    }

    /** 便利重载：以玩家脚底为搜索中心、无排除方块。 */
    public static BlockPos findSupportStrict3x3(MinecraftClient client, ClientPlayerEntity p) {
        return findSupportStrict3x3(client, p, p.getBlockPos(), null);
    }

    public static BlockPos findSupportWide(MinecraftClient client, ClientPlayerEntity p, int radius) {
        World w = client.world;
        if (w == null) {
            return null;
        }
        BlockPos origin = p.getBlockPos();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        double minD = 2.0 * 2.0; // 离玩家至少 2 格，避免玩家体积遮挡放置
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -radius; dy <= radius; dy++) {
                    BlockPos box = origin.add(dx, dy, dz);
                    if (!canPlaceContainer(w, box)) {
                        continue;
                    }
                    BlockPos support = box.down();
                    double d = origin.getSquaredDistance(support);
                    if (d < minD) {
                        continue; // 离玩家太近（< 2 格），玩家体积会遮挡放置
                    }
                    if (d < bestD) {
                        bestD = d;
                        best = support;
                    }
                }
            }
        }
        return best;
    }

    /**
     * 补给区域选择（替代旧的「搜索 5×3 平坦平台」）：
     * 基准层 = 玩家脚底水平面（Y = 玩家脚下地块的 Y）。在该层上，以玩家为中心 SUPPLY_REGION_SEARCH_R 半径内，
     * 扫描所有「自身暴露实心」的方块作为候选中心；对每个候选，考察其水平一阶(距离1)+二阶(距离2)毗邻
     * （5×5，排除中心自身，共 24 格），统计其中「上表面暴露在至少高两格的空气中」(该地块实心、且其上方 2 格均为空气)
     * 的地块数。若此类地块数 > 15（即 ≥ 16 格），则这些地块上表面所构成的区域即补给区域（区域内无高于基准水平面之方块）。
     * 在所有满足条件的候选中取「离玩家最近」的一个作为补给中心——即玩家脚底水平面上【任意可达的开阔处】均可被选作
     * 补给区域，不再锁定于脚下那一块。可达性由上层 pathTo / handleUnreachable 兜底（若选中的中心被墙隔开走不过去，
     * 寻路层会换点或退回地表补给）。
     * 若整层搜索半径内无满足条件的开阔处，返回 null —— 上层据此改到地表补给（地表必开阔）。
     */
    private static final int SUPPLY_REGION_SEARCH_R = 16; // 补给区域候选中心的水平搜索半径（格）

    public static BlockPos findSupplyRegion(MinecraftClient client, ClientPlayerEntity p) {
        World w = client.world;
        if (w == null) {
            return null;
        }
        BlockPos origin = p.getBlockPos().down(); // 玩家脚底地块（top = 脚底水平面 = 基准层）
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int cx = -SUPPLY_REGION_SEARCH_R; cx <= SUPPLY_REGION_SEARCH_R; cx++) {
            for (int cz = -SUPPLY_REGION_SEARCH_R; cz <= SUPPLY_REGION_SEARCH_R; cz++) {
                BlockPos center = origin.add(cx, 0, cz); // 候选中心（位于玩家脚底水平面）
                // 候选中心自身须暴露实心（玩家要站这里完成补给）
                if (!isExposedTop(w, center)) {
                    continue;
                }
                // 统计 5×5 毗邻（排除中心自身）中暴露上表面的地块数
                int count = 0;
                for (int dx = -2; dx <= 2; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        if (dx == 0 && dz == 0) {
                            continue; // 中心自身不计入毗邻统计
                        }
                        if (isExposedTop(w, center.add(dx, 0, dz))) {
                            count++;
                        }
                    }
                }
                if (count <= 15) {
                    continue; // 需 > 15（即 ≥ 16 格暴露上表面）
                }
                double d = origin.getSquaredDistance(center);
                if (d < bestD) {
                    bestD = d;
                    best = center;
                }
            }
        }
        return best;
    }

    /** 地块 base 是否「上表面暴露」：base 自身实心（有上表面）、且其上方 2 格均为空气（暴露至少高两格）。 */
    private static boolean isExposedTop(World w, BlockPos base) {
        if (!w.getBlockState(base).isSolidBlock(w, base)) {
            return false;
        }
        if (!w.getBlockState(base.up()).isAir()) {
            return false;
        }
        if (!w.getBlockState(base.up(2)).isAir()) {
            return false;
        }
        return true;
    }

    /**
     * 让玩家朝目标点看：既改本地视角（摄像机），也用 McApi.sendLook 把携带正确 yaw/pitch 的
     * PlayerMoveC2SPacket 真正发给服务器——Grim 校验的是它收到的包，本地 setYaw 服务器看不见。
     * yaw 取 [-180,180]（wrapDegrees，避免 ±360 跳变触发 AimModulo360），pitch 钳到 [-90,90]（BadPacketsD）。
     */
    private static void lookAt(ClientPlayerEntity p, Vec3d target) {
        Vec3d eye = p.getEyePos();
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        float pitch = MathHelper.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
        p.setYaw(yaw);
        p.setPitch(pitch);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), yaw, pitch, p.isOnGround());
    }

    /**
     * 真正发出「玩家右键点击」包（放置/开屏）。仅在 AIM 阶段静候结束、旋转包已被服务器应用后才调用——
     * 此时【不再发旋转包】（旋转已由 doAim 提前发出），只补发选中槽包 + 交互包，命中点落在被点击的面上。
     * 命中点必须落在面上（blockPos + sideVector*0.5）而非方块中心，否则 Grim 按视线射线校验会拒绝。
     * 显式发 {@code UpdateSelectedSlotC2SPacket}：本地 setSelectedSlot 不会主动发包，服务端可能仍按旧槽处理
     * → 放置被当成「用别的物品右键」而丢弃（直接照搬 RustElytraClient 的 PlaceAndOpenContainer 必做动作）。
     */
    private void interactAt(ClientPlayerEntity p, BlockPos pos, Direction side) {
        Vec3d center = Vec3d.ofCenter(pos);
        Vec3d facePoint = center.add(
                side.getVector().getX() * 0.5,
                side.getVector().getY() * 0.5,
                side.getVector().getZ() * 0.5);
        // 关键修复「男中音卡住」：Grim 的 packet-order 检查要求「选槽包 / 交互(UseItem)包」前必须有
        // PlayerMove 包打头，否则判 invalid_order（held item change / use item 顺序非法 Post）→ 反复
        // setback 拉回玩家 → 男中音挖掘/寻路被持续打断、长时间卡死。doAim 阶段虽发了旋转包，但中间隔了
        // AIM_WAIT 静默 tick，Grim 看到的「交互瞬间」之前已没有新鲜的移动包。故此处先朝面中心发一个
        // PlayerMove(Full)，再发选槽包，最后才发交互包——顺序严格为 [move → slot → interact]。
        lookAt(p, facePoint); // 先发 PlayerMove（命中面中心，兼顾视线校验）
        sendSelectSlotPacket(p); // 显式确认当前选中槽（容器已在选中槽，见 doHold/ensureHolding）
        // 注意：此处不调用 lookAt 之外的额外旋转包，移动包已在上面发出并立即跟随选槽包+交互包。
        DV.of(McApi.class).sendBlockInteract(p, Hand.MAIN_HAND,
                new net.minecraft.util.hit.BlockHitResult(facePoint, side, pos, false));
    }

    /** 进入 AIM 阶段：准备朝 aimTarget 的 aimSide 面交互，交互完成后回到 aimAfter 阶段。 */
    private void aimAt(ClientPlayerEntity p, BlockPos pos, Direction side, Phase after) {
        this.aimTarget = pos;
        this.aimSide = side;
        this.aimAfter = after;
        this.aimTimer = 0;
        phase = Phase.AIM;
    }

    /**
     * AIM 阶段：先持续朝面中心发旋转包（AIM_LOOK tick），再静候（AIM_WAIT tick）让服务器（含 Grim 延迟补偿）
     * 应用该旋转，最后才由 interactAt 发选中槽包+交互包。这就是 RustElytraClient 用 TaskThread.delay(3)
     * 隔开「看」与「交互」的核心手法——旋转包与交互包同 tick 发出会被 Grim 拒校验。
     */
    private void doAim() {
        ClientPlayerEntity p = client.player;
        if (p == null) {
            fail("无玩家");
            return;
        }
        aimTimer++;
        if (aimTimer == 1) {
            // ★ 2.0.257：交互前解除潜行。原版潜行会取消方块交互（见 unsneakBeforeInteract 注释），
            // 容器就会开不了、反而把方块放上去。放在第 1 tick：之后 AIM_LOOK(2)+AIM_WAIT(3) 共 5 tick
            // 的间隙足够服务端 tick 处理「已松开潜行」的包，交互包才发出。
            unsneakBeforeInteract(p);
        }
        if (aimTimer <= AIM_LOOK) {
            Vec3d facePoint = faceCenter(aimTarget, aimSide);
            PacketDedup.forceLook(); // 抗丢包：AIM 阶段每 tick 强制重发旋转包（绕过相同值去重），确保服务器稳定应用朝向
            lookAt(p, facePoint);    // 持续朝面中心发旋转包（多发几次抗丢包）
            return;
        }
        if (aimTimer < AIM_LOOK + AIM_WAIT) {
            return; // 静候旋转包被服务器应用（关键：不与交互包同 tick）
        }
        interactAt(p, aimTarget, aimSide); // 旋转已应用，仅发选中槽包+交互包
        phase = aimAfter;
    }

    /**
     * ★ 2.0.257：交互前解除潜行。
     *
     * <p><b>为什么必须做</b>：原版 {@code ServerPlayerInteractionManager.interactBlock} 用
     * {@code player.shouldCancelInteraction()}（= {@code PlayerEntity.isSneaking()}）守卫
     * {@code blockState.onUse(...)} —— 玩家处于潜行时<b>跳过方块自身的交互、直接落到「放置物品」路径</b>，
     * 于是右键容器不会打开箱子/熔炉，反而把方块怼上去。这就是「潜行时能对着容器放方块」的原理，
     * 也是「玩家一旦处于潜行，容器就怎么都打不开」的根因（原版行为，与服务器插件无关）。</p>
     *
     * <p><b>为什么不能只改本地</b>：1.21.5+ 服务端的潜行状态只由 {@code PlayerInputC2SPacket} 同步，
     * 客户端本地 {@code setSneaking} 服务端看不到；更要命的是原版<b>只在输入发生变化时</b>才发这个包，
     * 所以「本地输入早已是松开、服务端却停在潜行」的卡死状态下，原版永远不会自动纠正它。
     * （真人「轻按一下 Shift」能解开，正是因为那次按键产生了一次输入变化 → 触发原版补包。）</p>
     *
     * <p><b>本实现</b>：① 松开 {@code sneakKey} —— 原版唯一的潜行输入源，断掉它才不会在下个 tick
     * 被本地输入覆盖回 true；② <b>无条件</b>补发一发 {@code PlayerInput(sneak=false)}，专门用来打破
     * 「服务端被置潜行、但本地输入无变化因此原版永不补包」的死锁；③ 在 AIM 阶段第 1 tick 调用，
     * 借 {@code AIM_LOOK(2)+AIM_WAIT(3)} 共 5 tick 的间隙让服务端 tick 先处理该包，交互包才发出
     * （与既有「先看、等几 tick 再交互」的时序完全一致，顺序仍为 [move → slot → interact]）。</p>
     */
    private void unsneakBeforeInteract(ClientPlayerEntity p) {
        boolean keyDown = client.options.sneakKey.isPressed();
        client.options.sneakKey.setPressed(false);       // ① 断源
        DV.of(McApi.class).sendSneak(p, false);          // ② 无条件补发（打破服务端卡潜行死锁）
        if (keyDown) {
            chat("§e[fuyi] 交互前检测到本地潜行，已松开 sneakKey 并补发 PlayerInput(sneak=false)。");
        }
    }

    /** 计算被点击面的面中心命中点（blockPos + side*0.5），供视线 ray 与交互包使用。 */
    private static Vec3d faceCenter(BlockPos pos, Direction side) {
        Vec3d center = Vec3d.ofCenter(pos);
        return center.add(
                side.getVector().getX() * 0.5,
                side.getVector().getY() * 0.5,
                side.getVector().getZ() * 0.5);
    }

    /** 释放所有移动键（前进/后退/左/右），用于放置/交互前让玩家停稳，避免移动中发包被 Grim 判违规。 */
    private void releaseMoveKeys() {
        if (client.options.forwardKey != null) client.options.forwardKey.setPressed(false);
        if (client.options.backKey != null) client.options.backKey.setPressed(false);
        if (client.options.leftKey != null) client.options.leftKey.setPressed(false);
        if (client.options.rightKey != null) client.options.rightKey.setPressed(false);
    }

    /** 显式把当前选中快捷栏槽发给服务器（UpdateSelectedSlotC2SPacket）。 */
    private void sendSelectSlotPacket(ClientPlayerEntity p) {
        int sel = DV.of(McApi.class).getSelectedSlot(p.getInventory());
        // 去重：槽位相对上次发出未变化则跳过，避免 Grim BadPacketsA(duplicate_slot)。
        if (PacketDedup.slotChanged(sel)) {
            p.networkHandler.sendPacket(new UpdateSelectedSlotC2SPacket(sel));
        }
    }

    /** 开屏时选一个「面向玩家」的面来点（容器与玩家大致同高时取侧面，否则取顶面），更易被射线校验通过。 */
    private static Direction openSide(ClientPlayerEntity p, BlockPos pos) {
        Vec3d eye = p.getEyePos();
        Vec3d c = Vec3d.ofCenter(pos);
        double dx = eye.x - c.x;
        double dy = eye.y - c.y;
        double dz = eye.z - c.z;
        if (Math.abs(dy) < 1.2 && (Math.abs(dx) > 0.05 || Math.abs(dz) > 0.05)) {
            if (Math.abs(dx) >= Math.abs(dz)) {
                return dx > 0 ? Direction.EAST : Direction.WEST;
            }
            return dz > 0 ? Direction.SOUTH : Direction.NORTH;
        }
        return Direction.UP;
    }

    public static boolean hasSilkTouchPickaxe(MinecraftClient client, ClientPlayerEntity p) {
        RegistryEntry<Enchantment> silk = silkTouch(client);
        for (int i = 0; i < p.getInventory().size(); i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isIn(ItemTags.PICKAXES)
                    && EnchantmentHelper.getLevel(silk, s) > 0) {
                return true;
            }
        }
        return false;
    }

    private static RegistryEntry<Enchantment> silkTouch(MinecraftClient client) {
        return DV.of(McApi.class).getSilkTouch(client.world.getRegistryManager());
    }

    private ItemEntity nearestDrop(ClientPlayerEntity p, Item item) {
        return nearestDrop(p, item, 6.0);
    }

    /**
     * ★ 2026-09-21（用户报「挖掉的盒子没捡起来」）：按「精确物品 + 指定半径」找最近的掉落物实体。
     * 客户端能读到**所有已加载区块里的每一个 ItemEntity**（含它的实时坐标），所以只要区块加载着，
     * 不管掉落物掉到哪、在不在视线里都找得到。半径由调用方按 6 → 16 → 48 逐级放大，
     * 配合「走回挖掉那一列」把区块重新加载，避免只在 6 格内找一圈就放弃。
     */
    private ItemEntity nearestDrop(ClientPlayerEntity p, Item item, double radius) {
        if (client.world == null || item == null) {
            return null;
        }
        ItemEntity best = null;
        double bestD = radius * radius;
        Iterable<net.minecraft.entity.Entity> entities = client.world.getEntities();
        for (net.minecraft.entity.Entity e : entities) {
            if (e instanceof ItemEntity ie && ie.getStack().isOf(item)) {
                double d = p.getLerpedPos(1.0F).squaredDistanceTo(e.getLerpedPos(1.0F));
                if (d < bestD) {
                    bestD = d;
                    best = ie;
                }
            }
        }
        return best;
    }

    /** 扫末影箱模式：在玩家周围 sweepRadius 立方内寻找一个尚未处理的末影箱（排除已 swepts 位置），返回最近的；无则 null。 */
    private BlockPos findNearbyEnderChest() {
        World w = client.world;
        if (w == null || client.player == null) {
            return null;
        }
        BlockPos origin = client.player.getBlockPos();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -sweepRadius; dx <= sweepRadius; dx++) {
            for (int dy = -sweepRadius; dy <= sweepRadius; dy++) {
                for (int dz = -sweepRadius; dz <= sweepRadius; dz++) {
                    BlockPos p = origin.add(dx, dy, dz);
                    if (swept.contains(p)) {
                        continue;
                    }
                    if (w.getBlockState(p).getBlock() == Blocks.ENDER_CHEST) {
                        double d = origin.getSquaredDistance(p);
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

    /** 扫末影箱模式：找下一处末影箱并切回 BREAK 阶段去挖它。返回 true 表示已切入下一处（不应结束本次访问）。 */
    private boolean sweepNext() {
        BlockPos next = findNearbyEnderChest();
        if (next == null) {
            return false;
        }
        swept.add(next);
        this.placed = next;
        this.support = next.down();
        this.sourceItem = Items.ENDER_CHEST;
        this.phase = Phase.BREAK;
        this.timer = 0;
        this.recoverTimer = 0;
        this.mineTimer = 0;
        this.minedByBaritone = true;
        this.pathing = false;
        return true;
    }
}
