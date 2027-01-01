// Starts the relay on this computer and runs a command with its address in WAKEMESH_RELAY_URL:
//   node test/with-relay.mjs <command> [arguments]
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";
import { build } from "esbuild";
import { Miniflare, convertV4MiniflareOptions } from "miniflare";

const [command, ...args] = process.argv.slice(2);
if (command === undefined) throw new Error("no command");

const bundle = await build({
  entryPoints: [fileURLToPath(new URL("../src/index.ts", import.meta.url))],
  bundle: true,
  format: "esm",
  target: "es2024",
  external: ["cloudflare:workers"],
  write: false,
});
const relay = new Miniflare(convertV4MiniflareOptions({
  modules: true,
  script: bundle.outputFiles[0].text,
  compatibilityDate: "2026-12-01",
  durableObjects: { GROUPS: { className: "GroupRelay", useSQLite: true } },
  // A test value, the same as in vitest.config.ts.
  bindings: { ENROLL_KEY: "test-enroll-key" },
  host: "127.0.0.1",
  port: 0,
  cf: false,
  enableDevRegistry: false,
}));

let code = 1;
try {
  const url = (await relay.ready).origin;
  code = await new Promise((resolve, reject) => {
    const child = spawn(command, args, { stdio: "inherit", env: { ...process.env, WAKEMESH_RELAY_URL: url } });
    child.on("error", reject);
    child.on("exit", (status) => resolve(status ?? 1));
  });
} finally {
  await relay.dispose();
}
process.exit(code);
