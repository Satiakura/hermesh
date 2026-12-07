# Android 真机测试

在一台已解锁、打开 USB 调试、运行 Android 12（API 31）或以上版本的 `arm64-v8a` 测试设备上运行。以下命令从 `android/` 目录的 PowerShell 执行。完整的初次使用测试需要尚未配对的 APP；已配对的 APP 会执行只读启动检查，保留工作台、设备身份和会话。

在 Windows 上可直接运行 `.\test-device.ps1`。它会构建并检查 APK、覆盖安装、运行界面用例，再从启动器冷启动。日志保存在固定的 `android/.test-bin`。多台设备连接时用 `-Serial` 选择设备，复测现有 APK 用 `-SkipBuild`，只检查 APK 用 `-BuildOnly`。已缓存 Gradle 依赖时可加 `-Offline`。

```powershell
adb devices -l
adb shell getprop ro.product.cpu.abilist
adb shell getprop ro.build.version.sdk
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
adb install -r .\app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
adb shell am instrument -w -r ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation
```

测试会通过启动器打开 APP，确认 Go 核心发出首个工作台快照、原生 `GetStatus` 调用成功。它会打开本机账号列表、确认显示当前账号；已配对时会打开并取消添加账号的确认框，再确认当前身份未变。新会话选项、批量队列、引用草稿、宽屏布局、会话信息、概览统计、机器和 Her 设置、附件及会话文件链接使用本地测试数据验证。附件草稿检查页面重建后恢复、工作台隔离，以及发送前后何时清理；工具详情使用固定的输入、输出和差异内容检查。Her 首次使用的 AI 分享确认使用隔离的授权记录，权限请求和启停检查使用本地测试数据，不替用户同意，也不会向真实会话发送消息。

机器配对引导用合成的工作台状态检查各系统的说明、配对请求和配对码入口。代理配对检查同一机器上的项目和智能体多选、空范围拒绝和签名前确认。授权详情验证已同步会话仅归到确切发起者。编码会话检查模型、推理强度、计划模式和对失败轮次的手动重试；收到失效或离线回执时界面不会当作成功。模拟机器验证创建目录前的上级路径确认和维护的版本校验，不在实际电脑上建目录或执行安装。

机器配对确认页用模拟传输验证过期、错误机器、取消、切换设备和修改名称。批准后等待页检查两位数字、同名电脑隔离、断线后的旧按钮，以及明确打开刚上线的电脑。电脑和设备的暂缓测试会核对工作台隔离、请求更新以及重新输入原配对码的行为，不签名或改变中继上的请求。运行中的回退用例验证先停止指定轮次，再等实时空闲状态打开新的预览。Her 定时任务用例核对立即运行与恢复计划发送不同请求、过期选择不会提交、收到回执后须等待主机状态。

Her 自定义连接器测试验证无效地址、取消审核和手工令牌的请求边界。大交付文件测试验证保存提示和分块复制，不打开真实文件选择器。交付列表验证搜索、类别、来源和分页；模型服务检查搜索后改动的确切条目、显示和隐藏的确认以及主机回读。浏览器设置检查取消、断线、重复点击、回读和安装进度。对话权限检查恢复「每次都询问」的固定请求。清除工作台用独立的模拟传输验证预览、输入确认和切换工作台时的保护。另用两组临时草稿验证清理只作用于核心标记的工作台；这两项都不会清除真实数据。

默认测试还会用隔离数据打开新会话、重试未确认的提交、核对离线回执后的默认值、查看后台任务，以及给待审阅计划填写修改意见。测试会打开 Her 的改名、归档和恢复入口，核对跨工作台保护；也会检查工作树释放确认和智能体连接指引。它不会修改实际会话、工作树或授权。

分叉测试从消息入口确认创建新工作树，检查回执指向本机选定的源会话和消息；取消或工作台变化时不会应用回执。Her 的 ChatGPT 登录测试使用模拟浏览器和主机核对授权入口、取消、前后台切换和延迟回执，不会登录真实账号。任务运行详情用固定时间戳和词元用量验证计算与字段筛选；停止任务测试核对确认、失效、重复点击、超时和实际状态回读，验证定时计划保持不变。

会话文件测试从附件预览点开系统分享，拦截选择器并核对发送参数、读授权和校验后的文件内容，不选择接收应用。模型时间线测试检查模型切换和服务商交接的顺序。实时概览测试点选请求来源和执行机器，核对活动数、筛选出的会话及详情入口。Her 服务端通知测试检查静音前的确认、回读及工作台切换保护，不发送推送通知。

会话图片用例验证缩略图、同条消息内切图、缩放复位、错误摘要重试和旧页面回执失效；助手图片路径用例拒绝外链、目录跳转及伪造响应。`mobile` 套件的 `^TestAndroidStartsCodingSessionViaRelay$/^(ScopedAttachmentImage|ScopedReplyImage|ScopedFileShare)$` 用真实 TLS 中继验证下载范围、摘要和已保存的历史版本。配对后通知选择的界面用例模拟通知配置和两种选择；实际 FCM 投递仍需要发布方凭据。Her 定时步骤用例从详情页检查步骤顺序、错误回执重试、切换连接失效和原始内容隐藏。运行 `.\test-device.ps1 -FixtureCoreParity` 可只复测这些界面，日志仍写入 `.test-bin`。

同一个专项入口也测试编码文件的当前版本与回复快照切换、行号保留和准确分享，以及 Her 交付图片的可见区域、打开位置、校验失败和会话切换。`mobile` 套件的 `^TestAndroidStartsCodingSessionViaRelay$/^ScopedFileVersions$` 用真实 TLS 中继检查当前文件变化及删除；`owner` 套件的 `^TestAndroidHerDelivery` 验证两张不同图片的快照、错误作用域和改动的字节。

可信设备审核的界面用例核对自报信息和授权范围、验证码、取消和暂缓，以及过期或错误设备回执不能显示配对数字。Her 自己发送的照片用例核对两张照片的顺序、正文、原图像素、错误编码和切换会话时丢弃旧结果。`owner` 套件的 `TestAndroidHerTwoInlinePhotosRoundTripTLS` 验证发送、重新连接和历史回读的原图数据，`TestAndroidHerKeptMainIgnoresNamedConversationsTLS` 验证主对话和独立对话的离线缓存隔离。

专项入口还从新建编码会话打开「添加项目」，验证读回项目后保留文字和附件，以及 Her 长消息的折叠和原文查看。Her 离线照片界面用例模拟冷启动缓存，检查全屏原图、编号和版本相同但照片不同的情况，以及切换会话后丢弃旧结果；`owner` 套件的 `TestAndroidHerKeptMainDisplayUsesExactOfflinePhotosTLS` 从关闭并重新打开的真实本地资料中读取照片，并验证读取过程不访问网络。`TestDeltaMailboxOfflineHerSyncMultiDeviceE2E` 覆盖两台已配对设备分别读回同一张由机器签名和加密同步的照片。

核心专项还覆盖添加电脑时选择扫码或手输、按智能体搜索同名模型、复制不同文件版本的路径，以及 Her 左滑后只添加回复草稿。Her 网站权限用例核对当前机器的版本和指定网站的读回；`owner` 套件的 `^TestAndroidHerBrowserSitePermissions` 使用独立中继验证恢复询问、拒绝过期或不匹配的授权和保持其他网站设置。

核心专项验证 Her 交付详情默认打开最新版本，历史版本保留各自的说明和原消息，切换版本不会下载文件。选择旧版后再点分享，测试拦截系统分享并核对发送的是所选版本的字节。编码提问通知测试使用合成密文与实际 Android 通知操作，核对系统身份验证标记及失效票据；应用内对话框使用受控主机回执验证先核对、再明确发送。`mobile` 套件的 `^TestAndroidCodingQuickReviewViaSignedRelay$` 通过隔离的签名 TLS 中继核对原提问、范围、失效及断线，重复查看不会回答。实际 FCM 投递和系统凭据界面仍需在已配对环境验收。

核心专项还验证首台电脑的智能体检查、Her Markdown 显示与原文引用，以及编码提问和计划从待处理区转为原时间线上的只读结果。`mobile` 套件的 `^TestAndroidStartsCodingSessionViaRelay$/^MachineAgents$/^CheckAgents$` 通过签名中继核对只刷新指定电脑、拒绝未知电脑，并且不读取额度。`^TestAndroidStartsCodingSessionViaRelay$/^SettledCodingOutcomes$` 检查实时状态、重连和翻页，验证记录仍绑定原会话、轮次和消息，且测试敏感输入不会出现在回执或历史。

