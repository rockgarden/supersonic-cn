/**
 * Custom Jest environment using Puppeteer
 * Based on: https://jestjs.io/docs/puppeteer
 * 
 * Falls back to jsdom if Puppeteer is not available
 */

const JestEnvironment = require('jest-environment-jsdom');

let puppeteer = null;
try {
  puppeteer = require('puppeteer');
} catch (error) {
  console.warn('⚠️  Puppeteer not found, falling back to jsdom environment');
}

class PuppeteerEnvironment extends JestEnvironment {
  constructor(config, context) {
    super(config, context);

    this.browser = null;
    this.page = null;
  }

  async setup() {
    await super.setup();

    // Only launch browser if Puppeteer is available
    if (puppeteer) {
      try {
        this.browser = await puppeteer.launch({
          headless: true,
          args: ['--no-sandbox', '--disable-setuid-sandbox'],
        });

        this.page = await this.browser.newPage();

        // Make page available in global scope
        global.page = this.page;
        global.browser = this.browser;
      } catch (error) {
        console.warn('⚠️  Failed to launch Puppeteer browser:', error.message);
      }
    }
  }

  async teardown() {
    if (this.browser) {
      await this.browser.close();
    }

    await super.teardown();
  }
}

module.exports = PuppeteerEnvironment;