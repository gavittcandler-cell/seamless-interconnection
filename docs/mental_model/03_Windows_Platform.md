# Windows 平台机制与权限边界心智模型

Session 0 隔离：Windows 传统「系统服务（Windows Service）」运行在独立的后台 0 号会话中，没有权限读写当前登录用户的桌面剪贴板。应用进程必须作为当前登录用户的后台桌面进程运行。
Modern Standby（现代待机）：Windows 11 默认的低功耗睡眠/待机模式，唤醒后进程仍在运行。但底层蓝牙驱动出现广播静默停发和BLE连接断连、GATT服务、ATT响应。应用进程需要考虑重建GATT服务和重启广播
剪贴板写入：剪贴板全局唯一，其他进程占锁时写入会报错。需要短时重试

Windows runtime：系统接口层，windows端进程创建BLE GATT服务、控制蓝牙开关、监听蓝牙状态。类似Android 的java api framework层的系统蓝牙接口
系统托盘：Windows 任务栏右下角的小图标区域，常驻无窗口软件用来展示状态和提供右键菜单的常规入口。

BLE 配对通知：Windows 11 是否弹出蓝牙配对确认通知，仅取决于「更多蓝牙设置→ 当新的蓝牙设备要连接时通知我」（`HKCU\Software\Microsoft\BluetoothAuthenticationAgent\AcceptIncomingRequests`）。
该项关闭时，系统认证代理不接管入站配对也不投递配对通知，底层将本机 BLE 交互能力降级为无输入无输出（`LocalEvaldIoCapLE=3`）并在超时后拒绝认证；
应用在普通用户态可直接读取该 `HKCU` 注册表项以检测开关状态，但直接改写为 `1` 不会被运行中的认证代理热加载，需经由 `bthprops.cpl` 界面勾选确认才可立即生效（无需管理员权限）。

BLE 断连后偶发假广播：Windows 蓝牙广播分用户态缓存与内核态异步调度两层。
用户态 `GattServiceProvider.AdvertisementStatus()` 只读取本地缓存状态，不向内核或硬件实时查询；内核驱动在客户端断开后通常会自动重新下发开启广播指令，但若断连时机与随机地址轮换或资源调度冲突，可能放弃本次重播且未向用户态通知状态变更，导致上层仍显示 `Started` 而空中实际无广播。
应用在收到客户端断开或取消订阅回调后，不能依赖 `Started` 缓存态，需主动执行一次停播再重开广播，促使驱动重新向硬件下发开启广播指令。

