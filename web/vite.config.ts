// vitest/config: Vite's defineConfig, typed with the test settings below.
import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';

// The API runs as a separate service; the dev server and `vite preview` forward /api to it.
const apiProxy = {
  '/api': { target: process.env.API_URL ?? 'http://localhost:3001', changeOrigin: false },
};

export default defineConfig({
  plugins: [react()],
  server: { port: 5173, proxy: apiProxy },
  preview: { port: 8080, proxy: apiProxy },
  build: {
    rolldownOptions: {
      output: {
        codeSplitting: {
          groups: [
            // React, the router and the query client: one chunk whose name (hash) changes only when
            // they are upgraded, so a browser keeps it across releases of the portal's own code
            // (FE-07). The pages fetched on demand are split from the rest by the bundler itself.
            { name: 'vendor', test: /node_modules[\\/](react|react-dom|react-router|react-router-dom|scheduler|@tanstack)[\\/]/ },
          ],
        },
      },
    },
  },
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.ts'],
    include: ['src/**/*.test.tsx', 'src/**/*.test.ts'],
  },
});