安装两个 APK 后，用 `adb -s <serial> shell am instrument -w -r -e fixtureCodingAgentLogin true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 验证新建编码会话和电脑设置的登录指引。界面测试核对同名电脑和智能体的隔离、取消或项目授权变化后的旧回执，以及确认登录后仍须手动提交原文字和附件。`.\test-core.ps1 -Suite mobile -Filter '^TestAndroidCodingLoginRecoveryViaSignedRelay$'` 用独立签名 TLS 中继验证重新检查只探测所选电脑，显式提交只在所选项目启动一次。测试模拟智能体登录状态。

将界面测试参数换为 `-e fixtureHerProviderHandoff true`，可复测机器设置中「请 Her 安装／修复」。用例验证明确确认、回执不明时复用同一请求、两台同名电脑隔离、识别等待审批并重新打开原对话。`.\test-core.ps1 -Suite mobile -Filter '^TestAndroidHerProviderHandoffViaSignedRelay$'` 在签名中继上核对在线限制、请求去重和独立对话；两类测试均不实际安装软件、修改主机配置或调用模型。

用 `-e fixtureExecutionNetwork true` 测试电脑的「网络」界面。用例验证默认连接、单个智能体例外、跟随默认、保留密码、测试与保存分离，以及选错电脑或切换工作台时拒绝回执。`.\test-core.ps1 -Suite mobile -Filter '^TestAndroidExecutionNetworkViaSignedRelay$'` 使用隔离的签名中继、两台同名测试电脑及本地 TLS 连接目标，核对实际保存、刷新会话租约、拒绝旧状态及只读测试。日志和可执行文件仍保存在 `.test-bin`。

内联计划审阅可在安装相同的两个 APK 后用 `adb shell am instrument -w -r -e fixtureCodingPlan true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 单独复测。用例操作查看计划正文、批准、填写和取消反馈，并验证过期、替换计划后拒绝旧确认，以及离线或权限范围不符时不把回执当作成功。`mobile` 套件的 `^TestAndroidStartsCodingSessionViaRelay$/^(InlinePlanResponse|ParkedPlanApproval)$` 使用真实签名中继和模拟代理，覆盖反馈继续留在计划模式、实时批准继续原轮次、挂起批准启动唯一的新编码轮次、回执与原计划绑定，以及断线不入队。`kernel` 套件的 `^TestAndroidParkedPlanApprovalIsOneExactCodeTurn$` 核对批准、保留原历史和开始新轮次在同一事务完成；测试不调用实际模型服务。

运行 `adb shell am instrument -w -r -e fixtureHerWorkingLine true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 可复测 Her 对话底部的工作状态。在原生 Her 界面用隔离的实时快照验证直接打开单个记录、选择同名任务、进入完整进度、审批优先，以及切换对话后关闭旧选择和详情。投影用例核对重放、对话回退、重复标识以及较早开始但仍在运行的任务；`owner` 套件的 `^TestAndroidHerAgentHistoryRequiresTheExactLiveConnection$` 另经签名中继核对打开详情后读取更早步骤所需的连接和任务范围。

运行 `adb shell am instrument -w -r -e fixtureHerProgressSource true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 可复测 Her 进度来源。测试从工作状态打开实际任务详情和来源卡片：两条同文消息只定位已核实的原消息，换到独立对话后旧入口失效，定时任务来源只读取对应的一次运行。另以实时及历史数据核对调用编号、子任务编号、对话以及历史缺口导致的归属不确定；不能确认的来源没有可点击入口。

同一夹具从失败的定时运行详情验证「停止」和「重新运行」：已删除或无法核实的运行不会提供这些操作；当前运行已变化时旧确认不能提交；只有对应定时任务的重跑回执能打开任务详情。`TestAndroidHerRoutineActionsUseExactLiveTaskState` 和 `TestAndroidHerRoutineStopUsesTheLiveDefaultBotAndLeavesScheduleAlone` 经过签名中继验证目标和实际写入范围。

运行 `adb shell am instrument -w -r -e fixtureHerComposerConnectors true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 可复测 Her 输入框的连接器快捷页。用例打开实际「＋」菜单、切换电脑和进入连接器管理；核对草稿文字、光标和附件字节、离线禁用修改、连接器变化后的重读，以及确认某一开关后必须等主机读回。照片和文件则通过系统文档选择器意图验证。测试不联系真实连接器或修改用户配置。

运行 `adb shell am instrument -w -r -e fixtureCodingToolGroups true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 可复测编码工具步骤。原生时间线用例覆盖折叠、展开长组、独立滚动、原始详情的准确关联，以及合并更早历史后保留已展开的组和整页位置。`mobile` 套件的 `^TestAndroidStartsCodingSessionViaRelay$/^(ToolDetails|PagedSessionScope)$` 另外通过签名中继验证工具输入和输出的准确范围、分页与会话隔离。

运行 `adb shell am instrument -w -r -e fixtureNewSessionHer true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 复测新建 Her 会话。用例操作实际角色、模型和授权选择器，验证取消授权、切换设备后拒绝旧确认、编码草稿及附件保留、记住已确认的模型，以及纯照片和普通文件的确切上传请求。旧电脑不允许上传普通文件。`TestAndroidStartsNamedHerConversationViaRelay` 使用真实签名 TLS 中继和模拟 Her 守护进程，验证指定电脑、模型、首条文字和 PNG、独立对话读取、其他设备被拒绝及重试去重。`TestAndroidHerInitialFilesReachExactNativeConversation` 验证在 Her 主机上把普通附件写到明确选定的助手，且把已核对的上传路径随消息交给原生会话。这些测试不使用手机的真实工作台或第三方 AI 服务。

运行 `adb shell am instrument -w -r -e fixtureOfflineNewSessionHer true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 复测离线新建和排队页：缓存只能供原工作台、设备和电脑使用；等待有效回执时保留草稿；排队页显示首条消息和附件名称、停用输入框，并拒绝旧范围的取消操作或替换回执。`TestAndroidRecoversOfflineHerStartAcrossRestart` 经签名 TLS 中继验证重启后继续排队、原文和照片只发送一次，以及将原临时 ID 解析到确切的具名会话。`TestAndroidReadAndDiscardQueuedHerConversation` 验证仅访问及丢弃本机原排队请求；`TestAndroidDeferredHerStartVerifiesBlobsAndCurrentHostCapabilityTLS` 验证重连时缺失或损坏附件、错误的上传回执及旧主机不支持普通文件均不会发送不完整的消息。

同一 Android 夹具验证排队页可打开确切的文本文件，在全屏照片浏览器内缩放并跳到下一张照片，以及跨设备切换时拒绝迟到的内容。`TestAndroidRecoversOfflineHerStartAcrossRestart` 另外读回电脑仍离线时手机本地持久化的 PNG 字节，并验证会话转正后旧预览请求失效。原生所有者测试覆盖缺失、损坏、超限及非原始排队记录的附件。

运行 `adb shell am instrument -w -r -e fixtureSessionHierarchy true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 验证委派任务树和手动排序。用例操作实际侧栏的折叠、显示更多和无障碍移动，核对同名子任务按确切电脑打开、搜索平铺、工作台隔离和重建后恢复排序。`fixtureGrantScopeEdit` 操作真实的授权范围编辑、复核和保存界面；`TestAndroidAgentGrantViaRelay` 经签名中继验证范围实际生效、非范围设置保留、版本变化和签名期间撤销均被拒绝。

运行 `adb -s <serial> shell am instrument -w -r -e fixtureGrantWakeHistory true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 可复测授权详情的「有新消息时唤醒」。用例验证两个同名代理的记录隔离、打开后只刷新该唤醒目标、授权撤销后关闭详情，以及界面不包含 Webhook 地址和密钥。`.\test-core.ps1 -Suite mobile -Filter '^TestAndroidGrantWakeHistoryViaSignedRelay$'` 使用签名 TLS 中继核对可信设备及所选授权、撤销后丢弃结果，并验证无 MCP 网关时正常返回空列表。测试不会触发 Webhook，日志和测试程序均在 `.test-bin`。

用同一运行器将参数换为 `-e fixtureGrantWakeStop true`，可复测指定代理或机器人的「停止唤醒」。确认前取消不提交，重复点击只提交一次，无法确认结果时只读取状态，不会自动重试停用。中继需要支持按配置版本停用；较早的中继仍可查看记录。`.\test-core.ps1 -Suite mobile -Filter '^TestAndroidGrantWakeStopViaSignedRelay$'` 经签名中继核对选择范围、最新配置和等待中消息，不调用真实 Webhook。

`-e fixtureGrantWakeCheck true` 覆盖「唤醒一次」、授权和配置版本变化，以及回执不明后的只读查询。`.\test-core.ps1 -Suite mobile -Filter '^TestAndroidGrantWakeCheckViaSignedRelay$'` 用签名中继和模拟传输验证单次发送、较早中继无回退和结果脱敏，不调用真实 Webhook。

`-e fixtureAgentPairingDeferral true` 覆盖代理配对的本机暂缓、取消、同一配对码恢复及不提交批准请求。

运行 `adb -s <serial> shell am instrument -w -r -e fixtureHerFamilyArchive true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 验证 Her 整组归档确认、切换作用域、跨电脑任务阻塞、部分结果和只撤销已确认的会话。`.\test-core.ps1 -Suite mobile -Filter '^TestAndroidHerFamilyArchiveViaRelay$'` 使用隔离的两台电脑和签名 TLS 中继验证实际写入与实时读回；旧的已归档会话和无关会话保持原状。手机上的撤销按钮显示五秒，新版电脑端为跨电脑请求留出额外的工作树清理等待时间。

2026 年 12 月 7 日，归档专项在 Android 13 真机上通过，包括真实会话列表的长按入口；配对授权范围、会话树、编码计划、Her 在线和离线新建、Her 进度来源及启动器冷启动也通过。签名两电脑测试覆盖新增子任务使旧确认失效、只撤销本次成功项、拒绝覆盖其他设备后续的归档。调试 APK、测试 APK 和 `.test-bin` 路径不变；同目录的 Windows x64 开发版 `hermeshd.exe` 已构建和检查版本，未安装到已有工作台。

运行 `adb -s <serial> shell am instrument -w -r -e fixtureHerModelKeySetup true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 验证 Her 首次模型密钥配置。真机用代用密钥检查密码输入、取消和退至后台后清空、切换电脑导致旧确认失效、拒绝过期或错误回执，以及等待所选电脑的对话打开后才启用输入框。`.\test-core.ps1 -Suite owner -Filter '^TestAndroidHerFirstModelKeyUsesReviewedSignedHost$'` 经隔离签名中继验证错误密钥不写入、旧主机不收到密钥、无确切读回时不确认和禁止替换已保存密钥。测试不访问真实模型服务。

