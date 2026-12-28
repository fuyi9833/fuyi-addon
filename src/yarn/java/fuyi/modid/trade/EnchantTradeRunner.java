package fuyi.modid.trade;

import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import fuyi.modid.BaritoneBridge;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.SelectMerchantTradeC2SPacket;
import net.minecraft.screen.MerchantScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.TradeOfferList;
import net.minecraft.village.VillagerProfession;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 「附魔交易」的执行核心（单例状态机），由 {@code EnchantTrade} 模块每 tick 驱动。
 *
 * <p>两条工作流：</p>
 * <ul>
 *   <li><b>新建交易所（RECORD）</b>：扫描附近图书管理员村民 → 男中音逐个靠近 → 开交易界面 →
 *       记录坐标与附魔书种类 → 连同三容器坐标存成「交易所N」。</li>
 *   <li><b>自动交易（TRADE）</b>：绿宝石一次多组快拿 / 书按需求量封顶组数快拿 →
 *       男中音寻路到卖目标附魔书的村民 → <b>一本一本</b>交易（每本间隔避开限频）→
 *       存入输出容器 → 循环到数量达标；全部村民售罄则静止等补货；
 *       输出容器满 / 绿宝石或书容器空 / 村民消失改行改品 → 停止并本地提醒。</li>
 * </ul>
 *
 * <p>所有提示都用 {@code player.sendMessage(text, false)} 发到本地聊天栏，绝不发往公共聊天。</p>
 */
public final class EnchantTradeRunner {

    private static final EnchantTradeRunner INSTANCE = new EnchantTradeRunner();
    public static EnchantTradeRunner getInstance() { return INSTANCE; }

    private static final int OUTPUT_ID = 2;          // MerchantScreenHandler 输出槽
    private static final int EMERALD_STACKS = 5;     // 一次取 5 组绿宝石
    private static final int EMERALD_REFILL = 64;    // 绿宝石低于 1 组时补货
    private static final int BOOK_REFILL = 8;        // 书低于 8 本时补 1 组
    private static final int PATH_TIMEOUT = 400;     // 交易寻路超时(tick)
    private static final int RECORD_PATH_TIMEOUT = 240; // 记忆寻路超时(tick，比交易短：玩家通常就在村民附近
    private static final int PAUSE_RETRY = 100;      // 静止等补货的重试间隔(tick)
    private static final int TRADE_COOLDOWN = 6;     // 每本交易之间的间隔(tick)，避开服务器限频，一本一本交易

    private enum Mode { IDLE, RECORD, TRADE }
    private enum RStep { PATH, OPEN, READ, SAVE }
    private enum TStep { CHECK, WITHDRAW, VILLAGER_PATH, VILLAGER_OPEN, TRADE, DEPOSIT, PAUSE }
    private enum WStep { EMERALD_START, EMERALD_WAIT, BOOK_START, BOOK_WAIT, DONE }

    private Mode mode = Mode.IDLE;

    // ---- RECORD 状态 ----
    private RStep rStep = RStep.PATH;
    private final List<BlockPos> rQueue = new ArrayList<>();
    private int rIndex = 0;
    private final List<TradingPost.Villager> rRecords = new ArrayList<>();
    private final Set<String> rAllKeys = new LinkedHashSet<>();
    private BlockPos rEmerald, rBook, rOutput;
    private int rTimer = 0;
    private boolean rPathing = false;

    // ---- TRADE 状态 ----
    private TStep tStep = TStep.CHECK;
    private WStep wStep = WStep.EMERALD_START;
    private TradingPost post;
    private String targetKey;
    private int quota;
    private int tradedCount = 0;
    private final Set<BlockPos> capped = new HashSet<>();
    private BlockPos currentVillager;
    private boolean needEmerald = false, needBook = false;
    private boolean tPathing = false;
    private int tTimer = 0;
    private int pauseTimer = 0;
    private boolean depositStarted = false;
    private boolean depositFinal = false;
    private int lastDeposited = 0;
    private boolean outputFull = false;

