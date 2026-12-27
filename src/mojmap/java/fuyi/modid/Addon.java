package fuyi.modid;

import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.commands.Commands;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Modules;

public class Addon extends MeteorAddon {
    public static final Category CATEGORY = new Category("Fuyi");

    @Override
    public void onInitialize() {
        // 注册模块
        Modules.get().add(new AutoVault());
        // ★ 2.1.0「密室清图」：与自动宝库**完全同一套外层框架**（种子找密室 → 起飞 → 下挖 → 自动补给 → 上挖 → 再起飞），
        //   只有密室内的流程不同 —— 逐个触发并清理密室里的试炼刷怪笼（触发转化 → 听声清怪 → 到顶部收战利品）。
        Modules.get().add(new ChamberClear());
        // 测试补给：独立复制的自动补给（删除了回地表补给），由「开始补给」按钮驱动。
        Modules.get().add(new fuyi.modid.testsupply.TestSupply());
        // 测试检验：独立复制的海洋检验（调试用），开启即对当前坐标做一次海洋判定并打印诊断，便于单独调阈值。
        Modules.get().add(new fuyi.modid.testcheck.TestCheck());
        Modules.get().add(new BetterLog());
        Modules.get().add(new EnchantTrade());
        Modules.get().add(new AutoDrink());
        Modules.get().add(new MobAlert());
        // 3C重连：断线自动重连 + 重连后自动发送 /login 登录 fuyi 端
        Modules.get().add(new ThreeCReconnect());
        // 防设床：开启后右键床不睡觉、也不设置重生点；其他方块正常
        Modules.get().add(new PreventBed());
        // 自动跑酷：空手指向方块按左键，计算时机方向，疾跑跳跃精准落到目标方块；指向梯子/藤蔓则跳到其面并攀爬到顶
        Modules.get().add(new AutoParkour());
        // 自动防御：检测来袭弹体（风弹/潜影弹/箭矢/烟花），有盾则切主手举盾格挡，威胁解除后还原；无盾忽略
        Modules.get().add(new AutoDefense());
        // 自动上矿车：矿车到达玩家附近时自动上车（右键交互，Grim 安全）
        Modules.get().add(new AutoMinecart());
        // 持续钓鱼：钓鱼逻辑与彗星 AutoFish 一致，背包满自动寻路储物后返回原位继续钓
        Modules.get().add(new AutoFishStorage());
        // 自动种植 / 收获（含地狱疣），不支持南瓜西瓜
        Modules.get().add(new AutoPlant());
        // 自动建造：按 Litematica 投影逐层建造（不空中放置、悬空用玻璃搭桥、漏斗先放玻璃定朝向）。
        // 编译期为 compileOnly，运行期需玩家自行安装 Litematica；未安装时类不存在，反射注册静默跳过。
        addModuleIfPresent("fuyi.modid.AutoBuild");
        // 行为记录：记录玩家在投影范围内的移动/潜行/转头/放置，用于分析真实建筑手法。
        // 同样只读投影（Litematica 为 compileOnly），未装 Litematica 时静默跳过。
        addModuleIfPresent("fuyi.modid.BehaviorRecorder");
        // 复刻建筑：把「行为记录」录下来的过程原样重放（走位/转头/潜行/放置/破坏）。
        // 只读记录文件，不依赖投影，任何版本都能注册。
        addModuleIfPresent("fuyi.modid.ReplayBuild");
        // 开箱测试：鞘翅律（ElytraControlLaw）+ ElytraTakeoff 的完整链路验证——识别最近宝箱→竖直起飞→A* 飞行→对位驻留→自然竖直掉落→开箱
        addModuleIfPresent("fuyi.modid.testfly.ChestTest");
        // 古城飞行：简化版古城搜索（替代原古城标记+标点系统）——选最近古城→枚举箱内箱→鞘翅律飞抵地表→Baritone 下挖入城→城内交给开箱测试的同一套相位机
        addModuleIfPresent("fuyi.modid.testfly.AncientCityFly");
        // 路径测速：只规划不飞 —— 开启后立刻从玩家位置规划到最近的钻石块，打印路径/节点/耗时（★2.6.124）
        addModuleIfPresent("fuyi.modid.testfly.PathSpeedTest");
        // 发包监控：后台记录客户端发出的关键包到 .fuyi/packet_monitor.log（诊断滑翔残留/甲飞发包）
        addModuleIfPresent("fuyi.modid.testfly.PacketMonitor");
        // 鞘翅控制（纯鞘翅平飞/悬停/爬升）：把 SlimefunHelper（上游 OpenKalama）的
        // ElytraFlight + FloatingUtils 控制律搬到彗星框架上重写。
        // 依赖 ancient/fly 的 TravelEvent 做速度注入点，故与 ancient/testfly 同为 1.21.5+ 模块；
        // 低版本构建里该类不存在，反射注册自动跳过。
        addModuleIfPresent("fuyi.modid.elytra.ElytraControl");
        // 试炼刷怪笼声音监听：驱动的「先清场再开宝库」逻辑（AutoVaultRunner.onSpawnerSound）。
        MeteorClient.EVENT_BUS.subscribe(new SoundListener());
        // /fuyi 指令：注册为真正的 Minecraft 命令（/fuyi test、/fuyi keep <id>）。
        FuyiChatCommands.register();
        // 客户端指令 .fuyi（前缀 '.'，进任意服务器可用，不受 Fabric 服务端命令限制）：
        // .fuyi keep <物品ID> 把物品加入保留白名单（本次会话有效）。
        Commands.add(new FuyiCommand());
    }

    /**
     * 反射注册模块：按运行版本存在才注册（1.21.1/1.21.4 构建不含 ancient/testfly 等 1.21.8 专属模块，
     * 类不存在时静默跳过；1.21.8+ 正常注册）。避免 1.21.1 编译/运行时 NoClassDefFoundError。
     */
    private void addModuleIfPresent(String className) {
        try {
            Class<?> c = Class.forName(className);
            Modules.get().add((meteordevelopment.meteorclient.systems.modules.Module) c.getDeclaredConstructor().newInstance());
        } catch (Throwable ignored) {
            // 当前构建版本不含该模块（如 1.21.1 的古城搜索/开箱测试）
        }
    }

    @Override
    public void onRegisterCategories() {
        Modules.registerCategory(CATEGORY);
    }

    @Override
    public String getPackage() {
        return "fuyi.modid";
    }
}
