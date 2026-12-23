const { defineConfig } = require('@playwright/test');

module.exports = defineConfig({
  testDir: '.',
  workers: 1,
  use: { baseURL: 'http://localhost:8099', channel: 'chrome', viewport: { width: 1280, height: 900 } },
  webServer: {
    command: 'build/install/ward-manager/bin/ward-manager demo',
    cwd: '..',
    env: { PORT: '8099' },
    url: 'http://localhost:8099/sign-in',
  },
});
