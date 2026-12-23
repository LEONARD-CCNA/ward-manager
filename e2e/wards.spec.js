const { test, expect } = require('@playwright/test');

const shot = (page, name) => page.screenshot({ path: `shots/${name}.png`, fullPage: true });

test.beforeEach(async ({ page }) => {
  await page.goto('/');
  await page.getByLabel('Name').fill('Wanjiku');
  await page.getByLabel('Password').fill('demo-password');
  await page.getByRole('button', { name: 'Sign in' }).click();
  await expect(page.getByRole('heading', { name: 'Beds' })).toBeVisible();
});

test('a patient is moved, billed, discharged and pays', async ({ page }) => {
  await shot(page, 'beds');
  await page.locator('.bed', { hasText: 'Halima Yusuf' }).click();
  await expect(page.getByText('10% off for more than 10 days')).toBeVisible();
  await expect(page.locator('tr.sum').first()).toContainText('KSh 24,900');
  await shot(page, 'bill');
  await page.getByLabel('For').fill('Medicine');
  await page.getByLabel('Amount, KSh').first().fill('1,250');
  await page.getByRole('button', { name: 'Add', exact: true }).click();
  await expect(page.locator('tr.sum').first()).toContainText('KSh 26,150');
  await page.getByText('Discharge', { exact: true }).click();
  await page.getByRole('button', { name: 'Discharge Halima Yusuf now' }).click();
  await expect(page.getByRole('status')).toHaveText('Discharged. The bed is waiting to be cleaned.');
  await page.getByLabel('Amount, KSh').last().fill('99999');
  await page.getByRole('button', { name: 'Save payment' }).click();
  await expect(page.getByRole('alert')).toHaveText('Only KSh 26,150 is left to pay.');
  await page.getByLabel('Amount, KSh').last().fill('26150');
  await page.locator('select[name=method]').selectOption('M-Pesa');
  await page.getByRole('button', { name: 'Save payment' }).click();
  await expect(page.locator('tr.sum').last()).toContainText('KSh 0');
});

test('the waiting list fills a free bed', async ({ page }) => {
  await page.getByRole('link', { name: /Private wing, bed \d is free/ }).click();
  await page.getByRole('button', { name: 'Admit Rose Njeri' }).click();
  await expect(page.getByRole('status')).toHaveText('Admitted.');
  await page.getByRole('link', { name: 'Beds' }).click();
  await expect(page.locator('.bed', { hasText: 'Rose Njeri' })).toContainText('day 1');
});

test('pages fit a phone', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  for (const url of ['/', '/patients', '/patients/1', '/admissions/2', '/owing', '/log']) {
    await page.goto(url);
    expect(await page.evaluate(() => document.documentElement.scrollWidth - innerWidth), url).toBeLessThanOrEqual(0);
  }
  await shot(page, 'phone');
});
