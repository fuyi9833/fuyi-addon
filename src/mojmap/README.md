# Mojmap / 官方命名源码区（Minecraft 26.1+）

本目录用于 **26.1 及以上**版本（当前为 26.1.2），由 `build.gradle` 以
`net.fabricmc.fabric-loom` no-remap 插件编译。

自 26.1 起 Minecraft 不再混淆，没有映射文件，源码直接使用官方命名（类名/方法名即
`net.minecraft.client.Minecraft`、`net.minecraft.world.level.Level` 等）。

- `java/`：官方命名的 Java 源码。
  - `fuyi/modid/impl/vXXXX/`：按版本选择的接口实现（如 `v2612`）。
- `resources/`：`official` 命名空间的 `fuyi.accesswidener`、`fuyi.mixins.json`、`fuyi.common.mixins.json`。

1.21.x（Yarn 映射）的代码请放到 `src/yarn/`，两套源码互不影响。
