import { defineConfig } from "vite";

export default defineConfig({
  clearScreen: false,
  server: {
    host: process.env.TAURI_DEV_HOST || "localhost",
    port: 1420,
    strictPort: true,
  },
});
