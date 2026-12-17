<div align="center">
  <img src="docs/ic_launcher.svg" width="120" alt="OtypeO app icon" />
  <h1>OtypeO</h1>
  <hr />
  <p><strong>在 Android 上打字，用手柄和圆环一样顺手。</strong></p>
  <p>一个手柄友好的环形输入法：左摇杆转圈选字母，右摇杆选候选，按下确认；也适合智能手表和手环。</p>
  <p>
    <img alt="platform" src="https://img.shields.io/badge/platform-Android%209%2B-3DDC84?style=flat-square" />
    <img alt="release" src="https://img.shields.io/badge/release-v0.1.0-F97316?style=flat-square" />
    <img alt="input" src="https://img.shields.io/badge/input-gamepad%20%2B%20touch-2563EB?style=flat-square" />
    <img alt="license" src="https://img.shields.io/badge/license-Proprietary-DC2626?style=flat-square" />
  </p>
</div>

点开任意输入框时，会在光标周围弹出一个圆环键盘：外环是 30 个按键（`a`–`z`、`!#`、`Aa`、`123`、`⚙`），左摇杆转动选择、按下左摇杆（L3）或 A 确认；中文拼音模式下确认字母后，内环弹出候选字，右摇杆转动选择、按下右摇杆（R3）上屏。也可以直接在环上触摸滑动（类似老式转盘电话），抬手确认。除了手机和手柄，这套环形布局也适合用在**智能穿戴设备**上，例如智能手表和智能手环：圆环贴合小屏，单指沿环滑动即可完成字母与候选输入。

| 普通模式字母环 | 大字模式（老花眼更友好） |
| --- | --- |
| ![ring](docs/screenshot-ring.png) | ![large-text](docs/screenshot-large-text.png) |
| 白底上的黄色描边标签 | 符号环（分页大泡泡，不再缩成小点） |
| ![white](docs/screenshot-white.png) | ![symbols](docs/screenshot-symbols.png) |

| 中文候选内环 | 设置菜单 |
| --- | --- |
| ![candidates](docs/screenshot-candidates.png) | ![menu](docs/screenshot-menu.png) |

## 特性

