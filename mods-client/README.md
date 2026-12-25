# `mods-client/`（仅 `runClient` 加载）

放置开发期仅客户端测试用的 NeoForge 1.21.1 mod JAR（例如 Sodium、Iris），`*.jar` 已被 `.gitignore` 忽略、不会入库，也不会进入 `runServer` / `runGameTestServer` / `test` 或发布产物。

- `AutoJS` 与 `Rhino` 已由 `build.gradle` 的 `devClientMods` 自动解析并仅挂载到 `runClient`，无需手动放入本目录。
