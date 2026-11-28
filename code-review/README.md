# Open Code Review（随仓库分发的副本）

来源：https://github.com/alibaba/open-code-review  
许可证：Apache-2.0（见 `LICENSE`）

本仓库的分发内容不依赖本机绝对路径，可直接上传到云端供同事使用。Skill 按通用约定放在仓库根目录的 `.agents/skills/`。

```text
.agents/skills/
├─ open-code-review/           # native mode
│  ├─ SKILL.md
│  └─ scripts/review_pr.py
└─ open-code-review-delegate/  # delegation mode
   └─ SKILL.md

code-review/
├─ README.md
├─ LICENSE
└─ install.ps1
```

## 前提条件

- Git >= 2.41
- Node.js / npm（用于安装 `ocr` CLI）
- 支持 Agent Skills 的编码 Agent

`ocr` CLI 不随本目录打包（体积大且跨平台），由每位同事按下面步骤安装。

## 给同事的安装步骤

1. 安装 `ocr` CLI（两种模式都需要）：

```powershell
npm install -g @alibaba-group/open-code-review
```

2. 安装 skill。CodeBuddy 用户在本仓库根目录运行：

```powershell
.\code-review\install.ps1
```

脚本只把 `.agents/skills/` 下的两个 skill 复制到 `~/.codebuddy/skills/`，不修改全局环境变量。其它 Agent 请按各自文档识别仓库根目录的 `.agents/skills/`。

3. 选择模式：

- **没有单独的 OCR API Key**：用 `open-code-review-delegate`。OCR 只负责选文件和解析规则，实际审查由当前 Agent 的模型完成，不需要配置 OCR provider。
- **已有 OCR provider**：用 `open-code-review`。首次需要运行 `ocr config provider` 和 `ocr config model`。

## 使用示例

```powershell
# 在工作区审查当前改动（delegate 模式由当前 Agent 执行）
ocr delegate preview --format json

# native 模式审查当前工作区（需先配置 provider）
ocr review --audience agent -b "本次改动背景"
```

更多命令见各 skill 的 `SKILL.md`。

## 注意事项

- 审查会把代码差异发送给配置的 LLM，注意代码外发与 API 成本。
- 不要把 API Key 写进本目录或提交到仓库。
- 本目录是上游 Apache-2.0 项目的副本，修改后请保留许可证和来源说明。
