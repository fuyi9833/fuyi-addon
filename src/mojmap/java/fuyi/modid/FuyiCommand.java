package fuyi.modid;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import meteordevelopment.meteorclient.commands.Command;
import net.minecraft.client.multiplayer.ClientSuggestionProvider;

/**
 * Meteor 客户端指令（前缀默认 '.'，如 .fuyi keep minecraft:diamond_axe）。
 * 与 FuyiChatCommands 里注册的服务端 /fuyi 不同：本指令是纯客户端指令，由 Meteor 的
 * Commands 分发，进「任意服务器」（含远程 mp）都可用，不受 Fabric 服务端命令限制。
 *
 * 子命令：
 *   .fuyi keep <物品ID>   把形如 minecraft:diamond_axe 的物品加入保留白名单（本次会话有效，
 *                         调用 AutoVaultRunner.addKeepItem，与 /fuyi keep 同一后端）。
 */
public class FuyiCommand extends Command {
    public FuyiCommand() {
        super("fuyi", "Fuyi 管理指令（白名单等）。用法：.fuyi keep <物品ID>");
    }

    @Override
    public void build(LiteralArgumentBuilder<ClientSuggestionProvider> builder) {
        builder.then(literal("keep")
            // ★ 2.0.256 修复「.fuyi keep 指令无效」：原用 StringArgumentType.word()，而 Brigadier 的
            //   word() 只接受 [0-9A-Za-z_.+-]，**冒号 ':' 不在允许集内**——输入 minecraft:diamond_axe 时
            //   只解析出 "minecraft"，剩下的 ":diamond_axe" 变成多余输入 → 整条命令直接报语法错误、从不执行。
            //   改用 greedyString()（吞掉整段剩余输入，允许冒号）。
            .then(argument("id", StringArgumentType.greedyString())
                .executes(ctx -> {
                    String id = ctx.getArgument("id", String.class);
                    AutoVaultRunner.getInstance().addKeepItem(id);
                    return SINGLE_SUCCESS;
                }))
            .executes(ctx -> {
                AutoVaultRunner.getInstance().sendChat(
                        "§e[fuyi] 用法：.fuyi keep <物品ID>，例如 .fuyi keep minecraft:diamond_axe"
                                + "（也可省略命名空间，写 diamond_axe）。当前追加白名单："
                                + AutoVaultRunner.userKeepListText());
                return SINGLE_SUCCESS;
            }));
    }
}
