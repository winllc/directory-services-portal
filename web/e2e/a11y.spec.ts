import { writeFileSync } from 'node:fs';
import AxeBuilder from '@axe-core/playwright';
import { expect, test, type APIRequestContext, type Locator, type Page } from '@playwright/test';

/**
 * WCAG 2.1 A and AA checks (axe-core) of the portal's pages, dialogs and messages, against the demo
 * directory. A serious or critical violation fails the build; the full axe results of every page
 * are attached to the report (playwright-report/). A check also fails when the page shows an error
 * where its content should be, or scrolls sideways (WCAG 1.4.10, reflow: the "narrow" project of
 * playwright.config.ts is 320 pixels wide).
 */
const TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa'];
const ALICE = 'uid=alice,ou=people,dc=example,dc=com';
const ENGINEERING = 'cn=engineering,ou=groups,dc=example,dc=com';
const SOCIAL = 'cn=social-club,ou=groups,dc=example,dc=com';
const SALES = 'cn=sales,ou=groups,dc=example,dc=com';
/** The header the API wants on every request that changes something. */
const CHANGE = { 'X-DSP-Request': '1' };

interface Expected {
  /** Text of the one error message the test means to show. Without it, any visible error fails the check. */
  alert?: string;
}

async function check(page: Page, name: string, expected: Expected = {}) {
  // Settle: no loading spinners left.
  await expect(page.locator('.loading-block')).toHaveCount(0, { timeout: 20_000 });
  // And no opening animation still running: a dialog fading in would be measured half transparent.
  await page.evaluate(() =>
    Promise.all(
      document
        .getAnimations()
        .filter((a) => a.effect?.getComputedTiming().iterations !== Infinity)
        .map((a) => a.finished.catch(() => undefined)),
    ),
  );
  // A request that failed draws an error where the content should be: that is not the page to check.
  // Looked for in the whole page: dialogs and the sign-in page are not inside main. Warnings and
  // notices are role="status", so they don't count.
  const alerts = page.locator('[role="alert"]').filter({ visible: true });
  if (expected.alert === undefined) {
    expect(await alerts.allInnerTexts(), `${name}: an error message is shown`).toEqual([]);
  } else {
    await expect(alerts, `${name}: only the error message the test means to show`).toHaveCount(1);
    await expect(alerts).toContainText(expected.alert);
  }
  const results = await new AxeBuilder({ page }).withTags(TAGS).analyze();
  // Kept with the test's output (test-results/) and attached to the HTML report.
  const file = test.info().outputPath(`axe-${name}.json`);
  writeFileSync(file, JSON.stringify(results, null, 2));
  await test.info().attach(`axe-${name}.json`, { path: file, contentType: 'application/json' });
  const blocking = results.violations.filter((v) => v.impact === 'serious' || v.impact === 'critical');
  const summary = blocking.map(
    (v) =>
      `${v.impact} ${v.id}: ${v.help}\n  ${v.nodes
        .slice(0, 8)
        .map((n) => `${n.target.join(' ')} -- ${[...n.any, ...n.all, ...n.none].map((c) => c.message).join('; ')}`)
        .join('\n  ')}`,
  );
  expect(summary, `${name}: serious or critical WCAG violations`).toEqual([]);
  await checkReflow(page, name);
}

// What is wider than a 320 pixel window, on the pages listed below.
const IDENTITY_CARD = 'the values of the card about the signed-in user take the width of their longest word (.identity-grid)';
const ACTIONS_HEADING = 'the hidden "Actions" column heading of a wide table is not kept inside the table\'s scroll box (.table-wrap .sr-only)';
const FORM_GRID = 'the one-column form takes the width of the Base DN field and its Browse button (.form-grid)';
const ADD_GRANT = 'the access level and the "Grant access" button stay on one line (.add-grant-actions)';

/**
 * The checks whose page scrolls sideways at 320 pixels, and why. Known and reported: these pages
 * stay in the run for everything else. A page that no longer scrolls sideways fails until it is
 * taken off this list, so the list can't outlive the problems.
 */
