# User guide figures

The figures of the [Overview and user guide](../user-guide.md).

- `figures/` holds the published SVGs, with their text converted to outlines so they render the same without the
  fonts. Pages link to these.
- `figure-sources/` holds the same figures with editable text, set in Inter and Cascadia Mono.

To change a figure, edit its source, then outline it into `figures/` with Inkscape, with both fonts installed:

```bash
inkscape figure-sources/NN-name.svg --export-text-to-path --export-plain-svg --export-filename=figures/NN-name.svg
```

The Word and PDF editions are built from the guide by [`tools/user-guide/build.py`](../../tools/user-guide/README.md).
