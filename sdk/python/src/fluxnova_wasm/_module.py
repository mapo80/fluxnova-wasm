# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Locates the engine module (fluxnova-engine.wasm and its loader) and verifies it.

Lookup order:

1. the ``module_dir`` argument of :func:`fluxnova_wasm.create_engine`;
2. the ``FLUXNOVA_WASM_MODULE_DIR`` environment variable;
3. the copy bundled in the package (``fluxnova_wasm/_assets``), which is what a wheel contains.

A directory is a ``dist/`` folder of the build or an unpacked release archive. The module may be stored as
``fluxnova-engine.wasm`` or gzip-compressed as ``fluxnova-engine.wasm.gz`` (the package stores it compressed: 14 MB
instead of 42 MB on disk, about 0.05 s to decompress). When the directory contains ``SHA256SUMS`` (the build and the
release always write it), the SHA-256 of ``fluxnova-engine.wasm`` (of the decompressed bytes, which are the bytes that
are loaded) and of ``fluxnova-engine.js`` are verified; a mismatch is a :class:`~fluxnova_wasm.FluxnovaError` of type
``ModuleError``.
"""

from __future__ import annotations

import gzip
import hashlib
import json
import os
import zlib
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, Iterator, Optional, Union

from ._errors import FluxnovaError

WASM_NAME = "fluxnova-engine.wasm"
LOADER_NAME = "fluxnova-engine.js"
ENV_MODULE_DIR = "FLUXNOVA_WASM_MODULE_DIR"


@dataclass(frozen=True)
class ModuleFiles:
    """The files of one engine module. The loader is verified by :func:`locate`, the module by :meth:`read_wasm`."""

    directory: Path
    wasm: Path
    loader: Path
    loader_sha256: str
    expected_wasm_sha256: Optional[str]
    version: Optional[str]
    bundled: bool

    @property
    def compressed(self) -> bool:
        return self.wasm.suffix == ".gz"

    @property
    def verified(self) -> bool:
        """Whether checksums are available (and therefore enforced) for this module."""
        return self.expected_wasm_sha256 is not None

    def read_wasm(self) -> bytes:
        """The module bytes (decompressed), verified against SHA256SUMS when it is available."""
        data = self.wasm.read_bytes()
        if self.compressed:
            try:
                data = gzip.decompress(data)
            except (OSError, EOFError) as e:
                raise FluxnovaError(type="ModuleError", message=f"{self.wasm} is not a valid gzip file: {e}") from e
        if self.expected_wasm_sha256 is not None:
            actual = hashlib.sha256(data).hexdigest()
            if actual != self.expected_wasm_sha256:
                raise FluxnovaError(type="ModuleError",
                                    message=f"checksum mismatch for {self.wasm}: expected {self.expected_wasm_sha256}, "
                                            f"found {actual} (the file is damaged or was replaced)")
        return data

    def size(self) -> int:
        """Size of the (decompressed) module in bytes."""
        if not self.compressed:
            return self.wasm.stat().st_size
        with open(self.wasm, "rb") as f:          # gzip trailer: ISIZE, the size modulo 2**32 (the module is smaller)
            f.seek(-4, os.SEEK_END)
            return int.from_bytes(f.read(4), "little")

    def stream_wasm(self, chunk: int = 1 << 20) -> Iterator[bytes]:
        """The module bytes in pieces, without holding the whole module in memory. The checksum is verified after the
        last piece: a mismatch raises ModuleError at the end of the iteration (before anything is run)."""
        digest = hashlib.sha256()
        with open(self.wasm, "rb") as f:
            if self.compressed:
                inflater = zlib.decompressobj(16 + zlib.MAX_WBITS)
                for raw in iter(lambda: f.read(chunk), b""):
                    while raw:
                        piece = inflater.decompress(raw, chunk)     # at most `chunk` bytes per piece
                        raw = inflater.unconsumed_tail
                        if piece:
                            digest.update(piece)
                            yield piece
                        elif not raw:
                            break
                rest = inflater.flush()
                if rest:
                    digest.update(rest)
                    yield rest
                if not inflater.eof:
                    raise FluxnovaError(type="ModuleError", message=f"{self.wasm} is truncated")
            else:
                for piece in iter(lambda: f.read(chunk), b""):
                    digest.update(piece)
                    yield piece
        actual = digest.hexdigest()
        if self.expected_wasm_sha256 is not None and actual != self.expected_wasm_sha256:
            raise FluxnovaError(type="ModuleError",
                                message=f"checksum mismatch for {self.wasm}: expected {self.expected_wasm_sha256}, "
                                        f"found {actual} (the file is damaged or was replaced)")

    @property
    def wasm_sha256(self) -> str:
        """SHA-256 of the (decompressed) module, computed from the file."""
        return hashlib.sha256(self.read_wasm()).hexdigest() if self.expected_wasm_sha256 is None \
            else self.expected_wasm_sha256


def bundled_dir() -> Path:
    return Path(__file__).resolve().parent / "_assets"


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def _read_sums(path: Path) -> Dict[str, str]:
    sums: Dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        parts = line.split()
        if len(parts) == 2:
            sums[parts[1].lstrip("*")] = parts[0].lower()
    return sums


def _read_version(directory: Path) -> Optional[str]:
    for name in ("module.json", "package.json"):
        p = directory / name
        if p.is_file():
            try:
                v = json.loads(p.read_text(encoding="utf-8")).get("version")
                if isinstance(v, str):
                    return v
            except (OSError, ValueError):
                pass
    return None


def locate(module_dir: Union[str, os.PathLike, None] = None) -> ModuleFiles:
    """Finds and verifies the module files. Raises FluxnovaError(type="ModuleError") with the reason."""
    bundled = False
    if module_dir is not None:
        directory = Path(module_dir)
        origin = "module_dir"
    elif os.environ.get(ENV_MODULE_DIR):
        directory = Path(os.environ[ENV_MODULE_DIR])
        origin = ENV_MODULE_DIR
    else:
        directory = bundled_dir()
        origin = "the package"
        bundled = True
    wasm = directory / WASM_NAME
    if not wasm.is_file() and (directory / (WASM_NAME + ".gz")).is_file():
        wasm = directory / (WASM_NAME + ".gz")
    loader = directory / LOADER_NAME
    missing = [p.name for p in (wasm, loader) if not p.is_file()]
    if missing:
        hint = ("this installation has no bundled module: build the wheel with the module "
                "(sdk/python/scripts/build.sh) or point FLUXNOVA_WASM_MODULE_DIR to a dist/ folder or release archive"
                if bundled else "the directory must contain the files of dist/ or of a release archive")
        raise FluxnovaError(type="ModuleError",
                            message=f"{', '.join(missing)} not found in {directory} (from {origin}): {hint}")
    loader_sha = _sha256(loader)
    sums_file = directory / "SHA256SUMS"
    expected_wasm: Optional[str] = None
    if sums_file.is_file():
        sums = _read_sums(sums_file)
        for name in (WASM_NAME, LOADER_NAME):
            if name not in sums:
                raise FluxnovaError(type="ModuleError", message=f"{sums_file} has no checksum for {name}")
        if sums[LOADER_NAME] != loader_sha:
            raise FluxnovaError(type="ModuleError",
                                message=f"checksum mismatch for {loader}: expected {sums[LOADER_NAME]}, found {loader_sha}"
                                        " (the file is damaged or was replaced)")
        expected_wasm = sums[WASM_NAME]
    elif bundled:
        raise FluxnovaError(type="ModuleError", message=f"{sums_file} is missing from the package")
    return ModuleFiles(directory=directory, wasm=wasm, loader=loader, loader_sha256=loader_sha,
                       expected_wasm_sha256=expected_wasm, version=_read_version(directory), bundled=bundled)
