"""Builds the client documents (Word + PDF) from content_install.py and content_manual.py.

python docs/build_docs.py

Each content module has META (dict) and BLOCKS (list). Block kinds:
  ("h1", text) ("h2", text) ("h3", text)      headings, numbered automatically (1, 1.1)
  ("p", text)                                 paragraph; **bold** and `code` work inside any text
  ("ul", [text, ...]) ("ol", [text, ...])     bullet / numbered list
  ("table", [header, ...], [[cell, ...], ...], [relative width, ...])
  ("code", text)                              command or file text
  ("note", label, text)                       call-out box (Note, Tip, Important, Warning, Not tested)
PDF comes from Microsoft Edge in headless mode (needed only for the PDF step).
"""
import html
import re
import subprocess
import sys
from pathlib import Path

from docx import Document
from docx.enum.table import WD_TABLE_ALIGNMENT
from docx.enum.text import WD_ALIGN_PARAGRAPH, WD_BREAK
from docx.oxml import OxmlElement
from docx.oxml.ns import qn
from docx.shared import Cm, Pt, RGBColor

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import content_install, content_manual

TEAL = RGBColor(0x20, 0x5C, 0x50)
TEAL_HEX = "205C50"
NOTE_COLOURS = {"Note": ("E8F1EE", "205C50"), "Tip": ("EAF4E4", "4C8A2B"), "Important": ("FCEFD9", "C7791A"),
                "Warning": ("FBE4E1", "B3372B"), "Not tested": ("EEE9F6", "6A4FA3")}
INLINE = re.compile(r"(\*\*.+?\*\*|`.+?`)")

def numbered(blocks):
    """Yield (block, number) where headings carry '1' or '1.2'."""
    a = b = 0
    for block in blocks:
        kind = block[0]
        if kind == "h1":
            a, b = a + 1, 0
            yield block, f"{a}"
        elif kind == "h2":
            b += 1
            yield block, f"{a}.{b}"
        else:
            yield block, ""

# ---------------------------------------------------------------- Word

def shade(target, fill):
    element = target._tc.get_or_add_tcPr() if hasattr(target, "_tc") else target._p.get_or_add_pPr()
    shd = OxmlElement("w:shd")
    shd.set(qn("w:val"), "clear")
    shd.set(qn("w:color"), "auto")
    shd.set(qn("w:fill"), fill)
    element.append(shd)

def cell_border(cell, **edges):
    tcPr = cell._tc.get_or_add_tcPr()
    borders = OxmlElement("w:tcBorders")
    for edge in ("top", "left", "bottom", "right"):
        if edge in edges:
            size, colour = edges[edge]
            e = OxmlElement(f"w:{edge}")
            e.set(qn("w:val"), "single" if size else "nil")
            e.set(qn("w:sz"), str(size))
            e.set(qn("w:color"), colour)
            borders.append(e)
    tcPr.append(borders)

def runs(par, text, size=None, bold=False, colour=None):
    for part in INLINE.split(text):
        if not part:
            continue
        if part.startswith("**"):
            r = par.add_run(part[2:-2])
            r.bold = True
        elif part.startswith("`"):
            r = par.add_run(part[1:-1])
            r.font.name = "Consolas"
            r._element.rPr.rFonts.set(qn("w:eastAsia"), "Consolas")
            r.font.color.rgb = RGBColor(0x8A, 0x2B, 0x1F)
            if size:
                r.font.size = Pt(size - 0.5)
            continue
        else:
            r = par.add_run(part)
            r.bold = bold or None
        if size:
            r.font.size = Pt(size)
        if colour is not None:
            r.font.color.rgb = colour

def field(par, code):
    for kind, text in (("begin", None), ("code", code), ("separate", None), ("text", "1"), ("end", None)):
        r = par.add_run()
        if kind in ("begin", "separate", "end"):
            f = OxmlElement("w:fldChar")
            f.set(qn("w:fldCharType"), kind)
            r._r.append(f)
        elif kind == "code":
            i = OxmlElement("w:instrText")
            i.set(qn("xml:space"), "preserve")
            i.text = text
            r._r.append(i)
        else:
            r.text = text

