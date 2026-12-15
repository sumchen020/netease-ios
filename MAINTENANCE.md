# 独立维护与发布规范

## 项目定位

- 项目：网易游戏 iOS 登录助手（独立优化版）。
- 独立维护者：`sumchen020`。
- 唯一日常开发、问题反馈及发布仓库：https://github.com/sumchen020/netease-ios
- 应用标识、Android namespace 和 Kotlin 包名：`com.snsnsk.neteaseios`。
- 原始项目：Naptila/netease-ios，仅作来源署名和必要的只读参考；本项目不是原项目的官方续作，也不是网易官方软件。
- 许可证：GPL-3.0；保留原版权、许可证和适用的修改说明。分发 APK 时按许可证提供对应源码。独立维护不等于改写原作者署名或取消开源义务。

## 仓库操作边界

1. 所有源码修改、提交、分支、Pull Request、Issue、Actions、版本标签及 Release 均仅在 `sumchen020/netease-ios` 内进行。
2. 不向 `Naptila/netease-ios` 或其他上游仓库推送、提交 PR、反馈问题、发表评论或发布本项目构建结果；不启用自动向上游同步的工作流。此规则同样适用于 AI 开发代理。
3. 如有必要，可只读查看上游代码和版本记录；不直接覆盖本项目 main，不自动同步上游分支。引入变更前先检查独立应用标识、已有优化、许可证和回归风险。
4. 本地 Git 操作前核对 `git remote -v`；写入目标只允许 `origin` 指向本仓库。建立 PR 时同时核对 base repository 和 head repository，均为本仓库。
5. 公开 Fork 的提交及源码仍然公开可见；不主动向上游提交并不代表私有或无法被他人查看。

## 合并与验收

- main 保存本项目维护基线；功能修复优先在独立分支完成，PR 的 base 固定为本仓库 main。
- 先检查差异和 CI，再进行真机验证；涉及登录状态、账号切换或角色选择的改动必须通过同设备、同游戏版本回归测试后才可进入 main。
- 保留原生游戏账号验证，不记录账号凭证；不将文件写入或请求发出等同于最终角色登录成功。
- 不为解决冲突而回退独立包名、固定签名、目录授权、系统省电提示或现有安全边界。
- Debug APK 用于测试；正式 Release 由本仓库 main 发布，保持固定开发者签名并递增 versionCode。未通过验收不得标记为正式稳定版本。

## 本项目反馈入口

问题和建议仅提交至 https://github.com/sumchen020/netease-ios/issues ，版本下载仅使用 https://github.com/sumchen020/netease-ios/releases 。不要上传密码、验证码、令牌、私钥或含账号敏感信息的日志。