2026 年 12 月 7 日，模型密钥专项在 Android 13 真机通过。配对授权、编码计划、Her 整组归档、进度来源、在线及离线新建对话回归通过；冷启动 455 毫秒。Go 主机测试核对取消时关闭验证连接。Her 的模拟服务用例核对错误密钥拒绝、受限账号仅选用其已列出的模型，以及不会覆盖同时由电脑端保存的密钥。

运行 `adb -s <serial> shell am instrument -w -r -e fixtureHerModelKeyLifecycle true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation` 验证已保存的 Her 模型密钥更换及移除。真机用例从服务详情操作安全输入和移除确认，检查旧版主机没有编辑入口，取消、切换电脑或错误回执不会完成写入，以及应用重新读回正确的服务后才报告成功。`.\test-core.ps1 -Suite owner -Filter '^TestAndroidHerStoredModelKeyEditsUseExactSignedHost$'` 通过隔离签名 TLS 中继验证拒绝新密钥保留原值、确认失效、丢失回执不重放和精确移除；`herhost` 和 `mobile` 套件的 `^TestAndroidHerModelKey` 覆盖主机能力、请求形状及前后台操作范围。用例只使用合成密钥。2026 年 12 月 7 日的 Android 13 回归覆盖首次添加、配对授权、编码计划、Her 归档、任务进度及在线和离线新建，冷启动 468 毫秒。

`.\test-device.ps1 -FixturePortChanges` 可独立复测自托管认领、会话的逐文件改动和 Her 模型刷新。它沿用同一个测试安装包目录，日志写入 `.test-bin/android-port-changes-test.log`。相关中继与主机用例如下：

- 真机使用隔离响应核对自托管服务与公布的中继、取消和过期，确认前不启动认领。`owner` 套件的 `^TestSetupClaimDoesNotFollowRedirect$` 使用隔离 TLS 服务验证 307 和 308 不会转发认领信息。
- 真机核对文件列表、行号、二进制、部分预览与原始分页。`mobile` 套件的 `^TestAndroidStartsCodingSessionViaRelay$/^WorkspaceChangesScoped$` 用真实 Git 工作树和配对中继验证 UTF-8 字节分页及跨工作台、设备和机器的拒绝。
- 真机核对所选服务商、重复点击、刷新读回、搜索词和断线。`owner` 套件的 `^TestAndroidHerModelProviderRefreshUsesExactSignedRelayAndReadback$` 核对一次精确主机请求和刷新读回。Rust 的 `e2e_models` 用本机模拟服务商验证刷新指定目录，同时拒绝把别名或不合格的服务商当作直接刷新目标。

`-FixturePortChanges` 还覆盖在入门指引内从目录选择、授权说明到添加确认，再等待所选电脑同步新项目。`mobile` 套件的 `^TestAndroidEnvironmentViaRelay$/^ProjectFolders$` 与 `^TestAndroidProjectGrantDisclosureViaSignedRelay$` 分别验证目录管理和精确的授权信息。编码提问用例在会话样式的滚动界面内操作逐题、选答、回看历史及跳回提问，核对重绘、过期和失效回执；`^TestAndroidStartsCodingSessionViaRelay$/^GuidedCodingAnswer$` 用签名 TLS 中继检查多题、拒答、重复、断线时不排队和错误范围。

Her 断开账号用例在模型服务页核对所选电脑、取消、重复点击和断开后的状态。`owner` 套件的 `^TestAndroidHerChatGPTDisconnectUsesExactSignedRelayAndReadback$` 通过配对中继验证错误目标、账号一旦更换就拒绝旧确认，以及区分主机已断开和远端撤销未确认。测试不对真实订阅执行断开。

新装设备在专项中打开真实的电脑安装指南，点「只有 Linux 服务器？」后核对正常账号登录意图或安全锁屏检查；浏览器意图会被拦截。加入表单验证输入普通地址、嵌套邀请地址和回环地址时的 HTTP 提示，不发起配对。自托管认领用例检查明确确认前不发送、取消、原地址及回环例外。挂起提问界面核对「提交答案并继续」和「不回答并继续」，拒绝混用实时与挂起回执；真实 TLS 用例 `^TestAndroidStartsCodingSessionViaRelay$/^GuidedCodingResume$` 验证同一次确认只恢复一个轮次、原问题位置和归属不变，以及错误目标和断线不入队。

Her 子任务停止用例打开原生进度和确认窗口，检查取消、任务更换时旧确认失效，以及收到回执后仍等主机通知。`owner` 套件的 `^TestAndroidHerSubAgentStopRequiresExactAttachedTaskTLS$` 验证已连接的确切对话和子任务；`her-core --test agents` 的 `exact_sub_agent_stop_preserves_the_sibling_and_the_next_task` 验证执行电脑只终止指定子任务、保留其他代理和后续任务。`her-cli --test e2e_bots` 的 `exact_sub_agent_stop_requires_the_attached_bot_and_live_task` 通过真实守护进程验证确切子任务、并发重复、历史与非助理会话拒绝、以及真实的停止事件。

入门首条回复用例模拟所选电脑的工作台更新，核对实时、缓存、旧版本回执和切换工作台。编码草稿用例从真实的私有暂存文件预览 Markdown 和图片，核对校验失败、图片顺序、单独移除及切换草稿后丢弃旧返回，不发送附件。Her 进度夹具经过应用的实时事件处理和界面数据筛选，检查三组卡片、等待批准后的变动、无可靠时间的排序、旧卡片及真实控制入口所需的任务标记。

入门摘录复用的会话读取可用 `mobile` 套件的 `^TestAndroidStartsCodingSessionViaRelay$/^ExplicitComposerQueue$` 验证实时签名读取，`^TestAndroidRecoversOfflineSessionStartAcrossRestart$/^InlineQueueWhileOffline$` 验证缓存明确标为非实时。`^TestAndroidStartsCodingSessionViaRelay$/^ScopedAttachmentImage$` 复验已有附件发送与下载范围；本地预览测试不依赖该上传协议。

2026-12-05：上一版核心专项在 Android 13 真机曾整套通过；同一 APK 的冷启动正常。完整套件复跑分别停在已有的图片预览和消息分叉界面用例，专项再次运行也遇到已有的配对暂缓弹窗断言。测试运行与冷启动的日志分开记录在 `.test-bin`。

同日，增加通知回答与 Her 交付版本菜单的 APK 在同一台 Android 13 真机通过核心专项和冷启动。专项包括选中旧版后分享，另在隔离签名中继通过配对、通知提问核对和回答用例。最后一次完整回归停在较早已有的任务详情「返回任务列表」界面用例，尚未整套通过。

同日，包含首台电脑智能体检查、编码会话结果和 Her Markdown 的构建通过 Android 13 核心专项及冷启动。上轮任务详情的返回及旧链接失效已纳入专项并通过。完整回归运行到已有的代理维护取消用例，未通过其精确取消请求断言。智能体检查和编码历史的对应签名中继用例通过。

同日，自托管认领、编码逐文件改动和 Her 模型刷新的构建通过 Android 13 真机专项、启动器冷启动、Android lint 以及对应的隔离中继和 Her 主机测试。完整回归在已有的侧栏分组会话选择断言处中止；同一 APK 随后从启动器正常冷启动。

同日，入门添加项目、编码会话分步提问和 Her 断开 ChatGPT 通过 Android 13 真机专项、冷启动、Android lint、隔离中继和对应的主机测试。Her 主机的 `chatgpt-remote-e2e.mjs` 使用本机模拟 OAuth 服务核对成功撤销、重新登录后拒绝旧确认，以及第三方撤销失败时的回执。完整回归最后停在已有的工作树释放用例，较大的核心专项停在已有的新建会话添加项目回读用例；最终 APK 的独立专项和冷启动均已验证。

同日，Linux 入门与 HTTP 配对提示、挂起编码提问恢复、Her 停止子任务通过 Android 13 真机专项和核心回归，APK 冷启动及 lint 通过，相关签名中继和 Her 守护进程测试通过。同一 APK 的完整回归仍在已有的取消自动维护确认用例中止；核心回归随后通过，覆盖了该用例。

同日，包含入门首条回复、编码草稿预览和 Her 进度分组的构建在 Android 13 真机通过本轮专项、核心回归和 lint；实时队列、离线缓存标记及附件的签名中继用例通过。最终重新打包后，真机专项通过，启动器冷启动耗时 428 毫秒。最终完整回归在旧的代理维护「重新检查」用例停下；核心回归复跑先后在旧的项目选择和添加项目回读用例停下，未达到稳定全绿。

