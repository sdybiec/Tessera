#!/usr/bin/env python3
# SPDX-License-Identifier: EPL-2.0
"""Builds the Word and PDF editions of the Overview and User Guide from docs/user-guide.md.

    python3 tools/user-guide/build.py [--out target/user-guide]

It needs pandoc, Inkscape, LibreOffice (soffice) and Python's lxml, and the fonts Inter and Cascadia Mono for the
PDF (the Word file embeds them, from the template). The steps:

1. Render the guide's figures (docs/user-guide/figures/*.svg) to PNG with Inkscape.
2. Rewrite the Markdown for Word: absolute links (site pages to the docs site, repository files to GitHub at the
   release tag), PNG figures, the title and subtitle as metadata, headings one level up.
3. Convert it with pandoc, using Tessera_Document_Template.dotx as the reference document for styles, header,
   footer and page setup.
4. Map pandoc's styles onto the template's own (Guide Code, Guide Table, Guide Figure, Caption, List Bullet,
   Guide Check, Guide Inline Code), give tables the template's look, add the template's logo paragraph and its
   embedded fonts.
5. Convert the Word file to PDF with LibreOffice.

The outputs are named after the guide's revision, from its "Guide revision N;" line.
"""

from __future__ import annotations

import argparse
import copy
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

try:
    from lxml import etree
except ImportError:
    sys.exit("build.py needs lxml: pip install lxml (or apt install python3-lxml)")

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
GUIDE = REPO / "docs" / "user-guide.md"
FIGURES = REPO / "docs" / "user-guide" / "figures"
TEMPLATE = HERE / "Tessera_Document_Template.dotx"

SITE = "https://sdybiec.github.io/Tessera/"
GITHUB = "https://github.com/sdybiec/Tessera/"

W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
PKG_REL = "http://schemas.openxmlformats.org/package/2006/relationships"
DRAWING = "http://schemas.openxmlformats.org/drawingml/2006/main"
NS = {"w": W, "r": R}

ACCENT = "2A7A73"  # the template's Heading 1 colour, used for links
HEADER_FILL = "EEF1F1"
TABLE_PROPERTIES = (
    f'<w:tblPr xmlns:w="{W}"><w:tblW w:type="pct" w:w="5000"/><w:jc w:val="center"/>'
    '<w:tblLook w:firstColumn="1" w:firstRow="1" w:lastColumn="0" w:lastRow="0" w:noHBand="0" w:noVBand="1" '
    'w:val="04A0"/><w:tblBorders><w:top w:val="single" w:sz="4" w:color="DCE1E1"/>'
    '<w:left w:val="single" w:sz="4" w:color="DCE1E1"/><w:bottom w:val="single" w:sz="4" w:color="DCE1E1"/>'
    '<w:right w:val="single" w:sz="4" w:color="DCE1E1"/><w:insideH w:val="single" w:sz="4" w:color="DCE1E1"/>'
    '<w:insideV w:val="single" w:sz="4" w:color="DCE1E1"/></w:tblBorders><w:tblCellMar>'
    '<w:top w:w="70" w:type="dxa"/><w:left w:w="90" w:type="dxa"/><w:bottom w:w="70" w:type="dxa"/>'
    '<w:right w:w="90" w:type="dxa"/></w:tblCellMar></w:tblPr>'
)


def q(name: str) -> str:
    prefix, local = name.split(":")
    return "{%s}%s" % (NS[prefix], local)


def run(*cmd: str) -> None:
    subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def project_version() -> str:
    pom = (REPO / "pom.xml").read_text(encoding="utf-8")
    return re.search(r"<artifactId>partitioning</artifactId>\s*<version>([^<]+)</version>", pom).group(1)


# 1. Figures ---------------------------------------------------------------------------------------------------------

def render_figures(png_dir: Path) -> None:
    png_dir.mkdir(parents=True, exist_ok=True)
    for svg in sorted(FIGURES.glob("*.svg")):
        png = png_dir / (svg.stem + ".png")
        if not png.exists() or png.stat().st_mtime < svg.stat().st_mtime:
            run("inkscape", str(svg), "--export-type=png", "--export-width=2400", f"--export-filename={png}")


# 2. Markdown for Word -----------------------------------------------------------------------------------------------