const SCROLLS_SIDEWAYS: Record<string, string> = {
  'my-profile': IDENTITY_CARD,
  'user-profile': IDENTITY_CARD,
  'groups-review': ACTIONS_HEADING,
  'groups-review-selected': ACTIONS_HEADING,
  'dialog-decide-selected': ACTIONS_HEADING,
  // The page under the dialog: the requests to join sales.
  'dialog-request-access': ACTIONS_HEADING,
  sponsored: ACTIONS_HEADING,
  'admin-definition': FORM_GRID,
  'admin-definition-groups': FORM_GRID,
  'admin-permissions': ADD_GRANT,
};

/** WCAG 1.4.10 (reflow): the page itself must not scroll sideways. A wide table or chart scrolls in its own box. */
async function checkReflow(page: Page, name: string) {
  const [content, width] = await page.evaluate(() => [document.documentElement.scrollWidth, document.documentElement.clientWidth]);
  const known = width <= 320 ? SCROLLS_SIDEWAYS[name] : undefined;
  if (known === undefined) {
    expect(content, `${name}: the page scrolls sideways (${content}px of content in a ${width}px window)`).toBeLessThanOrEqual(width);
  } else {
    test.info().annotations.push({ type: 'scrolls sideways (known)', description: `${name}: ${known}` });
    expect(content, `${name} no longer scrolls sideways: take it off SCROLLS_SIDEWAYS`).toBeGreaterThan(width);
  }
}

async function signIn(page: Page, username = 'admin') {
  await page.goto('/login');
  await page.getByLabel('Username').fill(username);
  await page.getByLabel('Password').fill('password');
  await page.getByRole('button', { name: 'Sign in', exact: true }).click();
  await expect(page.getByRole('navigation')).toBeVisible();
}

/** Two people ask to join sales (in a later project's run they have asked already). */
async function askToJoinSales(page: Page) {
  for (const who of ['alice', 'dave']) {
    await signIn(page, who);
    const asked = await page.request.post(`/api/groups/def-groups/requests?dn=${encodeURIComponent(SALES)}`, {
      headers: CHANGE,
      data: { reason: 'Quarter end' },
    });
    expect([201, 409]).toContain(asked.status());
    await page.context().clearCookies();
  }
}

test('sign-in page', async ({ page }) => {
  await page.goto('/login');
  await expect(page.getByLabel('Username')).toBeVisible();
  await check(page, 'login');
  // With an error shown.
  await page.getByLabel('Username').fill('admin');
  await page.getByLabel('Password').fill('wrong');
  await page.getByRole('button', { name: 'Sign in', exact: true }).click();
  await expect(page.getByRole('alert')).toBeVisible();
  await check(page, 'login-error', { alert: 'Invalid username or password' });
});

/**
 * A page, and what proves that its data arrived: a row, a chart or a field of the page's main
 * part, not the heading, which several pages draw before their data. `before` prepares what the
 * page lists.
 */
type PageCheck = [name: string, path: string, content: (main: Locator) => Locator, before?: (page: Page) => Promise<void>];

const row = (name: RegExp) => (main: Locator) => main.getByRole('row', { name }).first();
const chart = (name: string) => (main: Locator) => main.getByRole('img', { name, exact: true });
// A required field's label ends with an asterisk.
const field = (name: string) => (main: Locator) => main.getByLabel(new RegExp(`^${name}( \\*)?$`));
const heading = (name: string) => (main: Locator) => main.getByRole('heading', { name, exact: true });
const button = (name: string) => (main: Locator) => main.getByRole('button', { name, exact: true });