- **外环 30 键**：26 个字母 + `!#`（符号页）、`Aa`（Shift）、`123`（数字页）、`⚙`（设置菜单）。
- **适合智能穿戴设备**：环形键盘天然适配智能手表、智能手环等小屏触控设备，圆环布局能充分利用小屏空间；单指沿环滑动选择字母、抬手确认，候选字同样在内环滑动选择并抬手提交。
- **中文拼音输入**：内置离线词典（264,893 条，含单字与 1–4 字词组），两遍查询（完整拼音优先、前缀补全其次），按词去重；每次最多取 120 个候选，内环每页显示 12 个，超过 12 个时自动分页（中心显示 `2/10 页`）。
- **光标跟随**：通过 `CursorAnchorInfo` 读取光标位置（取光标标记竖直中点），圆心放在**最后一个字之后约两个字宽**的位置（光标横坐标 + 2 × 字宽；优先取编辑框上报的合成字符宽度，否则由光标标记高度估算单字宽 ≈ 高度 × 0.75），避免圆环压住刚输入的文字；环形悬浮窗随之移动并在屏幕边缘自动钳制。
- **不挤压、不遮挡下层 App**：环形键盘画在一个可获焦的 `TYPE_APPLICATION_OVERLAY` 悬浮窗中，框架 IME 窗口保持 1×1 不可见；App 布局完全不受 IME insets 影响。
- **紧凑窗口式环形气泡（扇开式转盘）**：外环轨道半径取屏幕短边的 22%（1080 宽屏约 238px，最大 88dp）。字母环把选中项及左右各 1 个邻居在线圈上「扇开」到 0° / ±21°，腾出的空间让**选中字母和左右紧邻两个字母同为大号气泡**（直径约 90px，三者恰好相切），±2 位置是同轨道的 66% 中号气泡（约 60px）；其余 25 个隐藏槽位显示为半透明黄色标签（字母/功能键，约 13dp 加粗、90% 不透明度，带深色细描边以便在浅色/白色背景上也清晰可读，不添加灰色底衬或光晕），紧凑排满剩下的弧段（点距约 11.1°）；其中 `123`、`Aa`、`!#` 等多字符功能键会自动缩小字号避免与相邻标签重叠。摇杆角度与触摸滑动都按扇开后的实际视觉位置映射到槽位。符号/数字/菜单页不折叠成小点，而是每页只放少量按键、全部用大号气泡显示（远处气泡最小也保留约 78% 尺寸）：符号页分 3 页（每页 9/9/8 个符号 + `⌫` `␣` `⏎` `abc` `更多`，共 13–14 个气泡），数字页分 2 页（每页 10 个数字符号 + 同样的功能键和 `更多`，共 14–15 个气泡），菜单页 9 项也保持大号气泡，避免 20 多个按键挤在一起看不清；中文候选内环仍显示全部渐缩气泡。切换时大泡平滑滑到新位置（170ms）。
- **大字模式（老花眼更友好）**：设置里的「大字模式」开关或菜单里的 `大字开/大字关` 可开启，外环半径放大到 1.14 倍（1080 宽屏约 271px），隐藏标签字号与粗细进一步提高，中心预览与候选字同步放大，并持久化到 `otypeo_prefs`；悬浮窗尺寸随之更新以容纳更大的环。
- **内环半透明预览气泡**：未输入拼音时，内环显示当前选中项的放大半透明「幻影气泡」（`a`–`z` / 功能键 / 符号），不透明度在设置菜单 `变淡` / `变浓` 中调（10%–90%，默认 35%），并持久化到 `otypeo_prefs`。
- **触摸转盘交互**：在环上按下只移动高亮、不确认；手指沿圆周滑动时选中槽位逐格跟随（老式转盘电话手感），**松手（ACTION_UP）才确认**选中项；内环候选同样支持滑动选字、松手/抬手提交。按下后不松即取消不提交。**抬手落点必须在气泡上**：松手时按当前绘制的气泡做圆形命中测试（字母环的三个大泡与 ±2 中泡、内环候选泡），指在气泡外（滑到环外、圈边、内圈空隙等）松手不选中任何项；若落点在气泡上则直接选中该气泡对应槽位。触摸滑动字母时，中心圆预览气泡同步显示当前转到的字母，并在字母下方画一条下划线（已有拼音候选时也优先显示当前字母预览与下划线）；松手后（无论确认还是取消）下划线立即消失。**中间圆四向气泡菜单**：在字母页按住中间圆，会在上/下/左/右弹出四个气泡（上=上一页候选、下=下一页候选、左=删除、右=空格），手指滑到某个气泡上再松手才执行该操作；不可用的气泡会变暗（无多页时上下变暗，中心圆有拼音字母时右侧空格变暗），滑到气泡外松手不做任何操作。**长按中间圆收起键盘**：按住中间圆不动时，中心圆外侧会出现一圈满圈的圆形进度条，随后倒着走（固定 12 点起点，末端逆时针收回，环逐渐变短），时长固定为 3 秒，走完（环消失）即隐藏键盘并收起悬浮窗；若在超时前滑到任一气泡或滑出中心圆，则取消长按，进度条立即消失。
- **手感细节**：选中项放大 + 回弹动画、确认触觉反馈（`CLOCK_TICK`）、摇杆死区与按角度滞回。背景完全透明，不绘制灰色光晕/底衬或外环轨道线，浅色 App 上也不会出现灰圈。

## 手柄操作

| 输入 | 动作 |
| --- | --- |
| 左摇杆（X/Y 轴，按角度） | 外环选择字母 / 功能键（绝对方向定位） |
| 十字键 / 方向键 | 外环逐格旋转（±1） |
| L1 / R1 | 显示候选时：上一页 / 下一页候选；未显示候选时：外环逐格旋转（±1） |
| 按下左摇杆（L3） / A / 十字键中心 / Enter | 确认外环当前项 |
| 右摇杆（Z/RZ 轴，回退 RX/RY） | 内环候选字选择（绝对方向定位，仅在当前页内） |
| 按下右摇杆（R3） / Tab | 确认内环当前候选（上屏） |
| PageUp / PageDown | 内环逐格旋转（±1）；走到当前页末尾再继续会滚到上一页 / 下一页 |
| 点击 / 按住中间圆（触摸） | 上下左右弹出四个花瓣气泡并高亮滑动到的那个：上=上一页候选，下=下一页候选，左=删除（有拼音时删最后一个字母，无拼音时删输入框字符），右=空格（仅中心圆无拼音字母时可用，否则变暗无效）；在气泡上松手才执行，滑到别处松手取消 |
| B / Del | 退格（有拼音缓冲时删缓冲，否则删文本） |
| X | 空格（候选环打开时确认当前候选） |
| Y | 回车 / 发送（按输入框 `imeOptions` 走编辑器动作） |
| 最长按键 A / B / Y | 返回键（在悬浮窗上）触发隐藏键盘 |
| 在环上触摸滑动 / 松手 | 滑动像转盘电话一样旋转选中槽位，抬手才确认（外环/内环按落点半径区分）；手指在气泡外抬起不选中；手势被取消时不提交 |