def markdown_for_word(png_dir: Path, tag: str) -> tuple[str, str]:
    s = GUIDE.read_text(encoding="utf-8")
    s = re.sub(r"<picture>.*?</picture>\s*", "", s, count=1, flags=re.S)
    title = re.search(r"^# (.+)$", s, re.M).group(1)
    s = s.replace("# " + title + "\n", "", 1)
    subtitle = re.search(r"^\*\*([^*]+)\*\*\s*$", s, re.M).group(1)
    s = s.replace("**" + subtitle + "**\n", "", 1)
    revision = re.search(r"Guide revision ([0-9.]+)", s).group(1)

    def link(m: re.Match) -> str:
        text, target = m.group(1), m.group(2)
        if re.match(r"[a-z]+://", target) or target.startswith("#"):
            return m.group(0)
        path, _, frag = target.partition("#")
        frag = "#" + frag if frag else ""
        if path.startswith("../"):  # a repository file outside docs/
            rest = path[3:]
            if rest == "README.md":
                return f"[{text}]({SITE}overview/{frag})"
            if rest in ("CONTRIBUTING.md", "RELEASING.md"):
                return f"[{text}]({SITE}{rest[:-3].lower()}/{frag})"
            kind = "blob" if "." in rest.rsplit("/", 1)[-1] else "tree"
            return f"[{text}]({GITHUB}{kind}/{tag}/{rest}{frag})"
        if path == "api/index.html":
            return f"[{text}]({SITE}api/)"
        if path == "index.md":
            return f"[{text}]({SITE})"
        if path.endswith(".md"):
            page = path[:-3]
            page = page[: -len("README")] if page.endswith("README") else page + "/"
            return f"[{text}]({SITE}{page}{frag})"
        sys.exit("build.py: no rule for the link target " + target)

    s = re.sub(r"(?<!!)\[([^\]]*)\]\(([^)\s]+)\)", link, s)
    s = re.sub(r"!\[([^\]]*)\]\(user-guide/figures/([^)]+)\.svg\)",
               lambda m: f"![{m.group(1)}]({png_dir / m.group(2)}.png){{width=6.5in}}", s)
    # The site's page has the title as its only level-1 heading; in Word the title is the Title style and the
    # Parts are Heading 1, so every heading moves up one level. "Start here" stays at level 2.
    s = re.sub(r"^#(#+ )", r"\1", s, flags=re.M)
    s = re.sub(r"^# Start here$", "## Start here", s, flags=re.M)
    meta = '---\ntitle: "{}"\nsubtitle: "{}"\n---\n\n'.format(title.replace("Tessera — ", ""), subtitle)
    return meta + s.lstrip(), revision


# 3. pandoc ----------------------------------------------------------------------------------------------------------

def reference_docx(work: Path) -> Path:
    """The template as a .docx: pandoc takes its styles, header, footer and page setup."""
    ref = work / "reference.docx"
    with zipfile.ZipFile(TEMPLATE) as src, zipfile.ZipFile(ref, "w", zipfile.ZIP_DEFLATED) as dst:
        for item in src.infolist():
            data = src.read(item.filename)
            if item.filename == "[Content_Types].xml":
                data = data.replace(b"wordprocessingml.template.main+xml", b"wordprocessingml.document.main+xml")
            dst.writestr(item, data)
    return ref


# 4. Template styles -------------------------------------------------------------------------------------------------

def ppr(p):
    pp = p.find("w:pPr", NS)
    if pp is None:
        pp = etree.Element(q("w:pPr"))
        p.insert(0, pp)
    return pp


def set_style(p, style: str | None) -> None:
    pp = ppr(p)
    ps = pp.find("w:pStyle", NS)
    if style is None:
        if ps is not None:
            pp.remove(ps)
        return
    if ps is None:
        ps = etree.Element(q("w:pStyle"))
        pp.insert(0, ps)
    ps.set(q("w:val"), style)


def style_of(p) -> str | None:
    ps = p.find("w:pPr/w:pStyle", NS)
    return None if ps is None else ps.get(q("w:val"))


def run_properties(r):
    rpr = r.find("w:rPr", NS)
    if rpr is None:
        rpr = etree.Element(q("w:rPr"))
        r.insert(0, rpr)
    return rpr


