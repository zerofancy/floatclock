# FloatClock 项目规范

## 依赖与致谢规范

- 新增第三方库时，必须同步更新关于窗口（`src/desktopMain/kotlin/top/ntutn/floatclock/AboutDialog.kt`）与 `README.md` 的致谢列表，写明库名称、官方项目链接及其在本项目中的用途；仅在特定平台使用的库也不能遗漏。
- 移除或替换第三方库时，同步清理或更新对应致谢，保持关于窗口、README 与实际依赖一致。

## 日志约定（非静态检查项）

- 日志级别：`DEBUG` 用于窗口尺寸、初始化状态和诊断细节；`INFO` 用于重要正常事件；`WARN` 用于可恢复异常或降级；`ERROR` 用于操作失败。高频刷新不得使用 `INFO` 及以上级别输出常规状态，不记录凭据等敏感信息。
- 日志格式与级别配置在 `src/desktopMain/resources/logback.xml`（默认 `INFO`，调试可用 `-Dfloatclock.log.level=DEBUG`）；修改日志依赖或配置时，需确认桌面运行时仅有一个 SLF4J provider，并验证发布混淆后的 provider 发现与 XML 配置加载。