def make_docx(meta, blocks, path):
    d = Document()
    section = d.sections[0]
    section.page_width, section.page_height = Cm(21), Cm(29.7)
    section.left_margin = section.right_margin = Cm(2.1)
    section.top_margin, section.bottom_margin = Cm(2.2), Cm(2.0)
    normal = d.styles["Normal"]
    normal.font.name = "Calibri"
    normal.font.size = Pt(10.5)
    normal.element.rPr.rFonts.set(qn("w:eastAsia"), "Calibri")
    normal.paragraph_format.space_after = Pt(6)
    normal.paragraph_format.line_spacing = 1.12
    for name, size, before, after in (("Heading 1", 18, 20, 8), ("Heading 2", 13.5, 14, 4), ("Heading 3", 11.5, 10, 3)):
        s = d.styles[name]
        s.font.name = "Calibri"
        for attr in ("w:eastAsia", "w:ascii", "w:hAnsi"):
            s.element.rPr.rFonts.set(qn(attr), "Calibri")
        s.font.size, s.font.bold = Pt(size), True
        s.font.color.rgb = TEAL
        s.paragraph_format.space_before, s.paragraph_format.space_after = Pt(before), Pt(after)
        s.paragraph_format.keep_with_next = True

    hp = section.header.paragraphs[0]
    hp.text = f"{meta['title']}  |  Version {meta['version']}"
    hp.runs[0].font.size = Pt(8.5)
    hp.runs[0].font.color.rgb = RGBColor(0x70, 0x70, 0x70)
    fp = section.footer.paragraphs[0]
    fp.alignment = WD_ALIGN_PARAGRAPH.CENTER
    fp.add_run("Page ")
    field(fp, "PAGE")
    for r in fp.runs:
        r.font.size = Pt(8.5)

    for _ in range(5):
        d.add_paragraph()
    p = d.add_paragraph()
    r = p.add_run(meta["product"])
    r.font.size, r.font.bold, r.font.color.rgb = Pt(14), True, RGBColor(0x70, 0x70, 0x70)
    p = d.add_paragraph()
    r = p.add_run(meta["doc"])
    r.font.size, r.font.bold, r.font.color.rgb = Pt(34), True, TEAL
    p.paragraph_format.space_after = Pt(4)
    p = d.add_paragraph()
    r = p.add_run(meta["tagline"])
    r.font.size = Pt(13)
    p.paragraph_format.space_after = Pt(28)
    t = d.add_table(rows=0, cols=2)
    t.alignment = WD_TABLE_ALIGNMENT.LEFT
    for k, v in meta["control"]:
        cells = t.add_row().cells
        cells[0].width, cells[1].width = Cm(4.2), Cm(11.5)
        runs(cells[0].paragraphs[0], k, size=10, bold=True)
        runs(cells[1].paragraphs[0], v, size=10)
        for c in cells:
            cell_border(c, top=(4, "D0D0D0"), bottom=(4, "D0D0D0"), left=(0, "FFFFFF"), right=(0, "FFFFFF"))
    d.add_paragraph().add_run().add_break(WD_BREAK.PAGE)

    # contents: a plain list of headings (no page numbers), so nothing needs updating when the file is opened
    p = d.add_paragraph()
    r = p.add_run("Contents")
    r.font.size, r.font.bold, r.font.color.rgb = Pt(18), True, TEAL
    for block, num in numbered(blocks):
        if block[0] in ("h1", "h2"):
            p = d.add_paragraph()
            p.paragraph_format.space_after = Pt(1 if block[0] == "h2" else 2)
            p.paragraph_format.left_indent = Cm(0 if block[0] == "h1" else 0.9)
            runs(p, f"{num}   {block[1]}", size=10.5 if block[0] == "h1" else 9.5, bold=block[0] == "h1")
    d.add_paragraph().add_run().add_break(WD_BREAK.PAGE)

    for block, num in numbered(blocks):
        kind = block[0]
        if kind == "h1":
            d.add_heading(f"{num}   {block[1]}", level=1)
        elif kind == "h2":
            d.add_heading(f"{num}   {block[1]}", level=2)
        elif kind == "h3":
            d.add_heading(block[1], level=3)
        elif kind == "p":
            runs(d.add_paragraph(), block[1])
        elif kind in ("ul", "ol"):
            for i, item in enumerate(block[1], 1):
                p = d.add_paragraph()
                p.paragraph_format.left_indent = Cm(0.9)
                p.paragraph_format.first_line_indent = Cm(-0.6)
                p.paragraph_format.space_after = Pt(3)
                runs(p, ("•\u00A0\u00A0" if kind == "ul" else f"{i}.\u00A0\u00A0") + item)
            d.paragraphs[-1].paragraph_format.space_after = Pt(8)
        elif kind == "table":
            _, header, rows, widths = block
            total = sum(widths)
            t = d.add_table(rows=1, cols=len(header))
            t.style = "Table Grid"
            t.alignment = WD_TABLE_ALIGNMENT.CENTER
            for i, h in enumerate(header):
                c = t.rows[0].cells[i]
                shade(c, TEAL_HEX)
                runs(c.paragraphs[0], h, size=9.5, bold=True, colour=RGBColor(255, 255, 255))
            t.rows[0]._tr.get_or_add_trPr().append(OxmlElement("w:tblHeader"))
            for row in rows:
                cells = t.add_row().cells
                for i, text in enumerate(row):
                    lines = text.split("\n")
                    runs(cells[i].paragraphs[0], lines[0], size=9.5)
                    for extra in lines[1:]:
                        runs(cells[i].add_paragraph(), extra, size=9.5)
                    for par in cells[i].paragraphs:
                        par.paragraph_format.space_after = Pt(2)
                t.rows[-1]._tr.get_or_add_trPr().append(OxmlElement("w:cantSplit"))
            for row in t.rows:
                for i, w in enumerate(widths):
                    row.cells[i].width = Cm(16.8 * w / total)
            d.add_paragraph().paragraph_format.space_after = Pt(2)
        elif kind == "code":
            lines = block[1].split("\n")
            for i, line in enumerate(lines):
                p = d.add_paragraph()
                shade(p, "F1F3F2")
                p.paragraph_format.left_indent = Cm(0.3)
                p.paragraph_format.space_after = Pt(0)
                p.paragraph_format.keep_together = True
                if i < len(lines) - 1:
                    p.paragraph_format.keep_with_next = True
                r = p.add_run(line or " ")
                r.font.name = "Consolas"
                r._element.rPr.rFonts.set(qn("w:eastAsia"), "Consolas")
                r.font.size = Pt(9)
            d.add_paragraph().paragraph_format.space_after = Pt(2)
        elif kind == "note":
            _, label, text = block
            fill, edge = NOTE_COLOURS[label]
            t = d.add_table(rows=1, cols=1)
            c = t.rows[0].cells[0]
            shade(c, fill)
            cell_border(c, left=(24, edge), top=(0, edge), bottom=(0, edge), right=(0, edge))
            c.width = Cm(16.8)
            p = c.paragraphs[0]
            p.paragraph_format.space_after = Pt(2)
            r = p.add_run(label + ".  ")
            r.bold = True
            r.font.color.rgb = RGBColor.from_string(edge)
            runs(p, text)
            d.add_paragraph().paragraph_format.space_after = Pt(2)
    d.core_properties.title = f"{meta['product']} {meta['doc']}"
    d.core_properties.author = "Video AutoFilter project"
    d.save(path)

