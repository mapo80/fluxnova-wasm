// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
// Writes <file>.gz (gzip -9) and <file>.br (brotli, quality 11) next to each argument, for servers that serve
// pre-compressed files, and prints the sizes.
import { readFileSync, writeFileSync } from "node:fs";
import { brotliCompressSync, constants, gzipSync } from "node:zlib";

for (const file of process.argv.slice(2)) {
  const data = readFileSync(file);
  const gz = gzipSync(data, { level: 9 });
  const br = brotliCompressSync(data, {
    params: { [constants.BROTLI_PARAM_QUALITY]: 11, [constants.BROTLI_PARAM_SIZE_HINT]: data.length },
  });
  writeFileSync(`${file}.gz`, gz);
  writeFileSync(`${file}.br`, br);
  console.error(`${file}: raw ${data.length} B, gzip ${gz.length} B, brotli ${br.length} B`);
}