const pages: PageCheck[] = [
  ['home', '/', (main) => main.getByRole('link', { name: /^Staff Directory/ })],
  ['directory', '/d/staff', row(/^Alice Anderson/)],
  ['directory-search', '/d/staff?q=a', row(/^Alice Anderson/)],
  ['entry', `/d/staff/entry?dn=${encodeURIComponent(ALICE)}`, (main) => main.getByRole('link', { name: 'alice@example.com' })],
  ['entry-edit', `/d/staff/entry?dn=${encodeURIComponent(ALICE)}&edit=1`, field('First name')],
  ['entry-new', '/d/staff/new', field('Username')],
  ['group', `/d/groups/entry?dn=${encodeURIComponent(ENGINEERING)}`, (main) => main.getByText('Alice Anderson (alice)')],
  ['white-pages', '/d/white-pages', row(/^Alice Anderson/)],
  ['my-profile', '/me', button('Edit my details')],
  ['groups', '/groups', row(/^engineering/)],
  ['groups-review', '/groups?tab=review', row(/Alice Anderson/), askToJoinSales],
  ['group-access', `/groups/def-groups/group?dn=${encodeURIComponent(ENGINEERING)}`, button('End date for Alice Anderson')],
  ['group-access-open', `/groups/def-groups/group?dn=${encodeURIComponent(SOCIAL)}`, button('End date for Erin Evans')],
  // The administrator sponsors nobody. A list that failed draws the same words under its error,
  // which `check` refuses.
  ['sponsored-none', '/sponsored', heading('Nothing to sponsor')],
  ['metrics', '/metrics', chart('Entries per directory')],
  ['metrics-explore', '/metrics/explore', chart('Type')],
  ['metrics-overview', '/metrics/directories/staff', chart('Department')],
  ['metrics-dashboard', '/metrics/dashboards/dash-workforce', chart('Staff by department')],
  ['metrics-dashboard-edit', '/metrics/dashboards/dash-workforce/edit', chart('Staff by department')],
  ['admin-definitions', '/admin/definitions', row(/^Staff Directory/)],
  ['admin-definition', '/admin/definitions/def-staff', field('URL slug')],
  ['admin-definition-groups', '/admin/definitions/def-groups', field('Member field')],
  ['admin-forms', '/admin/forms', row(/^Employee/)],
  ['admin-form', '/admin/forms/form-person', field('Form name')],
  ['admin-schema', '/admin/schema', row(/^inetOrgPerson/)],
  ['admin-permissions', '/admin/permissions', row(/cn=hr,ou=groups/)],
  ['admin-audit', '/admin/audit', row(/auth\.login/)],
  // The demo has no API tokens: the empty list is what the page has, and it is drawn once the list arrived.
  ['admin-integrations', '/admin/integrations', heading('No API tokens')],
  ['admin-ldap-directories', '/admin/ldap-directories', row(/^Demo directory/)],
  ['admin-analysis', '/admin/analysis', row(/^People data quality/)],
  ['admin-license', '/admin/license', (main) => main.getByRole('group', { name: 'Installation id' }).locator('code')],
];

for (const [name, path, content, before] of pages) {
  test(`page: ${name}`, async ({ page }) => {
    await before?.(page);
    await signIn(page);
    await page.goto(path);
    await expect(page.locator('main h1').first()).toBeVisible({ timeout: 20_000 });
    await expect(content(page.locator('main'))).toBeVisible({ timeout: 20_000 });
    await check(page, name);
  });
}

test('dialogs: import, new webhook, bulk members', async ({ page }) => {
  await signIn(page);
  await page.goto('/d/staff');
  await page.getByRole('button', { name: 'Import' }).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await check(page, 'dialog-import');
  await page.keyboard.press('Escape');

  await page.goto('/admin/integrations');
  await page.getByRole('tab', { name: 'Webhooks' }).click();
  await page.getByRole('button', { name: /New webhook/ }).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await check(page, 'dialog-webhook');
  await page.keyboard.press('Escape');

  await page.goto(`/d/groups/entry?dn=${encodeURIComponent(ENGINEERING)}`);
  await page.getByRole('button', { name: /Change members in bulk/ }).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await check(page, 'dialog-members');
});

test('dialog: the question before an entry is deleted', async ({ page }) => {
  await signIn(page);
  await page.goto(`/d/staff/entry?dn=${encodeURIComponent(ALICE)}`);
  await page.getByRole('button', { name: 'Delete' }).click();
  await expect(page.getByRole('dialog', { name: 'Delete entry?' })).toContainText('Alice Anderson');
  await check(page, 'dialog-delete-entry');
  // Nothing is deleted: the other tests use the entry.
  await page.keyboard.press('Escape');
  await expect(page.getByRole('dialog')).toHaveCount(0);
});