# ---------------------------------------------------------------- HTML / PDF

def inline_html(text):
    out = []
    for part in INLINE.split(text):
        if part.startswith("**"):
            out.append(f"<b>{html.escape(part[2:-2])}</b>")
        elif part.startswith("`"):
            out.append(f"<code>{html.escape(part[1:-1])}</code>")
        else:
            out.append(html.escape(part))
    return "".join(out)

CSS = """
@page { size: A4; margin: 20mm 17mm 18mm 17mm; @bottom-center { content: counter(page); font: 9pt Calibri, Arial; color: #707070; } }
body { font: 10.5pt/1.45 Calibri, 'Segoe UI', Arial, sans-serif; color: #202825; }
h1 { color: #205c50; font-size: 19pt; margin: 0 0 8pt; break-after: avoid; break-before: page; }
h2 { color: #205c50; font-size: 13.5pt; margin: 16pt 0 5pt; break-after: avoid; }
h3 { color: #205c50; font-size: 11.5pt; margin: 11pt 0 3pt; break-after: avoid; }
p { margin: 0 0 7pt; }
ul, ol { margin: 0 0 9pt; padding-left: 20pt; } li { margin-bottom: 3pt; }
code { font-family: Consolas, 'Courier New', monospace; font-size: 9.2pt; color: #8a2b1f; }
pre { background: #f1f3f2; padding: 7pt 9pt; font: 9pt/1.4 Consolas, 'Courier New', monospace; white-space: pre-wrap;
      break-inside: avoid; margin: 0 0 10pt; border-radius: 3pt; }
table { border-collapse: collapse; width: 100%; margin: 4pt 0 11pt; font-size: 9.5pt; table-layout: fixed; }
th { background: #205c50; color: #fff; text-align: left; padding: 4pt 6pt; }
td { border: 1px solid #c9d0cc; padding: 4pt 6pt; vertical-align: top; overflow-wrap: anywhere; }
tr { break-inside: avoid; }
thead { display: table-header-group; }
td p { margin: 0 0 3pt; }
.note { border-left: 4pt solid; padding: 6pt 9pt; margin: 0 0 11pt; break-inside: avoid; }
.cover { height: 240mm; padding-top: 55mm; }
.cover .product { font-size: 14pt; font-weight: bold; color: #707070; }
.cover .doc { font-size: 34pt; font-weight: bold; color: #205c50; margin: 6pt 0 4pt; }
.cover .tag { font-size: 13pt; margin-bottom: 28pt; }
.cover table td { border: 0; border-top: 1px solid #d0d0d0; border-bottom: 1px solid #d0d0d0; font-size: 10pt; }
.toc { break-before: page; } .toc .t { font-size: 18pt; font-weight: bold; color: #205c50; margin: 0 0 8pt; }
.toc div { margin: 0 0 2pt; } .toc .l1 { font-weight: bold; margin-top: 4pt; } .toc .l2 { margin-left: 18pt; font-size: 9.5pt; }
"""

