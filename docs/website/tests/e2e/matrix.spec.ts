// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { test, expect, scanAccessibility } from "./fixtures";

for (const route of [
  "",
  "getting-started/installation/",
  "lsp/comparison/",
  "reference/settings/",
]) {
  test(`${route || "home"} has no horizontal overflow or serious accessibility violations`, async ({
    page,
  }, testInfo) => {
    const response = await page.goto(route);
    expect(response?.status()).toBe(200);
    await page.evaluate(() => document.fonts.ready);
    expect(
      await page.evaluate(() => document.documentElement.scrollWidth),
    ).toBeLessThanOrEqual(await page.evaluate(() => innerWidth));
    const codeBlocks = page.locator("main pre");
    for (const block of await codeBlocks.all()) {
      await expect(block).toBeVisible();
      const metrics = await block.evaluate((element) => {
        const style = getComputedStyle(element);
        const original = element.scrollLeft;
        element.scrollLeft = element.scrollWidth;
        const scrolled = element.scrollLeft;
        element.scrollLeft = original;
        return {
          fontSize: Number.parseFloat(style.fontSize),
          clientWidth: element.clientWidth,
          scrollWidth: element.scrollWidth,
          overflowX: style.overflowX,
          scrolled,
        };
      });
      expect(metrics.fontSize).toBeGreaterThanOrEqual(12);
      expect(metrics.clientWidth).toBeGreaterThan(0);
      if (metrics.scrollWidth > metrics.clientWidth + 1) {
        expect(["auto", "scroll"]).toContain(metrics.overflowX);
        expect(metrics.scrolled).toBeGreaterThan(0);
      }
    }
    await scanAccessibility(page, testInfo, route || "home");
    if (!route)
      await testInfo.attach("home", {
        body: await page.screenshot({ fullPage: true }),
        contentType: "image/png",
      });
  });
}

test("home matches the reviewed Linux screenshot", async ({
  page,
}, testInfo) => {
  test.skip(
    process.platform !== "linux" ||
      process.env.GVY_E2E_SYSTEM_CHROME === "1" ||
      testInfo.project.name.startsWith("chromium-1024-"),
    "Visual baselines require bundled Chromium on Linux and a reviewed snapshot for this viewport.",
  );
  await page.goto("");
  await page.evaluate(() => document.fonts.ready);
  await expect(page.locator("footer .meta time")).toBeVisible();
  const screenshot = await page.screenshot({
    fullPage: true,
    animations: "disabled",
    caret: "hide",
    scale: "css",
    style:
      "footer .meta time { display: inline-block; width: 8em; visibility: hidden; }",
  });
  // Retain candidate images even when no baseline exists yet.
  await testInfo.attach("home-visual-actual", {
    body: screenshot,
    contentType: "image/png",
  });
  expect(screenshot).toMatchSnapshot("home.png");
});
