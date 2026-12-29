"""Check the handbook and build Wiki Markdown and printable manuals from docs/guide."""

import argparse
import base64
import json
import mimetypes
import os
import re
import shutil
from html import escape
from pathlib import Path
from urllib.parse import quote, unquote, urlsplit
from zipfile import ZIP_DEFLATED, ZipFile

from bs4 import BeautifulSoup
from markdown_it import MarkdownIt

ROOT = Path(__file__).resolve().parents[2]
GUIDE = ROOT / "docs/guide"
PDF = ROOT / "docs/pdf"
BUILD = ROOT / "build/handbook"
REPO = "https://github.com/zimiaonei/lynkco-shizuku-auto"
RAW = "https://raw.githubusercontent.com/zimiaonei/lynkco-shizuku-auto/master"
WIKI = REPO + "/wiki"
MARKDOWN = MarkdownIt("commonmark", {"html": True}).enable("table")

SECTIONS = {
    "开始使用": ["Home", "QuickStart", "Downloads"],
    "Android": ["Android", "Tasks", "Vehicle"],
    "iPhone": ["iPhone", "Shortcuts", "Modules"],
    "电脑与服务器": ["Windows", "Server", "Source", "Remote", "HTTPS", "Admin", "Dashboard", "Maintenance"],
    "排查与技术说明": ["Python", "Architecture", "Troubleshooting", "Verification"],
}
PAGES = [p for pages in SECTIONS.values() for p in pages]
BOOKS = {
    "quick-start": (
        "快速入门", "选好运行端，完成第一次检查，再开启定时。",
        "QuickStart Android iPhone Shortcuts Dashboard Troubleshooting".split(),
    ),
    "user-guide": (
        "多端使用手册", "从安装、每日任务到车联通知，按设备查找操作步骤。",
        [p for p in PAGES if p not in ("Home", "Server", "Source", "Remote", "HTTPS", "Maintenance")],
    ),
    "server-guide": (
        "部署与运维", "在自己的主机上安装轻云签，验证服务并保留恢复路径。",
        "Server Source Remote HTTPS Admin Dashboard Maintenance Windows Vehicle Architecture Troubleshooting Downloads Verification".split(),
    ),
}


def read(path):
    return path.read_text(encoding="utf-8")


def title(name):
    return read(GUIDE / (name + ".md")).splitlines()[0].removeprefix("# ")


def render(source):
    return BeautifulSoup(MARKDOWN.render(source), "html.parser")


def references(html):
    for tag in html.select("a[href], img[src]"):
        key = "src" if tag.name == "img" else "href"
        yield tag, key, tag[key]


def target(path, ref):
    url = urlsplit(ref)
    if url.scheme in ("https", "http") or not url.path:
        return None
    if url.scheme or url.netloc or url.query or url.fragment:
        raise ValueError(f"Unsupported local link in {path.name}: {ref}")
    dest = (path.parent / unquote(url.path)).resolve()
    dest.relative_to(ROOT)
    return dest


def permalink(dest, image=False):
    name = quote(dest.relative_to(ROOT).as_posix())
    if image:
        return RAW + "/" + name
    return REPO + ("/tree/master/" if dest.is_dir() else "/blob/master/") + name


def check():
    if {p.stem for p in GUIDE.glob("*.md")} != set(PAGES):
        raise ValueError("Guide files and navigation are out of sync")
    sources = [ROOT / p for p in ("README.md", "docs/TERMS.md", "ios/README.md", "docs/SERVER_DEPLOY.md")]
    sources += [GUIDE / (p + ".md") for p in PAGES]
    count = 0
    for path in sources:
        doc = render(read(path))
        if path.parent == GUIDE and len(doc.find_all("h1")) != 1:
            raise ValueError(f"Expected one title in {path.name}")
        for _, _, ref in references(doc):
            count += 1
            dest = target(path, ref)
            if dest is None:
                continue
            current = ROOT
            for part in dest.relative_to(ROOT).parts:
                if part not in {item.name for item in current.iterdir()}:
                    raise ValueError(f"{path.name}: missing or mismatched case: {ref}")
                current /= part
    downloads = read(GUIDE / "Downloads.md")
    for folder in ("android", "ios/dist", "deploy/windows", "server"):
        meta = json.loads(read(ROOT / folder / "update-manifest.json"))
        version = meta.get("versionName") or meta["version"]
        if meta["sha256"].lower() not in downloads or version not in downloads:
            raise ValueError(f"Release digest or version mismatch: {folder}")
    print(f"{len(sources)} Markdown files, {count} references, 4 release manifests checked")