def apply_template(raw: Path, out: Path) -> None:
    work = Path(tempfile.mkdtemp())
    try:
        with zipfile.ZipFile(raw) as z:
            z.extractall(work)
        doc_path = work / "word" / "document.xml"
        doc = etree.parse(str(doc_path))
        body = doc.getroot().find("w:body", NS)

        numbering = etree.parse(str(work / "word" / "numbering.xml")).getroot()
        abstract = {a.get(q("w:abstractNumId")): a.find("w:lvl[@w:ilvl='0']/w:numFmt", NS).get(q("w:val"))
                    for a in numbering.findall("w:abstractNum", NS)}
        num_format = {n.get(q("w:numId")): abstract[n.find("w:abstractNumId", NS).get(q("w:val"))]
                      for n in numbering.findall("w:num", NS)}

        for p in body.iter(q("w:p")):
            style = style_of(p)
            numpr = p.find("w:pPr/w:numPr", NS)
            text = "".join(t.text or "" for t in p.iter(q("w:t")))
            if any(a.tag == q("w:tbl") for a in p.iterancestors()):
                set_style(p, "GuideTable")
            elif style == "SourceCode":
                set_style(p, "GuideCode")
                spacing = etree.SubElement(ppr(p), q("w:spacing"))
                spacing.set(q("w:before"), "80")
                spacing.set(q("w:after"), "200")
            elif p.find(".//w:drawing", NS) is not None:
                set_style(p, "GuideFigure")
            elif re.match(r"Figure \d+\. ", text):
                set_style(p, "Caption")
            elif numpr is not None:
                fmt = num_format.get(numpr.find("w:numId", NS).get(q("w:val")))
                numpr.getparent().remove(numpr)
                if text.startswith("☐"):
                    set_style(p, "GuideCheck")
                    first = p.find(".//w:t", NS)
                    first.text = first.text.replace("☐ ", "☐  ", 1)
                else:
                    set_style(p, "ListNumber" if fmt == "decimal" else "ListBullet")
            elif style in ("BodyText", "FirstParagraph", "Compact"):
                set_style(p, None)

        for rs in body.iter(q("w:rStyle")):
            if rs.get(q("w:val")) == "VerbatimChar":
                rs.set(q("w:val"), "GuideInlineCode")

        # Keep a paragraph with the code block it introduces.
        paragraphs = list(body.iter(q("w:p")))
        for prev, cur in zip(paragraphs, paragraphs[1:]):
            if style_of(cur) == "GuideCode" and style_of(prev) != "GuideCode":
                etree.SubElement(ppr(prev), q("w:keepNext"))

        # Links in the accent colour, underlined.
        for link in body.iter(q("w:hyperlink")):
            for r in link.findall("w:r", NS):
                rpr = run_properties(r)
                for rs in rpr.findall("w:rStyle", NS):
                    if rs.get(q("w:val")) == "Hyperlink":
                        rpr.remove(rs)
                if rpr.find("w:rStyle", NS) is None:
                    etree.SubElement(rpr, q("w:color")).set(q("w:val"), ACCENT)
                etree.SubElement(rpr, q("w:u")).set(q("w:val"), "single")

        # Tables: the template's borders, margins and shaded header row.
        for tbl in body.iter(q("w:tbl")):
            tbl.replace(tbl.find("w:tblPr", NS), etree.fromstring(TABLE_PROPERTIES))
            rows = tbl.findall("w:tr", NS)
            for tc in rows[0].findall("w:tc", NS) if rows else []:
                tcpr = tc.find("w:tcPr", NS)
                if tcpr is None:
                    tcpr = etree.Element(q("w:tcPr"))
                    tc.insert(0, tcpr)
                shd = etree.SubElement(tcpr, q("w:shd"))
                shd.set(q("w:val"), "clear")
                shd.set(q("w:fill"), HEADER_FILL)
                for r in tc.iter(q("w:r")):
                    rpr = run_properties(r)
                    rs = rpr.find("w:rStyle", NS)
                    if rs is None:
                        rs = etree.Element(q("w:rStyle"))
                        rpr.insert(0, rs)
                    rs.set(q("w:val"), "GuideTableHeader")
                    for b in rpr.findall("w:b", NS):
                        rpr.remove(b)

        template = zipfile.ZipFile(TEMPLATE)
        rels_path = work / "word" / "_rels" / "document.xml.rels"
        rels = etree.parse(str(rels_path))
        extensions = set()

        # The template's logo, the first paragraph of its body.
        tbody = etree.fromstring(template.read("word/document.xml")).find("w:body", NS)
        logo = copy.deepcopy(next(p for p in tbody.findall("w:p", NS) if p.find(".//w:drawing", NS) is not None))
        trels = etree.fromstring(template.read("word/_rels/document.xml.rels"))
        for i, blip in enumerate(logo.iter("{%s}blip" % DRAWING)):
            rel = next(x for x in trels if x.get("Id") == blip.get(q("r:embed")))
            target = "media/tessera-logo-%d%s" % (i, Path(rel.get("Target")).suffix)
            (work / "word" / target).write_bytes(template.read("word/" + rel.get("Target")))
            extensions.add(Path(target).suffix[1:])
            e = etree.SubElement(rels.getroot(), "{%s}Relationship" % PKG_REL)
            e.set("Id", "rIdTesseraLogo%d" % i)
            e.set("Type", rel.get("Type"))
            e.set("Target", target)
            blip.set(q("r:embed"), "rIdTesseraLogo%d" % i)
        body.insert(0, logo)
        rels.write(str(rels_path), xml_declaration=True, encoding="UTF-8", standalone=True)

        # pandoc keeps the template's font table, which embeds Inter and Cascadia Mono, but not the font files.
        for name in template.namelist():
            if name.startswith("word/fonts/"):
                (work / name).parent.mkdir(parents=True, exist_ok=True)
                (work / name).write_bytes(template.read(name))
                extensions.add("odttf")

        types = work / "[Content_Types].xml"
        ct = types.read_text(encoding="utf-8")
        mime = {"png": "image/png", "jpeg": "image/jpeg", "jpg": "image/jpeg", "svg": "image/svg+xml",
                "emf": "image/x-emf", "odttf": "application/vnd.openxmlformats-officedocument.obfuscatedFont"}
        for ext in sorted(extensions):
            if f'Extension="{ext}"' not in ct:
                ct = ct.replace("<Default ", f'<Default Extension="{ext}" ContentType="{mime[ext]}"/><Default ', 1)
        types.write_text(ct, encoding="utf-8")

        doc.write(str(doc_path), xml_declaration=True, encoding="UTF-8", standalone=True)
        with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
            for f in sorted(work.rglob("*")):
                if f.is_file():
                    z.write(f, f.relative_to(work).as_posix())
    finally:
        shutil.rmtree(work)