> 悬浮窗只接受环形窗口范围内的触摸；其余区域触摸会落到下层 App 并自动收起环形键盘。按 Home、进入最近任务、锁屏或切换离开输入界面时也会自动收起，不再继续占用焦点。

## 设置菜单（外环 `⚙`）

- `中/英`：切换中文拼音 / 英文直出
- `灵敏-` / `灵敏+`：摇杆死区灵敏度 1–3（默认 2）
- `变淡` / `变浓`：内环半透明预览气泡的不透明度 10%–90%，步进 10%（默认 35%）
- `震动开/关`：触觉反馈开关
- `大字开/大字关`：切换大字模式（老花眼更友好），同步放大外环、隐藏标签、中心预览与候选字
- `隐藏`：收起环形键盘
- `返回`：回到字母环
（菜单页 9 项全部显示为渐缩气泡，不折叠成点。）

设置保存在 `otypeo_prefs`，与主界面「中文拼音模式」「大字模式（老花眼更友好）」开关实时同步。

## 权限与使用

1. 安装 Debug APK（`app/build/outputs/apk/debug/app-debug.apk`）。
2. 打开 OtypeO App，依次完成：
   - ① 在系统设置中启用 OtypeO 输入法
   - ② 设为当前输入法
   - ③ 授予「显示在其他应用的上层」（悬浮窗）权限
3. 在任意输入框点一下，光环出现在光标周围，即可用手柄输入。

> MIUI 等系统在 APK 覆盖安装或强杀进程后可能把默认输入法重置回系统输入法，重新执行第 ② 步即可。

命令行验证步骤（可选）：

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell ime enable com.otypeo.ime/.OtypeoImeService
adb shell ime set com.otypeo.ime/.OtypeoImeService
```

## 架构说明

```
MainActivity (设置向导 + 测试框)
      │  SharedPreferences: otypeo_prefs
      ▼
OtypeoImeService (IME，1×1 不可见窗口，持有 InputConnection / EditorInfo)
      │  回调命令: Command.Commit / DeleteBackward / Enter / Hide
      ▼
RingKeyboardView (自绘环形键盘 + 摇杆/按键/触摸处理)
      │  状态
      ▼
RingController (纯 Kotlin 状态机: 页面、拼音缓冲、候选、设置)
      ├── ChineseEngine (读取 assets/dict.txt，两遍查询)
      ├── GamepadKeyMapper / RingMath (纯函数，可单测)
      └── RingKeyboardView 作为 TYPE_APPLICATION_OVERLAY 悬浮窗显示
```

关键点：悬浮窗设置了 `FLAG_NOT_TOUCH_MODAL | FLAG_WATCH_OUTSIDE_TOUCH | FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS | FLAG_ALT_FOCUSABLE_IM`。

- 窗口可获焦 → 手柄的按键以及**摇杆 Axis 的 MotionEvent** 都会派发到环上；
- `FLAG_ALT_FOCUSABLE_IM` 让 `WindowManager.LayoutParams.mayUseInputMethod(flags)` 返回 `false`，悬浮窗的 `ViewRootImpl` 获焦时**不会**向 IMMS 上报 `WINDOW_FOCUS_GAIN`，因此 IMMS 仍把下层 App 当作当前编辑器：输入会话（`InputConnection`）保持有效，IME 窗口保持隐藏状态，App 也不会被 IME insets 压缩尺寸；
- 悬浮窗本身只有环形包围盒大小（普通模式约 662px 方块、大字模式约 729px 方块），位于光标附近；其余区域触摸穿透到 App（对 Android 12+ 未受信悬浮窗的触摸限制仅影响窗口外穿透触摸，手柄操作不受影响）。`FLAG_WATCH_OUTSIDE_TOUCH` 让窗口收到外部触摸通知并自动收起环形键盘；同时监听 `ACTION_CLOSE_SYSTEM_DIALOGS`（Home / 最近任务等）与 `ACTION_SCREEN_OFF`（息屏/锁屏），在输入焦点离开时隐藏悬浮窗并结束输入视图。

若用户尚未授予悬浮窗权限，服务会退化为把环形直接画在全屏透明 IME 窗口内（此时摇杆 MotionEvent 可能收不到，仅键盘事件可用），并在主界面提示授权。

## 构建与测试

环境：Windows + PowerShell 7，JDK 17+，Android SDK（compileSdk 36 / build-tools 36.0.0），Gradle Wrapper 9.6.0，AGP 9.5.0（内置 Kotlin）。

```powershell
# 单元测试（24 项）+ 构建 Debug APK
.\gradlew.bat testDebugUnitTest assembleDebug --console=plain
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