test('metrics dialogs: a chart of a dashboard, adding a chart to a dashboard', async ({ page }) => {
  await signIn(page);
  await page.goto('/metrics/dashboards/dash-workforce/edit');
  const card = page.locator('main section').filter({ has: page.getByRole('heading', { name: 'Staff by department' }) });
  await card.getByRole('button', { name: 'Edit' }).click();
  // The chart's settings, with its preview drawn.
  await expect(page.getByRole('dialog').getByRole('img', { name: 'Staff by department' })).toBeVisible();
  await check(page, 'dialog-dashboard-chart');
  await page.keyboard.press('Escape');

  await page.goto('/metrics/explore');
  await expect(page.locator('main').getByRole('img', { name: 'Type', exact: true })).toBeVisible();
  await page.getByRole('button', { name: 'Add to dashboard' }).click();
  // The dashboards to choose from have arrived.
  await expect(page.getByRole('dialog').getByRole('option', { name: 'Workforce' })).toBeAttached();
  await check(page, 'dialog-add-to-dashboard');
});

test('group access dialogs: a member\'s end date, a pasted list, a request', async ({ page }) => {
  // The page of sales, under the last dialog, lists who asked to join: the same in every run.
  await askToJoinSales(page);
  await signIn(page);
  await page.goto(`/groups/def-groups/group?dn=${encodeURIComponent(ENGINEERING)}`);
  await page.getByRole('button', { name: /^End date for / }).first().click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await check(page, 'dialog-member-end-date');
  await page.keyboard.press('Escape');

  // A pasted list of people: the list, then who was found, who was not and what is ambiguous.
  await page.getByRole('button', { name: 'Add from a list' }).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await check(page, 'dialog-add-from-list');
  await page.getByLabel('People to add').fill('george\nalice\nnobody\nbob@example.com');
  await page.getByRole('button', { name: 'Check the list' }).click();
  await expect(page.getByRole('region', { name: 'Not found' })).toBeVisible();
  await check(page, 'dialog-add-from-list-checked');
  await page.keyboard.press('Escape');

  // The administrator isn't in sales: the request dialog, with its optional end date.
  await page.goto(`/groups/def-groups/group?dn=${encodeURIComponent(SALES)}`);
  await page.getByRole('button', { name: 'Request access' }).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await check(page, 'dialog-request-access');
});

test('group access as the owner of an organizational unit: a new group, deleting a group', async ({ page }) => {
  // Carol owns ou=groups in the demo: she creates groups there and deletes its groups.
  await signIn(page, 'carol');
  await page.goto('/groups');
  await page.getByRole('button', { name: 'New group' }).click();
  await expect(page.locator('main h1')).toHaveText('New group');
  // The form, with her filled in as owner and first member.
  await expect(page.getByLabel('Group name')).toBeVisible();
  await expect(page.getByRole('button', { name: /^Remove Carol Chen/ }).first()).toBeVisible();
  await check(page, 'group-access-new');
  // With its errors shown.
  await page.getByRole('button', { name: 'Create group' }).click();
  await expect(page.getByText('Please correct the highlighted fields.')).toBeVisible();
  await check(page, 'group-access-new-errors', { alert: 'Please correct the highlighted fields.' });

  await page.goto(`/groups/def-groups/group?dn=${encodeURIComponent(SALES)}`);
  await page.getByRole('button', { name: 'Delete group' }).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await check(page, 'dialog-delete-group');
  // Nothing is deleted: the other tests use the group.
  await page.keyboard.press('Escape');
  await expect(page.getByRole('dialog')).toHaveCount(0);
});

test('group access: several requests ticked to decide together', async ({ page }) => {
  await askToJoinSales(page);
  await signIn(page);
  await page.goto('/groups?tab=review');
  await page.getByRole('checkbox', { name: 'Select all shown' }).check();
  await expect(page.getByRole('button', { name: 'Approve selected' })).toBeVisible();
  await check(page, 'groups-review-selected');
  await page.getByRole('button', { name: 'Approve selected' }).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await check(page, 'dialog-decide-selected');
});

test('as a user without administration: home and profile', async ({ page }) => {
  await signIn(page, 'alice');
  await check(page, 'user-home');
  await page.goto('/me');
  await expect(page.locator('main h1').first()).toBeVisible();
  await check(page, 'user-profile');
});

