import { defineConfig, loadEnv } from "vite";
import type { Connect, Plugin } from "vite";
import react from "@vitejs/plugin-react";

function workspaceEntry(): Plugin {
  const handle: Connect.NextHandleFunction = (request, _response, next) => {
    const url = request.url ?? "";
    const path = url.split("?", 1)[0];
    if ((request.method === "GET" || request.method === "HEAD") &&
        (path === "/workspace" || path.startsWith("/workspace/"))) {
      request.url = "/workspace.html" + url.slice(path.length);
    }
    next();
  };
  return {
    name: "zhixu-workspace-entry",
    configureServer(server) { server.middlewares.use(handle); },
    configurePreviewServer(server) { server.middlewares.use(handle); },
  };
}

export default defineConfig(({ mode }) => {
  const proxy = {
    "/api": {
      target: loadEnv(mode, "../.local", "KNOWLEDGE_").KNOWLEDGE_API_TARGET ||
        "http://127.0.0.1:8080",
      changeOrigin: false,
    },
  };
  return {
    plugins: [react(), workspaceEntry()],
    optimizeDeps: { include: ["diff"] },
    server: { port: 5173, strictPort: true, proxy },
    preview: { proxy },
    build: { sourcemap: false, rollupOptions: { input: ["index.html", "workspace.html"] } },
  };
});
