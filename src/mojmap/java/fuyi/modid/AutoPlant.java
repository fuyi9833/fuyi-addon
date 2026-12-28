package fuyi.modid;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * 彗星端（Meteor Client）模块「自动种植」。
 *
 * 开启后驱动 {@link AutoPlantRunner}：扫描附近可种植农田并种上选定种子，循环检测成熟作物
 * 走过去用锄头打谷收获（作物自动重置 age0 = 再次种上），地狱疣用手/任意物品右击收获。
 * 不支持南瓜 / 西瓜（其茎与果实机制不同，本模块直接排除）。
 */
public class AutoPlant extends Module {

    /** 可种植作物类型。每种映射「种植物品」+「基底方块」+「是否地狱疣」。 */
    public enum PlantType {
        AUTO(null, null, false, "自动"),
        WHEAT(Items.WHEAT_SEEDS, Blocks.FARMLAND, false, "小麦"),
        CARROT(Items.CARROT, Blocks.FARMLAND, false, "胡萝卜"),
        POTATO(Items.POTATO, Blocks.FARMLAND, false, "土豆"),
        BEETROOT(Items.BEETROOT_SEEDS, Blocks.FARMLAND, false, "甜菜"),
        NETHER_WART(Items.NETHER_WART, Blocks.SOUL_SAND, true, "地狱疣");

        public final Item seed;       // 种植物品（CARROT/POTATO 即自身；地狱疣即自身）
        public final Block base;      // 基底方块（FARMLAND 或 SOUL_SAND）
        public final boolean nether;  // 是否为地狱疣（决定收获不用锄头）
        private final String label;

        PlantType(Item seed, Block base, boolean nether, String label) {
            this.seed = seed;
            this.base = base;
            this.nether = nether;
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<PlantType> cropType = sg.add(new EnumSetting.Builder<PlantType>()
        .name("作物类型")
        .description("选择要种植/收获的作物。自动=根据背包种子数量（或附近已有作物）推断。不支持南瓜西瓜。")
        .defaultValue(PlantType.AUTO)
        .build());

    private final Setting<Integer> radius = sg.add(new IntSetting.Builder()
        .name("搜索半径")
        .description("以玩家为中心扫描农田/作物的半径（方块）。")
        .defaultValue(16).min(8).max(64).sliderMin(8).sliderMax(64)
        .build());

    private final Setting<Keybind> statusKey = sg.add(new KeybindSetting.Builder()
        .name("状态")
        .description("打印当前自动种植状态（类型/待种/待收/当前目标）。")
        .action(() -> AutoPlantRunner.getInstance().status())
        .build());

    public AutoPlant() {
        super(Addon.CATEGORY, "自动种植", "自动种植并收获作物（含地狱疣），不支持南瓜西瓜。");
    }

    @Override
    public void onActivate() {
        AutoPlantRunner.getInstance().configure(radius.get(), cropType.get());
        AutoPlantRunner.getInstance().start();
    }

    @Override
    public void onDeactivate() {
        AutoPlantRunner.getInstance().stop();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!isActive()) {
            return;
        }
        AutoPlantRunner.getInstance().tick();
    }
}
