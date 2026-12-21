import { defineConfig } from "vite";

// The UI is a single self-contained index.html (no framework, no bundling
// of application code). Vite is only used to produce dist/ for Capacitor
// and to serve the page during browser-based development.
export default defineConfig({
  server: {
    host: "0.0.0.0"
  },
  preview: {
    host: "0.0.0.0"
  }
});