同日，最终的内联计划审阅 APK 通过 Android 13 真机计划专项、启动器冷启动（最后一次 486 毫秒）、lint、签名和 ABI 检查。签名 TLS 中继与内核的计划用例通过。相关日志保存在 `.test-bin/android-coding-plan-device-test.log` 和 `.test-bin/android-plan-approval-signed-tls.log`。广泛真机复跑尚未全绿，停在附件校验提示、Her 停止任务或站点权限、会话模式选择及侧栏外部点按等既有界面用例。用于新版挂起计划的 Windows x64 开发版 `hermeshd.exe` 也编译到 `.test-bin`，只运行了 `version` 检查。

同日，加入 Her 对话工作状态的最终 APK（SHA-256 `8C0896389B7EEC6AEDE1005AA4385EF461DAD8179D554BC27F250FD11F555850`）在 Android 13 真机通过 Her 工作状态专项、编码计划专项、移植专项、核心和默认完整回归，均返回 `INSTRUMENTATION_CODE: -1`。之后启动器冷启动 414 毫秒；lint、签名和 ABI 检查通过。真机本次报告无安全锁屏，因此没有覆盖 PIN 等系统签名界面。签名中继的分派历史测试通过，界面和中继专项日志分别为 `.test-bin/android-her-working-line-device-test.log` 和 `.test-bin/android-her-working-line-history-tls.log`。

同日，加入 Her 进度来源的 APK（SHA-256 `3CF4C4508662CC9337DB73F8B2BE9BA7CFD5F5A602D44C529FE07D604AF58082`）在 Android 13 真机通过来源及编码计划专项、启动器冷启动、lint、签名和 ABI 检查。分派历史与消息重连回读用例也通过隔离签名 TLS 中继。较广回归复跑时仍停在现有的工作状态名字轮播、附件预览、新建会话草稿及侧栏用例。来源专项两类日志为 `.test-bin/android-her-progress-source-device-test.log` 和 `.test-bin/android-her-progress-source-history-tls.log`。

同日，加入 Her 连接器快捷页和工作状态恢复轮播的 APK（SHA-256 `14D69330A5B8C2BDB30849912CB4EB9354A5A3FCB289A332C5EC946BE6DD9A69`）在 Android 13 真机通过连接器和附件、工作状态、进度来源、编码计划及移植专项，以及启动器冷启动、lint、签名和 ABI 检查。轮播用例隐藏容器超过一次轮播间隔，再显示并核对同一状态继续轮播。主机连接器配置及隔离的 OAuth 回调和令牌测试也通过。核心和完整回归复跑停在已有的编码附件预览和切换机器后重读项目用例；日志分别为 `.test-bin/android-core-parity-after-connectors-rerun.log` 和 `.test-bin/android-full-regression-after-connectors-rerun.log`。

同日，加入编码工具分组的 APK（SHA-256 `7977A48424A96D037236B0500850534F6CC6ABA7AFB377D24A23C2E4DA2B1D59`）在 Android 13 真机连续两次通过分组专项，编码计划、Her 连接器和 Her 来源专项也通过。新增用例通过真机的组内触摸手势验证不触发整页分页，加载较早历史时在同一已展开分组内核对原工具及像素位置。签名 TLS 的工具详情及分页范围用例、lint、签名和 ABI 检查通过；冷启动 470 毫秒。较广回归分别停在已有的附件预览、返回后台任务列表和确认断开 ChatGPT 的用例。分组重点日志为 `.test-bin/android-coding-tool-groups-device-confirmation.log` 和 `.test-bin/android-coding-tool-groups-signed-tls.log`。

编码会话的选择器测试使用原生对话框，核对分支、模型和代理的筛选、空结果和取消，并验证已签出到另一工作树的分支不可选。Her 分派详情测试打开两条模拟任务记录，核对较早步骤分页、实时更新，以及切换任务或对话时丢弃旧响应。

消息回退测试从编码消息菜单打开预览，核对三个模式的范围、旧主机和过期回执；组合模式还检查预览后出现的草稿，以及恢复原消息所用的摘要。该界面测试使用模拟主机。实时状态行测试覆盖当前编码运行的阶段、断线、队列暂停和跨会话隔离。侧栏在原生界面验证搜索、新建、Her 和设置，也检查返回、点击遮罩及会话身份；「更多选项」检查安装、账号和手动连接入口。主题测试覆盖系统日夜外观、独立强制外观和原生弹窗。

无安全锁屏的 Android 资料会验证首次托管登录不启动浏览器，取消提示后扫码和自托管入口仍可用。Her 定时任务结果测试打开原生运行详情，用内容相同的两条消息验证只定位准确的任务、运行和主对话。技能面板测试核对显示范围、旧主机、过期预览、启停确认、主机读回和断线后的内容清除。

通知测试使用独立的本地测试密钥和合成密文，检查解密、篡改与失效拒绝、工作台隔离，以及锁屏只允许适当的提示。通知设置按钮连接到测试回调，不会请求 Android 权限、注册真实推送或显示消息，也不需要 Firebase 配置或凭据。

远程桌面测试使用模拟机器状态，检查离线、无权限或已有其他设备查看时不会打开，并在打开前按机器 ID 重新确认状态。开关远程桌面需要明确确认；测试验证只向选定机器发请求、拒绝时不更改状态，成功后要等机器回报才能显示新状态。

Android 解码器只把合成的 H.264 画面绘制到本机测试画布。仅查看不会发送输入；显式开启控制后，要等首帧和主机许可，直接触控和触控板才可发送鼠标事件。测试从查看和控制两种模式尝试双指缩放、平移及恢复适合屏幕，核对这些操作只改变本机画面；触控板点击使用当前光标位置。主机撤回许可会停用输入并关闭剪贴板菜单，切到后台会结束控制。触摸、键盘和剪贴板选项均用本地测试数据验证，不访问真实远程屏幕，也不读写系统剪贴板。

未配对时还检查欢迎页的系统锁屏提示、扫码及账号登录入口、电脑安装指南，以及加入表单的空地址校验。测试验证自定义邀请和官方 HTTPS 邀请在 APP 已打开时可以预填，HTTPS 邀请在关闭并重建界面时同样可以预填。未设安全锁屏时只显示锁屏提示，取消后仍保留原邀请。无效审批链接被拒绝；合法审批链接会提示先加入或登录。HTTPS 测试把链接交给指定的应用包，在发布方配置域名与分发证书后还须单独验证浏览器的默认行为。测试也会进入演示工作台并确认实际工作台身份没有变化。默认测试使用固定的测试邀请，不向中继提交，也不打开登录浏览器或系统设置。通过时输出 `INSTRUMENTATION_CODE: -1`。

Git 状态用例在会话界面核对分支、工作区状态、PR 详情和不匹配链接的拒绝。Her 用例点按引用，核对对话、消息及作者；记忆用独立界面夹具检查取消、预览变化、切换助理及主机回读，不修改实际助理的数据。

使用 `test-core.ps1` 的 `mobile` 套件和过滤器
`^TestAndroidStartsCodingSessionViaRelay$/^ResolvePullRequestScoped$` 可在隔离 TLS 中继和本机模拟 Git 服务上复验 PR 查询。Her 清理可用 `owner` 套件的
`^TestAndroidHerMemoryClearRequiresScopedImmutableReview$` 复验设备、助手、对话、过期预览和清理回读。两项都不访问外部工作台。

