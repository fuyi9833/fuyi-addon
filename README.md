# fuyi addon

Minecraft **1.21.8** 的 Fabric / Meteor Client 插件。

## 安装

从 [Releases](https://github.com/fuyi9833/fuyi-addon/releases/latest) 下载 `fuyi-addon.zip`，解压出 `build/libs/fuyi-addon-1.21.8-*.jar` 放入 `mods` 目录，并移除旧版。需要 Java 21+、Fabric Loader 和对应版本的 Meteor Client；「自动建造」「行为记录」需要 Litematica，部分功能需要 Baritone。

## 模块

| 模块 | 说明 |
|---|---|
| 自动宝库 | 自动搜索并开启不祥宝库。 |
| 密室清图 | 自动搜索试炼密室，逐个触发并清理试炼刷怪笼，收集战利品。 |
| 古城飞行 | 选最近古城→鞘翅飞抵→Baritone 竖井入城，城内流程交给「开箱测试」。 |
| 开箱测试 | 古城闭环：种子定位最近古城→筛出目标箱子→A* 鞘翅飞行→驻留→竖直掉落→逐箱自动收取。 |
| 鞘翅控制 | 纯鞘翅飞行控制：自动起飞、平飞、悬停、爬升 / 俯冲。 |
| 自动跑酷 | 空手指向方块按左键即自动助跑起跳，精准落到目标上表面；指向梯子 / 藤蔓则攀爬到顶。 |
| 自动防御 | 风弹 / 潜影弹用剑击退，箭矢 / 烟花用盾格挡。 |
| 自动上矿车 | 矿车靠近时自动上车。 |
| 自动种植 | 自动种植并收获作物（含地狱疣），不支持南瓜西瓜。 |
| 持续钓鱼 | 自动钓鱼，背包满后自动寻路储物并返回原位继续钓。 |
| 自动建造 | 按 Litematica 投影逐层建造：悬空方块用玻璃搭桥、放完拆桥。需要 Litematica。 |
| 行为记录 | 记录投影范围内的移动 / 潜行 / 转头 / 放置。需要 Litematica。 |
| 复刻建筑 | 把「行为记录」录下的建造过程原样重放。 |
| 附魔交易 | 自动记忆图书管理员并批量交易附魔书。 |
| 自动喝药 | 按模式自动饮用不祥之瓶。 |
| 3C 重连 | 断线自动重连，重连后自动发送 `/login` 登录。 |
| 防设床 | 右键床不睡觉、不设置重生点，其他方块正常。 |
| 生物提示 | 加载范围内出现主世界生物时聊天栏提示并响铃。 |
| 更优断开 | 更多种类的自动断开方式。 |
| 测试补给 / 测试检验 / 路径测速 / 发包监控 | 调试用工具。 |

## 命令

- `/fuyi test`、`/fuyi keep <id>`（Minecraft 命令）
- `.fuyi keep <物品ID>`（客户端命令，把物品加入本次会话的保留白名单）

## 多版本构建

默认构建 1.21.8，当前支持 1.21.1 / 1.21.4 / 1.21.8 / 1.21.11（Yarn 映射）与 26.1.2（26.1+ 无混淆、无映射，直接使用官方命名）：

```sh
./gradlew build -Pminecraft_version=1.21.8
./gradlew build -Pminecraft_version=26.1.2
```

每个版本的依赖与 Java 工具链在 `versions/<版本>.properties` 中声明。Gradle 会按其中的 `java_version` 自动选择/下载对应 JDK 工具链（1.21.x 为 21，26.1.2 为 25），不再依赖本机固定路径的 jar；产物位于 `build/libs/fuyi-addon-<版本>-<mod_version>.jar`。

### 源码分区

以 Minecraft **26.1** 为界自动切换映射体系与 Loom 插件（1.21.x 用 `fabric-loom` remap，26.1+ 用 `net.fabricmc.fabric-loom` no-remap），后续 26.2 / 26.3 会自动沿用 26.1+ 的配置。

| 目录 | 适用版本 | 说明 |
|---|---|---|
| `src/common/java` | 所有版本 | 不依赖 Minecraft 映射的共享代码（工具类、纯算法等） |
| `src/yarn/java` + `src/yarn/resources` | 1.21.x | Yarn 映射源码、mixin 配置与 access widener；版本差异实现放在 `fuyi/modid/impl/vXXXX`（如 `v1211`、`v1215`） |
| `src/mojmap/java` + `src/mojmap/resources` | 26.1+ | 官方命名源码、mixin 配置与 access widener；版本差异实现同样放在 `fuyi/modid/impl/vXXXX`（如 `v2612`） |
| `src/main/resources` | 所有版本 | 共享资源：`fabric.mod.json`、空 mixin 配置、natives |

构建时只编译 `src/common/java` + 当前映射对应的源码集，两套映射源码互不参与对方编译。`src/mojmap/java` 的功能模块以 1.21.11 Yarn 源码为基线，通过 Loom 的 `migrateMappings` 自动转换为官方命名后，再针对 26.1.2 的 API 差异做小范围修正；mixin / access widener 也已按官方命名启用。

如需重新生成官方命名基线，可使用可选的迁移任务（仅在显式传入 `-Pmigrate_to` 时生效）：

```sh
./gradlew migrateMappings -Pminecraft_version=1.21.11 \
    -Pmigrate_to=net.minecraft:mappings:1.21.11 \
    -Pmigrate_input=src/yarn/java \
    -Pmigrate_output=build/migrated-1.21.11
```

## 许可证

GPL-3.0，见 [LICENSE](LICENSE)。
