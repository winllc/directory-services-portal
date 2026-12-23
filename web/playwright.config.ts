import { defineConfig, devices } from '@playwright/test';

/**
 * Accessibility checks (axe-core) of the pages, dialogs and messages, against the built client
 * (vite preview) and the API with its demo directory and a test license (backend A11yDemoServer).
 * CI starts both servers itself. Locally, servers already running on ports 3001 and 8080 are
 * reused, deliberately (the API takes a while to start), with whatever data they have: the checks
 * expect the demo's data, so stop a server that has other data before running them.
 */
const ci = !!process.env.CI;

export default defineConfig({
  testDir: './e2e',
  timeout: 60_000,
  fullyParallel: false,
  workers: 1,
  forbidOnly: ci,
  retries: 0,
  reporter: [['list'], ['html', { open: 'never', outputFolder: 'playwright-report' }]],
  use: {
    baseURL: 'http://localhost:8080',
    trace: 'retain-on-failure',
  },
  // The client follows the system's colour scheme: both are checked. The third run is 320 CSS
  // pixels wide, the width WCAG 1.4.10 (reflow) is stated for: a 1280 pixel window zoomed to 400 %.
  // It runs every test: what reflows badly differs from page to page.
  projects: [
    { name: 'light', use: { ...devices['Desktop Chrome'], colorScheme: 'light' } },
    { name: 'dark', use: { ...devices['Desktop Chrome'], colorScheme: 'dark' } },
    { name: 'narrow', use: { ...devices['Desktop Chrome'], colorScheme: 'light', viewport: { width: 320, height: 640 } } },
  ],
  webServer: [
    {
      command: 'cd ../backend && ./mvnw -B -q spring-boot:test-run -Dspring-boot.run.main-class=com.winllc.dsp.A11yDemoServer',
      url: 'http://localhost:3001/api/health',
      timeout: 300_000,
      reuseExistingServer: !ci,
      stdout: 'ignore',
      stderr: 'pipe',
    },
    {
      command: 'npx vite preview --port 8080 --strictPort',
      url: 'http://localhost:8080/',
      timeout: 60_000,
      reuseExistingServer: !ci,
    },
  ],
});
