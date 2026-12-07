// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
// A minimal static file server on 127.0.0.1 for the browser tests and benchmarks (no dependency).
import { createServer } from "node:http";
import { createReadStream, statSync } from "node:fs";
import { extname, join, normalize, resolve } from "node:path";

const TYPES = {
  ".html": "text/html; charset=utf-8", ".js": "text/javascript; charset=utf-8", ".mjs": "text/javascript; charset=utf-8",
  ".wasm": "application/wasm", ".bpmn": "application/xml", ".json": "application/json", ".svg": "image/svg+xml",
};

export function serve(root, port = 0) {
  const base = resolve(root);
  const server = createServer((req, res) => {
    const path = normalize(decodeURIComponent(new URL(req.url, "http://localhost").pathname));
    const file = join(base, path);
    if (!file.startsWith(base)) {
      res.writeHead(403).end();
      return;
    }
    let stat;
    try {
      stat = statSync(file);
    } catch {
      res.writeHead(404).end();
      return;
    }
    if (!stat.isFile()) {
      res.writeHead(404).end();
      return;
    }
    res.writeHead(200, { "content-type": TYPES[extname(file)] ?? "application/octet-stream", "content-length": stat.size, "cache-control": "no-cache" });
    createReadStream(file).pipe(res);
  });
  return new Promise((ok) => server.listen(port, "127.0.0.1", () => ok({ server, url: `http://127.0.0.1:${server.address().port}` })));
}

// Command line: node tests/browser/server.mjs [port]  -> serves the repository root on 127.0.0.1
if (process.argv[1] && import.meta.url === new URL(`file://${process.argv[1]}`).href) {
  const root = new URL("../..", import.meta.url).pathname;
  const { url } = await serve(root, Number(process.argv[2] ?? 8080));
  console.log(`serving ${root} on ${url} (open ${url}/examples/browser/index.html)`);
}
