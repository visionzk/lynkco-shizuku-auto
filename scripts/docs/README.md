# 维护使用手册

正文在 [docs/guide](../../docs/guide/Home.md)。README 提供选型和下载入口。Wiki 和 PDF 均由同一批 Markdown 生成。新建章节时把文件名加入 `handbook.py` 的 `SECTIONS`，并检查 `BOOKS` 的收录范围。

## 本地构建

在仓库根目录执行。以下命令在 Windows、Python 3.14 和本地 Chrome 下核验。需要能显示中文的字体，排版使用微软雅黑或 Noto Sans SC。

```powershell
python3.14 -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r scripts/docs/requirements.txt
.\.venv\Scripts\python.exe scripts/docs/handbook.py check
.\.venv\Scripts\python.exe scripts/docs/handbook.py all --browser "C:\Program Files\Google\Chrome\Application\chrome.exe"
```

已有项目虚拟环境可使用独立环境安装文档依赖。`--browser` 接受 Chrome 或 Chromium 的可执行文件路径，也可通过 `CHROME_PATH` 指定。

| 操作 | 结果 |
| --- | --- |
| `check` | 检查指南、入口页面的本地引用和大小写，比较四端清单里的版本、SHA-256 |
| `wiki` | 生成 `build/handbook/wiki/` 和 `build/handbook/wiki.zip`，包含首页、侧栏、页脚以及指南 |
| `pdf` | 生成 [三份 PDF](../../docs/pdf)，检查正文是否溢出、页数和空白页 |
| `all` | 构建 PDF、检查引用、导出 Wiki |

## 发布前复核

- 外链、安装包、镜像、真机和部署步骤需要另行核验。维护者使用反馈、模拟测试和发布文件验证分开记录在[核验页](../../docs/guide/Verification.md)。更新端版本时同步检查各端下载、兼容性说明及截图。
- 预览每页 PDF，检查命令能按原行复制、目录链接正确，截图不含账号、密钥、二维码或车辆资料。
- 工具只在本机生成文件。首次启用 Wiki 时先按 [GitHub 的 Wiki 说明](https://docs.github.com/en/communities/documenting-your-project-with-wikis/adding-or-editing-wiki-pages)创建首页，之后将导出的 Markdown 与 Wiki 仓库逐页比较，保留其他编辑者的内容。图片引用主仓库，先确保源文件已经发布。