# 5. PDF -------------------------------------------------------------------------------------------------------------

def to_pdf(docx: Path, out_dir: Path) -> Path:
    with tempfile.TemporaryDirectory() as profile:
        run("soffice", f"-env:UserInstallation=file://{profile}", "--headless", "--convert-to", "pdf",
            "--outdir", str(out_dir), str(docx))
    pdf = out_dir / (docx.stem + ".pdf")
    if not pdf.exists():
        sys.exit("build.py: LibreOffice did not write " + pdf.name)
    return pdf


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--out", type=Path, default=REPO / "target" / "user-guide")
    parser.add_argument("--tag", default=None, help="the release tag for links to repository files")
    args = parser.parse_args()
    for tool in ("pandoc", "inkscape", "soffice"):
        if shutil.which(tool) is None:
            sys.exit(f"build.py needs {tool} on the PATH")
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    tag = args.tag or "v" + project_version()
    png_dir = out / "figures"
    render_figures(png_dir)
    markdown, revision = markdown_for_word(png_dir, tag)
    name = f"Tessera_Overview_and_User_Guide_{revision}"
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        (work / "guide.md").write_text(markdown, encoding="utf-8")
        raw = work / "raw.docx"
        subprocess.run(["pandoc", "-f", "markdown-implicit_figures+task_lists", "-t", "docx", "--no-highlight",
                        f"--reference-doc={reference_docx(work)}", "-o", str(raw), str(work / "guide.md")],
                       check=True)
        docx = out / (name + ".docx")
        apply_template(raw, docx)
    pdf = to_pdf(docx, out)
    print(docx)
    print(pdf)


if __name__ == "__main__":
    main()