    // 取料计数：本任务累计从容器取出的书/绿宝石数量（绿宝石按多组补充、书按需求量封顶），用于容器空判断与停止条件
    private int booksWithdrawn = 0;
    private int emeraldsWithdrawn = 0;
    private int emeraldCostEstimate = 0;   // 单本交易耗绿宝石数（开村民界面后得知，预留）
    private int tradeCooldownTimer = 0;    // 每本交易之间的间隔计时

    private FixedChest chest;

    private EnchantTradeRunner() {
    }

    // ================================================================= 外部入口
    public boolean isBusy() { return mode != Mode.IDLE; }

    public void tick() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null || client.world == null) {
            return;
        }
        if (chest == null) {
            chest = new FixedChest(client);
        }
        switch (mode) {
            case RECORD -> tickRecord(client);
            case TRADE -> tickTrade(client);
            default -> { }
        }
    }

    public void stop() {
        cancelPathing();
        closeScreen(MinecraftClient.getInstance());
        mode = Mode.IDLE;
    }

    public void status() {
        MinecraftClient c = MinecraftClient.getInstance();
        if (mode == Mode.IDLE) {
            reminder(c, "空闲。");
        } else if (mode == Mode.RECORD) {
            reminder(c, "正在新建交易所：扫描村民 " + (rIndex + 1) + "/" + rQueue.size());
        } else {
            reminder(c, "正在交易 " + EnchantKey.pretty(targetKey, reg(c)) + "：" + tradedCount + "/" + quota
                    + "（阶段 " + tStep + "）");
        }
    }

    // ================================================================= 新建交易所
    public void startRecord(MinecraftClient client, int radius, BlockPos emerald, BlockPos book, BlockPos output) {
        if (mode != Mode.IDLE) {
            reminder(client, "§c当前有任务在进行，请先停止再新建。");
            return;
        }
        if (isUnset(emerald) || isUnset(book) || isUnset(output)) {
            reminder(client, "§c请先在设置里填好三个容器坐标（取绿宝石/取书本/附魔书输出），再新建交易所。");
            return;
        }
        List<BlockPos> librarians = scanLibrarians(client, radius);
        if (librarians.isEmpty()) {
            reminder(client, "§c附近 " + radius + " 格内没有图书管理员村民，无法新建交易所。");
            return;
        }
        rQueue.clear();
        rQueue.addAll(librarians);
        // 按到玩家的距离从近到远排序：最近的通常就在脚下，能立刻开界面识别；远的随后走过去。
        rQueue.sort(Comparator.comparingDouble(v -> client.player.getLerpedPos(1.0F).squaredDistanceTo(Vec3d.ofCenter(v))));
        rRecords.clear();
        rAllKeys.clear();
        rIndex = 0;
        rEmerald = emerald;
        rBook = book;
        rOutput = output;
        rStep = RStep.PATH;
        rTimer = 0;
        rPathing = false;
        mode = Mode.RECORD;
        StringBuilder sb = new StringBuilder();
        sb.append("§a开始新建交易所：发现 ").append(librarians.size()).append(" 个图书管理员，从最近的开始记录：");
        for (int i = 0; i < rQueue.size(); i++) {
            sb.append("\n  ").append(i + 1).append(". ").append(posStr(rQueue.get(i)));
        }
        reminder(client, sb.toString());
    }

    private void tickRecord(MinecraftClient client) {
        switch (rStep) {
            case PATH -> recordPath(client);
            case OPEN -> recordOpen(client);
            case READ -> recordRead(client);
            case SAVE -> recordSave(client);
        }
    }

    private void recordPath(MinecraftClient client) {
        if (rIndex >= rQueue.size()) {
            rStep = RStep.SAVE;
            return;
        }
        ClientPlayerEntity p = client.player;
        BlockPos vpos = rQueue.get(rIndex);
        double dist = p.getLerpedPos(1.0F).distanceTo(Vec3d.ofCenter(vpos));
        if (dist <= 3.2) {
            cancelPathing();
            rPathing = false;
            rStep = RStep.OPEN;
            rTimer = 0;
            return;
        }
        if (!rPathing || !isPathing()) {
            Object b = baritone();
            if (b != null) {
                reminder(client, "前往村民 " + (rIndex + 1) + "/" + rQueue.size() + " " + posStr(vpos) + "……");
                BaritoneBridge.pathNear(b, vpos, 2);
                rPathing = true;
            }
        }
        if (++rTimer > RECORD_PATH_TIMEOUT) {
            reminder(client, "§e无法寻路到村民 " + posStr(vpos) + "，跳过该村民。");
            cancelPathing();
            rPathing = false;
            rIndex++;
            rTimer = 0;
        }
    }

    private void recordOpen(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        ScreenHandler h = p.currentScreenHandler;
        if (h instanceof MerchantScreenHandler) {
            rStep = RStep.READ;
            rTimer = 0;
            return;
        }
        BlockPos vpos = rQueue.get(rIndex);
        VillagerEntity ve = findVillager(client, vpos);
        if (ve == null) {
            reminder(client, "§e坐标 " + posStr(vpos) + " 处已找不到村民，跳过。");
            rIndex++;
            rStep = RStep.PATH;
            rTimer = 0;
            return;
        }
        client.interactionManager.interactEntity(p, ve, Hand.MAIN_HAND);
        if (++rTimer > 40) {
            reminder(client, "§e无法打开 " + posStr(vpos) + " 的村民交易界面，跳过。");
            rIndex++;
            rStep = RStep.PATH;
            rTimer = 0;
        }
    }

    private void recordRead(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        ScreenHandler h = p.currentScreenHandler;
        BlockPos vpos = rQueue.get(rIndex);
        if (!(h instanceof MerchantScreenHandler m)) {
            rStep = RStep.PATH; // 界面丢失，重试该村民
            return;
        }
        Set<String> keys = new LinkedHashSet<>();
        TradeOfferList offers = m.getRecipes();
        for (TradeOffer o : offers) {
            String k = EnchantKey.keyOf(o.getSellItem());
            if (!k.isEmpty()) {
                keys.add(k);
            }
        }
        VillagerEntity ve = findVillager(client, vpos);
        String prof = ve != null ? safeProfession(ve) : "";
        if (!keys.isEmpty()) {
            rRecords.add(new TradingPost.Villager(vpos.toImmutable(), keys, prof));
            rAllKeys.addAll(keys);
            reminder(client, "记录村民 " + posStr(vpos) + "（" + prettyProfession(prof) + "）：" + keys.size() + " 种附魔书。");
        } else {
            reminder(client, "§7村民 " + posStr(vpos) + "（" + prettyProfession(prof) + "）无附魔书交易，忽略。");
        }
        closeScreen(client);
        rIndex++;
        rStep = RStep.PATH;
        rTimer = 0;
    }

    private void recordSave(MinecraftClient client) {
        if (rRecords.isEmpty() || rAllKeys.isEmpty()) {
            reminder(client, "§c扫描到的图书管理员都没有附魔书交易，未新建交易所。");
            mode = Mode.IDLE;
            return;
        }
        int id = TradeStore.nextId(client);
        TradingPost tp = new TradingPost(id);
        tp.emeraldContainer = rEmerald;
        tp.bookContainer = rBook;
        tp.outputContainer = rOutput;
        tp.villagers.addAll(rRecords);
        tp.enchantKeys.addAll(rAllKeys);
        TradeStore.put(client, tp);
        StringBuilder sb = new StringBuilder();
        sb.append("§a已新建 ").append(tp.displayName()).append("：")
          .append(tp.villagers.size()).append(" 个村民，").append(tp.enchantKeys.size()).append(" 种附魔书 → ");
        boolean first = true;
        for (String k : tp.enchantKeys) {
            if (!first) sb.append("、");
            sb.append(EnchantKey.pretty(k, reg(client)));
            first = false;
        }
        reminder(client, sb.toString());
        mode = Mode.IDLE;
    }

    // ================================================================= 自动交易
    public void startTrade(MinecraftClient client, String exchangeDisplay, String enchantDisplay, int quantity) {
        if (mode != Mode.IDLE) {
            reminder(client, "§c当前有任务在进行，请先停止。");
            return;
        }
        TradingPost tp = findPostByDisplay(client, exchangeDisplay);
        if (tp == null) {
            reminder(client, "§c未找到交易所「" + exchangeDisplay + "」，请先在下拉列表选择。");
            return;
        }
        String key = findKeyByPretty(tp, enchantDisplay, reg(client));
        if (key == null) {
            reminder(client, "§c交易所「" + tp.displayName() + "」里没有「" + enchantDisplay + "」这种附魔书。");
            return;
        }
        if (quantity <= 0) {
            reminder(client, "§c交易数量必须大于 0。");
            return;
        }
        this.post = tp;
        this.targetKey = key;
        this.quota = quantity;
        this.tradedCount = 0;
        this.capped.clear();
        this.currentVillager = null;
        this.needEmerald = false;
        this.needBook = false;
        this.tPathing = false;
        this.tTimer = 0;
        this.pauseTimer = 0;
        this.depositStarted = false;
        this.depositFinal = false;
        this.outputFull = false;
        this.booksWithdrawn = 0;
        this.emeraldsWithdrawn = 0;
        this.emeraldCostEstimate = 0;
        this.tradeCooldownTimer = 0;
        this.tStep = TStep.CHECK;
        this.mode = Mode.TRADE;
        reminder(client, "开始交易 " + tp.displayName() + " 的 " + EnchantKey.pretty(key, reg(client)) + "，目标 " + quantity + " 本。");
    }

    private void tickTrade(MinecraftClient client) {
        switch (tStep) {
            case CHECK -> tradeCheck(client);
            case WITHDRAW -> tradeWithdraw(client);
            case VILLAGER_PATH -> tradeVillagerPath(client);
            case VILLAGER_OPEN -> tradeVillagerOpen(client);
            case TRADE -> tradeTrade(client);
            case DEPOSIT -> tradeDeposit(client);
            case PAUSE -> tradePause(client);
        }
    }

    private void tradeCheck(MinecraftClient client) {
        if (post == null || targetKey == null) {
            stopWithMsg(client, "内部错误：交易所或附魔书未设定。");
            return;
        }
        if (isUnset(post.emeraldContainer) || isUnset(post.bookContainer) || isUnset(post.outputContainer)) {
            stopWithMsg(client, "该交易所缺少容器坐标，无法交易。");
            return;
        }
        if (!chunkLoaded(client, post.emeraldContainer)
                || !chunkLoaded(client, post.bookContainer)
                || !chunkLoaded(client, post.outputContainer)) {
            stopWithMsg(client, "容器坐标不在加载范围内（请先靠近该交易所所在区块，再开始交易）。");
            return;
        }
        if (post.villagersFor(targetKey).isEmpty()) {
            stopWithMsg(client, "该交易所没有出售此附魔书的村民记录。");
            return;
        }
        // 决定是否先补货：绿宝石一次多组快拿（耗尽再取），书按需求量封顶组数快拿
        needEmerald = emeraldCount(client) < EMERALD_REFILL;
        needBook = bookCount(client) < BOOK_REFILL;
        // 书本已按需求量取完却仍不足 → 容器里的书已被取光，停止
        if (needBook && quota - booksWithdrawn <= 0) {
            stopWithMsg(client, "书本已按需求量取完仍不足，停止交易。");
            return;
        }
        if (needEmerald || needBook) {
            wStep = WStep.EMERALD_START;
            tStep = TStep.WITHDRAW;
        } else {
            tStep = TStep.VILLAGER_PATH;
        }
    }

    private void tradeWithdraw(MinecraftClient client) {
        switch (wStep) {
            case EMERALD_START -> {
                if (!needEmerald) { wStep = WStep.BOOK_START; return; }
                // 绿宝石一次拿 5 组（整组 QUICK_MOVE，同 tick 完成，不逐本龟速），耗尽再取下一批
                chest.begin(post.emeraldContainer, opWithdrawStacks(client, Items.EMERALD, EMERALD_STACKS), "取绿宝石容器");
                wStep = WStep.EMERALD_WAIT;
            }
            case EMERALD_WAIT -> {
                chest.tick();
                if (chest.isFail()) { stopWithMsg(client, "取绿宝石失败：" + chest.failMessage()); return; }
                if (chest.isDone()) {
                    if (emeraldCount(client) <= 0) {
                        stopWithMsg(client, "绿宝石容器已空/无货，停止交易。");
                        return;
                    }
                    needEmerald = false;
                    wStep = WStep.BOOK_START;
                }
            }
            case BOOK_START -> {
                if (!needBook) { wStep = WStep.DONE; return; }
                // 一本交易消耗一本普通书：本任务最多只需 quota 本，已取过的不再取；
                // 按「剩余需求所需的最少整组数」快拿（整组 QUICK_MOVE，同 tick 完成），不龟速、不乱拿一大堆
                int allow = quota - booksWithdrawn;
                if (allow <= 0) { needBook = false; wStep = WStep.DONE; return; }
                int stacks = (allow + 63) / 64;
                chest.begin(post.bookContainer, opWithdrawStacks(client, Items.BOOK, stacks), "取书本容器");
                wStep = WStep.BOOK_WAIT;
            }
            case BOOK_WAIT -> {
                chest.tick();
                if (chest.isFail()) { stopWithMsg(client, "取书本失败：" + chest.failMessage()); return; }
                if (chest.isDone()) {
                    if (bookCount(client) <= 0) {
                        stopWithMsg(client, "书本容器已空/无货，停止交易。");
                        return;
                    }
                    needBook = false;
                    wStep = WStep.DONE;
                }
            }
            case DONE -> {
                tStep = TStep.VILLAGER_PATH;
                tTimer = 0;
            }
        }
    }

    private void tradeVillagerPath(MinecraftClient client) {
        BlockPos vpos = pickVillager();
        if (vpos == null) {
            tStep = TStep.PAUSE;
            pauseTimer = 0;
            return;
        }
        currentVillager = vpos;
        ClientPlayerEntity p = client.player;
        double dist = p.getLerpedPos(1.0F).distanceTo(Vec3d.ofCenter(vpos));
        if (dist <= 3.2) {
            cancelPathing();
            tPathing = false;
            tStep = TStep.VILLAGER_OPEN;
            tTimer = 0;
            return;
        }
        if (!tPathing || !isPathing()) {
            Object b = baritone();
            if (b != null) {
                BaritoneBridge.pathNear(b, vpos, 2);
                tPathing = true;
            }
        }
        if (++tTimer > PATH_TIMEOUT) {
            reminder(client, "§e无法寻路到村民 " + posStr(vpos) + "，本轮跳过该村民。");
            capped.add(vpos);
            cancelPathing();
            tPathing = false;
            tTimer = 0;
        }
    }

    private void tradeVillagerOpen(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        ScreenHandler h = p.currentScreenHandler;
        if (h instanceof MerchantScreenHandler m) {
            int ridx = recipeIndexFor(m, targetKey);
            if (ridx < 0) {
                stopWithMsg(client, "村民 " + posStr(currentVillager) + " 的交易品已改变（不再出售该附魔书），停止交易。");
                return;
            }
            // 记下该村民单本交易消耗的绿宝石数，用于精确控制取绿宝石总量
            try {
                this.emeraldCostEstimate = m.getRecipes().get(ridx).getFirstBuyItem().count();
            } catch (Throwable ignore) { }
            tStep = TStep.TRADE;
            tTimer = 0;
            return;
        }
        VillagerEntity ve = findVillager(client, currentVillager);
        if (ve == null) {
            if (chunkLoaded(client, currentVillager)) {
                stopWithMsg(client, "坐标 " + posStr(currentVillager) + " 处已没有村民，停止交易。");
            } else if (++tTimer > 40) {
                stopWithMsg(client, "村民 " + posStr(currentVillager) + " 所在区块未加载，无法交易。");
            }
            return;
        }
        if (!isLibrarian(ve)) {
            stopWithMsg(client, "坐标 " + posStr(currentVillager) + " 的村民已改变职业，停止交易。");
            return;
        }
        client.interactionManager.interactEntity(p, ve, Hand.MAIN_HAND);
        if (++tTimer > 40) {
            reminder(client, "§e无法打开村民 " + posStr(currentVillager) + " 的交易界面，本轮跳过。");
            capped.add(currentVillager);
            tStep = TStep.VILLAGER_PATH;
            tTimer = 0;
        }
    }

    private void tradeTrade(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        ScreenHandler h = p.currentScreenHandler;
        if (!(h instanceof MerchantScreenHandler m)) {
            tStep = TStep.VILLAGER_PATH;
            return;
        }
        int idx = recipeIndexFor(m, targetKey);
        if (idx < 0) {
            stopWithMsg(client, "村民 " + posStr(currentVillager) + " 的交易品已改变，停止交易。");
            return;
        }
        TradeOffer offer = m.getRecipes().get(idx);

        // 还差多少本才到目标：已存 + 背包里没存的 < 目标 才继续
        int remaining = quota - tradedCount - invTargetCount(client);
        if (remaining <= 0) {
            closeScreen(client);
            depositFinal = true;
            depositStarted = false;
            tStep = TStep.DEPOSIT;
            return;
        }
        // 该村民已达交易上限
        if (offer.isDisabled() || offer.getUses() >= offer.getMaxUses()) {
            capped.add(currentVillager);
            closeScreen(client);
            tStep = TStep.VILLAGER_PATH;
            return;
        }
        // 补给不足 → 先去补货
        int needEmeralds = offer.getFirstBuyItem().count();
        if (emeraldCount(client) < needEmeralds) {
            needEmerald = true;
            closeScreen(client);
            wStep = WStep.EMERALD_START;
            tStep = TStep.WITHDRAW;
            return;
        }
        if (bookCount(client) < 1) {
            needBook = true;
            closeScreen(client);
            wStep = WStep.EMERALD_START;
            tStep = TStep.WITHDRAW;
            return;
        }
        // 背包满 → 去存入
        if (p.getInventory().getEmptySlot() < 0) {
            closeScreen(client);
            depositStarted = false;
            tStep = TStep.DEPOSIT;
            return;
        }
        // 每本之间等一下，避开服务器限频（一本一本交易）
        if (tradeCooldownTimer > 0) {
            tradeCooldownTimer--;
            return;
        }
        // 执行一本交易（选中配方 + 快速取出 1 本）
        m.setRecipeIndex(idx);
        m.switchTo(idx);
        if (client.player.networkHandler != null) {
            client.player.networkHandler.sendPacket(new SelectMerchantTradeC2SPacket(idx));
        }
        if (!m.getSlot(OUTPUT_ID).getStack().isEmpty()) {
            client.interactionManager.clickSlot(m.syncId, OUTPUT_ID, 0, SlotActionType.QUICK_MOVE, p);
        }
        tradeCooldownTimer = TRADE_COOLDOWN;
    }

    private void tradeDeposit(MinecraftClient client) {
        if (!depositStarted) {
            chest.begin(post.outputContainer, opDeposit(client), "附魔书输出容器");
            depositStarted = true;
            outputFull = false;
            lastDeposited = 0;
            return;
        }
        chest.tick();
        if (chest.isFail()) {
            stopWithMsg(client, "存入附魔书失败：" + chest.failMessage());
            return;
        }
        if (chest.isDone()) {
            depositStarted = false;
            tradedCount += lastDeposited;
            if (outputFull) {
                stopWithMsg(client, "附魔书输出容器已满，停止交易（已交易 " + tradedCount + "/" + quota + "）。");
                return;
            }
            if (tradedCount >= quota || depositFinal) {
                reminder(client, "§a交易完成：" + post.displayName() + " 的 "
                        + EnchantKey.pretty(targetKey, reg(client)) + " 已交易 " + tradedCount + " 本。");
                mode = Mode.IDLE;
                return;
            }
            // 继续下一轮：需要则补货
            needEmerald = emeraldCount(client) < EMERALD_REFILL;
            needBook = bookCount(client) < BOOK_REFILL;
            if (needEmerald || needBook) {
                wStep = WStep.EMERALD_START;
                tStep = TStep.WITHDRAW;
            } else {
                tStep = TStep.VILLAGER_PATH;
            }
        }
    }

    private void tradePause(MinecraftClient client) {
        if (pauseTimer == 0) {
            reminder(client, "§e所有目标村民已达交易上限，静止等待补货中……（已交易 "
                    + tradedCount + "/" + quota + "）");
        }
        pauseTimer++;
        if (pauseTimer % PAUSE_RETRY == 0) {
            capped.clear();
            tStep = TStep.VILLAGER_PATH;
            tTimer = 0;
        }
    }

    // ================================================================= 操作器
    /**
     * 多组快拿算子：一次把至多 {@code stacks} 组匹配物品从容器 QUICK_MOVE 到背包
     * （同步完成，不龟速）。绿宝石用固定 5 组；书按需求量封顶组数。搬完计数。
     */
    private fuyi.modid.supply.ContainerAccess.Operator opWithdrawStacks(MinecraftClient client,
                                                                         net.minecraft.item.Item item, int stacks) {
        ClientPlayerEntity p = client.player;
        return (h, cur) -> {
            int before = p.getInventory().count(item);
            ContainerSlots.withdraw(client, p, h, s -> s.isOf(item), Math.max(1, stacks));
            int after = p.getInventory().count(item);
            int moved = Math.max(0, after - before);
            if (item == Items.EMERALD) {
                emeraldsWithdrawn += moved;
            } else if (item == Items.BOOK) {
                booksWithdrawn += moved;
            }
            return true;
        };
    }

    private fuyi.modid.supply.ContainerAccess.Operator opDeposit(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        return (h, cur) -> {
            int before = ContainerSlots.countInPlayer(h, s -> EnchantKey.keyOf(s).equals(targetKey));
            ContainerSlots.deposit(client, p, h, s -> EnchantKey.keyOf(s).equals(targetKey));
            int after = ContainerSlots.countInPlayer(h, s -> EnchantKey.keyOf(s).equals(targetKey));
            lastDeposited = Math.max(0, before - after);
            outputFull = after > 0; // 还剩且没搬走 → 容器满
            return true;
        };
    }

    // ================================================================= 下拉数据（供模块）
    public String[] exchangeNames(MinecraftClient client) {
        if (client == null) {
            return new String[] {"(无)"};
        }
        List<TradingPost> all = TradeStore.loadAll(client);
        if (all.isEmpty()) {
            return new String[] {"(无)"};
        }
        String[] out = new String[all.size()];
        for (int i = 0; i < all.size(); i++) {
            out[i] = all.get(i).displayName();
        }
        return out;
    }

    public String[] enchantNames(MinecraftClient client, String exchangeDisplay) {
        TradingPost tp = findPostByDisplay(client, exchangeDisplay);
        if (tp == null || tp.enchantKeys.isEmpty()) {
            return new String[] {"(无)"};
        }
        List<String> out = new ArrayList<>();
        for (String k : tp.enchantKeys) {
            out.add(EnchantKey.pretty(k, reg(client)));
        }
        return out.toArray(new String[0]);
    }

    public void deleteExchange(MinecraftClient client, String exchangeDisplay) {
        TradingPost tp = findPostByDisplay(client, exchangeDisplay);
        if (tp == null) {
            reminder(client, "§c未找到交易所「" + exchangeDisplay + "」。");
            return;
        }
        TradeStore.remove(client, tp.id);
        reminder(client, "§a已删除 " + tp.displayName() + "。");
    }

    // ================================================================= helpers
    private TradingPost findPostByDisplay(MinecraftClient client, String display) {
        if (client == null || display == null) {
            return null;
        }
        int id = parseIdFromDisplay(display);
        if (id > 0) {
            TradingPost tp = TradeStore.get(client, id);
            if (tp != null) {
                return tp;
            }
        }
        for (TradingPost tp : TradeStore.loadAll(client)) {
            if (tp.displayName().equals(display)) {
                return tp;
            }
        }
        return null;
    }

    private static int parseIdFromDisplay(String display) {
        String digits = display.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) {
            return -1;
        }
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String findKeyByPretty(TradingPost tp, String pretty, net.minecraft.registry.DynamicRegistryManager registry) {
        for (String k : tp.enchantKeys) {
            if (EnchantKey.pretty(k, registry).equals(pretty) || EnchantKey.pretty(k).equals(pretty)) {
                return k;
            }
        }
        return null;
    }

    /** 选一个能卖目标附魔书、且本轮未标记为售罄/不可达的村民。 */
    private BlockPos pickVillager() {
        for (BlockPos v : post.villagersFor(targetKey)) {
            if (!capped.contains(v)) {
                return v;
            }
        }
        return null;
    }

    private List<BlockPos> scanLibrarians(MinecraftClient client, int radius) {
        List<BlockPos> out = new ArrayList<>();
        ClientPlayerEntity p = client.player;
        double r2 = (double) radius * radius;
        for (Entity e : client.world.getEntities()) {
            if (e instanceof VillagerEntity ve && isLibrarian(ve)) {
                if (p.getLerpedPos(1.0F).squaredDistanceTo(e.getLerpedPos(1.0F)) <= r2) {
                    out.add(ve.getBlockPos().toImmutable());
                }
            }
        }
        return out;
    }

    private VillagerEntity findVillager(MinecraftClient client, BlockPos pos) {
        VillagerEntity best = null;
        double bestD = 9.0; // 3 格内
        for (Entity e : client.world.getEntities()) {
            if (e instanceof VillagerEntity ve) {
                double d = ve.getBlockPos().getSquaredDistance(pos);
                if (d < bestD) {
                    bestD = d;
                    best = ve;
                }
            }
        }
        return best;
    }

    private static boolean isLibrarian(VillagerEntity ve) {
        try {
            return DV.of(McApi.class).isLibrarian(ve);
        } catch (Throwable t) {
            return false;
        }
    }

    private static String safeProfession(VillagerEntity ve) {
        try {
            return DV.of(McApi.class).getProfessionId(ve);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String prettyProfession(String key) {
        if (key == null || key.isEmpty()) {
            return "未知";
        }
        int i = key.indexOf(':');
        return i >= 0 ? key.substring(i + 1) : key;
    }

    private static int recipeIndexFor(MerchantScreenHandler m, String key) {
        TradeOfferList list = m.getRecipes();
        for (int i = 0; i < list.size(); i++) {
            if (EnchantKey.keyOf(list.get(i).getSellItem()).equals(key)) {
                return i;
            }
        }
        return -1;
    }

    private int emeraldCount(MinecraftClient client) {
        return client.player.getInventory().count(Items.EMERALD);
    }

    private int bookCount(MinecraftClient client) {
        return client.player.getInventory().count(Items.BOOK);
    }

    private int invTargetCount(MinecraftClient client) {
        int c = 0;
        var inv = client.player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack s = inv.getStack(i);
            if (!s.isEmpty() && EnchantKey.keyOf(s).equals(targetKey)) {
                c += s.getCount();
            }
        }
        return c;
    }

    private boolean chunkLoaded(MinecraftClient client, BlockPos pos) {
        try {
            return client.world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4);
        } catch (Throwable t) {
            return true; // 判定失败时不阻塞
        }
    }

    private void stopWithMsg(MinecraftClient client, String msg) {
        reminder(client, "§c" + msg);
        cancelPathing();
        closeScreen(client);
        mode = Mode.IDLE;
    }

    private void reminder(MinecraftClient client, String msg) {
        if (client != null && client.player != null) {
            client.player.sendMessage(Text.literal("§b[fuyi交易] §r" + msg), false);
        }
        System.out.println("[fuyi-mod] [交易] " + msg);
    }

    private void closeScreen(MinecraftClient client) {
        if (client == null || client.player == null) {
            return;
        }
        if (client.player.currentScreenHandler != null
                && client.player.currentScreenHandler != client.player.playerScreenHandler) {
            client.player.closeHandledScreen();
        }
        if (client.currentScreen != null) {
            client.setScreen(null);
        }
    }

    private boolean isPathing() {
        Object b = baritone();
        return BaritoneBridge.isPathing(b);
    }

    private void cancelPathing() {
        try {
            BaritoneBridge.cancel(baritone());
        } catch (Throwable ignore) {
        }
    }

    private Object baritone() {
        return BaritoneBridge.getPrimary();
    }

    /** 安全取注册表，用于把附魔 key 解析成游戏当前语言的本地化名（中文客户端显示中文）。 */
    private static net.minecraft.registry.DynamicRegistryManager reg(MinecraftClient c) {
        return (c != null && c.world != null) ? c.world.getRegistryManager() : null;
    }

    private static boolean isUnset(BlockPos p) {
        return p == null || (p.getX() == 0 && p.getY() == 0 && p.getZ() == 0);
    }

    private static String posStr(BlockPos p) {
        return p == null ? "(未设置)" : "(" + p.getX() + "," + p.getY() + "," + p.getZ() + ")";
    }
}
