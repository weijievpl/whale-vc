# RVC Mobile.html → Compose 原生 1:1 复刻规范

源文件：`/workspace/inbox/RVC Mobile.html`（49,325 B / 384 行）

## 不可妥协的容器规范

- Dark frost 默认 token：`bg #0A0A0C`、`s1 #121215`、`s2 #1A1A1F`、`ink #F4F4F6`、`ink2 #9A9AA5`、`ink3 #62626D`、`acc #FF5A3C`、`ok #3DDC84`。
- 单 app canvas；页面内边距为 `top=6px, horizontal=16px, bottom=100px`。
- 底栏固定 `66px`，五等分，选中 pill `56×30px`，顶部 `8px`，随 tab 以 20% 宽度移动。
- 每页切换：目标页从水平 `±22px` 进入，`500ms cubic(.2,.8,.2,1)`；opacity `250ms`。
- 页面进入内容 stagger：`rise` = `550ms cubic(.2,.8,.2,1)`，从 `translateY(10px)` + 0 opacity 起，子元素 45ms 递增。
- frost：普通 pn/chip/btn 是 s1 46% alpha，hero 36%，tabs bg 50%；亮边相当于 white/ink 12%，顶部高光 white 14%。

## 页面与真实接入

### 1. 总线
- header：`总线` 30px/600 + `Root · <rootType>` chip。
- hero：角色、原始输入/输出真实 RMS 波形、dB、启停（`setHalActive`）。
- flow：采集/机架/变声/注入，状态来自 `halActive`、`rackEnabled`、`injectRunning`、`injectTargets`。
- 2×2 stat：`halActive`、`injectRunning`、`engineStats`、`injectStats`。

### 2. 模型
- 横向轮播：真实 `roles`；选中只预览，点击主按钮才 `setCurrentRole`。
- dots：依据 scroll 中心的当前卡；使用中 badge 同 `currentRoleId`。
- params：`debugKey/debugRms/debugIdx/debugProt` 和对应 `setDebug*`。
- 头像：`RoleAvatar.find(role.dir)`，找不到才用原型的 generated number/avatar。

### 3. 机架
- 总开关 `rackEnabled`。
- pills：`highpassOn/gateOn/eqOn/compOn`。
- 模块展开：高通、噪声门、EQ、压缩器；所有原型滑块必须有真实 StateFlow/写回。

### 4. 声卡
- tags：每个 `VirtualMicEngine.Target` 对应真实 `injectTargets`，切换为 `setInjectTargets`。
- 主开关：`setInjectRunning`；建立中由 `injectOpening`。
- 策略/root/目标数：真实 `injectRunning/rootType/injectTargets`。
- selftest：真实 `selfTestInject`，不得用 setTimeout 模拟。

### 5. 设置
- latency：真实 `latencyMs`；未测量时明确显示“未测量”，不能伪造 1.3。
- 三段分解：常量（块长 0.64、步进 0.54）+ `AppAudioPreview.lastBlockMs`。
- 深浅色、材质、减弱动效：必须有 SharedPreferences + UI 真实生效。
- SoC/root/version：真实 `soc/rootType/packageInfo`。

## 验收

1. 所有页面可进入、返回、切换，无崩溃。
2. 每个原型交互均有对应真操作，演示项明确标示或隐藏。
3. 截图逐页与 HTML 原型结构/尺寸比对。
4. `tools/gate.py --fast` + `assembleDebug --offline` 通过。
5. 用户真机安装后依次点击：五 tab、模型滑块、机架所有展开、声卡 tags+开关+自检、设置全部交互；任何 crash 均阻断交付。
