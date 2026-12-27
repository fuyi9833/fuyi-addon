package fuyi.modid.testsupply;

import fuyi.modid.Addon;
import fuyi.modid.BaritoneBridge;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Module;
import net.fabricmc.loader.api.FabricLoader;

/**
 * 测试补给（独立复制的自动补给，测试用）。
 *
 * 只暴露一个「开始补给」按钮：按下即在玩家当前位置按原标准跑一次完整补给
 * （跑远丢弃 → 装盒打包 → 取钥匙/烟花 → 修补补给 → 副手图腾），完事自动停止。
 *
 * 与「自动宝库」的补给编排层同源，但：
 *   - 引擎层（SupplyPack / ContainerAccess / SlotUtil）复用原文件，未改动；
 *   - 删除了「允许到地表补给」：地下找不到开阔补给区 / 补给失败 / 找不到丢弃点一律直接停，
 *     绝不再挖/飞到地表重补；
 *   - 不自动清场（附近有怪仅提示）。
 *
 * 由 {@link TestSupplyRunner} 实际执行；本模块只负责开关与按钮。
 */
public class TestSupply extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Keybind> startKey = sgGeneral.add(new KeybindSetting.Builder()
        .name("开始补给")
        .description("绑定按键：按下即在当前位置跑一次完整补给（按原标准），完成后自动停止。不含回地表补给。")
        .action(() -> {
            if (!isActive()) {
                toggle(); // 未激活：仅激活模块，onActivate 会自动开始补给
            } else {
                TestSupplyRunner.getInstance().startSupply(this); // 已激活：重新开始一次
            }
        })
        .build());

    public TestSupply() {
        super(Addon.CATEGORY, "测试补给", "独立复制的自动补给（测试用），按下按钮按原标准补给一次，不含回地表补给。");
    }

    @Override
    public void onActivate() {
        // ★ 2.0.324：男中音 mod id 有 "baritone" / "baritone-meteor" 两种（meteor 自带的是后者），
        //   只认 "baritone" 会误判「没装」；文案也不再写死 1.21.8。
        if (!BaritoneBridge.present()) {
            String mcVer = FabricLoader.getInstance().getModContainer("minecraft")
                    .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("当前");
            ChatUtils.info("§c[fuyi] 测试补给需要 Baritone 才能运行，请安装与游戏同版本的 Baritone（" + mcVer + "）。");
            toggle(); // ★ 2.0.96：缺失依赖立即自动关闭模块，避免空激活
            return;
        }
        // ★ 2.0.96：模块一激活即自动开始补给——绑定「模块开关键」即可一键开始，
        //   补给完成/失败自动关闭模块；中途再按一次开关键=停止。
        TestSupplyRunner.getInstance().startSupply(this);
    }

    @Override
    public void onDeactivate() {
        TestSupplyRunner.getInstance().stop();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!isActive()) {
            return;
        }
        TestSupplyRunner.getInstance().tick();
    }
}