/** The partners' form and directory definition, read and written as an administrator. */
async function partnersConfiguration(admin: APIRequestContext) {
  const signedIn = await admin.post('/api/auth/login', { headers: CHANGE, data: { username: 'admin', password: 'password' } });
  expect(signedIn.status()).toBe(200);
  const find = async (list: string, id: string) => {
    const all = (await (await admin.get(`/api/admin/${list}`)).json()) as { id: string }[];
    const found = all.find((x) => x.id === id);
    expect(found, `${id} in the demo configuration`).toBeDefined();
    return found as { id: string } & Record<string, unknown>;
  };
  const save = async (list: string, value: { id: string } & Record<string, unknown>) => {
    const saved = await admin.put(`/api/admin/${list}/${value.id}`, { headers: CHANGE, data: value });
    expect(saved.status(), `saving ${value.id}`).toBe(200);
  };
  return { form: await find('forms', 'form-partner'), definition: await find('definitions', 'def-partners'), save };
}

test('sponsored entries: what a sponsor can extend', async ({ page, request }) => {
  // Entry expiry is off in the demo. An administrator turns it on for the partners, whose entries
  // have a contract end and a sponsor, and off again afterwards: the other tests see the demo as it was.
  const { form, definition, save } = await partnersConfiguration(request);
  const fields = form.fields as { attribute: string }[];
  try {
    await save('forms', { ...form, fields: fields.map((f) => (f.attribute === 'acmeContractEnd' ? { ...f, format: 'date' } : f)) });
    await save('definitions', { ...definition, expiry: { dateAttribute: 'acmeContractEnd', sponsorAttribute: 'acmeSponsor' } });
    // Carol sponsors Frank Fischer.
    await signIn(page, 'carol');
    await page.goto('/sponsored');
    await expect(page.locator('main').getByRole('row', { name: /^Frank Fischer/ })).toBeVisible();
    await check(page, 'sponsored');
  } finally {
    await save('definitions', definition);
    await save('forms', form);
  }
});

test('data analysis: a run from the list, the message when it is ready, its results', async ({ page }) => {
  await signIn(page);
  await page.goto('/admin/analysis');
  await page.getByRole('row', { name: /^People data quality/ }).getByRole('button', { name: 'Run' }).click();
  // The message stays for twelve seconds: long enough to check it.
  const ready = page.locator('.toast').filter({ hasText: '“People data quality” is ready' });
  await expect(ready).toBeVisible({ timeout: 30_000 });
  await check(page, 'toast-analysis-ready');
  await expect(ready, 'the message was still shown when it was checked').toBeVisible();

  // Its link leads to the analysis, with the results of this run below the settings.
  await ready.getByRole('link', { name: 'View' }).click();
  const results = page.getByRole('region', { name: 'Results' });
  await expect(results.getByRole('row', { name: /^Hana Hoshino/ })).toBeVisible();
  await check(page, 'admin-analysis-quality');

  // The runs of this session, behind the bell.
  await page.getByRole('button', { name: /^Background tasks/ }).click();
  await expect(page.getByRole('dialog', { name: 'Background tasks' }).getByRole('link', { name: 'People data quality' }).first()).toBeVisible();
  await check(page, 'background-tasks');
});

test('data analysis: a comparison, and the results of a run that was not saved', async ({ page }) => {
  await signIn(page);
  await page.goto('/admin/analysis/an-staff-wp');
  await expect(page.getByRole('textbox', { name: 'Name', exact: true })).toHaveValue('Staff vs. white pages');
  await page.getByRole('button', { name: 'Run', exact: true }).click();
  await expect(page.getByRole('region', { name: 'Results' }).getByRole('row', { name: /^frank/ })).toBeVisible();
  await check(page, 'admin-analysis-compare');

  // Changed and run without saving: the results of that run have a page of their own.
  await page.getByRole('textbox', { name: 'Description' }).fill('Not saved');
  const [started] = await Promise.all([
    page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith('/api/admin/analysis/run')),
    page.getByRole('button', { name: 'Run (unsaved)' }).click(),
  ]);
  const { job } = (await started.json()) as { job: { id: string } };
  await page.goto(`/admin/analysis/results/${job.id}`);
  await expect(page.locator('main h1')).toHaveText('Staff vs. white pages');
  await expect(page.locator('main').getByRole('row', { name: /^frank/ })).toBeVisible();
  await check(page, 'admin-analysis-run-results');
});