Her 附件界面用临时 Android 内容 URI 验证选择、预览、移除和切换对话。`owner` 套件的
`^TestAndroidHerAttachedSendPersistsAndRetriesExactTLS$` 用隔离 TLS 中继验证 PNG 与普通文件的原始字节、错误范围拒绝、发送中断后的待发恢复和传完清理。
任务删除用例在界面核对确认和历史记录，在 `owner` 的 `^TestAndroidHerRoutineRemoveRequiresScopedReviewTLS$`
和 HerHost 的 `^TestAndroidHerRoutineRemoveGatewayRequiresExactReviewAndReadback$` 检查同一对话、过期确认、重复提交和新一轮任务回读。
Git 刷新用例检查当前窗口范围、切换工作台时抛弃晚到结果，以及通过原执行机器进行刷新。可在 `mobile` 套件使用过滤器
`^TestAndroidStartsCodingSessionViaRelay$/^RefreshGitStatusScoped$` 复验真实测试工作树变脏及清理后的同步。
列表下拉用例使用真机触摸事件检查列表顶部、取消、横滑及重复操作。相同的移动端测试会拒绝用错误工作台或设备重连。
`owner` 套件的 `^TestAndroidHerOfflineAttachmentsRequirePreviouslyVerifiedConversationTLS$` 验证附件离线入队不发出网络请求，
重启后保留附件，以及更换主会话后仍只投递到原会话。
`^TestAndroidHerMainClearRequiresScopedReviewAndSurvivesDetachTLS$` 验证存在待发消息、旧预览、错误会话和重复提交均被拒绝，
正常清空后旧会话断开仍能收到已验证的回执。HerHost 的
`^TestAndroidHerMainClearGatewayVerifiesAbsenceOnIndependentConnection$` 使用本机隔离 IPC 复验旧会话读回。
待发附件用例还会断开并重新连接 Her 对话，验证队列收到唤醒信号且只投递一次。界面覆盖保留附件但暂无消息快照时的准确丢弃，以及原对话关闭后不再提供旧草稿的发送入口。
Her 权限用例在 Android 上查看四种模式及其影响，并检查断开连接后不显示缓存为当前权限。
`owner` 套件的 `^TestAndroidHerPermissionModeReadsCurrentAndOnlyReducesTLS$` 验证真实签名中继上的精确作用范围、模式变化后拒绝旧确认，以及读回才报告完成；`herhost` 套件的 `^TestAndroidHerPermissionModeRequiresExactHostAttachment$` 验证主机端不能跨对话读取或修改。
`her-cli` 的 `permission_mode_ask_checks_the_attached_conversation_and_current_mode` 启动真实 Her 进程，复验并发确认只能成功一次、重新连接后模式仍有效，以及设置不会影响另一对话。
可信设备向导的界面用例覆盖托管登录引导、自托管地址复制和系统分享、过期及非设备请求过滤，以及主动生成二维码的入口。实际使用系统凭据批准由真实工作台测试覆盖。
首台电脑用例验证无法核实电脑清单时不显示安装入口、第一台电脑加入后恢复正常会话页。`owner` 套件的 `^TestAndroidFirstComputerChecksFreshRelayInventoryTLS$` 通过真实中继区分尚未注册电脑、已注册但离线、断线和工作台身份不符。
编码会话的返回按钮用真机触摸事件验证：上滑后保持阅读位置，点按后返回最新消息，后续新消息仍会跟随。
自动历史分页用例检查真实纵向触摸、同一游标不重复请求、失败后手动重试，以及旧消息插入或新消息到达时保留可见位置。`mobile` 套件的 `^TestAndroidStartsCodingSessionViaRelay$/^PagedSessionScope$` 复验真实中继分页和跨工作台拒绝。
项目文件用例打开实际 Android 预览界面，检查 Markdown 与源码切换、行范围高亮、预览长度上限，以及工作台切换后丢弃晚到的文件。
Her 长文本粘贴用例向原生编辑器输入合成文本，核对草稿文件的精确 UTF-8 内容，以及工作台切换后的隔离，不接触手机剪贴板。交付文件的原消息用例点击界面真实入口，以固定快照核对当前对话、文件版本、旧历史加载和高亮。
交付文件未读用例检查文件列表、筛选以及退出动作，仅上报已显示的序号。`owner` 套件的 `^TestAndroidHerDeliverySeenUsesScopedWatermarkReadbackTLS$` 通过配对中继核对范围、读回、重复标记及更新后送达的新文件。
Her 文字恢复用例从失败消息打开编辑、重试等操作，核对确认拒绝与未确认送达的区别。`owner` 套件的 `^TestAndroidHerTextDefinitiveRefusalAndRetryTLS$` 验证只在能确定未送达时允许编辑，且精确重试沿用原请求编号。
编码恢复用例从 Android 界面选择备用模型，检查显式确认、取消、工作台切换和草稿保留。`kernel` 套件的 `^TestAndroidCodingRecoveryQuotaUsesOnlyTheReviewedAlternative$` 核对配额故障及一次执行；`mobile` 套件的 `^TestAndroidStartsCodingSessionViaRelay$/^AlternativeModelRecovery$` 检查从配对手机接口通过中继提交恢复请求。
Her 会话卡片用例从成功回执及来源明确的会话通知打开当下同步的精确会话，检查重复卡片、错机器、旧按钮、复杂问题的跳转入口，以及等待主机确认时阻止第二次提交。`mobile` 套件的 `^TestAndroidCodingQuickAnswer` 通过配对设备和 TLS 中继核对快捷回答、当前请求校验、重复回执及断线不入队。`kernel` 套件的 `^TestAndroidQuickCodingQuestion` 检查单选规则，以及等待会话锁期间问题过期后无法提交。
Her 工作统计与定时任务卡片用例检查成功回执、统计摘要与图表、打开概览、精确跳转任务详情或列表，以及切换对话时旧按钮失效。添加项目的界面用例核对指定项目与通配授权、核验中、空结果、失败和已取消的旧回调。`owner`、`mobile` 套件的 `^TestAndroidProjectGrantDisclosure` 验证签名、授权有效期、实际 TLS 中继、更新、撤销、设备和机器范围；读取不会改动授权。

欢迎页的外观检查核对试用入口位于品牌行、扫码和登录的视觉层级，以及墨黑背景下系统栏仍使用浅色图标。系统和工作台的外观偏好继续单独保存。

如果 APP 尚未配对且已在系统设置中授予相机权限，可检查扫码页能打开、提示如何扫码，并可返回手动填写：

```powershell
adb shell am instrument -w -r -e scanner true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation
```

该检查不向相机展示测试二维码；实际扫码请在扫码页扫描可信设备显示的邀请，并确认 APP 先打开加入表单，等待用户发起配对。

2026-12-05 在 Android 13 / API 33 的 `arm64-v8a` 真机上覆盖安装并通过默认测试，包含配对审核、添加项目的授权提示、编码会话切换备用模型、Her 编码会话卡片和快捷回答、工作统计与定时任务变更卡片，以及此前的发送恢复和交付文件状态。结果为 `INSTRUMENTATION_CODE: -1`，随后从启动器完成进程冷启动。此设备的 `KeyguardManager.isDeviceSecure()` 返回 `false`，测试验证了无安全锁屏时的设置入口和手动配对拦截；有 PIN 的分支和真实工作台上的系统身份验证仍需验收。

同日，新版在同一台真机通过完整默认测试和冷启动，包括 Her 登录与验证码卡片的核对、取消与未确认状态，以及从定时任务消息查看运行详情。上述新增界面使用隔离夹具；尚未在已配对的真实工作台上联调登录请求。

同日，包含首次设置向导、编码会话待发区、Her 未读切换、历史浏览和指定交付版本分享的构建在同一台 Android 13 真机通过 `lintDebug`、完整默认仪器测试和启动器冷启动。两项队列边界另经签名中继验证。手机用例使用隔离数据，不创建真实工作台或向第三方发送文件。

## 连接真实测试工作台

1. 使用已设置安全锁屏的 Android 测试机。通过已有的可信设备打开一个独立的测试工作台，确认其 HTTPS 中继可从手机访问，并持有 Android 信任的证书。电脑上的本地 TLS 协议测试使用临时证书，不能直接代替真机中继。若要验证会话同步，请在该工作台准备一个未归档、标题唯一且包含已知消息的会话。
2. 在已有的可信设备上生成一条新的加入邀请，复制其中的 `hermesh://invite?...`。运行测试时，在 Hermesh 的「确认授权」中点击「继续验证」，再按 Android 系统提示输入 PIN、使用图案或生物识别。等测试输出 `Android is waiting for approval`，再到可信设备上批准这台 Android，这样测试能检查等待界面和配对请求码。
3. 保留已安装的两个 APK，确保 Android APP 尚未配对，然后将邀请传给测试程序。下面整个远端命令是一个 PowerShell 参数，里面的单引号保护邀请链接中的 `&`：

```powershell
$fixtureInvite = Read-Host '粘贴一次性测试邀请'
adb shell "am instrument -w -r -e fixtureInvite '$fixtureInvite' ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation"
```

如需打开指定会话并验证其中一条消息，使用：

```powershell
adb shell "am instrument -w -r -e fixtureInvite '$fixtureInvite' -e fixtureSessionTitle 'Android fixture' -e fixtureMessage 'fixture ready' ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation"
```

同一个邀请只运行其中一条命令，配对需在三分钟内完成。测试确认手机加入的是邀请指定的工作台，且一次性邀请不会要求输入两位匹配码。测试会保留配对供检查；完成后可从原可信设备撤销这台测试设备。没有安全锁屏时，测试会说明无法执行真实配对。

如需验证失败界面，可以使用独立测试环境的邀请链接，先将其中的 `owner` 改成语法正确、中继不认识的工作台 ID，再传入 `fixturePairFailure`，值为界面预期错误中的一段文字。用过或过期的邀请可能回退为人工核对，因此不保证报错。测试会确认错误显示在加入表单，现有工作台和设备身份没有变化。此测试也需要安全锁屏；不传会话等已配对检查参数即可运行：

```powershell
$unknownWorkspace = Read-Host '粘贴已改成不存在的工作台 ID 的测试邀请'
$expectedError = Read-Host '输入预期错误中的一段文字'
adb shell "am instrument -w -r -e fixtureInvite '$unknownWorkspace' -e fixturePairFailure '$expectedError' ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation"
```

设备已配对时，可省略 `fixtureInvite`，只传 `fixtureSessionTitle` 和可选的 `fixtureMessage` 检查现有会话，不发送消息。

要在已配对的设备上检查概览，添加 `fixtureOverview`。该检查打开后取消用量筛选，查看最近 18 周的每日明细，再切换到当天的分时统计和服务商额度。它不修改工作台：

```powershell
adb shell am instrument -w -r -e fixtureOverview true ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation
```

也可在提交真实测试邀请时加上 `-e fixtureOverview true`，在配对完成后进行同样的检查。

