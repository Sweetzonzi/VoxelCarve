# `mods-client/`（仅 `runClient` 加载）

放置开发期仅客户端测试用的 Forge 1.20.1 mod JAR（例如 Embeddium、Oculus），`*.jar` 已被 `.gitignore` 忽略、不会入库，也不会进入 `runServer` / `runGameTestServer` / `test` 或发布产物。

- `AutoJS` 与 `Rhino` 已由 `build.gradle` 的 `modDevClientMods` 自动解析并重映射，无需手动放入本目录。
- 本目录内放进来的 SRG JAR 同样会由 `legacyForge` 自动重映射后仅挂载到 `runClient`。
