# Word and PDF editions of the user guide

[`build.py`](build.py) builds the Word and PDF editions of the
[Overview and User Guide](../../docs/user-guide.md) from the same Markdown the docs site shows, so the three stay
one text. [`Tessera_Document_Template.dotx`](Tessera_Document_Template.dotx) is the Tessera document template it
styles them with: its styles, header, footer, page setup, logo and embedded fonts (Inter and Cascadia Mono, both
under the SIL Open Font License).

```bash
# writes target/user-guide/Tessera_Overview_and_User_Guide_<revision>.docx and .pdf
python3 tools/user-guide/build.py
python3 tools/user-guide/build.py --out /tmp/guide
```

It needs pandoc, Inkscape, LibreOffice (`soffice`) and Python's `lxml`, and Inter and Cascadia Mono installed for
the PDF. The file names carry the guide's revision, from its "Guide revision N;" line, so bump that line with each
edition. Links to repository files point at the release tag of the version in `pom.xml`; `--tag` overrides it.

The editions are not committed: build them for a release of the guide and attach them where they are needed.
