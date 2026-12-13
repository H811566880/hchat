# 加号长按文件转原生语音（Hchat 移植）

在微信聊天页长按底栏加号，选择 MP3/MP4（含音频轨道的视频），转为分段原生语音后必须再次点击“发送到当前聊天”确认。取消或聊天目标/窗口变化会停止后续发送；已发送的语音段不会自动撤回。输入限制 100 MiB、10 分钟、最多 10 段，每段不超过 60 秒。转换文件只暂存于应用缓存并在结束时清理。

本移植严格限制于 WeiLan 逆向证据对应的微信 Play 8.0.80：ChatFooter、加号资源 ID `0x7f0a0f56` / `c59`、构造方法 `e1(Context, AttributeSet)`。未在其他微信版本验证，不应擅自放宽版本门禁。Hchat 采用传统 Xposed API，入口与会话 Hook 已改为 `XC_MethodHook` / `XposedBridge`，对话框使用 Android `AlertDialog`，联系人及发送接口走 Hchat `WeChatApis`。

注意：编译在当前 Linux 沙箱无法启动 JVM（`Failed to mark memory page as executable`），故尚未完成 Gradle 编译和设备端功能验证。