def wiki():
    out = BUILD / "wiki"
    out.mkdir(parents=True, exist_ok=True)
    pages = {}
    toc = []
    for group, names in SECTIONS.items():
        toc.append(f"**{group}**\n")
        for name in names:
            path = GUIDE / (name + ".md")
            source = read(path)
            for _, key, ref in references(render(source)):
                dest = target(path, ref)
                if dest is None:
                    continue
                if dest.parent == GUIDE and dest.suffix == ".md":
                    url = WIKI + "/" + dest.stem
                else:
                    url = permalink(dest, image=(key == "src"))
                source = source.replace("](" + ref + ")", "](" + url + ")")
                source = source.replace(f'{key}="{ref}"', f'{key}="{url}"')
            pages[path.name] = source
            toc.append(f"- [{title(name)}]({WIKI}/{name})")
        toc.append("")
    pages["_Sidebar.md"] = "\n".join(toc)
    pages["_Footer.md"] = f"[手册首页]({WIKI}/Home) · [源代码]({REPO}) · [版本下载]({REPO}/releases) · [反馈问题]({REPO}/issues)\n"
    with ZipFile(BUILD / "wiki.zip", "w", ZIP_DEFLATED) as archive:
        for filename, content in pages.items():
            for _, _, ref in references(render(content)):
                if not ref.startswith("https://"):
                    raise ValueError(f"Unresolved Wiki link in {filename}: {ref}")
                if ref.startswith(WIKI + "/") and ref.split("/")[-1] not in PAGES:
                    raise ValueError(f"Unknown Wiki page in {filename}: {ref}")
            (out / filename).write_bytes(content.encode("utf-8"))
            archive.writestr(filename, content)
    print(f"Wiki export: {len(pages)} Markdown files at {out}")


def data_uri(path):
    kind = mimetypes.guess_type(path.name)[0]
    return "data:" + kind + ";base64," + base64.b64encode(path.read_bytes()).decode("ascii")


def article(name, chapters):
    path = GUIDE / (name + ".md")
    doc = render(read(path))
    for tag, key, ref in references(doc):
        dest = target(path, ref)
        if dest is None:
            continue
        if key == "src":
            tag[key] = data_uri(dest)
        elif dest.parent == GUIDE and dest.stem in chapters:
            tag[key] = "#" + dest.stem
        else:
            tag[key] = permalink(dest)
    if name == "Shortcuts":
        shot = doc.img.extract()
        doc.h2.insert_before(shot)
    if name == "Admin":
        shot = doc.find_all("img")[0].extract()
        doc.find_all("h2")[1].insert_before(shot)
    parts = [str(doc)]
    if name == "Server":
        first, second = parts[0].split("<h2>读懂返回值</h2>")
        parts = [first, "<h1>启动检查与管理入口</h1><h2>读懂返回值</h2>" + second]
    if name == "Source":
        first, second = parts[0].split("<h2>A　Docker 本地构建</h2>")
        parts = [first, "<h1>选择源码启动方式</h1><h2>A　Docker 本地构建</h2>" + second]
    if name == "Maintenance":
        first, second = parts[0].split("<h2>需要恢复时</h2>")
        parts = [first, "<h1>恢复到备份版本</h1>" + second]
    return parts


