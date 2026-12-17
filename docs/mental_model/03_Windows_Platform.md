# Windows 平台机制与权限边界心智模型

Session 0 隔离：Windows 传统「系统服务（Windows Service）」运行在独立的后台 0 号会话中，没有权限读写当前登录用户的桌面剪贴板。应用进程必须作为当前登录用户的后台桌面进程运行。
Modern Standby（现代待机）：Windows 11 默认的低功耗睡眠/待机模式，唤醒后进程仍在运行。但底层蓝牙驱动出现广播静默停发和BLE连接断连、GATT服务、ATT响应。应用进程需要考虑重建GATT服务和重启广播
剪贴板写入：剪贴板全局唯一，其他进程占锁时写入会报错。需要短时重试

Windows runtime：系统接口层，windows端进程创建BLE GATT服务、控制蓝牙开关、监听蓝牙状态。类似Android 的java api framework层的系统蓝牙接口
系统托盘：Windows 任务栏右下角的小图标区域，常驻无窗口软件用来展示状态和提供右键菜单的常规入口。