// The demo portal shows none of the next three states by itself (it has no consent notice, its
// sessions outlast a test, it is licensed). What the API would answer then is put in place of its
// answer on the way to the browser; everything drawn from it is the client's own.

test('sign-in: the notice to agree to first', async ({ page }) => {
  await page.route('**/api/auth/me', async (route) => {
    const response = await route.fetch();
    await route.fulfill({ response, json: { ...(await response.json()), consentRequired: true } });
  });
  await page.route('**/api/info', async (route) => {
    const response = await route.fetch();
    const text = 'You are accessing an information system.\n\nBy using it, you consent to the following:\n\n- Communications on it are monitored.\n\n- Data stored on it may be inspected.\n\nSee the user agreement for details.';
    await route.fulfill({ response, json: { ...(await response.json()), consent: { title: 'Notice and consent', text } } });
  });
  await page.goto('/login');
  await expect(page.getByRole('heading', { name: 'Notice and consent' })).toBeVisible();
  await expect(page.getByRole('listitem')).toHaveCount(2);
  await expect(page.getByRole('button', { name: 'I agree' })).toBeVisible();
  await check(page, 'login-consent');
});

test('sign-in: after the session timed out', async ({ page }) => {
  await signIn(page);
  await page.goto('/d/staff');
  await expect(page.getByRole('row', { name: /^Alice Anderson/ })).toBeVisible();
  // The browser loses its session, and the next request is answered as the API answers an expired one.
  await page.context().clearCookies();
  await page.route(/\/api\/(?!auth\/|info$)/, (route) =>
    route.fulfill({ status: 401, json: { error: 'Your session timed out after a period of inactivity. Sign in again.', code: 'session_expired' } }),
  );
  await page.getByRole('searchbox', { name: 'Search' }).fill('a');
  await expect(page.getByRole('status').filter({ hasText: 'Your session timed out' })).toBeVisible();
  await expect(page.getByLabel('Username')).toBeVisible();
  await check(page, 'login-session-expired');
});

test('not licensed: what a user who is not an administrator sees', async ({ page }) => {
  await signIn(page, 'alice');
  await page.route('**/api/license', async (route) => {
    const response = await route.fetch();
    await route.fulfill({ response, json: { ...(await response.json()), mode: 'UNLICENSED' } });
  });
  await page.goto('/');
  await expect(page).toHaveURL(/\/unlicensed$/);
  await expect(page.locator('main').getByRole('heading', { name: 'This application is not licensed' })).toBeVisible();
  await check(page, 'unlicensed');
});

test.describe('320 pixels wide in every project', () => {
  test.use({ viewport: { width: 320, height: 640 } });

  test('the navigation, behind the menu button', async ({ page }) => {
    await signIn(page);
    await page.getByRole('button', { name: 'Open menu' }).click();
    await expect(page.getByRole('navigation').getByRole('link', { name: 'Home' })).toBeInViewport();
    await check(page, 'menu-open');
  });
});

test('keyboard: skip link, page titles, dialogs close with Escape and return focus', async ({ page }) => {
  await signIn(page);
  await page.goto('/d/staff');
  await expect(page.locator('main h1')).toHaveText('Staff Directory');
  await expect(page).toHaveTitle('Staff Directory · Directory Services Portal');
  await page.keyboard.press('Tab');
  const skip = page.getByRole('link', { name: 'Skip to main content' });
  await expect(skip).toBeFocused();
  await expect(skip).toBeInViewport();
  await page.keyboard.press('Enter');
  await expect(page.locator('main')).toBeFocused();

  const open = page.getByRole('button', { name: 'Import' });
  await open.focus();
  await page.keyboard.press('Enter');
  await expect(page.getByRole('dialog')).toBeVisible();
  // Focus moves into the dialog, Escape closes it and focus returns to the button that opened it.
  await expect(page.getByRole('dialog').locator(':focus')).toHaveCount(1);
  await page.keyboard.press('Escape');
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(open).toBeFocused();
});
