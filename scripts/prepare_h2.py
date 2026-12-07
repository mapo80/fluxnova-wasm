#!/usr/bin/env python3
# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Produces the H2 jar used inside the WebAssembly image from the unmodified H2 jar.

Two changes, no class is modified:

1. The classes of the asynchronous file system (org/h2/store/fs/async/) are left out. H2 registers its file system
   providers by name with Class.forName and silently skips the ones that are missing ("the files may be excluded in
   purpose"), so an in-memory database is unaffected. Web Image could not compile that provider: it reaches an
   asynchronous file channel that the in-browser file system does not implement.
2. The resources that H2 ships compressed inside org/h2/util/data.zip (error messages, help) are stored as plain
   jar entries and data.zip is removed. H2 looks for data.zip first and falls back to the plain resources; reading the
   zip needs java.util.zip.Inflater, whose native zlib does not exist in WebAssembly.

Usage: prepare_h2.py <h2.jar> <output.jar>
"""
import io
import sys
import zipfile

ASYNC_PREFIX = "org/h2/store/fs/async/"
DATA_ZIP = "org/h2/util/data.zip"


def main(source: str, target: str) -> None:
    removed, extracted = [], []
    with zipfile.ZipFile(source) as src, zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as out:
        names = set(src.namelist())
        for info in src.infolist():
            if info.filename.startswith(ASYNC_PREFIX):
                removed.append(info.filename)
                continue
            if info.filename == DATA_ZIP:
                with zipfile.ZipFile(io.BytesIO(src.read(info))) as data:
                    for entry in data.infolist():
                        if entry.is_dir() or entry.filename in names:
                            continue
                        out.writestr(entry.filename, data.read(entry))
                        extracted.append(entry.filename)
                continue
            out.writestr(info, src.read(info))
    print(f"prepare_h2: removed {len(removed)} async file-system classes, extracted {len(extracted)} resources from data.zip",
          file=sys.stderr)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: prepare_h2.py <h2.jar> <output.jar>")
    main(sys.argv[1], sys.argv[2])
