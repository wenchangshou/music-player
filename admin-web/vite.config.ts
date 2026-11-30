import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";
import path from "node:path";

export default defineConfig({
  base: "/admin/",
  plugins: [vue()],
  build: {
    outDir: path.resolve(__dirname, "../backend/admin_ui/dist"),
    emptyOutDir: true,
    sourcemap: false,
    rollupOptions: {
      output: {
        manualChunks: {
          "vendor-vue": ["vue", "vue-router", "pinia"],
          "vendor-naive": ["naive-ui"],
        },
      },
    },
  },
  server: {
    port: 5178,
    proxy: {
      "/api": "http://127.0.0.1:8880",
      "/account": "http://127.0.0.1:8880",
      "/admin/api": "http://127.0.0.1:8880",
    },
  },
});
