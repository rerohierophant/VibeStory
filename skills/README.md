# Skill 文件库

## 短剧创作方法

在分集对话里可以指定创作方法和修改范围，例如「用 `episode-hooks` 整理本集剧本，只改开场和集尾，保留现有真相」或「用 `suspense-storyboard` 规划本集分镜，保留现有五镜，让观众和主角同时看到关键线索」。子 Agent 在创作任务中配合 `script` 或 `storyboard` 使用这些方法，按角色提交草稿。

| 方法 | 适合的任务 | 可用角色 |
| --- | --- | --- |
| [悬疑单集写法](suspense-script/SKILL.md) | 从核心疑问、人物选择和证据组织一集 | 主 Agent、剧本 |
| [开场与集尾钩子](episode-hooks/SKILL.md) | 改开场抓点、场尾转折或集尾断点 | 主 Agent、剧本 |
| [伏笔、误导与回收](clue-payoff/SKILL.md) | 补伏笔、检查反转依据和跨集线索 | 主 Agent、剧本 |
| [场景冲突与转折](scene-conflict/SKILL.md) | 把对峙、盘问或谈判写出局势变化 | 主 Agent、剧本 |
| [对白与潜台词](dialogue-subtext/SKILL.md) | 改信息堆积、台词过直和人物同声 | 主 Agent、剧本 |
| [悬疑分镜中的信息揭示](suspense-storyboard/SKILL.md) | 规划观众何时看见线索、人物如何反应 | 分镜 |

## 文件格式与加载

目录是唯一可编辑来源，不需要在 Java 中注册。每个 Skill 使用 `<name>/SKILL.md`：

```markdown
---
name: episode-continuity
description: 核对已读取剧本中的集间时间顺序和人物知情范围
roles: [SCRIPT]
---

在已提供的上集结尾和本集开头核对时间、地点和角色分别知道的信息。
发现衔接缺口时，优先补足本集需要的动作或一句对白，保持后续剧情成立。
```

name 与目录名一致，使用小写字母、数字与连字符，最长 64 字符。roles 为 MAIN、SCRIPT、STORYBOARD 的非空子集。
description 最多 300 字符，SKILL.md 为 UTF-8，最多 64 KiB。正文非空。当前运行器只加载该文件，不执行目录里的脚本。

仓库根的内置目录由本机维护者编辑。个人 Skill 位于 `users/<用户 ID>/<name>/SKILL.md`，可新增，也可覆盖同名内置版本。
个人目录不提交 Git。主 Agent 的 Skill 编辑工具与 `/api/skills` 接口读写这一份文件，修改内置项时产生个人覆盖。
人也可以直接用编辑器、脚本新增或修改相应文件；下一次目录扫描即可发现，不需要重启或重新编译。

`SKILLS_ROOT` 指定根目录，默认仓库 `./skills`。API 与 Worker 使用同一绝对路径；从其他目录运行 jar 时须显式配置。
每次运行保存可见文件的正文、元数据与哈希快照，后续编辑只影响新运行。工具权限与输出校验仍由后端控制。

程序接口：GET `/api/skills` 列表；GET `/api/skills/{name}` 读取；PUT 同一路径保存 `{document, expectedVersion}`。
新建使用空 expectedVersion，修改使用读取到的版本。相同正文重复保存可重放；版本变化且正文不同时返回 409。
