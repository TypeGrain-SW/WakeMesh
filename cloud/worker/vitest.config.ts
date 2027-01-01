import { cloudflareTest } from "@cloudflare/vitest-plugin";
import { defineConfig } from "vitest/config";

export default defineConfig({
  plugins: [
    cloudflareTest({
      wrangler: { configPath: "./wrangler.jsonc" },
      // A test value. The real key is a secret of the deployed Worker.
      miniflare: { bindings: { ENROLL_KEY: "test-enroll-key" } },
    }),
  ],
});
