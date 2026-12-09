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
      <td>notification manager service：<br>android 13+起，静默拦截无通知权限的非前台应用的toast请求<br>BluetoothGatt：跨进程调用蓝牙进程</td>
    </tr>
    <tr>
      <td>Native C/C++ Libraries &amp; ART</td>
      <td></td>
      <td></td>
      <td></td>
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





## 2. M2 磁贴无感投送执行链路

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
      <td><a href="../worklogs/M2_磁贴无感读取和投送.md">文本超限排查</a></td>
    </tr>
    <tr>
      <td>电脑端停止GATT服务后仍保持BLE连接，Android侧写入依旧异步返回投送成功toast</td>
      <td>Application</td>
      <td>Android侧的toast提示逻辑出错</td>
      <td>对Android源码中toast触发条件进行审查</td>
      <td><a href="../worklogs/M2_磁贴无感读取和投送.md">异步回执排查</a></td>
    </tr>
  </tbody>
</table>




