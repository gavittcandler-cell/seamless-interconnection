# Android 平台机制与权限边界心智模型

聚焦 Android 客户端开发实际触及的架构层级（重点在前两层，下三层仅按需了解）。

![Android Architecture](../assets/Android_Architecture.png)

## 1. 分层与职责

<table>
  <colgroup>
    <col width="18%">
    <col width="24%">
    <col width="24%">
    <col width="34%">
  </colgroup>
  <thead>
    <tr>
      <th>层</th>
      <th>职责（负责解决什么问题）</th>
      <th>接口（向上提供 / 依赖下层）</th>
      <th>我接触过的</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td>System Apps / Apps</td>
      <td>承载自研组件与界面交互</td>
      <td>调用 Java API Framework</td>
      <td></td>
    </tr>
    <tr>
      <td>Java API Framework</td>
      <td></td>
      <td></td>
      <td>notification manager service：<br>android 13+起，静默拦截无通知权限的非前台应用的toast请求<br>BluetoothGatt：跨进程调用蓝牙进程<br>AMS（进程优先级、前台服务启动约束、缓存冻结决策）、DeviceIdleController（Doze 模式与电池优化白名单）</td>
    </tr>
    <tr>
      <td>Native C/C++ Libraries &amp; ART</td>
      <td></td>
      <td></td>
      <td>lmkd（低内存查杀守护进程）</td>
    </tr>
    <tr>
      <td>HAL</td>
      <td></td>
      <td></td>
      <td></td>
    </tr>
    <tr>
      <td>Linux Kernel</td>
      <td></td>
      <td></td>
      <td>Binder 驱动：实现跨进程数据搬运和进程唤醒</td>
    </tr>
  </tbody>
</table>


## 2. M3 磁贴无感投送执行链路

第三方应用复制文本 → 下拉快捷设置面板点击磁贴 → 收起面板并拉起透明activity → 拿到窗口焦点 →读剪贴板最新一条文本 → 进程级BLE连接 投送 → 依据 通知权限执行通知（有通知权限立即 `finish()` 后台弹 Toast；无权限降级为前台等投送回执弹完 Toast 再 `finish()`）

## 3. 故障与权限拦截模式

<table>
  <colgroup>
    <col width="22%">
    <col width="14%">
    <col width="26%">
    <col width="26%">
    <col width="12%">
  </colgroup>
  <thead>
    <tr>
      <th>症状</th>
      <th>约束 / 拦截来源</th>
      <th>规则与原因</th>
      <th>定位与适配</th>
      <th>来源</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td>单次写入881 B时 App 闪退</td>
      <td>Java API Framework</td>
      <td>ATT硬约束：单个特征值最大长度512 B，Android 13+ 在JAVA API入口直接拦截</td>
      <td>logcat查看报错详情，对照蓝牙规范和Android接口源码</td>
      <td><a href="../worklogs/M3_磁贴无感读取和投送.md">文本超限排查</a></td>
    </tr>
    <tr>
      <td>电脑端停止GATT服务后仍保持BLE连接，Android侧写入依旧异步返回投送成功toast</td>
      <td>Application</td>
      <td>Android侧的toast提示逻辑出错</td>
      <td>对Android源码中toast触发条件进行审查</td>
      <td><a href="../worklogs/M3_磁贴无感读取和投送.md">异步回执排查</a></td>
    </tr>
  </tbody>
</table>

## 4. 进程保活与系统省电机制

android内存回收和缓存冻结（[进程和应用生命周期](https://developer.android.google.cn/guide/components/activities/process-lifecycle)）：

1. android进程优先级：前台进程>可见进程>服务进程>缓存进程。处于后台且没有活跃服务的进程，会立刻转入缓存进程
2. 内存充足时，缓存进程精致片刻后被缓存冻结，不分配CPU、无法执行；内存不足时，系统按优先级回收内存，应用进程被杀死
3. 后台服务属于服务进程，通过调用`startForeground()`成为前台服务，归属于可见进程。**具有前台服务的进程不会被转入缓存进程**
4. 默认允许（前台服务）：用户主动触发；开机广播的`connectedDevice` 类型并具备相应权限
5. 默认禁止（前台服务）：其他系统纯后台拉起，如`START_STICKY`触发的服务重建、系统优化广播。需加入电池优化白名单

android Doze模式：

1. 设备在未充电、息屏且静置一段时间后进入 Doze 模式；随静置时长增加，依次进入轻度 Doze 与深度 Doze
2. Doze期间，CPU间歇唤醒，后台活动会被暂停或者推迟，到下一个维护窗口时进行处理
3. 应用可通过加入系统级的电池优化白名单，获得 Doze 模式下的部分豁免

HyperOS 国内版补充策略（Redmi K70 Ultra / OS2.0.210.0 实证）：

1. **自启动（`MIUIOP 10008`）**：国内版默认关闭，统一拦截 `BOOT_COMPLETED` 开机广播与 `START_STICKY` 被杀重建；开启后二者均放行。
2. **省电策略「无限制」（`noRestrict`）**：一步联动加入 Android `deviceidle` 电池优化白名单、永久放行 `RUN_ANY_IN_BACKGROUND`（否则后台静默忽略 `startForeground()`），并进入 SmartPower / Millet 墓碑冻结白名单（默认「智能限制」下仅在蓝牙活跃连接时临时豁免，断连空窗期息屏 5 秒即被冻结）。
3. **多任务划卡与锁定**：国内版单卡上划会连带前台服务一并强杀；可通过 `MainActivity` 退后台超时 `finishAndRemoveTask()` 消除卡片防误划，配合「手机管家 → 加速优化 → 锁定任务」豁免一键清理与锁屏清理。