def book_html(slug):
    book, subtitle, chapters = BOOKS[slug]
    pages = []
    links = []
    date = re.search(r"\d{4}-\d{2}-\d{2}", read(GUIDE / "Verification.md")).group()
    logo = data_uri(ROOT / "server/static/favicon.svg")
    for name in chapters:
        for index, body in enumerate(article(name, chapters)):
            page_id = name if not index else name + str(index + 1)
            label = BeautifulSoup(body, "html.parser").h1.get_text()
            number = f"{len(pages) + 2:02d}"
            group = next(k for k, values in SECTIONS.items() if name in values)
            links.append(f'<a href="#{page_id}"><b>{number}</b><span>{escape(label)}</span></a>')
            pages.append(f"""
              <section class="sheet {name}" id="{page_id}">
                <header><img src="{logo}"><strong>轻云签</strong>　{book}<span>{group}</span></header>
                <article>{body}</article>
                <footer><a href="#cover">返回目录</a>　·　<a href="{REPO}">GitHub 项目</a>
                  <span>核验于 {date}　　<b>{number}</b></span></footer>
              </section>""")
    middle = (len(links) + 1) // 2
    return f"""<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8">
      <title>领克自动签到 · 轻云签 | {book}</title><style>{read(Path(__file__).with_suffix('.css'))}</style>
      </head><body class="{slug}"><section class="sheet" id="cover">
      <div class="banner">
        <div class="brand"><img src="{logo}">轻云签　<span>CloudCheck</span></div>
        <div class="kicker">领克自动签到</div><h1>{book}</h1>
        <p>{subtitle}</p>
      </div>
      <div class="contents"><h2>目录<span>点击章节跳转</span></h2>
      <nav><div>{''.join(links[:middle])}</div><div>{''.join(links[middle:])}</div></nav></div>
      <aside>仅供个人学习与自用。直连登录可能影响官方 App、数字钥匙和控车。<br>
      <a href="{REPO}/blob/master/docs/TERMS.md">使用须知</a>　·　<a href="{REPO}/blob/master/docs/guide/Verification.md">核验范围</a>　·　<a href="{REPO}/releases">各端下载</a></aside>
      <footer>领克自动签到 · 轻云签<span>核验于 {date}　　<b>01</b></span></footer>
      </section>{''.join(pages)}</body></html>""", len(pages) + 1


def pdf(browser_path):
    from playwright.sync_api import sync_playwright
    from pypdf import PdfReader

    PDF.mkdir(parents=True, exist_ok=True)
    BUILD.mkdir(parents=True, exist_ok=True)
    with sync_playwright() as api:
        chrome = api.chromium.launch(executable_path=browser_path)
        try:
            for slug in BOOKS:
                html, total = book_html(slug)
                page = chrome.new_page(viewport={"width": 800, "height": 1160})
                page.route("**/*", lambda route: route.abort())
                page.emulate_media(media="print")
                page.set_content(html, wait_until="load")
                layout = page.evaluate("""async () => {
                  await document.fonts.ready;
                  await Promise.all([...document.images].map(img => img.decode()));
                  const cover = document.querySelector('.contents');
                  if (cover.getBoundingClientRect().bottom > document.querySelector('aside').offsetTop - 8)
                    throw Error('Contents too tall');
                  return [...document.querySelectorAll('article')].map(el => {
                    const name = el.parentElement.id;
                    let size = 17;
                    for (; size >= 13; size -= .25) {
                      el.style.fontSize = size + 'px';
                      if (el.scrollHeight <= el.clientHeight && el.scrollWidth <= el.clientWidth) break;
                    }
                    if (size < 13) throw Error(name + ': content overflows the page');
                    return [name, size];
                  });
                }""")
                tmp = BUILD / (slug + ".pdf")
                page.pdf(path=tmp, format="A4", print_background=True, prefer_css_page_size=True,
                         display_header_footer=False, tagged=True, outline=True)
                page.close()
                doc = PdfReader(tmp)
                if len(doc.pages) != total or any(not p.extract_text().strip() for p in doc.pages):
                    raise ValueError(f"Missing or blank pages in {slug}")
                shutil.copyfile(tmp, PDF / tmp.name)
                print(f"{slug}: {total} pages, smallest body text {min(s for _, s in layout)}px")
        finally:
            chrome.close()


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("action", choices=("check", "wiki", "pdf", "all"), default="check", nargs="?")
    cli.add_argument("--browser", default=os.environ.get("CHROME_PATH"), help="Local Chrome/Chromium path")
    args = cli.parse_args()
    if args.action in ("pdf", "all"):
        pdf(args.browser)
    check()
    if args.action in ("wiki", "all"):
        wiki()


if __name__ == "__main__":
    main()