def make_html(meta, blocks, path):
    o = [f"<!DOCTYPE html><html><head><meta charset='utf-8'><title>{html.escape(meta['product'] + ' ' + meta['doc'])}</title>"
         f"<style>{CSS}</style></head><body>",
         f"<div class='cover'><div class='product'>{html.escape(meta['product'])}</div>"
         f"<div class='doc'>{html.escape(meta['doc'])}</div><div class='tag'>{html.escape(meta['tagline'])}</div><table>"]
    for k, v in meta["control"]:
        o.append(f"<tr><td style='width:34%'><b>{inline_html(k)}</b></td><td>{inline_html(v)}</td></tr>")
    o.append("</table></div><div class='toc'><div class='t'>Contents</div>")
    for block, num in numbered(blocks):
        if block[0] in ("h1", "h2"):
            o.append(f"<div class='l{block[0][1]}'>{num}&nbsp;&nbsp;&nbsp;{html.escape(block[1])}</div>")
    o.append("</div>")
    for block, num in numbered(blocks):
        kind = block[0]
        if kind in ("h1", "h2"):
            o.append(f"<{kind}>{num}&nbsp;&nbsp;&nbsp;{html.escape(block[1])}</{kind}>")
        elif kind == "h3":
            o.append(f"<h3>{html.escape(block[1])}</h3>")
        elif kind == "p":
            o.append(f"<p>{inline_html(block[1])}</p>")
        elif kind in ("ul", "ol"):
            o.append(f"<{kind}>" + "".join(f"<li>{inline_html(i)}</li>" for i in block[1]) + f"</{kind}>")
        elif kind == "table":
            _, header, rows, widths = block
            total = sum(widths)
            o.append("<table><thead><tr>" + "".join(f"<th style='width:{100 * w / total:.0f}%'>{html.escape(h)}</th>"
                                                    for h, w in zip(header, widths)) + "</tr></thead><tbody>")
            for row in rows:
                o.append("<tr>" + "".join("<td>" + "".join(f"<p>{inline_html(l)}</p>" for l in cell.split("\n")) + "</td>"
                                          for cell in row) + "</tr>")
            o.append("</tbody></table>")
        elif kind == "code":
            o.append(f"<pre>{html.escape(block[1])}</pre>")
        elif kind == "note":
            fill, edge = NOTE_COLOURS[block[1]]
            o.append(f"<div class='note' style='background:#{fill};border-color:#{edge}'><b style='color:#{edge}'>"
                     f"{html.escape(block[1])}.</b>  {inline_html(block[2])}</div>")
    o.append("</body></html>")
    path.write_text("\n".join(o), encoding="utf-8")

def make_pdf(html_path, pdf_path):
    edge = next((p for p in (r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
                             r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
                             r"C:\Program Files\Google\Chrome\Application\chrome.exe") if Path(p).exists()), None)
    if not edge:
        print("No Edge or Chrome found: PDF skipped.")
        return
    import shutil
    import time
    pdf_path.unlink(missing_ok=True)
    profile = HERE / "_edge_profile"  # own profile: otherwise a running Edge swallows the request
    subprocess.run([edge, "--headless=new", "--disable-gpu", "--no-pdf-header-footer", f"--user-data-dir={profile}",
                    f"--print-to-pdf={pdf_path}", html_path.as_uri()], capture_output=True, timeout=180)
    for _ in range(20):
        if pdf_path.exists():
            break
        time.sleep(0.5)
    time.sleep(1)
    shutil.rmtree(profile, ignore_errors=True)
    if not pdf_path.exists():
        raise SystemExit(f"PDF was not written: {pdf_path}")

if __name__ == "__main__":
    for mod, stem in ((content_install, "Video-AutoFilter-Installation-Guide"), (content_manual, "Video-AutoFilter-User-Manual")):
        make_docx(mod.META, mod.BLOCKS, HERE / f"{stem}.docx")
        page = HERE / f"{stem}.html"
        make_html(mod.META, mod.BLOCKS, page)
        make_pdf(page, HERE / f"{stem}.pdf")
        page.unlink()
        print("built", stem)
