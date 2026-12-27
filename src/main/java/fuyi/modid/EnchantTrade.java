package fuyi.modid;

import fuyi.modid.trade.EnchantTradeRunner;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import meteordevelopment.orbit.EventHandler;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;

/**
 * 彗星端模块「附魔交易」。
 *
 * <p>分两种模式（顶部「模式」切换），界面只显示当前模式的设置：
 * <ul>
 *   <li><b>记忆模式</b>：填好三个容器坐标（取绿宝石 / 取书本 / 附魔书输出），按下「新增交易所」后，
 *       插件用 Baritone 逐个走到周围的图书管理员，记录坐标与职业及附魔书种类，存成一个「交易所N」。</li>
 *   <li><b>交易模式</b>：在下拉里选好交易所、附魔书种类、填交易数量，按下「开始交易」即全自动
 *       取料 → 交易 → 入库循环。所有提示只发给自己。</li>
 * </ul>
 * 交易所与其三个容器坐标是绑定的（记忆时一并记录）。</p>
 */
public class EnchantTrade extends Module {

    /** 模式：决定当前显示哪一组设置。枚举覆写 toString 以显示中文。 */
    public enum TradeMode {
        MEMORY("记忆模式"),
        TRADE("交易模式");

        private final String label;

        TradeMode(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private final SettingGroup sgMode = settings.getDefaultGroup();
    private final SettingGroup sgMemory = settings.createGroup("记忆模式");
    private final SettingGroup sgTrade = settings.createGroup("交易模式");
    private final SettingGroup sgCommon = settings.createGroup("通用");

    // ---- 模式切换（始终可见）----
    private final Setting<TradeMode> mode = sgMode.add(new EnumSetting.Builder<TradeMode>()
        .name("模式")
        .description("记忆模式：填写三个容器坐标并新建交易所；交易模式：选择交易所与附魔书种类并交易。")
        .defaultValue(TradeMode.MEMORY)
        .build());

    // ---- 记忆模式：三个容器坐标 + 扫描半径 + 新增交易所 ----
    private final Setting<Integer> scanRadius = sgMemory.add(new IntSetting.Builder()
        .name("识别村民半径")
        .description("新增交易所时，在此半径（方块）内识别图书管理员村民。")
        .defaultValue(48).min(8).max(128).sliderMin(8).sliderMax(128)
        .visible(() -> mode.get() == TradeMode.MEMORY)
        .build());

    private final Setting<BlockPos> emeraldContainer = sgMemory.add(new BlockPosSetting.Builder()
        .name("取绿宝石容器坐标")
        .description("存放绿宝石的箱子/潜影盒坐标。")
        .visible(() -> mode.get() == TradeMode.MEMORY)
        .build());

    private final Setting<BlockPos> bookContainer = sgMemory.add(new BlockPosSetting.Builder()
        .name("取书本容器坐标")
        .description("存放书本的箱子/潜影盒坐标。")
        .visible(() -> mode.get() == TradeMode.MEMORY)
        .build());

    private final Setting<BlockPos> outputContainer = sgMemory.add(new BlockPosSetting.Builder()
        .name("附魔书输出容器坐标")
        .description("交易得到的附魔书装入的箱子/潜影盒坐标。")
        .visible(() -> mode.get() == TradeMode.MEMORY)
        .build());

    private final Setting<Keybind> newExchangeKey = sgMemory.add(new KeybindSetting.Builder()
        .name("新增交易所")
        .description("绑定按键：用当前三个容器坐标扫描附近图书管理员并记忆为一个新交易所。")
        .action(this::onNewExchange)
        .visible(() -> mode.get() == TradeMode.MEMORY)
        .build());

    // ---- 交易模式：选交易所 + 附魔书种类 + 数量 + 开始交易 ----
    private final Setting<String> exchange = sgTrade.add(new ProvidedStringSetting.Builder()
        .name("交易所")
        .description("选择一个已记忆的交易所。")
        .defaultValue("(无)")
        .supplier(() -> EnchantTradeRunner.getInstance().exchangeNames(MinecraftClient.getInstance()))
        .visible(() -> mode.get() == TradeMode.TRADE)
        .build());

    private final Setting<String> enchant = sgTrade.add(new ProvidedStringSetting.Builder()
        .name("附魔书种类")
        .description("选择该交易所里要交易的附魔书种类。")
        .defaultValue("(无)")
        .supplier(() -> EnchantTradeRunner.getInstance().enchantNames(MinecraftClient.getInstance(), exchange.get()))
        .visible(() -> mode.get() == TradeMode.TRADE)
        .build());

    private final Setting<Integer> quantity = sgTrade.add(new IntSetting.Builder()
        .name("交易数量")
        .description("要交易多少本目标附魔书。")
        .defaultValue(64).min(1).max(10000).sliderMin(1).sliderMax(1024)
        .visible(() -> mode.get() == TradeMode.TRADE)
        .build());

    private final Setting<Keybind> startTradeKey = sgTrade.add(new KeybindSetting.Builder()
        .name("开始交易")
        .description("绑定按键：按当前选择的交易所/附魔书/数量开始自动交易。")
        .action(this::onStartTrade)
        .visible(() -> mode.get() == TradeMode.TRADE)
        .build());

    private final Setting<Keybind> deleteKey = sgTrade.add(new KeybindSetting.Builder()
        .name("删除所选交易所")
        .description("绑定按键：删除下拉列表当前选中的交易所记忆。")
        .action(() -> EnchantTradeRunner.getInstance().deleteExchange(MinecraftClient.getInstance(), exchange.get()))
        .visible(() -> mode.get() == TradeMode.TRADE)
        .build());

    // ---- 通用：停止 / 状态（两种模式都可见）----
    private final Setting<Keybind> stopKey = sgCommon.add(new KeybindSetting.Builder()
        .name("停止")
        .description("绑定按键：停止当前的记忆/交易任务。")
        .action(() -> EnchantTradeRunner.getInstance().stop())
        .build());

    private final Setting<Keybind> statusKey = sgCommon.add(new KeybindSetting.Builder()
        .name("状态")
        .description("绑定按键：在聊天栏打印当前任务状态。")
        .action(() -> EnchantTradeRunner.getInstance().status())
        .build());

    public EnchantTrade() {
        super(Addon.CATEGORY, "附魔交易", "自动记忆图书管理员并批量交易附魔书。");
    }

    @Override
    public void onActivate() {
        // ★ 2.0.324：同 AutoVault —— 男中音 mod id 有 "baritone" / "baritone-meteor" 两种，文案不再写死版本号。
        if (!BaritoneBridge.present()) {
            String mcVer = FabricLoader.getInstance().getModContainer("minecraft")
                    .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("当前");
            ChatUtils.info("§c[fuyi] 附魔交易需要 Baritone 才能运行，请安装与游戏同版本的 Baritone（" + mcVer + "）。");
        }
    }

    @Override
    public void onDeactivate() {
        EnchantTradeRunner.getInstance().stop();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!isActive()) {
            return;
        }
        EnchantTradeRunner.getInstance().tick();
    }

    private void onNewExchange() {
        if (!isActive()) {
            ChatUtils.info("§e[fuyi] 请先在模块列表启用「附魔交易」，再新增交易所。");
            return;
        }
        EnchantTradeRunner.getInstance().startRecord(
            MinecraftClient.getInstance(),
            scanRadius.get(),
            emeraldContainer.get(),
            bookContainer.get(),
            outputContainer.get());
    }

    private void onStartTrade() {
        if (!isActive()) {
            ChatUtils.info("§e[fuyi] 请先在模块列表启用「附魔交易」，再开始交易。");
            return;
        }
        EnchantTradeRunner.getInstance().startTrade(
            MinecraftClient.getInstance(),
            exchange.get(),
            enchant.get(),
            quantity.get());
    }
}