## 离线词典

`app/src/main/assets/dict.txt` 每行格式 `拼音\t词频\t词语`，按词频降序。由 `tools/build_dict.py` 生成，数据来源（均为 MIT 许可）：

- [mozillazg/pinyin-data](https://github.com/mozillazg/pinyin-data)（单字读音）
- [mozillazg/phrase-pinyin-data](https://github.com/mozillazg/phrase-pinyin-data)（词组读音）
- [fxsjy/jieba](https://github.com/fxsjy/jieba)（主词表与词频 `dict.txt`）
- [pwxcoo/chinese-xinhua](https://github.com/pwxcoo/chinese-xinhua)（`ci.json` 补充词语）
- [thunlp/THUOCL](https://github.com/thunlp/THUOCL)（领域词表与 DF 词频加权）

重新生成：

```powershell
# raw 目录放入解压后的上游仓库或对应数据文件
python tools\build_dict.py <raw_dir> app\src\main\assets\dict.txt
```

脚本会自动识别常见的上游目录结构：`pinyin-data`、`phrase-pinyin-data`、`jieba`、`chinese-xinhua`、`THUOCL`。

内置词典的第三方数据许可与署名详见 [NOTICE.md](NOTICE.md)。

## 许可

本项目为专有软件：**未经著作权人书面许可，禁止商用和二次分发**（包括再发布、再许可、上传至其他平台，或随商业产品分发）。仅允许个人在非商业、非分发场景下查看、学习并在本地运行/编译。完整条款见 [LICENSE](LICENSE)。

## 项目结构

```
app/src/main/java/com/otypeo/ime/
  MainActivity.kt        设置向导、状态检查、测试输入框
  OtypeoImeService.kt    IME 服务：窗口/悬浮窗、光标锚定、命令执行、设置与词典加载
  RingKeyboardView.kt    环形键盘自绘与输入事件处理
  RingController.kt      纯 Kotlin 状态机（页面、拼音缓冲、候选、命令）
  ChineseEngine.kt       拼音词典加载与候选查询
  GamepadInput.kt        手柄键码映射
  RingMath.kt            角度→槽位映射（含滞回）
  Prefs.kt               SharedPreferences 常量
app/src/main/assets/dict.txt   离线词典（5.3 MiB）
app/src/test/java/...          单元测试（RingController、GamepadKeyMapper 等）
tools/build_dict.py            词典生成脚本
docs/                          真机截图
```

## 已知限制 / 后续可做

- 每次 `adb install -r` 或强杀进程后部分系统（如 MIUI）会重置默认输入法，需要重新设为当前输入法。
- 悬浮窗获得焦点时会覆盖在普通 App 窗口之上，因此通过外部触摸、Home/最近任务广播与息屏广播来识别焦点离开并自动收起；若个别 ROM 对同名广播有差异，可能仍需重新点击输入框唤起。
- 悬浮窗与 IME 的这套组合依赖 Android 对悬浮窗焦点与 `mayUseInputMethod` 的行为，在个别定制 ROM 上可能需要适配。
- 暂未提供英文联想、表情面板与长按连续删除。
- 未在电梯/游戏内自定义渲染输入框（无 `CursorAnchorInfo`）环境做专门适配，此时环回退到屏幕中下部默认位置。