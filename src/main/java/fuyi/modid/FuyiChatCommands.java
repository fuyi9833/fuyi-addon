package fuyi.modid;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.server.command.ServerCommandSource;

/**
 * /fuyi 指令：通过 Fabric 的 CommandRegistrationCallback 注册为真正的 Minecraft 命令。
 * 以 / 开头的输入走「命令执行路径」，不会触发 SendMessageEvent（那只对普通聊天文本生效），
 * 所以之前用聊天事件拦截的方案根本拦不到 /fuyi，命令从未注册过。
 *
 * 子命令：
 *   /fuyi test            立即跑一次「自检 + 丢弃废弃物品 + 补给 + 装盒打包」（不探索密室）。
 *   /fuyi keep <id>       把形如 minecraft:diamond_axe 的物品加入保留白名单（本次会话有效）。
 *
 * 说明：命令注册到（集成）服务器环境，单人 / 局域网游戏直接可用。远程多人服务器没有此命令，
 * 会报「未知命令」；若要联机也可用，需改用 fabric-client-commands 的客户端命令（再加依赖）。
 */
public final class FuyiChatCommands {
    public static void register() {
        // 用 lambda：第三个参数 (environment) 的类型由接口推断，无需显式写出嵌套枚举名。
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(LiteralArgumentBuilder.<ServerCommandSource>literal("fuyi")
                .then(LiteralArgumentBuilder.<ServerCommandSource>literal("test").executes(ctx -> {
                    AutoVault av = Modules.get().get(AutoVault.class);
                    if (!av.isActive()) {
                        av.toggle(); // 未激活则激活，否则保持（tick 才能驱动 runner）
                    }
                    AutoVaultRunner.getInstance().runSupplyTest();
                    return 1;
                }))
                .then(LiteralArgumentBuilder.<ServerCommandSource>literal("keep")
                    // ★ 2.0.256：word() 不接受冒号 ':'，minecraft:diamond_axe 会解析失败 → 改 greedyString()。
                    .then(RequiredArgumentBuilder.<ServerCommandSource, String>argument("id", StringArgumentType.greedyString())
                        .executes(ctx -> {
                            String id = ctx.getArgument("id", String.class);
                            AutoVaultRunner.getInstance().addKeepItem(id);
                            return 1;
                        })))
                .executes(ctx -> {
                    AutoVaultRunner.getInstance().sendChat(
                            "§e[fuyi] 用法：/fuyi test ｜ /fuyi keep <物品ID，如 minecraft:diamond_axe>。"
                                    + "当前追加白名单：" + AutoVaultRunner.userKeepListText());
                    return 1;
                })
            );
        });
    }
}