已配对设备可用 `-e fixtureApprovalScanner true` 打开「扫描配对二维码」，切换到手工录入并取消，不查询或批准请求。有摄像头的设备须事先允许相机权限。

`-e fixtureCodingStartPermissions true` 用模拟代理目录检查新建编码会话的权限选项、明确确认、离线监督权限及提交前的权限核对。`-e fixtureCodingRewindCommand true` 用本地记录验证 `/rewind` 选中的消息和现有回退确认流程。两项均不启动或回退真实会话。

`-e fixtureCodingStartWorkspace true` 检查工作区模式和分支偏好的恢复、电脑及项目隔离、旧分支失效、离线排队的明确确认，以及原目录分支切换只提交一次。此界面测试不会操作真实项目。签名中继用例 `^TestAndroidStartsCodingSessionViaRelay$/^StartOptions$/^RememberedWorkspace$` 使用临时 Git 项目核对实际的检出和工作树基点。

`-e fixtureHerLiveBrowser true` 可在手机上用合成页面验证 Her 远程浏览器的画面、输入、关闭及「完成」行为。它不会登录网站或批准真实请求。`.\android\test-core.ps1 -Suite owner -Filter '^TestAndroidHerLiveBrowser'` 通过隔离的签名 TLS 中继验证请求与会话、子任务及标签页的绑定。真实网页验收需要更新执行电脑及 Her，然后从待处理的「审核请求」打开远程页面。

要验证扫码到审批页的完整路径，可在隔离工作台准备一个已明确属于该工作台、仍待批准且名称唯一的测试机器请求。已授权相机的测试手机上传入 `-e fixtureApprovalQrCode '<测试配对码或其链接>' -e fixtureApprovalQrLabel '<测试机器名称>'`。测试将扫码器能读取的内容交给相同的解码回调，在在线中继查找，核对审批页后取消。不要使用无明确归属的请求：查找可能先将它认领到当前工作台。测试不批准机器或请求系统签名。

还可按测试工作台的配置添加以下只读检查。省略参数时不要求相应环境存在：

- `-e fixtureEnvironment 'Android fixture machine'`：打开指定机器的项目列表。机器名称应唯一，测试不会修改配置。
- `-e fixtureMachinePairingGuide true`：在已配对工作台从机器列表打开添加机器，检查 Windows 和 Linux 的安装引导，再打开并取消配对码入口。测试不会复制或执行命令、查询配对码或批准机器。
- 与 `fixtureEnvironment` 同时传入 `-e fixtureEnvironmentProjectId 'fixture-project'`：打开现有项目的编辑窗口后取消，再读取工作树存储和自动清理状态。机器必须在线，并已注册此项目。
- 与 `fixtureEnvironment` 同时传入 `-e fixtureMachineAgent 'Codex'`：打开编码智能体设置并核对指定智能体的显示名称，不切换启用状态或保存默认值。
- 与 `fixtureEnvironment` 同时传入 `-e fixtureMachineProvider 'Codex'`：打开相应机器的安装和登录管理，读取指定智能体和当前状态。不安装、更新或登录。
- 与 `fixtureEnvironment` 同时传入 `-e fixtureProjectFolderCreate true`：进入添加项目，从可浏览的目录打开新建表单并取消。不会创建目录或 Git 仓库。
- `-e fixtureHerMessage 'fixture report ready'`：打开 Her 并查找已有回复。测试工作台需要有一台启用并运行 Her 的机器，默认对话中要事先出现这段唯一文字。测试不会发送真实消息。
- `-e fixtureHerEnvironment true`：打开当前 Her 环境的模型和存储页，等待显示机器返回的存储用量。首次运行时会使用 Her 页面默认的机器；机器须在线，且 Her 版本须支持上报存储用量。
- `-e fixtureHerBrowser true`：从 Her 环境打开浏览器状态页，查看扩展及站点权限摘要后关闭。需在线的 Her 主机支持 `browser/status`。
- `-e fixtureHerConversationPermissions true`：查看当前在线对话的权限模式。若可恢复「每次都询问」，打开确认后直接取消。
- `-e fixtureHerModelProvider 'Fixture provider'`：在 Her 环境查看指定显示名称的模型服务。不会刷新供应商、登录或修改凭据。
- `-e fixtureHerWorkspaceTasks 'fixture reminder'`：打开 Her 环境中的工作区详情，检查一个已有的定时任务以及记忆和文件入口。当前 Her 助手须支持定时任务；传入 `empty` 可检查任务列表为空。检查不会创建或运行定时任务。
- `-e fixtureHerProgressAgent 'fixture task'`：打开 Her 环境的「工作区详情 → 进度」，点开描述唯一的已委派任务。可附加 `-e fixtureHerProgressStep 'known current step'` 核对当前记录，或 `-e fixtureHerEarlierStep 'known earlier step'` 点「更早步骤」核对上一页中的内容。须事先用测试助手准备相应记录；检查不发送消息、不运行任务。
- `-e fixtureHerAuthoring true`：在支持定时任务的当前 Her 助手的主对话中，把创建定时任务的提示放进草稿，检查原有文字仍在，然后恢复原草稿。不会发送提示或创建任务。
- `-e fixtureHerDelivery 'fixture.txt' -e fixtureHerDeliveryExcerpt 'fixture ready'`：查看当前 Her 助手已发送的指定文本文件。文件须有附带 SHA-256 校验值的已发送版本，且不超过 8 MiB。省略 `fixtureHerDeliveryExcerpt` 可检查其他可下载附件。测试不会保存副本或启动外部程序。
- 与 `fixtureHerDelivery` 同时传入 `-e fixtureHerLargeDelivery true`：对大于 8 MiB 的已发送文件检查保存提示，随后关闭，不下载文件。省略 `fixtureHerDeliveryExcerpt`。
- `-e fixtureHerDeliverySearch 'fixture.txt'`：在 Her 已发送文件列表按指定名称搜索。不会打开或下载文件。
- `-e fixtureHerConnector 'Fixture Notes' -e fixtureHerConnectorTool 'find_notes'`：在 Her 环境中查看指定的已连接连接器和工具元数据。使用连接器实际显示名称；可省略 `fixtureHerConnectorTool`，只检查连接器详情入口。测试不会执行工具、修改连接器的访问权限或打开登录页面。
- 与 `fixtureHerConnector` 同时传入 `-e fixtureHerConnectorAuth sign-in` 或 `-e fixtureHerConnectorAuth sign-out`：对支持网页登录的测试连接器核对当前可用的登录或退出入口，不点击入口。
- `-e fixtureHerConnectorAdd true`：在在线 Her 环境打开添加自定义连接器，使用保留的 `https://example.invalid/mcp` 检查确认页显示完整地址，再取消。测试不会探测该地址或保存连接器。
- `-e fixtureSearchTitle 'Android fixture'`：打开会话显示选项，验证搜索能命中一条未归档的已同步会话、也能显示无结果，然后恢复原查询。测试不会提交搜索或更改分组偏好。
- `-e fixtureGrants true`：通过设置查看 CLI 和 MCP 授权列表，不修改访问权限。
- `-e fixtureGrantReview 'Android fixture agent'`：打开同名的待批准授权申请，检查机器、项目和编码智能体的范围，随后取消。需要至少一台符合条件的在线机器，不要求系统签名。
- `-e fixtureGrantActivity 'Android fixture agent'`：查看已有授权的活动摘要，不改变授权或打开目标会话。
- `-e fixtureNotifications true`：在未配置 Firebase 的已配对测试包中，打开真实通知设置，确认提示尚未配置加密推送、类别开关不可用，再关闭。不会请求权限或切换通知状态。
- `-e fixtureWorkspaceErasePreview true`：从已配对工作台的设置读取清除范围，打开确认表单后直接取消。不会输入确认文字、请求系统验证或清除数据。
- `-e fixtureQueueSession 'Android fixture queue'`：打开指定编码会话的队列，默认检查空队列。如果测试会话中有一条已准备好的排队消息，可添加 `-e fixtureQueueMessage 'queued fixture'` 核对完整内容。再传 `-e fixtureQueueBatch true` 可打开并取消合并确认；须准备两条设置兼容且无引用或 Shell 快捷命令的排队消息。测试不会改变队列。
- `-e fixtureStartOptions true`：打开新会话，查看推理强度、Git 工作树的起始分支和从远程分支开始的选项，再取消。创建表单默认选中的机器和项目须在线且为 Git 仓库，默认模型须提供推理强度选项；建议使用只配置了一个合适项目的独立工作台。测试不会建立会话或拉取分支。
- `-e fixtureSessionTitle 'Android fixture' -e fixtureSessionInfo true`：打开指定会话的信息，核对运行环境、编码智能体和会话 ID；不修改会话或复制收件地址。
- `-e fixtureSessionTitle 'Android fixture' -e fixtureSessionModel true`：查看指定会话当前可用的模型后取消。测试机器须在线，并支持在现有会话中切换模型。不会保存模型设置。
- `-e fixtureSessionTitle 'Android fixture' -e fixtureSessionMode true`：查看活跃编码会话的「会话模式」选项后取消。不会切换模式或权限。
- `-e fixtureSessionTitle 'Android fixture failed' -e fixtureSessionRetry true`：在一台支持重试的在线电脑上，为指定会话打开失败轮次的重试确认后取消。该会话须有可重试、未被后续轮次取代的失败；不会发送续跑请求。
- `-e fixtureSessionTitle 'Android fixture' -e fixtureAttachmentPicker true`：打开指定活跃会话，验证编辑器向 Android 请求文件选择并处理取消。会话必须可发送消息，且选择的服务商支持图片或文件；测试不会读取设备文件或上传。
- `-e fixtureSessionTitle 'Android fixture' -e fixtureAttachmentName 'fixture.txt' -e fixtureAttachmentExcerpt 'fixture ready'`：打开真实会话中已有的附件，验证下载校验完成、可以预览这段已知文本，然后关闭预览。可省略 `fixtureAttachmentExcerpt` 以测试图片等附件能成功打开，不保存副本。

