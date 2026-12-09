# BLE 连接心智模型

蓝牙有两套并行的协议栈：经典蓝牙和 BLE。本项目只使用 BLE。

![BLE Architecture](../assets/BLE_Architecture.png)

## 1. 分层与职责

<table>
  <colgroup>
    <col width="12%">
    <col width="25%">
    <col width="25%">
    <col width="38%">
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
      <td>Application</td>
      <td>定义数据的具体含义和用途</td>
      <td>通过系统 API 使用 GATT 和 GAP</td>
      <td>Windows 测试脚本、nRF Connect、自定义服务 0xFFF0、<code>stopScan()</code> / <code>connectGatt(TRANSPORT_LE)</code> / <code>createBond()</code></td>
    </tr>
    <tr>
      <td>GATT</td>
      <td></td>
      <td></td>
      <td>GATT数据库：基于ATT平铺的表形式存储系统自带和应用登记的GATT服务，一段连续区域为一个GATT服务。<br>GATT服务：固定1行服务声明+n个[2行特征值（声明+值）+可选行数的特征值描述符]<br>GATT数据库中，每一行在该表内的唯一标识符被称为属性句柄</td>
    </tr>
    <tr>
      <td>ATT</td>
      <td></td>
      <td></td>
      <td>对GATT服务的特征值单次写入限制长度为512B，超限在发送端拒绝</td>
    </tr>
    <tr>
      <td>GAP</td>
      <td></td>
      <td></td>
      <td></td>
    </tr>
    <tr>
      <td>SMP</td>
      <td></td>
      <td></td>
      <td>首次配对绑定（<code>NONE → BONDING → BONDED</code>）、6 位配对码弹窗、<code>SMP_FAIL</code></td>
    </tr>
    <tr>
      <td>L2CAP</td>
      <td></td>
      <td></td>
      <td></td>
    </tr>
    <tr>
      <td>HCI</td>
      <td></td>
      <td></td>
      <td>异步指令下发（停扫描、建连）</td>
    </tr>
    <tr>
      <td>Link Layer</td>
      <td>建立和维护两台设备之间的连接</td>
      <td></td>
      <td>LL_VERSION_IND 版本握手、LE 建连（初始连接事件超时失败）</td>
    </tr>
    <tr>
      <td>PHY</td>
      <td></td>
      <td></td>
      <td>RSSI、物理信道偶发丢包（排查可能原因之一）</td>
    </tr>
  </tbody>
</table>



## 2. 建连流程

链路层建连 (LL) → 版本握手与参数协商 (LL) → MTU 协商 (ATT) → 服务发现 (GATT) → 数据收发 (GATT / Application)

Android 端 BLE 通道可用性依赖链：
[应用进程] 进程存活 → 持有 BluetoothGatt 对象
 ──(Binder 跨进程)──
[蓝牙进程] 客户端登记有效 → BLE 物理链路已连接 → GATT 通道就绪（MTU / 服务发现 / CCCD）

## 3. 故障模式

规律：症状出现的层，常常比根因所在的层更高。看到某层报错，要往下查。

<table>
  <colgroup>
    <col width="22%">
    <col width="12%">
    <col width="26%">
    <col width="28%">
    <col width="12%">
  </colgroup>
  <thead>
    <tr>
      <th>症状</th>
      <th>症状所在层</th>
      <th>根因可能在</th>
      <th>怎么区分</th>
      <th>来源</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td>版本握手超时，对端无回复</td>
      <td>Link Layer</td>
      <td>PHY（信号差）<br>对端 Controller 固件</td>
      <td>缩短距离、去掉遮挡后看 RSSI 和结果是否变化；<br>换硬件对照</td>
      <td><a href="../worklogs/M0_BLE连接建立测试.md">问题一</a></td>
    </tr>
    <tr>
      <td>服务发现返回空列表</td>
      <td>GATT</td>
      <td>对端 Controller 固件</td>
      <td>换一个适配器对照</td>
      <td><a href="../worklogs/M0_BLE连接建立测试.md">问题二</a></td>
    </tr>
    <tr>
      <td>停扫描后立即 <code>createBond()</code>，0.46s 退回 <code>BOND_NONE</code>（<code>SMP_FAIL</code>）</td>
      <td>SMP</td>
      <td>Link Layer<br>
          PHY（偶发空口丢包）</td>
      <td><code>logcat</code> 先报 0x3E(链路层连接建立失败)<br>再报 SMP_FAIL(SMP失败)；
      <td><a href="../worklogs/M1_Android端BLE通信与配对.md">首次配对排查</a></td>
    </tr>
    <tr>
      <td>单次写入881 B时 App 闪退</td>
      <td>Application</td>
      <td>ATT硬约束：单个特征值最大长度512 B，Android 13+ 在JAVA API入口直接拦截</td>
      <td>logcat查看报错详情，对照蓝牙规范和Android接口源码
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
