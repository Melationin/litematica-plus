# Litematica Plus

Minecraft 26.2 客户端扩展。使用 Java 25、Fabric Loader 0.19.5、MaLiLib 0.29.7 和原版 Litematica 0.28.9 测试。构建时使用的原版来自 sakura-ryoko/litematica 的 e3bedbe，沿用原项目 LGPL 许可，见 LICENSE.txt。

把这两个依赖和 build/libs 中的Litematica Plus 放进 mods。请移走以前的 mesh 分支 JAR，避免两个 Litematica 同时加载。QuickShulker Multi 只在需要快捷潜影盒补货时选装，服务器也要支持该协议。

从 M 主菜单「配置菜单」旁的「Litematica Plus」或 MaLiLib 配置列表进入。设置保存在 config/litematica_plus.json。

* 替换投影世界管理默认开启。重启后切换。开启时使用流式读取、按原理图分区的持久网格、异步比对和投影渲染后端。关闭时保留原版世界、渲染器和加载流程。
* 在「打印」标签页调整打印设置和快捷键。投影打印默认关闭。可以在游戏内切换，也可以自行绑定快捷键。默认仅打印选中的投影。关闭世界替换后打印机会从原版投影放置列表取得数据。两种模式共用方块容器读取和精准放置辅助方法。
* 加载原理图界面的左侧可切换缩略图网格和普通列表。两种视图共用后台目录索引。搜索按不含扩展名的名称匹配，忽略大小写，多个关键词用 | 分隔，命中任意一个即显示。空搜索只列当前目录，搜索时包括子目录。文件变化由 WatchService 监听，不支持监听时每 15 秒在后台重建。Litematica Plus 配置中的「缩略图列数」默认为 0 自动适配，可指定 1～32 列，过窄的窗口会限制实际列数。右侧保持原版信息面板。两种视图都在后台读取元数据，按路径、大小、创建和修改时间缓存。内存缓存最多 512 项，内嵌图片预算 16 MiB。
* 左侧 .litematic 缩略图用 DDA 对每像素采样 16 次，使用 Minecraft 内置资源中的模型和 PNG，忽略当前资源包。方块按立方体近似，使用代表性朝向、固定植被染色和动画首帧。缩略图按文件 SHA-256 存在游戏目录 .cache/litematica_plus/thumbnails/vanilla-26.2-v6-16spp。界面顶部可清理缓存。
* 「右栏交互预览」默认开启，正方形窗口固定以 1080×1080 渲染。左键拖动旋转，滚轮以指针为中心缩放 1～64 倍，右键同时复位视角与缩放。移动时每像素采样 1 次，静止时从 1、2、4、8 逐步累积到 16 次，转动后重新累积。关闭该项可恢复内嵌图片。
* 右栏优先使用独立 Vulkan 计算队列，CPU 负责解压和整理场景。GPU 在显存中累积颜色和覆盖率，右栏按显示阶段回读。左栏缩略图固定使用共享的四线程 CPU 工作池。单场景数据上限（另计渲染缓冲） 512 MiB，总预算 640 MiB，超限或不支持 Vulkan 时使用 CPU。大文件首次预览需要额外准备时间。此选项不改变世界渲染后端。
* 「自研预览解码器」默认关闭，开启后按压缩比与大小选择 Java 解码器。
* 不包含材料磁贴、外部缩略图渲染库或服务端组件。

## 构建和测试

在本目录执行命令。libs/litematica-fabric-26.2-0.28.9.jar 为编译和启动依赖。请先从 [Litematica 源码](https://github.com/sakura-ryoko/litematica/tree/e3bedbe) 构建对应版本，放到上述路径。

- gradlew.bat build
- gradlew.bat runClient
- gradlew.bat -Psmoke=world smokeClient
- gradlew.bat -Psmoke=original smokeClient
- gradlew.bat -Psmoke=browserWorld smokeClient
- gradlew.bat -Psmoke=browser smokeClient
- gradlew.bat -Psmoke=browserSearch smokeClient
- gradlew.bat -Psmoke=searchBench smokeClient

虚空预览测试需要先把原理图复制到 `build/client-voidTest/schematics/preview.litematic`，再运行 `gradlew.bat -Psmoke=voidTest smokeClient`。

两组独立客户端测试在 build 下生成测试世界，检查世界开关、配置项和生存模式打印。各使用 18 种材料，2304 个目标方块，模拟 0、150、300 毫秒往返延迟，在服务端验证最终状态。

## 维护

src/main/java/plus 下是初始化、配置和 Mixin。fi/dy/masa/litematica 下包括新增类和用于编译差异的源文件。buildPatches 对照原版 JAR 按方法比较，只输出新增字段和有变化的方法，jar 任务排除原版同名类。Mixin 插件按启动配置在目标类加载时合并差异。请勿直接将编译目录作为模组使用。更换 Litematica 版本时需重新检查目标类、方法描述符及嵌套类，并重新执行两种模式的测试。
