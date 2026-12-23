import '@testing-library/jest-dom/vitest';
import { afterEach, beforeEach } from 'vitest';
import { cleanup } from '@testing-library/react';
import { closeJobTabs, jobTabs } from '../lib/jobWatch';

// One tab, as most tests are: a job the page moves on from is cancelled without asking other tabs
// first (a wait of a quarter of a second, which would reach the next test's server). The tests of
// the asking set the wait themselves.
beforeEach(() => {
  jobTabs.waitMs = 0;
});

afterEach(() => {
  cleanup();
  closeJobTabs();
});