## 在电脑上验证原生协议

在 Windows 的仓库根目录运行：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\android\test-core.ps1
```

脚本将 `mobile`、`owner`、`relay`、`herhost` 和 `screen` 测试程序写到固定的 `android/.test-bin/` 并从那里运行。Windows 上，Go 编译缓存和临时文件也默认使用该目录，原生 Android 打包复用同一个位置；不会清理系统盘缓存。只运行一项时，可用 `-Suite mobile -Filter '^TestAndroidInvitationViaRelay$'`。Linux 或 macOS 可从仓库根目录使用 `go test ./internal/mobile ./internal/owner ./pkg/relay ./internal/herhost ./internal/screen -run '^TestAndroid' -count=1`。

`-Suite relay -Filter '^TestAndroidFCMRelayRoutesSealedNotices$'` 会运行真实测试中继，并把 FCM HTTP 请求发送到本地模拟服务，验证只发送加密的数据载荷。此测试不会使用 Google 应用默认凭据，也不会向实际设备发推送。

`-Suite herhost -Filter '^TestAndroidHerConnectorsThroughHost$'` 通过生产 Her Host 和本地 JSON-RPC 接口检查连接器列表、工具元数据和明确的启用状态更改，并确认修改启动命令的请求在 Host 层被拒绝。使用本地模拟连接器，不启动 Her 后台程序、不调用第三方服务。

`-Suite screen -Filter '^TestAndroidScreenHostGatesInputAndReleasesButtons$'` 使用本地模拟屏幕连接，验证主机拒绝仅查看模式的输入，并在失去控制权限时释放按下的按键和鼠标按钮，不会控制本机或其他电脑。

`-Suite kernel -Filter '^TestPostTurnArtifactPlanReviewReviseApproveAndSupersede$'` 同样把测试程序写入 `android/.test-bin/`。测试用模拟智能体，验证提交修改意见后仍处于计划模式，明确批准后才切换到编码模式。`TestAndroidStartsCodingSessionViaRelay/PlanRevision` 会经真实中继验证执行机器收到原文，并拒绝其他设备、其他机器和已经结束的审阅。

`-Suite owner -Filter '^TestAndroidHerChatGPT'` 使用本机 HTTP 回调和模拟 Her 主机，验证固定授权地址、回调与会话一致、单次消费、取消以及主机状态回读；不访问实际授权服务。`-Suite mobile -Filter '^TestAndroidStartsCodingSessionViaRelay$/^ForkFromMessage$'` 经中继验证分叉使用所选消息之前的文件和会话，原会话保留且新草稿不自动发送。

`-Suite mobile -Filter '^TestAndroidStartsCodingSessionViaRelay$/^ForkWholeSession$'` 在同一隔离 TLS 中继检查整会话分叉。覆盖共享目录和独立 Git 工作树、保留原会话、重复请求返回同一分叉，以及独立工作树使用最近的检查点而非源工作树后续编辑。

`-Suite mobile -Filter '^TestAndroidStartsCodingSessionViaRelay$/^ScopedFileShare$'` 经中继读取选定文件并核对版本、文件内容和 SHA-256，同时拒绝其他设备身份。`-Suite mobile -Filter '^TestAndroidStartsCodingSessionViaRelay$/^StartOptions$/^ModelSettings$'` 也检查中继返回的模型切换记录及顺序。`-Suite owner -Filter '^TestAndroidHerNotificationsAcrossDevices$'` 连接隔离的 Her 测试主机，验证静音／恢复会同步到同一助手的另一订阅端，并拒绝过期连接和其他工作台。

`-Suite mobile -Filter '^TestAndroidStartsCodingSessionViaRelay$/^MessageRewind$'` 使用真实 TLS 中继、隔离 Git 项目和模拟编码代理。对话模式核对旧预览拒绝、代码原样保留和恢复未发送草稿。文件模式核对精确检查点、文件变化后拒绝旧确认、对话与暂存区保留，以及重复请求不会再次写文件。`WorkspaceTopology` 子用例验证覆盖、恢复缺失文件、移除可核实的新增文件，并保留无关未跟踪文件、后续编辑和忽略文件。分类数量或待移除路径与预览不符的确认会被拒绝。组合模式验证任一侧变化时不会部分执行，旧确认和错误草稿摘要均被拒绝。`-Suite kernel -Filter '^TestAndroidMessageRewind'` 还检查活动和排队状态，以及 SQLite 写入失败后的文件恢复。实际手机确认需要新版执行主机。

`-Suite mobile -Filter '^TestAndroidStartsCodingSessionViaRelay$/^LiveCodingPhases$'` 在同一隔离中继订阅编码会话，验证运行状态、思考、工具、流式回复和结束事件都属于当前运行及所选执行机器。

`-Suite mobile -Filter '^TestAndroidStartsCodingSessionViaRelay$/^ExplicitComposerQueue$'` 用支持实时引导的模拟智能体验证：选择「排入下一轮」时，消息留在队列，当前轮次持续运行。Android 界面测试操作长按发送菜单，检查取消与切换会话后的处理。

`-Suite mobile -Filter '^TestAndroidStartsCodingSessionViaRelay$/^InterruptAndDispatchExact$'` 通过真实 TLS 中继和不支持实时引导的模拟智能体验证「中断并发送」：拒绝过期轮次和断线请求，只有指定轮次会被取消，附件和引用随新消息进入下一轮，原有排队消息仍在。重复同一个命令只返回原回执。`-Suite kernel -Filter '^TestAndroidInterruptAndDispatchOnlyStopsExactActiveRun$'` 检查权限不变、原有排队消息保留，以及确认与实际轮次匹配。

`-Suite mobile -Filter '^TestAndroidStartsCodingSessionViaRelay$/^StopOneBackgroundTask$'` 通过本地 TLS 中继验证停止选定后台任务，检查过期任务、断线、重复请求和同一会话的其他任务。`-Suite kernel -Filter '^TestAndroidExactBackgroundStopPreservesSiblingAndRequiresProviderAck$'` 验证实际运行时事件才更新终止状态，模糊回执不能触发再次停止，也不能由另一台设备复用。`TestAndroidCodexExactBackgroundStopRequiresNativeAcknowledgment` 用本地模拟 Codex App Server 验证只有目标终端及明确的终止回执才会被接受。Android 界面测试覆盖查看详情、取消确认和后台切换。

`-Suite mobile -Filter '^TestAndroidMachinePairingReviewTLS$'` 使用两台独立签名的同名机器，验证审批只接受配对码对应的机器 ID，并通过工作台实时状态流观察那台电脑从离线到在线。`-Suite mobile -Filter '^TestAndroidStartsCodingSessionViaRelay$/^ActiveCodingTodo$'` 核对清单在同一轮次实时更新、轮次结束后保留历史，以及新轮次不会继承旧清单。Android 界面测试还验证并行步骤的无障碍标签、断开及恢复连接。

Her 定时任务排查的 Android 界面测试从已核对的失败记录打开草稿，检查取消、断线、切换电脑、保留已有草稿以及报告截断；不发送请求给 Her。

Her 定时任务消息的 Android 界面测试检查打开指定运行、显示已删除任务的保留记录、返回原对话，并验证错误运行 ID、会话切换后的迟到响应和重试。读取历史不会启动定时任务。

Her 历史用例用真机触摸事件向上翻页，检查只读取当前对话的指定游标、前插消息后保持阅读位置、点按箭头返回最新，以及断线时不发起自动读取。环境用例检查未读排序、草稿保留和工作台隔离。交付分享用例从两个同名版本中选择较早版本，读取分享 URI 以核对文件名、只读权限和内容，并检查取消、错误摘要、切换对话都不会打开分享面板；不启动第三方接收应用。

首次设置向导用例操作创建后的引导界面，检查离线电脑、项目和智能体准备、首个任务、进度恢复及不同设备隔离。工作台擦除用例另外验证只清除被擦除工作台的进度。

`-Suite mobile -Filter '^TestAndroidStartsCodingSessionViaRelay$/^ExplicitComposerQueue$'` 经签名中继验证待发消息编辑保留原附件和引用。`-Suite mobile -Filter '^TestAndroidRecoversOfflineSessionStartAcrossRestart$/^InlineQueueWhileOffline$'` 检查断线的主机操作不会入队重放，同时仍能对本机未投递的指定消息编辑或撤回。Android 界面用例还检查时间线上的离线状态、撤回确认和旧工作台入口失效。

`-Suite owner -Filter '^TestAndroidHerQuoteSurvivesOfflineAndKeepsExactConversation$'` 通过本地 TLS 中继验证整条引用、选段和标记从原对话核对作者及文字，拒绝错误会话，并验证重开 SQLite 后不会向新主对话重放引用。`-Suite mobile -Filter '^TestAndroidHerQuoteAliasAcceptsOnlyBoundedReferences$'` 验证 Android 原生入口拒绝越界请求。Android 界面测试操作文字选择、引用和草稿，不联系真实 Her 主机。

`-Suite owner -Filter '^TestAndroidHerOutboxRecoveryKeepsBlockedConversationsSeparateTLS$'` 验证已消失的会话不会阻塞其他会话，旧记录不能改发，并保留明确丢弃入口；Android 界面用例验证确认、工作台切换和精准删除。

`-Suite mobile -Filter '^TestAndroidAgentGrantViaRelay$'` 验证受监督的客户端授权、拒绝越界操作，以及由该客户端创建的会话的可靠归属。Android 界面测试从真实授权表单模拟接收回执，验证示例任务只由用户复制或分享，且只打开获批范围内由该客户端新建的会话。编码时间线的界面用例验证系统续跑链接、同名任务、过期时间及从该链接打开确切任务输出。

`-Suite owner -Filter '^TestAndroidHerAgentHistory'` 使用隔离的 Her 测试主机，验证早期步骤由当前实时连接读取、游标只属于所选分派任务，并拒绝不同工作台、断开的连接及非显示字段。测试不执行子代理任务。

`-Suite owner -Filter '^TestAndroidHerRoutineStop'` 使用隔离的 Her HTTP/2 连接，验证只停止当前已订阅的助手中选定的运行，错误身份、断开连接或非运行任务会被拒绝，任务和下次执行时间保持不变。`-Suite mobile -Filter '^TestAndroidHerRoutineStop'` 检查原生请求拒绝额外或缺失的身份字段。

`-Suite owner -Filter '^TestAndroidHerRoutineActions'` 验证立即运行和恢复日程各只发送对应的主机请求，并拒绝已经变化的任务。`-Suite mobile -Filter '^TestAndroidMachinePairingReviewTLS$'` 经真实 TLS 中继核对待批准电脑，并验证拒签后请求仍可审核、签名成功后选定名称同步到测试电脑。

`-Suite owner -Filter '^TestAndroidHerSkill'` 使用隔离的 Her HTTP/2 连接验证技能目录、设备和机器范围、重新核对后读取列表内的确切文件、UTF-8 截断和旧主机行为。启停和移除测试验证过期选择被拒绝、只写入选定技能，且目录读回后才确认；主机返回成功但原技能仍在目录中时不返回删除成功。`-Suite mobile -Filter '^TestAndroidHerSkill'` 验证原生入口不接受任意文件路径、方法或缺失的启停状态。

`TestAndroidHerSkillArchiveScopedReviewAndInstallReadback` 经同一个模拟 Her 的 HTTP/2 隧道验证上传、预览、添加和替换的请求形状，并验证目录读回、不同工作台或机器及旧主机拒绝。Android 界面用例使用本地内容 URI 和测试回执检查读取选中的压缩包、取消及不同安装确认，不会向真实 Her 电脑写入。

在 `her` 目录中，`cargo test -p her-core --lib skills::install::guarded --locked` 验证压缩包路径、安装竞争、过期预览和恢复目录；`cargo test -p her-cli --test e2e_customize guarded_skill_archive_requires_current_preview_for_replace --locked` 使用实际 Her 进程验证预览不写入、添加、拒绝旧确认和重新预览后替换。Windows 验证使用 LLVM MinGW 的 `clang` 和 `lld`，链接参数包含 `-Wl,--exclude-all-symbols`，避免测试依赖的 DLL 隐式导出过多符号；Rust 产物放在 `android/.test-bin/cargo-her-target`。

`-Suite owner -Filter '^TestAndroidHerOutboxDiscardCancelsOnlyExactLocalWaitingMessage$'` 验证断线时只丢弃当前设备的选定待发消息，重连后只送达保留的消息。Android 界面测试操作实际确认弹窗，检查取消、换工作台及重复点击。`-Suite owner -Filter '^TestAndroidHerWebSearchUsesScopedRelayAndReadback$'` 通过本地 TLS 和 HTTP/2 测试主机验证网页搜索状态、精确写入、版本冲突和结果读回；`-Suite herhost -Filter '^TestAndroidHerWebSearchHostBlocksMixedConfigBeforeIPC$'` 检查主机拒绝混入未授权配置的请求。Android 界面测试检查搜索提示、服务排序、测试结果和断线处理。这些测试不连接第三方搜索服务。

`-Suite owner -Filter '^TestAndroidHerWebSearchKeyLifecycleUsesOnlyScopedGuardedHost$'` 验证搜索密钥的添加、替换和移除只能作用于指定服务商；失败替换保留旧值，过期确认无法移除，其他服务商不变。Android 界面测试还会操作安全输入和确认框。在 `her` 目录，`cargo test -p her-server --lib guarded_web_search_key_rechecks_store_after_synthetic_probe --locked` 使用隔离凭据存储和模拟验证器。`cargo test -p her-cli --test e2e_web_search guarded_web_search_key_requires_current_review_and_builtin_endpoint --locked` 启动实际 Her 进程，验证过期确认、精确移除和自定义端点拒绝。这些用例不联系真实搜索服务。

`-Suite owner -Filter '^TestAndroidHerBrowser(SettingsMakesOnlyScopedReductions|InstallUsesFreshScopedHostAndReadback)$'` 通过本地 TLS 中继与模拟 Her 主机验证浏览器设置只修改选定字段、保留单独站点规则及安装状态回读。`-Suite herhost -Filter '^TestAndroidHerBrowserInstallHostAdmitsOnlyEmptyProcedure$'` 检查执行端不接受自定义浏览器安装参数。测试不会真的下载安装浏览器。

`-Suite owner -Filter '^TestAndroidHerManualCardDeferUsesExactHeldSignedTLSReview$'` 通过本地签名 TLS 中继验证，只能手动关闭当前会话已核对的同一张登录卡片；旧主机、断线、过期、错误回执及切换设备或会话均会被拦截。`-Suite herhost -Filter '^TestAndroidHerManualCard'` 验证执行端不会接受凭据字段、通用应答或其他连接的核验结果。`-Suite mobile -Filter '^TestAndroidHerManualCard'` 检查 Android 原生入口的参数和前台状态。Android 界面测试操作登录、验证码确认和取消，检查错误回执以及切换对话或工作台后的迟到响应。不访问真实站点或发送凭据。

在 `her` 目录运行 `cargo test -p her-core --lib guarded_manual_login_is_exactly_attached_open_fill --locked` 和 `cargo test -p her-server --lib mobile_manual_login_uses_only_the_current_native_attachment --locked`，验证同一张卡片只在对应会话连接中有效，只能关闭一次，并且重新连接后必须重新核对。原生连接测试使用合成卡片。本机 Windows 上的 Edge 调试连接在打开页面前超时，真实浏览器夹具需在支持的电脑上单独运行。`cargo test -p her-cli --test e2e_routines a_deleted_routines_run_still_opens_from_the_chat --locked` 验证实际 Her 进程保留并读回已删除任务的运行记录。

测试使用真实的本地中继和 Android 的进程内 JSON 接口。配对测试验证邀请、签名、批准和加入，以及拒签不会改变设备列表、被撤销的设备需要重新配对。工作台测试在两个独立的中继之间切换，检查退出和重新登录仍保留各自的密钥，切换后的快照也不会带上旧工作台的设备。编码会话测试使用可重复运行的模拟智能体，覆盖附件上传与下载、回复与标记的原文、Git 分支和模型选项，以及撤销归档后工作树缓存仍然保留。机器环境操作在独立的测试机器上运行；Her 测试验证模型更改仅发给对应的活动对话、显式暂停仅影响指定任务，以及文件列表离线可查看。Her 文件测试通过隧道下载已发送的快照并核对 SHA-256，同时验证跨助手或缺失快照不会留下本地副本。测试用临时软件密钥代替 Android Keystore；系统验证和界面仍需用真机测试。

`TestAndroidEraseRequiresScopedApprovalAndResumesAfterRestart` 在两个临时中继账户上验证清除的预览、拒签、已确认后重启、旧编号拒绝和待清除工作台隔离。`TestAndroidHerConnectorTokenUsesBoundCASAndScopedCleanup` 使用隔离的 Her 传输，验证被拒绝的令牌、配置版本冲突和保存回执丢失，不接触已有连接器凭据。

`TestAndroidHerConversationLifecycle` 在隔离会话存储验证 Her 对话重命名、归档、只读历史和恢复，并拒绝把这些操作作用于编码会话或其他工作台。`TestAndroidHerMemoryPageThroughHost` 只使用临时目录，验证预览仅能读取当前在线 Her 对话已列出的记忆页，拒绝符号链接、跨助手和断开的连接。无符号链接创建权限的 Windows 环境会跳过该分支。工作树测试 `TestAndroidStartsCodingSessionViaRelay/StartOptions/ManualCleanRelease` 验证主机会拒绝释放确认后变脏的工作树，释放干净的工作树后分支及会话仍在。
